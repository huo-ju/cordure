# Cordure v0.3 第十六次修复后代码复核报告

状态：**未通过。第十五次报告要求的十四条命名反例全部通过，完整 CI、JAR、lint、
soak 100 和 chaos 100 也继续通过；但相邻状态空间仍存在两个 P0、四个 P1 确定性
反例。S15-1 可保留原始窄义 Gate 的关闭结论；S15-2～S15-6 的整体性质重新打开，
其中 S15-5 的严重度取决于 task ID 是否允许复用，但当前语义无论按哪种解释都缺少
闭合约束。R9 目标环境验收和未参与实现者 L5 仍 pending，但已不是当前唯一阻塞项。**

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
- [第十五次修复后复核报告](code-review-follow-up-v0.3-round-15.zh.md)
- [修复任务 v0.3](code-review-remediation-tasks-v0.3.zh.md)

> 本文复核第十五次报告末尾“实施者修复记录”及其对应代码。第十五次报告和实施
> 记录保留为历史证据；当前独立复核判定以本文为准。本文只新增复核报告，不修改
> 源代码、测试或既有证明/状态文档，也不构成未参与实现者 L5 签署。

## 1. 总体结论

第十五轮修复确实关闭了报告中列出的原始反例：

- 普通 Intent 的 `:possibly-applied` 结果不再被当作普通可信失败 Receipt 接纳；
- Process start 的 Receipt、owner、external identity 和 Recovery payload 已执行更严格的
  operation-specific 对象一致性检查；
- Process 部分失败使用 live `:cleanup-required` 状态，并进入 borrower、pending、ranking 和
  Supervisor 恢复路径；
- late-command Recovery 保存 immutable identity preimage，重复结果在原命名路径上能命中同一
  Recovery；
- task ID 已执行 non-nil/exact admission，active duplicate begin 和带 in-flight task 的 stop 在
  append 前被拒绝；
- Memory/File append、restart、checkpoint 与 compaction 已复用 batch admission，补齐 offset、
  event count、request-key 和 event ID 的结构检查；
- 第十五次报告要求的十四条命名反例共 69 个断言全部通过。

因此，本文保留“第十五次报告列出的十四条原始窄义反例已经修复”这一局部结论。

但是，将检查面扩展到 Process 状态变更的公开入口、late result 的 authoritative Receipt 来源、
Recovery token 的完整 authority preimage、cleanup-required 的 timeout grammar、task ID 的跨生命周期
ABA，以及 Journal batch 与内部 request event 的语义闭包后，仍可构造六类确定性反例：

1. 公开 `:process/change-status` 可以把仍有真实外部对象的 `:cleanup-required` Process 直接改成
   `:orphaned`，同时释放 borrower、清空 obligation，并在外部对象仍存活时得到 valid、quiescent State；
2. `application/deliver-command-result!` 把调用方传入的 `command-result` map 当作 authoritative Receipt，
   删除其中 Recovery token 即可抑制 late cleanup，留下真实外部对象而报告
   `cleanup-required? false`；
3. Process Receipt admission 未关闭 Recovery token 的完整 outer authority grammar，错误 Fence 可先
   进入 trusted Receipt，随后在建 Recovery plan 前失败，留下无 Recovery、无 Manual 的
   `cleanup-required` Process；
4. progress oracle 把 `cleanup-required` 列为 pending，Kernel `:progress/timeout` 却把同一状态视为
   terminal，逻辑时间无法终结这类卡住前缀；
5. 已完成的 task ID 可以再次 begin，第一生命周期迟到的 terminal 结果可以完成第二生命周期，形成
   task identity ABA；
6. Journal shared admission 不要求 batch 的 `:request-key/:reply` 与内部 `:request/committed` event 一致，
   也不完整关闭 event type/schema envelope；canonical、hash-valid 的不可能历史可被 restart 接纳。

前两项允许通过公开入口消除真实资源的 durable cleanup obligation，或让调用方篡改 cleanup 决策，
属于发布阻断级 P0。后四项分别破坏 token authority 的 admission closure、有限进展、时间身份和
Journal/State replay refinement，属于 P1。六个反例均可在本地确定性重现，不依赖目标云环境、
跨进程 writer 竞争或伪造 Dispatcher capability。

截至当前基线，项目级结论仍应限定为：

> 面向论文同等效果的实现原型；尚未成为已验证的替代内核。

## 2. 复核方法与证据边界

本轮继续按 MU（Minimum Update）原则审查：只接受源码、Journal/State、真实或模拟外部效果、
独立 fold 和可重复执行结果实际强制的结论，不把“指定测试通过”提升为“更一般性质已经证明”。

本轮特别区分以下命题：

- “`cleanup-required` 已纳入正常 Supervisor 路径”不等于所有公开状态转换都必须经过同一可信
  inspection/cleanup authority；
