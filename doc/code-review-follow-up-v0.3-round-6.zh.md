# Cordure v0.3 第六次修复后代码复核报告

状态：**未通过；第五轮 S5-1–S5-6 的本地关闭判定均需重新打开，其中 S5-1、S5-5 为 P0；S2-1、S2-3、S2-4B 重新打开，S2-5 至少降为条件化；R9 与未参与实现者 L5 仍 pending，但已不是唯一阻塞项**

复核日期：2026-08-17

代码基线：`1a3d988` 加当前未提交工作树

适用合同：`:cordure/equivalence-v0.3`

相关材料：

- [架构设计 v0.2](code-as-data-architecture-v0.2.zh.md)
- [论文同等效果计划 v0.3](code-as-data-equivalent-effects-plan-v0.3.zh.md)
- [证明义务 v0.3](proof-obligations-v0.3.zh.md)
- [Refinement 论证 v0.3](refinement-argument-v0.3.zh.md)
- [假设账本 v0.3](assumption-ledger-v0.3.zh.md)
- [实施状态 v0.3](implementation-status-v0.3.zh.md)
- [第一次修复后复核报告](code-review-follow-up-v0.3.zh.md)
- [第二次修复后复核报告](code-review-follow-up-v0.3-round-2.zh.md)
- [第三次修复后复核报告](code-review-follow-up-v0.3-round-3.zh.md)
- [第四次修复后复核报告](code-review-follow-up-v0.3-round-4.zh.md)
- [第五次修复后复核报告](code-review-follow-up-v0.3-round-5.zh.md)
- [修复任务 v0.3](code-review-remediation-tasks-v0.3.zh.md)

> 本文复核第五次报告末尾“Round-5 follow-up 本地修复”及其对应代码。第五次报告和实施者记录
> 保留为历史证据；当前独立复核判定以本文为准。本文没有修改被复核代码、测试或既有证明文档，
> 也不授予独立 L5。

## 1. 总体结论

第五轮修复包含多项真实、可复现的工程改进：

- trusted Dispatcher 已要求部署 secret，并绑定 runtime epoch；close/restart 会撤销已登记 capability；
- Catalog bootstrap 已持久化 authority commitment 和不可变 exact-set root；
- Generation release 不再仅从 Generation 状态猜测来源，而是持久携带显式 provenance；
- Candidate abort 已接收 trusted Dispatcher，并新增物理回收和 replay continuation；
- 独立 effect oracle 已补入 fail、revoke、release-finalized、release-blocked 的多项 authority/Lease
  副作用；
- 第五轮定向回归、完整 CI、JAR、lint、soak 和 chaos 都能独立复现为绿色。

但是，本轮从第五轮声明的边界继续检查相邻公开入口、重启写入者互斥、崩溃前缀和 oracle 每个事件
分支后，得到五条可执行反例：

1. 同一 Journal restart/close 后，旧 Coordinator 仍可提交 command。它从旧 State 决策，却以 Journal
   当前 offset 追加，形成同 JVM split-brain；
2. `dispatch-intent!` 已做 capability 前置检查，但公开 `reconcile-intent!` 没有。同一个无权 Dispatcher
   可以先调用 Adapter 的 `reconcile!`/`execute!` 产生外部效果，直到写 Receipt 时才被拒绝；
3. 独立 Journal fold 对 `:generation/draining` 只改 Generation status，没有像 Kernel 一样清除 active
   pointer。合法、valid、quiescent 轨迹仍可在 boundary observable 上分叉；
4. Candidate abort 先持久化引用 Recovery ID 的 `:aborting` Transition，随后才持久化 Recovery plan。
   两者之间崩溃会留下“引用存在、Recovery record 缺失”的 durable prefix，Supervisor 会永久跳过；
5. restart 时，`trusted-coordinator` 在验证已持久化 authority/root 之前，先对调用者提交的 Catalog 执行
   `requiring-resolve`。错误 secret 仍可触发不可信 namespace 解析和 load-time host effect。

这些反例分别击中单写者安全、effect-before-authority、独立 oracle 完整性、崩溃后有限收敛和
authenticate-before-interpret。它们不是 R9 目标环境特性，也不依赖真实云 Provider；均可在当前本地
生产公开调用链上确定性复现。因此，不能接受“S5-1–S5-6 已关闭，仅 R9/L5 pending”的发布判断。

截至本基线，更准确的结论仍是：

> 面向论文同等效果的实现原型；尚未成为已验证的替代内核。

## 2. 复核方法与证据边界

本轮采用以下判定边界：

- 公开 namespace 的 `defn`、真实 Lifecycle/Supervisor/Dispatcher 调用链和同一 Journal 的重启行为，
  都属于生产系统边界；
- authority 必须在任何外部效果或宿主解释之前检查。事后拒绝 Receipt 不能撤销已经发生的 Adapter
  效果或 namespace load-time 效果；
- A1 的“单一 Coordinator”不能只作为调用者约定。既然实现提供同 Journal restart 和旧 runtime
  自动关闭，就必须让旧对象在语义写入点实际失效；
- crash consistency 按每个 durable append 前缀检查。最终成功路径可以通过，不代表两个 append 之间
  的前缀可恢复；
