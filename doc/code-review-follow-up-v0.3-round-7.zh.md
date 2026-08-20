# Cordure v0.3 第七次修复后代码复核报告

状态：**未通过；第六轮原有定向反例已修复且回归测试通过，但相邻公开路径仍存在三个 P0、四个 P1 确定性反例。S6-1–S6-6 不能保持整体关闭；R9 与未参与实现者 L5 仍 pending，但不是当前唯一阻塞项**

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
- [第六次修复后复核报告](code-review-follow-up-v0.3-round-6.zh.md)
- [修复任务 v0.3](code-review-remediation-tasks-v0.3.zh.md)

> 本文复核第六次报告末尾“Round-6 follow-up 实施者修复记录”及其对应代码。第六次报告及其
> 实施记录保留为历史证据；当前独立复核判定以本文为准。本文没有修改被复核代码、测试或既有
> 证明文档，也不构成未参与实现者 L5 签署。

## 1. 总体结论

第六轮修复确实关闭了上一份报告中列出的原始反例：

- Coordinator submit、close、restart 已在同一 Journal writer fence 下串行化，并校验 State offset；
- Dispatcher 的已知 effect 入口已统一执行 capability 与 active epoch 鉴权；
- active Generation drain 后，独立 Journal fold 已清除陈旧 active pointer/root；
- Candidate abort 已把 Recovery record 与 Transition 引用放入同一 durable batch；
- trusted Catalog restart 已在 resolver/compiler/Var 使用前检查 authority/root/preimage；
- 对应证明、refinement、假设和实施状态文档已同步到第六轮声明。

上述九个第六轮定向测试独立运行全部通过；完整 CI、JAR、lint、soak 和 chaos 也都通过。因此，本报告
保留“第六轮原始轨迹已经修复”这一正面结论。

但是，把检查范围扩展到同一公开 API 的可复制值、checkpoint 信任建立、Recovery 效果路径、真实
retry 边界、非空 Recovery graph、全部 progress timeout kind，以及 Catalog 原始输入求值顺序后，仍能
构造七条确定性反例：

1. `Coordinator` 是可复制的公开 record；复制 runtime 并替换 State atom 后仍共享 writer epoch，能够
   绕过原对象 State 并写入 Journal。关闭 trusted runtime 后，公开 raw `coordinator` 还可以重新认领
   已受信 Journal；
2. 调用者可以伪造位于当前 Journal offset 的 checkpoint，并把其中自带的 Catalog/bootstrap authority
   作为验证该 checkpoint 自身的依据，令 live State 与 Journal replay 分裂；
3. Candidate abort、stop-process 和公开 Recovery executor 仍可绕过 Dispatcher capability/effect lock，
   使用调用者提供的 Adapter 产生并持久接受外部效果；
4. Recovery retry fuel 在 Adapter 调用之后才校验。fuel 耗尽后，外部效果仍可在每次 retry/restart 中
   无限重复，而 durable attempt 不再前进；
5. Candidate abort 所谓“完整 Recovery preimage”没有闭合 token preimage。崩溃重启后缺 token 时，
   Transition 会进入 Manual，但 Recovery 仍保持 pending，系统不能静止；
6. `:drain` 会被 progress scanner 和 `decide` 接受为 timeout kind，但 Kernel evolve 与独立 oracle 都
   没有该分支；同一 timeout command 会永久抛出并重试；
7. Catalog exact-root 在严格 EDN 检查和 authority 拒绝之前，对调用者输入执行 `vec`、排序和 canonical
   hash；恶意 LazySeq 因而可以在错误 authority 下先执行宿主效果或造成无限求值。

这些反例不依赖云 Provider、目标环境时序或私有 Var 调用；它们位于当前本地公开调用面。由此，不能
接受“本地实现项已经全部关闭，仅剩 R9/L5”的发布判断。

截至本基线，更准确的项目级结论仍是：

> 面向论文同等效果的实现原型；尚未成为已验证的替代内核。

## 2. 复核方法与证据边界

本轮沿用以下最小证据原则：

- 原定向测试通过，证明对应具体轨迹已修复；不自动量化为相邻公开入口也安全；
- authority 必须绑定不能由普通数据复制或重建的主体，并且必须在宿主求值或外部效果之前验证；
- checkpoint 中的内容可以证明自身内部一致，但不能在没有外部锚点时证明自己属于目标 Journal；
- retry 的有限性按外部效果执行次数判断，而不是只按成功写入 Journal 的 result 次数判断；
- crash consistency 按每个 durable prefix 检查。仅在调用栈中存在的 token、closure 或 Adapter 不属于
  可重放 preimage；
- timeout/event inventory 必须在 producer、`decide`、Kernel evolve、独立 Journal fold 和 observable
  projection 五侧闭合；
