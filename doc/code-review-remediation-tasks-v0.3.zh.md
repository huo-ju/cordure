# Code Review 修复任务 v0.3

状态：R0–R8 本地代码关闭；R9/独立复核 pending  
审查日期：2026-08-16  
适用合同：`:cordure/equivalence-v0.3`  
上游文档：

- [架构设计 v0.2](code-as-data-architecture-v0.2.zh.md)
- [论文同等效果计划 v0.3](code-as-data-equivalent-effects-plan-v0.3.zh.md)
- [证明义务 v0.3](proof-obligations-v0.3.zh.md)
- [实施状态 v0.3](implementation-status-v0.3.zh.md)
- [目标环境验收](deployment-acceptance-v0.3.zh.md)

## 1. 目的与当前判定

> 2026-08-16 follow-up：`code-review-follow-up-v0.3.zh.md` 重新打开的 F1–F7 已完成后续
> 修复。特殊 Intent provenance、release durable Manual、retained re-activate、Kernel-owned
> progress grammar、Journal desired Root、Catalog/runtime 双重身份、pure decide、Broker content
> CAS/Fence 已落入公开 command、统一 invariant 或 effect-time 边界并有回归。R9 仍为外部 pending。

> 2026-08-17 round-2 follow-up：`code-review-follow-up-v0.3-round-2.zh.md` 的 S2-1–S2-6
> 已完成本地修复。新增可信 acquisition Receipt 物理 Lease、standalone release 内部 ingress、
> production finite-exit/全局 ranking admission、pre-effect durable Manual、Program/IR/Build/Catalog
> closure + 非 EDN build attestation、Broker authority revision CAS、ordered desired pointer、独立
> Journal/真实 Adapter effect oracle。F7 未重新打开；R9/独立复核仍为外部 pending。

本文把 2026-08-16 的代码复核意见转换为可实现、可回归、可验收的修复任务。

当前代码已经形成 Program、Root、Generation、Borrow Graph、Intent/Receipt、Lease、Outbox、
Candidate Worker、恢复工作流和验证工具的主体机制；现有基线为：

- `clojure -T:build ci`：103 tests、1035 assertions，0 failure / 0 error；
- `clj-kondo --lint src test reference-paper-model/src`：0 error / 0 warning；
- fresh-JVM、状态机、bounded exploration、soak/chaos 等本地验证路径存在。

但测试通过不等于 E1–E9 已成立。本轮复核发现了能被公开入口接受、同时违反设计语义的
可执行反例。因此，在本文 P0/P1 任务关闭、证明重新定级、目标环境 L3 和独立 L5 验收完成前，
项目发布声明必须继续限定为：

> 面向论文同等效果的实现原型；尚未成为已验证的替代内核。

## 2. 优先级与统一完成规则

| 优先级 | 含义 | 发布规则 |
|---|---|---|
| P0 | 可产生越权 Production effect、永久资源泄漏或破坏核心恢复语义 | 全部关闭前禁止进入替代内核验收 |
| P1 | 否定 E1–E9、I1–I24 或关键证明前提 | 全部关闭前不得提高相关证据等级 |
| P2 | 危险兼容 API、误导性合同或次级边界缺口 | 正式发布前关闭或明确移出可信路径 |
| EXT | 需要真实部署、外部 Adapter 或独立 reviewer | 代码完成不等于该任务完成 |

每个代码任务统一要求：

1. 先添加能在旧实现上失败的最小回归测试；
2. 修复必须落在公开 command admission、统一 invariant 或可信边界上，不能只修复某个 helper；
3. 非法命令必须在 Journal append 前拒绝，且 state、offset、外部效果均不改变；
4. crash/restart 性质必须创建新的 Coordinator、Journal、RootStore、Supervisor 和 Adapter 对象；
5. 修复后同步更新 `proof-obligations-v0.3.zh.md`、`refinement-argument-v0.3.zh.md` 和
   `implementation-status-v0.3.zh.md`，不得仅更新测试数量；
6. 任何证据升级都必须满足计划中 L0–L5 的原定义。

## 3. 任务总览

| ID | 优先级 | 任务 | 主要义务 | 依赖 |
|---|---:|---|---|---|
| R0 | P0 | 关闭 Released Generation 的授权与效果逃逸 | E1、E5；I6、I15、I17 | 无 |
| R1 | P0 | 将 Generation release 改成原子、可恢复工作流 | E3、E4、E6；I5、I15、I16 | R0 |
| R2 | P1 | 补齐 command admission 与关系不变量 | E1、E4、E6；I12、I21 | R0、R1 |
| R3 | P1 | Root 全边界拒绝 raw host handle | E1、E2；I11、I23 | 无 |
| R4 | P1 | 统一 Catalog 编译、运行和恢复解释 | E1、E5、E8、E9；A13 | R3 |
| R5 | P1 | 删除 Production Broker 的非持久切换路径 | E4、E5、E7 | R1、R2 |
| R6 | P1 | 重建 Progress 工作流、调度与良基度量 | E6 | R0–R2 |
| R7 | P1 | 把 Paper oracle refinement 到生产 Kernel | E2、E5、E7 | R0–R6 |
| R8 | P2 | 收口旧 Candidate/Secret 兼容 API | E9；A9、A11 | R4 |
| R9 | EXT | 完成目标环境 L3 与独立 L5 验收 | E1–E9 | R0–R8 |

