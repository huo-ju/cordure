# Kernel 第四轮简化与开放边界判别计划 v0.3

状态：执行中；KS21、KS22、KS23 已代码完成并通过 Gate；不授权生产发布或 KS24

日期：2026-08-22

范围：Kernel State、Command/Event 路由、Journal replay、Catalog Runtime、Progress、Equivalence、Coordinator，以及一个 Scheduler/Timer 判别模块

主要输入：

- [Kernel 开放边界与下一轮简化判别备忘录](kernel-openness-and-simplification-assessment-v0.3.zh.md)
- [Code-as-Data 架构 v0.2](code-as-data-architecture-v0.2.zh.md)
- [Kernel 第三轮简化计划](kernel-simplification-plan-v0.3-round-3.zh.md)
- [Refinement argument v0.3](refinement-argument-v0.3.zh.md)
- [第三轮最终证据](evidence/kernel-simplification-round-3-final.edn)

---

## 1. 执行结论

下一轮不直接把 Broker、Process、Outbox 等多个 family 搬出 Kernel，也不再以减少 `kernel.clj` 行数或冻结
37/66/72 为目标。建议按以下顺序执行一次可回退、可证伪的架构实验：

1. 生成 authority ownership 和 change-surface 基线；
2. 在隔离实验提交中实现一个当前 closed-world 形态的 Scheduler 对照组；
3. 定义并验证严格、版本化的 ModuleSpec 和宿主 Registry；
4. 在不含任何 Scheduler 名称或字段的前提下建立一次性通用 module seam；
5. 将同一 Scheduler 行为迁到 seam 上，执行 effect、crash、replay、upgrade 和缺失版本矩阵；
6. 再加入一个结构不同的小模块，证明 seam 不是 Timer 特判；
7. 只有上述实验通过，才批准迁移一个现有 family；推荐先迁 Broker 的私有 route/revision 语义，跨域
   Generation、Fence、Lease 和 Borrower authority 仍留在核心。

本轮的成功定义不是“实现了插件系统”，而是得到足够强的证据，在以下结论中作出一个：

- 通用版本化模块边界安全且能降低新增能力的中央修改面；
- 边界只部分成立，应先补齐特定 seam；
- 边界虽可实现，但 TCB、重放或迁移成本高于收益；
- 当前 closed world 对这些 family 确有必要，应保留并记录反例。

## 2. 当前事实基线

`script/kernel_family_metrics.clj` 在提交 `ff5ba1dcc3d4a67b2a7675f1c2883597a0ef2899` 上实测：

| 项目 | 当前值 | 第四轮解释 |
|---|---:|---|
| Kernel State 顶层槽位 | 37 | 事实 inventory，不是目标值 |
| application / trusted / routed Command | 50 / 16 / 66 | seam 建立时可一次性变化，安装模块后不得再变化 |
| durable Event | 72 | 核心外层 alphabet；模块内 alphabet 另行封闭 |
| invariant keyword | 71 | 只按有效性与诊断责任审查，不做数量预算 |
| checkpoint schema / Journal format | 5 / 2 | 只读取和写入 checkpoint schema 5；Journal Event 只接受 schema 1 |
| `kernel.clj` / family LOC | 1979 / 5546 | 仅作变更面证据，不作主要优化目标 |
| Kernel API | 24 publics / 14 public `defn` | 新 API 必须有调用方和安全边界依据 |

源码还强制了以下约束：

- `initial-state` 把 Broker、Process、Outbox、Run/Command/Stream 等状态放在同一个根 map；
- 顶层 `decide` 和 `evolve-one` 通过中央 `case` 路由全部 Command/Event；
- Journal ingress 只接受共享 `event-types` 中的外层 Event；
- replay 不只 fold Event，还从 `:request/committed` 取出历史 Command，重新运行 `kernel/decide`，并比较整批 Event body；
- `progress-spec/kind-sources` 是中央 obligation inventory；
- `invariant-errors` 和 equivalence projection 仍显式聚合现有 family；
- Catalog Runtime 已能固定 runtime key/version、Adapter contract、recovery handler 和空 `:module-specs` inventory；当前统一 artifact grammar 没有
  ModuleSpec 或 module handler inventory。

因此，“只增加 `:module/event` 和 multimethod”不会通过当前 replay、progress、authority 和 migration 合同。

## 3. MU 判别：约束、假设与反证

### 3.1 已知约束

以下不是架构偏好，而是现有目标和历史合同强制的约束：

- Journal 外层 envelope、顺序、事件身份和 writer authority 必须封闭；
- replay 必须确定，历史 Command/Event 不能由当前默认实现重新解释；
- Intent 必须 durable-before-effect，Receipt、Lease、Recovery 和 Fence 仍由核心建立及校验；
- checkpoint、compaction、旧 Journal suffix 和 missing-version 必须 fail closed；
- Module 只能产生本地状态转移建议和受限的核心请求，不能直接写核心或其他模块状态；
- 所有持久数据仍为严格 EDN，函数、Var、Namespace、Adapter handle 和 closure 不进入 Journal/State；
- 现有成功轨迹、错误合同和 E1–E9 证据不能因开放边界而静默下降。

