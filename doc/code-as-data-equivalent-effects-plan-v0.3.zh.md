# Code-as-Data 内核“论文同等效果”工作计划 v0.3

状态：本地可实施项已完成；目标环境 L3 证据待部署验收，L5 独立复核按用户要求 pending  
目标：在不复用 Cordis 内核机制、也不宣称继承论文全部形式化定理的前提下，建立新内核自己的语义、证明义务和工程证据，证明它在明确边界内达到论文所要求的时间可组合性与空间可组合性效果。

本文是 `code-as-data-architecture-v0.2.zh.md` 的下一阶段执行计划。它不以“代码路径相似”或“现有测试通过”为验收标准，而以可证伪的外部合同为标准。

---

## 1. 最终目标

新内核需要证明以下总命题：

> 对任意满足前置条件的有限 Program、组件编排输入和边界操作，在任意允许的并发、失败与重启调度下：内核始终保持安全不变量；若执行达到静止状态，则其内部状态、依赖解析和受管理资源与从最终组件集合重新构建所得结果可观察等价；每个未完成工作最终进入成功、已回收、失败或 Manual 中的明确终态；Candidate 不会影响 Production。

这里的“论文同等效果”是行为等价，不是实现等价：

- Cordis 可以使用 Fiber、inverse accumulator 和 reactive coeffect。
- 新内核可以使用 Contribution、Refold、Generation、COW、Journal、Lease 和 Outbox。
- 两者不要求产生相同中间状态、事件数量、资源 ID 或执行轨迹。
- 两者必须满足相同层级的恢复、依赖顺序、绑定一致性、终止与静止态结果合同。

计划默认采用以下等价强度：

1. **过渡期安全**：切换、撤销、崩溃和恢复期间不出现跨版本写入、悬空依赖、越权效果或提前释放。
2. **运行中一致性**：已开始的 Run 保持旧 Generation 和旧绑定；新 Run 只看到原子发布后的新绑定，不允许一次 Run 混用新旧解析。
3. **静止态可观察等价**：系统排空后，与从最终 Program 和持久输入重新构建的结果等价。
4. **失败收敛**：失败不要求与成功轨迹合流，但必须被隔离并最终进入可审计的明确终态。
5. **Emission 边界**：外部不可逆输出只要求 withholding、幂等、补偿或 Manual 合同，不要求论文自身也未覆盖的严格撤销。

不追求逐事件 bisimulation。若未来要求“Provider 改变后，运行中的任意函数调用立即获得新 Provider”，则必须另立更强合同；Generation pinning 本身不提供该语义。

---

## 2. 约束、假设与非目标

### 2.1 必须显式成立的约束

以下条件必须由构建器、内核或部署边界强制，而不能只写在文档中：

- Program、Build、Catalog、Root、Recovery Handler 和 Generation Manifest 均为不可变、内容可校验的值。
- 依赖图有限；需要 Progress 的场景必须拒绝依赖环。
- 所有共享内部状态都经 Contribution、Root 或 Reducer 管理。
- 所有物理效果都经可信 Adapter；Adapter 之外没有 ambient authority。
- 所有边界效果在执行前已有 durable Intent，并携带不可伪造的 Generation、Activation、Grant 和 Fence 归属。
- Journal 的提交顺序是唯一的逻辑顺序；并发 Adapter 结果只通过内核事件进入状态。
- 每个 Adapter 定义自己的可观察等价、幂等性、查询能力、恢复能力和最坏失败终态。
- Candidate 与 Production 在进程、凭证、文件、网络和 Outbox 上均有结构性隔离。

### 2.2 活性证明需要声明的环境假设

Progress 不是无条件保证。证明和测试必须分别声明：

- Coordinator 最终获得运行机会。
- Journal 和 Root Store 在其声明的故障模型内最终可读写。
- Adapter 调用有 timeout，或能被 cancel/revoke 后进入 Manual。
- retry 有上限和退避，不存在无限的隐式重试。
- Worker 数量、依赖图和单次工作步骤在证明区间内有限。
- 外部系统若既不支持 idempotency 也不支持 query，则只承诺收敛到 Manual，而不承诺自动精确恢复。