建议执行顺序：

```text
R0 → R1 → R2 ─┬→ R5
               ├→ R6 → R7
R3 → R4 → R8 ─┘
全部代码任务 → R9
```

## 4. P0 修复任务

### R0：关闭 Released Generation 的授权与效果逃逸

#### 问题

当前组合允许以下轨迹：

```text
Generation active
→ 注册 Production Grant
→ drain/release Generation
→ Grant 仍为 active
→ 创建新的 Production Intent
→ dispatcher 授权
→ Adapter effect 成功
→ Kernel 仍认为状态有效
```

原因分布在：

- `kernel.clj` 的 `:grant/register` 没有限制 Generation 生命周期；
- `:generation/released` 不撤销或终结关联 Grant；
- `:intent/create` 只拒绝 `:revoked`，不拒绝 `:released/:failed`；
- 普通 Intent 不建立 borrower，也不强制引用一个 live parent borrower；
- `adapter/authorize-intent!` 不检查 Generation/Activation 状态和 live borrower。

#### 必须修改

1. 定义并实现显式的 Generation × domain × intent-kind 授权矩阵：
   - Candidate 验证操作只允许 Candidate 生命周期和 Candidate domain；
   - 新 Production 业务操作只允许可接收新工作的 Generation；
   - draining/retained 状态只能执行由既有 live Run/Command/Outbox/Recovery 派生的清理、
     补偿或已持久化操作；
   - failed/released/revoked Generation 不得创建新的普通业务 Intent；
   - Release/Recovery 使用专门的 intent-kind 和独立 admission 规则。
2. `:grant/register` 必须校验 Generation 和 Activation 生命周期。
3. Generation 进入 terminal 状态时，原子撤销或终结所有不再合法的 Grant。
4. Intent 必须满足以下二选一：
   - 在创建事件中原子建立自己的 borrower；或
   - 引用并验证一个仍为 live、归属相同 Generation/Activation 的 parent borrower。
5. dispatcher 在 effect 前重新验证：Generation、Activation、Grant、Fence、domain、operation、
   parent borrower 和 intent status；不能只相信创建时检查。
6. `invariant-errors` 增加 active Grant、pending/dispatched Intent 与 Generation 生命周期、
   Activation、parent borrower 的闭包检查。
7. Release、Revoke、timeout 与 late result 必须明确处理尚未终结的 Intent，不得让它们成为
   无 borrower 的后台效果。

#### 回归测试

- `released-generation-cannot-register-grant`
- `released-generation-cannot-create-intent`
- `released-generation-pending-intent-cannot-dispatch`
- `generation-release-revokes-or-terminalizes-grants`
- `ordinary-intent-requires-live-parent-borrower`
- `adapter-direct-path-rechecks-generation-and-borrower`
- 同一反例分别覆盖 helper、公开 command 和直接 dispatcher 路径。

#### 退出门

- 上述旧轨迹在 Journal append 前被拒绝；
- 任意 `:released/:failed/:revoked` Generation 不存在 active 普通 Grant；
- 任意 pending/dispatched 普通 Intent 都被 live borrower 保护；
- 手工构造上述非法关系时，`invariant-errors` 必须报告精确错误；
- 生成式测试包含 release 与 intent/grant 的交错顺序。

### R1：将 Generation release 改成原子、可恢复工作流

#### 问题

`lifecycle/release-generation!` 当前先提交 `:generation/release`，再逐个为 Lease 创建 release
Intent。若进程在两步之间崩溃，会留下：

```clojure
{:generation/status :released
 :lease/state :ready
 :external-ref "仍存在"
 :owner-generations #{}
 :release-intent/id nil}
```

该状态被 `valid-state?` 接受。Supervisor 会检查资源仍存在，但不会为已 released Generation
补建 release obligation，造成永久泄漏。

现有 fresh-JVM release 测试从 `:lease/plan-release` 开始，且被释放 Generation 的 Manifest
没有包含该物理 Lease，因而没有覆盖这个窗口。

#### 必须修改

1. 为 Generation release 建立显式 durable workflow，例如：

   ```text
   :draining/:retained/:failed
   → :release-planned
   → 所有 Lease release obligations/Intents 已持久化
   → owner detach
   → Adapter reconcile/recover + Receipt
   → :released 或 :manual-reconciliation
   ```

2. 单个原子 command/event batch 必须保存继续恢复所需的完整数据：
   - Generation ID、Lease 集合和依赖顺序；
   - 每个物理 Lease 的 pinned Recovery Token、Catalog、handler/version、Fence；
   - virtual Lease 的确定性本地释放计划；
   - attempt、deadline、retry/Manual policy。