### 3.2 待检验假设

| 假设 | 当前置信 | 可区分证据 |
|---|---|---|
| H0：中央 closed world 对所有现有 family 都必要 | 中低 | Scheduler 和第二模块无法在不复制 authority 的情况下通过 |
| H1：可建立“核心 authority + 通用 module host + 封闭模块”的窄腰 | 中高，约 65–80% | Scheduler 在 seam 后不改核心且全部安全矩阵通过 |
| H2：该 seam 会带来净简化，而不只是移动 LOC | 中等，约 45–65% | 第二模块和首个真实迁移的边际修改面显著下降，TCB 未同量膨胀 |
| H3：Broker 是第一个合适的真实迁移对象 | 中等 | ownership ledger 证明其私有事实可与核心 Borrower/Lease authority 分离 |

这些都是可修订的工程判断，不是证明。Scheduler 注册成功本身不能提高 H1；只有 crash/replay/upgrade、未知版本、
effect authority 和第二模块都通过，才构成有区分力的证据。

### 3.3 当前文档中仍未解决的隐藏假设

实施前必须显式关闭以下问题：

1. **Module 身份不等于 Module 名称。** `:scheduler` 无法区分并存的 Catalog、Generation、Activation 和版本；
   必须分开 ModuleSpec identity 与 ModuleInstance identity。
2. **只固定 `evolve` 不足以支持业务版本并存。** replay 只折叠 current Event schema 1；仍被当前 ModuleRecord 引用的业务版本必须有精确 command/event grammar、decider、evolver 和 reply 语义。
3. **Registry 不是持久状态。** State/Journal 只能保存 registry key、版本和内容身份；已验证的实现表必须由可信宿主
   显式注入，不能在 replay 时按历史数据任意 `requiring-resolve`。
4. **持久 module state 使用唯一当前 schema。** `:kernel/modules` 是 schema 5 的正式根槽位；把状态塞入 `:errors`、`:audit` 或 grammar 外 map 都必须直接拒绝。
5. **Progress 不能依赖模块自报“已完成”。** obligation 与有限 ranking 必须具有核心可验证的通用 grammar。
6. **异步 fired 结果需要可信 ingress。** 它不能以普通 application Command 伪装，也不能让 Scheduler 自造 Receipt。
7. **Clojure 函数的纯度不能由类型系统自动证明。** Module handler 会进入 TCB；隔离、版本纪律、mutation/replay Gate
   能降低风险，但不能被描述为完整的运行时纯度证明。

## 4. 目标分层

| 层 | 应拥有的事实 | 不应拥有的事实 |
|---|---|---|
| 封闭 Core | Journal、request/event identity、Catalog/Build/Generation、Fence、Intent/Receipt、Lease、Recovery、Borrower authority | Scheduler/Broker 的业务状态机和 operation 名称 |
| 通用 Module Host | ModuleSpec 验证、版本路由、local-state 安装、严格 envelope、核心请求中介、obligation 聚合 | 任一具体模块的字段、状态或条件分支 |
| Versioned Module | 本地 schema、command/event alphabet、decide/evolve、local invariant、obligation projection、migration | 直接 State path 写入、Receipt/Lease/Fence 签发、任意 I/O |
| Program/Reducer | 应用数据与纯业务 Event | Kernel authority 或宿主 Handle |

Module Host 本身仍属于可信计算基。把代码从 `kernel.clj` 移到 `module_runtime.clj` 不会自动缩小 TCB；只有它成为一次性、
与领域无关、被多个模块复用的窄腰，才算简化。

## 5. 待证明的 Module Contract

本节是实验合同，不是最终 API；KS20 必须先把它固化为 ADR、严格 validator 和负向测试。

### 5.1 双重身份

建议至少区分：

- `:module/spec-id`：规范化 ModuleSpec descriptor 的 content ID；
- `:module/instance-id`：由 spec ID、Catalog Runtime、Generation、Activation 和逻辑 instance key 派生的 content ID。

候选持久形态：

```clojure
{:kernel/modules
 {:records
  {"module-instance:sha256:..."
   {:module/instance-id  "module-instance:sha256:..."
    :module/spec-id      "module-spec:sha256:..."
    :module/id           :scheduler
    :module/version      1
    :catalog/id          "catalog:sha256:..."
    :catalog-runtime/id  "catalog-runtime:sha256:..."
    :generation/id       "generation:sha256:..."
    :activation/id       "activation:sha256:..."
    :fence               7
    :module/status       :active
    :module/state        {...}}}
  :active-ids #{"module-instance:sha256:..."}
  :history-root "module-history:sha256:..."}}
```

这样 v1/v2、Candidate/Production 和 draining/active Generation 可以并存，不依赖一个可变的全局 `:scheduler` 槽位。

