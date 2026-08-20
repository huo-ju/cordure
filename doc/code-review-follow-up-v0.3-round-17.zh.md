# Cordure v0.3 第十七次修复后代码复核报告

状态：**未通过。第十六次报告要求的十二条命名反例全部通过，完整 CI、JAR、lint、
soak 100 和 chaos 100 也继续通过；但相邻状态空间仍存在三个 P0、五个 P1
确定性反例。S16-2 中“调用方伪造 Receipt/token”的原始窄义 Gate 可以保留关闭，
但 S16-1～S16-6 的整体性质均被新反例重新打开。R9 目标环境验收和未参与实现者 L5 仍
pending，但不是当前唯一阻塞项。**

复核日期：2026-08-19

代码基线：`1a3d988` 加当前未提交工作树

适用合同：`:cordure/equivalence-v0.3`

相关材料：

- [架构设计 v0.2](code-as-data-architecture-v0.2.zh.md)
- [论文同等效果计划 v0.3](code-as-data-equivalent-effects-plan-v0.3.zh.md)
- [证明义务 v0.3](proof-obligations-v0.3.zh.md)
- [Refinement 论证 v0.3](refinement-argument-v0.3.zh.md)
- [假设账本 v0.3](assumption-ledger-v0.3.zh.md)
- [实施状态 v0.3](implementation-status-v0.3.zh.md)
- [部署验收 v0.3](deployment-acceptance-v0.3.zh.md)
- [第十六次修复后复核报告](code-review-follow-up-v0.3-round-16.zh.md)
- [修复任务 v0.3](code-review-remediation-tasks-v0.3.zh.md)

> 本文复核第十六次报告末尾“实施者修复记录”及其对应代码。第十六次报告和实施
> 记录保留为历史证据；当前独立复核判定以本文为准。本文只新增复核报告，不修改
> 源代码、测试或既有证明/状态文档，也不构成未参与实现者 L5 签署。

## 1. 总体结论

第十六轮修复确实关闭了报告中列出的原始反例：

- 公开 Process status API 已拒绝直接写入 `:orphaned`，可信 absent inspection 的
  Receipt、Intent、external-ref 和 authority 能在 Kernel 中重新校验；
- late-result 已从 Kernel State 解析 authoritative Receipt，调用方删改或换入 Receipt
  副本不再改变 token；
- Process Recovery token 已补齐 exact outer grammar、Fence、Catalog、Runtime Artifact
  和 subject 检查；
- `:cleanup-required` 已纳入 progress、timeout、borrower、Supervisor 和 quiescence 的
  原命名路径；
- Process task ID 已保留 consume-once tombstone，重复 begin 和迟到 terminal 在原路径被拒绝；
- Journal batch 已关闭 request-key/reply/末尾 committed event、event alphabet、schema、offset
  和 backend admission 的原命名反例；
- 第十六次报告要求的十二条命名 Gate 共 73 个断言全部通过。

因此，本文保留“第十六次报告列出的十二条原始窄义反例已经修复”这一局部结论。

但是，将检查面扩展到 Process 的其他公开终态、late result 缺失 Dispatcher、正常 active
result 的路由与重复投递、Process token 的 adapter/handler 合同、已进入 Manual 的关联
Recovery、Process 注册初值，以及 Journal event/migration 的语义闭包后，仍可构造八类
确定性反例：

1. 带真实外部对象的 Process 可通过公开
   `:running -> :failed/:revoked -> :stopped` 绕过 Recovery 或 absent inspection；
2. late result 虽使用 authoritative token，但当调用方未传 Dispatcher 时只写 audit，
   不建立 durable Recovery/Manual/pending obligation；
3. active command result 没有 Kernel-pinned target domain，也没有稳定 delivery identity，
   重复投递会重复改变 Reducer state，调用方还可把结果投到另一个 domain；
4. Process Receipt admission 只要求 token 有某个 handler 和正版本，没有证明该
   adapter/operation 允许该 exact handler/version；
5. Process 已绑定的 Recovery 若已进入 Manual，Supervisor 可能留下永久 `:stopping`
   Process，而只在瞬时 report 中记录 unavailable/manual；
6. `:process/register` 可预置 `:task-ids` 和 `:in-flight`，从而制造没有 durable
   begun predecessor 的 terminal task history；
7. Journal 只关闭通用 event envelope，没有关闭各 event/type 的 exact payload、canonical
   event ID 或可达因果前缀；
8. schema migration 后没有重新验证 request envelope，Journal batch reply 和恢复后的
   request tombstone 可互相矛盾。

前三项分别允许真实外部对象失去回收义务、late 外部效果失去 durable continuation，以及
把同一效果重复或错误地注入业务状态，属于发布阻断级 P0。后五项破坏 authority admission、
有限收敛、时间身份、Journal replay 和 migration refinement，属于 P1。八个反例均可在本地
确定性重现，不依赖目标云、跨进程 writer 竞争、恶意 Journal 字节损坏或伪造 Dispatcher
部署 secret。

截至当前基线，项目级结论仍应限定为：

> 面向论文同等效果的实现原型；尚未成为已验证的替代内核。