- `valid-state?`、`quiescent?`、CI、soak 和 chaos 是被覆盖轨迹上的正面证据，不能反驳未被生成器覆盖
  的确定性公开反例；
- 只重新打开被新反例直接击中的 Gate。S2-2、S2-4A、S2-6 的原有本地证据继续保留。

本报告按 MU/最小更新原则区分“已验证的局部性质”与“尚未成立的普遍声明”。工程结论置信度约为
0.99（doxa），但不是形式证明或独立 L5。仓库指令要求命中条件时调用 `$consult-expert`；当前会话
没有可用的对应 skill/tool，因此本报告没有把专家复核计入证据。

## 3. Findings

### S7-1 — P0：Coordinator writer authority 可复制，raw restart 可认领受信 Journal

#### 根因

[`Coordinator`](../src/ca/jhuo/cordure/coordinator.clj#L12) 是公开 `defrecord`，其字段都是普通可复制值。
[`active-writer?`](../src/ca/jhuo/cordure/coordinator.clj#L41) 判断 registry 中的 `:runtime/epoch` 是否与
runtime 携带的 epoch 相同，却不绑定 `Coordinator` 实例本身。调用者可以对合法 runtime 执行 `assoc`，
替换 `:state` atom，同时保留 epoch、active atom、Journal 和 lock；复制品继续通过 writer gate。

此外，[`claim-unowned-journal!`](../src/ca/jhuo/cordure/coordinator.clj#L48) 允许公开 raw
[`coordinator`](../src/ca/jhuo/cordure/coordinator.clj#L154) 认领任何当前没有 active writer 的 Journal。
它无法区分“从未建立信任的新开发 Journal”和“trusted runtime 刚刚关闭的受信 Journal”。因此，
部署 authority 只保护 `trusted-coordinator` 的那次构造，不能保护后续 writer ownership。

#### 可执行轨迹 A：复制 runtime 绕过 State 一致性

从合法 runtime 复制 record，只把 State atom 换成当前快照的新 atom，再通过公开
`submit-command!` 写入：

```clojure
{:forged-equals-replay true,
 :forged-offset 4,
 :original-equals-replay false,
 :journal-offset 4,
 :original-offset 2,
 :forged-valid true,
 :original-valid true,
 :reply {:status :recorded},
 :active-original true}
```

复制品和 replay 都到 offset 4，原始 active runtime 仍停在 offset 2；两侧 `valid-state?` 都为真。
这说明 writer registry 只绑定了可复制 epoch 数据，没有绑定唯一 State owner。

#### 可执行轨迹 B：raw restart 认领受信 Journal

关闭合法 trusted runtime 后，把同一 Journal 直接交给公开 raw `coordinator`，再追加 audit：

```clojure
{:reply {:status :recorded},
 :raw-active true,
 :audit [{:source :unauthenticated-raw-restart}],
 :valid true,
 :replay-equal true,
 :catalog-trust-root? true}
```

raw runtime 没有提交 bootstrap secret，却取得受信 Journal 的 writer authority。replay 相等只说明这次
越权写入被完整记录，不说明写入者有权。

#### 影响

- S6-1 和第五轮 writer fencing 结论重新打开；
- E1、L3、M2 重新打开；
- A1 的“同 JVM 单 writer”仍不是 Kernel 强制性质；
- 后续所有依赖唯一 live State/Journal owner 的 refinement 都只能条件化。

#### 修复要求

1. active registry 必须绑定不可复制的 opaque runtime capability 或精确返回对象 identity，而不是只绑定
   record 中可复制的 epoch/atom；
2. submit 必须验证当前调用对象、State owner、Journal writer capability 三者是同一个登记主体；
3. raw `coordinator` 只能写入可证明全新的 dev Journal，或默认返回永久 inert/read-only runtime；
4. 已存在 trusted bootstrap/catalog history 的 Journal，任何重新取得 writer authority 的路径都必须
   重新提交并验证部署 authority；
5. 加入 record copy、State atom replacement、close 后 raw restart 和并发 handoff 回归。

### S7-2 — P0：伪造 checkpoint 可替换 Catalog/bootstrap authority，并令 live/replay 分裂

#### 根因

[`restore-state`](../src/ca/jhuo/cordure/coordinator.clj#L137) 接受调用者给出的 checkpoint State 和 offset，
但没有验证该 checkpoint 的 state root、schema、offset 与目标 Journal 中某个 durable checkpoint record
相锚定。

随后 [`trusted-coordinator`](../src/ca/jhuo/cordure/coordinator.clj#L298) 从恢复出的 State 读取
`persisted` trust root，并用它验证本次提交的 secret/Catalog。也就是说，checkpoint 内携带的 authority
被用来认证 checkpoint 自己，形成循环信任。

#### 可执行轨迹

在已有 trusted Journal 的当前 offset 上构造 checkpoint State，写入攻击者 Catalog、bootstrap
commitment 和 exact-set root，再用匹配的攻击者 secret/Catalog 启动公开 `trusted-coordinator`：

```clojure
{:journal-offset 4,
 :old-active false,
 :new-active true,
 :live-catalogs ("catalog:sha256:3b692acd..."),
 :replay-catalogs nil,
 :live-valid true,
 :replay-valid true,
 :live-equals-replay false,
 :reply {:status :recorded}}
```

live State 接受攻击者 Catalog，纯 Journal replay 不包含该 Catalog。两侧仍分别满足内部 invariant。

#### 影响

- S6-1 的 restart/State offset 结论和 S6-5 的 Catalog trust 结论同时重新打开；
- E1、E5、L2、L3、M2、M5 需要降级；
- A1、A13 不能覆盖由未锚定 checkpoint 建立的 authority；
- `≃A` 与 `≃P` 在 restart 后均无保证。

#### 修复要求

1. checkpoint 必须由 Journal 中的 durable checkpoint event/root/offset 锚定，或由 retained Journal prefix
   重建出的 bootstrap authority 单独认证；
2. 验证顺序必须是：确认 checkpoint schema 和严格 EDN 形状，验证 Journal identity/offset/state root，
   再应用 suffix，最后验证 Catalog/bootstrap authority；
3. 不得使用 checkpoint 内声明的 authority 来认证该 checkpoint 自身；
4. restart 完成前强制比较 live State、完整 replay State 和 boundary observable；
5. 对伪造 current-offset checkpoint、旧 checkpoint、跨 Journal checkpoint 和 root mismatch 加回归。

### S7-3 — P0：Recovery/abort 绕过 Dispatcher capability 与 effect lock

#### 根因

[`abort-candidate!`](../src/ca/jhuo/cordure/lifecycle.clj#L565) 虽接收 Dispatcher，但在执行 Recovery 时
直接抽取 `(:adapters intent-dispatcher)` 并传给 Recovery executor，没有先检查 Dispatcher capability、
active epoch 或 Journal effect fence。顶层 facade 还公开导出了该函数。

[`stop-process!`](../src/ca/jhuo/cordure/lifecycle.clj#L722) 具有相同的 raw Adapter 下沉路径。
[`execute-recovery!`](../src/ca/jhuo/cordure/recovery.clj#L77) 本身也是公开函数，并在没有 Dispatcher
authority 的情况下直接调用 [`adapter/recover!`](../src/ca/jhuo/cordure/recovery.clj#L107)。

因此，第六轮对 `dispatch-intent!`/`reconcile-intent!` 的前置鉴权是真实修复，但没有覆盖所有能产生
Adapter 效果的公开路径。

#### 可执行轨迹 A：公开 abort 使用无权 Dispatcher

对合法 Candidate 构造公开三参数、无 trusted capability 的 Dispatcher，并放入计数 Adapter，再调用
公开 `abort-candidate!`：

```clojure
{:effects 1,
 :result {:transition/id :public-abort-t, :status :aborted},
 :transition :aborted,
 :generation :released,
 :recovery :completed,
 :valid true,
 :quiescent true}
```

无权 Adapter 不仅被调用，结果还被 durable 接受为合法、静止的终态。

#### 可执行轨迹 B：直接调用公开 Recovery executor

```clojure
{:calls 1,
 :result [[:attacker-token {:external-effect :performed}]],
 :recovery-status :completed,
 :valid true}
```

攻击调用不需要 private Var 或反射。复核中使用私有 fixture helper 只用于构造合法前置状态，不是攻击
动作的一部分。

#### 影响

- S6-2、S2-1、A9、E1、E8、M2、M4 重新打开；
- “所有公开 effect API 都受 Dispatcher capability 保护”的文档声明不成立；
- 外部效果与 Journal authority 的线性化点仍不完整。

#### 修复要求

1. `recover!`、`inspect!`、`execute!`、`reconcile!` 等所有 Adapter 能力都必须通过同一个 trusted effect
   executor；
2. executor 必须绑定 Dispatcher capability、runtime epoch、固定 Adapter registry、Journal writer/effect
   fence 和 durable idempotency key；
3. Lifecycle、Supervisor、stop-process、late-result cleanup 和 Candidate abort 不得从可伪造 Dispatcher
   record 中抽取 raw adapter map；
4. 无权、closed、stale 和并发 close 的所有公开入口都必须在 Adapter 零调用时拒绝；
5. 若保留低层 Recovery API，应使其 namespace private/internal，且参数要求不可伪造的 effect capability。

### S7-4 — P1：Recovery fuel 在外部效果之后校验，可无限重复效果

#### 根因

[`execute-recovery!`](../src/ca/jhuo/cordure/recovery.clj#L77) 先从当前 State 计算 attempt，随后调用
Adapter；只有 Adapter 返回后才提交 `:recovery/step-result`。Kernel 在处理 result command 时才检查
attempt 是否超过 retry 上限。

一旦 durable attempt 到达上限，下一次调用仍会执行 Adapter，然后 result 被 Kernel 以
`:recovery/retry-exhausted` 拒绝。由于拒绝不会推进 durable attempt，后续每次调用都能重复同一外部
效果，形成无界执行。

#### 可执行轨迹

对 `retry/max = 3` 的失败 Adapter 连续调用五次：

```clojure
{:adapter-calls 5,
 :errors ({:n 0, :message "effect-failed"}
          {:n 1, :message "effect-failed"}
          {:n 2, :message "effect-failed"}
          {:n 3, :error/type :recovery/retry-exhausted}
          {:n 4, :error/type :recovery/retry-exhausted}),
 :durable-attempt 3,
 :retry/max 3,
 :status :failed,
 :quiescent false}
```

attempt 4 和 5 的 Adapter 效果已经发生，但 durable attempt 仍是 3。restart 或 Supervisor retry 可以
无限重复这一模式。

#### 影响

- S2-3、E6、E8、L11、M4、M6 重新打开；
- A8/A12 的有限预算只约束 result admission，没有约束真实效果执行次数；
- soak/chaos 的静止结果不能代表耗尽边界，因为生成器没有持续调用已耗尽的 Recovery。

#### 修复要求

1. 在外部效果之前，原子持久化 next-attempt reservation 并消耗 fuel；
2. reservation 必须携带稳定 idempotency key、dispatch epoch 和状态，例如
   `reserved → dispatched → observed → finalized`；
3. crash 后先以相同 key reconcile/query，不得直接生成新 effect attempt；
4. fuel 已耗尽时，任何路径都不得调用 Adapter；
5. 并发 Supervisor、restart-before-result、Adapter throw 和 result append failure 都要有差分测试。

### S7-5 — P1：Recovery preimage 未闭合 token，缺失 token 后 Recovery 永久 pending

#### 根因

第六轮已把 `:recovery/planned` 与 Transition 的 `:aborting` 引用放入同一 event batch，修复了
“Transition 引用不存在 Recovery record”的原始崩溃前缀。

但 [`kernel.clj`](../src/ca/jhuo/cordure/kernel.clj#L884) 所验证的 Recovery identity 只包含 Recovery ID、
Generation ID、Activation ID、Lease IDs 和 graph；graph 节点依赖的真实 recovery token preimage 或
不可变 token reference 并不在该闭包中。Lifecycle 接收的 `recovery-tokens` 仍可只存在于进程调用栈。

restart 后，Supervisor 把 State token 与可选 runtime token 合并；token 缺失时捕获 Recovery 错误，再把
Transition durable Manualize。然而 Recovery record 自身仍是 `:pending`。progress scanner 会继续把任何
非 completed、非 manual 的 Recovery 视为 pending obligation。

#### 可执行轨迹

在 `:transition/abort-admitted` 后崩溃，Recovery graph 非空且 token 只存在于调用栈；restart 时不提供
token：

```clojure
{:crashed? true,
 :transition :manual-reconciliation,
 :recovery {:status :pending},
 :manual [{:kind :transition-abort,
           :reason :recovery-did-not-complete}],
 :errors [{:kind :recovery,
           :error {:error/type :recovery/missing-token}}],
 :quiescent false,
 :valid true}
```

State 合法，Transition 已人工接管，但 Recovery obligation 永久保留。

#### 影响

- S6-4、S2-3、E6、L11、M6 重新打开；
- “原子持久化完整 Recovery preimage”目前只对 record 引用闭合，不对可执行 graph 闭合；
- Manual takeover 没有覆盖真正占用 progress borrower 的 Recovery 记录。

#### 修复要求

1. graph 每个节点必须引用 State 中不可变、可重放的 token ID，或把规范化 token preimage durable
   持久化；
2. invariant 应校验 token 与 generation/lease/catalog/runtime/fence/handler 的完整绑定；
3. 缺 token、token root mismatch 或 handler 不可用时，Recovery 本身必须进入 durable Manual，且其
   borrower/obligation 按明确合同移交；
4. quiescence 应明确 Manual Recovery 是否终止自动进展，而不是仅依赖 Transition Manual；
5. 对非空 graph 的每个 durable append prefix 做 fresh-JVM crash/replay 测试。

### S7-6 — P1：`:drain` timeout 被生产但无法 evolve，独立 oracle 也缺分支

#### 根因

[`pending-obligations`](../src/ca/jhuo/cordure/progress.clj#L27) 会为 draining Generation 生成
`{:kind :drain}` obligation，timeout command inventory 也包含 `:drain`。

[`kernel/decide`](../src/ca/jhuo/cordure/kernel.clj#L2688) 接受 `:progress/timeout` 的 `:drain` kind，并产生
`:progress/timed-out` event；但 [`kernel/evolve`](../src/ca/jhuo/cordure/kernel.clj#L3595) 的 kind case
没有 `:drain` 分支。独立 Journal fold 的 progress timeout interpreter 同样没有该分支。

这不是单纯 oracle 漏字段，而是生产 command 已被 decide 接受后，Kernel 自身也无法应用 event。

#### 可执行轨迹

对 draining Generation 运行默认/manual timeout：

```clojure
{:error-class "class java.lang.IllegalArgumentException",
 :message "No matching clause: :drain",
 :offset-unchanged true,
 :status :draining,
 :valid true,
 :quiescent false,
 :commands [{:command/type :progress/timeout,
             :kind :drain,
             :id :drain-timeout-g,
             :now 1}],
 :state-unchanged true}
```

logical-time driver 下一轮会重新产生同一 command，并永久失败。

#### 影响

- S6-3 的原始 active-pointer 修复仍成立，但“drain observable 完整”整体声明重新打开；
- S2-3、S2-4B、E6、E7、L11、L12、M1、M6 重新打开；
- quiescent corpus 没有覆盖所有 pending-obligation kind 的 timeout 终态。

#### 修复要求

1. 为 drain timeout 明确定义 cancel、manual、revoke 或其他终态语义；
2. 在 decide、Kernel evolve、独立 fold 和 boundary projection 中实现相同合同；
3. 按语义同步 Generation、Activation、route/root authority、Fence、borrower 和 Manual record；
4. 建立完整的 `pending-obligation-kind × timeout-policy` 差分矩阵；
5. 对每种 kind 删除 Kernel/oracle 分支做 mutation test，证明测试能检测缺失。

### S7-7 — P1：Catalog 在 EDN/auth 检查前求值调用者 LazySeq

#### 根因

[`trusted-coordinator`](../src/ca/jhuo/cordure/coordinator.clj#L298) 先执行：

```clojure
(vec (sort-by ... catalogs))
(catalog-trust-root-id catalogs)
```

之后才调用 `canonical/assert-edn!` 并比较 persisted authority/root。
[`canonical-edn`](../src/ca/jhuo/cordure/canonical.clj#L47) 和 `content-id` 会递归遍历 sequence，并最终
`pr-str`。因此，调用者可把 side-effecting 或无限 LazySeq 放入 Catalog 原始输入，在错误 secret/root
被拒绝前触发宿主求值。

第六轮“错误 authority 不会调用 resolver/compiler/Var”测试仍然成立，但没有覆盖进入 resolver 之前的
集合规范化和 canonical hash。

#### 可执行轨迹

在已有 trusted Journal 上，提交错误 secret 和含 side effect 的 LazySeq Catalog：

```clojure
{:effects-before-reject 1,
 :error/type :kernel/raw-handle,
 :message "Value contains a non-EDN host handle",
 :expected-auth? false,
 :journal-offset 2}
```

LazySeq body 已执行一次，随后才因 host handle 被拒绝；无限 LazySeq 则可造成 pre-auth DoS。

#### 影响

- S6-5、S2-5、A13、E5、M5 重新打开；
- authenticate-before-interpret 目前只覆盖 resolver/compiler/Var，不覆盖输入规范化和 hash；
- checkpoint authority 替换问题与此问题相互独立，必须分别修复。

#### 修复要求

1. 原始输入必须先通过不触发惰性遍历的严格容器形状检查，例如要求 vector/map/set 等持久数据结构，
   明确拒绝 LazySeq、Iterator、IFn、Var 和其他 host handle；
2. 在任何 `vec`、`sort-by`、canonical hash、resolver 或 compiler 前，对原始输入完成严格 EDN 检查；
3. 只有通过形状/EDN gate 后才计算 exact-set root 和 authority commitment；
4. wrong-authority 测试应证明 LazySeq body、resolver、compiler、Var 均为零调用；
5. 增加无限序列、chunked seq、带副作用 comparator/key 和超大输入的预算测试。

### S7-8 — P1：证明与实施文档继续把被反例击中的 Gate 标为关闭

第六轮同步文档在当时基线上如实记录了实施者判断；这些历史记录可以保留。但当前代码反例出现后，
以下现行状态不能继续作为最新结论：

- [假设账本](assumption-ledger-v0.3.zh.md) 中 A1、A9、A13；
- [证明义务](proof-obligations-v0.3.zh.md) 中 E1、E5、E6、E7、E8，以及 L3、L11、L12；
- [Refinement 论证](refinement-argument-v0.3.zh.md) 中 writer/effect authority、有限进展和 independent
  oracle 完整性段落；
- [实施状态](implementation-status-v0.3.zh.md) 中 M1、M2、M4、M5、M6 及“仅剩 R9/L5”的当前态表述。

修复代码 Gate 后，应把这些文档更新为与新测试、假设边界和证据强度一致的状态。历史 Round-6 实施
记录应继续明确标为历史快照，不需要篡改其原始时间点结论。

## 4. Gate 重新定级

| Gate | 第七次复核判定 | 直接依据 |
|---|---|---|
| S6-1 | **重新打开，P0** | 可复制 Coordinator authority；raw restart；伪造 checkpoint |
| S6-2 | **重新打开，P0** | abort/stop/public Recovery 绕过 Dispatcher capability |
| S6-3 | **重新打开，P1** | 原 drain pointer 轨迹已修复，但 drain timeout 在 Kernel/oracle 缺分支 |
| S6-4 | **重新打开，P1** | Recovery record 原子存在，但 graph 未闭合 durable token preimage |
| S6-5 | **重新打开，P0/P1** | checkpoint 可替换 authority；Catalog 在鉴权前求值 LazySeq |
| S6-6 | **重新打开，P1** | 现行证明/状态文档与新反例不一致 |
| S2-1 | **重新打开，P0** | 无权 Recovery/abort 可产生外部效果 |
| S2-2 | **继续本地关闭** | 本轮未击中 Generation release retry 的既有证据 |
| S2-3 | **重新打开，P1** | post-effect fuel、missing token、drain timeout 破坏有限进展 |
| S2-4A | **继续本地关闭** | 本轮未击中 desired-state CAS/ABA 的既有证据 |
| S2-4B | **重新打开，P1** | `:drain` timeout fold 不完整 |
| S2-5 | **重新打开，P0/P1** | checkpoint trust replacement 与 pre-auth Catalog 求值 |
| S2-6 | **继续本地关闭** | 本轮未击中 Broker revision CAS/ABA 的既有证据 |
| R9 | **pending** | 目标环境验收尚未提供 |
| 未参与实现者 L5 | **pending** | 本文不是独立 L5；且本地 P0/P1 应先关闭 |

“继续本地关闭”只表示本轮没有发现推翻对应局部性质的新反例，不等于授予论文级证明或发布级签署。

## 5. 对证明义务、假设与里程碑的影响

### 5.1 Safety / Effect obligations

- **E1 重新打开**：可复制 writer、raw restart、伪造 checkpoint 和 Recovery effect bypass 都能破坏唯一
  authority/effect ordering；
- **E5 重新打开**：checkpoint 可循环认证自身，Catalog 原始输入在 auth 前被求值；
- **E6 重新打开**：耗尽后效果仍可重复，missing-token Recovery 永久 pending，drain timeout 永久失败；
- **E7 重新打开或至少条件化**：独立 interpreter 没有覆盖已生产的 drain timeout event；
- **E8 重新打开**：无权 Recovery 可以执行 Adapter，且 retry budget 在 effect 后检查。

### 5.2 Liveness / refinement obligations

- **L2 需要补审**：checkpoint replay 必须有 Journal 外部锚点，不能只验证内部 hash；
- **L3 重新打开**：同 JVM 单 writer 仍能被 record copy/raw restart 绕过；
- **L11 重新打开**：Recovery fuel 和 token closure 不能保证有限收敛；
- **L12 重新打开**：drain timeout 的 producer/Kernel/oracle 不闭合。

### 5.3 Assumption ledger

- **A1** 必须从“同一进程、同一 Journal 对象强制单 writer”降级，直到 exact runtime identity 和
  trusted restart ownership 被内核强制；
- **A9** 不能继续表述为覆盖所有公开 effect API；
- **A13** 应扩展为“任何集合规范化、hash、resolver/compiler/Var 和 Adapter 前均完成 authority/strict
  EDN 检查”，并补 checkpoint 外部锚定假设；
- **A8/A12** 必须明确预算约束的是 effect dispatch，而不是事后 result admission。

### 5.4 实施里程碑

- **M1** 因 progress kind/event interpreter 不完整而降级；
- **M2** 因 writer/checkpoint/Recovery authority 边界而降级；
- **M4** 因未经授权 Recovery effect 与 post-effect fuel 而降级；
- **M5** 因 checkpoint trust replacement 和 pre-auth Catalog 求值而降级；
- **M6** 因有限进展、静止和 oracle 完整性反例而降级。

## 6. 建议修复顺序

1. **先关闭 writer/checkpoint 两个 P0。** 把 writer authority 绑定到不可复制的 exact runtime capability；
   禁止 raw runtime 认领历史 trusted Journal；建立 Journal-anchored checkpoint 验证。
2. **统一所有 effect 入口。** Recovery、abort、stop、late cleanup、Supervisor 与 Dispatcher 使用同一
   trusted executor 和 Journal effect fence，不再传递 raw adapter map。
3. **把 attempt reservation 放到 effect 前。** durable 消耗 fuel、记录 dispatch idempotency key，再允许
   Adapter 调用；耗尽后 Adapter 必须零调用。
4. **闭合 Recovery executable preimage。** graph、token、handler、resource identity 和 fence 都进入
   durable closure；缺项时 Manualize Recovery 本身。
5. **补齐 drain timeout 语义。** producer、decide、evolve、independent fold、observable 和 mutation
   corpus 同步闭合。
6. **前移 Catalog strict-data gate。** 原始输入在任何遍历、排序、hash 或宿主解析前验证；再处理 exact
   root 和 authority。
7. **同步文档与状态。** 重新定级 E/L/A/M，保留历史实施记录但不能把它当当前关闭证据。
8. **最后执行 R9/L5。** 本地确定性 Gate 全部关闭后，再做目标环境长跑和未参与实现者签署。

## 7. 必须新增的确定性回归

至少需要下列测试；命名可按仓库约定调整，但反例语义不能削弱：

```text
coordinator-record-copy-cannot-share-writer-authority
raw-coordinator-cannot-claim-previously-trusted-journal
forged-checkpoint-cannot-replace-bootstrap-or-catalog-root
checkpoint-state-must-be-anchored-to-journal-root
untrusted-abort-candidate-cannot-call-recovery-adapter
public-recovery-executor-requires-trusted-effect-capability
untrusted-stop-process-cannot-call-recovery-adapter
recovery-attempt-fuel-is-consumed-before-adapter-call
exhausted-recovery-never-invokes-adapter
concurrent-recovery-attempts-share-one-durable-reservation
abort-recovery-graph-is-closed-over-durable-tokens
missing-recovery-token-manualizes-recovery-and-quiesces
drain-timeout-has-kernel-and-independent-fold-semantics
every-pending-obligation-kind-has-timeout-differential
catalog-input-is-strict-edn-before-root-hash
wrong-authority-does-not-realize-lazy-catalog-input
```

测试应同时断言：Adapter/host effect 调用次数、Journal offset、live/replay equality、independent boundary
observable、`valid-state?`、`quiescent?`、borrower/obligation/Manual 集合，以及 restart 后相同结果。只断言
异常类型或最终 State 不足以关闭这些 Gate。

## 8. 独立验证结果

### 8.1 第六轮定向回归

独立运行以下九个第六轮测试：

```text
stale-coordinator-is-fenced-and-state-offset-drives-journal-cas
close-coordinator-serializes-with-in-flight-submit
append-before-state-publication-restarts-from-the-durable-head
every-dispatcher-effect-entrypoint-checks-authority-before-adapter
dispatcher-and-coordinator-close-serialize-with-in-flight-reconcile
active-drain-retain-journal-fold-clears-root-observable
abort-admission-atomically-persists-recovery-and-survives-crash-prefix
referenced-missing-recovery-is-durably-manualized
catalog-authority-is-checked-before-runtime-resolution
```

结果：

```text
9 tests, 73 assertions
0 failures, 0 errors
```

这证明第六轮报告列出的原始轨迹已经修复，不证明本报告新增的相邻反例不存在。

### 8.2 完整 CI 与静态检查

```text
clojure -T:build ci
168 tests, 1574 assertions
0 failures, 0 errors
JAR: target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar, 137K

clj-kondo --lint src test reference-paper-model/src
0 errors, 0 warnings

git diff --check
passed
```

### 8.3 Soak 100

```text
valid-state? true
quiescent? true
final live generations/roots/blobs: 1/1/1
final obligations/pending/manual/borrowers/processes: 0/0/0/0/0
elapsed: 44386.450866 ms
report: validation-report:sha256:807b724345952c8a7a0008496d5f760e8a1841cab6d856e9e6dd4b3714a5ea27
```

### 8.4 Chaos 100

参数：`seed = 20260817`。

```text
valid-state? true
quiescent? true
final live generations/roots/blobs: 1/1/1
final obligations/pending/manual/borrowers/processes: 0/0/0/0/0
candidate failures/cutovers/rollbacks/timeouts/restarts/worker crashes/provider failures:
14/86/17/28/9/7/5
elapsed: 75849.103925 ms
report: validation-report:sha256:256937a2fb1b7396d77a2abc916137644b5a5c2ecbf2007a73cc9afdcb3fe2b2
```

这些工程验证结果全部有效并应保留。它们说明主生成轨迹稳定、静止且无 lint/build 回归；新增反例说明
当前生成器和测试矩阵还没有覆盖若干公开边界。

## 9. 下一轮统一退出条件

下一轮不能只以“新增测试绿色”或“完整 CI 绿色”关闭；至少需要同时满足：

1. Coordinator record copy、State atom replacement、旧 runtime、raw restart 都不能取得或共享受信
   Journal writer authority；
2. checkpoint 的 State/root/offset/Journal identity 有不可由 checkpoint 自身伪造的 durable 锚点，且
   forged/old/cross-Journal checkpoint 在 live State 激活前被拒绝；
3. 所有公开 Adapter effect API 使用同一不可伪造 capability、active epoch 和 Journal effect fence；
4. 无权、closed、stale、并发 close 的 abort/recovery/stop/reconcile 路径均证明 Adapter 零调用；
5. Recovery attempt/fuel 在 effect 前 durable reservation，耗尽、并发和 restart 均不能增加效果次数；
6. 非空 Recovery graph 对 token/handler/resource authority 完全 durable 闭合，缺失项令 Recovery 自身
   durable Manual，并满足明确的 quiescence 合同；
7. 每个 pending obligation kind 和 timeout policy 在 producer、decide、evolve、independent fold、
   observable 五侧都有差分与 mutation 证据，特别包括 `:drain`；
8. Catalog 原始输入在任何遍历、排序、hash、resolver/compiler/Var 前完成 strict EDN 与 authority gate，
   wrong authority 对 LazySeq/host payload 保持零求值；
9. 证明义务、refinement、假设账本和实施状态只在上述代码 Gate 关闭后同步升级；
10. 定向反例、完整 CI、JAR、lint、`git diff --check`、soak、chaos 全绿后，再完成 R9 目标环境验证和
    未参与实现者 L5 复核。

任何一项缺失，都只能标记为“局部反例已修复”或“条件化关闭”，不能声明已经达到论文同等效果。

## 10. 最终判定

第六轮修复不是无效工作：原 stale-writer、Dispatcher reconcile、active drain pointer、missing Recovery
record 和 resolver-before-auth 轨迹均已被真实修复，168/1574 CI、JAR、lint、soak 与 chaos 也全部绿色。

但当前仍有三个 P0 边界：可复制/可重新认领的 writer authority、未锚定 checkpoint 的循环认证，以及
绕过 Dispatcher 的 Recovery effect。另有四个 P1 边界：effect 后才消耗 retry fuel、Recovery token
preimage 不完整、drain timeout interpreter 不完整、Catalog 在 strict-data/auth 前求值。它们分别破坏
单写者安全、恢复信任、effect authority、有限进展、崩溃闭包和独立等价 oracle。

所以，截至本代码基线：

> **第七次复核未通过。S6-1–S6-6 不能保持整体关闭；项目仍是面向论文同等效果的实现原型，不能
> 声明已达到论文同等效果，也不能把 R9/L5 视为唯一剩余工作。**

本文仅新增复核报告，没有修改源代码、测试或既有实施/证明文档；当前工作树修改仍未提交。

## 11. 实施者修复记录（2026-08-17）

本轮报告列出的 S7-1–S7-7 已按统一退出条件实施：exact writer identity、Journal-anchored checkpoint、
统一 trusted Recovery effect executor、effect 前 durable reservation、Recovery token executable closure、
`:drain` timeout 总语义以及 authenticate-before-strict-shape-before-interpret Catalog gate 均已进入生产代码。

确定性证据：

```text
Round-7 targeted: 7 tests, 77 assertions
Full suite: 175 tests, 1645 assertions
0 failures, 0 errors
CI/JAR: passed
clj-kondo: 0 errors, 0 warnings
git diff --check: passed
soak 100: valid-state=true, quiescent=true, final obligations/borrowers/manual=0
chaos 100 seed 20260817: valid-state=true, quiescent=true,
  final obligations/borrowers/manual=0
```

soak report：`validation-report:sha256:f38724036fe29b7d6edd731292d4da0acd3b65b4d8530515291af8e90aa862da`；
chaos report：`validation-report:sha256:256937a2fb1b7396d77a2abc916137644b5a5c2ecbf2007a73cc9afdcb3fe2b2`。

回归还修复了测试源中一个既有括号错误；该错误曾使若干 Round-6 `deftest` 被嵌套而未由 runner 收集。
修复后它们恢复为顶层测试并包含在上述完整计数中。

这是实施者本地关闭记录，不改写报告的历史复核结论，也不授予独立 L5。R9 目标环境验证、跨进程
writer lease、真实 Adapter/容器证据和未参与实现者复核继续 pending。
