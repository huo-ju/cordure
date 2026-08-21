# Kernel 第二轮简化执行计划 v0.3（KS8–KS12）

- 状态：本地 complete（KS8–KS12；目标环境 L3 与独立 L5 pending）
- 制定日期：2026-08-21
- 适用合同：`:cordure/equivalence-v0.3`
- 基线提交：`6ffd6792a112`
- 基线工作树：clean
- 主要范围：[`kernel.clj`](../src/ca/jhuo/cordure/kernel.clj)、
  [`kernel/`](../src/ca/jhuo/cordure/kernel/) 与
  [`progress_spec.clj`](../src/ca/jhuo/cordure/progress_spec.clj)
- 本轮任务：KS8–KS12

上游文档：

- [第一轮 Kernel 简化计划](kernel-simplification-plan-v0.3.zh.md)
- [实施状态 v0.3](implementation-status-v0.3.zh.md)
- [证明义务 v0.3](proof-obligations-v0.3.zh.md)
- [Refinement argument v0.3](refinement-argument-v0.3.zh.md)
- [第十八轮复核报告](code-review-follow-up-v0.3-round-18.zh.md)
- [第一轮补充 Gate 证据](evidence/kernel-simplification-gates.edn)
- [Round 18 Gate 证据](evidence/round-18-gates.edn)

## 1. 执行目标

第一轮已经把主 `kernel.clj` 从 5508 行降到 3157 行，并将 Generation release、Recovery、
Process/Inspection 和 Outbox 建成垂直模块。第二轮不再继续拆分这些已经相对内聚的模块，而是处理
仍留在主文件中的三个较完整功能簇：

1. Broker route、revision 与 request 生命周期；
2. Run、Command、Stream 与 Command result delivery；
3. Progress pending 判定与 timeout 协调。

本轮同时追求两种结果，但必须分开验收：

- **结构简化**：主文件只保留 closed-world dispatch、真正跨域的策略和公共 facade；
- **净简化**：删除重复投影、重复 closure 判断和重复状态传播，使整个 Kernel family 的非空代码行、
  字节数和最大函数跨度实际下降。

把代码从一个文件搬到另一个文件只算结构简化。压缩空行、合并多条表达式或隐藏到宏中不算净简化。

## 2. 已验收基线

### 2.1 模块行数

本轮的 Kernel family 明确定义为：

```text
src/ca/jhuo/cordure/kernel.clj
src/ca/jhuo/cordure/kernel/*.clj
src/ca/jhuo/cordure/progress_spec.clj
```

不使用 `kernel*.clj` 之类会漏掉或误收文件的 glob 作为正式统计口径。

| 文件 | 物理行数 | Family 占比 |
|---|---:|---:|
| `kernel.clj` | 3157 | 54.43% |
| `kernel/generation_release.clj` | 695 | 11.98% |
| `kernel/process_inspection.clj` | 662 | 11.41% |
| `kernel/recovery.clj` | 650 | 11.21% |
| `kernel/outbox.clj` | 381 | 6.57% |
| `kernel/shared.clj` | 72 | 1.24% |
| `kernel/generation.clj` | 69 | 1.19% |
| `kernel/resource.clj` | 50 | 0.86% |
| `progress_spec.clj` | 37 | 0.64% |
| `kernel/event_types.clj` | 27 | 0.47% |
| **合计** | **5800** | **100.00%** |

### 2.2 按处理阶段

下表按每段代码的主要责任归类，物理跨度合计严格等于 5800 行。

| 模块 | Helper/Policy | Decide | Evolve | Invariant | Facade | 合计 |
|---|---:|---:|---:|---:|---:|---:|
| `kernel.clj` | 808 | 1197 | 631 | 485 | 36 | 3157 |
| Generation release | 77 | 362 | 174 | 82 | 0 | 695 |
| Process/Inspection | 181 | 233 | 57 | 191 | 0 | 662 |
| Recovery | 152 | 311 | 82 | 105 | 0 | 650 |
| Outbox | 100 | 150 | 88 | 43 | 0 | 381 |
| 叶子模块与 `progress_spec` | 255 | 0 | 0 | 0 | 0 | 255 |
| **合计** | **1573** | **2253** | **1032** | **906** | **36** | **5800** |

### 2.3 复杂度与合同账本

| 指标 | 基线值 |
|---|---:|
| Family 物理行数 | 5800 |
| Family 非空、非纯注释行 | 5730 |
| Family 字节数 | 321993 |
| Family 单词数 | 21565 |
| 最大顶层函数跨度：`kernel/decide` | 1197 行 |
| 第二大顶层函数跨度：`kernel/evolve-one` | 618 行 |
| 第三大顶层函数跨度：全局/跨域 invariant | 485 行 |
| 机械可见控制结构下界 | 645 处 |
| 显式 reject/fail 位置 | 269 处 |
| Kernel `ns-publics` | 精确 24 项 |
| Kernel 公开 `defn` | 14 |
| Command / Event / invariant 关键字 | 66 / 72 / 72 |
| Checkpoint State schema | 3 |
| Journal format | 2 |

物理行数在第一轮下降得比字节数和非空代码行更快，因此本轮不能再把物理 LOC 单独当作复杂度代理。
906 行 invariant 和 269 个 reject/fail 位置也不是删码配额；它们代表需要继续存在的安全边界。

### 2.4 已有验证基线

- 完整 CI：304 tests、2451 assertions、0 failures、0 errors，JAR 构建成功；
- clj-kondo：0 errors、0 warnings；
- JAR `unzip -t`：通过；
- Round 18 Gate：14 tests、43 assertions，report
  `gate-evidence:sha256:c627d25e3d4279de849d751a44dc9a6f6c16d823925640f084988ff6a4c1fda5`；
- 第一轮补充 Gate：3 tests、80 assertions，report
  `gate-evidence:sha256:8bfc6e98ade6ee1cc4df47a89ca94d14375888a9ec228c4707adf214e2dfc377`；
- soak 100 基线：`valid=true`、`quiescent=true`，最终资源归零，report
  `validation-report:sha256:c8ef55f1884b9d625676f4bbc2665d93556c3d5decdc668337784960ef0adc4c`；
- chaos 100、seed `20260820` 基线：`valid=true`、`quiescent=true`、`manual=0`，最终资源归零，report
  `validation-report:sha256:d1a5c6f871fecfcb31615d09c36455faf26ba4ee093068a0f90dfc6a28a218f0`。

这些 ID 是简化前比较基线。最终验收必须重新运行相应 Gate，不得把旧报告写成本轮新证据。

## 3. 本轮范围与优先级

### 3.1 优先对象