## 2. 复核方法与证据边界

本轮继续按 MU（Minimum Update）原则审查：只接受源码、Journal/State、真实或模拟外部
效果、独立 fold 和可重复执行结果实际强制的结论，不把指定回归、随机运行或文档声明提升为
更一般的性质。

本轮特别区分以下命题：

- “公开 orphan 已关闭”不等于 Process 的所有其他 terminal path 都要求 Recovery 或可信
  absent inspection；
- “late-result 只读 authoritative Receipt”不等于 authoritative token 在缺少执行 authority
  时一定产生 durable continuation；
- “Command 的 Intent/Receipt 有 provenance”不等于 result delivery 的 target domain 和
  consume-once identity 也由 Kernel 持久化；
- “Process token outer map exact”不等于 handler/version 与 adapter/operation 的允许关系 exact；
- “cleanup-required 可传播 Recovery Manual”不等于已经处于 stopping 的同类父对象也会被终结；
- “task ID 有永久 tombstone”不等于注册者不能预置 tombstone 或伪造 in-flight 初态；
- “Journal event/type 在 allowlist”不等于该 type 的 payload grammar、event ID 和 causal
  producibility 已验证；
- “迁移函数逐 event 执行”不等于 batch 级 request-key/reply 关系在迁移后仍成立；
- CI、soak 和 chaos 通过只约束其生成器覆盖的轨迹，不能反驳显式相邻反例。

本轮权衡三个假设：

- H1：S16-1～S16-6 的整体性质已经闭合；
- H2：十二条命名 Gate 已关闭，但相邻合法入口、状态或 replay 前缀仍存在未建模缺口；
- H3：新反例全部位于 R9、恶意同 JVM 或不受信存储边界，不能否定本地 Gate。

源码与确定性执行结果支持 H2。H3 不能解释这些反例：S17-1、S17-3、S17-5 和
S17-6 使用 Kernel/应用公开支持的命令或入口；S17-2 使用 Kernel authoritative Receipt；
S17-4 的 Receipt 来自 trusted Dispatcher；S17-7 和 S17-8 使用 Journal 当前主动接受的
canonical、hash-valid batch，而不是损坏字节。

八个反例存在性的判断置信度约为 0.99（doxa，computed carefully）。这里不声称已经穷尽
全部状态空间，也不把本地模拟 Adapter 结果外推为目标环境证据。

仓库指令要求满足条件时使用 `$consult-expert`，但当前执行环境没有提供该 skill/tool；
因此本文不包含外部专家背书，不能替代 R9 或未参与实现者 L5。

## 3. 发现项

### S17-1（P0）：External Process 可经 failed/revoked 绕过 Recovery 后直接 stopped

#### 结论

第十六轮关闭了公开直接写 `:orphaned` 的路径，但 Process 状态机仍允许
`:running -> :failed`、`:running -> :revoked`，随后从 `:failed` 或 `:revoked`
进入 `:stopped`。Recovery preimage 的强制条件只在目标状态为 `:stopping` 时执行；
`:stopped` 只检查 in-flight task 和 child borrowers。

状态进入 stopped 后，Kernel 释放 Process borrower。progress 和 Supervisor 又把 failed/revoked
视为 terminal，不保留 cleanup obligation。因此，真实外部 Process 仍存在时，调用方可以得到
valid、quiescent State，而没有 completed Recovery、可信 absent inspection 或 durable Manual。

#### 代码证据

- `src/ca/jhuo/cordure/kernel.clj:1497-1507` 的状态图允许
  `:running -> :failed/:revoked` 和 `:failed/:revoked -> :stopped`；
- `src/ca/jhuo/cordure/kernel.clj:1521-1529` 只对进入 `:stopping` 的 external Process
  要求 Recovery；
- `src/ca/jhuo/cordure/kernel.clj:1535-1542` 对 stopped 只检查 task 和 child borrower；
- `src/ca/jhuo/cordure/kernel.clj:4474-4475` 在 stopped 后释放 Process borrower；
- `src/ca/jhuo/cordure/progress.clj:44-48` 不把 failed/revoked Process 计为 pending；
- `src/ca/jhuo/cordure/supervisor.clj:143-152` 同样跳过带 external-ref 的
  failed/revoked Process。

#### 确定性反例

对 running external Process 依次提交 failed 和 stopped：

```clojure
{:status :stopped
 :external-ref "mock:s11-process"
 :borrower :released
 :recovery-id nil
 :inspection-id nil
 :pending []
 :quiescent true
 :valid true}
```

单步改为 failed 或 revoked 时也可观察到外部对象仍存活、borrower 仍 live，但
`:pending []`、`:quiescent true`、`:valid true`。

#### 必须修复

1. 任何曾获得 physical Process identity 的对象进入 stopped 前，都必须具有同 subject 的
   completed Recovery 或当前可信 absent inspection；
2. failed/revoked 若仍可能持有外部对象，必须保留 cleanup obligation 和 borrower，或进入显式
   durable Manual，不能作为静止终态；
3. 对外公开的异常状态命令必须由 Kernel-owned special workflow/Receipt provenance 约束；
4. 增加不变量：带 external-ref 的 terminal Process 必须由 completed Recovery、可信 absent
   inspection 或 durable Manual 之一闭合。