### 2.3 非目标

- 不证明与论文内部 Fiber 状态逐步相同。
- 不证明任意 Java 对象、第三方库状态或未中介 I/O 可恢复。
- 不证明邮件、支付或已送达消息可以严格撤销。
- 不在第一轮证明多 Leader 或拜占庭故障下的分布式一致性。
- 不以 bounded model checking 或随机测试代替一般性证明；它们是反例搜索和工程证据。

---

## 3. 可观察等价

### 3.1 三层等价关系

定义三个不同强度的关系，避免把审计差异和业务差异混在一起。

#### K-equivalence：内核规范等价 `≃K`

忽略时间戳、随机 request ID、派生索引、checkpoint 位置和已压缩的物理布局后，以下内容相同：

- Active/Retained Generation 的 Program 与 Manifest；
- Owner Contribution 集合与 canonical Root；
- Run/Command/Intent/Lease 的逻辑状态和归属；
- Provider binding、borrow edge、fence 和未完成义务；
- 已提交 Emission 的业务幂等键与最终状态。

#### A-equivalence：Adapter 等价 `≃A`

由每个 Adapter 定义。例如：

- Workspace：canonical tree、权限和符号链接策略相同；临时文件名可以不同。
- Process：提供相同接口的健康实例集合与路由状态相同；PID 可以不同。
- Database：schema/version、可见记录和 writer fence 相同；物理页布局可以不同。
- Emission：相同业务幂等键至多产生一次业务效果，或存在已完成补偿；无法判断时状态为 Manual。

#### P-equivalence：论文目标等价 `≃P`

两个静止状态满足 `≃P`，当且仅当：

- 最终可用组件及其依赖满足关系相同；
- surviving components 对共享内部状态的贡献相同；
- Provider/Consumer 生命周期顺序没有被违反；
- 新工作观察到相同的依赖解析；
- 内部状态满足 `≃K`，边界资源满足对应 `≃A`；
- 历史可以不同，但所有差异均可审计，且没有未声明的外部业务差异。

### 3.2 从头构建基线

定义纯函数或可执行规范：

```clojure
(canonical-build final-program durable-inputs catalog-id)
```

它产生 canonical logical state 和 desired boundary state，不直接执行 Adapter，也不得读取运行期缓存、旧 Generation 指针或 Adapter 内存 handle。动态执行达到静止状态 `Q` 后，核心验收式为：

```text
observe(Q) ≃P spec-observe(canonical-build(final-program, durable-inputs, catalog-id))
```

实际边界状态通过各 Adapter 的 `≃A` 与 desired boundary state 比较。发生外部 Emission 时，比较对象还必须包含 durable emission ledger、补偿记录和 Manual obligation。

---

## 4. 从论文证明过程派生的新证明义务

