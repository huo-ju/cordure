# Cordure 证明义务 v0.3

状态：Active  
合同：`:cordure/equivalence-v0.3`  
假设：`:cordure/assumptions-v0.3`

论文 Theorem 59、61、63、64、66、73 的替换命题、假设变化与证据边界见
`theorem-crosswalk-v0.3.zh.md`。

证据等级：L0 声明、L1 示例、L2 反例搜索、L3 生产等价系统证据、L4 一般性论证或机器
检查模型、L5 独立复核。测试数量不提高证据等级。

| 义务 | 命题与主要假设 | 当前等级 | 代码强制点 | 仍缺证据/已知反例 |
|---|---|---:|---|---|
| E1 状态保持 | 每个公开 command 保持 I1–I24；A1、A2、A9 | L4 argument（A1 同进程同 Journal 对象、A9 部署 secret/JVM TCB 条件下） | `validate-next-state` barrier；exact Coordinator identity writer registry；State offset CAS；submit/close/restart/所有 effect 串行化；raw trusted-Journal reclaim 拒绝；Journal-anchored checkpoint；physical acquisition consume-once | record copy/raw restart/forged checkpoint/append-before-publish/无权 effect 已有确定性 Gate；跨进程 writer fencing、secret 注入与进程隔离仍属部署证据，待独立复核 |
| E2 重建精确性 | owner deletion、完整/增量 Refold 等于 from-scratch；A2、A3、A15 | L4 argument（内建 Fold） | `fold.clj`、Root Store | 自定义 delta Fold 必须另证同态法则；边界效果归 E3/E8 |
| E3 终态恢复 | transition 关闭后无 deleted owner contribution，acquisition 满足 Adapter 基线；A4、A7、A12 | 多个本地 workflow L3 | Supervisor、atomic Generation release、effect 前 missing Adapter durable Manual、失败后 retry/confirm/abandon、Workspace/File DB/Process、Cutover/checkpoint/compaction/Recovery/compensation matrices | 真实外部系统仍由部署 gate 阻塞 |
| E4 依赖顺序 | provider 先 ready、最后 borrower 后 release；A3、A5 | L4 argument | readiness Receipt、Generation/Broker gate、route/request borrower、release guard | 真实 Provider 事实仍归部署 E8 |
| E5 解析一致性 | Run 生命周期内 manifest/binding/fence/Catalog 固定；A1、A10、A13 | L4 argument | Generation/Run snapshot、Broker revision；Journal trust commitment + exact Catalog root；authority 比较后、sort/hash/resolve 前执行零 LazySeq 求值的 strict persistent-EDN gate；checkpoint 不能替换 trust root | bootstrap secret 生命周期属于部署 TCB；provider 生产 refinement 为补充本地证据 |
| E6 明确终止 | 每个已 admission workflow obligation 成功、回收、失败或 Manual；A3–A8 | L4 argument | internal parent 预留并消费势能；Recovery graph/token executable preimage 同 batch durable 闭合；attempt 在 Adapter 前 reserve；fuel exhausted 零 effect；结构性 preimage 错误 Manualize Recovery；drain timeout 三策略终止 | 公平调度与持久介质最终可用仍是 A4/A5 环境假设 |
| E7 静止规范形 | 独立完成次序达到相同 `≃P`；A1–A6 | L4 argument | 显式 effect-event inventory；独立 fold 重建 active drain pointer/root、Generation authority、Recovery Manual 和 drain cancel/manual/revoke；root-bearing/timeout/restart/compaction differential | 仅对明确定义的独立成功操作；failure confluence 非目标；独立复核 pending |
| E8 边界恢复 | 每个 Adapter 按 `≃A` 收敛；A4、A7、A9、A12 | Workspace/File DB/Process 局部 L3 | trusted fixed Adapter registry；dispatch/reconcile/recover/abort/stop/late cleanup/Supervisor 统一 capability+exact writer gate；Recovery reservation→effect→result 与 close/restart 共用 Journal lock；fresh-JVM DAG 重放持久 token | Network/真实目标系统、跨进程 writer 与 bootstrap secret 隔离证据必须通过 deployment gate |
| E9 Candidate 非干扰 | Candidate trace 对 Production observable 仅 stutter；A9–A13 | L2 | Worker 强杀、artifact receipt、domain-bound Adapter、opaque secret | 部署级容器/凭证/网络对抗证据仍缺，不能升 L3 |