### S17-2（P0）：late result 缺少 Dispatcher 时 authoritative token 仍无 durable continuation

#### 结论

`deliver-command-result!` 已正确解析 Kernel 中的 authoritative Receipt；但是，其兼容 arity
会传入 nil Dispatcher，cleanup 分支又只在 token 与 Dispatcher 同时存在时执行。随后函数仍会
写入 late-result audit 并返回 `:isolated`。

结果是：Kernel 明知 authoritative Receipt 携带 Recovery token，却没有在执行前持久化 Recovery
plan、pending obligation 或 durable Manual。audit 的 `:cleanup-required? true` 只是观察记录，
Supervisor 也不会据此重建 cleanup workflow。fresh-JVM restart 后仍没有可续跑对象。

#### 代码证据

- `src/ca/jhuo/cordure/application.clj:96-104` 的公开兼容 arity 默认传入 nil Dispatcher；
- `src/ca/jhuo/cordure/application.clj:121-124` 已取得 authoritative Receipt/token；
- `src/ca/jhuo/cordure/application.clj:133-154` 仅在
  `(and token intent-dispatcher)` 时创建并执行 Recovery；
- `src/ca/jhuo/cordure/application.clj:155-167` 无论是否形成 durable continuation 都写 audit
  并正常返回。

#### 确定性反例

```clojure
{:result {:status :isolated
          :run/id :s16-late-run
          :cleanup-required? true
          :cleaned? false}
 :external #{:s16-late-token}
 :calls []
 :late-recovery-id nil
 :recoveries nil
 :pending []
 :quiescent true
 :valid true}
```

#### 必须修复

1. authoritative token 存在时，入口必须要求当前 trusted Dispatcher；或在任何 Adapter 调用前
   原子持久化 pending Recovery/durable Manual，再允许执行 authority 缺失；
2. 缺少 Dispatcher 不能静默退化为只有 audit 的成功返回；
3. Supervisor 应能从 closed Run、Command、authoritative Receipt/token 的闭包发现尚未建立的
   cleanup obligation；
4. restart differential 必须证明 audit 不是 cleanup 的唯一 durable 证据。

### S17-3（P0）：active command result 缺少 target-domain 固定与 consume-once delivery

#### 结论

Command issue 时只持久化 command、Intent ID 和 pending 状态，没有把 Reducer 输出所在的
target domain、writer schema/fence 或结果 delivery identity 收进 Kernel-owned preimage。
active result 到达时，`deliver-command-result!` 直接使用调用方本次传入的 domain 调用 Reducer，
且没有传稳定 idempotency key。

因此，同一 authoritative Command Receipt 可被重复投递并重复修改 Reducer state；调用方还可以把
结果投递到不是原始 Command 所属的 domain。两条路径都通过现有 provenance 检查，因为检查只证明
Command 属于 Run，不证明 result 的业务目标和 delivery identity。

#### 代码证据

- `src/ca/jhuo/cordure/application.clj:59-79` 持久化 Command 时没有 target domain 或
  result-delivery identity；
- `src/ca/jhuo/cordure/application.clj:81-94` 知道 Reducer domain，却没有把它绑定到 Command；
- `src/ca/jhuo/cordure/application.clj:126-132` 使用调用方传入 domain，并调用没有显式稳定
  idempotency key 的 Reducer dispatch；
- `src/ca/jhuo/cordure/reducer.clj:257-294` 只在提供 idempotency key 时执行重复投递抑制；
- `doc/code-as-data-equivalent-effects-plan-v0.3.zh.md:319` 要求重复 delivery 对 observable
  只能是 stutter。

#### 确定性反例

同一 active result 连续投递两次：

```clojure
{:first-count 1
 :second-count 2
 :same-root false
 :first-duplicate nil
 :second-duplicate nil}
```

将同一结果投向另一个 domain：

```clojure
{:command-domain nil
 :intended []
 :other [:s17-route-command]}
```

#### 必须修复

1. Command issue 时由 Kernel 持久化 target domain、writer schema/fence 和 stable delivery ID；
2. result delivery 使用由 run/command/authoritative Receipt 推导的 consume-once idempotency key；
3. 调用方 domain 只能作为与 Kernel-pinned domain exact-equal 的传输副本，不能成为 authority；
4. 重复投递、错误 domain、restart 前后重复投递必须产生相同 State root 或明确 stutter reply；
5. 独立 fold/observable oracle 应覆盖 Command result delivery 的目标与 consume-once 关系。

### S17-4（P1）：Process token 的 handler/version 未与 adapter contract exact 绑定

#### 结论

Process Receipt admission 已要求 Recovery token 具有 exact outer keys、同 adapter、Catalog、
Runtime Artifact、Fence、subject payload、非空 handler 和正版本；但它没有证明当前
adapter/operation/recovery type 允许这个 exact handler/version，也没有把 Recovery ID 的 grammar
绑定到该 contract。