- “late Recovery identity 已对 durable preimage 固定”不等于调用方交回的 Receipt/token 就是 Kernel
  中的 authoritative 对象；
- “Process token payload 命名正确物理对象”不等于 token outer map 的 Fence、Generation、domain、
  activation 和 handler authority 也在 Receipt admission 时 exact；
- “pending-obligations 包含 cleanup-required”不等于所有 progress/timeout grammar 对 pending 的定义一致；
- “active duplicate task begin 已拒绝”不等于 terminal task ID 具有 consume-once tombstone 或 lifecycle epoch；
- “Journal batch 的 offset 和 identity 结构已关闭”不等于 batch request envelope 与内部 event 语义也闭合；
- CI、soak 和 chaos 通过只约束其生成器覆盖的轨迹，不能反驳显式相邻反例。

本轮权衡了三个假设：

- H1：S15-1～S15-6 的整体性质已经闭合；
- H2：十四条命名 Gate 已关闭，但相邻合法入口、状态或持久化前缀仍存在未建模缺口；
- H3：新反例全部位于 R9、恶意同 JVM 或不受信存储范围，不能否定本地 Gate。

源码和确定性执行结果支持 H2。H3 不能解释这些反例：S16-1 和 S16-2 使用公开应用入口；
S16-3 使用已经通过 trusted Dispatcher 形成的 Receipt；S16-4 和 S16-5 使用 Kernel 明确支持的命令；
S16-6 使用项目主动支持的 FileJournal restart 输入，并保持 canonical bytes、checksum 和 batch hash
有效。它们都不要求取得 Dispatcher secret、复制 Coordinator writer authority，或依赖目标环境故障。

六个反例存在性的判断置信度约为 0.99（doxa，computed carefully）。S16-5 的 P1 严重度取决于项目
最终选择“task ID 永不复用”还是“task ID 可复用但必须绑定 epoch”；但当前实现没有实现任一闭合语义，
而两个 P0 已足以使总体判定失败。这里不声称已穷尽全部状态空间。

仓库指令要求满足条件时使用 `$consult-expert`，但当前执行环境没有提供该 skill/tool；因此本文不包含
外部专家背书，不能替代 R9 或未参与实现者 L5。

## 3. 发现项

### S16-1（P0）：公开状态命令可绕过 cleanup authority，把 live Process 直接 orphan

#### 结论

Kernel 允许 Process 从 `:cleanup-required` 转为 `:orphaned`。Coordinator 的公开命令前置检查只在
目标状态为 `:stopping` 且携带 Recovery 数据时要求受信 admission；它没有为 `:orphaned` 要求当前
inspection Receipt、Dispatcher capability 或与完整 Process identity 绑定的 absent evidence。

一旦公开命令把 Process 写为 `:orphaned`，Kernel 会释放对应 borrower；progress 又把 orphaned 排除
在 pending obligation 外。因此，即使 Adapter 的真实外部集合仍明确包含该 Process，State 也可以同时
满足 `valid?` 和 `quiescent?`。

这不是 inspection 对“对象确实不存在”的可信判定，而是调用方对 Kernel 状态的直接声明。它绕过了
第十五轮引入 `:cleanup-required` 的核心目的。

#### 代码证据

- `src/ca/jhuo/cordure/kernel.clj:1454-1465` 的 Process 状态转换集合允许
  `:cleanup-required -> :orphaned`，也允许 live 状态直接转 orphaned；
- `src/ca/jhuo/cordure/coordinator.clj:424-428` 只保护携带 Recovery 的 `:stopping` admission，未保护
  `:orphaned`；
- `src/ca/jhuo/cordure/kernel.clj:4416-4417` 在 orphaned 后释放 Process borrower；
- `src/ca/jhuo/cordure/progress.clj:44-48` 不把 orphaned Process 计为 pending obligation。

#### 确定性反例

对已处于 `:cleanup-required` 且真实外部对象仍存活的 Process 提交公开状态命令：

```clojure
{:process-status :orphaned
 :external #{"s15-cleanup-process"}
 :borrower-status :released
 :pending []
 :quiescent true
 :valid true}
```

命令没有消费当前 Process identity 对应的可信 absent inspection Receipt，也没有形成 Recovery terminal
evidence 或 durable Manual。

#### 必须修复

1. 从公开 `:process/change-status` grammar 中移除任意 live/cleanup-required 到 `:orphaned` 的转换；
2. orphaned 只能由 Kernel-owned special workflow 从当前 trusted inspection terminal Receipt 派生；
3. absent evidence 必须绑定 Process ID、owner、external-ref、PID/start instant、Fence、Generation、
   activation、inspection Intent 和 terminal Receipt；
4. evidence 校验、状态转换、borrower 处理和 obligation 终结必须同批原子提交；
5. 无上述证据的公开 orphan 命令必须在 append 前零事件拒绝。

### S16-2（P0）：late result cleanup 决策信任调用方可删改的 Receipt/token

#### 结论