### 5.2 Versioned ModuleSpec

Catalog 中只保存严格数据 descriptor，例如：

```clojure
{:module-spec/schema 1
 :module/id          :scheduler
 :module/version     1
 :state-schema       :scheduler.state/v1
 :initial-state      {:timers {}}
 :command-schemas    {:scheduler/schedule :scheduler.schedule/v1
                      :scheduler/cancel   :scheduler.cancel/v1}
 :reply-schemas      {:scheduler/schedule :scheduler.schedule-reply/v1
                      :scheduler/cancel   :scheduler.cancel-reply/v1}
 :event-schemas      {:scheduler/scheduled :scheduler.scheduled/v1
                      :scheduler/fired     :scheduler.fired/v1
                      :scheduler/cancelled :scheduler.cancelled/v1}
 :subscriptions      #{:generation/draining :generation/revoked}
 :capabilities       #{:kernel/intent-request :kernel/borrower-request}
 :handlers
 {:decide      {:registry/key cordure.scheduler/decide-v1 :registry/version 1}
  :evolve      {:registry/key cordure.scheduler/evolve-v1 :registry/version 1}
  :invariants  {:registry/key cordure.scheduler/invariants-v1 :registry/version 1}
  :obligations {:registry/key cordure.scheduler/obligations-v1 :registry/version 1}
  :observable  {:registry/key cordure.scheduler/observable-v1 :registry/version 1}}
 :migrations
 {[1 2] {:registry/key cordure.scheduler/migrate-v1-v2 :registry/version 1}}}
```

约束：

- descriptor、command/event payload schema、capability 和 subscription 都是 exact grammar；
- module version 与 registry implementation version 分开，不允许模糊回退到“最新版本”；
- Catalog Runtime v1 必须继续精确表示“没有 Kernel Module”；带 ModuleSpec 的 Catalog 使用新 artifact version；
- runtime artifact 版本升级不得使旧 Build 的 content identity 漂移；
- host registry 由 Coordinator 构造时显式注入并验证，Journal 数据无权触发任意 Namespace 加载；
- 同一 registry key/version 的实现发生代码变化时必须视为版本纪律违规。

### 5.3 严格外层 envelope

seam 可以一次性给核心增加少量 generic Command/Event，但安装 Scheduler 或后续模块不能再改变这些集合。

候选 module command：

```clojure
{:command/type         :module/command
 :module/instance-id   "module-instance:sha256:..."
 :module/spec-id       "module-spec:sha256:..."
 :module/version       1
 :module/command-type  :scheduler/schedule
 :module/payload       {...}}
```

候选 module event body：

```clojure
{:event/type          :module/event
 :module/instance-id  "module-instance:sha256:..."
 :module/spec-id      "module-spec:sha256:..."
 :module/version      1
 :module/event-type   :scheduler/scheduled
 :module/payload      {...}}
```

必须同时满足：

- 外层 key set 精确；
- instance/spec/version 与已提交 Catalog/Generation 关闭；
- `:module/event-type` 属于该版本 ModuleSpec 的封闭 alphabet；
- payload 通过该 event type 的严格 schema；
- 未安装模块、未知版本、未知 event、额外 key 或缺失 handler 在 append/replay 前失败；
- Journal 继续生成和验证外层 `:event/id`、`:event/schema`，模块无权自填或覆盖；
- 不能用一个未经第二层校验的 `:module/event` 逃逸 global closed world。

安装、升级、退役属于核心 authority transition，应使用独立的 generic trusted Command/Event 或一个带精确 tagged union 的
核心 control envelope；不得作为普通 module event 自我批准。

### 5.4 Handler 输入输出隔离

Module handler 不接收完整 Kernel State。Host 只传入：

- 该 instance 的 local state；
- 由核心构造的、版本化的只读 authority view；
- 已通过 schema 的 module command、receipt delivery 或 lifecycle notification；
- 显式逻辑时间/随机输入，不提供时钟、Atom、Adapter 或其他宿主 Handle。

`decide` 只可返回严格 `ModuleDecision`：

```clojure
{:module/events [...]
 :kernel/requests [...]
 :reply {...}}
```

Host 为 module events 补齐 instance/spec/version，校验 payload；对 `kernel/requests` 做 allowlist、authority、Fence、Grant、
work budget 和 attribution 校验后，才由核心生成真正的核心 Event。Module 不得直接返回 `:intent/created`、
`:receipt/recorded`、`:lease/acquired`、`:generation/activated` 或任意其他核心 Event。

`evolve` 只接收 local state 和一个已验证的 module event，且只能返回新的 local state。Host 只执行
`assoc-in [:kernel/modules :records instance-id :module/state]`；handler 从 API 形状上就不能返回完整 Kernel State。

### 5.5 Effect、Receipt 与异步 signal

- Module 只能通过 `:kernel/intent-request` 请求物理 Effect；核心派生 generation、activation、fence、catalog、grant、
  borrower、operation identity 和 idempotency key。