| 论文结果 | 新内核对应命题 | 核心证明手段 | 主要工程证据 |
|---|---|---|---|
| Preservation，Theorem 59 | E1 状态保持 | 对每个 command/event 分情况证明 I1–I24 在 `decide/evolve` 后保持 | 生成式状态机测试、非法命令反例测试 |
| Recovery Exactness，Theorem 61 | E2 重建精确性 | Owner 删除、完整 Refold、增量 Refold 与 from-scratch build 等价 | Fold 差分、历史删除 metamorphic test |
| Terminal Recovery，Corollary 62 | E3 终态恢复 | Transition 关闭后不保留被删 Owner 的内部贡献；受管理 acquisition 达到 `≃A` 基线 | fresh-JVM crash/reconcile/recover 测试 |
| Ordering，Theorem 63 | E4 依赖顺序 | Borrow graph 和 release guard 保证 provider 先可用、后释放 | 随机拓扑、并发 drain/revoke 测试 |
| Resolution Coherence，Theorem 64 | E5 解析一致性 | Generation/Run/Command 固定 binding snapshot 与 fence | provider 切换、迟到结果、跨版本写入测试 |
| Progress，Theorem 66 | E6 明确终止 | 有限 DAG、有限 retry、timeout/cancel/revoke/manual 上的良基序或 ranking function | 虚拟时钟、故障调度、长期 soak |
| Confluence，Theorem 73 | E7 静止态规范形 | Journal 线性化、确定性 Refold、独立完成事件的交换引理 | schedule permutation、reference differential、model checking |
| System Boundary，§6.1 | E8 边界恢复 | 每个 Adapter 的 `≃A`、idempotency/query/compensation 分类 | 真实 Adapter 故障矩阵 |
| Sandboxing，§6.3 | E9 Candidate 非干扰 | Candidate 只能经受限 RPC 产生数据和 Candidate Intent | OS 级对抗测试、凭证与网络隔离测试 |

### 4.1 建议的引理顺序

证明文档应按依赖顺序编写，避免先声明最终结论再寻找依据：

1. **Canonical identity**：相同规范内容得到相同 ID，读取时重新校验内容。
2. **Replay determinism**：相同 checkpoint 与 journal suffix 得到相同 `≃K` 状态。
3. **Admission soundness**：所有被 `decide` 接受的命令，其事件应用后仍满足 I1–I24。
4. **Index reconstruction**：所有派生索引从权威实体重建后不改变命令判定结果。
5. **Refold deletion**：删除 Owner 后的 Root 等于只用剩余 Owner 从头 Fold。
6. **Incremental equivalence**：任意增删顺序下，增量 Fold 等于完整 Fold。
7. **Binding closure**：Run 所见 Program、Root、Activation、Lease、Grant 均来自同一 Manifest。
8. **Borrow protection**：存在传递 borrower 时，provider/lease/process 不可进入 Released。
9. **Resolution stability**：Run 生命周期内 binding 与 fence 不变，迟到结果不能写入新版本。
10. **Boundary reconciliation**：每个崩溃窗口最终得到一个 receipt、确认未执行、补偿完成或 Manual。
11. **Progress measure**：每个非终态转换都降低一个良基度量，或在有限次数后转入 Manual。
12. **Quiescent canonical form**：允许的完成顺序达到唯一 `≃P` 静止态。
13. **Candidate noninterference**：任意 Candidate trace 投影到 Production observable 都是 stutter。

每条引理必须记录：前置条件、状态投影、被允许忽略的差异、证明或测试方法、反例、当前证据等级。

---

## 5. 证据等级与完成标准

每项保证使用统一证据等级：

- **L0 — 声明**：只有设计描述，不视为已实现。
- **L1 — 示例**：单元测试或 happy-path 示例。
- **L2 — 反例搜索**：生成式测试、状态机测试、schedule permutation 或 bounded model checking。
- **L3 — 系统证据**：在生产等价边界上的集成测试；相关性质还须覆盖真实新进程、并发、`kill -9` 和磁盘恢复。
- **L4 — 论证**：一般性证明、机器检查模型，或逐 case 可审计的 refinement argument。
- **L5 — 独立复核**：未参与实现者复查假设、证明、模型与反例集。

“达到论文同等效果”的发布声明要求：

- E1–E9 均至少达到 L3；
- E1、E2、E4、E5、E6、E7 至少达到 L4；
- 全部 E1–E9 达到 L5；
- 不满足前置条件的 Adapter 必须降级为明确、可观察的较弱合同，不能以默认值隐去。

---

## 6. 工作阶段

### M0：冻结等价合同与假设账本

目标：先固定“要证明什么”，再修改实现。

工作项：