`application/deliver-command-result!` 接收调用方提供的 `command-result` map，并直接从该 map 读取
Recovery token。它没有先用 content ID 和 Command Intent/Receipt provenance 到 Kernel State 中解析
authoritative Receipt，也没有对调用方对象执行 exact equality。

当前逻辑只在 token 存在且提供 Dispatcher 时建立 cleanup；最终
`cleanup-required?` 又由 `(boolean token)` 参与计算。因此，把真实 command Receipt 中的
`:recovery-token` 删除后，调用方不但能抑制 Recovery，还会得到 `cleanup-required? false`。真实外部
对象保持存活，Kernel 中没有 late Recovery 或 Manual，而整体 State 仍可 valid、quiescent。

这与“错误 token 在写入前拒绝”的窄 Gate 不同：本反例不是换入另一个错误 token，而是删除本应由
authoritative Receipt 决定的 token，从而走入“无需 cleanup”分支。

#### 代码证据

- `src/ca/jhuo/cordure/application.clj:81-86` 从调用方 `command-result` 读取 identity/token，而非先解析
  Kernel-owned Receipt；
- `src/ca/jhuo/cordure/application.clj:94-115` 仅在 `(and token intent-dispatcher)` 时建立或执行 cleanup；
- `src/ca/jhuo/cordure/application.clj:121-127` 用 token 是否存在计算 `cleanup-required?`，缺失 token
  被解释为无需 cleanup。

#### 确定性反例

向 late-result 入口交回删除 Recovery token 后的真实 Receipt 数据：

```clojure
{:result {:status :isolated
          :run/id :s16-late-run
          :cleanup-required? false
          :cleaned? false}
 :audit {:audit/type :command/late-result
         :cleanup-required? false
         :cleaned? false}
 :external #{:s16-late-token}
 :adapter-calls 0
 :late-recovery-id nil
 :recoveries nil
 :quiescent true
 :valid true}
```

#### 必须修复

1. late-result 公共入口只接受稳定 Receipt/Command identity 和必要的传输 envelope，不接受调用方提供的
   authority-bearing Receipt 内容作为真值；
2. 在任何 State lookup/hash/effect 前执行 strict exact gate，并从 Kernel State 解析 authoritative
   Command Intent、terminal Receipt 和 Recovery token；
3. 调用方如仍提交 Receipt 副本，必须与 authoritative canonical bytes/content ID 完全一致；
4. token 缺失、Receipt 不匹配或 provenance 不闭合必须零事件拒绝，或原子形成 durable Manual/cleanup
   obligation，不能被解释为 `cleanup-required? false`；
5. restart 前后必须保持相同判断和幂等 Recovery identity。

### S16-3（P1）：Process Recovery token 的 outer authority 未在 Receipt admission 闭合

#### 结论

第十五轮已经校验 Process Receipt external-ref、result identity 和 token payload 命名同一物理对象；
但是 Process Receipt validator 没有把 Recovery token outer map 作为 exact、current-authority grammar
完整验证。调用方可以提供 payload 正确、但 outer `:fence` 错误的 token，并使它先进入 trusted Receipt，
同时把 Process 置为 `:cleanup-required`。

之后创建 Recovery plan 时，authority normalization/validation 才发现 Fence 不匹配并抛错。Supervisor
会捕获错误，但当前只在“已有 Recovery 且其状态已为 Manual”时把 Process Manualize。由于错误发生在
Recovery 创建之前，最终没有 Recovery、没有 Manual，真实外部对象仍存活，Process 长期停在
`cleanup-required`。

因此，系统在 Receipt admission 与 effect-plan admission 之间存在 authority time-of-check gap；而
Supervisor 的异常收敛只覆盖 gap 之后的对象。

#### 代码证据

- `src/ca/jhuo/cordure/kernel.clj:939-979` 的 Process Receipt subject 检查关闭了 payload 的若干对象字段，
  但未把 token outer keys/current Fence、domain、Generation、activation 等作为 exact grammar；
- `src/ca/jhuo/cordure/kernel.clj:1644-1660` 的 Receipt token admission 主要检查 Catalog/runtime/handler/
  version pin，未在此处关闭所有当前 authority 字段；
- `src/ca/jhuo/cordure/kernel.clj:1256-1262` 到创建 Recovery plan 时才拒绝 supplied authority mismatch；
- `src/ca/jhuo/cordure/supervisor.clj:498-518` 只在能够找到已为 Manual 的 Recovery 时同步 Manualize
  Process，pre-plan failure 没有 durable terminal。

#### 确定性反例

```clojure
{:valid true
 :errors 1
 :pending [{:kind :process :id :s16-process}]
 :external #{"s16-stale-fence-process"}
 :recovery-id nil
 :manual []
 :quiescent false
 :adapter-calls 0
 :process-status :cleanup-required
 :recoveries nil}
```