- Module request 只携带本地 correlation key 和业务 payload；核心按 canonical command identity、instance 和 request index
  确定性派生 authority identity，handler 无权预造 Intent/Receipt ID。
- Dispatcher 仍只执行已持久化、通过 effect-time revalidation 的核心 Intent。
- Receipt 先由现有可信边界验证；若 Intent 具有 module correlation，Host 再向固定版本 handler 投递一个最小、
  subject-bound 的 receipt view。
- Scheduler fired 结果必须经受信任、subject-bound ingress。优先复用现有 Receipt/Inspection 语义；若不能复用，
  只能增加一个通用 `module signal` authority primitive，并把它计入核心扩张成本。
- signal capability 必须绑定 module instance、registration Receipt/external-ref、Generation 和 Fence；公开
  `submit-command!` 必须拒绝伪造的 trusted marker。
- cancel/fired 竞争以 Journal 顺序决定：先提交的终态获胜，后到结果被确定性记录为 late/ignored 或 Manual，
  不允许同时成为两个有效终态。

### 5.6 Lifecycle subscription

Broker route retire 和 Scheduler owner removal 需要观察核心 lifecycle，但不得在 `evolve` 中隐式扫描和修改模块状态。
候选合同是：

- ModuleSpec 只能订阅核心 allowlist 中的版本化 lifecycle notification；
- 核心 `decide` 产生相关 authority Event 时，Host 以 instance ID 排序，显式调用订阅 handler；
- handler 输出仍转成 Journal 中可见的 module event 与经中介的核心请求；
- 每个 batch 只执行有界的一轮通知，不允许递归触发无界 module cascade；
- 未产生显式 module event 时，核心 Event 的 `evolve` 不得偷偷改变 module local state。

### 5.7 Invariant、Progress 与 Equivalence

- local invariant 只检查 local state 和最小 authority view；
- 任何跨模块或可造成 effect/lifetime 越权的 invariant 仍由 Core 检查一次，不复制到各模块；
- obligation projector 返回核心定义的 exact descriptor，至少含稳定 ID、状态、deadline、有限 `:work/remaining`
  和 parent；Core 校验自然数、唯一性、spawn descent 和 terminal closure；
- `pending-obligations` 按已安装活跃 instance 的固定顺序聚合，不扫描未知历史代码或任意 map；
- equivalence 的核心 Effect observable 继续由 Intent/Receipt/Lease 推导；module observable 通过版本化纯 projection
  或规范化 local state 加入 `:modules`，不得在 `equivalence.clj` 增加 Scheduler/Broker 分支。

### 5.8 Replay 与升级

当前 replay 只折叠 Journal 中的 current Event schema 1，不执行 Event migration。真实 Module 业务版本仍是当前领域能力；每个仍可安装或出现在当前 schema 5 state 中的 module version 必须同时提供：

- command schema 和 `decide`；
- event schema 和 `evolve`；
- reply 语义；
- local invariant、obligation projection；
- 从该业务版本出发的 StatePlan migration（若升级改变 local state）。

升级必须是显式、Journal-visible 的 authority transition。v2 不能用默认 handler 解释 v1 command/event；缺少被当前 state 引用的精确版本实现时，启动必须在执行任何外部 Effect 前失败。

Module migration 只能把一个版本的 local state 纯转换为下一版本 local state，不能产生 Effect 或核心请求。升级 admission
还必须处理所有 version-pinned live facts：未完成的 Intent、Receipt correlation、Lease、signal capability 和 obligation
要么继续路由到原版本，要么由一个核心验证的 transfer manifest 与 upgrade Event 一次性原子转移；不存在 sealed fallback、运行时 transfer atom 或 checkpoint 前补写。

### 5.9 Checkpoint schema 5

持久 module state 使用 schema 5 的 `:kernel/modules` 根槽位；Journal format 2 和 current Event schema 1 identity 算法不变。

Checkpoint reader/writer 只接受 schema 5 exact grammar。schema 3/4、历史 anchor replay、在线 migration 和降级 projection 均不属于当前产品合同。

必须覆盖：

- schema 5 raw checkpoint、anchor、compaction 与 current Event suffix；
- schema 5 checkpoint + module install/upgrade suffix；
- unknown/future schema、anchor mismatch、truncated frame；
- state root、request tombstone、offset 和 Catalog trust root；
- 失败不修改 Journal/checkpoint，且不会取得 effect authority。

Reducer StatePlan migration 与 Module 业务版本 migration 继续独立验证，不得与 checkpoint 格式兼容混为一谈。

## 6. 分阶段执行计划

### KS18：Authority 与修改面 Characterization

目标：在改代码前得到完整、机器可复算的边界账本。

动作：

1. 新增 round-4 characterization runner，从源码和运行时值派生 State、Command、Event、invariant、progress owner；
2. 对 37 个 State slot 逐项标注 `:core-authority`、`:module-candidate`、`:derived-projection`、
   `:compatibility` 或 `:undecided`；