## 引理登记

| ID | 引理 | 前置条件 | 投影/允许忽略 | 方法 | 状态 |
|---|---|---|---|---|---|
| L1 | Canonical identity | A2、A15 | 忽略存储位置 | 固定 printer binding、Catalog/Runtime/Broker Root 接收方重算 + immutable put/read | L2；待跨实现 canonicalizer 证据 |
| L2 | Replay determinism | A1、A4、A15 | offset/checkpoint 布局 | 同 checkpoint/suffix 差分 | L1 |
| L3 | Admission soundness | A1、A9 | 无 | Journal writer epoch + State-offset CAS + pre-append barrier + inventory + 全 command 合法/非法 case + stale/close race/append-before-publish argument | L4 argument（跨进程 fencing 不在本地结论内） |
| L4 | Index reconstruction | 权威实体完整 | 派生索引全部忽略 | 删除/重建后 command differential | L1 |
| L5 | Refold deletion | Fold contract、A3 | cache/结构共享 | from-scratch/metamorphic + builtin case proof | L4 argument |
| L6 | Incremental equivalence | Fold deterministic | cache/事件顺序中的独立步 | property test + builtin case proof | L4 argument |
| L7 | Binding closure | A10、A13 | 无 | Manifest/Run/Command snapshot 归属检查 + induction | L4 argument |
| L8 | Borrow protection | A1、有限图 | 审计时间 | readiness + route/request borrower + release guard + induction | L4 argument |
| L9 | Resolution stability | A1、A10 | PID/request ID | Run snapshot/fence/provider replacement + non-mutation proof | L4 argument |
| L10 | Boundary reconciliation | A4、A7、A12 | Adapter 允许字段 | 四分支判定 + atomic Outbox/compensation + persistent marker/identity | 多个本地 workflow L3；真实目标待验收 |
| L11 | Progress measure | A3–A8 | wall-clock 数值 | Recovery token closure + pre-effect durable attempt reservation；fuel exhausted/structural error durable Manual；drain cancel/manual/revoke 全部终止；release provenance 与 parent identity validation；logical-time driver + explorer | L4 argument；待独立复核 |
| L12 | Quiescent canonical form | L1–L11 | 合同忽略字段 | explicit event inventory + active-drain pointer/root fold + independent Generation/Recovery/timeout transcription + canonical EDN 全序 + root-bearing/physical/Manual/restart/compaction corpus + mutation | L4 argument；待独立复核 |
| L13 | Candidate noninterference | A9、A11、A13 | candidate 自有状态 | process kill/domain/opaque secret tests | L2，部署 L3 未完成 |

## I1–I24 责任分类

- 构造时：I1、I2、I9–I12、I24。
- command admission：I5–I8、I12–I19、I22、I23。
- `evolve`/统一下一状态校验：I3、I4、I6、I11–I21、I24。
- Adapter：I5、I7、I8、I17、I19、I22、I23。
- 部署：I2、I5、I8、I17、I20、I23，以及 A1/A4/A5/A11。

一个不变量可由多个层共同承担；“部署保证”不能替代 admission 对可伪造输入的拒绝。

## 发布阻塞条件

当前项目只能称为“面向论文同等效果的实现原型”。E1–E9 全部至少 L3、指定六项达到
L4、全部完成 L5 独立复核之前，不得使用“已验证替代内核”或无边界的“论文等价”表述。

## 第八轮证据更新（2026-08-18）

本节按最小更新原则修正上表的本地强制点，不改变 R9/L5 pending：