因此，可以把结构正确的 Process token handler 换成另一个全局内建 handler，Receipt 仍进入
trusted set，Process 也进入 `:cleanup-required`。错误直到后续 Recovery 解释阶段才暴露。此时
authority admission 和执行语义没有闭合：Kernel 已接受的 trusted Receipt 不能保证其 continuation
可由同一 runtime contract 解释。

#### 代码证据

- `src/ca/jhuo/cordure/kernel.clj:939-941` 关闭了 Process token 的 outer key set；
- `src/ca/jhuo/cordure/kernel.clj:970-978` 只要求同 adapter、同 Catalog/Fence、存在 handler
  和正版本，没有检查 adapter/operation 到 handler/version 的允许映射；
- `src/ca/jhuo/cordure/recovery.clj:31-61` 的解释期校验使用全局 built-in allowlist，built-in
  分支没有建立 adapter/operation-specific version contract。

#### 确定性反例

把 Process token handler 改为结构合法但属于另一效果语义的 `:mock/release`：

```clojure
{:error-type nil
 :calls 0
 :external #{"s15-real-process"}
 :trusted-receipts 1
 :process-status :cleanup-required
 :handler :mock/release
 :valid true}
```

`:error-type nil` 表明 trusted Receipt admission 没有拒绝这个不匹配；外部 Process 仍存活，
错误 continuation 已进入 durable subject。

#### 必须修复

1. 在 trusted Catalog/Runtime Artifact 中声明
   `(adapter, operation, recovery/type) -> exact handler/version`；
2. Receipt admission 必须在写 Journal 前校验该映射和 Recovery ID grammar；
3. built-in handler 也必须具有明确版本，不能通过全局符号 allowlist 绕过 operation contract；
4. valid trusted Receipt 应保证其 token 在同一 pinned runtime 下通过 handler compatibility，
   否则必须零事件拒绝。

### S17-5（P1）：Manual Recovery 没有终结关联的 stopping Process

#### 结论

Supervisor 的 pending Recovery 列表排除了 `:manual-reconciliation`。对
`:cleanup-required` Process，它会在 stop 后检查关联 Recovery 是否 Manual，并把 Process
传播为 Manual；但相同传播逻辑没有覆盖已经处于 `:stopping` 的 Process。

当 stopping Process 的 Recovery 已经 Manual，且对应 Adapter boundary 缺失时，Supervisor
只向本次内存 report 追加 `:adapter-unavailable`，没有提交 durable Process terminal 状态。
Recovery 已不再 pending，Process 却永久 stopping，形成无法自动下降且 restart 后重复出现的前缀。

#### 代码证据

- `src/ca/jhuo/cordure/supervisor.clj:123-126` 从计划中排除 completed 和 Manual Recoveries；
- `src/ca/jhuo/cordure/supervisor.clj:483-520` 只在 cleanup-required 分支传播 linked
  Recovery Manual；
- `src/ca/jhuo/cordure/supervisor.clj:522-526` 对其他非终态 Process 的 missing adapter
  只写 report，没有 durable 状态转换。

#### 确定性反例

```clojure
{:stop-error :recovery/missing-adapter
 :recovery-id "process-stop:sha256:..."
 :before-process :stopping
 :before-recovery :manual-reconciliation
 :after-process :stopping
 :after-recovery :manual-reconciliation
 :report-manual [{:kind :process
                  :id :s15-cleanup-process
                  :reason :adapter-unavailable}]
 :pending [{:kind :process :id :s15-cleanup-process}]
 :quiescent false
 :valid true}
```

#### 必须修复

1. 关联 Recovery 进入 Manual 时，应原子或可重放地把任何仍依赖它的 Process 传播到 durable
   Manual/明确终态；
2. 传播必须覆盖 cleanup-required、stopping、failed/revoked 等所有物理 cleanup 父状态；
3. missing adapter 的 Supervisor 分支不能只写瞬时 report；
4. borrower 释放、pending 移除和 Process/Recovery terminal evidence 必须由同一 closure
   invariant 约束。

### S17-6（P1）：Process 注册可预置 task tombstone/in-flight，伪造未 begun 的 terminal

#### 结论

`:process/register` 拒绝 effect provenance 和 workflow control 字段，但没有拒绝调用方提供的
`:task-ids` 或 `:in-flight`。构建 Process 时使用 merge 保留这些字段，evolve 也只在字段为
nil 时补空集合。

攻击者因此可注册一个已包含 task ID 且标为 in-flight 的 Process，随后合法提交
`:process/task-complete`。Journal 中没有对应 `:process/task-begun`，但 Kernel 和独立 fold
都会从伪造初值推导相同 terminal history；现有 valid-state 只检查 active/terminal 是 task-ids
子集，不能证明 begun predecessor。

#### 代码证据

- `src/ca/jhuo/cordure/kernel.clj:1433-1454` 的 register admission 未拒绝
  `:task-ids/:in-flight`，且 merge 保留调用方字段；
- `src/ca/jhuo/cordure/kernel.clj:4426-4434` 只用 `or` 补默认空集合；
- `src/ca/jhuo/cordure/kernel.clj:3203-3216` 的 complete 只要求 task 位于 in-flight；
- `src/ca/jhuo/cordure/equivalence.clj:353-367` 的独立 fold 同样复制注册时的 task 初值；
- `src/ca/jhuo/cordure/kernel.clj:4998-5018` 只检查 history 类型、唯一性和集合包含关系，
  不要求每条 terminal history 有唯一 begun predecessor。