3. 对每个 Command/Event family 记录读取和写入的 State path、effect capability、replay dependency、migration dependency；
4. 生成 cross-domain graph，特别标出 Broker 对 Generation/Activation/Lease/Borrower、Process 对 Receipt/Recovery、
   Outbox 对 Intent/Borrower 的边；
5. 记录新增 Scheduler 在现有架构中预期触及的中央文件清单；
6. 冻结当前 full CI、fresh-JVM、soak/chaos 和性能基线引用，不重新把历史数字定义为未来目标。

交付物：

- `script/kernel_round_4_characterization.clj`；
- `doc/evidence/kernel-round-4-boundary-baseline.edn`；
- owner 缺失、重复 owner、手填 count、未跟踪 source 时 fail 的 Gate。

退出条件：37/66/72 每项均有且仅有一个当前 owner，所有 cross-write 有解释；生产语义变化为零。

### KS19：Closed-world Scheduler 对照组

目标：用真实中央实现测量当前扩展成本，并产生后续差分测试的行为 oracle。

执行策略：

- 在专用实验分支或连续实验提交中实现，不作为最终 merge tree；
- 不先抽象 registry，也不为了让对照组好看而跳过 Progress、Recovery 或 replay；
- 固定同一组公开行为轨迹，后续 module 版本必须复用，避免比较不同产品。

最小语义：

- `schedule`、`cancel`；
- `scheduled`、`registration-recorded`、`fired`、`cancelled`，以及必要的明确 Manual/late 结果；
- 一个 idempotent Timer registration Intent；
- registration Receipt、cancel、late fired、restart/reconcile；
- owner Generation drain/revoke；
- 有限 obligation 和 v1→v2 state migration 样例。

记录：

- core files changed、核心专属 LOC、root key、Command/Event/invariant/progress/equivalence delta；
- 为 Scheduler 增加的中央 allowlist/registry 步骤；
- functional、effect、crash、replay、upgrade matrix 结果。

KS19 实测修正（2026-08-23）：`kernel/command-types` 注册表仍为 50，但公开 `submit-command!` 实际也接受
`:scheduler/schedule` 和 `:scheduler/cancel`，所以公开可达 application alphabet 是 50→52。中央文件预测也不是
精确命中：实际漏报 `dispatcher.clj` 和 `kernel/progress_timeout.clj`，并多报 `checkpoint.clj`、`journal.clj`、
`catalog_runtime.clj`。因此后续 Gate 必须分别计量“注册表成员”和“公开可达命令”，KS22 必须把可信 ingress 与
Progress seam 当作一等扩展点，不能把它们视为 Scheduler 的外围接线。

退出条件：得到可复算的对照证据和稳定行为 oracle；不得以该中央 Scheduler 作为生产完成方案。

### KS20：ModuleSpec、Catalog Runtime 与 Inert Host

目标：先证明 descriptor/registry/envelope 可以严格 fail closed，不接入真实 Kernel State。

动作：

1. 定义 exact ModuleSpec schema、spec ID 和 instance ID；
2. 所有 Catalog 使用唯一的当前 artifact grammar；无 ModuleSpec 时仍显式写入空 `:module-specs` inventory；
3. 建立显式注入的 immutable host registry，并校验 key/version/Var metadata；
4. 实现 local-only handler 调用器和严格 `ModuleDecision` validator；
5. 用两个纯测试 fixture 覆盖不同 command/event schema；此阶段不宣称 Scheduler 判别通过；
6. 增加 mutation cases：未知 module/spec/version/op、missing handler、version mismatch、额外 key、非 EDN、伪造核心
   Event、返回完整 State、非确定输出和未声明 capability。

退出条件：当前 Catalog/Build grammar 唯一且 exact；fixture 无法修改核心状态；所有负向 case 在持久化前失败。

KS20 边界声明：handler 是 **trusted in-process code**。双调用探针只检测相邻调用的输出可重复，不能证明没有 I/O、
副作用或隐蔽状态；当前 capability 校验只证明请求类型已由 ModuleSpec 声明，不是平台 capability allowlist；
`invoke-decision` 等低层实验 API 仍可直接接收 registry/spec，因此 KS20 本身没有证明持久入口强制经过 `InertHost`。

KS21/KS22 接线前置约束：

1. 持久路径只能调用 Host 已解析、已安装的精确 module/spec/version，低层 registry/spec API 不能成为旁路；
2. missing runtime/spec/version 必须在任何 Journal、checkpoint、state publication 或 effect authority 获取前失败；
3. handler 明确属于 TCB，任何重复调用或 mutation Gate 都不得表述为沙箱或纯度证明；
4. 平台 capability allowlist 与逐请求 authority mediation 在 KS22 实现，ModuleSpec 自声明本身不授予 authority。

### KS21：State schema 5 与 replay context

状态：KS21 已代码完成并封板；生产发布未批准；KS22 已获代码实验批准。

