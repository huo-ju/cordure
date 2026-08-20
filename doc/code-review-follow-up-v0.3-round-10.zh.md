# Cordure v0.3 第十次修复后代码复核报告

状态：**未通过；第九轮 S9 指定的原始定向轨迹和完整回归均通过，但扩展到 parent-object
authority、Process provenance、late-command 原子 admission、统一 durable representation 以及正常 Lease release
非法结果路径后，仍存在两个 P0、三个 P1 确定性反例。S9-2、S9-3、S9-5、S9-6 重新打开；S9-1、
S9-4、S9-7 仅在本文明确的窄义范围内保持本地关闭。R9 目标环境验收与未参与实现者 L5 仍 pending，
但不再是当前唯一阻塞项**

复核日期：2026-08-18

代码基线：`1a3d988` 加当前未提交工作树

适用合同：`:cordure/equivalence-v0.3`

相关材料：

- [架构设计 v0.2](code-as-data-architecture-v0.2.zh.md)
- [论文同等效果计划 v0.3](code-as-data-equivalent-effects-plan-v0.3.zh.md)
- [证明义务 v0.3](proof-obligations-v0.3.zh.md)
- [Refinement 论证 v0.3](refinement-argument-v0.3.zh.md)
- [假设账本 v0.3](assumption-ledger-v0.3.zh.md)
- [实施状态 v0.3](implementation-status-v0.3.zh.md)
- [第九次修复后复核报告](code-review-follow-up-v0.3-round-9.zh.md)
- [修复任务 v0.3](code-review-remediation-tasks-v0.3.zh.md)

> 本文复核第九次报告末尾“实施者修复记录”及其对应代码。第九次报告和实施记录保留为历史证据；
> 当前复核判定以本文为准。本文只新增复核报告，没有修改源代码、测试或既有证明/状态文档，也不
> 构成未参与实现者 L5 签署。

## 1. 总体结论

第九轮修复包含多项真实且可独立复现的改进：

- Recovery control command 已要求对象身份绑定的内部 session；result/complete 与 reservation 的原始伪造
  路径已被拒绝；
- free-floating Recovery plan 已不能在缺少 durable parent 时直接进入 effect；
- Recovery reserve/effect 会重新检查 parent lifecycle 与 current Generation Fence；
- metadata 已从 durable EDN 表示中排除，FileJournal frame/checkpoint 使用固定编码路径；
- physical Lease 的 domain 已持久化，并在正常 DomainBound release 中传给 Adapter；
- raw adapter/domain/external-ref inspection 入口已经关闭，公开 inspection 改为接收 Kernel entity；
- command、request-key、events、reply 增加了前置 EDN 检查；
- production startup 在错误 authority 下不会求值 hostile Catalog LazySeq。

第九轮列出的六项核心定向测试独立运行全部通过，完整 CI、JAR、lint、soak 与 chaos 也全部通过。
因此，本文保留“第九轮指定的原始轨迹已经修复”这一局部结论。

但是，将复核面从“parent 是否存在”扩展到“parent 是否拥有 Token 所指向的那个具体外部对象”，并检查
Process 创建 provenance、late-command admission 的原子性、Memory/File Journal 的共同值域以及正常 release
返回非法宿主值后的有限收敛，可以构造五类新的确定性反例：

1. 一个真实 Process 可以使用同 Generation 下另一个 Intent 的真实 Recovery Token 停止；结果是 Process
   自己的资源仍存在、无关资源被删除，而 Process 被记录为 stopped，`valid-state?` 仍为 true；
2. application 可以通过公开 Coordinator 命令构造没有 Receipt provenance 的影子 Process，再利用
   entity-based inspection 读取任意外部引用；inspection 本身也没有 durable Intent/Receipt；
3. late Command 可以先持久化一个属于其他 Intent 的真实 Token；reserve 阶段才拒绝，导致 Command 和
   pending Recovery 被永久占用；
4. 普通 `edn-value?` 把 `clojure.lang.Cons` 当作已实现惰性闭包，但 Cons 可以携带 LazySeq 尾部；
   MemoryJournal 接受并执行它，FileJournal 拒绝。同样，NFC normalization 使两种 Journal 对分解 Unicode
   字符串产生不同 admission 结果；
5. 正常 physical Lease release 若收到含宿主对象的 Adapter result，外部 effect 已发生但 Receipt 无法写入，
   Intent 保持 dispatched；再次调度会再次执行同一个物理 effect，而不会 durable Manualize。

前两项可以错误删除外部对象或读取未授权外部状态，属于发布阻断级 P0。后三项分别造成持久化 workflow
中毒、durable backend 语义分裂/host code 求值以及无限重复物理 effect，属于 P1。它们都通过本地公开调用链
确定性复现，不依赖目标云环境、真实 Provider、private Var 或反射。