- E1/E5：checkpoint anchor 仅由 trusted Coordinator 创建并精确绑定 State trust/root/offset/schema；
  unsupported schema 在嵌入 State 使用前拒绝。strict EDN 改为精确宿主类型闭包，Journal checksum 覆盖
  实际写入 bytes，host Number 无法进入 Catalog、Kernel 或 Journal；
- E6/L11：Recovery reservation 仍在 effect 前持久化；非法 Adapter result 会 sanitized durable Manualize
  并消费 reservation。abort retry 使用 persisted normalized preimage，Supervisor Recovery pass 后再次推进
  `:recovery-failed`，因此 fail-once 轨迹收敛到 completed/aborted 或 durable Manual；
- E8/L10：Recovery effect executor 从 State 重载唯一 active reservation/token，所有 token 均闭合到 trusted
  Receipt/Intent；Supervisor inspect 与 execute/reconcile/recover 共用 Dispatcher capability、domain 和
  writer/effect fence；
- E9/L13：Generation Fence 由 Kernel 派生，Recovery Generation/Activation/domain/Lease/resource provenance
  由 Receipt/Intent 闭合；跨 Generation token、已被 Production 持有的 physical Lease 与 cross-domain
  recover/inspect 均在 Adapter 前拒绝。

这些修复关闭第八轮给出的本地确定性反例，但 E9 仍只保留本地 L2：真实 Production/Candidate 凭证、网络、
文件和容器隔离尚无目标环境 L3；跨进程 writer fencing 与未参与实现者 L5 也未完成。

## 第九轮证据更新（2026-08-18）

- E1/E5：exact EDN barrier 现在覆盖 command、request-key、events、reply 和 Catalog，并位于任何 Journal
  lookup、decision、hash、append 或 Catalog seq/resolver 前；metadata 不属于 durable value。frame、checkpoint
  与 compaction 共享 stable byte encoding，ambient printer 不能改变 acknowledged payload；
- E6/L11：Recovery 的 parent、current Fence、predecessor、reservation、attempt、result 和 completion closure
  都由 admission 与 `valid-state?` 双重强制。零 effect 不能产生 completed Recovery；Manual 为不可逆终态；
- E8/L10：Recovery execution 需要不可序列化的 invocation session，并从 durable parent/token/reservation
  重载 authority。normal release 和 inspection 都从 Kernel entity 派生 adapter/domain/ref/fence；
- E9/L13：parent lifecycle 与 Generation/Activation/Lease/domain/current Fence 在 plan、reserve、effect 三处
  重验；free-floating 或 stale-fence authentic token 在 Adapter 前拒绝。production startup 先认证 Journal
  authority，错误 secret 下 Catalog LazySeq 零求值。

上述结论关闭 S9-1～S9-7 的本地确定性反例，但不提高 E9 的部署证据等级，也不授予 L5。R9、跨进程
writer fencing、真实 Adapter/容器及 OS/凭证/网络隔离证据继续 pending。

## 第十轮证据更新（2026-08-18）

- E3/E8/L10：Process start Receipt 原子定义 effect subject；Process/Recovery Token 必须在 Intent、Receipt、
  adapter、domain、resource、Generation、Activation 与 Fence 上完全一致。stop 从 State 重载 Token；不同真实
  Token substitution 和 active Production abort 在 effect 前拒绝；
- E5：Process/Lease inspection 只接受 trusted Receipt-backed entity，每次 inspection 均有 durable Intent 与
  terminal Receipt，非法 result 只留下 sanitized evidence；
- E6/L11：late-command wrong Token 在 plan append 前拒绝；normal release 非 durable result 一次调用后进入
  Manual/release-blocked，不能作为 transient failure 自动再次执行；
- E1/E7/L1/L12：Cons 不属于 durable representation，拒绝不遍历 lazy tail；Memory/File/checkpoint/compaction/
  restart 共用 exact value set。String 保留原始 code points，canonicalizer v2 的 encode/read equality 跨 backend
  成立。