该结果没有错误地声明 quiescent，但它证明有限进展已经中断：重复 Supervisor tick 只会再次遇到同一
pre-plan 结构错误，不能消费 fuel、形成 Recovery terminal 或 durable Manual。

#### 必须修复

1. 为 Process Recovery token 定义 exact outer grammar，拒绝未知/缺失字段；
2. 在 Receipt admission 时比较 token ID、adapter、handler、Catalog/runtime、Fence、domain、Generation、
   activation、owner、external-ref、Process identity 和 payload；
3. Receipt 一旦可信，后续 Recovery plan 不应再因同一 token 的结构或 authority 字段失败；
4. Supervisor 对任何 cleanup-required 的 structural/pre-plan failure 都必须原子写入 Process/Recovery
   durable Manual evidence，而不是只处理已经存在的 Manual Recovery；
5. 增加 restart、并发 tick 和 repeated tick 下的单次收敛 Gate。

### S16-4（P1）：`cleanup-required` 在 progress 与 timeout grammar 中同时是 pending 和 terminal

#### 结论

`progress/pending-obligations` 明确把 `:cleanup-required` Process 列为未完成 obligation；但 Kernel
`:progress/timeout` 对 Process 使用的 pending status 集合只包含 `:planned`、`:starting`、`:draining`
和 `:stopping`。同一个 Process 因而能被 progress 层选为超时对象，却被 decide 层以
`:progress/already-terminal` 拒绝。

这使逻辑时间无法作为 Supervisor/Adapter 不能自动收敛时的最后有限进展机制。错误发生在 append 前，
Journal 不变；重复 timeout 不会产生新证据，也不会 durable Manualize。

#### 代码证据

- `src/ca/jhuo/cordure/progress.clj:44-48` 把 cleanup-required Process 纳入 pending obligation；
- `src/ca/jhuo/cordure/kernel.clj:3621-3638` 定义 timeout 对 Process 的 admissible pending 状态，其中
  `:3636` 的集合缺少 `:cleanup-required`。

#### 确定性反例

```clojure
{:listed-pending? true
 :timeout-error :progress/already-terminal
 :status :cleanup-required
 :journal-unchanged true}
```

#### 必须修复

1. pending/ranking/timeout/quiescence 使用单一 Kernel-owned Process liveness grammar；
2. cleanup-required timeout 必须生成 durable terminal evidence，并将 Process 与对应 Recovery/owner 一致
   Manualize；
3. timeout 不能用无 absent evidence 的 raw orphan 转换规避资源 obligation；
4. Kernel decide、evolve、progress projection、independent fold 和验证器必须共享同一状态集合；
5. 对四种 Generation/Process 路径加入 production differential 和 restart Gate。

### S16-5（P1）：terminal task ID 可复用，迟到结果能跨生命周期完成新 task

#### 结论

当前 task begin 只拒绝 active in-flight 集合中的重复 ID。第一次 task terminal 后，该 ID 从 active 集合
移除，同一个 ID 可以再次 begin。若第一生命周期的 terminal delivery 迟到，并使用一个尚未消费的新
request-key，Kernel 会把它当作第二生命周期的合法 terminal，写入第二条完成 history。

独立 Journal fold 采用同样的 active-set grammar，因此 Kernel/oracle equality 和 State validation 都
不会检测该 ABA。现有 task history 虽保留两次 terminal，但没有 task epoch/attempt 能证明第二条结果
属于哪次 begin。

若架构要求 task ID 是一次逻辑执行的全局 identity，则需要永久 consume-once tombstone；若业务允许
复用稳定 task key，则每次 begin 必须由 Kernel 分配 lifecycle epoch，并要求所有 terminal/result/late
delivery 绑定该 epoch。当前实现两者都没有。

#### 代码证据

- `src/ca/jhuo/cordure/kernel.clj:3139-3184` 的 task begin/terminal admission 只依据当前 in-flight 集合；
- `src/ca/jhuo/cordure/kernel.clj:4419-4438` 的 evolve/history 在 terminal 后移除 active ID，但没有永久
  tombstone 或 lifecycle epoch；
- `src/ca/jhuo/cordure/equivalence.clj:387-429` 的独立 fold 镜像同一 active-set 语义，不能作为该 ABA
  的独立反例 oracle。

#### 确定性反例

```clojure
{:in-flight #{}
 :history [{:event/type :process/task-completed
            :task/id :aba
            :result :first}
           {:event/type :process/task-completed
            :task/id :aba
            :result :stale-first-delivery}]
 :kernel-oracle-equal true
 :valid true}
```

#### 必须修复

在架构合同中明确并实现以下二选一：

1. task ID 是 execution identity：在 Journal/State 中永久保留 consume-once tombstone，terminal 后仍拒绝
   相同 ID 的 begin；或
2. task ID 是可复用业务 key：Kernel 在 begin 时生成不可复用 epoch/attempt，task event、request、
   terminal Receipt、Process stop/drain 和独立 fold 全部绑定 `(task-id, epoch)`。