| 顺序 | 功能簇 | 当前估算跨度 | 选择理由 | 风险 |
|---|---|---:|---|---|
| 1 | Broker | 约 320 行 | route/revision/request 责任完整，依赖较窄，适合作为第二轮模板 | 中低 |
| 2 | Run/Command/Stream + result delivery | 约 500–650 行 | 主文件最大可合并重复集中区，也是最大结构收益 | 高 |
| 3 | Progress/Timeout | 约 230–270 行 | 已有唯一 kind inventory，可收口 pending 与 timeout 语义 | 中高、跨域 |

### 3.2 本轮不做

以下内容不在 KS8–KS12 范围内：

- 不再拆分 Generation release、Recovery、Process/Inspection、Outbox；只允许为新模块提供窄的纯函数接口；
- 不删除 Lease acquisition、Intent authority、generic Receipt admission 的边界检查；
- 不把 State schema 3 升级为 schema 4；
- 不修改 Journal format 2 或兼容矩阵；
- 不删除持久化字段，不重新引入派生 cache；
- 不引入动态 handler registry、通用状态机解释器或隐藏 command/event 分支的宏；
- 不改公共 command/event grammar，不借重构顺便增加产品功能；
- 不把测试、文档或生成代码计入 Kernel family 的“删码”成果；
- 不把本地验证描述成目标环境 L3 或独立 L5。

Lease、Intent 和 Receipt 仍处于 trusted ingress、effect ownership 与 crash custody 的交界处。它们可以在
后续高风险轮次单独评估，但不应与本轮模块移动混合。

### 3.3 执行顺序

| ID | 任务 | 主要产物 | 依赖 |
|---|---|---|---|
| KS8 | 冻结基线与 characterization Gate | 可复算账本、三组行为快照 | 无 |
| KS9 | Broker 垂直模块 | `kernel.broker`、route/revision 单一事实源 | KS8 |
| KS10 | Run/Command/Stream 与 delivery 模块 | `kernel.run-command`、delivery closure | KS9 |
| KS11 | Progress/Timeout 协调模块 | `kernel.progress-timeout`、唯一 liveness 入口 | KS10 |
| KS12 | 聚合、预算、API、证据收口 | 精简 facade、最终 evidence 与状态文档 | KS11 |

```text
KS8 -> KS9 -> KS10 -> KS11 -> KS12
```

按上述顺序串行执行。任一时刻只保留一个未完成的语义去重，避免 Broker、delivery 与 timeout 同时变化后
无法定位 replay 或 invariant 回退。

## 4. 成功标准与预算

### 4.1 最终预算

| 指标 | 基线 | KS12 目标 | 解释 |
|---|---:|---:|---|
| 主 `kernel.clj` 物理行数 | 3157 | **不高于 2200** | 结构简化目标 |
| Kernel family 物理行数 | 5800 | **不高于 5700** | 至少净减 100 行 |
| Family 非空、非纯注释行 | 5730 | **不高于 5630** | 防止靠空白压缩达标 |
| Family 字节数 | 321993 | **不高于 315000** | 要求表达量真实下降 |
| 最大顶层函数跨度 | 1197 | **不高于 450** | 消除巨型 decide/evolve |
| Kernel `ns-publics` | 24 | **精确保持 allowlist** | 不扩大公共表面 |
| Kernel 公开 `defn` | 14 | **不高于 14** | facade 不增殖 |
| Command/Event/invariant | 66/72/72 | **保持 66/72/72** | closed-world 覆盖不退化 |
| State schema / Journal format | 3/2 | **保持 3/2** | 无持久化断点 |

预算是审查信号，不是删除安全代码的理由。若某个安全分支确实无法在保持可读性和诊断性的前提下合并，
保留该分支并记录偏差；不得通过减少 Gate、合并错误类型或隐藏生成逻辑强行达标。

### 4.2 阶段预算

| 阶段 | 主文件预期净变化 | Family 预期净变化 | 纯移动临时框架上限 |
|---|---:|---:|---:|
| KS8 | 0 | 测量/Gate 代码不计入 family | 0 |
| KS9 Broker | -280 至 -340 | -20 至 -50 | +25 行 |
| KS10 Run/Command/Stream | -480 至 -600 | -50 至 -100 | +35 行 |
| KS11 Progress/Timeout | -200 至 -260 | -20 至 -40 | +25 行 |
| KS12 收口 | -30 至 -100 | 继续净减或持平 | +20 行 |

纯移动提交可以短暂增加 family，但同一 KS 的去重提交完成后必须回到该阶段净预算。若做不到，应停止并判断
该拆分是否只增加了跳转与胶水。

### 4.3 每个提交必须记录的数字

1. 主文件物理行数；
2. Family 物理行数；
3. Family 非空、非纯注释行；
4. Family 字节数；
5. 最大五个顶层函数跨度；
6. Kernel `ns-publics` 与公开 `defn`；
7. tests/assertions 计数；
8. 新增胶水行数与实际删除的重复事实。

所有统计都针对 Git index/commit 中可复算的文件集合；存在 untracked source 时不得宣布阶段完成。

## 5. 不可破坏合同

KS8–KS12 默认都是 schema 3 内的 behavior-preserving refactor。以下合同必须原样保留：

1. public command 继续使用 exact grammar；Kernel-owned workflow、authority、provenance 与 schema 字段不能
   由调用者注入。
2. 所有非法 command 继续在 Journal append 和任何外部 effect 前拒绝。
3. command/event dispatch 继续是显式 closed world；共享 event alphabet 继续精确覆盖 72 项。
4. Broker route root 必须从规范内容重算；generation、activation、lease manifest、provider readiness、
   fence 和 revision 均由当前可信 State 决定。
5. Broker stale revision/ABA 冲突必须拒绝；delete 必须保留 revision tombstone；live request 必须继续保护
   其 route/generation，timeout 后保留 Manual/audit 证据。
6. Run/Command/Stream 必须继续固定 generation、activation、lease/root snapshot 与有限 work potential；
   parent 或 generation 终止后不得继续使用业务结果。
7. Command result delivery 必须保持 durable
   `reserve -> application effect -> effect receipt -> terminal`；公开伪造 delivery marker 必须拒绝。
8. completed-but-undelivered Command 必须持续计入 borrower、Progress、timeout、cleanup、Supervisor discovery
   和 quiescence，直到 delivery、cleanup 或 Manual closure 完成。
9. generic Receipt admission 仍由顶层 Receipt owner 管理；Command 模块只能提供 command-specific exact subject
   与 evidence 校验，不能绕过 trusted receipt provenance。
10. admission、effect-time revalidation 和 invariant 是三个独立边界。它们可以调用一个规范化投影，但不能
    因为“已经检查过”而删除其中任何一次调用。