3. 在所有 release obligation 持久化前，不得解除最后一个 Generation owner。
4. Generation 只有在所有必需 Lease 已 released、明确保留/共享，或进入可审计 Manual 后，
   才能进入最终 `:released`。
5. Supervisor 必须从任一中间 durable prefix 继续，而不是根据当前外部对象“看起来存在”结束。
6. Release token 必须与 Lease 上持久化的 token/handler/Catalog/fence 相符；调用者不能提供一个
   指向其他资源的任意 token。
7. 对依赖 Lease 按恢复 DAG 顺序执行；失败不得提前解除仍需保护的 borrower/owner。

#### fresh-JVM crash matrix

新增一个真正包含物理 Lease 的 Generation，并至少覆盖：

- release workflow 创建前；
- workflow/全部 Intent 持久化后；
- 每个 owner detach 前后；
- Adapter 调用前；
- 外部释放完成、Receipt 丢失；
- Receipt 持久化、Lease 状态未更新；
- 全部 Lease 终结、Generation 尚未终结；
- Generation 最终 released 后。

每个 crash point 至少验证：无重复释放、无永久泄漏、无提前 owner detach、无遗漏 borrower、
无未分类 pending；不可判定时必须进入 Manual。

#### 退出门

- 不可到达“released Generation + 无 owner 的物理 ready Lease + 无 release obligation”状态；
- Supervisor 可从所有 crash prefix 收敛；
- 三次连续 fresh-JVM crash 后仍满足相同结论；
- M4 的 Generation release 要求才可重新标记为本地 L3。

## 5. P1 状态与执行边界任务

### R2：补齐 command admission 与关系不变量

#### 已确认缺口

1. Generation `ready` 后，Lease 可变为 `failed`，随后仍能 `activate`；
2. `:lease/attach-owner` 可把 Manifest 外 Lease 挂到任意 Generation；
3. `:lease/detach-owner` 没有完整的 Generation 生命周期和 Manifest 约束；
4. `:receipt/record` 接受任意 status，例如 `:banana`；该 Intent 随后不再被视为 pending，
   `quiescent?` 仍返回 true；
5. Broker route 发布后 Lease 若失败，`:broker/request-begin` 只检查 route membership，
   不重新检查 Lease readiness 和 route Generation 生命周期。

#### 必须修改

1. `:generation/activate` 原子重验完整 Manifest：
   - 全部必需 Lease 当前仍为 ready；
   - Provider Lease 的 readiness Receipt 与当前 contract/fence 相符；
   - 全部必需 Process 当前仍为 running；
   - Activation、binding、Root、Lease owner 关系仍闭合。
2. 或者在 Lease/Process health 变化时原子使尚未激活的 ready Generation 失效；即使采用该方案，
   activate 仍需做最终防御性重验。
3. Owner 关系必须双向一致：
   - `generation.lease-ids` 包含 Lease，当且仅当 Lease 声明该 Generation owner；
   - 共享/保留等例外必须通过显式状态和合同表达；
   - 若 attach/detach 仅供内部 workflow 使用，应从公共 command 集移除或增加不可伪造的前置状态。
4. 为 Receipt、Intent、Lease、Generation、Outbox、Process 建立集中状态枚举和转换表；
   `:receipt/record` 至少只接受定义过的 terminal Receipt status。
5. 未知状态永远不能被 `quiescent?` 当成成功终态。
6. `:broker/request-begin` 重验 route、Generation、Activation、Lease readiness、readiness Receipt
   和 Fence；健康失败后必须停止接受新请求。
7. 为上述关系增加 `invariant-errors`，而不是只在 helper 中检查。

#### 回归测试

- `activate-rejects-failed-manifest-lease`
- `activate-rejects-non-running-process`
- `foreign-lease-owner-is-rejected`
- `manifest-owner-closure-is-bidirectional`
- `receipt-rejects-unknown-status`
- `unknown-status-is-never-quiescent`
- `broker-request-rejects-failed-provider`
- 所有非法 case 验证 Journal offset 和 state 不变。

#### 退出门

- 上述反例均进入回归集；
- public command generator 不再只验证“command type 被路由”，而是生成状态相关的合法/非法关系；
- E1 的逐 command case argument 与实际状态枚举一致。

### R3：Root 全边界拒绝 raw host handle

#### 问题

`root/make-root` 只调用 `canonical-value`，没有调用 `assert-edn!`；`canonical-value` 对未知
`IObj` 去 metadata 后原样保留。Atom 因而会以同一个宿主对象进入 Root，后续 mutation 会改变
已寻址内容。

#### 必须修改

1. `make-root` 在计算 ID 前对 canonical content 和 parents 执行 durable EDN 校验；
2. Memory/File RootStore 在 `put-root!` 和读取后都重新执行 EDN 与 content-ID 校验；
3. `apply-pure-step` 对 step 输出执行 EDN 校验；
4. Workspace manifest、Reducer initial state、migration 和所有直接 Root 构造入口使用同一校验；
5. 拒绝 Atom、Object、Var、Future、InputStream、LazySeq、Transient、byte-array handle 等未显式
   编码的宿主对象；二进制数据必须先进入 BlobStore；