- independent oracle 的 event inventory 只证明“事件名被列出”，不证明每个分支重建了该事件的全部
  observable 后果；
- `valid-state?` 证明 Kernel 内部 invariant，没有证明 live State 等于 Journal replay，也没有证明
  `≃A` 或独立 `≃P`；
- CI、soak 和 chaos 是覆盖轨迹上的有效证据，但不能抵消生成器未触达的确定性反例。

本轮继续按 MU/最小更新原则保留未被反例击中的结论：S2-2、S2-4A、S2-6 继续本地关闭；其余只按
反例直接影响重新定级。工程结论置信度约为 0.99（doxa），但本文不是形式证明或 L5 签署。仓库指令
要求在触发条件满足时调用 `$consult-expert`；当前会话没有可调用的对应 skill/tool，因此没有把专家
意见计入证据。

## 3. Findings

### S6-1 — P0：关闭或重启后的旧 Coordinator 仍能追加 Journal

#### 根因

[`close-coordinator!`](../src/ca/jhuo/cordure/coordinator.clj#L40) 会把旧 runtime 的
`:runtime/active?` 设为 `false`，关闭关联 Dispatcher，并撤销 capability；
[`activate-coordinator!`](../src/ca/jhuo/cordure/coordinator.clj#L61) 在同一进程、同一 Journal 上启动新
trusted Coordinator 时会调用该关闭逻辑。这部分确实让旧 Dispatcher 失效。

但语义写入路径 [`submit-command-core!`](../src/ca/jhuo/cordure/coordinator.clj#L154) 存在三个组合问题：

1. 进入 Coordinator 自己的 `:lock` 后，没有检查 `:runtime/active?` 或 runtime epoch；
2. 新旧 Coordinator 各有自己的 lock，因此旧对象的 lock 不能与新对象的 command 串行化；
3. append batch 的 `:expected-offset` 取自实时
   [`journal/last-offset`](../src/ca/jhuo/cordure/coordinator.clj#L189)，而不是用于 `kernel/decide` 的
   State 中 `:journal/offset`。

结果是旧 Coordinator 可以从旧 State 计算合法 event batch，再把当前 Journal offset 填入 CAS。只要
Journal 在它 append 前没有再次变化，底层 append 会接受该 batch；随后旧 Coordinator 只更新自己的
State atom。新 Coordinator、旧 Coordinator 和 replay State 从此分叉。

`close-coordinator!` 也没有与 `submit-command-core!` 使用同一把 Coordinator lock。即使在 submit
入口补一个锁外 active check，close 与在途 command 之间仍有 TOCTOU；检查和 append 必须处于同一
fencing 临界区。

#### 可执行轨迹

轨迹先创建 trusted runtime `r1`，再在同一 memory Journal 上创建 `r2`。`r2` 的激活会令
`r1.runtime/active? = false`。`r2` 追加一条 audit 后，再通过旧 `r1` 追加另一条 audit：

```clojure
{:new-audits [:new-runtime]
 :stale-audits [:stale-runtime]
 :journal-offset 11
 :stale-root-equals-replay? false
 :new-offset 9
 :stale-equals-replay? false
 :stale-valid? true
 :replay-audits [:new-runtime :stale-runtime]
 :replay-valid? true
 :stale-reply {:status :recorded}
 :stale-offset 11
 :stale-active? false}
```

这条结果同时说明：

- inactive runtime 的 command 被成功记录；
- 旧 State 和 replay State 都能各自通过 invariant；
- `valid-state?` 不能检测 State/Journal publication split-brain；
- 当前所谓 process-local single writer 实际只约束每个 Coordinator 对象，而没有约束同一 Journal。

#### 影响

- S5-5 重新打开，优先级 P0；
- A1、E1、L3 和 M2 的无条件结论失效；
- replay/live publication boundary 也需要重新检查，尤其是 append 已成功但 State 尚未 publish 时与
  restart 的交互；
- 该反例不需要跨进程竞争，不能推迟到 R9 多节点部署验收。

#### 必须修复

1. `submit-command-core!` 在与 close/restart 共同的 fencing 临界区内检查 active identity 和 epoch；
2. `close-coordinator!` 必须取得同一把锁，等待已进入的 command 完成，并保证返回后不会再有旧
   Coordinator append；
3. batch 的 `:expected-offset` 必须等于被决策 State 的 `:journal/offset`。若 Journal head 已前进，应
   fail closed/replay，而不是把实时 head 填进旧状态计算出的 batch；
4. 同一 Journal 的 writer registry 必须覆盖所有可写 Coordinator 构造路径，或让 Journal 自身校验
   writer epoch/fencing token；
5. 增加 stale submit、close/in-flight race、两个 runtime 交错和 append-before-publish restart 的
   确定性测试，并断言 live root 等于 replay root。

### S6-2 — P0：无权 Dispatcher 可通过 `reconcile-intent!` 先产生外部效果

#### 根因

[`dispatch-intent!`](../src/ca/jhuo/cordure/dispatcher.clj#L220) 已在读取 Intent 或调用 Adapter 前执行
`boundary-capability`。这关闭了第五轮报告直接指出的 dispatch factory 反例。

但是，同 namespace 的公开 [`reconcile-intent!`](../src/ca/jhuo/cordure/dispatcher.clj#L285) 没有等价
前置检查。它先调用 `intent-context` 取得 Adapter，然后可直接进入
[`reconcile-dispatched!`](../src/ca/jhuo/cordure/dispatcher.clj#L208)：

- `reconcile-dispatched!` 先调用 Adapter `reconcile!`；
- 当结果是 `:not-executed` 时，它会调用
  [`execute-and-record!`](../src/ca/jhuo/cordure/dispatcher.clj#L195)；
- `execute-and-record!` 先调用 Adapter `execute!`，随后才通过 `record-receipt!` 触发 capability 校验。

因此，“Receipt 不能写入”成立，但“无权对象不能产生效果”不成立。authority 检查发生在不可逆外部
动作之后。

#### 可执行轨迹

轨迹使用合法 active Generation 和普通 dispatched Intent，构造公开三参数、无 capability 的
Dispatcher，并注入记录调用次数的恶意 Adapter。调用公开 `reconcile-intent!`，让 `reconcile!` 返回
`:not-executed`：

```clojure
{:error/type :dispatcher/capability-missing
 :effects [:reconcile :execute]
 :offset-unchanged? true
 :state-unchanged? true
 :intent-status :dispatched}
```

Journal 与 Kernel State 没有变化并不能挽救此轨迹：外部 `:reconcile` 和 `:execute` 已经发生，系统却
没有 durable Receipt 来恢复或人工接管。若 Adapter 在 `reconcile!` 分支直接返回 `:applied`，同样会先
查询/触碰外部边界，再在记录阶段失败。

#### 影响

- S5-1 和 S2-1 重新打开，优先级 P0；
- E1、E8、A9 和 M2 的“任何 Adapter 调用前拒绝”声明被直接推翻；
- `dispatch-intent!` 的单点修复不能证明整个 Dispatcher effect surface 已闭合；
- close/restart 后的 stale Dispatcher 也可走该旁路，故与 S6-1/S5-5 形成组合风险。

#### 必须修复

1. 每个可能调用 Adapter 的公开方法都必须在最外层执行相同 capability/epoch check，至少包括
   `reconcile-intent!`；
2. capability 校验应成为 effect executor 的结构性入口，而不是由各 public function 自觉调用；可以用
   不可由 public factory 构造的 trusted executor 类型或收窄公开 API；
3. 在 capability 失效后，`intent-context`、`reconcile!`、`execute!` 和 Receipt ingress 均不得被调用；
4. 回归必须覆盖无权 Dispatcher、closed Dispatcher、stale epoch、`:not-executed`、`:applied`、
   `:unknown` 及 close/reconcile 并发窗口，并以 Adapter 零调用作为首要断言。

### S6-3 — P1：独立 Journal oracle 漏掉 active Generation drain 的 pointer/root 后果

#### 根因

独立 fold 已为 `effect-event-schema` 中的 Generation terminal events 增加多个显式分支，这是第五轮
修复的有效部分。但 [`fold-effect-event`](../src/ca/jhuo/cordure/equivalence.clj#L118) 对
`:generation/draining` 仍只执行：

```clojure
(assoc-in state [:generations (:generation/id event) :generation/status] :draining)
```

真实 Kernel 的同一事件在
[`kernel.clj:2862`](../src/ca/jhuo/cordure/kernel.clj#L2862) 除更新 Generation/Activation/workflow
字段外，还在被 drain 的 ID 等于当前 active Generation 时执行：

```clojure
(assoc :active-generation nil)
```

active pointer 决定 entrypoint/root boundary observable。oracle 虽然识别这个 event type，却没有重建
其全部 observable 语义，所以 inventory completeness 不能推出 semantic completeness。

#### 可执行轨迹

通过公开生产入口执行：带 observable root 的 Generation `stage → ready → activate → drain → retain`。
最终 Kernel valid 且系统 quiescent，但两侧 boundary observable 不同：

```clojure
{:valid true
 :quiescent true
 :kernel-active nil
 :kernel-roots {}
 :journal-roots {:entrypoint-root :observable-root}
 :equal false}
```

这不是中间态允许的 stutter：轨迹已经 retain 并达到静止，`≃P` 仍不成立。

#### 影响

- S5-2 和 S2-4B 重新打开，优先级 P1；
- E7、L12 和 M1 的独立 oracle 完整性声明失效；
- 现有 terminalization mutation corpus 没有覆盖 active pointer/root 这一独立维度；
- `valid-state? true` 与 `quiescent? true` 仍不足以证明 Kernel/Journal oracle 相等。

#### 必须修复

1. 独立 fold 在 drain 当前 active Generation 时清除 `:active-generation`，并重建合同要求的相关
   Activation/root observable；
2. 对 `effect-event-schema` 的每个分支建立能够区分所有 observable 字段的前置状态，而不是仅检查
   event type 被消费；
3. 加入 root-bearing active Generation 的 drain/retain differential；
4. 增加逐字段 mutation：删除 active-pointer 清理或保留陈旧 root 时，测试必须失败；
5. 重新审计 ready/activate/retain/drain/revoke/release 全序列，而不只审计上轮新增的 terminal events。

### S6-4 — P1：Candidate abort 在 Transition 与 Recovery plan 之间存在不可恢复崩溃前缀

#### 根因

[`abort-candidate!`](../src/ca/jhuo/cordure/lifecycle.clj#L565) 先提交
`:transition/change-status`，把 Transition 置为 `:aborting`，并持久化 `:candidate-generation` 和
`:recovery/id`。只有该 batch publish 后，才调用
[`execute-recovery!`](../src/ca/jhuo/cordure/recovery.clj#L77)。

Recovery 的完整 plan/preimage 不是 Transition command 的一部分；它直到
[`recovery.clj:82`](../src/ca/jhuo/cordure/recovery.clj#L82) 才通过独立 `:recovery/plan` command 写入。
因此存在如下 durable prefix：

```text
Transition(status=aborting, recovery/id=R) 已提交
Recovery(R) 尚不存在
```

这时发生进程崩溃，restart 后
[`supervisor.clj:262`](../src/ca/jhuo/cordure/supervisor.clj#L262) 只在 Recovery ID 为 `nil` 或对应
Recovery status 为 `:completed` 时恢复 abort continuation。对于“ID 非空但 record 缺失”，它既不调用
Recovery，也不进入 durable Manual/error，而是静默跳过。

用 `Error` 在两个 append 之间模拟 hard crash 只是测试注入方式；真实进程终止本来就不会经过
`catch Exception`。问题不在异常类型，而在 durable 数据不足以从该前缀重建 Recovery graph、token 和
handler identity。

#### 可执行轨迹

在 Transition 已变为 `:aborting`、Recovery plan 尚未提交的位置注入硬崩溃，随后从 Journal replay 并
运行 Supervisor：

```clojure
{:crashed? true
 :external-present? true
 :final-generation :ready
 :prefix-transition :aborting
 :prefix-recovery nil
 :final-recovery nil
 :final-transition :aborting
 :report-errors []
 :report-manual []
 :remaining-transitions [:abort-gap-transition]
 :quiescent? false}
```

Supervisor 没有报告错误或 Manual，物理对象仍存在，Transition 永久停在 `:aborting`。安全/owner
保护尚未被错误释放，但 E6 要求的有限成功、回收、失败或 Manual 收敛不成立。

#### 影响

- S5-3 和 S2-3 重新打开，优先级 P1；
- E6、L11 和 M6 的 abort/replay continuation 结论失效；
- 已有“崩溃后续跑”测试覆盖了 Recovery plan 已存在的后续前缀，没有覆盖 plan 之前的窗口；
- 单独持久化 parent ID 不等于持久化了可恢复的 parent preimage。

#### 必须修复

1. 首选把 Transition abort admission 与完整 Recovery preimage 放入同一个 Kernel command/event batch，
   由 invariant 保证 `recovery/id` 引用闭合；
2. 或者先持久化不可变 Recovery plan，再让 Transition 引用它；需要明确未被 Transition 引用的 plan
   如何幂等回收；
3. Journal 必须保存 restart 所需的 Recovery graph、token identity、runtime/handler identity，不能依赖
   崩溃前进程内参数；
4. Supervisor 对 referenced-but-missing Recovery 必须 fail closed：能重建就继续，否则进入 durable
   Manual/error，不能静默跳过；
5. 增加从 abort admission 前直到 Generation released/Transition aborted 的逐 checkpoint crash matrix，
   特别覆盖“Transition append 后、Recovery plan append 前”。

### S6-5 — P1：Catalog 在 authority/root 校验前已被宿主解释

#### 根因

[`trusted-coordinator`](../src/ca/jhuo/cordure/coordinator.clj#L256) 会计算提交 secret 的 commitment、
Catalog exact-set root，并先 replay Journal。问题在其后顺序：

1. [`coordinator.clj:275`](../src/ca/jhuo/cordure/coordinator.clj#L275) 遍历调用者提交的每个 Catalog；
2. 它调用 [`resolve-runtime-namespaces`](../src/ca/jhuo/cordure/catalog_runtime.clj#L74)；
3. 该函数通过 [`requiring-resolve`](../src/ca/jhuo/cordure/catalog_runtime.clj#L83) 加载 Catalog 指定的
   runtime namespace；
4. 直到解析全部完成后，[`coordinator.clj:280`](../src/ca/jhuo/cordure/coordinator.clj#L280) 才把提交
   secret commitment/root/preimage set 与 Journal 中的可信记录比较。

所以 exact-set identity 计算和重启 reconciliation 的数据逻辑可以是正确的，但 authority 校验时序仍是
反的：不可信输入已经被解释，然后才判断它是否被授权。`requiring-resolve` 可能执行 namespace
load-time 代码，也至少允许未授权输入触发文件读取、classpath 探测、异常和资源消耗。

#### 可执行轨迹

在已有 trusted Journal 上，用错误 secret 和包含不存在 runtime namespace 的攻击者 Catalog 调用
`trusted-coordinator`：

```clojure
{:error/type :catalog/runtime-implementation-missing
 :message "Catalog runtime implementation is unavailable"
 :journal-unchanged? true
 :expected-auth-error? false}
```

若顺序正确，结果应首先且只能是 `:catalog/trust-root-reconciliation`，而且 runtime resolver 零调用。
实际返回 `:catalog/runtime-implementation-missing`，直接证明错误 authority 提交的 Catalog 已先进入
host interpretation。Journal 未改变不等于边界安全，因为 namespace load-time 效果不由 Journal 撤销。

#### 影响

- S5-4 重新打开，优先级 P1；
- S2-5 至少从“关闭”降为条件化/重新打开；
- E5、M5 以及 refinement 中 Catalog authority-before-use 声明失效；
- A13 的 immutable exact-set 数据约束可以保留，但它目前不能推出未经授权的 Catalog 不被加载。

#### 必须修复

1. 先 replay 持久化 commitment/root/preimage set；
2. 只用 canonical 纯数据计算提交 secret commitment 和 exact-set root，并与持久化值逐项比较；
3. 任一 authority/root/preimage mismatch 必须在 resolver、compiler、Var deref 或其他宿主解释之前拒绝；
4. 只有匹配后，才能解析已经由持久化 exact set 授权的 runtime symbols；
5. 测试必须使用非空 runtime symbol，覆盖不存在 namespace 和带可观察 load-time effect 的 namespace，
   并断言错误 secret/root 时 resolver 零调用。

### S6-6 — P1：证明和状态文档把第五轮局部修复写成无条件完成

第五轮代码反例会直接改变以下文档声明：

- [`implementation-status-v0.3.zh.md:10`](implementation-status-v0.3.zh.md#L10) 的 M1、
  [`:11`](implementation-status-v0.3.zh.md#L11) 的 M2、
  [`:14`](implementation-status-v0.3.zh.md#L14) 的 M5 和
  [`:15`](implementation-status-v0.3.zh.md#L15) 的 M6 当前写为本地完成/L4 argument；
- 同文档的 [Round-5 follow-up](implementation-status-v0.3.zh.md#L162) 明确声称 capability 在 Adapter
  前检查、同 Journal restart 撤销旧 authority、Catalog mismatch 在 append 前拒绝、oracle 完整和
  abort replay 幂等继续；
- [`proof-obligations-v0.3.zh.md:15`](proof-obligations-v0.3.zh.md#L15) 至
  [`:22`](proof-obligations-v0.3.zh.md#L22) 的 E1、E5、E6、E7、E8，以及
  [`:39`](proof-obligations-v0.3.zh.md#L39) 的 L11 和
  [`:40`](proof-obligations-v0.3.zh.md#L40) 的 L12，都依赖上述全称声明；
- [`refinement-argument-v0.3.zh.md:48`](refinement-argument-v0.3.zh.md#L48) 声称任何 Adapter 调用前检查
  capability，并把 close/restart 视为完整撤销；同文档的
  [progress/oracle 论证](refinement-argument-v0.3.zh.md#L146) 没有纳入 abort missing-plan 前缀和 active
  drain pointer；
- [`assumption-ledger-v0.3.zh.md:11`](assumption-ledger-v0.3.zh.md#L11) 把 A1 的强制位置写为
  “进程内锁”，但当前锁是每个 Coordinator 对象各自持有；
- [`assumption-ledger-v0.3.zh.md:19`](assumption-ledger-v0.3.zh.md#L19) 的 A9 写明 untrusted Dispatcher
  会在 Adapter 调用前拒绝，这对 `reconcile-intent!` 不成立。

历史“Round-5 follow-up 本地修复”记录可以保留，但必须标明它是实施者当时判定，并由本文反例重新
打开。当前状态表、证明义务、refinement 正文和假设账本则必须降级，不能让读者误以为仅剩 R9/L5。

#### 影响

- S5-6 重新打开，优先级 P1；
- M1、M2、M5、M6 需要降级；
- E1、E5、E6、E7、E8，L3、L11、L12 需要按下节重新定级；
- 在代码 Gate 关闭前，仅修改措辞不能关闭 S6-6。

#### 必须修复

1. 先关闭 S6-1–S6-5 的确定性反例；
2. 再同步证明义务、refinement、假设账本和实施状态；
3. 明确区分“数据 identity 已闭合”和“authority 在解释前已校验”；
4. 明确区分“对象级 lock”和“同 Journal 单写者 fencing”；
5. 保留第五轮绿色测试与已完成机制作为局部证据，不把它们删除或错误描述为无价值。

## 4. Gate 重新定级

| Gate | 第六次复核判定 | 直接证据 |
|---|---|---|
| S5-1 Dispatcher authority | **重新打开，P0** | `reconcile-intent!` 在 capability check 前调用 Adapter |
| S5-2 independent effect oracle | **重新打开，P1** | active Generation drain 后 oracle 保留陈旧 pointer/root |
| S5-3 release provenance / Candidate abort | **重新打开，P1** | Transition abort 与 Recovery plan 间崩溃后不收敛 |
| S5-4 Catalog authority | **重新打开，P1** | Catalog runtime 在 persisted authority/root 比较前解析 |
| S5-5 capability lifecycle / epoch | **重新打开，P0** | inactive 旧 Coordinator 仍可 append，形成 split-brain |
| S5-6 证明与状态同步 | **重新打开，P1** | 文档仍把上述全称命题写为完成 |
| S2-1 trusted physical boundary | **重新打开，P0** | untrusted reconcile 已产生外部效果 |
| S2-2 release finite convergence | **继续本地关闭** | 本轮未发现 retry/confirm/abandon 既有机制回归 |
| S2-3 production progress | **重新打开，P1** | Candidate abort 存在 referenced-but-missing Recovery 永久前缀 |
| S2-4A desired CAS/ABA | **继续本地关闭** | 本轮反例未击中 desired sequence/CAS |
| S2-4B independent equivalence oracle | **重新打开，P1** | drain/retain 的静止 observable 不相等 |
| S2-5 Catalog/Runtime closure | **重新打开或条件化，P1** | identity 数据闭合，但 authenticate-before-interpret 不成立 |
| S2-6 Broker revision CAS | **继续本地关闭** | 本轮未发现 revision head/history 回归 |
| R9 目标环境验收 | **pending** | 尚无目标环境 1000+ 轮和真实 Adapter 证据 |
| 未参与实现者 L5 | **pending** | 本文是本地代码复核，不是 L5 签署 |

“继续本地关闭”只表示本轮没有得到推翻该 Gate 的新证据，不表示本文为其提供新的形式证明或 L5。

## 5. 证明义务与 Milestone 影响

### 证明义务

| 义务/引理 | 第六次复核影响 | 原因 |
|---|---|---|
| E1 状态保持 | **重新打开** | inactive writer 可提交；无权 reconcile 可产生无 durable 记录的效果 |
| E2 重建精确性 | 保持原等级 | 本轮未击中 Fold/Root Store 的内建重建命题 |
| E3 终态恢复 | 保持原等级但依赖 E6/E8 | abort gap 不释放 owner，但不能有限到达终态 |
| E4 依赖顺序 | 保持原等级 | 本轮无新 provider/borrow 顺序反例 |
| E5 解析一致性 | **重新打开/条件化** | 未认证 Catalog 先进入宿主 namespace 解析 |
| E6 明确终止 | **重新打开** | Candidate abort missing-plan durable prefix 不收敛且不 Manual |
| E7 静止规范形 | **重新打开** | valid、quiescent drain/retain 轨迹的两个 oracle 不等 |
| E8 边界恢复 | **重新打开** | untrusted Dispatcher 可先执行 Adapter，再在 Receipt 时失败 |
| E9 Candidate 非干扰 | 保持 L2/部署 pending | 本轮没有新的 Candidate-to-Production 泄露反例 |
| L3 Admission soundness | **降级** | stale Coordinator 从旧 State 决策后以实时 Journal head 追加 |
| L11 Progress measure | **重新打开** | abort parent 只持久化 ID，没有可恢复 plan，Supervisor 不推进 |
| L12 Quiescent canonical form | **重新打开** | active drain observable differential |

### Milestone

- **M1 共同 Oracle**：从“本地工作完成”降级；event inventory 存在，但 drain 分支语义不完整；
- **M2 状态/身份**：从“本地工作完成”降级；Dispatcher epoch 对 dispatch 有效，但同 Journal writer
  epoch 和 reconcile effect surface 未闭合；
- **M4 恢复 workflow**：retry/release 的既有有限机制保留，但 Candidate abort crash matrix 不完整；
- **M5 空间语义**：Catalog exact-set identity 保留，authority-before-host-interpret 尚未成立；
- **M6 Progress/规范形**：release provenance 修复保留，Candidate abort 的持久化 parent closure 未成立；
- **M7 长期/独立验收**：仍 pending，且不能在 S6-1–S6-5 之前成为唯一剩余 Gate。

## 6. 建议修复顺序

### 第一批：P0 authority 与单写者边界

1. 修复 S6-1：把 active epoch、同 Journal writer fencing、State offset CAS 和 close/submit 串行化合并成
   一个不可绕过的语义写入门；
2. 修复 S6-2：让所有 effect-capable Dispatcher API 在任何 context lookup/Adapter 调用前验证同一
   trusted executor authority；
3. 对两项分别加入并发/重启/closed/stale 矩阵，再运行完整 CI、soak、chaos。

### 第二批：durable prefix 与 oracle

4. 修复 S6-4：使 abort Transition 与 Recovery plan 引用在每个 durable prefix 都闭合；
5. 修复 S6-3：补齐 active drain 的独立 fold，并建立 event×observable 的分支完整性 Gate；
6. 重跑 abort 全 checkpoint crash matrix 和 quiescent oracle differential/mutation corpus。

### 第三批：Catalog 启动时序和声明同步

7. 修复 S6-5：把 persisted authority/root/preimage 的纯数据认证移动到任何 runtime resolution 之前；
8. 修复 S6-6：根据真实代码 Gate 同步 E/L/M/A/refinement 状态；
9. 最后才执行 R9 目标环境验证并交给未参与实现者做 L5 复核。

这个顺序不是说 P1 可以永久延后；它只避免在 writer/effect authority 仍可被绕过时，把后续绿色结果
误当成可信关闭证据。

## 7. 必需新增的确定性回归

建议至少新增以下 production/public Gate：

```text
stale-coordinator-cannot-append-after-same-journal-restart
coordinator-append-cas-uses-state-offset
close-coordinator-serializes-with-in-flight-submit
untrusted-dispatcher-cannot-reconcile-or-execute
closed-dispatcher-cannot-reconcile
stale-dispatcher-cannot-reconcile
active-drain-retain-journal-fold-clears-root-observable
effect-event-inventory-has-observable-discriminating-cases
abort-crash-between-transition-and-recovery-plan-resumes-or-manualizes
referenced-missing-recovery-never-silently-stutters
wrong-bootstrap-authority-does-not-resolve-catalog-runtime
catalog-root-mismatch-is-rejected-before-host-interpretation
```

关键断言应包括：

- stale Coordinator 的 Journal offset、State 和 replay root 全部不变；
- 无权/closed/stale Dispatcher 的 Adapter 调用计数为零，而不只是 Receipt append 为零；
- 每次 successful append 后，当前唯一 active runtime State root 等于从 Journal replay 的 root；
- abort 的每个崩溃前缀最终到 `aborted`、明确 failure 或 durable Manual，不能静默留在 `:aborting`；
- Kernel 与 independent Journal fold 在 quiescent boundary observable 上相等；
- 错误 secret/root/preimage 时 namespace resolver 和任何 load-time sentinel 都是零调用。

## 8. 独立验证结果

### 第五轮定向 Gate

独立运行以下六个既有测试：

```text
clojure -M:test -m cognitect.test-runner \
  -v ca.jhuo.cordure-test/non-dispatcher-cannot-record-trusted-boundary-receipt \
  -v ca.jhuo.cordure-test/dispatcher-capabilities-are-revoked-bounded-and-runtime-scoped \
  -v ca.jhuo.cordure-test/generation-terminal-events-have-an-independent-authority-fold \
  -v ca.jhuo.cordure-test/catalog-bootstrap-is-authenticated-and-restart-reconciles-exact-root \
  -v ca.jhuo.cordure-test/abort-candidate-uses-trusted-dispatcher-for-physical-release \
  -v ca.jhuo.cordure-test/abort-candidate-physical-release-resumes-after-replay
```

结果：

```text
6 tests
48 assertions
0 failures
0 errors
```

这些测试证明第五轮命名场景确实通过；S6-1–S6-5 分别位于相邻写入者、相邻 Dispatcher 方法、相邻
oracle event、较早 crash prefix 和较早 bootstrap 顺序，因此不与上述绿色结果矛盾。

### 完整 CI、构建和静态检查

```text
clojure -T:build ci
159 tests, 1501 assertions, 0 failures, 0 errors
JAR: target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar

clj-kondo --lint src test reference-paper-model/src
0 errors, 0 warnings

git diff --check
passed
```

### Soak 100

```text
valid-state? true
quiescent? true
final live generations/roots/blobs: 1/1/1
final obligations/pending intents/manual/borrowers/processes: 0/0/0/0/0
elapsed: 45706.669365 ms
report: validation-report:sha256:807b724345952c8a7a0008496d5f760e8a1841cab6d856e9e6dd4b3714a5ea27
```

### Chaos 100

seed：`20260817`

```text
valid-state? true
quiescent? true
final live generations/roots/blobs: 1/1/1
final obligations/pending intents/manual/borrowers/processes: 0/0/0/0/0
candidate failures/cutovers/rollbacks/timeouts/restarts/worker crashes/provider failures:
14/86/17/28/9/7/5
elapsed: 81934.599736 ms
report: validation-report:sha256:256937a2fb1b7396d77a2abc916137644b5a5c2ecbf2007a73cc9afdcb3fe2b2
```

上述工程结果应保留为正向证据：主路径在当前生成分布下有效且静止，构建和静态质量也正常。它们
没有生成 stale Coordinator submit、untrusted reconcile、root-bearing active drain、abort pre-plan crash
和 wrong-authority nonempty runtime Catalog，因此不能证明相应全称 Gate。

## 9. 第六轮统一退出条件

只有同时满足以下条件，才能关闭本报告的 S6-1–S6-6：

1. 同一 Journal 在进程内任何时刻只有一个具有 append authority 的 Coordinator epoch；旧/closed
   runtime 无法提交，close 返回后不存在在途旧 append；
2. command batch 的 expected offset 来自决策 State；State 落后 Journal 时拒绝/replay，不能用实时 head
   掩盖 stale decision；
3. 每个 effect-capable public Dispatcher API 都在任何 Adapter 调用前验证 capability/epoch，且无权、
   closed、stale 路径 Adapter 零调用；
4. independent Journal fold 对 active Generation drain 等每个 observable-changing event 都有完整语义，
   root-bearing 静止 differential 和逐字段 mutation 能检测遗漏；
5. Candidate abort 在每个 durable prefix 都包含足以继续或 Manualize 的 Recovery preimage/identity，
   referenced-but-missing Recovery 不会被 Supervisor 静默跳过；
6. restart Catalog 的 secret commitment、exact root 和完整 preimage set 在任何 resolver/compiler/Var deref
   前完成纯数据认证；
7. 本报告新增反例 Gate、既有 targeted suite、完整 CI、JAR、lint、diff check、soak 和 chaos 全部通过；
8. 证明义务、refinement、假设账本和实施状态按真实边界同步，不再把条件命题或实施者历史判定写成
   当前无条件完成；
9. 在上述本地 Gate 关闭后，再完成 R9 目标环境验证和未参与实现者 L5 复核。

## 10. 最终判定

第五轮修复不是无效工作：部署 secret、runtime epoch、exact Catalog root、显式 release provenance、
Candidate abort 的 trusted Dispatcher 组合和 Generation terminalization fold 都显著收窄了攻击面和证明
缺口；159/1501 CI、JAR、lint、soak 与 chaos 也全部绿色。

但当前仍存在两个 P0 确定性反例：inactive Coordinator 可写 Journal，以及无权 Dispatcher 可经
`reconcile-intent!` 先产生效果。另有三个 P1 反例分别破坏独立静止 oracle、Candidate abort 的崩溃后
有限收敛和 Catalog 的 authenticate-before-interpret 顺序。相应证明和状态文档因此也必须降级。

所以，截至本代码基线：

> **第六次复核未通过。S5-1–S5-6 不能保持关闭；项目仍是面向论文同等效果的实现原型，不能声明
> 已达到论文同等效果，也不能把 R9/L5 视为唯一剩余工作。**

本文仅新增复核报告，没有修改源代码、测试或既有实施/证明文档；当前工作树修改仍未提交。

## 11. Round-6 follow-up 实施者修复记录（2026-08-17）

本节记录报告完成后的工作树变化，不修改第 1–10 节在其复核基线上的历史结论，也不构成独立 L5。

- **S6-1**：Coordinator 使用 Journal 自身 lock 作为同一 Journal 对象的共享 writer/effect fence，并以
  identity registry 只授权一个 active runtime epoch。`submit-command-core!` 在同一临界区校验 active
  epoch 与 `State.journal/offset == Journal head`，batch expected offset 只取决策 State；close/restart
  与 submit 串行化。trusted restart 的 replay、authority check、resolution 和 writer handoff 也在同一
  lock 内完成。stale submit、close/in-flight submit、交错 runtime、out-of-band stale State、
  append-before-State-publish restart 均有确定性回归并比较 live/replay root；
- **S6-2**：`dispatch-intent!`、`reconcile-intent!` 的最外层都调用同一 capability+active-epoch gate，且
  整个 context/Adapter/Receipt 路径持有 Journal effect lock。无权、closed、stale 与
  `:not-executed`/`:applied`/`:unknown` 路径在拒绝时 Adapter 零调用；并发 reconcile 已进入临界区时
  close 等待，返回后不再发生旧 epoch Adapter 调用；
- **S6-3**：独立 fold 对 drain 当前 active Generation 同时清除 active pointer。带 entrypoint root 的
  `stage → ready → activate → drain → retain` 在 valid、quiescent 状态下满足 Kernel/Journal observable
  相等；删除 drain event 的 mutation 会保留陈旧 root 并确定失败；
- **S6-4**：`:transition/change-status -> :aborting` 必须携带完整 Recovery preimage；Kernel 在同一个
  batch 中先产生 `:recovery/planned`、再产生 Transition 引用，并以
  `:transition/abort-recovery-closure` invariant 校验 ID/Generation 闭合。Supervisor 对 legacy/corrupt
  referenced-but-missing Recovery durable Manualize。hard-crash prefix 能从 Journal 恢复并完成物理
  cleanup、Generation release 与 Transition abort；
- **S6-5**：trusted restart 先 replay，再以 canonical 纯数据比较 bootstrap commitment、exact root 和
  完整 Catalog preimage；任一 mismatch 在 resolver/compiler/Var deref 之前返回
  `:catalog/trust-root-reconciliation`。非空 runtime-symbol 的错误 secret/root 测试用 resolver sentinel
  证明零调用，旧授权 runtime 保持 active；
- **S6-6**：实施状态、证明义务、refinement 与假设账本已同步。A1 明确本地强制范围是“同一进程、
  同一 Journal 对象”，不声称已经提供跨进程或同一物理文件多实例 lease；A9 明确覆盖所有公开 effect
  API；A13 明确 authenticate-before-interpret。第五轮记录保留并标为历史快照。

本地统一退出门复验：

```text
clojure -T:build ci
168 tests, 1574 assertions, 0 failures, 0 errors
JAR: target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar

clj-kondo --lint src test reference-paper-model/src
0 errors, 0 warnings

git diff --check
passed

soak 100
valid-state? true; quiescent? true
final obligations/manual/pending intents/borrowers/processes: 0
final live generations/roots/blobs: 1/1/1
report: validation-report:sha256:807b724345952c8a7a0008496d5f760e8a1841cab6d856e9e6dd4b3714a5ea27

chaos 100, seed 20260817
valid-state? true; quiescent? true
final obligations/manual/pending intents/borrowers/processes: 0
final live generations/roots/blobs: 1/1/1
candidate failures/cutovers/rollbacks/timeouts/restarts/worker crashes/provider failures:
14/86/17/28/9/7/5
report: validation-report:sha256:256937a2fb1b7396d77a2abc916137644b5a5c2ecbf2007a73cc9afdcb3fe2b2
```

实施者据此把 S6-1–S6-6 的本地确定性 Gate 判为关闭；S2-1、S2-3、S2-4B、S2-5 的本轮反例也在
相同条件边界内本地关闭，S2-2、S2-4A、S2-6 保持本地关闭。**R9 目标环境证据与未参与实现者 L5
仍 pending**，所以当前发布级别继续是“面向论文同等效果的实现原型”，不得称为“已验证替代内核”。