11. Progress kind/source inventory 继续只存在于 `progress_spec/kind-sources`；`broker-request` 不得遗漏；批量
    查询每次只建立一次 authority view。
12. timeout 必须使用显式 logical time；未到 deadline、缺少 deadline、已 terminal 或未知 policy 都必须拒绝。
13. external/unknown effect 不得自动视为成功；Command、Process、Outbox、Recovery、release 等路径继续进入
    retry、cleanup 或 Manual custody。
14. terminal ordinary Intent 的快路径继续保持零次无意义 authority 查询；live Intent 仍执行 current-authority
    检查。
15. public `evolve` 继续清除历史派生字段；`evolve-one`、`evolve-batch` 保持私有。
16. Journal format 2 与 State schema 3 compatibility matrix 不变；完整但不兼容的历史只能无损拒绝，不能
    截断、隐式迁移或重写 anchor。
17. Catalog handler/version 继续从可信 Catalog contract 派生。
18. 错误必须保持可诊断的 `:error/type`、主体 ID 和冲突证据；不得统一成无上下文的 `:kernel/invalid`。

## 6. 设计边界与依赖方向

本轮允许新增三个内部 namespace：

```text
ca.jhuo.cordure.kernel.broker
ca.jhuo.cordure.kernel.run-command
ca.jhuo.cordure.kernel.progress-timeout
```

推荐依赖方向：

```text
event-types / shared / generation / resource / progress-spec
                    |
                    +--> broker
                    +--> run-command
                    |
                    +--> existing vertical domains
                              |
                              v
                       progress-timeout
                              |
                              v
                    kernel facade + dispatch
```

约束：

- 任一领域模块不得 require 顶层 `ca.jhuo.cordure.kernel`；
- `broker` 和 `run-command` 不得 require `progress-timeout`；
- `progress-timeout` 可以单向调用领域 timeout helper，但领域模块不能反向调用它；
- 不使用大型 dependency map、service locator 或运行时 var lookup 规避循环依赖；
- 每个新模块只暴露顶层 Kernel 实际调用的最小内部接口；
- 对外公共 API 仍由 `ca.jhuo.cordure.kernel` facade 承担。

推荐内部接口不是新公共合同；名称可在纯移动时按实际代码微调，但责任不可漂移：

| 模块 | 最小接口 |
|---|---|
| `broker` | `decide`、`evolve`、`invariant-errors`、必要的 request-timeout evolution |
| `run-command` | `decide`、`evolve`、`invariant-errors`、delivery closure、late/pending 查询 |
| `progress-timeout` | `pending-obligation?`、`decide`、`evolve` |

## 7. 通用执行协议

每个 KS 都按以下顺序执行：

1. **Characterize**：先锁定 event vector、reply map、exception data、state-root 与 replay 结果；
2. **Pure move**：只移动代码和连接显式 dispatch，不重命名持久化键、不改分支条件；
3. **Canonicalize**：引入一个纯投影或 `*-errors`，切换全部既有边界；
4. **Delete duplicate**：调用方全部切换且 mutation Gate 通过后，删除旧实现；
5. **Close evidence**：运行阶段 Gate、记录数字、提交 source/test/doc/evidence 的自洽快照。

“纯移动”和“语义去重”不得放在同一个提交中。移动前后必须比较：

- `decide` 返回的 event 顺序和 reply 完全相同；
- event replay 后的 State 与 `state-root` 完全相同；
- rejection 的 `ex-data` 至少在合同字段上完全相同；
- duplicate、crash prefix 和 replay 后的结果完全相同；
- public facade 与 exact allowlist 完全相同。

共享的是规范事实，不是边界调用次数。例如 route authority 可以只有一个投影，但 publish admission、request
admission 和 invariant 仍分别调用；delivery closure 可以只有一个投影，但 reserve、receipt、Progress、
Supervisor 与 invariant 仍各自在自己的边界使用。

## 8. KS8：冻结第二轮基线与特征 Gate

### 8.1 工作项

1. 将第 2 节的文件集合、SHA、行数、字节数、函数跨度、API 与合同数写入可复算的 baseline record。
2. 增加或确认一个统计命令，显式列出 family 文件；统计失败、文件遗漏或出现新 untracked source 时返回非零。
3. 为 Broker、Run/Command/Stream、Command delivery 和 Progress timeout 建立重构前 characterization Gate。
4. Gate 至少保存 `events`、`reply`、replay 后 `state-root` 和异常 `ex-data`，不能只断言“没有抛错”。
5. 固定当前 tests/assertions 数；后续下降必须在执行记录中逐项解释。

### 8.2 Broker 特征矩阵

至少覆盖：

- publish route 从规范 preimage 重算 content root，并固定 generation/activation/fence/lease manifest；
- stale revision 与 ABA 冲突拒绝；
- delete route 产生 tombstone，revision history 不丢失；
- request begin 重新检查 provider binding/readiness 与 route protection；
- duplicate begin/complete 的结果与 event batch；
- request complete 释放 borrower；
- request timeout 保留 Manual 标记和 audit evidence；
- route 被替换或 generation 改变时，旧 request 的保护关系仍可从 State 重建。

优先复用并加强现有测试：

- `broker-request-rechecks-failed-provider-before-admission`；
- `broker-publication-recomputes-content-root-and-pins-fence`；
- `broker-authority-aba-conflicts-on-stale-revision`；
- `broker-route-deletion-preserves-revision-tombstone`；
- `v03-durable-broker-route-pins-old-generation-until-request-completes`；
- `broker-request-timeout-is-terminal-after-manual-reconciliation`。

### 8.3 Run/Command/Stream 与 delivery 特征矩阵

至少覆盖：

- run begin/complete/cancel 的 parent、generation、activation、manifest、root 与 borrower 变化；
- command issue/complete/cancel/manual 的 work potential、snapshot 与 terminal 变化；
- stream open/close 的 run closure、snapshot 与 borrower 变化；
- delivery reserve 的首次、duplicate 与 conflict；
- effect 已发生但 marker 未写入时的 crash/restart；
- effect receipt subject、target domain、delivery ID 与 command ID 的逐字段 mutation；
- public forged marker 拒绝；
- completed-but-undelivered 在 borrower、Progress、timeout、cleanup 与 quiescence 中仍为 live；
- late result 只进入精确 cleanup continuation，不进入业务状态；
- 两个独立 Command completion 的 K-equivalence/commutativity。

优先复用并加强现有测试：