- 建立 `equivalence-contract` 文档，正式定义 `≃K`、每类 `≃A` 和 `≃P`。
- 为 Workspace、Process、Database、Network/Emission 分别填写 Adapter contract。
- 建立 assumption ledger，记录每个结论依赖的有限性、公平性、幂等、query、DAG 和存储假设。
- 将 I1–I24 分为：构造时保证、command admission 保证、`evolve` 保持、Adapter 保证和部署保证。
- 明确 Generation 语义：采用“旧 Run 继续、新 Run 原子切换、静止态等价”，而不是运行中动态替换引用。
- 修订实现状态表，将只有 L0/L1 证据的 Gate 标记为未验收。

退出门：

- 每个“同等效果”主张都有可观察量、前置条件和至少一个可令其失败的反例。
- 没有使用“安全”“等价”“幂等”“恢复完成”等未定义词。
- 架构文档、状态文档和测试命名使用同一套合同。

### M1：建立最小形式模型与共同 Oracle

目标：把证明对象从生产代码中抽离，形成可穷举的小状态模型。

工作项：

- 将现有 `reference-paper-model` 扩展为两个并列模型：Paper Observable Model 与 Cordure Abstract Model。
- 定义共同 orchestration alphabet：组件加入/删除、provider 出现/消失/换身份、加载成功/失败、run begin/complete、crash/restart。
- 定义从两边状态到共同 observable 的投影函数。
- 对共同语义建立 forward simulation：一个论文步骤可对应新内核零个、一个或多个抽象步骤。
- 对 Journal、checkpoint、retry 等论文没有的内部步骤使用 stuttering refinement。
- 用 bounded exploration 穷举小规模状态：至少覆盖多 provider、多 consumer、失败、切换、迟到完成和崩溃。

退出门：

- 所有共同输入轨迹在静止态满足 `≃P`，或产生一个已分类的语义差异。
- 差异只能通过修改合同、实现或明确缩窄目标解决，不能只为测试加入特判。
- Reference model 不被生产内核依赖。

### M2：关闭内核状态与身份完整性缺口

目标：先使“内核接受的任何命令都保持不变量”成立。

工作项：

- 在 Coordinator append 前增加统一 `validate-next-state`；`invariant-errors` 不再只是诊断接口。
- Generation staging 强制 activation ID 唯一，校验 Program/Build/Root/Binding/Lease 全部属于同一 Manifest。
- `run/begin` 只能借用 Generation Manifest 中声明且 binding 一致的 Lease。
- Intent、Outbox domain、Grant 和 Fence 从 Run/Generation 权威状态推导，不接受调用者覆盖。
- Root、Program、Command、Reducer、Outbox 全面执行 canonical EDN/no-handle 校验。
- Root/Blob/Program/Build/Receipt 读取时校验内容 ID，同一 ID 不得覆盖不同内容。
- Recovery Token 强制携带 Catalog ID 和 handler version；所有恢复入口都必须校验 registry。
- 修复 policy attenuation：内层策略只能取外层权限交集，不能增加 capability。
- 把 request/event 幂等 tombstone 纳入 checkpoint/compaction 后仍保留的权威状态。

退出门：

- 重复 activation、跨 Generation lease、错误 outbox domain、raw atom、policy 扩权和 compaction 后重放等已知反例全部成为回归测试。
- command generator 覆盖所有 command type；只通过 `decide` 产生事件。
- 随机合法序列始终无 invariant error；随机非法命令在 append 前被拒绝且不改变 Journal。
- 派生索引删除并重建后，后续 command 结果不变。

### M3：建立真正的 Candidate 非干扰边界

目标：把“可信代码检查不可信代码”落实到 OS 边界，而不是依赖 SCI 或调用约定。

工作项：