原 schema 3→4→5 在线迁移计划已被当前格式清理取代；相关历史执行文档只作 evidence 背景，不再是活动要求。

批准记录：[KS21 approval evidence](evidence/kernel-round-4-ks21-approval.edn)。

完成证据：[KS21 final evidence](evidence/kernel-round-4-ks21.edn)。

目标：建立 schema 5 exact state grammar 和显式 replay context，不混入 Scheduler 语义。

动作：

1. Coordinator 持有经验证的 Module Runtime Context；Kernel 的 module-aware `decide/evolve/replay` 显式接收它，
   且只使用 `InertHost` 已解析、已安装的精确 spec/version；旧 core-only arity 和直接 registry/spec 旁路对 module
   envelope 必须 fail closed；
2. 实现并验证选定的 v3→v4 checkpoint/anchor 策略；
3. 新 schema 只增加通用 module state container 和 core-owned metadata，不加入 timer 字段；
4. missing runtime/spec/version 在任何 Journal/checkpoint 写入、State publication、Coordinator claim writer 或 effect
   authority 获取前失败；
5. full Journal replay、old checkpoint + suffix、compaction/restart 复用同一个 runtime context；
6. runtime context、函数和 schema validator 不进入 State root。

退出条件：空 module host 显式使用 `empty-runtime-context`；schema 3/4 与 Event schema 0 fail closed；未知/未来格式、torn tail 和失败无写入测试全过。

### KS22：Generic routing、authority mediation 与 Progress seam

状态：KS22 已代码完成并通过 Gate；KS23 后续已单独批准并完成；不批准 Broker 迁移、KS24 或生产发布。

批准记录：[KS22 approval evidence](evidence/kernel-round-4-ks22-approval.edn)。

完成证据：[KS22 final evidence](evidence/kernel-round-4-ks22.edn)。

目标：一次性建立 Scheduler 无关的完整纵向 seam。

动作：

1. 增加最小 generic module command/event/control envelope，并冻结 outer exact grammar；
2. 实现 install、command routing、local evolve、upgrade、retire；
3. 实现平台拥有的 capability allowlist 和逐请求 authority mediation；ModuleSpec 声明仅作为必要条件，第一批请求只包含
   Scheduler 轨迹确实需要且能被核心验证的 Intent、Borrower/lifetime 请求；
4. 把 Receipt correlation 和 subject-bound trusted signal ingress 建成一等通用扩展点，并验证 application
   `submit-command!` 无法伪造这些 ingress；
5. 实现显式 lifecycle notification，不允许 hidden evolve hook；
6. 把 Progress seam 建成一等通用扩展点，聚合 module local invariant、有限 obligation 和 observable；
7. 更新 inventory Gate：核心 outer alphabet 与已安装 module alphabet 分别精确、分别封闭；删除 66/72 的未来冻结
   assertion，保留当前数字作为历史 baseline；
8. 对每个新核心 primitive 写明它保护的 authority 反例；无法给出反例的 primitive 不加入核心。

KS22 封板复核修正：当前 ModuleSpec schema 3 将公开业务 command 与
`:module/trusted-signal`、`:module/receipt-delivery`、`:module/lifecycle-notification`
三个 Host-only control 分成不相交字母表，公共 `:module/command` 对三者均在写入前拒绝；Module obligation 必须携带
数值 deadline 和可执行的 `:manual-reconciliation` timeout policy，撤权后仍可通过历史精确 pin 进入 Progress timeout；
Core Receipt 持久化不再依赖 Module 通知成功，晚到 Receipt 使用历史精确 spec/version 投影；同批次通知在合并前完整
预演有序 event evolve、local-state schema 和 Module invariant，任一阶段失败都用显式 `:module/notification-failed` 替换；
Core lifecycle subscription 只允许冻结的 Generation authority-transition 字母表，排除 Receipt、Module control 和 unknown
Event；lifecycle 通知采用跨 Module 的连续有序预演，单 Module 失败不能否决基础 Core Event 或其他 Module，并将失败实例置于
显式 `:manual-reconciliation` quarantine、保留 live Borrower 且不隐藏自动 obligation；
只有 `:active` Module 的 executable invariant projection 参与 Core admission；`:manual-reconciliation` 与 `:retired` Module
只接受 Core-owned record identity/status/structure 校验，不再调用可失败的 Module invariant projection；
upgrade 在同一 authority 下原子迁移 Borrower holdings，跨 Generation 且 holdings 非空时拒绝；公开可达性 inventory
由 Coordinator ingress 到私有 Core handoff 的独立探针派生，不再复制 registry count。

退出条件：通用 fixture 能走完整 state/command/event/progress/replay/upgrade 闭环；核心无 fixture 专属 token；现有所有
effect/replay/mutation Gate 不退化。

### KS23：Scheduler 迁移、第二模块与架构判决

状态：KS23 已代码完成并通过 Gate，架构判决为 `A/full-pass`；KS24 与生产发布均未批准。