#### 确定性反例

```clojure
{:begun-events 0
 :history [{:event/type :process/task-completed
            :process/id :s17-ghost-process
            :task/id :ghost
            :result :never-begun}]
 :task-ids #{:ghost}
 :in-flight #{}
 :oracle-history [{:event/type :process/task-completed
                   :process/id :s17-ghost-process
                   :task/id :ghost
                   :result :never-begun}]
 :valid true}
```

#### 必须修复

1. `:process/register` 必须拒绝 task-ids、in-flight 和 task history 等 Kernel-owned 字段；
2. `:process/registered` 的 event/evolve 语义必须无条件从空 task 集合开始；
3. Kernel 和独立 fold 都应验证每个 terminal task 有且仅有一个更早的 durable begun；
4. checkpoint/replay invariants 必须保留这一因果前缀，而不是只比较最终集合。

### S17-7（P1）：Journal known event allowlist 未关闭 payload、event ID 和 causal grammar

#### 结论

Journal shared admission 现在要求 event 是 map、具有 ID、schema 和已知 type，并对
`:request/committed` 使用 exact keys；其他 known event 仍只通过通用 envelope。它不验证
operation-specific exact payload，也不根据 request-key、index 和无 ID event preimage 重算
canonical event ID。

Coordinator restore 对通过 admission 的 event 直接执行 migration 和 `kernel/evolve`，没有重新运行
`decide`、`validate-next-state` 或 event-specific causal check。因此，可写入正常 Kernel
`decide` 不会产生的 known event，并得到 valid State。例如缺少 `:record` 的
`:audit/recorded` 会把 nil 放入 audit。

#### 代码证据

- `src/ca/jhuo/cordure/journal.clj:63-81` 只关闭通用 envelope，并只对
  `:request/committed` 检查 exact key set；
- `src/ca/jhuo/cordure/coordinator.clj:346-352` 展示正常 append 时 event ID 应由
  request-key、index 和 event preimage 推导；
- Journal admission 没有执行同一重算；
- `src/ca/jhuo/cordure/coordinator.clj:268-272` restore 对迁移后的 event 直接
  `reduce kernel/evolve`，未验证其是否可由前态命令产生。

#### 确定性反例

构造 canonical、batch-hash-valid、known type 的 `:audit/recorded`，但省略该 type 必需的
`:record`：

```clojure
{:append-status :appended
 :offset 2
 :audit [nil]
 :valid true}
```

该历史通过当前 Journal admission 和 State invariant，但正常 Coordinator/Kernel 命令路径无法产生。

#### 必须修复

1. 为每个 event/type 定义 versioned exact key、值域和 subject grammar；
2. admission 必须重算 canonical event ID，并验证 batch 内 index；
3. replay 必须验证 event 对前态因果可达，不能把 known keyword 等同于合法历史；
4. 最强闭包方案是持久化 canonical command preimage，并按 batch 重新运行
   `kernel/decide`/admission 证明 append-producibility；
5. 若不持久化命令，也必须提供等价的 event transition validator，并验证 batch 后 State。

### S17-8（P1）：event migration 后未重新验证 request envelope

#### 结论

Journal 在迁移前验证 batch 的 request-key/reply 与末尾 `:request/committed` exact-equal；
schema migration 却逐 event 执行。Coordinator restore 将迁移后的 events 直接 fold，没有再次验证
迁移后的 committed event 是否仍与 batch envelope 一致。

因此，合法的旧 schema batch 可以在迁移后把 State 中的 request tombstone reply 改成另一个值，
而 Journal 的 batch reply 保持原值。重复 request 查找又优先返回 Journal batch reply，于是同一
request identity 同时具有两个 authoritative reply，restart/retry refinement 不再是 stutter。

#### 代码证据

- `src/ca/jhuo/cordure/journal.clj:83-94` 只验证迁移前 request envelope；
- `src/ca/jhuo/cordure/journal.clj:371-386` 的 migration API 只接收并返回单个 event；
- `src/ca/jhuo/cordure/coordinator.clj:268-272` restore 直接 fold 迁移后 events；
- `src/ca/jhuo/cordure/coordinator.clj:333-337` 在重复请求时优先读取原 Journal batch reply，
  然后才读取 State request tombstone。

#### 确定性反例

```clojure
{:journal-reply {:source :batch}
 :state-reply {:source :migration}
 :valid true
 :offset 1}
```

#### 必须修复

1. migration 应以整个 batch/request envelope 为原子单位，或明确证明 request-key/reply 在逐
   event migration 中保持不变；
2. 迁移后必须重新执行 strict EDN、event grammar、event ID、batch ID、request envelope 和
   causal validation；
3. checkpoint、restart、compaction 及 Memory/File differential 必须共享 post-migration
   admission；
4. 同一 request identity 在 Journal index、State tombstone 和 replay reply 中必须
   canonical-equal。

## 4. S16 Gate 重判