- `active-command-result-delivery-is-consume-once`；
- `active-command-result-target-domain-is-kernel-pinned`；
- `public-command-result-delivered-cannot-forge-reducer-effect`；
- `command-delivery-is-single-across-independent-reducer-runtimes`；
- `delivery-reservation-survives-effect-before-marker-crash`；
- `completed-undelivered-command-remains-borrower-and-progress-obligation`；
- `closed-run-command-receipt-is-supervisor-discoverable-cleanup`；
- `v03-independent-command-completions-commute-under-k-equivalence`。

### 8.4 Progress/Timeout 特征矩阵

至少覆盖：

- `progress_spec/kind-sources` 的全部 kind 都能路由，未知 kind 拒绝；
- bulk discovery 每次仅构建一次 authority view；
- terminal、invalid `now`、missing deadline、not due、unknown policy 分别使用稳定错误类型；
- `:cancel`、`:revoke`、`:manual-reconciliation` 的 event/reply 精确结果；
- `:drain + :revoke` 的特殊 `:generation/revoked` 路径；
- Command completed-but-undelivered、physical Process、Outbox external、release、Recovery、
  Generation release 和 broker-request 的特殊 custody 结果；
- logical-time driver 只提交 due timeout，重放不依赖 wall clock。

优先复用并加强现有测试：

- `progress-kind-inventory-and-bulk-authority-view-are-single-source`；
- `v03-progress-contract-is-an-explicit-hard-gate`；
- `logical-time-driver-submits-due-timeouts`；
- `physical-process-timeout-keeps-its-protecting-borrower`；
- `cleanup-required-timeout-is-admitted-and-terminal`。

### 8.5 退出门

- baseline record 可从 clean checkout 复算；
- characterization Gate 在任何 source 移动前通过；
- 完整 CI、JAR、clj-kondo、`git diff --check` 通过；
- source 与测试无 untracked 文件；
- 形成仅包含 baseline/Gate 的独立提交。

## 9. KS9：提取 Broker 垂直模块

### 9.1 目标责任

新增 `kernel/broker.clj`，使其完整拥有：

- route root、revision ID、tombstone、publication revision record 和 route lease IDs；
- `:broker/publish-route`、`:broker/delete-route`、`:broker/request-begin`、
  `:broker/request-complete` admission；
- `:broker/route-published`、`:broker/route-deleted`、`:broker/request-begun`、
  `:broker/request-completed` evolution；
- Broker route content authority、revision head/history closure 和 request borrower invariant；
- broker-request timeout 所需的窄 evolution helper。

顶层 Kernel 保留上述 command/event 的显式路由，不保留业务实现副本。

### 9.2 先纯移动

1. 原 helper 和四组 command/event/invariant 原样迁移；不顺便修改错误类型或字段名。
2. 新模块不得 require 顶层 Kernel。
3. top-level `case` 仍逐项列出 Broker command/event；不得用动态 map 吞掉 closed-world 审计点。
4. 对每个 command 比较移动前后的 event vector、reply、exception data 和 replay state-root。
5. 纯移动的 family 临时增量不得超过 25 行。

### 9.3 再统一规范事实

只在纯移动 Gate 通过后引入两个共享事实：

1. **Route authority projection**：从 State 与 route preimage 规范化派生 broker ID、root、generation、
   activation、fence、lease manifest、provider readiness 和 current revision。
2. **Revision closure errors**：统一 current head、expected revision、tombstone 与 history closure 的错误集合。

使用位置必须至少包括 publish admission、delete admission、request admission 与 Broker invariant。调用位置保留，
旧的重复字段拼装和比较在所有调用方切换后删除。

不得把 provider readiness 的实时 admission 检查降格为只在 invariant 检查，也不得把历史 revision 当成
可由当前 route 重新推导的 cache。

### 9.4 Gate

- KS8 Broker 特征矩阵全过；
- route projection 的每个 authority 字段都有 delete/change/swap mutation；
- stale revision、ABA 与 tombstone replay Gate 全过；
- request complete 和 timeout 的 borrower/audit 精确结果不变；
- Journal replay、checkpoint/fresh-JVM 与 state-root 不变；
- 完整 CI、Round 18 Gate、第一轮补充 Gate 全过。

### 9.5 退出门

- Broker decide/evolve/invariant 在主文件中只剩显式 delegation；
- Broker 规范事实无第二份手写字段集合；
- 主文件至少净减 280 行；
- 完成去重后 family 至少净减 20 行；
- 无 namespace cycle，Kernel public allowlist 不变。

## 10. KS10：提取 Run/Command/Stream 与结果交付模块

这是本轮风险最高、收益最大的阶段。必须拆成 characterization、pure move、delivery projection、去重四个
独立提交，不允许一次性重写。

### 10.1 目标责任

新增 `kernel/run_command.clj`，namespace 为 `ca.jhuo.cordure.kernel.run-command`，完整拥有：

- Run begin/complete/cancel admission 与 evolution；
- Command issue/complete/cancel/manual admission 与 evolution；
- Stream open/close admission 与 evolution；
- Command result delivery reserve、terminal marker 和 Manual closure；
- Run/Command/Stream borrower 生命周期；
- command result obligation、late result 与 delivery closure 的纯查询；
- Run version/manifest、Command run/delivery/late-recovery、Stream run closure 等领域 invariant；
- generic Receipt 中 command-result-specific 的 exact subject/evidence 校验函数。

顶层 Kernel 继续拥有 generic Receipt admission、trusted boundary 判定和 public facade。Receipt owner 在完成
通用 provenance 校验后调用 `run-command` 的窄校验；模块不能自行接受 public receipt。

### 10.2 先纯移动

1. 先移动 Run/Command/Stream command 与 event 分支，不改变 result delivery 判断。
2. 再移动 delivery helper 与领域 invariant；每一步都保持可编译、可 replay。
3. `pending-obligation?` 和 `late-command-result?` 的公开 Kernel var 暂时保持一行 facade，不能让现有
   Application、Supervisor 和 Progress 调用者改用内部 namespace。
4. generic `decide-receipt-record` 只提取 command-specific 子校验，其他 receipt owner 逻辑不移动。
5. 公共 `decide` 和 `evolve` 仍只通过显式 command/event case 进入模块。
6. 纯移动的 family 临时增量不得超过 35 行。

### 10.3 统一 delivery closure

建立一个不修改 State 的规范化 delivery projection。它至少表达：

- Command 是否仍有 result obligation；
- 当前阶段是 undelivered、reserved、delivered、cleanup-closed 还是 Manual；
- reservation、delivery、trusted receipt、effect receipt 与 late recovery 的互相引用；
- result target/domain 是否与 Kernel-pinned authority 一致；
- borrower 是否必须继续 live；
- 哪种 terminal 可以合法关闭 obligation。

projection 或配套 `delivery-closure-errors` 必须由以下边界分别调用：