这些结论关闭 S10-1～S10-5 的本地反例，但不提高目标环境 E9/L3 或授予 L5；R9、跨进程 writer fencing、
真实 Adapter/容器与 OS/凭证/网络隔离证据继续 pending。

## 第十一次证据更新（2026-08-18）

- E1/E3/E8/L10：effect Receipt 具有跨 Process/Lease 的永久 consume-once owner tombstone。Process start
  preimage 含 `process/id`；Receipt admission、claim 和 owner provenance/status attachment 是同一 event batch；
- E3/E6/E8/L10/L11：Managed Process start fresh-JVM matrix 覆盖 register 至 owner-linked 全部边界。
  Receipt 前按同一 Intent reconcile；不可判定时 durable Manual/orphaned；Receipt 后没有独立 link command；
- E5/E8：inspection 是 Kernel-owned special grammar，独立 replay executor 只调用 `inspect!`。source business
  operation 不选择 replay handler，hostile entity identity 在 State lookup 前 exact gate；
- E1/E2/E7/L1/L12：durable scalar admission 收紧到保守 encoder/reader fixed-point 域，Float、NaN 与 ±Infinity
  跨 Memory/File 同拒绝。独立 fold 补齐 release Manual 对 Lease 的多实体副作用；
- E6/E8/L10：所有 Adapter exception 先投影为 closed constant evidence，同一 terminal Intent restart 后不重复
  effect。

这些是本地 L3/L4 论证与反例 Gate 的恢复，不是未参与实现者 L5。目标 Provider、跨进程 writer lease、
OS/容器隔离和 R9 仍保持原证据等级与阻塞状态。

## 第十二轮证明边界补充（2026-08-18）

- E1/E5：Process start owner reservation 与 inspection shared effect-entry gate 成为 pre-effect invariant；
  双 start、stale Fence 和 terminal inspection 均以零 Adapter 调用拒绝；
- E3/E6/E8：Adapter 返回协议从“strict EDN”提升为 method-specific closed grammar。effect 后语义非法
  result 只能进入 durable Manual/block；pure Receipt admission 与 Journal publication 显式分离；
- E2/E7/L12：独立 fold observable 新增 Processes、start provenance、Receipt owners 和 consumed
  acquisition Receipts；删除/替换 claim、Process status/provenance 与 cross-type mutation 均改变 oracle；
- E3/E8/L10：Process fresh-JVM observation 使用 PID + start instant；conflict/unknown 不再伪装为 absent；
- L1/A15：durable Symbol/Keyword 域定义为 canonical encoder/EDN reader fixed point；
- E6/L11：Recovery result publication semantic failure durable Manualize 并消费 reservation。

这些是本地 L2/L3 回归与 L4 argument，不授予未参与实现者 L5。真实 OS marker trust、目标 Adapter、
跨进程 writer lease、容器/凭证/网络隔离及 R9 仍 pending。

## 第十三轮证明边界补充（2026-08-18）

- E1/E3/E8/L10：Process effect authority 必须先有唯一 Kernel owner；external identity 与完整 subject
  provenance content-addressed，PID/start instant/owner 在 stop 与 inspect 两侧一致；Process ↔ stop Recovery
  parent/token 是双向 invariant；
- E3/E6/E8：Adapter result protocol v2 是按 method 分离的 exact tagged union，并绑定 requested subject。
  Recovery 只有 `recovered`/`already-recovered` 可产生 step success，其余合法负状态 durable Manual；
- E1/E2/E7/L1/L12/A15：canonicalizer v3 将值固定点下沉到严格 UTF-8 bytes。Memory/File append admission、
  offset 与 content hash 使用同一判定，孤立 surrogate 不属于 durable domain；
- E2/E7/L12：独立 fold 覆盖 Process task begun/completed/cancelled 及 terminal result/reason，使这些 mutation
  必须改变 observable；
- E6/L11：Recovery publication 按稳定 request key 区分未提交、Journal 已提交但 State stale，以及
  State 已提交后的 hook failure；最后一种不产生矛盾 Manual 或二次 effect。