无论采用哪种语义，旧 lifecycle 的迟到 terminal 都必须零事件拒绝或隔离，不能改变新 lifecycle。

### S16-6（P1）：Journal replay 未关闭 batch request envelope 与内部 event 的语义一致性

#### 结论

第十五轮 shared batch admission 已关闭 offset、event count、request-key 和 event ID 的结构唯一性；但它
没有要求 batch 顶层 `:request-key/:reply` 与内部恰好一个 `:request/committed` event 的 request-key/reply
完全相等。它对单个 event 的基本检查也只要求 map、truthy event ID 和 schema，没有在 shared/restore
边界要求 `:event/type` 存在、schema 为当前版本，或 type 能被当前 Kernel 解释。

因此，可以构造 canonical EDN、checksum 正确、batch hash 正确、offset 合法的 frame，使 batch reply
与内部 committed event reply 不同。FileJournal load 接纳它；State replay 从 event 得到一个 reply，
Journal batch API 保留另一个 reply，State 仍通过自身 validation。Journal 和 State 对同一 request 的
幂等结果由此分裂。

另一个支持性前缀只包含 `:event/id` 和 `:event/schema` 而没有 `:event/type`；它能通过 FileJournal load，
直到 restore/evolve 才以 `:kernel/unknown-event` 失败。这说明“不可能 event”没有在最早共同 admission
边界 fail-stop。

#### 代码证据

- `src/ca/jhuo/cordure/journal.clj:32-44` 的 event identity 检查只要求 map、event ID 和 schema 的基本
  存在性；
- `src/ca/jhuo/cordure/journal.clj:75-117` 的 shared stored batch admission 未建立 batch request envelope
  与内部 request event 的一致性；
- `src/ca/jhuo/cordure/coordinator.clj:341-367` 的正常 append 路径总是生成匹配的
  `:request/committed` event 和 batch reply，证明反例 frame 是 API 不可能产生的历史；
- `src/ca/jhuo/cordure/kernel.clj:3682-3684` 从 event 建立 State request tombstone/reply；
- `src/ca/jhuo/cordure/journal.clj:182-202` 的 loader 会接纳满足当前结构校验的 frame。

#### 确定性反例

```clojure
{:loaded-offset 1
 :journal-reply {:source :batch}
 :state-reply {:source :event}
 :state-valid true}
```

支持性反例：canonical batch 内 event 为
`{:event/id ..., :event/schema 1}`、没有 `:event/type` 时，FileJournal load 得到 offset 1，随后 restore
才失败为 `:kernel/unknown-event`。

#### 必须修复

1. shared/restore validator 必须要求 exact event envelope、当前 schema 或显式 migration，以及存在的
   event type；
2. 每个 request batch 必须恰好包含一个与顶层 request-key/reply canonical-equal 的
   `:request/committed` event，通常要求它为该批最后一个 event；
3. 非 request batch 如被允许，应使用不同的明确 schema，而不是省略关联约束；
4. Coordinator restore 必须在 evolve 前验证 event type 是当前 Kernel 的已知类型；
5. Memory/File、append/load、restart/checkpoint/compaction 必须对这些不可能 frame 给出同样的 fail-stop
   结果；
6. independent fold 应从唯一 authoritative request envelope 重建，不能默认两个不一致来源永远相等。

## 4. S15 Gate 重新判定

| Gate | 第十五轮命名反例 | 本轮整体判定 | 原因 |
|---|---|---|---|
| S15-1 | 通过 | 保持窄义关闭 | 普通 `:possibly-applied` 不再生成无 owner 的可信 Receipt；非法结果可留下真实未知效果，但 Intent 已 durable Manual，这属于显式人工接管合同，不能外推为“外部对象必然消失” |
| S15-2 | 通过 | **重新打开** | Process payload 对象一致性已改善，但 token outer current authority 可在 Receipt admission 时被污染，并在 pre-plan 阶段卡住 |
| S15-3 | 通过 | **重新打开** | `cleanup-required` 正常路径已纳入 liveness，但公开 orphan 绕过能释放 borrower；timeout grammar 又把同一 pending 状态判为 terminal |
| S15-4 | 通过 | **重新打开** | durable identity preimage 原命名 Gate 保持通过，但 late-result 入口仍信任调用方可删改的 Receipt/token，能够完全抑制 Recovery |
| S15-5 | 通过 | **重新打开** | nil/active duplicate 已拒绝，但 terminal 后 ID 可 ABA；若允许业务 key 复用则仍缺 Kernel-owned epoch |
| S15-6 | 通过 | **重新打开** | offset/identity 结构检查已关闭，但 request envelope、内部 committed event 和 event type/schema 的 replay 语义未闭合 |