6. 错误必须统一为可审计的 `:kernel/raw-handle` 或更具体 Root 错误。

#### 回归测试

- `make-root-rejects-atom-before-hash`
- `root-store-rejects-forged-raw-handle`
- `pure-step-rejects-non-edn-output`
- `mutating-caller-owned-value-cannot-change-stored-root`
- File RootStore 重启后仍能校验所有接受对象。

#### 退出门

- Root 中不存在 `canonical/edn-value? = false` 的内容；
- M2 明确列出的 raw-atom 反例关闭；
- I11/I23 的责任表和代码强制点一致。

### R4：统一 Catalog 编译、运行和恢复解释

#### 问题

Build 阶段为非 core Catalog symbol 创建返回 `nil` 的 SCI stub，因此包含自定义 symbol 的 handler
可以通过编译；`sandbox/invoke-artifact` 和 Candidate Worker 运行时却没有加载同一 symbol binding，
首次调用才报 `Unable to resolve symbol`。

#### 必须修改

1. 定义不可变 Catalog Runtime Artifact，至少包含：
   - Catalog ID、compiler/canonicalizer version；
   - symbol → namespace/name/version/contract 描述；
   - 可用于可信 registry 定位实现的稳定键；
   - Candidate policy、Adapter contract、Recovery handler contract。
2. Build validation、local invocation、Candidate Worker 和 Recovery registry 必须从同一个
   Catalog ID/Runtime Artifact 构造 namespace bindings。
3. 宿主函数实现留在可信 registry，不直接序列化 Java/Clojure function 到 Build；registry key、
   symbol、version 与 Catalog 内容必须逐项匹配。
4. 缺少 runtime implementation 时在 Build/Worker 启动阶段拒绝，不能等到第一次业务调用。
5. Candidate 不得通过 Catalog binding 获得未登记 namespace、Java interop、Adapter 或其他
   ambient authority。
6. Recovery handler registry 不得默认为可选绕过；使用自定义 handler 的生产路径必须提供并校验。

#### 回归测试

- `custom-catalog-symbol-compiles-and-runs`
- `missing-runtime-symbol-rejected-before-build-publication`
- `catalog-id-mismatch-rejected-by-worker`
- `catalog-version-mismatch-rejected-by-recovery`
- `worker-restart-loads-identical-catalog-runtime`
- `candidate-cannot-inject-runtime-binding`

#### 退出门

- 自定义 Catalog symbol 不再出现“编译成功、运行无法解析”；
- A13 的编译、运行、Worker、Recovery 四个强制点使用同一 artifact identity；
- 对应证据可从声明提升到系统测试后再重新定级。

### R5：删除 Production Broker 的非持久切换路径

#### 问题

已经存在 `publish-durable-route!`，但 `supervise-lease-health! :broker-switch` 仍调用基于 Atom 的
`provider/switch-provider!`。该路径：

- 不写 Journal，重启后丢失；
- 不建立 route borrower；
- 并发调用分别基于旧 Root 计算 next Root，CAS 失败后只重试发布旧计算结果，可能覆盖其他更新。

#### 必须修改

1. Production health supervisor 只允许通过 Coordinator 的 `:broker/publish-route` 修改 Route Root；
2. `expected-root/id` 冲突后必须读取最新 Root、重新应用语义 operation，再生成新 Root；
3. Atom StableBroker API 改为测试专用、明确 deprecated，或完全移除公共导出；
4. route publication 与 route borrower 原子建立；旧 route 的 in-flight request borrower 继续保护
   旧 Generation/Lease；
5. Provider health 变差后，新 route/request admission 立即拒绝或切换，不能仅返回一个非持久
   `:paused` 描述。

#### 回归测试

- `broker-health-switch-survives-fresh-jvm-restart`
- `concurrent-route-updates-recompute-after-conflict`
- `route-update-does-not-lose-independent-provider-change`
- `old-request-pins-old-route-until-complete`
- `failed-provider-accepts-no-new-request`

#### 退出门

- Production 代码搜索不到绕过 Coordinator 的 Route Root mutation；
- crash/restart 后路由等于 Journal 最后成功发布的 Root；
- 并发合法更新不发生 lost update。

## 6. P1 证明与模型任务

### R6：重建 Progress 工作流、调度与良基度量

#### 问题

当前证明使用：

```text
μ = [未完成 obligation 数, retry 剩余数, deadline 距离, recovery step 数]
```

但真实工作流会在父 obligation 尚未终结时创建新的 obligation，例如：

- pending Command 创建 Intent；
- pending Outbox 进入 committing 并创建 Intent；
- Generation release 创建多个 Lease release obligation；
- Recovery/compensation 展开子步骤。