- 将 `invoke-pure` 的函数调用本身纳入 wall-clock timeout；超时后终止整个 Worker，而不是只取消 Future。
- Candidate Worker 使用独立进程或容器，限制 CPU、内存、进程数、文件路径、系统调用和网络出口。
- Candidate 只通过结构化 RPC 请求能力；不得获得 Adapter、Journal、RootStore、host namespace 或 Java handle。
- Secret 不再以明文参数调用 candidate callback；敏感操作保留在可信 Adapter 内，只返回去敏结果或 opaque reference。
- Catalog 编译时 stub 与运行时 binding 使用同一固定 Catalog artifact，并校验 Catalog ID。
- Sealed Evaluator 必须实际加载 candidate artifact、运行 candidate tests，并把测试输入、输出、Catalog、policy 和 artifact hash 写入评估 receipt。
- Candidate Outbox 只能进入 durable sink；Production Adapter 拒绝 Candidate Grant，即使调用路径绕过 dispatcher。

退出门：

- 无限循环、内存爆炸、fork、Java interop、宿主 namespace、任意命令、路径穿越、DNS/网络、旧 fence、伪造 grant 和 secret 派生泄漏均被拒绝或由 OS 强制终止。
- Candidate 任意轨迹在 Production observable 上满足 noninterference。
- 修改 candidate 内容但保持测试 harness 不变时，评估结果确实由 candidate 行为决定。

### M4：把跨步骤操作改造成可恢复状态机

目标：覆盖“效果发生、记录丢失、进程重启”的真正故障窗口。

工作项：

- 把 Command execution、Outbox commit、Generation release 和 Recovery execution 建模为显式 durable workflow。
- 每一步保存完整下一步所需数据，不能只保存待生成 Intent 的 ID。
- Supervisor 同时恢复 pending Command、Transition、Intent、Outbox、Release 和 Recovery。
- Workspace Adapter 从持久 head、operation marker 和 filesystem observation 重建 receipt，不能依赖旧 atom。
- Process Adapter 持久化可防 PID reuse 的 process identity，并通过独立 supervisor/cgroup/job object 检查和终止旧进程。
- Database Adapter 增加至少一个真实、可重启的测试实现；mock 只用于纯状态测试。
- 对每个 Adapter 填写四分支 decision table：已执行、确认未执行、状态未知可查询、状态未知不可查询。
- Generation 只有在所有 release obligation 已持久化后才能解除最后一个 owner。

退出门：

- 在设计文档列出的每个 crash point 使用全新 JVM 和全新 Adapter 实例重启。
- 多次连续 crash 后仍无重复资源、提前释放、丢失 borrower 或永久 pending。
- 不可判定的外部状态进入 Manual，携带原因、证据和允许的人工动作。
- 所有非 Manual 路径最终得到唯一 terminal receipt 或已完成 compensation。

### M5：补齐空间可组合性的等效语义

目标：用 Generation、binding snapshot 和 Borrow Graph 达到论文 Ordering 与 Resolution Coherence 的效果。

工作项：

- 定义 Provider Interface Contract：操作集合、效果分类、capability 要求、schema/version compatibility 和 `≃A`。
- 构建时拒绝 dependency cycle、缺失 provider、二义性解析和不兼容 provider。
- Provider 只有在 readiness receipt 持久化后才能进入 Generation binding。
- Consumer Run/Command 创建时原子固定 binding；生命周期内不可改变。
- Provider identity、scope 或 compatibility 改变时构建新 Generation；只重建受影响 activation，其他 activation 可按证明过的兼容规则复用。
- Stable Broker 改为 Journal/Root 驱动的不可变 route root；发布使用 compare-and-swap 或 Coordinator 线性化。
- Broker route、provider lease 和 in-flight request 建立 borrower edge；流量为零且所有 consumer 排空后才能释放旧 provider。
- Revoke 更新 fence；旧 Run 可以清理，但不能再产生新的有效边界效果。

退出门：

- Provider 总在 Consumer 可用前 ready，并在所有绑定 Consumer 退出后才 release。
- 同一 Run 的所有调用观察同一 binding；Provider 切换只影响切换后的新 Run。
- Provider 出现、消失和换身份的共同轨迹与 Paper Observable Model 在静止态满足 `≃P`。
- 无依赖变化的组件不发生可观察重建；内部优化是否复用对象不属于合同。