截至当前基线，更准确的项目级结论仍是：

> 面向论文同等效果的实现原型；尚未成为已验证的替代内核。

## 2. 复核方法与证据边界

本轮沿用 MU/最小更新原则：只接受由当前约束和可观察证据支持的结论，不把相邻但尚未证明的性质隐含
带入已关闭 Gate。尤其区分：

- durable parent **存在**，不等于该 parent **拥有 Token 指向的具体资源**；
- Token 来源于 trusted Receipt/Intent，不等于它可用于同 Generation 下任意 Process、Transition 或 Command；
- Generation/Activation/Lease/Fence 相同，不等于 adapter、domain、resource、Intent 和 Receipt identity 相同；
- external-ref 从 Kernel entity 重载，不等于这个 entity 自身具有 Receipt-backed provenance；
- Dispatcher capability 证明调用者进入 TCB，不等于调用者可以把任意 raw external-ref 注册成受信 Process；
- effect 在 writer fence 内执行，不等于该 effect 已满足 I5 的 durable Intent-before-effect；
- metadata 被拒绝且 printer bindings 固定，不等于 MemoryJournal 与 FileJournal 接受完全相同的数据值域；
- 最终 FileJournal 拒绝 LazySeq，不等于 LazySeq 在拒绝前没有被 Coordinator 或 MemoryJournal 求值；
- Adapter result 最终无法进入 Journal，不等于已经发生的 effect 会自动进入有限、可审计的终态；
- `valid-state?`、CI、property、soak 与 chaos 只证明被生成轨迹上的性质，不能反驳 generator 没有覆盖的
  确定性 subject/object substitution 反例。

本报告对五类反例存在性的工程判断置信度约为 0.99（doxa）；它不声称穷尽全部反例，也不是形式证明。
仓库指令要求命中条件时调用 `$consult-expert`，但当前环境未提供对应 skill/tool，所以本轮没有把外部专家
意见计入证据，R9/L5 继续保持 pending。

## 3. Findings

### S10-1 — P0：Recovery parent 只闭合到实体，不闭合到实体拥有的具体外部对象

#### 根因