因此 obligation 数可能上升，现有“每个非 stutter 转换都降低 μ”的论证不成立。bounded explorer
只处理固定 obligation 集合，也没有覆盖上述 spawning。`start-runtime!` 启用 hard gate，但没有启动
负责按 logical time 持续提交 timeout command 的执行器。

#### 必须修改

1. 定义完整 durable workflow 状态机，显式包含父子 obligation 的创建、执行、终结和 Manual；
2. 使用能覆盖 spawning 的良基度量，例如 phase rank + 剩余展开预算 + 子 obligation multiset：
   - 每个 workflow 在 admission 时获得有限、不可增加的工作预算；
   - 创建子 obligation 必须消耗父预算；
   - 子完成、retry、deadline、Manual 在字典序或 multiset order 上严格下降；
   - 不允许任意 handler 动态增加无限工作。
3. hard gate 不只检查字段存在，还要验证：workflow handler 存在、retry/attempt 一致、deadline
   可调度、timeout policy 可执行、子图有限且无环。
4. 明确实现 logical-time driver：
   - 由 Supervisor 服务持续调用 `due-obligations/timeout-commands`；或
   - 将其声明为部署必需组件，并由 deployment evidence 证明其公平运行。
5. Process/Adapter timeout 不得仅修改逻辑状态并释放 borrower；物理效果未知时 borrower 必须继续
   保护资源，直至 recover/query/Manual obligation 持久化。
6. 更新 bounded explorer，使其包含生产工作流的 obligation spawn、crash/restart、retry 和 Manual。

#### 回归与模型测试

- Command → Intent 的 measure 下降证明；
- Outbox → Intent/compensation 的 measure 下降证明；
- Generation → 多 Lease release 的 measure 下降证明；
- Process timeout 后外部进程仍活时不得错误释放保护；
- logical-time driver 最终提交所有 due timeout；
- explorer 必须能发现故意加入的无限 spawn、无限 retry 和无 handler 反例；
- 生产 workflow 与抽象模型做 transition differential，而不是只比较最终计数。

#### 退出门

- 对每种生产 workflow 给出逐 transition、可审计的下降表；
- bounded explorer 覆盖 obligation creation，且无 ranking violation、无非终态 dead end；
- 在 A3–A8 和新增 scheduler 假设下，所有 obligation 最终进入成功、回收、失败或 Manual；
- 完成前将 E6/L11 从 L4 argument 降级为实际证据等级。

### R7：把 Paper oracle refinement 到生产 Kernel

#### 问题

当前 Paper/Cordure 双模型是两套手写抽象实现。Cordure model 不调用生产 `kernel/decide/evolve`；
crash/restart 主要切换布尔值；共同 observable 没有覆盖真实 Intent、Receipt、Lease、Grant、Fence、
恢复、Emission 和 Manual obligation。`p-equivalent?` 也尚未连接 canonical build 与生产 Kernel
quiescent state。

它目前适合作为 L2 falsification oracle，不能单独支持“生产内核达到论文同等效果”。

#### 必须修改

1. 保留 Paper Observable Model；将 Cordure 一侧改成生产 Kernel refinement harness：
   - shared orchestration event 映射为零个、一个或多个真实公开 command；
   - 只通过 Coordinator/`decide` 产生生产事件；
   - crash/restart 使用 Journal/checkpoint 重建新实例。
2. 定义并实现生产 `Kernel State → common observable` 投影，至少包含：
   - surviving components/contributions/Roots；
   - Generation、Run snapshot、binding 和 Fence；
   - Provider readiness、Lease/borrower 生命周期；
   - Intent/Receipt/Emission 幂等键、补偿和 Manual；
   - Candidate 对 Production observable 的投影。
3. 将 `canonical-build` 的 `spec-observe` 与真实 quiescent Kernel observable 对齐；禁止由测试调用者
   随意构造两个相同 map 后调用 `p-equivalent?` 作为证据。
4. Journal append、checkpoint、compaction、retry 等内部步骤可建模为 stutter，但必须验证其前后
   生产 observable 不变。
5. 将本轮已发现的反例加入 oracle corpus，确保模型能区分错误实现。
6. 对 shared event alphabet 做 bounded exploration、生成式 trace 和 shrink；语义差异必须分类，
   不能通过删字段隐藏。

#### 退出门

- 至少一个端到端 trace 同时经过真实 Kernel、fresh-JVM crash、Adapter reconciliation 和
  `canonical-build` 比较；
- provider add/remove/fail/change、旧 Run pinning、late completion、release、compensation、Manual
  和 Candidate rejection 均进入共同 observable；
- 故意恢复任一本轮 bug 时，oracle 必须产生最小 difference；
- M1 仍按证据实际范围定级，不把手写模型等同于生产 refinement。

## 7. P2 API 收口任务

### R8：收口旧 Candidate/Secret 兼容 API

#### 问题

1. `proposal/sealed-evaluate` 计算 Candidate hash，但执行的是测试中自带的 form，不执行 Candidate
   artifact；新 `sealed-evaluate-worker` 已修正主路径，但旧 API 仍公开存在；