### M6：证明 Progress 与静止态规范形

目标：完成从安全性到活性和合流性的提升。

工作项：

- 为每类非终态定义 ranking tuple，例如：未处理 journal obligation 数、依赖高度、剩余 retry、drain borrower 数和 recovery step 数。
- 证明每个内部转换降低 ranking；等待外部输入的状态必须带 deadline，超时后转 Cancel/Revoke/Manual。
- 区分 success confluence 与 failure containment：成功静止态要求唯一 `≃P` 规范形，失败只要求影响隔离和明确终态。
- 证明 serial journal 顺序固定有冲突操作；对独立 completion event 建立交换引理或 canonical ordering。
- 证明 owner removal、cutover、rollback、provider replacement 在排空后等于从最终 Program 从头构建。
- 证明 checkpoint、compaction、restart 和重复 delivery 对 observable 只是 stutter。
- 编写与论文 Theorem 59、61、63、64、66、73 对照的 proof document，逐条列出替换的定义和更改的假设。

退出门：

- 不存在没有 timeout、cancel、revoke 或 Manual 出口的非终态。
- 有限模型中所有公平路径最终静止；状态空间耗尽结果和边界必须记录。
- schedule permutation 对独立事件产生同一 `≃P` 结果。
- proof document 的每个结论都有可定位的代码强制点和测试证据，且明确区分证明、模型检查和经验测试。

### M7：案例、长期运行和独立验收

目标：证明模型不仅对玩具状态机成立，也能支撑论文所针对的动态系统。

工作项：

- Cordis-like 案例实际执行 provider add/remove/change、consumer activation、failure 和 drain，不直接写入 `:passed`。
- Koishi-like 案例覆盖 command、middleware、adapter、scope 和多 provider broker。
- Agent Harness 案例实际编译和运行 candidate artifact，执行 sealed tests、cutover、rollback 和旧 Run drain。
- 建立长时 chaos suite：随机 proposal、candidate failure、cutover、rollback、worker crash、coordinator crash、provider failure 和外部超时。
- 监测 Root/Blob、retained generation、borrower、process、pending intent、outbox 和 manual queue 的有界增长。
- 记录性能基线，但性能退化不能通过放宽正确性合同解决。
- 邀请独立 reviewer 复查 assumption ledger、proof obligations、模型、反例集和 Adapter contracts。

退出门：

- 三个案例使用真实执行路径，不允许测试专用的成功捷径。
- 长期运行结束后无未解释资源泄漏或 pending obligation。
- 所有 E1–E9 达到第 5 节要求的证据等级。
- 独立 reviewer 能从空白环境复现实验并签署仍然成立的假设范围。

---

## 7. 测试矩阵

### 7.1 状态机生成测试

生成器必须覆盖：

- Revision/Program/Build/Catalog；
- Contribution 增删、冲突和复用；
- Generation stage/ready/activate/drain/retain/release；
- Run、Command、Stream、Process 和 Recovery borrower；
- Grant、Fence、Intent、Receipt 和 Recovery Token；
- Outbox stage/commit/reconcile/compensate/manual；
- Provider add/remove/change/fail 和 broker route；
- checkpoint、compaction、duplicate request 和 schema migration；
- 合法与非法 command，并保证 shrink 后的反例仍经过公开入口。

至少同时使用三类 Oracle：

1. `invariant-errors` 检查安全性质；
2. from-scratch rebuild 检查规范形；
3. Paper/Cordure 双模型投影检查 `≃P`。

### 7.2 崩溃矩阵

每个 workflow 在以下通用边界终止整个 JVM：

```text
command/transition 创建前后
intent 创建前后
adapter 调用前后
adapter durable marker 前后
receipt 写入前后
业务状态完成事件前后
borrow edge 创建/删除前后
generation publish 前后
release obligation 创建前后
outbox commit/compensation 前后
checkpoint/compaction 替换前后
```