- delivery reserve admission；
- delivery terminal admission；
- command-specific Receipt 校验；
- `pending-obligation?`；
- `late-command-result?` 与 Supervisor cleanup discovery；
- command timeout evolution；
- Run/Command invariant。

不允许通过 projection 缓存新字段到 State，也不允许把 effect-time receipt 验证替换成“reserve 时已经验证”。

### 10.4 去重候选

在 mutation Gate 全过后，删除以下重复表达：

- 多处独立拼装的 command/run/generation/result-target subject；
- delivery reservation 与 terminal 对 receipt/effect evidence 的重复字段比较；
- completed-but-undelivered 在 borrower、Progress 和 invariant 中各自实现的状态集合；
- Run、Command、Stream terminal 时相同的 borrower release 样板；
- late cleanup 与 recovery closure 的重复状态判断。

只有状态路径、terminal 值和 evidence 字段完全相同的 evolution 才可使用小型表驱动 helper。Command 的
completed-but-undelivered、dispatched unknown effect 和 Manual 分支必须保持显式。

### 10.5 Gate

- KS8 Run/Command/Stream 与 delivery 特征矩阵全过；
- reserve、effect、receipt、terminal 四个 crash prefix 均可 fresh-JVM replay；
- forged marker、wrong subject、wrong target、wrong receipt、wrong delivery ID 逐项拒绝；
- completed-but-undelivered 始终阻止 quiescence 且 borrower 不提前释放；
- late result 不写入业务状态，只产生精确 cleanup continuation；
- duplicate delivery consume-once，两个独立 runtime 不能双交付；
- K-equivalence/commutativity Gate 全过；
- terminal ordinary Intent authority 性能 Gate 保持 1000 个 terminal Intent 为 0 次 authority 调用；
- 完整 CI、Round 18 Gate、第一轮补充 Gate 全过。

### 10.6 退出门

- 主文件不再实现 Run/Command/Stream 或 result delivery 领域逻辑；
- generic Receipt owner 与 command-specific validation 的边界清楚且无反向依赖；
- delivery closure 只有一个规范事实来源，但各安全边界仍分别调用；
- 主文件本阶段至少净减 480 行；
- 完成去重后 family 至少净减 50 行；
- Kernel public allowlist 与外部调用点不变。

## 11. KS11：提取 Progress/Timeout 协调模块

### 11.1 目标责任

新增 `kernel/progress_timeout.clj`，namespace 为 `ca.jhuo.cordure.kernel.progress-timeout`，拥有：

- `pending-obligation?` 的完整 kind dispatch；
- `:progress/timeout` admission；
- `:progress/timed-out` evolution；
- uniform timeout state update 的小型纯 helper；
- 对特殊领域 timeout evolution 的显式调用。

`progress_spec.clj` 继续只拥有 kind/source inventory、record lookup 和批量 authority view。不得在新模块再建
第二份 kind set。

### 11.2 依赖策略

Progress 是跨域协调器，不强求伪装成单一领域模块。推荐做法：

- `progress-timeout` 读取 `progress-spec/kind-sources` 和 record；
- 对 Run/Command/Stream 调用 `run-command` 的纯 pending/timeout helper；
- 对 Broker request 调用 `broker` 的 request-timeout helper；
- 对 Generation release、Process、Outbox 等特殊 custody 调用各领域模块的窄 evolution helper，或在
  `progress-timeout` 中保留显式分支；
- 领域模块不能 require `progress-timeout`，从而保持依赖单向。

若增加一组跨模块 callback 比现有显式 `case` 更长、更难审计，则保留一个位于 `progress-timeout` 的显式
kind `case`。本轮目标是移出主文件并共享 liveness 事实，不是消灭所有分支。

### 11.3 允许表驱动的范围

只有以下条件全部满足时，两个 kind 才能共用表驱动 evolution：

- State table 与 ID path 结构相同；
- terminal status 的选择规则相同；
- timeout evidence path 相同；
- borrower release 条件相同；
- 不涉及 external effect、Manual custody、nested obligation 或 generation propagation。

Command、Intent、Outbox、Drain、Generation release、Release、Process 和 Broker request 默认保持显式分支。
不得用含匿名函数的策略表或任意 var lookup 隐藏这些分支。

### 11.4 去重目标

1. `pending-obligation?` 是 timeout admission 与外部 bulk Progress discovery 的唯一 liveness 判定入口。
2. Command liveness 调用 KS10 的 delivery projection，不复制 completed-but-undelivered 条件。
3. timeout evidence 继续只有一个构造方式。
4. kind/source inventory 继续只有 `progress-spec/kind-sources` 一份。
5. 每次 bulk discovery 只构建一次 authority view，不退化成 Command × Receipt 扫描。

### 11.5 Gate

- KS8 Progress/Timeout 特征矩阵全过；
- inventory 中每个 kind 都有 pending 与 timeout 路由 Gate；
- unknown kind、unknown policy、terminal、not-due、missing-deadline 错误保持；
- Command、Process、Outbox、Recovery、release、Generation release、Drain 与 Broker request 特殊路径逐项通过；
- 1000 个 Command 的 bulk discovery 仍只建立一次 authority view；
- logical-time/replay Gate 不读取 wall clock；
- 完整 CI、Round 18 Gate、第一轮补充 Gate 全过。

### 11.6 退出门

- 主文件中只剩 `:progress/timeout` 和 `:progress/timed-out` 的显式 delegation；
- liveness 与 timeout policy 不存在第二份 kind inventory；
- 主文件本阶段至少净减 200 行；
- 完成去重后 family 至少净减 20 行；
- 无循环依赖和大型策略对象。

## 12. KS12：聚合层、函数跨度与最终证据收口

### 12.1 收口主文件

完成 KS9–KS11 后，顶层 Kernel 应只承担：

- initial State 与 legacy-derived-field 清理；
- public authority/liveness facade；
- command/event 的 closed-world dispatch；
- generic Receipt/Intent/Lease 等仍未迁移领域的 owner；
- 真正跨领域的 root、borrower、authority 与 enum invariant 聚合；
- public `decide`、`evolve`、`replay`、`state-root` 与 validation facade。

Broker 和 Run/Command/Stream invariant 必须由领域模块拥有；顶层 `invariant-errors` 只聚合 global/cross-domain
及各领域结果，不保留同义检查。

### 12.2 拆除巨型函数

如果模块迁移后 `decide` 仍超过 450 行，只允许按现有责任边界提取顶层私有 helper，例如：

- Program/Build/Catalog；
- Generation/Transition；
- Lease/Intent/Receipt。

顶层 `decide` 仍保留显式 command keyword 路由。helper extraction 不得引入动态 registry，也不得在本轮
继续迁移 Lease/Intent/Receipt 的 owner。相同规则适用于残余 `evolve-one` 和 global invariant。