2. `SecretResolver/with-secret` 把明文交给任意 callback，只能阻止返回完全相同的值，无法阻止
   `prefix + secret`、编码、hash、分片或其他派生泄漏；其 namespace 文档“never returned”不准确；
3. 当前 Candidate 正常路径使用 opaque secret，这是正确方向，但旧 API 容易被重新接入错误路径。

#### 必须修改

1. 移除、私有化或让旧 `sealed-evaluate` 明确失败；所有发布/验证路径只接受 content-verified
   Candidate Build 和隔离 Worker 的 evaluation receipt；
2. 若需保留 `with-secret`，重命名为明确的 trusted-host-only API，限制在可信 Adapter 内，且文档
   不再声称可以一般性阻止派生泄漏；
3. Candidate API 只接收 opaque reference 和 allow-listed operation result，永不接收 resolver/callback；
4. 扫描公共 facade、examples 和测试，确认没有重新导出不安全兼容入口。

#### 回归测试

- 修改 Candidate artifact、保持 sealed harness 不变时，evaluation 结果必须随 Candidate 行为变化；
- 不存在“不执行 Candidate 仍通过”的公开 evaluator；
- Candidate worker 输入、错误、receipt 和 audit 中不出现 secret plaintext；
- trusted secret API 的边界和审计记录与文档一致。

#### 退出门

- 生产 Candidate 验收只有一条 artifact-backed 路径；
- 旧 Secret callback 无法被 Candidate 或普通 Program 获得；
- E9 仍需 R9 的 OS/凭证/网络 L3 证据，不能因 API 收口自动升级。

## 8. 外部验收任务

### R9：完成目标环境 L3 与独立 L5 验收

#### 当前状态

仓库只有 `deployment-evidence-template-v0.3.edn`。直接运行 evidence validator 会因以下缺项失败：

- Journal/Root Store 故障合同；
- Catalog/canonicalizer identity；
- Workspace、Process、Database、Network/Emission 四类 Adapter 证据；
- Candidate CPU/filesystem/network/process-count 强制；
- path traversal、fork、host interop、forged grant、secret、network 等对抗 probe；
- 目标环境 1000+ 轮 chaos；
- 性能基线；
- L5 独立 reviewer。

#### 必须完成

1. 为目标部署创建真实 evidence 文件，不修改模板来伪造通过；
2. 保存原始日志、镜像 digest、容器/OS policy、硬件、GC、存储、kill point、Adapter query、
   Receipt、Manual 和清理证据；
3. 每类 Adapter 独立覆盖：applied、not-executed、unknown-queryable、unknown-unqueryable；
4. Candidate 容器验证 DNS、loopback、metadata service、symlink、fork、filesystem 和凭证隔离；
5. 运行不少于部署阈值的 soak/chaos，并验证 live-resource 上界和 unexplained leak 为零；
6. 由未参与实现者复查合同、假设、代码、模型、反例和证据，形成 L5 签署。

#### 退出门

- `validation evidence` 对真实证据返回成功；
- E1–E9 均至少 L3，E1/E2/E4/E5/E6/E7 至少 L4；
- E1–E9 均完成 L5 独立复核；
- 只有此时才可讨论使用“在规定边界内达到论文同等效果”表述。

## 9. 必须保留的回归反例

以下反例必须成为长期测试资产；任何一个重新出现都自动阻塞发布：

| ID | 轨迹 | 预期结果 |
|---|---|---|
| C1 | release Generation 后用旧 active Grant 创建/执行 Production Intent | 创建或 dispatch 在 append/effect 前拒绝 |
| C2 | Generation release 已提交、Lease release plan 未创建时 crash | 重启补建/继续 durable workflow，不泄漏 |
| C3 | Generation ready 后 Lease failed，再 activate | activate 拒绝，或 health event 已使 Generation 失效 |
| C4 | Manifest 外 Lease 执行 attach-owner | append 前拒绝 |
| C5 | Receipt status 为未登记 keyword | append 前拒绝，不能成为 quiescent |
| C6 | Root content 包含 Atom/Object/LazySeq/Transient | 计算 ID 或 put 前拒绝 |
| C7 | Catalog 自定义 symbol 有编译描述但无 runtime binding | Build/Worker 发布前拒绝 |
| C8 | 两个并发 Broker 更新基于同一旧 Root | 冲突后重算，无 lost update |
| C9 | Outbox/Command 创建子 Intent | 新良基度量严格下降 |
| C10 | shared trace 含 crash、provider failure、late result、release | Paper observable 与真实 Kernel refinement 比较 |

## 10. 完整验证命令

代码任务关闭后至少运行：

```bash
clojure -T:build ci
clj-kondo --lint src test reference-paper-model/src
clojure -M -m ca.jhuo.cordure.validation soak 100
clojure -M -m ca.jhuo.cordure.validation chaos 1000 20260816
clojure -M -m ca.jhuo.cordure.validation evidence deployment-evidence.edn
```