重启必须创建新的 Coordinator、Journal、RootStore、Supervisor 和 Adapter 对象；复用同一进程内 atom 的测试不计入 L3。

### 7.3 并发与调度测试

- begin-run 与 cutover；
- complete-run 与 release；
- provider failure 与 consumer drain；
- revoke 与 adapter dispatch；
- receipt 与 timeout；
- duplicate delivery 与 compaction；
- 多个独立 receipt 的所有可行完成顺序；
- broker route publish 与 in-flight request。

独立操作应产生相同规范形；非独立操作必须由 Journal 顺序给出唯一结果。

### 7.4 安全测试

- candidate 任意进程执行和子进程逃逸；
- JVM/Java interop、反射、classloader 和 host namespace；
- 文件路径、符号链接和 workspace 越界；
- DNS、loopback、metadata service 和未经授权网络；
- secret 原值、拼接、编码、hash 和异常信息逸出；
- forged grant、跨 Generation lease、旧 fence 和 domain 混淆；
- raw handle、惰性序列、不可序列化对象和超大输出。

“检测不到 secret 派生值”不能作为安全机制。Candidate 不应接触 secret 明文。

---

## 8. 交付物

计划完成时至少应存在：

- `doc/equivalence-contract-v0.3.zh.md`：三层等价关系和 Adapter contracts。
- `doc/proof-obligations-v0.3.zh.md`：E1–E9、引理、假设、证明状态和代码映射。
- `doc/assumption-ledger-v0.3.zh.md`：所有环境假设、失败模式和降级合同。
- 扩展后的 `reference-paper-model/`：共同输入、共同 observable 和差分 runner。
- Cordure abstract model：与生产实现无 I/O 依赖的小状态规范。
- 全 command state-machine generator 与 shrinkable counterexample corpus。
- fresh-JVM crash harness 和真实 Adapter integration suite。
- Candidate sandbox adversarial suite。
- 三个不含成功捷径的端到端案例。
- 经重新审计的实现状态表；每个 Gate 标注 L0–L5 证据等级。

---

## 9. 优先级与关键路径

关键路径为：

```text
M0 等价合同
  → M1 抽象模型
  → M2 内核保持性
  → M4 持久恢复
  → M5 空间语义
  → M6 Progress/规范形证明
  → M7 独立验收
```

M3 Candidate 边界可在 M1 后与 M2 并行，但在 M4、M5 的 Production 集成验收前必须完成。

在完成 M2–M4 之前，不增加新的 Adapter、分布式 Coordinator 或动态扩缩容功能。当前最重要的不是扩大功能面，而是关闭会否定核心命题的反例。

---

## 10. 停止条件与最终发布声明

只有同时满足以下条件，项目才可以声明“在规定边界内达到论文同等效果”：

1. `≃P`、全部 `≃A` 和 assumption ledger 已冻结并有版本。
2. I1–I24 对所有公开 command 都由 admission 与 transition 保持性覆盖。
3. E1–E9 达到规定证据等级，并通过独立复核。
4. 论文共同语义轨迹与新模型的静止态差异为零；非共同语义均被明确列为扩展或非目标。
5. 所有已知反例都成为永久回归测试。
6. fresh-JVM crash suite、并发调度、candidate 对抗和长期 chaos 全部通过。
7. 外部系统无法自动恢复的情形明确进入 Manual，没有“推测成功”或静默重试。
8. 实现状态文档不再用测试数量代替语义保证，而逐项链接合同、强制点、证明和反例测试。

建议最终使用以下限定性表述：

> Cordure 在声明的单 Coordinator、有限无环依赖、可信持久存储和受中介 Adapter 边界内，通过重建式状态、版本固定和持久恢复，达到与论文时间/空间可组合性目标相同的静止态效果与过渡期安全；其外部 Emission 保证受各 Adapter 的幂等、补偿或 Manual 合同限制。

在上述条件未全部满足前，应称为“面向论文同等效果的实现原型”，不称为已验证替代内核。
