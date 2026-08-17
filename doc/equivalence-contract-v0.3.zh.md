# Cordure 可观察等价合同 v0.3

状态：Frozen for v0.3 implementation  
适用范围：单 Coordinator、有限无环依赖、可信 Journal/Root Store、所有效果经可信 Adapter。

本文给出 `code-as-data-equivalent-effects-plan-v0.3.zh.md` 使用的可执行合同。合同版本
为 `:cordure/equivalence-v0.3`；改变投影字段、终态集合或 Adapter 观察量必须产生新版本，
不能静默修改已有结论。

## 1. 术语和终态

- **逻辑状态**：Journal 事件经 `kernel/evolve` Fold 后的权威实体；派生索引、时间戳、
  request ID、checkpoint 布局不属于逻辑状态。
- **静止态**：没有可立即执行的内部工作；所有剩余等待均有外部前置条件或已处于
  `failed`、`released/recovered`、`manual-reconciliation` 等明确终态。
- **业务差异**：Adapter 合同声明的观察量不同。PID、临时文件名、磁盘页布局等未被
  合同选择的字段不是业务差异。
- **Manual**：外部结果不可判定或不具备自动恢复能力时的终态；必须包含原因、证据和
  允许的人工动作，不能作为隐式重试队列。

## 2. K-equivalence `≃K`

`kernel-observable` 对内核状态作以下投影：

- Active/Retained Generation 的 Program、Build、Manifest 和 Root；
- Contribution/Root 的 canonical 内容；
- Run、Command、Intent、Receipt、Lease、Recovery、Outbox 的逻辑状态与归属；
- binding snapshot、borrow edge、Grant、Fence 与未完成 obligation；
- Emission 的业务幂等键、补偿状态和 Manual obligation。
- Candidate Generation/Grant/Intent 的独立投影；这些字段不得流入 Production effect 投影。

投影忽略 `:kernel/root`、`:journal/offset`、派生索引、审计时间、随机外部引用和物理
checkpoint 布局。两个投影经 canonical EDN 相等时记作 `S1 ≃K S2`。

反例包括：同一 Run 的 binding/fence 不同；删除 Owner 后仍存在其 Contribution；已释放
Lease 仍有 borrower；同一业务幂等键在一侧为 committed、另一侧无记录。

## 3. Adapter equivalence `≃A`

每个 Adapter 合同必须声明 `contract/id`、输入规范、观察函数、忽略字段、幂等性、查询
能力、恢复分支和最坏终态。未知能力不得默认为支持。

`BoundaryAdapter/reconcile!` 的恢复判定固定为四分支，Dispatcher 不得把缺少证据解释为成功：

| 判定 | 必要证据 | 自动动作 |
|---|---|---|
| `:applied` | 可验证 Receipt 或等价外部 observation | 持久化 Receipt，不重复效果 |
| `:not-executed` | Adapter 的原子性合同证明效果未开始/未提交 | 允许以同一 idempotency key 安全执行 |
| `:unknown` | 既不能证明已执行，也不能证明未执行 | 进入 Manual |
| `:conflict` | 外部状态与预期 before/after 均不一致 | 带 evidence 进入 Manual |

旧式 `nil` 只归一化为 `:unknown`。Workspace 的 durable operation marker 缺失以及 File
Database 的原子 state/receipt 文件缺失，分别可以证明 `:not-executed`；Process marker 缺失
不能排除“进程已启动但 marker 未写”的窗口，因此仍为 `:unknown`。

### 3.1 Workspace `:workspace/canonical-tree-v1`

观察量为 canonical 相对路径到 `{content-hash, mode, link-policy}` 的映射及 durable head。
忽略 staging 目录、临时文件名、inode、mtime。写入以 operation/id 幂等；可从 head、
operation marker 和文件系统 observation 查询。无法确认原子发布结果时进入 Manual。

反例：额外文件、内容或权限不同、符号链接越界、head 指向非预期 manifest。

### 3.2 Process `:process/healthy-interface-set-v1`

观察量为 `{process-spec-hash, interface-contract, route-state, health}` 的健康实例多重集和
writer fence。忽略 PID、启动时间和日志位置。process identity 必须包含足以拒绝 PID reuse
的外部身份；只记录 PID 时合同降级为 `:process/best-effort-pid-v1`，恢复最坏终态为 Manual。

反例：旧 fence 实例仍接收新流量、接口集合不同、drain 前终止仍有 borrower 的实例。

### 3.3 Database `:database/logical-state-v1`

观察量为 schema/version、合同选择的可见记录、migration ledger 和 writer fence。忽略物理页、
索引布局和事务 ID。仅在真实实现提供事务幂等键或 query 时承诺自动 reconcile；当前 mock
实现只达到测试合同 `:database/mock-branch-v1`，不能作为生产等价证据。

反例：schema 或可见记录不同、旧 writer fence 仍可提交、migration 状态未知却推测成功。

### 3.4 Network/Emission `:emission-business-key-v1`

观察量为业务幂等键到 `{withheld, committed, compensated, manual}` 的终态映射、receipt 和
补偿证据。自动成功要求外部 idempotency 或可靠 query；两者都没有时唯一允许的未知终态
是 Manual。Candidate Emission 只允许 durable sink，不得出现在 Production 观察量中。

反例：同一业务键产生两次业务效果；Candidate 输出到生产端点；未知结果被记录为成功；
补偿失败但 ledger 标记 compensated。

## 4. P-equivalence `≃P`

两个静止态满足 `≃P` 当且仅当：

1. 最终可用组件和依赖满足关系相同；
2. surviving owner 对共享状态的 Contribution 相同；
3. provider readiness 和 consumer teardown/release 顺序未被违反；
4. 新 Run 获得相同 binding，既有 Run 保持各自固定 snapshot；
5. 内部满足 `≃K`，每类受管理边界资源满足对应 `≃A`；
6. 所有历史差异可审计，且不存在合同外业务差异。

共同验收式为：

```clojure
(p-equivalent?
 real-quiescent-kernel-state
 (spec-observe (canonical-build final-program durable-inputs catalog-id)))
```

`p-equivalent?` 会验证第一参数是具有 Program/Build/Journal closure 的真实有效静止 Kernel State，
并自行调用 `kernel-spec-observe`；两个由测试调用者任意构造的相同 map 不构成证据。
`canonical-build` 是纯函数，不读取旧 Generation、运行时缓存或 Adapter handle。

## 5. Generation 和运行中语义

v0.3 固定采用：旧 Run 继续使用开始时的 Generation/binding/root/fence；新 Run 在发布事件后
原子使用新 Generation；一次 Run 不动态替换 provider 引用。Provider identity、scope 或兼容性
变化必须产生新 Generation。此合同不承诺运行中的函数调用立即看到新 Provider。

## 6. Candidate 非干扰

把任意 Candidate trace 投影到 Production observable 后，只允许 stutter。Candidate 不得持有
Production Grant、凭证、Adapter、Journal、RootStore、host namespace 或 secret 明文；即使绕过
dispatcher，Production Adapter 也必须拒绝 Candidate Grant。

反例：Candidate 改变生产 Workspace head、生产 broker route、生产 Outbox ledger，或通过
network/exception/hash 等通道泄漏 secret 派生值。

## 7. 合同降级规则

Adapter 启动时必须选择并公开一个合同。缺失 idempotency/query、强 process identity、硬隔离或
真实持久后端时，合同必须显式降级，相关 E8/E9 证据不得高于其实际边界。`nil`、默认成功和
无限重试都不是降级合同。