此外必须运行：

- R0–R8 的全部定向回归；
- 新 Generation release fresh-JVM crash matrix；
- 三次连续 crash；
- route concurrency/restart；
- obligation-spawning model exploration；
- Paper → 真实 Kernel refinement differential。

### 本地复验结果（2026-08-16）

- `clojure -T:build ci`：126 tests、1244 assertions，0 failure / 0 error；
- `clj-kondo --lint src test reference-paper-model/src`：0 error / 0 warning；
- `soak 100`：`valid-state? true`、`quiescent? true`，最终 obligation/borrower/manual 为 0；
- `chaos 1000 20260816`：`valid-state? true`、`quiescent? true`，最终
  obligation/borrower/manual/pending Intent 为 0，仅保留 1 个 active Generation；91 次
  Coordinator restart、171 次 rollback、285 次 logical timeout、66 次 worker crash、50 次
  provider failure 均收敛。report：
  `validation-report:sha256:33e9632e45c1deb6f4df81869ecee754289ace9121e9da8465ebf0a87cd73732`。
- `validation evidence doc/deployment-evidence-template-v0.3.edn`：按预期以 exit 2 拒绝模板，
  未把 `FILL-ME`、pending probe 或缺失的目标环境合同误判为证据。

本地 chaos 总耗时 `9982205.310379 ms`（约 `9982.205 ms/iteration`）。该结果是 R9
之前的本地预检，不替代目标部署上的 Adapter、容器、OS/credential、性能证据或独立 L5 复核。

## 11. 最终关闭清单

- [x] R0：Released Generation 授权与效果逃逸关闭
- [x] R1：Generation release durable workflow 完成
- [x] R2：公开 command 与关系不变量闭合
- [x] R3：Root raw handle 全入口拒绝
- [x] R4：Catalog compile/runtime/recovery artifact 一致
- [x] R5：Production Broker 只经 Journal 切换
- [x] R6：Progress 调度与一般性下降论证完成
- [x] R7：共同 Oracle 已连接真实 Kernel
- [x] R8：旧 Candidate/Secret API 收口
- [ ] R9：目标环境 L3 evidence 通过
- [x] E1–E9 证据等级经重新审计
- [ ] 独立 reviewer 完成 L5 签署
- [x] 发布声明与实际证据边界一致（仍限定为实现原型）

本文所有复选框均关闭前，`implementation-status-v0.3.zh.md` 不得标记为“论文同等效果完成”或
“已验证替代内核”。

## 12. 第三轮 follow-up 补充（2026-08-17）

第三轮复核重新打开的 trusted Receipt、acquisition consume-once、production Manual retry、retry
global ranking、Catalog preimage、Broker deletion tombstone 和 independent effect oracle 已按
`code-review-follow-up-v0.3-round-3.zh.md` 第 10 节实现并加入长期回归。R0–R8 的本地 Gate 因此重新
建立，但这一实施者记录不替代 R9 目标环境证据或独立 L5 签署。

## 13. 第八轮 follow-up 补充（2026-08-18）

第八轮报告 S8-1–S8-9 的本地确定性修复已实施：Recovery reservation identity/Receipt-Intent provenance、
trusted plan/abort admission、Generation/Lease/domain closure、private checkpoint anchor/current schema、精确
EDN 类型与 payload-byte checksum、invalid-result durable Manual、abort/Supervisor continuation，以及 fenced
inspection 均已有生产代码和回归。详细映射见 `code-review-follow-up-v0.3-round-8.zh.md` 第 11 节。

R9 与未参与实现者 L5 仍 pending；本状态不把目标环境证据或独立复核标为完成。

## 14. 第十一次 follow-up 补充（2026-08-18）

第十一次报告的统一退出门已实现为长期 Gate：跨 Process/Lease Receipt consume-once、Process start
Receipt/link 同批、全 phase fresh-JVM continuation、inspection special replay、lookup 前 hostile identity gate、
Float/NaN Memory/File differential、closed exception sanitizer、release Manual 多实体独立 fold，以及对应
`valid-state?` reverse closure。S10-3 保持关闭；S10-1、S10-2、S10-4、S10-5 恢复为实施者本地条件化关闭。

R9 和未参与实现者 L5 继续 pending；本节不把本地 crash matrix 当成目标部署验收。

## 15. 第十二次 follow-up 补充（2026-08-18）

第十二次报告 S12-1～S12-7 的本地退出门已实现：Process owner-side reservation、inspection shared
effect gateway、四类 Adapter closed result grammar、fresh-JVM PID/start-instant observation、Symbol/Keyword
fixed-point scalar、Process/Receipt ownership independent observable，以及 Recovery publication terminalization
均进入生产代码与长期反例测试。

R0～R8 只恢复为实施者本地 Gate；R9 与未参与实现者 L5 未完成。Process marker 的目标 OS/trust、跨进程
writer fencing、真实数据库/网络 Adapter 和容器隔离仍须按 deployment acceptance 提交证据。