目标不是让每个函数都很短，而是保证任何函数都不再同时承载多个无法独立验证的功能簇。最终最大顶层
函数物理跨度不高于 450 行。

### 12.3 API 与合同 Gate

1. Kernel `ns-publics` 必须继续匹配精确 24 项 allowlist；
2. 公开 `defn` 不高于 14；
3. 新内部 namespace 的 public vars 仅限跨 namespace 调用接口，并标注为内部实现，不形成用户合同；
4. command/event/invariant 关键字保持 66/72/72；
5. shared event alphabet 与 Journal ingress/evolve routing 继续逐项相等；
6. `evolve-one`、`evolve-batch` 继续私有，public `evolve` 继续清除旧派生字段；
7. State slot、State schema、Journal format 和 compatibility matrix 不变。

### 12.4 文档与证据

1. 更新 [实施状态](implementation-status-v0.3.zh.md)，分别报告结构变化和 family 净变化；
2. 更新 [Refinement argument](refinement-argument-v0.3.zh.md) 中已迁移函数与责任位置；
3. 若证明义务的实现位置改变，更新 [证明义务](proof-obligations-v0.3.zh.md) 的索引，但不改已证明语义；
4. 新建第二轮 content-addressed Gate evidence，不覆盖 Round 18 或第一轮历史文件；
5. 记录最终模块矩阵、函数跨度、API、合同数、CI、soak/chaos 与 evidence ID；
6. 明确本地实施验证不替代目标环境 L3、真实 Adapter/介质验证或未参与实现者 L5。

### 12.5 最终退出门

- 第 4.1 节全部预算满足，或每个偏差都有安全性依据和后续决策；
- G0–G3 全部通过；
- 所有新增 source/test/doc/evidence 均进入 Git index；
- `git status --short` 无意外文件；
- source、test、doc 与 evidence 在同一提交快照中自洽；
- 没有把历史 FAILED/conditional 状态改写成未经独立验证的 PASS。

## 13. Gate 分级

### G0：每个提交

- fresh JVM 可 require 所有受影响 namespace；
- 相关定向测试通过；
- clj-kondo 0 errors、0 warnings；
- `git diff --check` 通过；
- 无意外 untracked source；
- 记录第 4.3 节八项数字；
- tests/assertions 无未解释下降。

### G1：每个 KS 阶段

- `clojure -T:build ci` 全部通过并成功构建 JAR；
- `unzip -t target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar` 通过；
- 当前完整 Journal/checkpoint corpus replay 后 `state-root` 与预期一致；
- fresh-JVM crash/replay Gate 通过；
- public API、event alphabet 和 progress inventory exact Gate 通过。

### G2：KS9、KS10、KS11、KS12

- Round 18 的 14 个 Gate 重新运行并生成新执行记录；
- 第一轮补充 Gate 重新运行；
- schema 2 anchor 无损拒绝、schema 3 compatibility、terminal Intent authority 性能、public evolve invariant、
  private evolve API 与逐项 event routing Gate 全过；
- 本阶段 mutation/characterization Gate 全过；
- evidence runner 从实际 test result 生成 tests/assertions 数，不手填计数。

### G3：KS12 最终验收

- soak 100：`valid=true`、`quiescent=true`，obligation、pending、manual、outbox、borrower、process 最终归零；
- chaos 100 使用固定 seed `20260820`：`valid=true`、`quiescent=true`、`manual=0`，最终资源归零；
- 新增一次不同固定 seed 的 chaos 100，避免只适配旧 trace；
- JAR 中包含所有新增 namespace，且 `unzip -t` 通过；
- content-addressed report 可从 clean checkout 复现。

建议命令：

```bash
clojure -T:build ci
unzip -t target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar
clj-kondo --lint src test reference-paper-model/src
git diff --check
clojure -M -m ca.jhuo.cordure.validation soak 100
clojure -M -m ca.jhuo.cordure.validation chaos 100 20260820
```

第二个 chaos seed 在执行时固定并写入本文，不使用每次变化的随机 seed 作为发布证据。

## 14. 提交切分

每个功能阶段至少按以下方式拆分：

```text
commit A: characterization Gates and baseline
commit B: pure move with explicit dispatch
commit C: canonical projection/errors and caller switch
commit D: duplicate deletion, evidence, metrics and docs
```

具体建议：

| 提交组 | 唯一主要理由 |
|---|---|
| KS8-A | 固定第二轮 baseline 与 characterization Gate |
| KS9-B | Broker 纯移动 |
| KS9-C | route/revision 规范事实统一与旧实现删除 |
| KS10-B1 | Run/Command/Stream 纯移动 |
| KS10-B2 | result delivery 与领域 invariant 纯移动 |
| KS10-C | delivery projection 切换与重复删除 |
| KS11-B | Progress/Timeout 纯移动 |
| KS11-C | liveness/timeout 规范事实切换与重复删除 |
| KS12-A | 顶层聚合、函数跨度与 API 收口 |
| KS12-B | 完整证据、账本与状态文档 |

每个提交说明必须包含：

- 移动或合并了哪个责任/事实；
- 哪些独立安全边界仍然存在；
- main/family/nonblank/bytes/max-function delta；
- State、command、event、error、schema 是否变化；
- 实际执行的 Gate 与计数。

不要为了减少 commit 数把 pure move、行为修复、schema 变化和文档回填混在一起。

## 15. 停止与回退条件

出现以下任一情况，停止当前 KS，回到最近一个独立可验证提交并重新设计：

1. 标称 pure move 改变 event batch、event 顺序、reply、exception contract、state-root 或 Journal offset；
2. admission、effect-time revalidation、invariant 任一边界被删除；
3. tests/assertions 数下降且无明确合同删除决定；
4. completed-but-undelivered Command 不再阻止 quiescence，或 borrower 提前释放；
5. forged delivery marker、stale Broker revision 或 unknown effect 被接受；
6. terminal ordinary Intent authority 性能回退；
7. bulk Progress authority view 从每批一次退化为每条 Command/Receipt 一次；
8. namespace 出现循环依赖，或为避开循环引入 service locator、动态 var lookup、大型 dependency map；
9. 单个 pure move 的 family 框架增量超过阶段上限且没有明确去重路径；
10. 达成 LOC 目标依赖压缩格式、删除错误上下文、宏生成隐藏分支或搬到 family 统计范围外；
11. KS8–KS12 意外需要 State schema 或 Journal format 变化；
12. 完整但不兼容的 Journal/checkpoint 被修改、截断、隐式接受或重写 anchor；
13. 新模块扩大 Kernel public allowlist或让外部调用方依赖内部 namespace；
14. 既有 soak/chaos 资源归零或 Manual custody 语义回退。

