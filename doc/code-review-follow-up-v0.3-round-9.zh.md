# Cordure v0.3 第九次修复后代码复核报告

状态：**未通过；第八轮 S8 定向反例的原始轨迹均已修复并通过回归，但扩展到相邻公开控制面、
durable parent authority、正常 DomainBound release、持久化编码和 authenticate-before-interpret 组合路径后，
仍存在三个 P0、四个 P1 确定性反例。S8-1、S8-2、S8-3、S8-8、S8-9 重新打开，S8-6 仅保持原始轨迹
关闭；S8-4、S8-5、S8-7 保持本地关闭。R9 与未参与实现者 L5 仍 pending，但不是当前唯一阻塞项**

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
- [第八次修复后复核报告](code-review-follow-up-v0.3-round-8.zh.md)
- [修复任务 v0.3](code-review-remediation-tasks-v0.3.zh.md)

> 本文复核第八次报告末尾“实施者修复记录”及其对应代码。第八次报告和实施记录保留为历史证据；
> 当前复核判定以本文为准。本文只新增复核报告，没有修改源代码、测试或既有证明/状态文档，也不
> 构成未参与实现者 L5 签署。

## 1. 总体结论

第八轮修复包含多项真实且可独立复现的改进：

- `recover-token!` 已改为只接收 Recovery、token 和 attempt 身份，并在 Adapter 调用前从 State 重载
  active reservation 与 durable token；
- public Coordinator 已拒绝直接 `:recovery/plan`、nested abort 和 checkpoint anchor；
- Recovery token 已闭合到唯一 trusted Receipt/Intent 的 Generation、Activation、domain、Fence、
  external resource 和可选 Lease；
- checkpoint anchor、State、schema、trust root 的创建与启动校验已经收紧；
- 非法 Adapter result 会写入 sanitized durable Manual，并终结当前 reservation；
- Candidate abort fail-once 与 Supervisor continuation 的原始反例可以收敛；
- Supervisor inspection 已进入 Dispatcher writer/effect fence，close 会等待已进入的 inspect；
- strict EDN 已使用精确 JVM 类型白名单，FileJournal checksum 也改为覆盖实际写入的 payload bytes。

第八轮列出的 11 个核心定向测试独立运行全部通过，完整 CI、JAR、lint、soak 和 chaos 也全部通过。
因此，本文保留“第八轮原始反例已经修复”这一局部结论。

但是，把复核面扩展到同一公开 Dispatcher 的控制命令、Recovery 的当前用途授权、正常生产 release、
带 metadata 的闭合 EDN 值、ambient printer bindings、全局 admission gate 之前的 content hashing、
production startup 的 Catalog 预检，以及 inspect 参数 provenance 后，可以构造七条新的确定性反例：

1. 持有合法 Dispatcher 的调用者可以在没有 reservation、没有 Adapter effect 的情况下伪造
   `:recovery/step-result`，随后把 Recovery 标记为 completed；
2. 一个来源真实但没有 durable parent workflow 授权的 Recovery plan，可以删除 active Production
   Generation 的外部资源；
3. FileJournal 可以确认一个 batch 已持久化，但 fresh reload 因 metadata/ambient printer 生成的不可读
   payload 而截断这个已确认 batch；
4. 正常 `release-lease!` 把缺少 domain 的 Recovery Token 交给 production DomainBoundAdapter，导致
   合法物理 release 必然失败；
5. Dispatcher inspection 虽然已有 capability 和 writer fence，但仍接受调用者自报的 adapter、domain
   与 external-ref，可以检查 Kernel State 中不存在的任意外部对象；
6. Coordinator 在全局 EDN barrier 前对 Kernel events 做 content hash，恶意 host Number 会在最终拒绝前
   执行；
7. production `start-runtime!` 在 bootstrap authority 校验前对 `trusted-catalogs` 调用 `seq`，错误 secret
   仍会触发 LazySeq 求值。

前三项直接破坏 Recovery admission、Candidate/Production effect authority 或 acknowledged durability，
属于发布阻断级 P0。后四项破坏正常释放活性、inspection provenance 或 authenticate-before-interpret，
属于 P1。它们均通过本地公开调用链确定性复现，不依赖目标云环境、真实 Provider、private Var 或反射。

截至当前基线，更准确的项目级结论仍是：

> 面向论文同等效果的实现原型；尚未成为已验证的替代内核。

## 2. 复核方法与证据边界

本轮沿用 MU/最小更新原则，并特别区分以下概念：

- Receipt/Intent/Token **来源真实**，不等于该 Token **此刻获准执行**；当前用途还必须由 durable parent
  workflow、生命周期状态与 current fence 授权；