| 第十六轮 Gate | 原命名反例 | 本轮整体判定 | 重判依据 |
|---|---|---|---|
| S16-1：Process orphan 必须来自可信 absent inspection | 通过 | **重新打开** | 直接 orphan 路径已关，但 `running -> failed/revoked -> stopped` 可绕过同一物理 cleanup authority |
| S16-2：late-result 只用 authoritative Receipt/token | 窄义通过 | **整体重新打开** | 调用方删改 Receipt/token 已无效；但缺少 Dispatcher 时 authoritative token 仍无 durable continuation，active delivery 也无 target/idempotency 固定 |
| S16-3：Process Recovery token exact/current | 通过 | **重新打开** | outer map 与 subject 已 exact，但 handler/version 未与 adapter/operation contract exact 绑定 |
| S16-4：cleanup-required 的 Supervisor/timeout/borrower/quiescence 一致 | 通过 | **重新打开** | failed/revoked 被当作无 pending 的物理终态；已 Manual 的 linked Recovery 不能终结 stopping Process |
| S16-5：task ID 永久 consume-once | 通过 | **重新打开** | 正常 begun path 的 tombstone 有效，但注册入口可预置 tombstone/in-flight，制造无 begun terminal |
| S16-6：Journal envelope 与 backend admission 闭合 | 通过 | **重新打开** | batch 通用 envelope 已关；per-type payload、canonical event ID、causal producibility 和 post-migration envelope 仍未闭合 |
| R9：目标环境验收 | 未执行 | **pending** | 本地反例修复后仍需真实 Adapter/Journal/Process/容器、跨进程 fencing 和长期 chaos |
| 未参与实现者 L5 | 未执行 | **pending** | 本文是独立代码复核报告，但不构成计划所要求的外部/L5 签署 |

重判不否定第十六次报告的实施证据：十二条定向测试确实通过。它只否定从这些有限
反例外推到相邻状态空间和项目级“已闭合”的结论。

## 5. 建议新增的确定性反例 Gate

以下测试应作为长期回归；测试名可按项目命名规范微调，但语义不能弱化：

1. `external-process-failed-or-revoked-remains-cleanup-obligation`
2. `external-process-stopped-requires-completed-recovery-or-absent-receipt`
3. `late-token-result-without-dispatcher-durably-manualizes-or-is-rejected`
4. `closed-run-command-receipt-is-supervisor-discoverable-cleanup`
5. `active-command-result-delivery-is-consume-once`
6. `active-command-result-target-domain-is-kernel-pinned`
7. `process-token-handler-version-matches-adapter-contract-at-receipt-admission`
8. `manual-process-recovery-terminalizes-linked-stopping-process`
9. `process-register-rejects-task-ids-and-in-flight`
10. `every-process-task-terminal-has-one-durable-begun-predecessor`
11. `journal-rejects-known-event-with-invalid-exact-payload-or-id`
12. `replay-rejects-causally-unreachable-event-batch`
13. `migration-preserves-or-migrates-request-envelope-atomically`
14. `memory-file-restart-checkpoint-compaction-share-post-migration-admission`

每条 Gate 至少应同时断言：

- 非法输入在 append 前零事件拒绝，或先形成明确 durable Manual/obligation；
- fresh-JVM restart 后结论不变；
- Kernel State 与独立 Journal fold 一致；
- 涉及外部效果时，同时检查真实/模拟 Adapter observation；
- 修复不只是使 `valid-state?` 接受最终快照，而是关闭整个因果前缀。

## 6. 验证结果

### 6.1 第十六轮命名 Gate

第十六次报告要求的十二条命名反例全部通过：

```text
Ran 12 tests containing 73 assertions.
0 failures, 0 errors.
```

这证明实施者列出的定向路径已修复；不覆盖第 3 节八个相邻反例。

### 6.2 完整构建与静态检查

```text
Ran 267 tests containing 2230 assertions.
0 failures, 0 errors.
clojure -T:build ci: PASS
JAR built successfully
unzip -t target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar: no errors
clj-kondo --lint src test reference-paper-model/src: 0 errors, 0 warnings
git diff --check: PASS
```

### 6.3 soak 100

```text
iterations: 100
valid: true
quiescent: true
journal offset: 1304
live obligations/pending/manual/outbox/borrowers/processes: 0
report: validation-report:sha256:8f1faa498509a9750819ab88f27e69b05f972aec464955a15a3479b026490340
elapsed: approximately 72278 ms
```

### 6.4 chaos 100

```text
iterations: 100
seed: 20260818
valid: true
quiescent: true
manual: 0
journal offset: 1776
candidate failures: 14
cutovers: 86
rollbacks: 17
timeouts: 29
restarts: 9
worker crashes: 7
provider failures: 5
live obligations/pending/manual/borrowers/processes: 0
report: validation-report:sha256:e20f556cce03cc6ccd51d453cd95d8a4676039ef92995c015e844f4d46faa565
```

完整 CI 与经验性随机验证是重要正证据：正常生成轨迹保持稳定，且第十六轮修复没有造成
显见回归。但本轮八个确定性反例位于现有生成器未覆盖的入口组合和持久化前缀；随机运行
通过不能覆盖或否定它们。