S15-1 的精确边界需要特别说明：本轮没有要求所有无效 Adapter 返回后，真实世界中可能已发生的未知
效果必须自动消失。当前原命名路径把 Intent durable Manualize，且不创建伪造的 trusted Receipt/
Recovery，这符合“未知结果转人工接管”的局部合同。不能把这一局部结论扩大为“任意无 Receipt 的外部
对象都已自动闭合”，但它本身不是本轮阻断项。

因此，不能将 S15-1～S15-6 统一标为“实施者本地条件化关闭”。当前精确状态应为：

- S15-1：原始命名范围内保持关闭；
- S15-2、S15-3、S15-4、S15-6：被确定性相邻反例重新打开；
- S15-5：存在确定性 ABA，整体 Gate 重新打开；最终修复形式取决于 task identity 合同；
- R9 和未参与实现者 L5：继续 pending。

## 5. 建议新增的长期回归 Gate

以下名称用于固定语义，具体测试 namespace 可按现有布局调整：

1. `cleanup-required-orphan-requires-current-trusted-absent-inspection`
2. `public-process-orphan-is-zero-event-rejected`
3. `late-result-missing-token-cannot-suppress-durable-cleanup`
4. `late-result-receipt-must-equal-trusted-command-receipt`
5. `process-token-outer-authority-is-exact-at-receipt-admission`
6. `cleanup-preplan-failure-durably-manualizes`
7. `cleanup-required-timeout-is-admitted-and-terminal`
8. `completed-task-id-cannot-aba-or-task-epoch-binds-terminal`
9. `stale-task-terminal-cannot-complete-a-new-lifecycle`
10. `journal-request-event-matches-batch-envelope`
11. `journal-rejects-missing-unknown-or-noncurrent-event-envelope`
12. `memory-file-restart-checkpoint-compaction-share-semantic-admission`

这些测试应同时断言：

- 非法公开命令、Receipt/token 和 Journal frame 在 effect、State lookup/hash 或 append 前零事件拒绝；
- orphaned、stopped 或 quiescent 只能由同一 Process 完整 identity 的可信 terminal evidence 推导；
- late cleanup 的 authority 只来自 Kernel 中的 authoritative Intent/Receipt，而不是调用方 map；
- Receipt admission 成功后，同一 token 不会在 Recovery pre-plan 因结构或 current authority 再失败；
- 任意 cleanup-required 失败路径最终进入 completed Recovery 或 durable Manual；
- task terminal 必须绑定唯一生命周期，restart 前后不能 ABA；
- Journal batch request envelope、内部 request event、State tombstone 和 independent fold 四侧相等；
- Memory/File、restart、checkpoint 和 compaction 对合法与不可能历史给出一致结果。

## 6. 独立验证结果

### 6.1 第十五轮十四条命名 Gate

独立执行第十五轮新增的十四条定向测试：

```text
14 tests
69 assertions
0 failures
0 errors
```

这证明第十五次报告列出的原始反例确已关闭，但不覆盖第 3 节的相邻量词。

### 6.2 完整 CI、构建与静态检查

独立运行结果：

```text
clojure -T:build ci
Ran 255 tests containing 2157 assertions.
0 failures, 0 errors.
```

- JAR 成功生成：`target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar`；
- `unzip -t target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar`：无 archive error；
- `clj-kondo --lint src test reference-paper-model/src`：0 error / 0 warning；
- `git diff --check`：通过。

### 6.3 soak 100

```clojure
{:valid-state? true
 :journal/offset 1304
 :iterations 100
 :quiescent? true
 :final-live {:obligations 0
              :pending-intents 0
              :manual 0
              :outbox 0
              :borrowers 0
              :processes 0}
 :validation/report-id
 "validation-report:sha256:8f1faa498509a9750819ab88f27e69b05f972aec464955a15a3479b026490340"}
```

### 6.4 chaos 100

seed：`20260818`

```clojure
{:valid-state? true
 :journal/offset 1762
 :iterations 100
 :quiescent? true
 :manual-count 0
 :final-live {:obligations 0
              :pending-intents 0
              :manual 0
              :outbox 0
              :borrowers 0
              :processes 0}
 :validation/report-id
 "validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43"}
```

这些结果说明现有生成轨迹继续保持 valid、quiescent 且报告哈希可重复。其生成器没有覆盖公开
cleanup-required orphan、删除 late Receipt token、Receipt outer Fence 污染、cleanup-required timeout、
terminal task ID ABA 或 request/event envelope 分裂，因此不能关闭本轮发现项。

本次复核在形成本文之前没有修改源代码、测试或既有文档；全部反例和验证均针对上述未提交工作树执行。

## 7. 对“论文同等效果”的影响

本轮发现不要求项目继承论文全部形式化定理；它们直接命中新计划自己承诺的替代效果：

- **authority 只能从可信状态推导**：S16-1 允许公开状态声明替代可信 inspection evidence；S16-2 允许
  调用方 map 决定是否存在 cleanup authority；