这些反例 Gate 恢复的是本地 L2/L3 证据与条件化 L4 argument，不是形式证明或未参与实现者 L5。目标
Journal/Adapter/OS、跨进程 writer fencing、容器隔离与 R9 保持原证据等级和 pending 状态。

## 第十四轮证明边界补充（2026-08-18）

- E3/E8/L10：Process Receipt 的 `:not-applied` 与 `:possibly-applied` 分支互斥；任何报告 external-ref 的
  Process 结果都必须同时产生 Recovery token、Process provenance、唯一 owner claim 和 durable continuation；
- E5/E8：inspection tag 不再被投影为 payload 真值。present envelope 绑定 requested external-ref，Process
  payload 还绑定 PID、alive 与完整 start identity；stale marker 的完整 subject 不等即 conflict；
- E1/E5/L1/L12/A15：frame、checkpoint、compaction/restart 从原始 bytes 执行严格 UTF-8、strict EDN 与
  canonical byte equality，checksum/hash 只在该 admission 之后具有语义证明价值；
- E5/E6/L11/L13：late-command Recovery ID 的 preimage 包含 exact command ID 与完整 parent/token provenance，
  Command ↔ Recovery 双向 closure 决定 cleaned evidence；
- E2/E7/L12：Process task terminal history 是 Kernel-owned observable，公开 audit 与语义 history 分离；
  独立 fold 拒绝缺 begun、重复 begun 或缺 active task 的 terminal trace；
- E6/L11/A12：Recovery 捕获边界内的 hostile `Throwable` 必须消费 reservation并形成 durable terminal
  evidence；JVM fail-stop 仍落入既有 crash/idempotency/reconciliation 前提，不能据此宣称无条件 exactly-once。

这些条目恢复 S14-1～S14-7 的本地反例 Gate，并加强 E3/E5/E6/E7/E8 的条件化论证；它们不提供真实
OS/存储/Adapter 证据，也不授予未参与实现者 L5。R9、跨进程 writer fencing 和目标环境验证继续 pending。

## 第十五轮证明边界补充（2026-08-19）

- E1/E3/E8/L10：`:possibly-applied` 只属于已预留 Process owner 的 start effect；Process Receipt、result
  identity、external-ref 与 Recovery payload 是 exact equality closure，普通 effect 不能留下无 owner 的
  物理对象；
- E3/E6/E8/L6：部分 Process effect 的 `:cleanup-required` 是 live、非终态 obligation；在 completed Recovery、
  verified absence 或 durable Manual 之前不释放 borrower，也不满足 quiescence；
- E5/E6/L11/L13：late Recovery 的唯一 identity preimage 作为 durable 字段保存并可重算；执行所需 token
  normalization 与 immutable identity preimage 分离，duplicate delivery 在 restart 前后是 stutter；
- E2/E7/L12：task begin 要求 non-nil strict-EDN ID 且不存在 active duplicate；stop 先验证 in-flight 再写
  draining，使失败命令保持零前缀；独立 fold 使用同一因果条件；
- E1/E2/E5/L1/L12/A15：Journal append 与 replay 复用同一 batch admission，exact schema、canonical ID/hash、
  offset/event-count、first anchor、request-key/event-id uniqueness 同时约束 Memory、File、restart、checkpoint
  和 compaction。

这些约束关闭 S15-1～S15-6 的本地确定性反例，并恢复相应 L2/L3 证据与条件化 L4 argument；它们不证明
目标存储原子性、跨进程 writer fencing、真实 Process/Adapter 行为或容器隔离，也不授予未参与实现者 L5。
R9 和目标环境验收继续 pending。

## 第十八轮证明边界补充（2026-08-19）

- E3/E8/L10：Process register exact grammar 与唯一 full-subject absent predicate 共同关闭跨 Process、owner、
  Generation 和 Fence 的 terminal evidence 复用；
- E3/E5/E6/L11/L13：delivery reservation 是 effect 前的全局 durable consume-once 点；terminal 必须携带由
  AppEventLog input/state-advanced 与 Root commitments 推导的 effect Receipt，公开 marker 没有合法 transition；