## 7. 对“论文同等效果”和替代内核结论的影响

本项目不需要直接继承论文的全部形式化定理，但既定目标是借用论文证明过程，对新函数式
内核建立同等效果。当前八项发现分别击中该替代论证的核心连接点：

1. **对象/authority 唯一性未闭合。** S17-1 允许真实 Process 在没有 Recovery 或 absent
   evidence 时被宣布 stopped；S17-4 允许 handler authority 与实际 adapter contract 分离。
2. **效果 continuation 未闭合。** S17-2 中 Kernel 已知 token，却允许无 durable Recovery、
   Manual 或 pending obligation 的 late effect 前缀。
3. **重复 delivery 不是 stutter。** S17-3 可重复改变 Reducer root，也可改变目标 domain，
   直接违反计划 M6 对重复 delivery 的 refinement 要求。
4. **有限进展/失败收敛未闭合。** S17-5 留下 linked Recovery 已 Manual、父 Process 永久
   stopping 的前缀。
5. **时间身份与因果历史未闭合。** S17-6 的 terminal task 没有 begun predecessor，
   consume-once 只约束正常构造路径。
6. **Journal 是语义 authority 的前提尚未成立。** S17-7 接受 Kernel 不可能产生的 event；
   S17-8 让同一 request 在 Journal 和 State 中产生两个 reply。replay、restart、checkpoint 和
   compaction 因而不能统一证明为 observable stutter。

所以，当前实现虽然已经积累了显著的局部安全、恢复、canonicalization 和独立 oracle 证据，
仍不能代替论文本身的内核设计，也不能声称达到论文同等效果。这里的阻塞不是“缺少论文全部
形式化定理”，而是新内核自己选择的运行时合同仍有确定性反例。

## 8. 建议修复顺序

### P0-A：先关闭物理 Process 的所有 terminal bypass

- 统一 physical Process 的 failed、revoked、cleanup-required、stopping、stopped、orphaned 和
  Manual grammar；
- 建立“completed Recovery / current absent inspection / durable Manual”三选一 closure；
- 让 borrower、pending 和 Supervisor 使用同一 Kernel-owned predicate。

### P0-B：把 Command result delivery 收回 Kernel

- Command issue 同批持久化 target domain、writer schema/fence 和 delivery ID；
- active/late 两条 result path 都只使用 authoritative Command/Receipt；
- authoritative token 缺 authority 时先 durable Manualize，不能只写 audit；
- 重复 delivery 使用稳定 consume-once key，并加入 restart differential。

### P1-A：闭合 Process continuation 与 task causal history

- 把 adapter/operation/recovery-type 到 handler/version 的映射纳入 trusted Catalog contract；
- linked Recovery terminal 状态向所有父 Process 状态 durable 传播；
- 注册时无条件清空 Kernel-owned task 字段，并证明每个 terminal task 的 begun predecessor。

### P1-B：把 Journal 从结构 allowlist 提升为语义 admission

- 建立 versioned per-event exact grammar 和 canonical event ID 重算；
- 为 batch 提供 append-producibility/causal validation；
- 将 migration 改为 batch-envelope 原子变换并执行 post-migration shared admission；
- 覆盖 Memory/File、restart、checkpoint、compaction 和 duplicate request differential。

### 验证与文档

- 先运行第 5 节十四条新 Gate 及第十六轮十二条旧 Gate；
- 再运行完整 CI、JAR、lint、soak、chaos 和 backend/restart differential；
- 代码证据通过后再同步证明义务、Refinement、假设账本、实施状态和部署验收；
- 本地 Gate 关闭后，R9 和未参与实现者 L5 仍需分别完成。

## 9. 推理审计

本轮没有把以下额外假设偷渡进结论：

- 不要求调用者取得 Dispatcher secret 或同 JVM private capability；
- 不要求复制 Coordinator、夺取 writer epoch 或并发破坏 Journal；
- 不要求伪造 trusted Receipt；S17-2 和 S17-4 都从真实 trusted provenance 出发；
- 不依赖损坏 UTF-8、错误 checksum、错误 batch hash 或未知 event type；
- 不把 R9/L5 尚未执行本身当作 FAILED 的反例；
- 不把随机测试未覆盖某分支等同于该分支必然错误；每个发现均有独立确定性重现；
- 不因独立 fold 与 Kernel 同时接受伪造初值就称其正确；二者可能共享同一个漏掉的前提。

对“八个反例在当前基线存在”的置信度约为 0.99。对“除此之外没有其他缺陷”不作主张。
即使暂不考虑五个 P1，三个 P0 中任一项也足以阻止发布和论文同等效果声明。

## 10. 退出条件

第十七轮至少满足以下条件后，才可重新评估本地条件化关闭：

1. 任何带 physical Process identity 的 stopped/orphaned 状态，都有同 subject 的 completed
   Recovery 或 current trusted absent inspection；failed/revoked 不再隐藏 cleanup obligation；
2. authoritative late token 在缺少 Dispatcher 时零事件拒绝或先 durable Manualize，且
   Supervisor 能从 Run/Command/Receipt 闭包重建未完成 cleanup；