批准记录：[KS23 approval evidence](evidence/kernel-round-4-ks23-approval.edn)。

完成证据：[KS23 final evidence](evidence/kernel-round-4-ks23.edn)。

目标：用同一行为 oracle 比较 closed-world 与 versioned-module 两种实现。

Scheduler 必测轨迹：

1. 加载 v1、schedule、durable Intent、Adapter registration、Receipt、waiting；
2. effect 前崩溃；effect 后 Receipt 前崩溃并 reconcile；Receipt 后 publish 前崩溃；
3. fired、cancel、两种先后顺序、重复和 late result；
4. owner Generation drain/revoke，Borrower/Lease/Intent 清理或明确 Manual；
5. v1→v2 migration、v1/v2 并存、旧 checkpoint + 新 suffix；
6. missing v1 decider、missing v1 evolver、unknown module version、unknown event、payload schema drift；
7. Memory/File Journal、fresh JVM、checkpoint、compaction 后 observable 一致；
8. Scheduler 无法伪造 Receipt、Fence、Lease、Generation 或其他 module state。

第二模块选择一个结构不同但有完整 progress 的小模块，例如 `:deadline-quota`：它有私有 State、reserve/release/expire、
有限 deadline obligation，但不使用 Timer Adapter。它的作用不是新增产品功能，而是检测 seam 是否暗含 Scheduler 字段或
控制流。

KS23 硬门：

| 指标 | Scheduler 和第二模块相对 KS22 seam baseline 的要求 |
|---|---|
| core semantic files changed | 0；通用缺陷修复必须独立提交并说明为何两模块都需要 |
| Scheduler/second-module token in Core/Coordinator/Journal/Progress | 0 |
| root core key delta | 0 |
| core outer Command/Event alphabet delta | 0 |
| direct cross-module/core writes by handler | 0 |
| registration | Catalog descriptor + 注入 implementation bundle；无中央源码 allowlist |
| replay | v1/v2、missing version、unknown event 全部符合预期 |
| effect | durable-before-effect、duplicate/late/crash/reconcile 全部符合预期 |
| progress | 有限、quiescent、卸载无漏报 obligation |
| performance shape | touched instance 的路由不扫描所有历史 instance；记录同机对照数据和方差 |

若第二模块需要新的领域专属 core branch，KS23 判定为部分通过或失败，不能通过改名隐藏。

### KS24：首个真实迁移——Broker（条件执行）

只有 KS23 判定为完整通过，并再次批准 migration scope 后执行。

推荐 Broker 而不是 Process Inspection，原因是 Broker 当前只有三个私有顶层 State slot、四个公开 Command 和四个主要
Event，规模较小；Process Inspection 直接闭合 Receipt subject、effect owner、Recovery Token 和 physical identity，
更接近核心 authority。

Broker 边界：

- Module 拥有 route content、revision head/history、CAS 和 request 私有状态；
- Core 继续拥有 Generation/Activation/Fence/Lease readiness 的权威投影，以及保护资源的 Borrower；
- Broker 只能请求 Core 建立/释放 Borrower，不能直接写 `:borrowers`；
- Generation activate/drain/revoke 通过通用 lifecycle notification 产生显式 Broker module event；
- Broker 迁移若获批准，直接建立唯一当前 Module grammar，不保留顶层 Broker compatibility path；
- active routing、Progress 和 equivalence 不得继续含 Broker 专属分支。

仓库尚未发布，因此 Broker 迁移不处理旧 Journal；当前格式外的输入 fail closed。Scheduler v1→v2 与 Reducer StatePlan migration 仍按其独立业务语义验证。

退出条件：迁移前后 public reply/error/observable、ABA revision、provider readiness、in-flight request、timeout、Generation
cutover 和 fresh replay 全部差分一致；安装另一个 Broker-compatible Module 不改 seam。

## 7. Gate 体系

### G0：每个提交

- fresh JVM require 所有受影响 namespace；
- 受影响定向测试通过；
- `git diff --check`、clj-kondo 0/0；
- 无意外 untracked source；
- 记录 core/module/test/doc LOC，但不把 LOC 当正确性证明；
- schema、Journal、Catalog artifact 或 public error 变化必须在提交说明中显式列出。

### G1：Inventory 与 change-surface

- owner ledger 无缺失、重复或手填派生结果；
- Core、generic Host、Module 与当前业务版本 migration 分开计量；不得保留部署格式 compatibility 层；
- 从 KS22 seam tag 自动比较新增模块后的核心文件、root key、outer alphabet 和 token delta；
- “移动 namespace 但中央修改面不变”必须失败。

### G2：Module contract mutation

- envelope/schema/version/handler/capability 每个拒绝分支至少有一个反向 mutation；
- module local-state confinement 有恶意 handler fixture；
- unknown/missing/future 版本都 fail closed；
- 任意模块产出核心 Event、Receipt、Lease 或 Fence 都被拒绝。

### G3：Replay、checkpoint 与 upgrade