- **物理效果所有权与终结闭合**：两个 P0 都能在真实对象仍存活时消除 Recovery/Manual obligation；
- **admission 与 effect authority 同一性**：S16-3 允许 Receipt 先接受一个后续必然不能执行的 token；
- **有限进展**：S16-3 的 pre-plan failure 和 S16-4 的 timeout grammar 都不能 durable 收敛；
- **时间身份与迟到消息隔离**：S16-5 允许旧 task lifecycle 的结果改变新 lifecycle；
- **crash/replay refinement**：S16-6 允许 Journal batch、Kernel State 与幂等 request reply 对同一前缀给出
  不同事实。

这些不是“缺少论文形式化证明”的文档缺口，而是当前可执行语义中的反例。函数式 Kernel 的纯
`decide/evolve` 结构本身不会自动阻止它们；真正需要闭合的是公开入口、authority preimage、liveness
grammar、temporal identity 和 durable replay envelope。

在这些反例关闭前，现有证据不足以支持“达到论文同等效果”或“可以替代论文本身的内核设计”。

## 8. 修复优先级

建议按共同机制而不是逐测试打补丁：

1. **先关闭两个 P0 入口**：禁止公开 orphan；late result 只从 Kernel authoritative Receipt 推导 token
   和 cleanup 决策；
2. **关闭 Process token admission**：Receipt 写入前 exact 校验 outer authority 与 payload subject，
   pre-plan structural failure 必须 durable Manualize；
3. **统一 liveness grammar**：让 pending、ranking、timeout、Supervisor、borrower 和 quiescence 使用同一
   cleanup-required 定义；
4. **选择并实现 task identity 合同**：永久 consume-once，或 Kernel-owned epoch；
5. **关闭 Journal semantic envelope**：把 request-key/reply、committed event、event type/schema 和 State
   tombstone 纳入共同 admission；
6. 加入第 5 节 Gate 后，再运行完整 CI、JAR、lint、soak、chaos 以及 Memory/File/restart/checkpoint/
   compaction differential；
7. 最后同步证明义务、Refinement、假设账本、实施状态和部署验收文档。

两个 P0 在关闭前不应发布或扩大论文等效声明；四个 P1 在关闭前不能签署 authority/liveness/
temporal/replay refinement 的证明闭包。

## 9. 推理审计

本轮没有证据否定第十五轮全部修复。相反，十四条原始 Gate、完整 CI、soak 和 chaos 都是有效正面
证据。需要避免的推理外推是：

> 从“第十五轮命名反例全绿”推断“所有公开状态入口、Receipt authority、cleanup progress、task
> lifecycle 和 Journal semantic replay 的相邻输入已经闭合”。

这属于 MU Smuggling Audit 中的选择性证据和量词扩大。最小更新应是：提高对原命名路径正确性的
置信度，同时只在新反例实际击中的整体性质上重新打开 Gate。

S15-1 也需要反向防止过度判错：非法普通 `:possibly-applied` 后，测试中的外部模拟对象可能仍存在，
但 Intent 已进入 durable Manual。这是“自动化不知道外部是否生效”的显式人工接管状态，而不是
无 obligation 的静默终态；不能仅凭外部集合非空就把该窄 Gate 重开。

S16-5 则需要保留合同不确定性：若 task ID 本来就是可复用业务 key，问题不是“复用”本身，而是缺少
epoch；若 task ID 是 execution identity，则永久 tombstone 缺失。反例存在确定，最终修复形式取决于
架构选择。

本轮反例没有偷渡以下额外假设：

- 不要求攻击者取得同 JVM Dispatcher capability 或部署 secret；
- 不要求伪造 trusted Receipt ingress；
- 不要求并发夺取 Journal writer；
- 不依赖目标云、OS、容器或真实 Adapter 的特殊故障；
- 不把尚未执行的 R9/L5 当作反例证据；
- S16-6 不依赖非 canonical 字节或损坏 checksum，而是使用当前 validator 接受的完整 frame。

总体上，对“当前代码仍存在本地发布/等效阻断项”的置信度约为 0.99；即使暂不把 S16-5 视为 P1，
S16-1 与 S16-2 也独立足以得出 FAILED。

## 10. 退出条件

第十六轮 Gate 至少满足以下条件后，才可重新评估本地条件化关闭：

1. live/cleanup-required Process 不能由公开命令直接进入 orphaned；orphan 必须从当前完整 identity 的
   trusted absent inspection Receipt 原子派生；
2. orphan/stopped/quiescent 前必须有同对象 completed Recovery、可信 absent evidence 或 durable Manual，
   borrower 与 obligation 不能提前释放；
3. late-result cleanup 只使用 Kernel authoritative Command Intent/Receipt/token，调用方缺失、删改或换入
   token 均不能抑制 obligation；
4. Process token outer map 和 payload 在 Receipt admission 时 exact、current、subject-bound；
5. cleanup-required 的任何 pre-plan/structural/Adapter failure 都在有限 fuel 内进入 completed Recovery 或
   durable Manual；