3. Command 持久化 Kernel-owned result target 和 delivery ID；重复 active delivery 为 stutter，
   错误 domain 在写 Reducer 前拒绝；
4. Process Receipt admission 证明 adapter/operation/recovery type 与 exact handler/version、
   Catalog/Runtime Artifact、Fence 和 Recovery ID grammar 一致；
5. linked Recovery completed/Manual 会在有限步骤内终结所有父 Process；missing adapter 不只写
   瞬时 report；
6. Process 注册不能预置 task-ids/in-flight；每个 completed/cancelled task 都有唯一、较早、
   durable begun predecessor；
7. 每个 Journal event/type 有 versioned exact grammar，event ID 可重算，并证明对前态因果可达；
8. migration 后重新验证完整 batch/request envelope，Journal reply、State tombstone 和 retry
   reply canonical-equal；
9. 第 5 节十四条新 Gate、第十六轮十二条旧 Gate、完整 CI、JAR、lint、soak、chaos、
   Memory/File/restart/checkpoint/compaction differential 全部通过；
10. 独立 Journal fold 和真实外部 observation 能检测上述三侧任一 mutation；
11. 证明义务、Refinement、假设账本和实施状态只在代码与反例证据一致后同步；
12. 最后分别完成 R9 目标环境验收和未参与实现者 L5。

## 11. 最终判定

本轮判定为 **FAILED**。

更精确地说：

- 第十六次报告要求的十二条原始定向回归全部通过，对应局部修复真实存在；
- S16-1 被 failed/revoked/stopped 物理 cleanup bypass 重新打开；
- S16-2 的 caller-supplied Receipt/token 窄 Gate 保持关闭，但 overall late continuation 和
  active delivery contract 被两个 P0 重新打开；
- S16-3 被 adapter/handler/version compatibility 缺口重新打开；
- S16-4 被 failed/revoked pending 分类和 linked Manual Recovery 不传播重新打开；
- S16-5 被 register-preseed task identity 重新打开；
- S16-6 被 per-event payload/ID/causal grammar 与 post-migration envelope 重新打开；
- 三个 P0 阻止发布和“论文同等效果”声明，五个 P1 阻止 authority、liveness、temporal 和
  replay refinement 证明闭包；
- R9 与 L5 仍 pending，但不是唯一剩余工作。

在第 10 节退出条件满足前，项目仍应表述为：

> 已具备大量本地安全性、恢复性、Journal canonicalization 和独立 refinement 证据的函数式
> 内核原型；尚不能替代论文本身的内核设计，也尚未达到论文同等效果。

## 12. 实施回填（2026-08-19）

本报告原始 **FAILED** 判定作为复核历史保留。其后已实现 S17-1～S17-8 的统一修复：

1. physical Process 的 failed/revoked 保留 cleanup obligation；stopped 只认可 exact-subject completed Recovery
   或 trusted absent inspection；
2. closed Run 的 authoritative Receipt/token 成为 Supervisor 可发现的 late cleanup；缺 Dispatcher 零事件拒绝；
3. active Command 在 issue 时固定 result target/delivery ID，Reducer 稳定 key 与 durable marker 令重复为 stutter；
4. Process Receipt admission 固定 adapter 对应的 handler/version；
5. linked Recovery completed、explicit Manual 和 retry-exhausted Manual 同批终结 Process；
6. Process 注册拒绝 task sets/history，terminal task 要求唯一 durable begun；
7. event ID 绑定 request-key/index/body，request event 保存 canonical command witness；
8. migration 后对每批重跑 `kernel/decide`，完整比较 events/reply 并执行 next-state validation；Memory/File、restart、
   checkpoint 与 compaction 共用这一 semantic admission。

第 5 节十四条命名 Gate 已实现并通过：14 tests、74 assertions、0 failures / 0 errors。该数字已由
第十八轮引入的 `ca.jhuo.cordure.gate-evidence` runner 复核；原 90 为手工抄录错误。最终完整验证为：

```text
clojure -T:build ci: 281 tests, 2305 assertions, 0 failures, 0 errors; JAR built
unzip -t: PASS
clj-kondo: 0 errors, 0 warnings
git diff --check: PASS
soak 100: valid=true, quiescent=true, offset=1304,
  report=validation-report:sha256:537ca869fb772d9b0d378264413eeb3518230545b8755d6ed862b0fdec930cba
chaos 100, seed 20260818: valid=true, quiescent=true, manual=0, offset=1776,
  report=validation-report:sha256:e20f556cce03cc6ccd51d453cd95d8a4676039ef92995c015e844f4d46faa565
```

soak 与 chaos 的最终 obligation、pending intent、manual、borrower、process 均为 0；chaos 仍覆盖 14 次 candidate
failure、86 次 cutover、17 次 rollback、29 次 logical timeout、9 次 Coordinator restart、7 次 worker crash 和
5 次 provider failure。由此 S17-1～S17-8 恢复为实施者本地条件化关闭；R9 与未参与实现者 L5 仍 pending，
当前环境也未提供 `$consult-expert` skill/tool，故不得把本回填解释为独立签署或目标环境发布批准。