回退优先使用独立提交的普通 `git revert` 或手工反向 patch；不得使用会覆盖调用者工作树的
`git reset --hard`。

## 16. 执行记录模板

每个 KS 完成后追加一份记录：

```markdown
### KSx 执行记录

- 状态：pending / in-progress / complete / reverted
- 基线提交：`<sha>`
- 完成提交：`<sha>`
- 文件责任变化：
- 行数：main `<before> -> <after>`；family `<before> -> <after>`
- 非空代码行：`<before> -> <after>`
- 字节数：`<before> -> <after>`
- 最大顶层函数：`<name> <before> -> <after>`
- 公共 API：`ns-publics <before> -> <after>`；public defn `<before> -> <after>`
- 新增胶水：`<n>` 行
- 合并的规范事实：
- 保留的独立边界：
- State/command/event/invariant/schema/journal 变化：无 / 说明
- 定向 Gate：`<tests>/<assertions>`
- 完整 CI：`<tests>/<assertions>/<failures>/<errors>`
- JAR / clj-kondo / diff-check：
- soak：
- chaos seed 1：
- chaos seed 2：
- evidence ID：
- 遗留风险：
```

## 17. 最终完成定义

满足以下条件后，才可宣布第二轮本地简化完成：

1. Broker、Run/Command/Stream 和 Progress/Timeout 的责任边界符合本计划；
2. 主 `kernel.clj` 不高于 2200 行，整个 family 不高于 5700 行；
3. 非空代码行不高于 5630，字节数不高于 315000，最大顶层函数不高于 450 行；
4. 结构收益与净简化分别报告，不把搬文件写成删码；
5. Kernel public allowlist、66/72/72 合同、State schema 3、Journal format 2 全部不变；
6. Broker authority、Command delivery closure、Progress liveness 各只有一个规范事实来源；
7. admission、effect-time 和 invariant 三层边界没有减少；
8. G0–G3 全过，所有证据从实际 runner 生成且可复算；
9. implementation status、proof obligations、refinement argument、代码与 evidence 同步；
10. 工作树中没有遗漏的 untracked source。

本计划的完成只表示实施者本地的条件化关闭。目标环境 L3、真实介质/Adapter/容器与跨进程 fencing 验证，
以及未参与实现者的独立 L5，仍是外部验收项。当前环境没有可调用的 `$consult-expert` skill/tool，因此
不能以本计划或本地 Gate 代替独立复核。

## 18. 执行记录

### KS8 执行记录

- 状态：complete
- 基线提交：`6ffd6792a112f9e934e2a7cf7c2bc88ba691704d`
- 完成提交：本记录所在的 `KS8-A` 提交（精确 SHA 由 Git history 给出，避免提交自引用）
- 文件责任变化：新增显式 family inventory/metrics runner、可执行 characterization snapshot Gate，以及三份 evidence；生产 source/test 未变
- 行数：main `3157 -> 3157`；family `5800 -> 5800`
- 非空代码行：`5730 -> 5730`
- 字节数：`321993 -> 321993`
- 最大顶层函数：`kernel/decide 1197 -> 1197`
- 公共 API：`ns-publics 24 -> 24`；public defn `14 -> 14`
- 新增胶水：`0` family 行
- 合并的规范事实：无；KS8 仅冻结行为与度量
- 保留的独立边界：Broker admission/invariant、Command delivery admission/effect/replay、Progress timeout admission/evolution 均未修改
- State/command/event/invariant/schema/journal 变化：无；`37/66/72/72/3/2` 保持
- 定向 Gate：`19 tests / 109 assertions / 0 failures / 0 errors`
- 完整 CI：`304 tests / 2451 assertions / 0 failures / 0 errors`
- JAR / clj-kondo / diff-check：通过 / `0 errors, 0 warnings` / 通过
- soak：KS8 不要求重跑；沿用第 2.4 节作为比较基线，不写作本轮新证据
- chaos seed 1：KS8 不要求重跑；沿用第 2.4 节作为比较基线
- chaos seed 2：KS12 待执行
- evidence ID：`kernel-characterization:sha256:343f253564b57b8b317cf92e0b45078b974e61b91d3e8938dd0fe5b00fd61e3a`；`gate-evidence:sha256:cb2badebc35925ddf7ba54c6fe7093bebad2e4e2e90266e5967dc83eaef4d1a2`
- 遗留风险：目标环境 L3、真实 Adapter/介质与未参与实现者 L5 未完成；当前环境无 `$consult-expert` skill/tool

### KS9 执行记录

- 状态：complete
- 基线提交：`87235b7b79b420f7e7e61aabfbd8dc1b0091ae58`
- 纯移动提交：`50e1a63b8ee6d5fe881afc8caf24505dc488bd14`
- 完成提交：`df98a57`（evidence/账本位于后续 KS9-D 提交）
- 文件责任变化：Broker 的 4 个 command、4 个 event、route retirement、request timeout evolution 与 3 类 invariant 迁入 `kernel.broker`；顶层保留显式 command/event delegation
- 行数：main `3157 -> 2817`；family `5800 -> 5780`
- 非空代码行：`5730 -> 5712`
- 字节数：`321993 -> 320916`
- 最大顶层函数：`kernel/decide 1197 -> 1039`
- 公共 API：`ns-publics 24 -> 24`；public defn `14 -> 14`
- 新增胶水：pure move family 临时 `+24` 行，低于 `+25` 上限；完成去重后相对轮次基线净减 `20` 行
- 合并的规范事实：route authority projection、publish revision preimage、revision CAS admission、tombstone evolution
- 保留的独立边界：publish admission、delete admission、request admission 与 Broker invariant 仍分别调用；provider readiness 仍在实时 admission 检查
- State/command/event/invariant/schema/journal 变化：无；`37/66/72/72/3/2` 保持
- 定向 Gate：Broker `6/53`；Round 18 `14/43`；补充 Gate `3/80`，全部 0 failure/error
- 完整 CI：`304 tests / 2451 assertions / 0 failures / 0 errors`
- JAR / clj-kondo / diff-check：通过（JAR 含 `kernel/broker.clj`）/ `0 errors, 0 warnings` / 通过
- soak：KS12 重跑
- chaos seed 1：KS12 重跑
- chaos seed 2：KS12 执行
- evidence ID：`kernel-simplification-stage:sha256:ba9a72d24b2332294f1355c0e7c29bb26cf2b14210946dfc7df1c8aa6971bc83`
- 遗留风险：内部 namespace 不是用户 API；目标环境 L3、真实 Adapter/介质与独立 L5 仍 pending；当前环境无 `$consult-expert` skill/tool