6. progress projection 与 Kernel timeout 对 cleanup-required 使用相同 pending grammar；
7. task ID 使用永久 consume-once identity，或所有 begin/terminal/late result 使用 Kernel-owned epoch；
8. batch request-key/reply 与唯一 committed event canonical-equal，event envelope/type/schema 在 replay 前
   关闭；
9. 第 5 节建议反例、第十五轮十四条命名 Gate、完整 CI、JAR、lint、soak、chaos 和 backend differential
   全部通过；
10. 证明义务、Refinement、假设账本和实施状态只在代码与反例证据一致后同步；
11. 最后分别完成 R9 目标环境验收和未参与实现者 L5。

## 11. 最终判定

本轮判定为 **FAILED**。

更精确地说：

- 第十五次报告要求的十四条原始定向回归全部通过，对应局部修复真实存在；
- S15-1 在“非法普通部分效果进入 durable Manual、不生成伪可信 Receipt”这一窄范围保持关闭；
- S15-2 被 Process token outer authority/pre-plan 无收敛反例重新打开；
- S15-3 被公开 orphan bypass 和 cleanup-required timeout grammar 两条反例重新打开；
- S15-4 的 durable identity fixed-point 原路径通过，但整体性质被 caller-controlled Receipt/token 重新打开；
- S15-5 被 terminal task ID ABA 重新打开，修复可选择 tombstone 或 epoch；
- S15-6 的 batch 结构 Gate 通过，但 request/event semantic replay admission 仍打开；
- 两个 P0 阻止发布和“论文同等效果”声明，四个 P1 阻止 authority/liveness/temporal/replay 证明闭包；
- R9 与 L5 仍 pending，但不是唯一剩余工作。

在第 10 节退出条件满足前，项目仍应表述为：

> 已具备大量本地安全性、恢复性和 refinement 证据的函数式内核原型；尚不能替代论文本身的
> 内核设计，也尚未达到论文同等效果。

## 12. 实施者修复记录（2026-08-19）

> 本节是报告形成后的实施者记录，不修改上文独立复核的 FAILED 历史判定，也不构成未参与实现者
> L5 签署。当前环境没有 `$consult-expert` skill/tool，因此没有外部专家背书。

S16-1～S16-6 已按共同机制修复：

1. 公开 Process status API 零事件拒绝 `:orphaned`；Dispatcher inspection 的 private ingress 携带 capability，
   Kernel 同批重新校验 current trusted absent Receipt、source Receipt、external-ref、Process subject 与 authority，
   保存 evidence 指针后才转换状态并释放 borrower；
2. late-result 入口使用 exact transport grammar，从 Kernel State 唯一解析 trusted terminal Receipt。Receipt
   副本必须 exact equal；缺省副本仍使用 authoritative token，删改副本无法抑制 durable cleanup；
3. Process token 在 Receipt admission 时执行 exact outer grammar 和 current Catalog/runtime/Fence/handler/
   payload subject 校验。Supervisor 将 missing adapter、pre-plan failure 和 Recovery Manual 收敛为 durable
   Process Manual；
4. Kernel timeout 将 `cleanup-required` 与 progress oracle 一致视为 pending。物理 Process timeout 进入
   Manual 并释放 borrower，不再产生无 absent evidence orphan；
5. task ID 选择永久 consume-once 合同：begun 写入 durable tombstone，terminal 不删除；重复 begin 与迟到
   terminal 均在 append 前拒绝，Kernel/independent fold/valid-state 共同检查 closure；
6. Journal 要求 batch request-key/reply 与唯一末尾 exact `:request/committed` event 相等，关闭 known event
   alphabet 和 current/explicit migration schema envelope；Memory/File/restart/checkpoint/compaction 共用 admission。

第 5 节十二条命名 Gate 全部通过。最终本地验证结果：

```text
Ran 267 tests containing 2230 assertions.
0 failures, 0 errors.
clojure -T:build ci: PASS; JAR built
unzip -t: no errors
clj-kondo: 0 errors, 0 warnings
git diff --check: PASS
```

soak 100 为 valid/quiescent，offset 1304，report
`validation-report:sha256:8f1faa498509a9750819ab88f27e69b05f972aec464955a15a3479b026490340`。
chaos 100（seed `20260818`）为 valid/quiescent、manual 0、offset 1776，report
`validation-report:sha256:e20f556cce03cc6ccd51d453cd95d8a4676039ef92995c015e844f4d46faa565`；二者
最终 obligation/pending/manual/borrower/process 均为 0。

据此，实施者将 S16-1～S16-6 标为**本地条件化关闭**。R9 真实目标环境、跨进程 writer fencing、
1000+ 轮目标 chaos、真实 Adapter/Journal/Process/容器证据与未参与实现者 L5 继续 pending；这些外部 Gate
未因本地回归通过而降低。