- E3/E6/L6/L13：completed result 在 delivery、late cleanup completed 或 durable Manual 前仍是 borrower、
  pending/ranking/timeout obligation；Generation revoke 只撤销 use authority，不销毁已发生效果的 pinned cleanup authority；
- E1/E2/E5/L1/L12/A15：Journal container format 与 event/checkpoint schema 独立。认证完整但不兼容的 frame
  不属于 torn tail，reader 无权 truncate；
- E3/E8/L10：Process handler/version 从 trusted Build 的 Catalog Runtime exact contract 解析，并在 effect 前与
  Receipt admission 两次证明，不再由 Kernel 对 adapter 名称分支猜测。

以上为第十八轮 14/43 content-addressed Gate 支持的本地 L2/L3 证据；R9 与 L5 仍 pending。

## 第十七轮证明边界补充（2026-08-19）

- E3/E6/E8/L6/L10：physical Process 的 `failed`/`revoked` 不再是 ranking terminal；`stopped` evidence 必须是
  exact Process token subject 的 completed Recovery 或 current trusted absent inspection。Recovery completed、
  explicit Manual 与 retry-exhausted Manual 都同批传播到 linked Process；
- E3/E5/E6/L11/L13：closed Run 中尚未 delivery/cleanup 的 authoritative Command Receipt 是可重建 pending
  obligation。active result 的 target 与 delivery identity 在 issue 时固定，Reducer 稳定 key 与 Kernel marker
  共同令 duplicate/restart delivery 成为 stutter；
- E3/E8/L10：Process handler/version 是 Receipt admission 的 adapter contract，而非 Recovery 执行阶段的猜测；
  Process register 不能引入 Kernel-owned task history，terminal task 必须有唯一 durable begun predecessor；
- E1/E2/E5/E7/L1/L12/A15：event occurrence ID 由 request-key/index/body 重算。每批保存 canonical command
  witness，post-migration replay 重新运行纯 `decide`，要求完整事件向量与 reply 相等，并验证 next State；因此
  known keyword、合法 hash 或两个共同接受伪造初值的 folds 都不足以证明 causal producibility；
- E1/E5/L11：migration 后再次验证 strict envelope、event IDs、唯一末尾 request event、outer reply 与 command
  producibility；Journal index、State tombstone 和 retry reply 必须 canonical-equal。

这些条目恢复 S17-1～S17-8 的本地 L2/L3 证据与条件化 L4 argument，不是目标环境形式证明，也不授予未参与
实现者 L5。R9、真实介质/OS/Adapter、跨进程 fencing 和 1000+ 轮目标 chaos 继续 pending。

## 第十六轮证明边界补充（2026-08-19）

- E3/E5/E8/L10：Process orphan 是 Kernel-owned inspection transition。其证明前提是 current trusted
  `:absent` Receipt 与 Process ID、start Receipt、external-ref、完整 physical identity 和 authority 同一；
  public status assertion 没有对应 concrete step；
- E3/E5/E6/L11/L13：late result 的 cleanup authority 由 Kernel 中唯一 trusted Receipt 决定。传输副本只能
  exact equal，缺失副本不等于缺失 token；每个 `cleaned? true` 仍要求对应 durable completed Recovery；
- E3/E6/E8/L6：Process token 的 outer authority 与 payload subject 在 Receipt admission 同时 exact/current。
  `cleanup-required` 的 pre-plan failure、adapter unavailable 和 logical timeout 必须终结为 completed Recovery
  或 durable Manual；pending、timeout、borrower 与 quiescence 使用同一分类；
- E2/E7/L12：Process task execution identity 是永久 consume-once。used set 是 durable tombstone，active 与
  terminal history 必须是其子集，terminal 后重复 begin 和迟到 terminal 都没有合法事件；
