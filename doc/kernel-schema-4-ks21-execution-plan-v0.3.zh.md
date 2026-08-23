# Kernel Checkpoint Schema 4 / KS21 具体执行计划 v0.3

- 状态：**待单独批准；本文档本身不授权实现或发布 schema 4**
- 制定日期：2026-08-23
- 观察基线：`ff5ba1dcc3d4a67b2a7675f1c2883597a0ef2899` 加当前尚未封板的 KS20 工作树
- 执行基线：待 KS18、KS20 封板后固定；必须是 clean checkout 中的明确 commit，Gate 不得动态读取 `HEAD`
- 适用阶段：KS21；不包含 KS22 generic routing、KS23 Scheduler 迁移或任何生产发布
- 适用合同：`:cordure/equivalence-v0.3`

主要输入：

- [Kernel 第四轮简化与开放边界判别计划](kernel-simplification-plan-v0.3-round-4.zh.md)
- [Kernel 开放边界与下一轮简化判别备忘录](kernel-openness-and-simplification-assessment-v0.3.zh.md)
- [Kernel 第三轮简化计划](kernel-simplification-plan-v0.3-round-3.zh.md)
- [Refinement argument v0.3](refinement-argument-v0.3.zh.md)
- [Proof obligations v0.3](proof-obligations-v0.3.zh.md)
- [KS20 ModuleSpec evidence](evidence/kernel-round-4-ks20.edn)

---

## 1. 执行结论

KS21 提议采用以下兼容策略：

> **online read-migrate / write-v4-only**：运行时可读取并验证 schema 3 与 schema 4 checkpoint；schema 3 State
> 只在内存中确定性迁为 schema 4，不自动覆盖旧 checkpoint，也不在启动期间自动追加迁移 Event；所有新 checkpoint
> 只写 schema 4。Journal container format 保持 2，既有 Event identity 与 batch identity 不重写。

该策略的固定边界是：

1. schema 3 State 的 37 个顶层 slot 原样保留；schema 4 只新增 `:kernel/modules {}`，成为 38 个顶层 slot；
2. KS21 不创建非空 module state，不增加 module Command/Event，不加入 Scheduler、timer、deadline 或 adapter 字段；
3. schema 3 checkpoint 先按 schema 3 的 State root、hash、anchor 和 Journal prefix 验证，再迁移；
4. 历史 schema 3 `:checkpoint/anchor` Command/Event 必须由受信 replay context 精确重放，不能按当前 schema 4
   默认值重新解释；
5. live checkpoint 创建路径只允许当前 schema 4，application 无权声明 legacy schema；
6. 迁移失败、runtime context 缺失、anchor 不匹配或 future schema 必须发生在 writer activation、Journal append、
   checkpoint write、State publication 和 effect authority 获取之前；
7. 旧 schema 3 checkpoint、Journal 和 anchor bytes 保持不变；旧 binary 遇到 schema 4 anchor 必须无损失败，不能静默降级；
8. 离线 upgrader 不是本阶段默认实现。如果在线策略不能精确复现历史 schema 3 anchor，KS21 停止并另写、另批
   offline-upgrader 计划，不以放宽 replay Gate 换取进度。

当前对该策略的判断是工程性 **doxa**，不是证明：在现有代码路径审查基础上的可信度约为 75–85%。最关键、可推翻
该判断的测试是“v4 runtime 从 genesis 与 compacted v3 checkpoint 两端重放全部历史 v3 anchor，Event body、reply、
State 投影和 offset 全部精确一致”。该测试失败即 no-go。

### 1.1 策略选择记录

| 候选 | 优点 | 新风险/成本 | 本计划判定 |
|---|---|---|---|
| Online read-migrate / write-v4 | 不改旧 bytes；可直接验证 full、anchored、compacted v3；失败可在 writer activation 前结束 | runtime 必须长期、精确重放历史 v3 anchor | **提议选择**，先由 KS21-C 判别 |
| Offline upgrader + 新 v4 anchor/compaction | current runtime可少带一部分 legacy read path | 需要停机、独占 writer、备份、orphan-anchor恢复和破坏性切换纪律 | 暂不选择；若 online anchor Gate失败则另立计划 |
| 原地把 v3 map加 key并继续称 v3 | 表面改动最小 | schema identity失真，旧 reader/anchor/root语义不再明确 | 排除 |
| 重写历史 Journal/Event identity | 可把历史伪装成 current | 破坏 event/batch/hash证据链和现有 refinement合同 | 排除 |

当前没有可用的部署停机、跨进程 writer fencing 或真实 artifact inventory约束，不能假定 offline 路径更安全。在线策略的
选择不是永久偏好；KS21-C 是区分前两种候选的 severe test。

## 2. 本阶段的授权边界

### 2.1 KS21 可以改变

- checkpoint State schema：3 → 4；
- `kernel/initial-state`：增加一个空的 `:kernel/modules` map；
- checkpoint 读兼容集合：从 `{3}` 变为 `{3 4}`；
- checkpoint 写版本：从 3 变为 4；
- State root：同一旧逻辑 State 在加入空 module container 后得到新的 schema 4 root；
- Coordinator：持有一个 runtime-only、不可持久化的 Module Runtime Context；
- replay：增加只供受信历史重放使用的 schema-aware checkpoint-anchor 决策路径；
- error taxonomy：增加明确的 checkpoint migration/runtime-context 错误类型；
- tests、fixture corpus、runner、evidence 与本阶段状态文档。