### KS10 执行记录

- 状态：implementation complete；阶段 family LOC 预算偏差 24 行
- 基线提交：`3fd1095d1b9f035fe811758aecc52081f8a08c49`
- 纯移动提交：`6c7cf48`（Run/Command/Stream）、`fb49406`（delivery/invariant）
- 完成提交：`dd75f6e`
- 文件责任变化：Run/Command/Stream admission/evolution、result delivery、late/pending closure、command timeout 与领域 invariant 迁入 `kernel.run-command`；公开 `late-command-result?`/`pending-obligation?` facade 保留
- 行数：main `2817 -> 2284`（净减 533，达到至少 480）；family `5780 -> 5754`（净减 26，距阶段净减 50 目标差 24）
- 非空代码行：`5712 -> 5686`
- 字节数：`320916 -> 318485`
- 最大顶层函数：`kernel/decide 1039 -> 830`；`kernel/evolve-one 543 -> 440`
- 公共 API：`ns-publics 24 -> 24`；public defn `14 -> 14`
- 新增胶水：pure move 峰值 family `+28` 行，低于 `+35` 上限
- 合并的规范事实：result target preimage、effect evidence validation、result obligation、terminal decision 与 child authority checks
- 保留的独立边界：reserve admission、terminal admission、application effect、trusted Receipt、timeout、Progress、late cleanup 与 invariant 均保留
- State/command/event/invariant/schema/journal 变化：无；`37/66/72/72/3/2` 保持
- 定向 Gate：`8/36`；Round 18 `14/43`；补充 Gate `3/80`，全部 0 failure/error
- 完整 CI：`304 tests / 2451 assertions / 0 failures / 0 errors`
- JAR / clj-kondo / diff-check：通过（JAR 含 `kernel/run_command.clj`）/ `0 errors, 0 warnings` / 通过
- 预算偏差决策：保留显式 delivery/timeout/error 分支；不以压缩格式、宏或删除诊断上下文凑 24 行。该偏差不写作 PASS，最终 family 预算仍须由 KS11/KS12 的真实去重满足
- evidence ID：`kernel-simplification-stage:sha256:b2e100bdc8a7c8d9dfba42ee1208299e79e03c651343654a79bda109653bb682`
- 遗留风险：KS10 阶段 LOC Gate 未完全满足；L3、真实介质/Adapter 和独立 L5 pending；当前环境无 `$consult-expert` skill/tool

### KS11 执行记录

- 状态：complete
- 基线提交：`ec5741200ff33a8abc78d1406bf9afb140d3f994`
- 纯移动提交：`ceccb48`
- 完成提交：`e203726`
- 文件责任变化：Progress kind liveness、timeout admission/evolution 迁入 `kernel.progress-timeout`；`progress-spec` 继续独占 kind/source inventory、record lookup 和 authority view；顶层保留公开 facade 与显式 command/event delegation
- 行数：main `2284 -> 2080`（净减 204）；family `5754 -> 5734`（净减 20）
- 非空代码行：`5686 -> 5659`
- 字节数：`318485 -> 317051`
- 最大顶层函数：`kernel/decide 830 -> 792`；`kernel/evolve-one 440 -> 314`
- 公共 API：`ns-publics 24 -> 24`；public defn `14 -> 14`
- 新增胶水：pure move 后 family `5749`，未高于 KS10 基线；无临时正增长
- 合并的规范事实：12-kind pending dispatch、timeout-policy terminal mapping、timeout evidence state write；Command liveness 继续调用 KS10 result-obligation projection
- 保留的独立边界：Command、Intent、Outbox、Drain、Generation release、Release、Process、Broker request 均保留显式特殊 evolution
- bulk authority view：1000 个 Command + 1 个 Broker request，只构建 1 次 view
- State/command/event/invariant/schema/journal 变化：无；`37/66/72/72/3/2` 保持
- 定向 Gate：`9/97`；Round 18 `14/43`；补充 Gate `3/80`，全部 0 failure/error
- 完整 CI：`305 tests / 2488 assertions / 0 failures / 0 errors`
- JAR / clj-kondo / diff-check：通过（JAR 含 `kernel/progress_timeout.clj`）/ `0 errors, 0 warnings` / 通过
- evidence ID：`kernel-simplification-stage:sha256:de8c5750eff831ffc642560cda8cb8120dc5dfcd8113c24dcece23a144299df2`
- 遗留风险：最终 family/nonblank/bytes/max-function 预算由 KS12 收口；L3、真实介质/Adapter 和独立 L5 pending；当前环境无 `$consult-expert` skill/tool

### KS12 执行记录

- 状态：本地 complete；外部验收 pending
- 基线提交：`574b6365023a7bc995d3ed5fe17083b8c2686773`
- 完成提交：`284d57058887984f7674e139b13b78baab4951b7`
- 收口内容：`decide` 按 deployment/generation 与 Intent/Lease 责任簇拆分，顶层保留 closed-world 显式路由；content identity、physical Lease acquisition provenance、duplicate admission 与 timeout 写入使用规范化 helper
- 最终行数：main `2032 <= 2200`；family `5678 <= 5700`
- 最终非空代码行：`5610 <= 5630`
- 最终字节数：`314868 <= 315000`
- 最大顶层函数：`decide-intent-lease 391 <= 450`
- 第二轮基线净变化：main `3157 -> 2032`（`-1125`）；family `5800 -> 5678`（`-122`）；nonblank `5730 -> 5610`（`-120`）；bytes `321993 -> 314868`（`-7125`）
- KS10 阶段 family LOC 偏差：已由 KS11/KS12 的真实净去重吸收；最终 family 比 KS10 基线低 102 行，不再构成最终预算偏差
- 公共 API 与合同：`ns-publics 24`、public defn `14`、State/command/event/invariant/schema/journal `37/66/72/72/3/2`
- G0/G1：characterization 精确不变；完整 CI `305/2488`；JAR/unzip、clj-kondo `0/0`、diff-check 通过
- G2：Round-2 `19/109`、Round 18 `14/43`、补充 Gate `3/80`、KS12 focused `8/248`，全部 0 failure/error
- G3：soak 100、chaos 100 seed `20260820` 与 `20260821` 均 valid/quiescent，manual 与最终 obligation/pending/outbox/borrower/process 归零
- evidence ID：`kernel-simplification-round-2-final:sha256:8abddb4505fbde7d59fea6f6029a556957b818a468159cb90dde58dea1e12d48`
- 遗留风险：真实 Adapter/Journal/Process/容器、跨进程 fencing、目标环境长期 chaos 与未参与实现者 L5 仍 pending；当前环境无 `$consult-expert` skill/tool