- Dispatcher capability 证明调用者进入可信边界，不等于该调用者可以任意驱动 Recovery 内部状态机；
- effect 前有 reservation，不等于 effect 后的 `step-result` 可以在没有该 reservation 时被接受；
- domain 字段存在于 Intent，不等于实际传入 `recover!` 的 token/envelope 已携带权威 domain；
- inspection 经过 writer lock，不等于调用者自报的 external-ref 具有 Kernel provenance；
- checksum 覆盖实际 bytes，只证明 bytes 未变化，不证明这些 bytes 是确定、完整且 EDN 可读的编码；
- exact host-class whitelist 若忽略 metadata，仍允许 host handle 通过值的侧带通道进入 printer；
- 最终拒绝 host value，不等于满足“任何 hash、sort、print、resolver 或 Journal 操作前零求值拒绝”；
- `valid-state?`、`quiescent?`、CI、soak 和 chaos 只证明已生成轨迹上的性质，不能反驳生成器未覆盖的
  确定性组合反例。

本报告对下述反例存在性的工程判断置信度约为 0.99（doxa）；它不声称穷尽全部反例，也不是形式证明。
仓库指令要求命中条件时调用 `$consult-expert`，但当前环境没有提供对应 skill/tool，所以本轮没有把外部
专家意见计入证据，R9/L5 继续保持 pending。

## 3. Findings

### S9-1 — P0：Recovery result/complete 控制面可绕过 durable reservation

#### 根因