[`kernel/assert-recovery-current-authority!`](../src/ca/jhuo/cordure/kernel.clj#L815) 对不同 parent 的检查如下：

- Transition：检查 status、Recovery link，以及 Recovery Generation 是否等于 Transition 的
  `candidate-generation`；
- Process：检查 status、Recovery link、Generation、Activation、Lease 集合，以及 `external-ref` 是否存在；
- late Command：额外在 token-specific reserve 阶段检查 token Intent 是否等于 Command Intent。

这些检查证明了 parent lifecycle 和 current Fence，却没有对 Process 建立下列等式：

```text
Process.start Intent/Receipt/Token
  = Recovery Token provenance
  = adapter + domain + external resource
```

[`lifecycle/start-process!`](../src/ca/jhuo/cordure/lifecycle.clj#L615) 只把 Receipt 的 `external-ref` 写入
Process，没有持久化创建 Intent ID、Receipt ID、Recovery Token ID、adapter/domain 或 resource commitment。
[`lifecycle/stop-process!`](../src/ca/jhuo/cordure/lifecycle.clj#L738) 则继续接收调用者提供的任意真实 Token。

Transition 路径存在同类角色缺口。主状态机在
[`transition/change-status`](../src/ca/jhuo/cordure/kernel.clj#L1369) 中只要求 `candidate-generation` 对应一个
存在的 Generation，没有要求它的 lifecycle 属于 `:candidate`、`:ready` 或 `:failed`，也没有证明这个
Generation 是该 Transition 实际产生的 Candidate。

#### 确定性反例 A：真实 Process 删除另一个真实资源

通过生产 DomainBound Adapter 执行以下公开工作流：

1. stage 并 activate Production Generation；
2. 使用真实 Intent/Receipt/Token A 调用 `start-process!` 创建 Process A；
3. 在同 Generation/Activation 下创建另一个真实 Intent/Receipt/Token B；
4. 调用 `stop-process!` 停止 Process A，但传入 Token B。

结果：

```clojure
{:process-status :stopped
 :own-resource-present true
 :unrelated-resource-present false
 :recovery-status :completed
 :valid true}
```

Token B 的来源、Runtime、Generation、Activation、Fence 都是真实的，因此现有 provenance/current-authority
检查全部通过。Adapter 删除 B 指向的无关资源，A 自己的资源泄漏；Kernel 将 Process A 标记 stopped，且
`valid-state?` 没有发现矛盾。

#### 确定性反例 B：active Production 被当作 abort Candidate

调用公开 `abort-candidate!`，将 active Production Generation 作为 `generation-id`，并提供该 Production
Generation 下来源真实的 Recovery Token：

```clojure
{:adapter-calls 1
 :error/type :transition/abort-not-terminal
 :active-generation :s10-prod-g
 :generation-status :active
 :transition-status :recovery-failed
 :recovery-status :completed
 :valid true}
```

物理 Recovery effect 已执行；失败只发生在后续“结束 Candidate abort”的逻辑阶段。也就是说，effect 前的
角色授权没有阻止 active Production 进入 Candidate abort executor。

#### 影响

- 重新打开 S9-2；
- 破坏 E3 隔离：不同资源的 effect 不再按拥有者隔离；
- 破坏 E8 恢复：Recovery 可以恢复错误对象，而非原 effect 的对象；
- 破坏 E9 Candidate/Production 隔离：active Production 可被 Candidate abort 路径作用；
- 当前 `valid-state?` 无法表达 parent-object ownership，因此错误作用后的 State 仍被接受。

#### 修复与验收条件

1. Process start 必须在同一原子 admission 中持久化创建 Intent、trusted Receipt、Token、adapter、domain、
   external resource commitment；
2. Process stop 不再接收 raw Token，必须从 Process State 重载其唯一关闭 Token；
3. reserve/effect 前逐项验证 Process provenance 与 Token provenance 完全相等；
4. Transition 必须持久绑定实际 Candidate Generation，abort 时验证 lifecycle/ownership，而不只检查 ID 存在；
5. `valid-state?` 增加 Process/Transition 到 Intent/Receipt/Token/resource 的双向闭包；
6. 增加“同 Generation 不同资源 Token substitution”和“active Production 作为 Candidate”两个 Adapter 零调用
   Gate，并覆盖 restart 后路径。

### S10-2 — P0：影子 Process 可重新获得 raw inspection authority，inspection 也没有 durable Intent

#### 根因

[`kernel/decide-process-register`](../src/ca/jhuo/cordure/kernel.clj#L1166) 接受调用者提供的 Process，派生
Generation Fence 和 domain，但不要求 acquisition/start Receipt 或 Intent。随后
[`process/change-status`](../src/ca/jhuo/cordure/kernel.clj#L1183) 接受调用者提供的 `external-ref`，即可将
Process 从 starting 变为 running。

[`dispatcher/inspect-external!`](../src/ca/jhuo/cordure/dispatcher.clj#L238) 的新接口确实不再接收 raw
adapter/domain/ref，而是从 Process entity 重载它们；但它只检查：

- Process 和 Generation 存在；
- Process 具有 external-ref；
- Process 未 stopped/revoked；
- Process Fence 等于 Generation Fence。

它没有检查 Process external-ref 是否来自 trusted Receipt/Intent。于是 application 可以先通过公开
Coordinator 命令构造一个影子 Process，再让 Dispatcher 把影子数据当作 Kernel authority。

此外，该函数在 writer/effect fence 内直接调用 `adapter/inspect!` 并返回结果，没有在调用前创建 durable
inspect Intent，也没有在调用后记录 Receipt。

#### 确定性反例

通过公开 Coordinator 注册并启动一个 external-ref 为 `"not-created-by-cordure"` 的 Process，然后用合法
Dispatcher 执行 entity inspection：

```clojure
{:result {:secret :visible
          :external-ref "not-created-by-cordure"}
 :adapter-calls ["not-created-by-cordure"]
 :receipt-id nil
 :intent-id nil
 :valid true}
```

因此，“entity-based inspection”只是把 raw authority 从 API 参数移动到了一个可由调用者伪造的 State
entity，并没有形成可信 provenance。

#### 合同冲突

- [架构 25.6](code-as-data-architecture-v0.2.zh.md#L2425) 明确规定物理信息必须通过显式 `inspect!` Intent
  获取 Receipt；
- [I5 Durable-before-effect](code-as-data-architecture-v0.2.zh.md#L2472) 要求任何边界操作前有持久 Intent；
- [I6 Complete Attribution](code-as-data-architecture-v0.2.zh.md#L2476) 要求 Process、Intent 和 Receipt 有完整
  归属；
- [A9](assumption-ledger-v0.3.zh.md#L19) 以及第八轮澄清明确把 Supervisor inspection 纳入 fenced physical
  effect。

#### 影响与验收条件

S9-5 重新打开。修复至少需要：

1. Process external-ref 只能由 trusted start Receipt 派生，公开 status command 不能设置 raw ref；
2. inspect 前验证 Process/Lease 的完整 Receipt/Intent/adapter/domain/resource/Fence provenance；
3. 每次物理 inspect 都创建 durable Intent，并记录成功、失败或不确定 Receipt；
4. Adapter result 在进入 State/返回 Supervisor 前执行 exact durable representation gate；
5. 影子 Process、stale Process、错误 Receipt、错误 domain、错误 Fence 和 restart 后 provenance 缺失均应在
   Adapter 前零调用拒绝。

### S10-3 — P1：late-command 的错误 Token 在 reserve 拒绝前已经持久污染 parent

#### 根因

[`application/deliver-command-result!`](../src/ca/jhuo/cordure/application.clj#L49) 从迟到结果中取出 Recovery
Token，并先通过内部 admission 创建 late Recovery，然后调用 executor。

[`kernel/assert-recovery-parent-admission!`](../src/ca/jhuo/cordure/kernel.clj#L871) 对 late Command 检查 Command
和 Run、Generation、Activation 及 lifecycle，却没有在 admission 阶段检查每个 Token 的 Intent 是否等于
Command 的 `:intent/id`。`decide-recovery-plan` 在存在 `:parent/admission` 时只执行 admission 检查，不执行
token-specific current-authority 检查。

错误 Token 直到 `reserve-step` 调用
[`assert-recovery-current-authority!`](../src/ca/jhuo/cordure/kernel.clj#L815) 才因 Intent 不同而失败。此时：

- `:recovery/planned` 已写入 Journal；
- Command 的 `:late-recovery/id` 已指向该 Recovery；
- 真实正确的 Token 无法用相同 Recovery ID 替换；
- Supervisor 后续重试 reserve 仍会得到同一 parent-authority 错误；
- State 仍被 `valid-state?` 判为有效。

#### 确定性反例

为 completed Command A 提交同 Generation 下 Intent B 的真实 Token：

```clojure
{:error/type :recovery/parent-authority
 :adapter-calls 0
 :late-link :late-s10-cmd-a
 :recovery-status :pending
 :token-intent [:recovery-source-intent :s10-token-b]
 :parent-intent :s10-intent-a
 :valid true}
```

#### 影响与验收条件

该路径没有执行错误物理 effect，但会产生 durable 不可推进 workflow，破坏 E6/E8 的有限收敛要求。
修复至少需要：

1. admission 在产生任何 Event 前验证全部 Token 与 late Command 的 Intent、Receipt、Generation、Activation、
   adapter、domain、resource、Fence；
2. validation 与 parent link 必须在同一 Kernel decision 中原子完成；
3. malformed 历史 Recovery 必须进入 sanitized durable Manual，或被显式迁移，而不是永久 pending；
4. `valid-state?` 拒绝 Command Intent 与 Token Intent 不一致的 late Recovery；
5. 增加“错误 Token 零 Event/零 offset 变化”和“restart 后可用正确 Token 正常清理”Gate。

### S10-4 — P1：Cons/LazySeq 与 Unicode normalization 使 durable representation 不闭合

#### 根因 A：Cons 不是可安全遍历的已实现值

[`canonical/list-edn-classes`](../src/ca/jhuo/cordure/canonical.clj#L144) 将 `clojure.lang.Cons` 列入普通 EDN
白名单，并注释为“fully realized Cons”。但 Cons 只保证当前 cell 已构造，不保证 rest 不是 LazySeq：

```clojure
(cons :head (lazy-seq (host-effect!) (list :tail)))
```

[`canonical/edn-value?`](../src/ca/jhuo/cordure/canonical.clj#L162) 对 Cons 调用 `every?`，会实现其惰性尾部。
独立探针结果：

```clojure
{:class "class clojure.lang.Cons"
 :before 0
 :edn? true
 :after-edn 1
 :strict? false}
```

[`coordinator/submit-command-core!`](../src/ca/jhuo/cordure/coordinator.clj#L316) 使用普通 `assert-edn!`，
[`journal/prepare-batch`](../src/ca/jhuo/cordure/journal.clj#L21) 也使用普通 `assert-edn!`。因此 MemoryJournal
会接受这个值并持久保存已实现后的 Cons，而 FileJournal 的
[`stable-payload-bytes`](../src/ca/jhuo/cordure/journal.clj#L78) 使用 strict gate，最终拒绝同一个命令。

实测 MemoryJournal：

```clojure
{:effects 1
 :reply {:status :recorded}
 :offset-before 7
 :offset-after 9
 :stored-class "class clojure.lang.Cons"
 :valid true}
```

FileJournal 同一输入：

```clojure
{:effects 1
 :error/type :kernel/non-strict-edn
 :offset-before 3
 :offset-after 3}
```

这同时否定“host code 零执行”和“不同 Journal 实现具有同一 admission 语义”两项要求。

#### 根因 B：canonical normalization 改值，但 FileJournal 要求原值 round-trip

[`canonical/canonical-value`](../src/ca/jhuo/cordure/canonical.clj#L15) 将 String 转为 NFC。FileJournal 编码后
又要求 decoded value 与原 value 用 `=` 相等。对分解形式 `"e\u0301"`：

```clojure
{:unicode-input "é"
 :canonical "\"é\""
 :equal-after-read false}
```

MemoryJournal 不经过 stable payload round-trip，因而接受原始分解字符串；FileJournal 则抛出
`:journal/encoding-roundtrip`。同一 Kernel command 的可接受性取决于 Journal backend。

#### 影响

- S9-3 的 metadata/固定 printer 原始轨迹保持关闭，但“稳定 Journal 编码”整体重新打开；
- S9-6 的 host Number 原始轨迹保持关闭，但“command/request/events/reply exact EDN gate”整体重新打开；
- 破坏 E1/E7：不同合法部署 backend 对相同输入产生不同持久历史；
- 破坏 A13/A15 的 authenticate-before-interpret 与固定 canonical representation；
- hostile LazySeq 可以在最终拒绝或持久化前执行 application host code。

#### 修复与验收条件

1. 不受信边界使用同一个非求值 strict representation gate；不能通过遍历 Cons 来判断它是否安全，最简单的
   v0.3 策略是排除所有 Cons；
2. Coordinator、MemoryJournal、FileJournal、checkpoint、compaction 与 restart 使用同一 admissible value
   set，不能由 backend 再追加更窄条件；
3. 明确 Unicode 合同：要么 admission 前把 String 规范化并把规范化值作为 State 值，要么 canonical encoding
   保留原 String；不能一边改变值一边要求原值 round-trip；
4. 增加 Memory/File differential property，比较 reply、offset、State root、reload 结果与 host-effect 次数；
5. 对 Cons+LazySeq、decomposed Unicode、metadata、custom comparator、host Number 和 hostile printer bindings
   建立同一矩阵 Gate。

### S10-5 — P1：正常 Lease release 的非法 Adapter result 会重复执行物理 effect

#### 根因

[`dispatcher/execute-release!`](../src/ca/jhuo/cordure/dispatcher.clj#L382) 的顺序是：

1. 将 release Intent 标记 dispatched；
2. 调用 `adapter/recover!`；
3. 根据返回状态构造 release Receipt；
4. 在 try/catch 外调用 `record-receipt!`。

当 Adapter 已执行物理删除，但返回包含 `(Object.)` 等非 durable 值的 map 时，Receipt 可以暂时携带这个值；
随后 `record-receipt!` 的 Coordinator EDN Gate 抛出 `:kernel/raw-handle`。这个异常发生在 effect 之后，且没有
生成 sanitized terminal Receipt 或 durable Manual：

- Lease 保持 `:releasing`；
- Intent 保持 `:dispatched`；
- Receipt ID 不存在；
- Supervisor/调用者重试会再次调用 Adapter。

#### 确定性反例

生产 DomainBound Adapter 每次 release 都执行计数，并返回
`{:status :recovered :host (Object.)}`：

```clojure
{:first-error :kernel/raw-handle
 :second-error :kernel/raw-handle
 :adapter-calls 2
 :lease-state :releasing
 :intent-state :dispatched
 :receipt-id nil
 :valid true}
```

该问题不同于第八轮已经修复的 Recovery executor invalid-result Gate；这里走的是普通 physical Lease release
路径。A12 的幂等假设不能把非法 result 解释为可无限自动重试，因为 effect 是否成功已经无法从这个 result
可靠判定。

#### 影响与验收条件

- S9-4 的 domain 传递本身保持关闭，但 normal release 的 terminal convergence 仍开放；
- 破坏 E6：系统可无限重复同一个 effect 而不进入有限终态；
- 破坏 E8：effect 已发生但没有持久恢复证据；
- 与[假设账本第八轮澄清](assumption-ledger-v0.3.zh.md#L47)“非法 Adapter result 必须 durable Manualize 并终结
  reservation”冲突。

修复至少需要：

1. Adapter 返回后立即执行 strict result gate，不允许非法值进入 Receipt/hash/State；
2. 非法 result 以 sanitized evidence 原子写入 release-blocked/Manual 终态，并消费当前 attempt；
3. 不能将该状态作为普通 transient failure 自动重复 effect；后续只能通过明确 operator/reconcile 协议推进；
4. execute、release、reconcile、recover、inspect 的 result contract 使用同一闭合策略；
5. 增加非法 result 连续调度两次仍只有一次 Adapter 调用，以及 restart 后保持 Manual 的 Gate。

## 4. 已确认有效的第九轮修复

本报告不撤销以下局部正面证据：

### 4.1 S9-1 原始 result/complete 控制反例已关闭

内部 Recovery session、reservation/result/completion 闭合检查能够拒绝第九次报告指定的无 reservation、
nil-attempt、Manual-after-complete 等直接控制面伪造。对应定向测试通过。

本文 S10-1 和 S10-3 指出的是更外层的 subject/object binding 与 admission 原子性，不是重新复现原始
session bypass。

### 4.2 S9-2 的 free-floating 与 current Fence 窄义反例已关闭

没有 durable parent 的真实 Token 已不能直接建立 Recovery；parent link 和 current Generation Fence 会在
reserve/effect 前重验。本文反例使用的是“真实但错误对象的 parent/token 组合”，说明仍缺少 ownership
closure，而不是 parent 完全不存在。

### 4.3 S9-3 的 metadata 与固定 printer 原始反例已关闭

metadata 会被递归拒绝；FileJournal frame、checkpoint 与 compaction 已使用稳定 printer/bytes 路径。本文
新增问题是普通/strict EDN 值域不一致以及 NFC 改值，不否定 metadata 修复本身。

### 4.4 S9-4 的 DomainBound release domain 传递已关闭

正常合法 result 路径会从 Kernel Lease/Intent authority 派生 domain，production Adapter 收到
`:production`。本文 S10-5 针对同一路径在非法 result 下的收敛，不是 domain 丢失。

### 4.5 S9-7 authority-first startup 保持关闭

错误 bootstrap authority 下 hostile Catalog LazySeq 的 body 调用次数为零；production startup 在 Catalog
collection 求值前完成 Journal authority reconciliation。本轮没有找到该原始 Gate 的反例。

## 5. S9 Gate 复核矩阵

| Gate | 第九轮主张 | 第十次复核结论 | 原因 |
|---|---|---|---|
| S9-1 | session/reservation/result/completion 闭合 | 窄义保持关闭 | 原始伪造被拒绝；parent-object substitution 属于 S10-1 |
| S9-2 | durable parent 与 current Fence | **重新打开** | parent 存在但可绑定错误 Process/resource；active Production 可作为 abort Candidate |
| S9-3 | metadata 拒绝与稳定编码 | **重新打开** | Cons/LazySeq 与 Unicode 导致 Memory/File admission 分裂 |
| S9-4 | DomainBound release domain | domain 子项保持关闭 | 合法结果传递正确；非法 result 的 finite convergence 仍开放 |
| S9-5 | Kernel entity inspection | **重新打开** | Process entity 可伪造，inspect 无 durable Intent/Receipt |
| S9-6 | command/request/events/reply exact EDN | **重新打开** | 普通 Gate 接受并执行带 LazySeq 尾部的 Cons |
| S9-7 | production authority-first startup | 保持关闭 | 错误 authority 下 Catalog LazySeq 零求值 |

因此不能把 S9-1～S9-7 整体标记为“实施者本地条件化关闭”。可以保留各窄义原始轨迹的关闭状态，但
项目级 Gate 必须以本文新增反例为准。

## 6. 对论文同等效果主张的影响

### 6.1 当前不能成立的结论

- **E1/E7 durable determinism**：MemoryJournal 与 FileJournal 对 Cons 和 Unicode 的 admission/round-trip
  不一致；
- **E3 isolation**：一个 Process 的 stop 可以删除另一个 Intent 的资源；
- **E5 authority closure**：影子 Process 可以把 raw external-ref 提升为 inspection authority；
- **E6 finite progress**：错误 late Recovery 永久 pending，非法 release result 可无限重复 effect；
- **E8 recovery equivalence**：Recovery Token 没有闭合到父实体拥有的具体对象，effect 后非法 result 也没有
  terminal durable evidence；
- **E9 Candidate/Production isolation**：active Production Generation 可进入 Candidate abort Recovery 路径。

### 6.2 仍然有效的局部证据

- pure `decide`/`evolve` 与 Journal replay 主结构没有在本轮出现新的直接反例；
- exact Coordinator writer、checkpoint anchor、Catalog bootstrap authority、Broker revision/fence 等既有修复
  在本轮未发现回归；
- 191/1732 CI、soak 与 chaos 证明 generator 已覆盖的正常主流程保持稳定；
- 第九轮六项原始回归全部通过，说明本次 findings 是相邻合同缺口，不是既有修复被简单回滚。

因此，当前证据仍支持“设计方向与正常工作流接近论文同等效果”，不支持“已经可以替代论文本身的内核
设计”。

## 7. 建议修复顺序

### 第一阶段：关闭错误外部 effect/read（P0）

1. 建立统一的 `EffectSubject`/provenance closure：parent、Intent、Receipt、Token、adapter、domain、resource、
   Generation、Activation、Fence 必须指向同一 subject；
2. Process start 原子持久化 provenance，Process stop 从 State 加载唯一 Token；
3. Transition 原子绑定且只接受真实 Candidate lifecycle；
4. inspection 使用 Receipt-backed entity，并恢复显式 inspect Intent/Receipt；
5. 把 subject/object substitution 约束加入 `valid-state?` 和独立 Journal/effect oracle。

### 第二阶段：关闭 durable poison 与表示分裂（P1）

1. late-command 在 admission append 前完成全部 Token/Command provenance 校验；
2. Coordinator 与所有 Journal backend 统一使用同一 non-evaluating strict data gate；
3. 明确 Cons 与 Unicode canonicalization 的版本化合同；
4. 建立 Memory/File/checkpoint/compaction/restart differential suite。

### 第三阶段：统一 Adapter result 的 terminal contract（P1）

1. 所有 effect API 在返回后立即验证 result；
2. 非法 result 统一进入 sanitized durable Manual/release-blocked；
3. 禁止自动重复已返回但无法证明成功/失败的 effect；
4. 覆盖 fail-once、invalid-once、invalid-always、crash-before/after-return 与 restart 矩阵。

## 8. 独立验证结果

### 8.1 第九轮定向回归

独立运行：

```text
host-number-is-rejected-before-code-executes
recovery-result-and-complete-require-consumed-reservation
free-floating-authentic-recovery-has-zero-effects
metadata-and-hostile-printer-bindings-cannot-corrupt-durability
domain-bound-release-and-entity-inspection-reload-kernel-authority
production-startup-authenticates-before-catalog-seq
```

结果：

```text
6 tests, 36 assertions
0 failures, 0 errors
```

这些结果证明第九轮指定轨迹已修复，不覆盖本文新增的 wrong-object Token、影子 Process、late-command
pre-admission、Cons/LazySeq、Unicode differential 和 normal release invalid-result 轨迹。

### 8.2 完整 CI、JAR 与静态检查

```text
clojure -T:build ci
191 tests, 1732 assertions
0 failures, 0 errors
JAR: target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar

clj-kondo --lint src test reference-paper-model/src
0 errors, 0 warnings

git diff --check
passed
```

### 8.3 Soak 100

```text
valid-state? true
quiescent? true
journal/offset 1304
final live generations/roots/blobs: 1/1/1
final obligations/pending/manual/borrowers/processes: 0/0/0/0/0
elapsed: 43896.430921 ms
report: validation-report:sha256:f38724036fe29b7d6edd731292d4da0acd3b65b4d8530515291af8e90aa862da
```

### 8.4 Chaos 100

参数：`seed = 20260818`。

```text
valid-state? true
quiescent? true
journal/offset 1762
final live generations/roots/blobs: 1/1/1
final obligations/pending/manual/borrowers/processes: 0/0/0/0/0
candidate failures/cutovers/rollbacks/timeouts/restarts/worker crashes/provider failures:
14/86/17/29/9/7/5
elapsed: 80050.440096 ms
report: validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43
```

这些绿色结果是有效正面证据，说明已覆盖的正常主工作流没有回归。它们也同时说明当前 generator 没有
生成“同 Generation 的错误资源 Token substitution”、影子 Process provenance、Cons+LazySeq、Unicode
backend differential 或 normal release invalid-result 重复 effect。

## 9. 下一轮统一退出条件

下一轮至少需要同时满足：

1. Process、Transition、late Command 的 Recovery Token 均唯一闭合到 parent 自己的 Intent、Receipt、adapter、
   domain 与 external resource；同 Generation 的其他真实 Token 也必须在 Adapter 前拒绝；
2. Process stop 不接受 raw Token；Process external-ref 不能由公开 status command 注入；
3. active/retained/revoked Production Generation 不能作为 Candidate abort subject；
4. inspection 只接受 Receipt-backed entity，且每次调用具有 durable Intent 与 terminal Receipt；
5. late-command wrong Token 在 admission 前零事件拒绝，Journal offset、Command link 与 Recovery map 均不变；
6. Coordinator、Memory/File Journal、checkpoint、compaction 与 restart 对 durable representation 的接受集合完全
   一致，并在任何 host code 求值前拒绝非法值；
7. Cons+LazySeq 的 effect 计数为零；Unicode normalization 合同明确且跨 backend/restart 一致；
8. normal release 收到非法 result 后只有一次 Adapter 调用，并 durable 收敛到 Manual/release-blocked；
9. `valid-state?` 和独立 Journal/effect oracle 可以检测 wrong-object recovery、影子 Process、late poison、
   backend divergence 与 repeated effect；
10. 本文全部反例 Gate、现有定向回归、完整 CI、JAR、lint、`git diff --check`、soak、chaos 全绿，证明义务、
    refinement、假设账本和实施状态同步后，再进入 R9 目标环境验证及未参与实现者 L5 复核。

建议新增至少以下回归测试：

```text
candidate-abort-rejects-active-production-generation-before-effect
process-stop-rejects-authentic-token-for-different-resource
process-inspection-requires-receipt-backed-provenance-and-durable-intent
late-command-rejects-wrong-intent-token-before-plan-append
cons-with-lazy-tail-is-rejected-with-zero-evaluation
memory-and-file-journal-admit-identical-canonical-values
decomposed-unicode-has-identical-backend-and-restart-semantics
invalid-release-result-manualizes-without-repeating-effect
```

任何一项缺失，都只能标记为“原始局部反例已修复”或“条件化关闭”，不能声明 S9-1～S9-7 已整体关闭，
也不能声明已经达到论文同等效果。

## 10. 最终判定

第九轮修复不是无效工作：Recovery session/reservation/result closure、free-floating parent rejection、current
Fence、metadata rejection、stable payload bytes、DomainBound release domain、raw inspection API removal、host
Number gate 和 authority-first startup 都有真实实现与回归证据。191/1732 CI、JAR、lint、soak 和 chaos 也
全部绿色。

但当前仍存在两个 P0：真实 Process 可以使用另一个真实 Token 删除错误资源；可伪造的 Process entity 可以
重新获得任意外部 inspection authority，且 inspection 没有 durable Intent/Receipt。另有三个 P1：错误 late
Token 会在拒绝前持久污染 Recovery、Cons/Unicode 使 durable backend 语义分裂，以及 normal release 的非法
result 会无限重复物理 effect。

所以，截至本代码基线：

> **第十次复核未通过。S9-2、S9-3、S9-5、S9-6 重新打开；S9-1、S9-4、S9-7 仅保留本文明确的
> 窄义关闭结论。项目仍是面向论文同等效果的实现原型，不能声明已达到论文同等效果，也不能把 R9/L5
> 视为唯一剩余工作。**

本文仅新增复核报告，没有修改源代码、测试或既有实施/证明文档；当前工作树中的其他修改仍属于实施者，
并保持未提交状态。

## 11. 实施者修复记录（2026-08-18）

第十轮 S10-1～S10-5 的确定性反例已转为生产约束和回归 Gate；以下是实施者本地关闭，不授予独立 L5：

- S10-1：running Process 的 effect subject 只能由 trusted start Receipt 原子绑定，持久化 Intent、Receipt、
  Token、adapter、domain、external-ref、Generation、Activation 与 Fence commitment；stop 从 Process State
  重载唯一 Token，调用者参数只能作为一致性断言。同 Generation 的其他真实 Token 在 drain、Recovery plan
  和 Adapter 前拒绝。Transition abort 只接受 `candidate/ready/failed` Generation，active Production 零事件拒绝；
- S10-2：公开 Process status command 不再接受 raw external-ref/provenance。inspection 先验证 Lease acquisition
  或 Process start 的完整 trusted Receipt closure，再持久创建 inspection Intent、dispatch，最后记录成功或失败
  Receipt；Adapter result 在返回 State/Supervisor 前经过 strict durable gate；
- S10-3：late-command Recovery admission 在产生 Event 前验证全部 normalized Token 的 Intent 等于 Command
  Intent；Command link 与 Recovery plan 仍在同一 Kernel decision 中原子写入，wrong Token 保持 offset、link 和
  Recovery map 不变；
- S10-4：`clojure.lang.Cons` 从所有 durable EDN 值域移除，普通与 strict Gate 现在接受同一 exact class set，
  且拒绝 Cons 时不遍历 LazySeq 尾部。String canonicalization 改为保留原始 code points，canonicalizer version
  升为 2；Memory/File Journal、checkpoint、compaction 与 restart 使用同一值域及 round-trip 合同；
- S10-5：execute/reconcile/release/inspect 的 Adapter result 都在边界返回后立即 strict validate。normal release
  的非法 result 会写入 sanitized durable Manual/release-blocked 状态；再次调度在 Adapter 前拒绝，不重复 effect。

`valid-state?` 增加 Process start provenance、Process/Recovery subject ownership、late Token/Command closure；
fresh-JVM Recovery DAG 改用能拥有多个资源的 Candidate Transition parent，单个 Process 不再被测试 fixture
授予无关对象 authority。

最终验证：`clojure -T:build ci` 为 197 tests、1770 assertions、0 failures / 0 errors，并生成
`target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar`；clj-kondo 为 0 error/0 warning，`git diff --check` 通过。
soak 100 为 valid/quiescent，report
`validation-report:sha256:c69f53e6f04d0279dacaa293005b77f93771faef1d704ad47cc452218e60edc5`；
chaos 100（seed `20260818`）同样 valid/quiescent，report
`validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43`。

因此 S10-1～S10-5 可标记为“实施者本地条件化关闭”。R9 目标环境验收、未参与实现者 L5、跨进程 writer
lease、真实 Adapter/容器及 OS/凭证/网络隔离证据仍 pending；发布声明继续保持“面向论文同等效果的实现原型”。