## 16. 第十三次 follow-up 补充（2026-08-18）

第十三次报告 S13-1～S13-7 的统一退出门已实现：owner-less Process start pre-effect rejection、完整 Process
external identity 与 live uniqueness、content-addressed stop Recovery 及双向 parent closure、Adapter result
protocol v2 exact subject union、canonicalizer v3 UTF-8 byte fixed point、Process task independent fold，以及
按 request key 区分 commit fact 的 Recovery publication。

十二条建议命名反例已成为长期测试；Memory/File Journal admission 与 offset differential 也进入测试。
R0～R8 因此只恢复为实施者本地条件化关闭。R9、1000+ 轮目标 chaos、跨进程 writer fencing、真实目标
Adapter/Journal/Process/容器证据和未参与实现者 L5 仍未完成。

## 17. 第十四次 follow-up 补充（2026-08-18）

第十四次报告的统一退出门已实现：Process failure effect algebra 与 owner continuation、完整 tagged
inspection、完整 subject Process marker、内容寻址 late-command Recovery 与双向 closure、原始 replay bytes
canonical gate、Kernel-owned task history/causal fold，以及 hostile `Throwable` reservation terminalization。

报告第 5 节十四条建议测试均已成为长期回归，并同时断言相应 Adapter 调用、owner/token、外部状态、
durable Recovery 或 `valid-state?`。S14-1～S14-7 因此只恢复为实施者本地条件化关闭；原报告 FAILED 保留
为历史复核判定。R9 与未参与实现者 L5 仍未完成，目标 marker/OS、真实 Adapter/Journal、跨进程 writer
fencing、容器隔离和 1000+ 轮目标 chaos 仍按本文件既有清单验收。

## 18. 第十五次 follow-up 补充（2026-08-19）

第十五次报告 S15-1～S15-6 的统一退出门已实现：ordinary partial-effect admission、Process
Receipt/result/token exact subject、live `:cleanup-required` continuation、late Recovery immutable identity
preimage、Process task/stop causal grammar，以及 append/replay 共用的 Journal batch validator。

报告第 5 节十四条建议测试均已成为长期回归，覆盖重启前后重复投递、Supervisor cleanup、borrower/
quiescence、nil/duplicate task、失败 stop 零前缀，以及 within/across batch、offset、request-key、compaction
和 Memory/File differential。S15-1～S15-6 因此仅恢复为实施者本地条件化关闭；原报告 FAILED 保留为
历史复核判定。

R0～R8 的本地 Gate 继续成立，但 R9 与未参与实现者 L5 仍未完成。真实目标 Journal/Adapter/Process/OS、
跨进程 writer fencing、容器隔离和 1000+ 轮目标 chaos 仍按本文件既有清单提交证据。

## 20. 第十七次 follow-up 补充（2026-08-19）

第十七次报告 S17-1～S17-8 的统一退出门已实现：physical Process terminal evidence、failed/revoked cleanup
ranking、Supervisor-discoverable late continuation、Kernel-pinned active delivery、Process handler contract、linked
Recovery terminal propagation、empty-by-construction task history，以及 command-proved post-migration Journal replay。

报告第 5 节十四条建议测试均已成为长期回归。event occurrence ID 现在绑定 request-key/index/body；重复 payload
不是重复 identity。直接 File/Memory bytes 仍按不受信存储处理，只有 migration 后重跑 `kernel/decide`、完整比较
events/reply 并通过 `validate-next-state` 的 batch 才成为语义历史。S17-1～S17-8 因此仅恢复为实施者本地条件化
关闭；原报告 FAILED 保留为历史复核判定。

R0～R8 的本地 Gate 继续成立，R9 与未参与实现者 L5 仍未完成。当前环境没有 `$consult-expert` skill/tool；真实
目标 Journal/Adapter/Process/OS、跨进程 writer fencing、容器隔离和 1000+ 轮目标 chaos 仍按既有清单验收。

## 19. 第十六次 follow-up 补充（2026-08-19）

第十六次报告 S16-1～S16-6 的统一退出门已实现：trusted absent inspection 派生 orphan、Kernel
authoritative late Receipt、Process token exact outer authority、cleanup-required timeout/Manual finite exit、
永久 consume-once task ID，以及 request/event/type/schema Journal semantic admission。

报告第 5 节十二条建议测试均已成为长期回归，并覆盖非法路径零 append/effect、trusted Receipt 与 Process
identity closure、restart 后 authoritative cleanup、pre-plan/timeout Manual、terminal task ABA，以及
Memory/File/restart/checkpoint/compaction differential。S16-1～S16-6 因此仅恢复为实施者本地条件化关闭；
原报告 FAILED 保留为历史复核判定。

R0～R8 的本地 Gate 继续成立，但 R9 与未参与实现者 L5 仍未完成。真实目标 Journal/Adapter/Process/OS、
跨进程 writer fencing、容器隔离和 1000+ 轮目标 chaos 仍按本文件既有清单提交证据。