- online 与 replay exact decision/event/reply 一致；
- v1/v2 决策器和 evolver 分别固定；
- schema 5 checkpoint、current suffix 和 compaction matrix 全过；schema 3/4、Event schema 0、未知/未来格式均 fail closed；
- upgrade Event 与 transfer manifest 原子持久化，不存在 materialize command、signal fallback 或启动期历史修复；
- 失败前后 Journal bytes、offset、checkpoint 和 state publication 不变。

### G4：Effect 与 lifetime

- durable-before-effect、effect-time authority revalidation、Receipt provenance、consume-once 不退化；
- effect 前后全部 crash window、duplicate/late/cancel/reconcile 覆盖；
- module unload、Generation drain/revoke 不留下未报告 external resource 或 borrower；
- 无法证明 outcome 时进入明确 Manual，不猜测成功或未执行。

### G5：Invariant、Progress 与 Equivalence

- module local invariant 与 core cross-domain invariant 不重复、不留空档；
- mutation Gate 能发现跳过 module invariant/obligation/observable；
- ranking 对内部 continuation 严格下降，对外部 admission 有有限预算；
- Kernel/application/effect/module observable 的差分比较通过。

### G6：回归与性能

- 第三轮所有 route/API/progress/mutation Gate、完整 CI、JAR 和 fresh-JVM tests 全过；
- 固定 seed 的 soak/chaos 保持 valid/quiescent；
- 性能结论使用同机、同 JVM、同数据规模、多次采样并报告离散度；
- 在获得测量前不手填任意百分比阈值，但发现每条 command 扫描全部历史 module instances 时直接失败。

## 8. Go / No-Go 判决

### A. 完整通过

条件：KS23 全部硬门通过，第二模块不改 seam，安全与 replay Gate 无退化。

动作：批准 KS24 Broker 迁移；仍不批量迁移 Process、Outbox、Run/Command/Stream。

### B. 部分通过

条件：本地 state/command/event 可模块化，但 Progress、lifecycle、effect ingress、checkpoint 或 replay 仍依赖中央特判。

动作：只补最小通用 seam；用 Scheduler 和第二模块同时证明其通用性。不得先迁真实 family。

### C. 安全失败

条件：未知历史被接受、旧 decider 缺失却继续运行、Receipt/Fence 可伪造、cross-write 无法隔离、effect Gate 或 replay
producibility 退化。

动作：回退生产 seam，保留反例、characterization 和测试；重新设计合同或确认该部分必须留在 closed Core。

### D. 安全但不简化

条件：所有安全测试通过，但 generic Host、Registry 和业务 migration TCB 与被移出的领域复杂度相当，或第二模块仍需修改中央实现。

动作：不迁 Broker；记录“开放可行但当前不经济”，继续在 closed world 内做事实去重和 projection 简化。

## 9. 提交与回退纪律

- KS18 只有 runner/doc/evidence；
- KS19 对照组使用独立实验提交，不作为最终生产 tree；
- KS20 只做 contract/registry，不改持久 State；
- KS21 的 schema 变更单独提交并单独批准，不混入 Scheduler；
- KS22 只做 generic seam，Core 文件中禁止出现 `scheduler`、`timer`、`deadline-quota`；
- KS23 只加模块和证据；如必须修 seam，拆成独立通用提交并重新跑两个模块；
- KS24 每次只迁一类事实：先 routing，再 local state/invariant；不建立部署格式 compatibility 层；
- 只保留当前业务版本能力所需的 handler；旧 checkpoint/Event/artifact grammar 不进入运行时；
- 任一阶段失败都回到最近的绿色语义边界，不用关闭 Gate 或放宽 unknown-version 行为换取进度。

## 10. 第四轮完成定义

第四轮只有在以下事实被明确记录后才可关闭：

1. KS18–KS23 各自 complete、not-executed 或 failed，且有原因和 evidence ID；
2. Scheduler closed-world 与 module 版本使用相同的行为、安全和 replay oracle；
3. 核心权威性质与 module extensibility 分别有 Gate，没有用“测试总数增加”代替覆盖说明；
4. schema 5 current-only grammar 已完成，schema 3/4 读取和在线迁移已清除；
5. H0–H3 的置信判断按实验结果更新，不能预写“模块化成功”；
6. 完整通过时，第二模块的核心 change surface 为零；
7. 部分/失败时，保留能复现失败的最小反例；
8. Broker migration 明确为 approved、complete、deferred 或 rejected，不保持含糊 pending；
9. implementation status、refinement/proof obligations、性能基线和 evidence 与最终选择同步；
10. 真实 Adapter/Journal/Process、目标环境长期 chaos 和独立 L5 仍按外部证据标记，不以本地实验冒充。

仓库指令要求命中条件时调用 `$consult-expert`。当前执行环境没有该 skill/tool；第四轮任何 schema 5 发布、Module Host
进入 TCB 或首个真实 family 迁移，都不应把本计划作者的本地复核冒充独立专家签署。