[`dispatcher/submit-recovery-command!`](../src/ca/jhuo/cordure/dispatcher.clj#L98) 是公开 `defn`。只要持有
合法 Dispatcher，调用者就可以提交 `:recovery/reserve-step`、`:recovery/step-result`、
`:recovery/complete` 或 `:recovery/manual`，并获得 private Coordinator ingress 的全部权限。

[`kernel/decide-recovery-step-result`](../src/ca/jhuo/cordure/kernel.clj#L983) 读取 reservation 后只比较：

```clojure
(= (:attempt reservation) (:attempt command))
```

当 reservation 不存在且 command 显式提供 `:attempt nil` 时，比较结果为真。该路径没有要求：

- reservation 必须存在；
- reservation status 必须是 `:reserved`；
- attempt 必须为正整数且等于 active reservation；
- Recovery 必须处于允许接收结果的状态；
- graph predecessors 已完成；
- result 必须对应一次实际进入 Dispatcher effect executor 的调用。

[`kernel/decide-recovery-complete`](../src/ca/jhuo/cordure/kernel.clj#L970) 只检查 required token IDs 是否都出现在
`:step-results` 中，也不要求 Recovery 正处于 `:in-progress`、所有结果来自已消费 reservation，或者
Recovery 尚未进入 durable Manual。因此，伪造 step-result 之后可以直接完成 Recovery；同一路径还可把
Manual Recovery 重新变回 `:in-progress` 再 completed。

#### 确定性反例

先创建具有 trusted Receipt/Intent provenance 的合法 Recovery plan，但不 reserve、不调用 Adapter；随后
通过公开 Dispatcher 控制入口提交 `step-result` 和 `complete`：

```clojure
{:fake-reply {:recovery/id :s9-fake-r
              :token/id :step
              :status :succeeded}
 :complete-reply {:recovery/id :s9-fake-r
                  :status :completed}
 :adapter-calls 0
 :recovery-status :completed
 :reservation nil
 :step-result {:forged true}
 :valid true
 :quiescent true}
```

这不是单纯缺少测试；当前 State 与 invariant 实际接受了“零 effect、零 reservation、completed Recovery”
这一轨迹。它破坏 L3 admission soundness、E1 状态保持、E6 finite exits 和 E8 边界恢复对应关系。

#### 必须修复

- 不再把通用 Recovery command submission 暴露给持有普通 Dispatcher 的调用者；使用 command-specific
  内部 capability，或把 executor 收窄为不可由 application namespace 调用的内部边界；
- `step-result` 必须要求唯一 active reservation、`:reserved` status、正整数 exact attempt、允许的
  Recovery 状态和已完成 graph predecessors；
- success/failure result 必须消费同一个 reservation；没有 reservation 时无论 attempt 是否为 nil 都拒绝；
- `complete` 只允许从合法 `:in-progress` 状态进入，且每个 required result 都能闭合到实际 reservation；
- durable Manual 必须是自动执行的 terminal 状态，离开它只能经过单独、显式、持久化的 operator protocol。

### S9-2 — P0：无 durable parent 的真实 Recovery Token 可删除 active Production 资源

#### 根因

[`recovery/execute-recovery!`](../src/ca/jhuo/cordure/recovery.clj#L111) 在合法 Dispatcher 下可以创建任意新的
Recovery plan。[`kernel/decide-recovery-plan`](../src/ca/jhuo/cordure/kernel.clj#L809) 已经验证 token 唯一
来自 trusted Receipt/Intent，并检查 Generation、Activation、Lease manifest、domain 和 fence 字段，
但没有验证 Recovery 的**当前用途授权**：

- 没有 durable parent kind/id；
- 没有证明 parent Transition 正处于 `:aborting`；
- 没有证明 Process 正处于 `:stopping`；
- 没有证明 late-result cleanup 对应同一个 Command/Run；
- 没有限制 Recovery Generation 必须处于与 parent workflow 相容的生命周期状态；
- 没有在 admission/effect 时要求 token Intent fence 等于 current Generation fence。

此外，plan 先建立含 current Generation fence 的 `authoritative`，随后又在 token authority 中以
`(:fence intent)` 覆盖该字段。retained Generation reactivation 后，旧 Intent/Receipt token 因此仍可携带
旧 fence 被持久化并执行；`recover-token!` 只检查 reservation identity，DomainBoundAdapter 只检查 domain，
两者都不会重新比较 current Generation fence。

#### 确定性反例

使用 active Production Generation 中真实、trusted Receipt/Intent 的 Recovery Token，不创建 Transition、
Process stop、late cleanup 或其他 durable parent，直接调用公开 Recovery executor：

```clojure
{:result [[:step {:status :recovered}]]
 :adapter-calls 1
 :external-present false
 :active-generation :s9-active-g
 :generation-status :active
 :recovery-status :completed
 :valid true
 :quiescent true}
```

外部资源已经被删除，但 Kernel 仍认为对应 Generation active，且 State 继续 valid/quiescent。可信来源只能
证明“该 Token 曾由合法 effect 产生”，不能证明“任何持有 Dispatcher 的代码现在都可以执行补偿”。

这直接重新打开 S8-2/S8-3、A9 durable provenance、E8 `≃A` 和 E9 Candidate/Production noninterference。

#### 必须修复

每个 Recovery record 必须持久化并由 Kernel 校验不可伪造的 parent provenance。例如：

- Candidate abort：`:parent/type :transition`，parent status 必须为 `:aborting`，且 candidate Generation、
  Recovery Generation、Activation 与 token 全部一致；
- Process stop：parent Process 必须仍处于 stopping/cleanup 状态，external-ref、Lease 和 Generation 一致；
- late result：parent Command/Run 必须匹配真实 Receipt，且该 late-result cleanup 尚未消费；
- Generation/Lease release：parent release workflow 必须存在并处于允许该 token step 的状态。

在 plan、reserve 和 effect 三处都应重验 parent 状态与 current Generation fence。不能把通用 Dispatcher
capability 或“token 来源真实”当作 parent authorization。

### S9-3 — P0：metadata 与 ambient printer 可导致 acknowledged FileJournal batch 丢失

#### 根因

[`canonical/edn-value?`](../src/ca/jhuo/cordure/canonical.clj#L151) 和
[`canonical/strict-edn-value?`](../src/ca/jhuo/cordure/canonical.clj#L190) 使用精确 scalar/collection class 白名单，
但只递归检查 collection 的内容，不检查 `IObj` metadata。于是，一个值可以在 keys/values 上完全属于
闭合 EDN 类型，同时通过 metadata 携带任意 host object。

[`journal/prepare-batch`](../src/ca/jhuo/cordure/journal.clj#L21) 的 canonical hash 会移除 metadata，因而该 batch
通过 admission。随后 [`journal/encode-frame`](../src/ca/jhuo/cordure/journal.clj#L78) 对原始 batch 调用未绑定
printer 动态变量的 `pr-str`：

```clojure
(let [payload (.getBytes (pr-str batch) StandardCharsets/UTF_8)] ...)
```

当调用线程绑定 `*print-meta* true` 时，host metadata 被打印为 EDN reader 无法重建的 `#object[...]`。
checksum 正确覆盖了这些实际 bytes，但 fresh reload 在 `edn/read-string` 失败后把 frame 当作坏尾截断。
`*print-length*`、`*print-level*`、`*print-namespace-maps*` 等 ambient bindings 也可以改变原始编码。

[`journal/write-checkpoint!`](../src/ca/jhuo/cordure/journal.clj#L142) 同样使用未固定环境的原始 `pr-str`，具有
相同风险。代码中的 `canonical/canonical-edn` 已经绑定稳定 printer variables，但 Journal writer 没有复用
等价的稳定、可读 encoder。

#### 确定性反例

在普通 audit map 上附加 `{:host (Object.)}` metadata，并在 `*print-meta* true` 绑定内提交：

```clojure
{:edn-value? true
 :reply {:status :recorded}
 :offset-before 3
 :live-offset 5
 :reload-offset 3
 :live-audit 1
 :replay-audit 0
 :replay-valid true}
```

调用者已经收到成功，进程内 State 也前进到 offset 5，但 fresh FileJournal 静默截断该已确认 batch 并回到
offset 3。这直接违反 acknowledged durability、E1、E2、L1、L2 和 A15，也重新打开 S8-9。

#### 必须修复

- 数据边界递归拒绝任何 metadata，或在 admission 前显式、确定地 strip metadata；对内核合同更稳妥的
  选择是拒绝，使调用者不能用不可见侧带数据影响后续行为；
- Journal 和 checkpoint 使用唯一的 stable reader-roundtrippable encoder，并固定
  `*print-meta* false`、`*print-length* nil`、`*print-level* nil`、`*print-namespace-maps* false`、
  `*print-readably* true`；
- 一次生成 immutable payload bytes，再对同一组 bytes 计算 checksum 并写入；
- append 返回成功之前，最好对最终 bytes 做一次受限 reader round-trip/结构校验，证明 fresh reader 能恢复
  同一个 batch；
- compaction 必须复用完全相同的 encoder，不能形成另一套 frame 语义。

### S9-4 — P1：正常 DomainBound 物理 Lease release 缺少权威 domain

#### 根因

[`lifecycle/release-intent`](../src/ca/jhuo/cordure/lifecycle.clj#L170) 创建的 maintenance release Intent 没有
domain，其 payload 只包含 raw Recovery Token。Kernel 的 `:lease/plan-release` 会补齐 adapter、operation 和
workflow 字段，但仍没有从 acquisition Receipt/Intent provenance 派生 domain。

[`dispatcher/execute-release!`](../src/ca/jhuo/cordure/dispatcher.clj#L237) 最终把
`[:payload :recovery-token]` 原样传给 `adapter/recover!`。而
[`adapter/DomainBoundAdapter.recover!`](../src/ca/jhuo/cordure/adapter.clj#L53) 要求传入值自身包含允许的
`:domain`。因此正常 production wrapper 会在调用真实 Adapter 之前拒绝这个合法 release。

Generation release 的 Intent 虽然硬编码 `:domain :production`，实际传给 `recover!` 的仍然是 raw token；
而 Candidate 资源也不能一律假设 production domain。

#### 确定性反例

用 production DomainBoundAdapter 执行一个正常 receipt-backed physical Lease release：

```clojure
{:receipt/status :failed
 :receipt/error {:message "Adapter rejects Intent from another capability domain"
                 :error/type :adapter/domain-rejected}
 :adapter-calls 0
 :external-present true
 :lease-state :release-failed
 :intent-state :failed
 :valid true}
```

这破坏正常物理资源释放、E3 终态恢复、E6 finite progress 和 E8 boundary recovery；现有回归主要使用未
包装的 mock Adapter，因此未覆盖 production composition。

#### 必须修复

- 从 Lease 的 acquisition Receipt/Intent provenance 派生并持久化 authoritative domain；
- release Intent 和实际 `recover!` envelope 使用同一个 Kernel 派生 domain，不能依赖 caller token 或
  当前 Generation 状态猜测；
- production、candidate 两种 DomainBoundAdapter 的 standalone release、Generation release、retry、
  Supervisor continuation 都要增加真实差分测试。

### S9-5 — P1：公开 inspect 接受调用者自报的外部 authority

#### 根因

[`dispatcher/inspect-external!`](../src/ca/jhuo/cordure/dispatcher.clj#L138) 已经正确持有 exact Dispatcher
capability 与 writer lock，并经过 DomainBoundAdapter。但是其参数仍是：

```clojure
[dispatcher adapter-id domain external-ref]
```

adapter、domain 和 external-ref 全部来自调用者，没有根据 Lease ID、Process ID 或其他 Kernel entity
重新装载，也没有验证对象 lifecycle、Generation、Activation、Fence 或 durable inspection provenance。
调用者只要持有合法 production Dispatcher，就可以自报 `:production` 并检查任意 external-ref。

#### 确定性反例

让 Adapter 对任意引用返回一段外部 observation，并传入 State 中不存在的引用：

```clojure
{:result {:external-ref "not-present-in-kernel"
          :secret :visible}
 :adapter-calls ["not-present-in-kernel"]
 :journal-before 7
 :journal-after 7}
```

S8-8 的 close/inspect 并发原始反例已经关闭，但 A9 明确把 Supervisor inspection 纳入 effect alphabet；
“被 fence”与“有 provenance”是两个独立条件。因此 S8-8 只能算并发 fence 局部关闭，整体重新打开。

#### 必须修复

- inspection API 接收 entity kind/id，而不是 raw adapter/domain/external-ref；
- 在 writer lock 内从当前 State 重载对象、Adapter、domain、external-ref、Generation/Fence 与 lifecycle；
- 若只允许 Supervisor 调用，应使用独立 capability/private ingress，而不是普通 Dispatcher 的通用公开方法；
- 对 State 中不存在、已 released/revoked、跨 domain 或 stale fence 的对象执行 Adapter 零调用拒绝。

### S9-6 — P1：全局 EDN barrier 晚于 event content hashing

#### 根因

[`coordinator/submit-command-core!`](../src/ca/jhuo/cordure/coordinator.clj#L316) 的顺序是：

1. 用 request-key 查询 Journal/State；
2. 调用 `kernel/decide`；
3. 给 event 计算 content ID；
4. 调用 `kernel/validate-next-state`，其中才执行全局 command/event EDN barrier。

并非所有 `kernel/decide` case 都在构造 event 前执行 exact representation gate。例如 Transition plan 可以把
包含自定义 Number 的数据放入 event；Coordinator 随后在 `canonical/content-id` 中解释该值，直到
`validate-next-state` 才拒绝。request-key 自身也在任何 exact gate 前被用作 map/Journal lookup key。

#### 确定性反例

把具有可观察方法调用的自定义 Number 放入 Transition 数据：

```clojure
{:calls 1
 :error/type :kernel/raw-handle
 :offset-before 7
 :offset-after 7
 :transition-present false}
```

该反例没有写入 Journal，但 host code 已在最终拒绝前执行，违反 S8-9 要求的“任何 hash、排序、打印或
Journal append 前零求值拒绝”。

#### 必须修复

- 在 `submit-command-core!` 最前面、request-key lookup 和 `kernel/decide` 之前，对 command 和 request-key
  执行顶层 exact representation gate；
- Kernel 各 command case 仍保留局部结构/语义校验，全局 `validate-next-state` 也保留为冗余 barrier；
- 对 `kernel/decide` 返回的 raw events/reply，在计算任何 event/batch content ID 前再次做 strict EDN gate；
- 回归必须记录恶意对象调用次数为 0，而不仅是最终抛出 `:kernel/raw-handle`。

### S9-7 — P1：production startup 在 bootstrap authority 前求值 Catalog

#### 根因

[`supervisor/start-runtime!`](../src/ca/jhuo/cordure/supervisor.clj#L473) 在调用
`coordinator/trusted-coordinator` 之前执行：

```clojure
(when-not (seq trusted-catalogs) ...)
```

这会在 bootstrap secret、Journal trust root 和 Catalog exact-set authority 得到验证之前求值调用者提供的
LazySeq。`trusted-coordinator` 内部的 authority-first 与 strict-shape gate 因而无法保护生产公开入口。

#### 确定性反例

在已有 trusted Journal 上使用错误 bootstrap secret，并把 `trusted-catalogs` 设为带副作用 LazySeq：

```clojure
{:effects 1
 :error/type :catalog/trust-root-reconciliation
 :journal-offset 3}
```

Journal 没有被修改，但不可信 Catalog 已在 authentication 之前执行一次。这重新打开 A13 中
“restart 先比较 Journal authority，再执行零 LazySeq 求值 strict gate”的生产入口承诺。

#### 必须修复

- `start-runtime!` 在任何 Catalog access 前先验证 bootstrap authority；
- 用不遍历内容的 exact top-level class/shape predicate 检查 `trusted-catalogs` 是否是受支持的已实现容器，
  不得用 `seq` 判断；
- 将 authority-first、shape、exact-set root 与 reconciliation 顺序集中到一个可信 bootstrap 实现，避免
  Supervisor 和 Coordinator 各自建立不同的预检顺序；
- 增加 production `start-runtime!` 的 wrong secret + LazySeq/nested host object 零求值回归。

## 4. Gate 重新定级

| Gate | 第九轮判定 | 依据 |
|---|---|---|
| S8-1 durable reservation-bound Recovery effect | **重新打开** | direct effect 原轨迹已关闭，但 S9-1 可无 reservation 伪造 result/complete，并逃离 Manual |
| S8-2 private Recovery/nested-abort admission | **重新打开** | public Coordinator 拒绝有效，但普通 Dispatcher 的通用 Recovery control/executor 仍可创建无 parent plan |
| S8-3 Generation/Fence/domain/Lease/token closure | **重新打开** | S9-2 缺当前用途/parent/fresh-fence 授权；S9-4 正常 release domain 丢失 |
| S8-4 trusted checkpoint anchor | 保持本地关闭 | public anchor、trust/root/offset/hash 的原反例与定向测试通过；未发现新反例 |
| S8-5 checkpoint schema compatibility | 保持本地关闭 | future schema 在 State 使用前拒绝的定向轨迹通过；未发现新反例 |
| S8-6 invalid result durable Manual | **原始轨迹关闭，整体部分关闭** | 非法 Adapter result 已 Manualize；但 S9-1 可在无 reservation 下伪造 success，并把 Manual Recovery 重新完成 |
| S8-7 abort fail-once/Supervisor continuation | 保持本地关闭 | persisted normalized preimage 与第二次 continuation pass 的原始轨迹通过 |
| S8-8 Supervisor inspect effect fence | **重新打开** | close/inspect 线性化已关闭；S9-5 raw adapter/domain/ref 缺 Kernel provenance |
| S8-9 exact EDN/FileJournal bytes | **重新打开** | S9-3 metadata/ambient printer 丢 acknowledged batch；S9-6/S9-7 在最终 gate/auth 前执行宿主值 |

对更早结论的最小更新：

- S7-3 trusted effect ingress 因 S9-1、S9-2、S9-5 继续打开；
- S7-4 pre-effect reservation 的 Adapter 调用窄义成立，但 Recovery control-state admission 仍未闭合；
- S7-5 durable Recovery preimage 已持久化，当前缺口转为 parent/current-use/fresh-fence authorization；
- S7-7 Catalog 内部 strict gate 局部成立，但 production `start-runtime!` 前置 `seq` 仍违反零求值顺序；
- S2-1、S2-3、S2-5 继续受相应反例影响；
- R9 目标环境、跨进程 writer fencing、真实 Adapter/容器证据和未参与实现者 L5 继续 pending。

因此，实施状态、证明义务、Refinement 与假设账本中把 S8-1～S8-9 全部标为本地关闭，或把 R9/L5 表述
为唯一剩余工作，均与当前生产代码不一致。应在代码 Gate 修复后同步更新，不能用文档假设吸收这些本地
确定性反例。

## 5. 对证明义务与论文同等效果声明的影响

| Finding | 直接影响 |
|---|---|
| S9-1 | E1、E6、E8、L3 admission soundness、Recovery/Manual 状态机、effect-result correspondence |
| S9-2 | A9、E8、E9、L10、L13、Generation current authority、Candidate/Production noninterference |
| S9-3 | A15、E1、E2、E5、E7、L1 canonical identity、L2 replay determinism、acknowledged durability |
| S9-4 | E3 terminal recovery、E6 finite exits、E8 Adapter convergence、正常 production release |
| S9-5 | A9 inspection effect provenance、E8 boundary alphabet、外部 observation authority |
| S9-6 | S8-9 zero-evaluation boundary、L3 admission-before-interpret、host handle exclusion |
| S9-7 | A13 authority-first Catalog bootstrap、production restart trust、zero LazySeq evaluation |

这些问题中，S9-1、S9-2、S9-3 是目标性质的实际违反轨迹，不是单纯“证明材料还不够”。尤其不能进行
以下推理替换：

- 不能用“Dispatcher 是 trusted”推出其公开控制方法可以跳过 Recovery 状态机条件；
- 不能用“Token 来自 trusted Receipt”推出 Token 在任意时间、任意 workflow 中都可执行；
- 不能用“checksum 覆盖实际 bytes”推出这些 bytes 一定是稳定、完整、可重放的 EDN；
- 不能用“最后拒绝 host value”推出 authenticate/admit 之前没有执行 host behavior；
- 不能用 soak/chaos 全绿推出未被 generator 生成的 capability/serialization 组合路径安全。

所以，当前代码仍不能声明已经达到论文同等效果，也不能升级为可替代论文内核设计的已验证实现。

## 6. 建议修复顺序

1. **关闭 Recovery 控制面。** 收回通用公开 `submit-recovery-command!`；为 reserve、effect、result、complete
   建立不可伪造的内部执行协议，先关闭 S9-1。
2. **引入 durable parent/current-use authority。** 每个 Recovery 绑定 Transition、Process、late result、
   Generation release 等明确 parent，在 plan/reserve/effect 三处重验 parent status 与 current fence，关闭
   S9-2。
3. **修复唯一持久化编码。** 拒绝/剥离 metadata，固定 printer bindings，让 Journal、checkpoint、
   compaction 共用稳定 reader-roundtrippable bytes，关闭 S9-3。
4. **补齐 release domain。** 从 acquisition provenance 派生 domain，并通过权威 envelope 传给
   DomainBoundAdapter，关闭 S9-4。
5. **收窄 inspection。** 只接受 Kernel entity identity，在 lock 内重载 adapter/domain/ref/fence，关闭
   S9-5。
6. **把 exact representation gate 移到最前。** command、request-key、raw events/reply 均在任何 lookup、
   decide、hash 前校验，关闭 S9-6。
7. **统一 authority-first bootstrap。** production startup 在任何 Catalog `seq`/遍历前验证 authority，并用
   exact top-level shape gate，关闭 S9-7。
8. 全部确定性 Gate 关闭后，同步证明义务、Refinement、假设账本和实施状态，再进行 R9/L5。

## 7. 必须新增的确定性回归

建议至少增加以下回归；命名可以调整，但语义不能弱化：

1. `recovery-step-result-requires-existing-active-reservation`
2. `nil-attempt-cannot-forge-recovery-success`
3. `manual-recovery-cannot-reenter-without-operator-protocol`
4. `recovery-complete-requires-results-from-consumed-reservations`
5. `recovery-reserve-requires-completed-graph-predecessors`
6. `free-floating-recovery-cannot-delete-active-production-resource`
7. `recovery-plan-requires-live-durable-parent-workflow`
8. `reactivated-generation-rejects-old-recovery-token-fence`
9. `production-domain-bound-standalone-release-converges`
10. `candidate-domain-bound-generation-release-converges-without-production-access`
11. `inspect-reloads-authority-from-kernel-entity`
12. `inspect-rejects-untracked-external-reference-with-zero-adapter-calls`
13. `metadata-host-handle-is-rejected-before-journal-encoding`
14. `acknowledged-file-journal-batch-survives-hostile-printer-bindings`
15. `checkpoint-roundtrip-is-independent-of-printer-bindings`
16. `public-command-host-value-is-zero-evaluation-before-event-hash`
17. `request-key-host-value-is-rejected-before-journal-lookup`
18. `production-startup-authenticates-before-catalog-seq`

每个 authority/effect 测试应同时断言 Adapter/host 调用次数、Journal offset、Kernel State、fresh replay、
`valid-state?` 和 `quiescent?`。Journal 测试必须创建 fresh FileJournal 实例，不能只读取当前实例内存状态。

## 8. 独立验证结果

### 8.1 第八轮定向回归

独立运行以下 11 个核心测试：

```text
public-recover-token-cannot-effect-without-durable-reservation
public-recovery-plan-and-nested-abort-require-trusted-admission
candidate-recovery-cannot-use-production-token-and-stage-fence
domain-bound-recover-and-inspect-reject-cross-domain-input
checkpoint-anchor-is-private-and-future-schema-is-rejected
invalid-recovery-result-manualizes-without-repeating-effect
failed-candidate-abort-retry-uses-persisted-normalized-preimage
supervisor-completes-recovery-failed-transition-after-recovery-pass
coordinator-close-waits-for-supervisor-inspection
host-number-is-rejected-before-code-executes
acknowledged-file-journal-batch-survives-fresh-reload
```

结果：

```text
11 tests, 64 assertions
0 failures, 0 errors
```

这些结果证明第八轮指定的原始轨迹已修复，不覆盖本文新增的相邻控制面、metadata、ambient printer、
parentless Recovery、正常 production release 和 production startup 轨迹。

### 8.2 完整 CI、JAR 与静态检查

```text
clojure -T:build ci
186 tests, 1706 assertions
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
elapsed: 43429.911826 ms
report: validation-report:sha256:f38724036fe29b7d6edd731292d4da0acd3b65b4d8530515291af8e90aa862da
```

### 8.4 Chaos 100

参数：`seed = 20260817`。

```text
valid-state? true
quiescent? true
journal/offset 1758
final live generations/roots/blobs: 1/1/1
final obligations/pending/manual/borrowers/processes: 0/0/0/0/0
candidate failures/cutovers/rollbacks/timeouts/restarts/worker crashes/provider failures:
14/86/17/28/9/7/5
elapsed: 81863.591812 ms
report: validation-report:sha256:256937a2fb1b7396d77a2abc916137644b5a5c2ecbf2007a73cc9afdcb3fe2b2
```

这些绿色结果是有效正面证据，说明已覆盖的常规主工作流没有回归；它们也同时说明当前 property、soak 和
chaos generator 没有覆盖 generic Recovery control commands、free-floating authentic token、metadata/
printer context、正常 DomainBound release、raw inspection provenance 和 pre-auth Catalog evaluation。

## 9. 下一轮统一退出条件

下一轮至少需要同时满足：

1. `step-result` 在无 reservation、nil/错 attempt、错误 status、未完成 predecessor 或 durable Manual 下
   全部零事件拒绝；`complete` 只能消费真实 reserved effect 的结果；
2. 每个 Recovery 都能从 State 唯一追溯到 active durable parent workflow；parent 不存在、状态不符、
   Generation/Activation/Lease/domain/Fence 不一致时，plan/reserve/effect 均为 Adapter 零调用；
3. retained/reactivated Generation 的旧 token fence 无法创建新 Recovery 或调用 Adapter；
4. standalone 与 Generation physical release 在 production/candidate DomainBoundAdapter 下都能有限收敛，
   且不会跨 domain；
5. inspect 只使用从 Kernel entity 重载的 adapter/domain/ref/fence；调用者不能指定任意外部引用；
6. metadata、host object 与 hostile printer bindings 在任何 Journal/checkpoint 写入前被拒绝或规范化；任何
   acknowledged batch/checkpoint 都能由 fresh instance 精确恢复；
7. command、request-key、events、reply 和 Catalog 在任何 lookup、seq、hash、sort、print、resolver/compiler
   前经过 authority 与 exact representation gate，恶意对象调用次数为 0；
8. `valid-state?` 增加必要的 Recovery reservation-result-parent/current-fence closure，使 S9-1/S9-2 的
   伪造 State 本身不再 valid；
9. 独立 effect oracle 能检测“零 effect 却 completed Recovery”、active Production 资源被删除、正常 release
   未发生和任意 raw inspection；
10. 本文定向反例、完整 CI、JAR、lint、`git diff --check`、soak、chaos 全绿，证明/状态文档同步后，
    再进入 R9 目标环境验证和未参与实现者 L5 复核。

任何一项缺失，都只能标记为“原始局部反例已修复”或“条件化关闭”，不能声明 S8-1～S8-9 已整体关闭，
也不能声明已经达到论文同等效果。

## 10. 最终判定

第八轮修复不是无效工作：Recovery direct effect reservation、trusted token provenance、public Coordinator
对内部 admission 的封锁、checkpoint trust/schema、非法 Adapter result Manualization、abort continuation、
inspect/close fencing、exact Number whitelist 和 payload-byte checksum 都有真实实现与回归证据。186/1706
CI、JAR、lint、soak 和 chaos 也全部绿色。

但当前仍存在三个 P0：无 reservation 的 Recovery result/complete 伪造、无 durable parent 的真实 Token
删除 active Production 资源，以及 metadata/ambient printer 导致 acknowledged FileJournal batch 在重启时
丢失。另有四个 P1：正常 DomainBound release 缺少 domain、inspect 缺少 Kernel entity provenance、全局
EDN barrier 晚于 event hashing，以及 production startup 在 bootstrap authority 前求值 Catalog。

所以，截至本代码基线：

> **第九次复核未通过。S8-1、S8-2、S8-3、S8-8、S8-9 重新打开；S8-6 仅保留原始非法 result 轨迹的
> 局部关闭；S8-4、S8-5、S8-7 保持本地关闭。项目仍是面向论文同等效果的实现原型，不能声明已达到
> 论文同等效果，也不能把 R9/L5 视为唯一剩余工作。**

本文仅新增复核报告，没有修改源代码、测试或既有实施/证明文档；当前工作树中的其他修改仍属于
实施者且保持未提交状态。

## 11. 实施者修复记录（2026-08-18）

本轮 S9-1～S9-7 的确定性反例已转为代码约束；以下是实施者本地关闭，不授予独立 L5：

- S9-1：Recovery control/effect 需要一次性、对象身份绑定的内部 session；`step-result` 必须消费同一
  Recovery 的 active reserved attempt，`complete` 必须闭合 graph、result 与 consumed reservation，Manual
  后不能再 complete，且 predecessor 未完成时不能 reserve；
- S9-2：每个非终态 Recovery 必须持久闭合到 Transition、Process 或 late Command parent。plan、reserve 和
  effect 都重验 parent lifecycle、Generation/Activation/Lease/domain/current Fence；Process stop、Transition
  abort 与 late cleanup 在同一 command batch 内绑定 Recovery，free-floating authentic token 在 Adapter 前拒绝；
- S9-3：durable EDN 递归拒绝 metadata；Journal frame、checkpoint 和 compaction 共用固定 printer bindings
  的单一 stable payload encoder，并对编码结果作 exact EDN round-trip 校验，checksum 覆盖实际 payload bytes；
- S9-4：physical Lease acquisition 持久化 domain，standalone 与 Generation release 的 Intent 和 recover
  envelope 都从 Kernel authority 派生该 domain，DomainBoundAdapter 不再依赖缺省 production；
- S9-5：inspection 公共 API 只接受 Kernel entity kind/id，Dispatcher 在 writer/effect fence 内重载
  adapter/domain/external-ref/current Fence；旧 raw adapter/domain/ref 入口零 effect 拒绝；
- S9-6：command 与 request-key 在 Journal lookup/decision/hash 前执行 exact EDN gate；events/reply 在 content
  hash 与 append 前执行同一 gate；Catalog 在 authority reconciliation 后、任何 seq/sort/hash/resolver 前验证；
- S9-7：production startup 先认证 bootstrap authority，再触碰 trusted Catalog collection；错误 authority 下
  hostile LazySeq body 调用次数为零。

`valid-state?` 同步增加 Recovery parent/current-fence、reservation/status、result/completion closure；Supervisor
恢复失败 Transition、完成 Process parent，并跳过 stopped/revoked entity。新增第九轮定向回归覆盖 forged
result/complete、parentless authentic token、metadata/hostile printer、DomainBound normal release、entity-based
inspection、request-key pre-lookup gate 与 authority-first startup。

最终验证：`clojure -T:build ci` 为 191 tests、1732 assertions、0 failures / 0 errors，并生成
`target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar`；clj-kondo 为 0 error/0 warning，`git diff --check` 通过。
soak 100 为 valid/quiescent，最终 obligation/pending/manual/borrower/process 均为 0，report
`validation-report:sha256:f38724036fe29b7d6edd731292d4da0acd3b65b4d8530515291af8e90aa862da`；
chaos 100（seed `20260818`）同样 valid/quiescent、最终集合归零，report
`validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43`。

因此 S9-1～S9-7 可标记为“实施者本地条件化关闭”。跨进程 writer lease、真实目标 Adapter/容器与部署
隔离证据、R9 目标环境验收及未参与实现者 L5 仍 pending；项目发布声明继续保持“面向论文同等效果的
实现原型”。