### 2.2 KS21 不得改变

- Journal format 2；
- 现有 66 个 routed Command、72 个 durable Event 及其外层 identity 算法；
- 非 checkpoint Command 的 Event vector、reply、公开 error type 或 request tombstone；
- Intent、Receipt、Lease、Fence、Recovery、Borrower、writer 或 effect authority；
- Catalog Runtime v1 的 artifact/build identity；
- ModuleSpec schema 1；
- Progress kind、module obligation、module lifecycle、module signal 或 capability mediation；
- Equivalence 的旧可观察面；空 `:kernel/modules` 不得出现在旧 public observable 中；
- KS19 实验性的 `:scheduler-timers` State 或其 schema-4 checkpoint。

### 2.3 明确不兼容的 artifact

KS19 隔离分支把带 `:scheduler-timers` 的 closed-world State 也标为 schema 4。它不是本计划定义的 schema 4，不能作为
fixture、migration source 或生产 checkpoint。KS21 Gate 必须加入一个 KS19-shape 反例，并以
`:checkpoint/state-grammar` 在任何写入前拒绝，防止两个不同 schema 共用数字 4 后被误接纳。

## 3. 现有实现强制的约束

以下事实来自当前源码，不是偏好：

1. [`kernel/checkpoint-schema-version`](../src/ca/jhuo/cordure/kernel.clj#L43) 当前为 3。
2. [`kernel/initial-state`](../src/ca/jhuo/cordure/kernel.clj#L227) 当前产生 37 个顶层 slot，没有合法 module container。
3. [`kernel/state-root`](../src/ca/jhuo/cordure/kernel.clj#L1674) 对除 `:kernel/root` 外的整个 State 做 content hash；增加
   空 map 也必然改变 root。
4. [`create-checkpoint!`](../src/ca/jhuo/cordure/coordinator.clj#L761) 把 State、root、offset 和 schema 写入 checkpoint，
   随后通过可信 `:checkpoint/anchor` Command 把 hash/root/schema 固定进 Journal。
5. [`validate-checkpoint!`](../src/ca/jhuo/cordure/coordinator.clj#L275) 当前只接受等于 current version 的 schema，
   并要求 checkpoint 与同一 Journal 中的 anchor、prefix replay 和 deployment trust root 一致。
6. [`replay-admitted-batch`](../src/ca/jhuo/cordure/coordinator.clj#L217) 不只是 fold Event；它取出历史 Command，重新调用
   `kernel/decide`，并比较完整 Event body 与 reply。
7. `:checkpoint/anchor` 决策读取当前 State root 和当前 checkpoint schema。因此只迁移 checkpoint State、却不版本化
   历史 anchor 决策，会让合法 schema 3 Journal 在 schema 4 runtime 中变成 `:journal/unproducible-batch`。
8. compacted Journal 可以从 retained checkpoint-anchor batch 开始；此时 checkpoint/anchor 是被删除 prefix 的唯一持久承诺。
9. Journal format 2 在 frame admission 前验证结构、hash、offset、request/event identity；checkpoint migration 无权修复或
   重新编码一个未被 format-2 reader 接纳的 Journal。
10. `trusted-coordinator` 当前在 Catalog host resolution 之前构造 Coordinator；KS21 必须重排准备/激活阶段，确保无效
    Module Runtime Context 不会短暂取得 writer epoch。

由这些约束可推出：schema 4 不是把常量 `3` 改成 `4`，也不是简单 `(assoc state :kernel/modules {})`。最小完整改动必须
同时覆盖 State grammar、versioned root、checkpoint admission、historical anchor replay、Coordinator context 和 writer handoff。

## 4. 版本与身份模型

以下四种版本必须保持独立：

| 版本 | KS21 值 | 负责内容 | KS21 是否改变 |
|---|---:|---|---|
| Checkpoint State schema | read `{3 4}` / write `4` | State root、checkpoint envelope、anchor 中的 State 解释 | 是 |
| Journal format | `2` | frame、batch、offset、hash、request/event identity | 否 |
| Event schema | 当前 `0/1` migration 合同 | 单个 durable Event body | 否 |
| ModuleSpec schema | `1` | module descriptor、handler/schema identity | 否 |

不得用 Event migration 修改 checkpoint schema，也不得通过 Journal format 升级绕开 State migration。ModuleSpec version
同样不能替代 checkpoint schema；它只在 `:kernel/modules` 非空后解释单个 module instance。

## 5. Schema 3 与 Schema 4 的精确关系

### 5.0 Checkpoint envelope

schema 4 writer 只产生以下 exact keys：

```clojure
#{:checkpoint/id :checkpoint/hash :kernel/root :journal/offset
  :created-at :schema/version :state}
```

schema 3 reader 以同一历史 producer key set 为默认 grammar。真实 artifact corpus 如含历史扩展 key，只能把经 inventory、hash
和兼容审查确认的 key 加入明确的 legacy grammar；不得用 `(map? checkpoint)` 或任意 extra-key 接纳替代 corpus 证据。缺少
真实部署 corpus 时，evidence 必须把兼容结论限定为仓库 fixture，而不能宣称覆盖未知部署 artifact。

### 5.1 State root grammar

KS21-A runner 从已封板执行基线的 `kernel/initial-state` 和 KS18 owner ledger 派生 schema 3 exact key set，不在 Gate 中
手填 `37`。schema 4 exact key set定义为：

```clojure
(conj schema-3-root-keys :kernel/modules)
```

并满足：

```clojure
;; KS21 唯一获准的 schema-4 初始差异
(= (dissoc schema-4-state :kernel/modules :kernel/root)
   (dissoc schema-3-state :kernel/root))

(= {} (:kernel/modules schema-4-state))

(= (:kernel/root schema-3-state)
   (state-root-for-schema 3 schema-3-state))

(= (:kernel/root schema-4-state)
   (state-root-for-schema 4 schema-4-state))
```

State 中继续禁止函数、Var、Namespace、Atom、Adapter、HostRegistry、schema validator 或任意非严格 EDN 值。

### 5.2 KS21 对 module container 的约束

schema 4 把 `:kernel/modules` 的外层类型固定为 canonical map，但 KS21 的生产路径只允许它为空：

- v3 → v4 migration 总是产生 `{}`；
- `initial-state` 总是产生 `{}`；
- KS21 没有 install/upgrade/retire Event，因此没有合法路径写入非空值；
- v4 checkpoint 携带非空 container 时：没有 runtime context 则报 `:module/runtime-required`；即使提供 fixture context，
  KS21 也只验证 exact spec/version resolution 和 fail-before-write 时序，随后报 `:module/persistence-not-enabled`，不把非空
  实例发布为生产 State；
- 非空 ModuleRecord 的 exact lifecycle grammar、合法写入路径和 observable 在 KS22 冻结。旧 KS21 runtime 遇到未来非空
  container 必须 fail closed，而不是忽略。

这样不会把 Scheduler 或尚未批准的 ModuleRecord 状态机偷渡进 KS21，同时为 KS22 保留一个明确、唯一的根容器。

### 5.3 Versioned State root

新增一个纯函数层，建议放在
`src/ca/jhuo/cordure/checkpoint_schema.clj`，职责至少包括：

```clojure
(readable-schema-versions)            ;; => #{3 4}
(current-schema-version)              ;; => 4
(assert-state-for-schema! context version state)
(state-root-for-schema version state)
(migrate-state context from-version to-version state)
(project-state-for-schema version state) ; 仅验证/replay 使用
```

规则：

- schema 3 root：严格拒绝 `:kernel/modules`，按历史 37-slot grammar 计算；
- schema 4 root：要求存在 `:kernel/modules`，按 38-slot grammar 计算；
- migration registry 只允许显式相邻边 `{[3 4] migrate-v3->v4}`；
- `3→4` 之外没有默认、猜测或“使用最新版本”路径；
- migration 输入和输出都做 exact grammar、strict EDN、invariant 与 content-root 校验；
- `migrate-v3->v4` 只增加空 map、清除旧 derived root、重新计算 schema 4 root；
- 用于验证的 `project-v4->v3` 只允许 `:kernel/modules` 为空，且绝不能作为生产 downgrade writer。

## 6. 选择的迁移算法

### 6.1 启动时读取 schema 3 checkpoint

在同一 Journal writer lock 内、但在新 runtime 激活前，严格按以下顺序执行：

1. 从 Journal durable anchor 验证 bootstrap authority；错误 secret 下不得遍历 caller Catalog 或 checkpoint State。
2. 验证 Catalog 输入是已实现的 strict vector，并核对 exact Catalog trust root。
3. 构造并验证 runtime-only Module Runtime Context；空旧 Catalog 使用显式 empty context。
4. 读取 checkpoint 顶层 `:schema/version`；只接受整数 3 或 4，future/unknown 立即无损失败。
5. 验证 checkpoint 是 strict EDN 和 exact envelope，验证 checkpoint hash；此时尚不迁移 State。
6. 按 **source schema** 计算 embedded State root，并与 checkpoint/anchor 的 root、offset、schema、hash 和 trust root 对照。
7. 若 Journal prefix 尚在，从 genesis 在受信 replay context 中重放到 checkpoint offset，并按 source schema 投影后与
   checkpoint State 精确比较。
8. source schema 为 3 时，纯内存执行唯一的 `[3 4]` migration；source schema 为 4 时不迁移。
9. 用 schema 4 grammar、root、Kernel invariant 和 empty-module policy 重新验证得到的 State。
10. 从 checkpoint offset 重放 Journal suffix；历史 schema 3 anchor 使用第 7 节的版本化规则。
11. 比较 replay 后 Catalog root、Journal head offset 和 State root，完成 host namespace/handler resolution。
12. 只有以上全部成功，才构造、claim 并 activate 新 Coordinator writer epoch；随后才能签发 Dispatcher/Application capability。

任一步失败：原 Coordinator（若存在）保持 active；新 Coordinator 不进入 writer registry；Journal bytes/offset、checkpoint
bytes、State publication、Adapter 调用数和 capability registry 全部不变。

### 6.2 读取 schema 4 checkpoint

schema 4 不走迁移捷径，仍必须完整验证 exact envelope、schema 4 State grammar、root、anchor、prefix/compacted trust、
runtime context 和 suffix。不能因为是“当前版本”就跳过 anchor 或 State validation。

### 6.3 没有 checkpoint 的 full replay

从 schema 4 `initial-state` 重放完整 Journal。Journal 中可能含有历史 schema 3 checkpoint anchors，因此 full replay 也必须
携带 trusted replay context；不能把 legacy 支持只放在 `validate-checkpoint!`。

### 6.4 写 checkpoint

所有新 checkpoint 使用 schema 4：

1. 在 active writer lock 内读取 current schema 4 State；
2. exact-validate State，计算 schema 4 root；
3. 构造 schema 4 checkpoint preimage 和 hash；
4. 通过 private Coordinator ingress 追加 schema 4 anchor；
5. 调用方使用既有原子 `write-checkpoint!` 发布 checkpoint 文件；
6. 只有 checkpoint 已持久化后才允许 compaction；
7. 不原地改写或删除传入的 schema 3 checkpoint。

KS21 必须保留并扩展现有 `:checkpoint/prepared`、`:checkpoint/published`、`:compaction/prepared`、
`:compaction/published` fault points，另增加 migration validation/application 与 runtime pre-activation 的测试 fault point。

## 7. 历史 schema 3 anchor 的精确重放

这是 KS21 的首要判别实验。

### 7.1 为什么需要专用 replay 路径

历史 `:checkpoint/anchor` Command 内嵌 schema 3、schema 3 State root 和 checkpoint hash。当前 `kernel/decide` 会使用
current schema 常量与 current State root。如果 v4 runtime 直接调用它，Event body 必然漂移，进而改变 event ID、batch hash
或触发 `:journal/unproducible-batch`。

### 7.2 允许的实现

增加仅由 Coordinator replay 调用、不可由 application EDN 构造的 trusted replay context。对历史 anchor：

1. 从持久 Command 读取 anchor 的 `:schema/version`；
2. 只允许 readable legacy version 3 或 current version 4；
3. 若 version=3，把当前 schema 4 State投影为 schema 3：要求 `:kernel/modules` 为空，删除该 slot，重算 schema 3 root；
4. 用投影后的 root、历史 schema、offset 和 trust root重新执行 checkpoint-anchor 决策；
5. 比较所得 Event body/reply 与持久 batch，必须 byte-semantically equal；
6. 仍把原历史 Event evolve 到 current State，使 `:checkpoint-anchors` 保留真实历史记录；
7. 如果 schema 3 anchor 出现在非空 module state 之后，立即拒绝为 `:checkpoint/legacy-anchor-after-modules`。

live `kernel/decide`、public `submit-command!` 和 private checkpoint writer 均不得接收 replay mode，也不得创建 schema 3 anchor。
replay context 是 runtime-only host object，不进入 Command、Event、State、checkpoint 或 Journal。

### 7.3 禁止的实现

- 把历史 anchor Event 改写为 schema 4；
- 重算历史 event ID、batch ID、checkpoint hash 或 request key；
- 在 replay mismatch 时跳过 checkpoint batch；
- 根据 State 是否“看起来像旧版”猜版本；
- application 通过 command field 打开 legacy/replay mode；
- 在 `evolve` 中静默补 `:kernel/modules`；
- 对所有旧 State 使用 `(merge (initial-state) state)`，因为这会掩盖缺失/未知字段。

## 8. Module Runtime Context 接线

### 8.1 Context 形态

Context 必须是显式注入、runtime-only 的 host object，至少关闭：

- authenticated Catalog Runtime artifact set；
- KS20 `InertHost`/HostRegistry；
- exact ModuleSpec id/version inventory；
- checkpoint/module-state validator lookup；
- 当前 checkpoint read/write compatibility。

它不能包含在 State、checkpoint、Journal、Command/Event 或 content-ID preimage 中。持久数据只能携带 content identity，不能携带
Var、函数或 Namespace 名称以触发动态加载。

### 8.2 构造与旧 arity

- 旧 Catalog 全为 artifact v1、`:kernel/modules {}` 时，旧 core-only arity可构造一个显式 empty context；
- Catalog 含 ModuleSpec artifact v2、checkpoint module container 非空或未来收到 module envelope 时，调用方必须提供匹配的
  HostRegistry/InertHost；
- 旧 arity 对上述 module-bearing 输入报 `:module/runtime-required`；
- unknown spec、unknown module version、missing handler/schema 分别 fail closed，不能回退到“当前”或“最新”；
- `invoke-decision` 等直接 registry/spec 低层 API 不得成为 Coordinator 持久路径；只能使用 Context 经 InertHost 解析出的
  exact spec/version。

KS21 尚不执行 module handler；Context 接线的目的，是证明未来 module-bearing checkpoint/replay 不会先发布 State 或取得 writer，
不是提前宣称 KS22 routing 已完成。

## 9. Error taxonomy 与失败顺序

以下错误名是 KS21 合同；实现前如需改名，必须在同一提交更新本文与 Gate，不能合并成一个模糊
`:checkpoint/invalid`：

| 条件 | 预期 `:error/type` | 必须先于 |
|---|---|---|
| schema 类型非法或不在 readable set `{3 4}` | `:checkpoint/schema-unsupported` | State 遍历、迁移、writer claim |
| 没有 `[3 4]` migration | `:checkpoint/migration-missing` | State publication、suffix replay |
| v3/v4 root key set 或 module slot 不合法 | `:checkpoint/state-grammar` | root 接纳、writer claim |
| checkpoint hash/root/offset 不闭合 | 保留 `:checkpoint/unanchored` | migration、writer claim |
| anchor id/hash/root/schema 不一致 | 保留 `:checkpoint/unanchored` | migration、writer claim |
| historical batch 无法由版本化 decide 产生 | 保留 `:journal/unproducible-batch` | State publication |
| v3 anchor 出现在非空 module State 后 | `:checkpoint/legacy-anchor-after-modules` | Event evolve、State publication |
| module-bearing输入没有 Context | `:module/runtime-required` | handler/schema lookup、writer claim |
| spec/version/handler 不存在 | 保留 KS20 对应精确错误 | writer claim、effect authority |
| Context 有效但 KS21 输入含非空 module container | `:module/persistence-not-enabled` | State publication、writer claim |
| KS19 closed-world schema-4 State | `:checkpoint/state-grammar` | State publication |

所有错误都必须保留原 Journal/checkpoint bytes。FileJournal 对 torn tail 的既有无损前缀恢复是独立机制；Gate 必须区分“打开
文件时处理已损坏尾部”和“schema/migration 失败导致写入”，不能用前者掩盖后者。

## 10. 分提交实施顺序

### KS21-A：冻结 schema 3 corpus 与红色 Gate

生产语义变化：零。

动作：

1. 在 clean、已封板基线生成以下 canonical fixture：
   - 无 checkpoint 的完整 format-2 Journal；
   - anchored schema-3 checkpoint + 完整 prefix + suffix；
   - anchored schema-3 checkpoint + compacted Journal；
   - suffix 中包含一个或多个 schema-3 checkpoint anchor；
   - torn tail、future checkpoint、schema-2、anchor mismatch 和 KS19-shape 反例。
2. 保存 fixture bytes 的 SHA-256、checkpoint semantic hash、Journal head offset、State root、request tombstones、
   Catalog trust root、observable 和 full replay结果。
3. 新增 `script/kernel_round_4_ks21_gate.clj`，确认当前 schema-3 runtime 可复算正向 corpus，并确认尚未实现的
   v4 compatibility cases按预期为 red。
4. Runner 的 baseline commit 固定为封板 commit，不动态读取 `HEAD`；派生 inventory/count，不手填结果。

交付物建议：

- `test/fixtures/kernel-schema-3/`；
- `test/ca/jhuo/cordure/checkpoint_schema_4_test.clj`；
- `script/kernel_round_4_ks21_gate.clj`；
- 初始 red/characterization evidence。

退出门：fixture 可从固定基线重建且 bytes/content IDs 稳定；缺 fixture、改 byte、手填 count、错误 owner/source 的 mutation
均能使 Gate 失败。

### KS21-B：纯 schema model 与 migration

生产写版本仍保持 3，不接 Coordinator writer。

动作：

1. 新增 `checkpoint_schema.clj`，实现 exact v3/v4 grammar、versioned root、显式 migration registry；
2. 实现纯 `migrate-v3->v4` 与验证用 projection；
3. 证明 deterministic、strict EDN、只增加空 container、输入不变；
4. 对 extra/missing key、derived cache、非 EDN、非空 container、KS19 shape、schema 2/future/missing migration 做 mutation；
5. 不修改 Journal、Coordinator activation、Command/Event 或 current write version。

退出门：纯函数矩阵全绿；schema-3 corpus bytes 与现有全量测试完全不变。

### KS21-C：历史 anchor replay 与 runtime context

生产写版本仍保持 3；这是翻转 schema 前的决定性兼容阶段。

动作：

1. 给 replay 增加不可伪造的 internal context；
2. 实现 schema 3 anchor projection/decide，并保持历史 Event body/reply/id 不变；
3. 将 Context validation、Catalog host resolution、State restore 与 writer activation重排为 prepare → validate → activate；
4. 让 full replay、v3 checkpoint、compacted v3 Journal 共用同一 admission path；
5. 加入“application 伪造 replay marker”“schema3 anchor after modules”“failed restart steals writer”反例；
6. 运行全部旧 replay、checkpoint、compaction、writer fencing 和 authority tests。

硬 go/no-go：如果任一合法 schema-3 fixture需要改写历史 Command/Event/reply/id 才能通过，停止 KS21。不得进入 KS21-D。

### KS21-D：单独的 schema break 提交

这是唯一把生产 current/write schema 从 3 翻为 4 的提交，不混入普通重构。

动作：

1. `kernel/initial-state` 增加 `:kernel/modules {}`；
2. current/write checkpoint schema 设为 4，read compatibility 保持 `{3 4}`；
3. `restore-state` 对已验证 v3 checkpoint执行纯内存 migration，再 replay suffix；
4. new checkpoint/anchor 只写 4；
5. old observable、非 checkpoint reply/error、Journal format/event alphabet精确不变；
6. 更新 checkpoint schema 断言、fresh-JVM helper 和 State inventory evidence。

退出门：所有 KS21 matrix 与全量 CI 通过；实际 diff 只包含已声明 schema/context/replay 变化；Core 中没有
`scheduler`、`timer` 或 fixture token。

### KS21-E：Crash、compaction、证据与封板

动作：

1. 运行 memory/file、full/compacted、fresh-JVM crash prefix 矩阵；
2. 验证 v3 checkpoint bytes 不被重写；新 v4 checkpoint 的 atomic replacement 与 anchor closure成立；
3. 验证失败前后旧 writer、Journal bytes/offset、checkpoint bytes、State、capability registry 和 Adapter 调用数不变；
4. 运行 full CI、JAR、lint、diff-check、既有 soak/chaos；
5. 生成 content-addressed final evidence 并更新 Round-4 状态，但不启动 KS22。

退出门：第 13 节全部满足，且得到独立批准后才能把 KS21 标为 complete。

## 11. 兼容性与反向测试矩阵

### 11.1 Checkpoint / replay

| ID | 输入 | 预期 |
|---|---|---|
| C01 | 无 checkpoint、无历史 anchor 的完整 Journal | 从 v4 initial State 精确 replay |
| C02 | 无 checkpoint、含一个或多个 v3 anchor 的完整 Journal | 历史 batch/reply/id 不变，最终为 v4 State |
| C03 | anchored v3 checkpoint + 完整 prefix | 先按 v3 验证，内存迁移，最终等于 full replay |
| C04 | anchored v3 checkpoint + old Event suffix | suffix replay 后 State/offset/observable等于 full replay |
| C05 | anchored v3 checkpoint + compacted Journal | 仅凭 retained anchor 验证后迁移并 replay |
| C06 | v3 checkpoint 后的 suffix 首批即其 v3 anchor | anchor 在 migrated v4 State 上按 v3 projection 精确产生 |
| C07 | current v4 checkpoint + suffix | 无 migration，完整 anchor/prefix/context验证 |
| C08 | v3 checkpoint migrate 后创建 v4 checkpoint | 新 hash/root/schema/anchor闭合，旧文件不变 |
| C09 | memory 与 file Journal 的同一 corpus | admission、最终 State、error type一致 |
| C10 | v3 checkpoint + module install/upgrade suffix | KS21 预留 case，KS22 实现后转绿；KS21 不伪造通过 |

### 11.2 Fail-closed

| ID | 变异 | 预期 |
|---|---|---|
| N01 | schema 2 | `:checkpoint/schema-unsupported`；零写入 |
| N02 | schema 999 | `:checkpoint/schema-unsupported`，不遍历 State、不 claim writer |
| N03 | schema 字段类型错误 | 同 N02 |
| N04 | schema 3 但 migration registry 缺 `[3 4]` | `:checkpoint/migration-missing`；零写入 |
| N05 | checkpoint hash 错误 | `:checkpoint/unanchored` |
| N06 | State root 错误 | `:checkpoint/unanchored` |
| N07 | checkpoint/state offset 不同 | `:checkpoint/unanchored` |
| N08 | anchor id/hash/root/schema 任一错 | `:checkpoint/unanchored` |
| N09 | checkpoint 属于另一 Journal/Catalog trust root | `:checkpoint/unanchored` 或 trust reconciliation error |
| N10 | checkpoint extra/missing root key | `:checkpoint/state-grammar` |
| N11 | v3 State 偷带 `:kernel/modules` | `:checkpoint/state-grammar` |
| N12 | v4 State 缺 `:kernel/modules` | `:checkpoint/state-grammar` |
| N13 | v4 State 含 KS19 `:scheduler-timers` | `:checkpoint/state-grammar` |
| N14 | State/Context 中出现函数、Var、Atom、Namespace、Adapter | strict-EDN/context error，零写入 |
| N15 | module container 非空但 Context 缺失 | `:module/runtime-required` |
| N16 | Context 有效但 module container 非空 | `:module/persistence-not-enabled`；零写入 |
| N17 | unknown spec/version/handler/schema | KS20 精确错误，零写入 |
| N18 | application Command 携带 replay/legacy marker | exact command grammar 或 trusted-ingress拒绝 |
| N19 | v3 anchor 出现在非空 module State 后 | `:checkpoint/legacy-anchor-after-modules` |
| N20 | Journal format 1/future | `:journal/format-unsupported`，checkpoint migration不运行 |
| N21 | canonical hash有效但 checkpoint bytes非 canonical | 保留 canonical reader 拒绝 |
| N22 | truncated Journal tail | 保留 format-2 无损前缀恢复；不把它记为 migration成功 |

### 11.3 Authority 与 crash

| ID | 故障点 | 必须保持 |
|---|---|---|
| A01 | migration validation 前/后抛错 | 原 writer active；新 writer/capability为零 |
| A02 | migration application 后、State publication 前崩溃 | 旧 checkpoint/Journal bytes不变 |
| A03 | runtime context validation失败 | 不 resolve 未认证 namespace，不 claim writer，不调 Adapter |
| A04 | v4 anchor durable、checkpoint file publish 前崩溃 | 可从旧 checkpoint重试或明确恢复 orphan anchor；不猜测成功 |
| A05 | checkpoint prepared/published | 保留既有原子替换合同 |
| A06 | compaction prepared/published | checkpoint-anchor closure和可恢复前缀不丢失 |
| A07 | failed restart 与 active旧 Coordinator并发 | 旧 writer继续服务；无 split brain |
| A08 | successful restart 与在途旧 effect并发 | writer lock/epoch保证 handoff后旧 capability失效 |

## 12. Gate、命令与 Evidence

### 12.1 建议执行命令

```bash
clojure -M:test -m cognitect.test-runner \
  -n ca.jhuo.cordure.checkpoint-schema-4-test

clojure -M:test script/kernel_round_4_ks21_gate.clj

clojure -M:test -m cognitect.test-runner

clojure -T:build ci

clj-kondo --lint src test reference-paper-model/src

git diff --check
```

fresh-JVM、soak 和 chaos 使用既有 runner 风格，但必须新增 schema-3 corpus → v4 runtime 的独立 JVM 启动轨迹；不能用同 JVM
require cache替代。

### 12.2 Runner 要求

`script/kernel_round_4_ks21_gate.clj` 必须：

- 固定 approved execution baseline commit；
- 从源码/runtime 派生 read/write schema、State key set、Journal format、Command/Event counts；
- 验证 fixture source hashes 和 canonical content IDs；
- 实际运行 targeted matrix，或引用由可复算 runner生成的独立 full-CI evidence ID；
- 记录每个 matrix ID 的 pass/fail/error type和 failure-side before/after hashes；
- 检查 production diff 中没有 Scheduler/timer token、Journal format变化或未跟踪 source；
- 对 missing corpus、修改 fixture byte、缺 migration、手填 count、伪造 pass、未跟踪 source 做 mutation Gate；
- 在 clean checkout 和提交后仍可复跑，不能把动态 `HEAD` 纳入 content ID。

### 12.3 Final evidence 结构

建议输出：`doc/evidence/kernel-round-4-ks21.edn`。

最少包含：

```clojure
{:evidence/type :kernel-round-4-ks21
 :approval/id "..."
 :baseline/commit "..."
 :implementation/commit "..."
 :strategy :online-read-migrate-write-v4
 :checkpoint {:read #{3 4} :write 4
              :state-slots {:before 37 :after 38}
              :added #{:kernel/modules}}
 :journal {:format/before 2 :format/after 2
           :event-alphabet/change :none}
 :migration {:edges #{[3 4]}
             :automatic-writeback? false
             :historical-anchor-replay :exact}
 :corpus {:fixtures {...} :source-hashes {...}}
 :matrix {:C01 {...} :N01 {...} :A01 {...}}
 :failure-atomicity {:journal-bytes ...
                     :checkpoint-bytes ...
                     :writer ...
                     :effects ...}
 :validation {:targeted {...} :full-ci {...}
              :fresh-jvm {...} :soak {...} :chaos {...}
              :jar {...} :clj-kondo {...} :diff-check :passed}
 :limitations #{...}
 :evidence/id "kernel-round-4-ks21:sha256:..."}
```

上例中的数字只说明字段含义；正式 evidence 必须由 runner 派生。无法实际执行的环境 Gate必须标为 limitation，不能手填
`:passed`。

## 13. Go / No-Go 与完成定义

### 13.1 翻转 schema 前的 Go 条件

只有全部满足才能执行 KS21-D：

1. KS18 动态 `HEAD` 问题已修复，KS20 已在 clean execution baseline封板；
2. 用户对本文的 strategy、scope、rollback boundary给予明确批准并记录 approval ID；
3. schema-3 fixture corpus 和 source hashes 已冻结；
4. C02–C06 证明历史 schema-3 anchor 在 v4 replay context 中 exact reproducible；
5. schema3 State → schema4 State 的唯一差异为 `:kernel/modules {}` 和相应 root；
6. future/missing/forged/KS19-shape 全部在 writer claim前失败；
7. Journal format、Event alphabet 和非 checkpoint行为完全不变；
8. KS21-A/B/C 各自为绿色、可回退提交。

### 13.2 KS21 完成条件

- read compatibility 精确为 `{3 4}`，write schema 精确为 `4`；
- v3 full/anchored/compacted checkpoint 与 old suffix 矩阵全部通过；
- full replay 与 checkpoint replay 的 schema4 State、observable、request tombstones、Catalog root、offset一致；
- 历史 Command/Event/reply/id 没有被改写；
- v3 artifacts 未被自动覆盖；
- 新 v4 checkpoint/anchor/compaction/fresh-JVM crash matrix全过；
- missing runtime/spec/version、future schema、anchor mismatch全部 failure-before-write；
- old public observable、非 checkpoint reply/error、Journal format/Event alphabet不变；
- full CI、JAR、lint、diff-check、soak/chaos和 content-addressed evidence全绿；
- 实际生产 diff不含 Scheduler/timer/fixture专属 token；
- 实施状态明确记录 schema 4 `approved/complete`，但 KS22仍是 `not-approved/not-executed`。

### 13.3 立即停止条件

出现任一情况即停止，不降低 Gate：

- 需要重写历史 Event、event ID、batch ID 或 Journal frame才能读取 v3；
- 合法 v3 anchor 无法在 current runtime 中精确重放；
- 必须把 handler、validator、registry或函数持久化；
- migration failure发生在 writer/effect authority之后；
- Journal format必须变化；
- schema 4 需要 Scheduler、timer或某个 fixture的专属字段；
- 旧 observable或非 checkpoint error/reply发生未授权漂移；
- rollback只能靠忽略 hash、anchor、schema或 unknown version；
- 缺少真实部署 corpus，却把测试 fixture兼容误称为全部生产兼容。

停止后保留 schema 3，记录反证，再决定是否为 offline upgrader另立计划。

## 14. 发布与回退纪律

本文只批准实验实现时，也不自动批准生产 rollout。未来发布至少遵守：

1. 在 Journal/checkpoint 的只读副本上运行完整 KS21 verifier，保存 byte hashes；
2. 保存可验证的 schema-3 checkpoint 与 Journal 备份，不修改原件；
3. 新 binary 首次启动完成 validate/migrate/replay/context检查后才取得 writer；
4. 第一个 schema-4 checkpoint 必须完成 anchor、file publish和可恢复验证后才允许 compaction；
5. schema-4 anchor 写入后，schema-3 binary不得继续写同一 Journal；它必须无损拒绝；
6. 写入 schema-4 anchor后的“回退”只能是经批准的 roll-forward修复，或恢复切换前完整备份。后者会丢弃切换后的新写入，
   不能称为无损自动回滚；
7. 没有部署级 writer fencing、备份保留和恢复演练证据时，KS21只能标为代码完成，不能标为生产发布完成。
8. C10“v3 checkpoint + module install/upgrade suffix”在 KS22 转绿前，不得发布任何会产生非空
   `:kernel/modules` 的版本；KS21 的空容器通过不能代替该证据。

## 15. MU 约束与假设账本

### 15.1 已知约束

- 当前 checkpoint schema=3、Journal format=2、State slots=37；
- State root覆盖整个非派生 State；
- checkpoint 必须由 Journal anchor认证；
- replay 重新执行历史 Command，并比较整批 Event body/reply；
- compacted Journal可能只保留 anchor及其后缀；
- KS20 已证明 strict descriptor/host contract，但没有证明 handler纯度、平台 capability allowlist或持久路径 Host resolution；
- schema 4 尚未获明确执行或发布批准。

### 15.2 待证假设

| 假设 | 当前判断 | 判别证据 |
|---|---|---|
| H1：schema3→4 可以只增加空 module container | 高，但可修订 | exact State diff、invariant、observable和root mapping |
| H2：历史 v3 anchor 可通过空-container projection精确重放 | 中高，约 70–85% | C02–C06；任一 Event/reply/id漂移即推翻 |
| H3：在线 read migration比离线 rewrite更小、更可恢复 | 中等，约 60–75% | crash matrix、部署约束；若必须改历史Journal则推翻 |
| H4：测试 corpus覆盖真实部署中的全部 v3 shape | 未知 | 真实 artifact inventory；缺失时只能声明测试范围兼容 |
| H5：Journal format 2无需变化 | 高 | byte/hash/identity diff和full replay Gate |
| H6：空 Module Runtime Context不改变旧行为 | 高，但经验性 | full CI、fresh-JVM、soak/chaos、observable exact diff |

### 15.3 防止偷渡的审计问题

每个提交都回答：

1. 这个字段或分支由哪个约束强制，而不是为了未来方便？
2. 它是否把“测试通过”错误提升为“所有部署 artifact兼容”？
3. 它是否把输出重复探针错误提升为纯度或无副作用证明？
4. 它是否把 ModuleSpec自声明 capability错误提升为核心 authority？
5. 它是否让 application输入控制 replay/schema/migration mode？
6. 它是否以动态默认、optional key或最新版 fallback掩盖 missing version？
7. 它是否把一次 schema break与 Scheduler功能、普通重构或字段删除混在同一提交？

## 16. 批准记录模板

在出现以下明确记录前，KS21 保持 `not-approved/not-executed`：

```clojure
{:approval/type :kernel-round-4-ks21
 :approval/scope :checkpoint-schema-4-and-empty-module-host
 :strategy :online-read-migrate-write-v4
 :checkpoint/read #{3 4}
 :checkpoint/write 4
 :journal/format 2
 :state/add #{:kernel/modules}
 :non-goals #{:scheduler :module-routing :module-effects
              :broker-migration :production-rollout}
 :execution-baseline/commit "<clean sealed commit>"
 :approved-by "<authority>"
 :approved-at "<timestamp>"}
```

仓库指令要求架构高风险决策命中条件时调用 `$consult-expert`。当前环境没有该 skill/tool；因此本文不能把缺失的专家复核
伪装成已完成。若该能力在执行前可用，应把其审查结论和处理结果加入 approval/evidence；若仍不可用，批准者必须显式接受
该 limitation。