- E1/E2/E5/L1/L12/A15：Journal request envelope 与唯一末尾 committed event canonical-equal；event type
  属于闭合字母表，schema 只允许 current 或显式 migration 支持的 legacy version，future/unknown/missing
  envelope 在 replay 前拒绝。Memory、File、restart、checkpoint、compaction 共享该 admission。

上述十二条反例提供新的本地 L2/L3 证据并恢复 S16-1～S16-6 的条件化 L4 argument。它们不证明真实
存储原子性、跨进程 writer fencing、目标 Process/Adapter/OS 行为或容器隔离，也不授予未参与实现者 L5；
R9 和目标环境验收继续 pending。

## Kernel 简化第二轮位置索引（2026-08-21）

- E4/L8 Broker route/request custody：`kernel.broker` 的唯一 route authority/revision/tombstone projection；
- E3/E6/L6/L10/L13 Command delivery：`kernel.run-command` 的 result obligation、effect evidence 与 terminal closure；
- E6/L11 Progress：`progress-spec` 的唯一 12-kind inventory/authority view，以及 `kernel.progress-timeout` 的唯一
  pending dispatch 与 timeout admission/evolution；bulk discovery 对 1000 个 Command 只构建一次 view；
- E1/L3：顶层 `kernel/decide` 保留 closed-world 路由，领域 admission 仍在各 owner 内逐项执行；
- E1/E7/L12：共享 72-event alphabet、public `evolve` 和各领域 evolution 不变，顶层 invariant 只做 global/
  cross-domain 检查及领域结果聚合。

模块迁移不改变任何义务等级。305/2488 CI、两组固定 seed chaos 与本地预算 Gate 是覆盖证据，不授予目标环境
L3 或未参与实现者 L5；真实介质/Adapter/Process、跨进程 fencing 和长期目标 chaos 继续 pending。

## Kernel 简化第三轮证明位置索引（2026-08-21）

- E1/L3：command/event closed world 由源码 `case` form 推导，不维护第二份手工 routed/owner inventory；顶层
  runtime alphabet 与 Journal ingress 仍拒绝未知 Event；
- E3/E8/L10：Process start provenance、Receipt owner 与 inspection full subject 是
  `kernel.process-inspection` 的规范投影，admission/effect/invariant 边界不合并；
- E4/L8：Broker provider readiness 与 route authority 复用 `kernel.broker` 中的同一 assertion；
- E3/E6/L6/L10/L13：Generation Release status/workflow closure、Outbox terminal Receipt/borrower 与 Recovery
  node/token/result 各自有单一投影，decision 与 invariant 保持独立调用边界；
- E1/E7/L12：`:generation/manifest-consistency` 由 exact `:generation/activation-closure` 严格蕴含；ordinary
  live Intent 的 weak grant closure 由 `:intent/live-authority` 严格蕴含；acquisition consumption 的局部
  trust/entity/provenance 检查由 effect-owner 与 acquisition provenance closure 覆盖。

第三轮 mutation Gate 对被删除检查的代表性反例逐项确认 `valid-state?` 仍为 false；diagnostics ledger 记录唯一
被删除 invariant keyword、内部细节合并及 public outer error type 不变。invariant 数量 `72 -> 71` 是表达去重，
不是 validity 覆盖下降。State slots/schema/journal 保持 `37/3/2`，因此没有新增 migration 证明义务。

312/2518 CI、9-case/23-assertion review mutation matrix、3/82 exact route Gate、soak 与两个固定 seed chaos 是本地
L2/L3 证据；R9、目标介质/Adapter/Process/容器、跨进程 fencing 与未参与实现者 L5 继续 pending。

Review correction 进一步固定以下反例族：Process table key 与 provenance `:process/id` 必须独立相等；合法
schema-3 provenance/inspection 扩展只要 core projection 不变且 content ID 正确就继续有效；acquisition Receipt
closure 不得由可被清除的 physical discriminator 支配；同一 Generation 的重复 root role 保留引用次数。机械
namespace inventory 不再作为 mutation 证明，实际 mutation/expected/test-var 映射保存于第三轮 mutation evidence。
