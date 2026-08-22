# Kernel 第三轮简化执行计划 v0.3（KS13–KS17）

- 状态：本地强制阶段完成（KS13–KS16 complete；KS17 not-executed；外部 L3/L5 pending）
- 制定日期：2026-08-21
- 适用合同：`:cordure/equivalence-v0.3`
- 基线提交：`5b28d26a463364eb85087b89ee91cf7d4e4ea588`
- 基线工作树：clean
- 强制阶段：KS13–KS16
- 可选阶段：KS17（仅在明确批准 State schema 4 后执行）
- 主要范围：[`kernel.clj`](../src/ca/jhuo/cordure/kernel.clj)、
  [`kernel/`](../src/ca/jhuo/cordure/kernel/)、
  [`progress.clj`](../src/ca/jhuo/cordure/progress.clj) 与
  [`progress_spec.clj`](../src/ca/jhuo/cordure/progress_spec.clj)

上游文档：

- [第一轮 Kernel 简化计划](kernel-simplification-plan-v0.3.zh.md)
- [第二轮 Kernel 简化计划](kernel-simplification-plan-v0.3-round-2.zh.md)
- [实施状态 v0.3](implementation-status-v0.3.zh.md)
- [证明义务 v0.3](proof-obligations-v0.3.zh.md)
- [Refinement argument v0.3](refinement-argument-v0.3.zh.md)
- [第二轮最终证据](evidence/kernel-simplification-round-2-final.edn)
- [Round 18 Gate 证据](evidence/round-18-gates.edn)

## 1. 执行目标

第二轮已经完成结构拆分：主 `kernel.clj` 从 3157 行降到 2032 行，Kernel family 从 5800 行降到
5678 行，最大顶层函数降到 391 行。第三轮不再以移动代码或继续拆 namespace 为主要手段，而是删除仍然存在的：

1. 被另一条件严格蕴含的检查；
2. 多个模块重复维护的规范投影；
3. 只被当作布尔值使用、却构造详细错误集合的 helper；
4. closed-world 顶层路由已经支配的 leaf-module 防御分支；
5. 同一 event/evolve 路径内的重复状态写入或重复 authority 重建；
6. 可证明同构的持久化事实，但这一类只在可选 KS17 中处理。

本轮称为“事实去重轮”。衡量标准是整个 Kernel family 的表达量真实下降，而不是主文件变短、文件数增加、
格式压缩或把逻辑移到统计范围之外。

第三轮必须同时满足：

- 删除的是重复实现或过度保护，不是 crash custody、authority、provenance 或 progress 语义；
- admission、effect-time revalidation、invariant 三个独立边界仍然存在；
- command/event closed world 不退化；
- schema 3 强制阶段不改变 State root、checkpoint 或 Journal 兼容合同；
- invariant 数量允许因严格蕴含证明而下降，但无效 State 的拒绝覆盖不得下降。

## 2. 已验收基线

### 2.1 Kernel family 口径

正式统计集合固定为以下 13 个 tracked source：

```text
src/ca/jhuo/cordure/kernel.clj
src/ca/jhuo/cordure/kernel/broker.clj
src/ca/jhuo/cordure/kernel/event_types.clj
src/ca/jhuo/cordure/kernel/generation.clj
src/ca/jhuo/cordure/kernel/generation_release.clj
src/ca/jhuo/cordure/kernel/outbox.clj
src/ca/jhuo/cordure/kernel/process_inspection.clj
src/ca/jhuo/cordure/kernel/progress_timeout.clj
src/ca/jhuo/cordure/kernel/recovery.clj
src/ca/jhuo/cordure/kernel/resource.clj
src/ca/jhuo/cordure/kernel/run_command.clj
src/ca/jhuo/cordure/kernel/shared.clj
src/ca/jhuo/cordure/progress_spec.clj
```

`progress.clj` 是本轮 no-op grammar 删除和 Gate 调整的相关调用方，但不计入既有 Kernel family LOC 口径。

### 2.2 文件行数

| 文件 | 物理行数 | 字节数 |
|---|---:|---:|
| `kernel.clj` | 2032 | 113122 |
| `kernel/generation_release.clj` | 692 | 40197 |
| `kernel/process_inspection.clj` | 660 | 37669 |
| `kernel/recovery.clj` | 645 | 36955 |
| `kernel/run_command.clj` | 504 | 27504 |
| `kernel/outbox.clj` | 381 | 18858 |
| `kernel/broker.clj` | 318 | 17812 |
| `kernel/progress_timeout.clj` | 165 | 9058 |
| `kernel/shared.clj` | 86 | 3665 |
| `kernel/generation.clj` | 68 | 3325 |
| `kernel/resource.clj` | 63 | 3186 |
| `progress_spec.clj` | 37 | 1724 |
| `kernel/event_types.clj` | 27 | 1793 |
| **合计** | **5678** | **314868** |

Family 非空、非纯注释行是 5610，单词数是 21352。

### 2.3 最大函数与防御代码

| 顶层函数 | 跨度 |
|---|---:|
| `kernel/decide-intent-lease` | 391 |
| `generation-release/decide` | 362 |
| `kernel/decide-deployment-generation` | 334 |
| `kernel/evolve-one` | 313 |
| `kernel/global-and-cross-domain-invariant-errors` | 296 |
| `process-inspection/invariant-errors` | 191 |

全局及领域 `invariant-errors` 合计约 818 行。静态调用账本没有发现零引用的私有函数；当前复杂度主要来自
重复证明和重复投影，而不是可整段删除的死函数。State 中唯一明确未被生产源码读写的槽位是 `:errors`，但删除
它会改变 State schema，只能进入 KS17。

### 2.4 合同基线

| 指标 | 基线 |
|---|---:|
| Kernel `ns-publics` | 24 |
| Kernel 公开 `defn` | 14 |
| Application-facing command | 50 |
| 顶层 routed command | 66 |
| Event alphabet | 72 |
| invariant keyword | 72 |
| State slots | 37 |
| Checkpoint schema | 3 |
| Journal format | 2 |

`66` 个 routed command 当前已由人工/静态审阅确认，但现有 metrics runner 将其硬编码为 `66`；这不是可接受的
长期 Gate，必须在 KS13 修复。

### 2.5 验证基线

- 完整 CI：305 tests、2488 assertions、0 failures、0 errors；
- Round 18 Gate：14 tests、43 assertions，全部通过；
- 第二轮 Gate：19 tests、109 assertions，全部通过；
- 第一轮补充 Gate：3 tests、80 assertions，全部通过；
- KS12 focused Gate：8 tests、248 assertions，全部通过；
- JAR 构建及 `unzip -t`：通过；
- clj-kondo：0 errors、0 warnings；
- `git diff --check`：通过；
- soak 100：valid、quiescent，最终资源归零；
- chaos 100，seed `20260820`、`20260821`：valid、quiescent、manual 0，最终资源归零。

上述结果是第三轮开始前的比较基线。最终证据必须在完成快照上重新生成，不得复用旧 report ID 冒充新执行。

## 3. 范围、优先级与非目标

### 3.1 强制范围

| 顺序 | 功能簇 | 主要问题 | 风险 |
|---|---|---|---|
| 1 | Metrics / route Gates | command 数硬编码、event owner Gate 过弱 | 低 |
| 2 | Resource / Shared / dispatch | 严格蕴含、no-op helper、重复路由 | 低 |
| 3 | Broker / Run / Recovery helper | 错误向量只作布尔值、重复 authority 重建 | 中低 |
| 4 | Process / Receipt / Intent invariant | canonical projection 被手工重算、多组 closure 重叠 | 中高 |
| 5 | Generation Release / Outbox | workflow/result/borrower 投影重复 | 中高 |
| 6 | 被严格蕴含的 invariant | validity 不变但诊断名称或数量变化 | 中高 |

### 3.2 可选范围

KS17 只评估 State schema 4。候选包括：

- `:consumed-acquisition-receipts` 是否可由 `:effect-receipt-owners` 的 Lease owner 子集完全替代；
- 未使用的 `:errors` State slot；
- Activation status 是否是当前模型中的持久化镜像，还是未来独立 lifecycle 的保留合同；
- `:recovery-tokens` 是确定性查询视图、唯一性 witness，还是 authority commitment；
- Process `:task-ids` 是可由 history/in-flight 重建的 cache，还是必须保留的 O(1) consume-once witness。

这些候选不得因为“看起来重复”而直接删除。KS17 必须先完成字段证明账本和兼容性决策。

### 3.3 本轮不做

- 不为了缩短文件继续拆分已有垂直模块；
- 不引入动态 command/event registry、通用状态机解释器或隐藏分支的宏；
- 不把代码搬到 family 统计范围外；
- 不压缩格式、合并无关表达式或删除错误上下文来凑 LOC；
- 不删除 admission、effect-time、invariant 任一边界调用；
- 不改变 Command delivery、Process custody、Recovery reservation、Lease ownership 或 Broker ABA 语义；
- KS13–KS16 不改变 State schema 3、Journal format 2、command grammar 或 event grammar；
- 不把本地 soak/chaos 写成目标环境 L3、真实介质验证或独立 L5。

## 4. 成功标准与预算

### 4.1 强制阶段目标

| 指标 | 基线 | KS16 退出门 | Stretch |
|---|---:|---:|---:|
| 主 `kernel.clj` 物理行数 | 2032 | ≤ 1980 | ≤ 1950 |
| Kernel family 物理行数 | 5678 | **≤ 5550** | ≤ 5500 |
| Family 非空、非纯注释行 | 5610 | ≤ 5485 | ≤ 5435 |
| Family 字节数 | 314868 | ≤ 308500 | ≤ 305000 |
| 最大顶层函数 | 391 | 不高于 391 | ≤ 370 |
| Kernel `ns-publics` | 24 | 精确 24 | 精确 24 |
| Kernel 公开 `defn` | 14 | ≤ 14 | ≤ 14 |
| routed command / event | 66 / 72 | 精确 66 / 72 | 精确 66 / 72 |
| State schema / Journal format | 3 / 2 | 精确 3 / 2 | 精确 3 / 2 |

Invariant keyword 不再设置“必须保持 72”的数量 Gate。数量可以下降，但每个删除项必须满足第 7 节的蕴含证明、
mutation Gate 和诊断合同决策。不得用减少 invariant 数量本身作为成功指标。

### 4.2 阶段预算

| 阶段 | 生产 source 预期净变化 | 说明 |
|---|---:|---|
| KS13 | 0；允许 test/script 增长 | 只修复测量与 characterization |
| KS14 | −45 至 −65 | 可证明的局部真冗余 |
| KS15 | −55 至 −90 | canonical projection 与重复 closure 合并 |
| KS16 | −15 至 −25 | 严格蕴含 invariant 和诊断收口 |
| KS17 | 至少再净减 50 才可执行 | 包含 family 与直接受影响的等价模型代码 |

各区间存在重叠，不能简单相加后当作承诺。KS16 的硬退出门是 family 至少净减 128 行至不高于 5550；若做不到，
必须记录哪些候选因安全或可读性原因保留，不得通过格式压缩补差。

### 4.3 净简化规则

一个改动只有满足以下条件才计入净简化：

1. 删除了一个规范事实的重复实现、被支配条件或无用构造；
2. 新 helper 的定义与调用胶水少于被替换代码；
3. helper 至少服务两个独立调用点，或替换一个明显错误向量/重复 projection；
4. 没有把逻辑移入宏、测试、文档、生成代码或 family 外部；
5. 非空行和字节数与物理 LOC 同方向下降；
6. 改动后的控制流比改动前更直接，不以高阶抽象隐藏领域差异。

## 5. 不可破坏合同

KS13–KS16 必须保持：

1. public command exact grammar，以及 Kernel-owned workflow、authority、provenance 字段的拒绝；
2. 所有非法 command 在 Journal append 和任何外部 effect 前拒绝；
3. command/event dispatch 是显式 closed world；Journal ingress 与 Kernel event alphabet 精确相等；
4. Command result delivery 仍为 durable `reserve → application effect → effect receipt → terminal`；
5. completed-but-undelivered Command 继续计入 borrower、Progress、timeout、cleanup、Supervisor 与 quiescence；
6. Process external identity 只来自 trusted Receipt，且 reservation、owner、provenance、cleanup evidence 闭合；
7. Recovery 每一步继续要求 durable reservation、当前 parent authority、token provenance 和有限 retry fuel；
8. physical Lease acquisition/release 继续要求 trusted Receipt、unique consumption、Recovery Token 与 external-ref closure；
9. Broker route root/revision/fence/borrower 继续由当前 State 重建并拒绝 stale revision/ABA；
10. unknown/possibly-applied effect 继续进入 durable cleanup 或 Manual，不自动视为成功；
11. timeout 继续使用显式 logical time，并拒绝 missing deadline、not due、terminal、unknown policy；
12. public `evolve` 继续清除旧派生字段，`evolve-one`/`evolve-batch` 继续私有；
13. 完整但不兼容的 Journal/checkpoint 继续无损拒绝，不截断、不隐式迁移；
14. public Kernel allowlist 在强制阶段保持精确 24 项。

“三个边界调用同一个规范投影”是允许且推荐的；“因为 admission 已检查，所以删除 effect-time 或 invariant”不允许。

## 6. 候选删除账本

### 6.1 A 级：局部可证明真冗余

| ID | 位置 | 判定 | 预估净减 |
|---|---|---|---:|
| R3-A01 | `resource/recovery-in-progress?` | 是 `borrowers-of` 的严格子集，而 `releasable?` 已要求 borrower 为空 | 6 |
| R3-A02 | `resource/root-pin-counts` | 重复枚举 `generation/root-ids` 的同一组字段 | 3–5 |
| R3-A03 | `shared/timeout-evidence` | 单一调用点的一行包装 | 1–2 |
| R3-A04 | `progress/grammar-kind` | 对所有输入恒等于 identity | 4 |
| R3-A05 | `progress-timeout/activation-status` | 三个 policy 下恒等于 `generation-status` | 1–2 |
| R3-A06 | `generation/domain-admitted?` | inspection allowed set 构造两次 | 3–4 |
| R3-A07 | `generation-release` completion wrapper | 只取 canonical projection 的一个 key | 2 |
| R3-A08 | Generation Release workflow | `workflow-fields` 后重复写同值 `:work/remaining` | 1–2 |
| R3-A09 | `lease/acquire` | 在必然拒绝 token 前仍调用 `pin-token` | 2–3 |
| R3-A10 | Lease owner public rejection | attach/detach 两个分支完全相同 | 3 |
| R3-A11 | `evolve-one` unknown event | inventory precheck 与 `case` default 重复 | 2 |
| R3-A12 | Run/Command event dispatch | 三组 selector 调用同一 `run-command/evolve` | 4 |
| R3-A13 | Process status evolve | provenance merge 后再次写同值 external-ref | 2 |
| R3-A14 | Command completed evolve | 已构造完整 `completed`，随后重复逐字段写入 | 2 |
| R3-A15 | Broker delete/request | 为读取 revision/borrower 重建整份 route authority | 2–4 |

R3-A01 必须增加 borrower 组合 characterization，证明所有 live Recovery borrower 已被 `borrowers-of` 覆盖。
R3-A04、R3-A05 应使用简单相等性测试，不引入新的抽象。

### 6.2 B 级：只需要布尔值的错误集合

| ID | 当前 helper | 当前调用方式 | 目标 |
|---|---|---|---|
| R3-B01 | `run-command/child-run-errors` | 仅 `seq` | `child-run-valid?` |
| R3-B02 | `broker/route-authority-errors` | 仅 `seq` | `route-authority-valid?` |
| R3-B03 | `recovery/parent-errors` | 所有调用者仅 `seq` | `recovery-parent-authorized?` 或等价 predicate |

转换后不得丢失调用边界。尤其 R3-B03 仍须分别从 Recovery admission、reserve/effect 和全局 invariant 调用。

预计合计净减 12–20 行。

### 6.3 C 级：canonical projection 合并

| ID | 重复事实 | 目标 projection | 预估净减 |
|---|---|---|---:|
| R3-C01 | Process start provenance 手工逐字段复核 | 以 `start-provenance-value` 生成 canonical expected value | 15–25 |
| R3-C02 | successful-start 与 external-receipt 两个反向 loop | 一个 Process Receipt owner/continuation projection | 8–15 |
| R3-C03 | Process absence predicate 与 inspection authority 重复 subject 字段 | inspection subject/outcome projection | 8–15 |
| R3-C04 | ordinary Intent grant closure 与 live authority 重叠 | 按 special/live/terminal 选择唯一 closure projection | 6–12 |
| R3-C05 | Generation Release planned/manual workflow loop | status→expected workflow/borrower projection | 6–10 |
| R3-C06 | Outbox commit/compensation result 和 borrower loop | 参数受限的 terminal-result/borrower projection | 12–20 |
| R3-C07 | Receipt effect owner、Lease acquisition map 的公共字段 | receipt-owner projection，保留双向 closure | 10–20 |
| R3-C08 | Broker publish/request provider readiness | provider readiness predicate | 2–5 |
| R3-C09 | Recovery graph/token/result key sets | 命名的 node/token completion projection | 5–10 |

不得为了合并 C 级候选创建通用工作流 DSL。一个 helper 如果需要大量 flags、动态 handler 或超过五个行为参数，
说明领域差异大于重复收益，应停止该项。

### 6.4 D 级：严格蕴含或诊断性过度保护

| ID | 条件 A | 被蕴含/支配的条件 B | 决策要求 |
|---|---|---|---|
| R3-D01 | `generation/activation-closure` 的 declared=actual | `generation/manifest-consistency` 的 declared→owner | 删除 B；mutation Gate 证明 validity 不变 |
| R3-D02 | live ordinary Intent 的完整 `intent-authority-errors` | 同一 Intent 的最小 grant closure | live 路径只保留完整 projection |
| R3-D03 | Process Receipt 两个 loop 的条件并集 | 两份重复 process/provenance/owner 检查 | 合并后保持 invalid-state 条件并集 |
| R3-D04 | Process exact public allowlist | 单独的 workflow-control reject | 明确是否允许错误类型收口 |
| R3-D05 | Recovery `completed` 专用错误 | 随后的 `not in-progress` 通用错误 | 仅在错误类型非合同后删除 |
| R3-D06 | 顶层 closed-world route | Outbox/Recovery/Generation Release leaf unknown defaults | KS13 exact owner Gate 完成后删除 |
| R3-D07 | drain+revoke 直接产生 `generation/revoked` | `progress/timed-out` evolve 的 drain/revoke arm | 查清 schema 3 Journal corpus 后决定 |

D 级删除允许异常 message、error type、invariant keyword 或错误条目数量变化，但必须在提交说明中单独列出。
Application-facing 错误若被文档或调用者匹配，默认视为合同并保留；内部 leaf-module unknown error 默认不是公共合同。

### 6.5 E 级：State schema 4 候选

当前 `lease/acquired` 在同一条件下同时写入：

```clojure
:consumed-acquisition-receipts receipt-id -> lease-id
:effect-receipt-owners receipt-id -> {:owner/type :lease :owner/id lease-id}
```

两者随后在 admission 和 invariant 中分别维护。KS17 应首先证明对所有 schema 3 可达 State：

```text
consumed-acquisition-receipts[r] = l
iff
effect-receipt-owners[r] = {:owner/type :lease :owner/id l}
```

若成立，可保留通用 `:effect-receipt-owners` 作为唯一 consume-once witness，删除前一字段。预计 Kernel family
净减 15–25 行，等价模型及测试还会有额外减少。

仅这一项不足以自动批准 schema 4。KS17 还要评估 `:errors` 等候选，使整个 schema-break 改动至少净减 50 行，
否则记录“不执行”并结束第三轮。

## 7. Invariant 删除证明规则

### 7.1 有效性合同与诊断合同分离

每个 invariant 候选必须分别回答：

1. 删除后 `valid-state?` 接受的 State 集合是否扩大；
2. 删除后 `invariant-errors` 的 keyword、数量或 data 是否变化；
3. 外部调用方是否依赖第 2 项；
4. 若诊断变化，是否已更新测试、证明义务和实施状态。

本轮优先保证第 1 项严格不变。不能再用“invariant keyword 仍是 72”代替有效性证明，因为重复 invariant 本身会
提高计数。

### 7.2 严格蕴含证明模板

对每个删除项记录：

```text
保留条件：A(state)
删除条件：B(state)
证明目标：forall state, A(state) => B(state)
因此：not B(state) => not A(state)
结论：删除 B 不会把原本 invalid 的 State 变成 valid
诊断变化：<keyword / multiplicity / data>
```

R3-D01 的证明应明确写为：若某 Generation 的 declared activation set 等于所有指回该 Generation 的实际
activation set，则每个 declared activation 必然存在且 `:generation/id` 等于该 Generation，因此
manifest-consistency 被 exact closure 蕴含。

### 7.3 Mutation Gate

每个 C/D 级候选至少构造以下 mutation：

- 删除正向 owner/provenance；
- 删除反向 index/witness；
- 将 ID 指向另一合法实体；
- 修改 fence、generation、activation、domain、receipt 或 external-ref 中一个字段；
- terminal/live 两种状态分别覆盖；
- 缺失实体与存在但 attribution 错误分别覆盖；
- 如有特殊 timeout/manual 例外，单独覆盖例外与非例外。

Gate 应比较简化前冻结的 validity expectation，而不是只断言某个已知 keyword 仍出现。确实属于诊断合同的场景，
再额外断言 keyword/data。

## 8. KS13：修复度量与 characterization Gate

### 8.1 Command inventory 派生

修改 `script/kernel_family_metrics.clj`，禁止出现 `:commands 66` 形式的手填结果。runner 应从顶层 `decide`
closed-world selector 或唯一可信 inventory 计算 routed command 集合，并报告：

- application-facing command set；
- trusted/internal command set；
- 二者交集必须为空；
- union 必须等于顶层 routed command set；
- routed command count 当前应为 66，但 `66` 只作为 assertion expectation，不作为计算结果。

若选择读取 Clojure form，应使用 reader 遍历 `case` selector，不使用正则匹配 source text。

### 8.2 Event owner Gate

替换当前“错误不是 `:kernel/unknown-event` 即算 routed”的弱 Gate。新 Gate 必须证明：

1. `journal/event-types = kernel/event-types`；
2. 顶层 `evolve-one` 对 72 个 event 各有且仅有一个 owner；
3. delegated event 必须存在于对应 leaf `evolve` 的 selector；
4. leaf selector 不得包含顶层未委派给它的 event；
5. main-owned event 与 delegated event 的并集精确等于 72；
6. unknown event 仍产生顶层 `:kernel/unknown-event`。

可以通过读取 forms 建立 selector 集合，或在测试中用 `with-redefs` 为 leaf owner 安装 sentinel。不得维护第二份
手工 72 项 mapping。

### 8.3 Invariant obligation matrix

新增第三轮 characterization 数据：

- 72 个当前 invariant keyword 的 owner namespace；
- 对应 proof obligation 或 mutation family；
- 是否属于 validity contract、diagnostic contract 或两者；
- 本轮候选的 implication/union 关系；
- 删除后预期 keyword count。

原始 72 项作为历史基线保留，但 KS16 Gate 不要求数量仍为 72。

### 8.4 KS13 退出门

- metrics 中 command 数不再硬编码；
- event owner Gate 能用一个故意错路由的临时 mutation 失败；
- command/event 实测仍为 66/72；
- invariant obligation matrix 可复算；
- 生产 source 无变化；
- 新建第三轮 baseline evidence，不覆盖第二轮历史文件。

## 9. KS14：局部真冗余删除

### 9.1 KS14-A：Resource / Shared / Generation

按顺序执行：

1. 删除 `resource/recovery-in-progress?` 和 `releasable?` 的重复条件；
2. `root-pin-counts` 调用 `generation/root-ids`，删除重复字段表；
3. 内联 `timeout-evidence`；
4. 删除 `progress/grammar-kind`；
5. 删除等同于 generation status 的局部 activation status；
6. `generation/domain-admitted?` 只构造一次 candidate allowed set；
7. 删除 Generation Release 单用途 completion wrapper 和重复 `:work/remaining`。

本提交不得改变 error type、event、reply、State 或 invariant keyword。

### 9.2 KS14-B：Main dispatch / evolve

1. 合并 Lease attach/detach 拒绝 selector；
2. `lease/acquire` 不再对随后必然拒绝的 caller token 执行 pin；
3. 合并三组 `run-command/evolve` event selector；
4. 在 inventory check 与 `case` default 中只保留一个顶层 unknown-event owner；
5. 删除 Process status evolve 的第二次 external-ref 写入；
6. Command completed 直接持久化已构造的完整 record；
7. 对 repeated `borrowers-of`/`releasable?` 查询建立一次局部 projection，避免成功路径仍构造错误 data。

所有现有 event batch 顺序必须完全相同。

### 9.3 KS14-C：布尔 predicate 与 leaf default

1. 将 R3-B01～B03 改为 predicate；
2. Broker delete/request 直接读取所需 current revision/borrower；
3. KS13 exact route Gate 已通过后，删除仅由顶层 closed world 支配的 leaf unknown defaults；
4. 不删除顶层 Kernel unknown command/event 错误。

### 9.4 KS14 退出门

- Family 净减至少 45 行；
- 非空行与字节数同步下降；
- command/event/invariant/state/API 计数不变，除非某个 leaf 内部错误 var 不计入合同；
- Resource borrower characterization、exact route Gate、完整 CI 全过；
- 不新增 namespace，不增加 public facade。

## 10. KS15：canonical projection 合并

KS15 每次只合并一个领域事实。不得同时修改 Process、Receipt、Recovery 和 Outbox 后再统一调试。

### 10.1 KS15-A：Process start provenance

1. 用 `start-provenance-value` 重建 expected provenance；
2. 用 canonical equality 替代 receipt/intent/provenance 的重复字段比较；
3. 单独保留不由 expected value 覆盖的事实：trusted receipt、Process 当前字段、effect owner、token payload
   内部 identity；
4. 合并 successful-start 和 external-receipt reverse closure 的公共 owner/provenance projection；
5. 保持 Process admission、Receipt admission 和 invariant 三个调用边界。

退出前必须覆盖 succeeded、possibly-applied、not-applied、missing token、wrong owner、wrong external-ref 和 duplicate
external identity。

### 10.2 KS15-B：Inspection subject

建立一个命名的 inspection subject/outcome projection，由：

- inspection plan admission；
- terminal Process absent evidence；
- orphan invariant；
- stopped Process terminal evidence

共同调用。Projection 只负责重建 subject，不负责决定各边界是否允许 terminal/live 状态。

### 10.3 KS15-C：Intent / Receipt / Lease closure

1. ordinary Intent 按 special/live/terminal 选择唯一 authority projection；
2. Receipt owner projection统一 owner type、entity、provenance、trusted receipt 等公共字段；
3. 保留 map→owner 与 entity→map 两个方向；
4. `physical-lease-conflicts` 只保留不能由 consume-once witness 推出的 external-ref 冲突；
5. 不在 schema 3 阶段删除任何持久化 map。

### 10.4 KS15-D：Generation Release / Outbox / Recovery

按净收益逐项执行，任一项若新增抽象多于删除代码则停止该项：

- Generation status→expected workflow/borrower projection；
- Outbox commit/compensation terminal result projection；
- Outbox borrower liveness projection；
- Recovery node/token/result key-set projection；
- Broker provider readiness projection。

### 10.5 KS15 退出门

- 本阶段 Family 净减至少 55 行；
- 每个 projection 有不少于两个真实调用边界；
- 不出现通用 workflow DSL、宏或动态 dispatch；
- admission/effect/invariant 调用次数 characterization 不下降；
- Process、Receipt、Lease、Recovery 定向 mutation Gate 全过；
- 完整 CI、clj-kondo、JAR、diff check 全过。

## 11. KS16：蕴含 invariant 与诊断收口

### 11.1 删除顺序

1. 删除被 activation exact closure 严格蕴含的 manifest-consistency；
2. live ordinary Intent 不再同时执行较弱 grant closure；
3. Process Receipt 两组 loop 使用条件并集，只保留一个公共 projection；
4. 评估 Process exact allowlist 与 workflow-control reject 的错误类型收口；
5. 评估 Recovery completed 专用错误和 leaf unknown diagnostics；
6. 只有 schema 3 Journal corpus 中不存在对应历史 event 时，才删除不可达 drain/revoke evolve arm。

### 11.2 诊断变化账本

每次删除必须记录：

| 字段 | 内容 |
|---|---|
| 删除的 invariant/error | keyword、error type 或 branch |
| 保留的更强条件 | 规范函数和位置 |
| implication/union 证明 | 简述及 Gate 名称 |
| validity 变化 | 必须为无 |
| diagnostics 变化 | keyword/数量/data |
| 外部依赖审计 | source、test、docs 搜索结果 |

### 11.3 KS16 退出门

- Family 总行数不高于 5550；
- 主 `kernel.clj` 不高于 1980；
- invariant keyword 的新数量由 runner 实算并解释；
- 所有被删除 invariant 的 mutation expectation 仍被至少一个保留条件拒绝；
- application-facing error type 无未经记录的变化；
- State schema 3、Journal format 2、command/event 66/72、Kernel public API 24 保持不变；
- G0–G3 全部通过并生成第三轮 content-addressed evidence。

## 12. KS17：可选 State schema 4

KS17 默认状态是“不执行”。只有 KS16 完成后仍认为持久化镜像是主要复杂度来源，并得到明确 schema 变更批准，
才进入本阶段。

### 12.1 字段分类账本

对 37 个 State slots 逐项标记：

| 分类 | 定义 | 默认处理 |
|---|---|---|
| Authoritative fact | command/effect 后唯一业务事实 | 保留 |
| Derived view/cache | 可由同一 State 无损重建 | 候选删除 |
| Uniqueness witness | consume-once、anti-replay、ABA | 保留或用等价 witness 替换 |
| Authority commitment | fence、subject、owner、Catalog 固定 | 保留 |
| Tombstone/history | replay/ABA/crash 证明 | 保留 |
| Dead slot | 无生产读写且无合同语义 | 候选删除 |

### 12.2 首要候选

优先证明 `:consumed-acquisition-receipts` 与 `:effect-receipt-owners` Lease 子集同构。若删除前者：

- admission 必须继续返回稳定的 consume-once 错误；
- process-owned Receipt 与 lease-owned Receipt 仍互斥；
- release、restart、checkpoint、compaction 后仍拒绝 Receipt 重用；
- effect owner closure 必须同时承担正向与反向唯一性；
- equivalence model、observable projection 与 tests 同步更新。

`:errors` 可随同一个已批准的 schema break 删除，但不能单独作为升级 schema 的理由。

### 12.3 暂缓候选

- Activation status：只有明确放弃独立 Activation lifecycle 合同后才能删除；
- `:recovery-tokens`：Supervisor 当前读取该 registry；必须证明从 trusted Receipts 重建时的 identity、冲突和顺序
  完全等价；
- Process `:task-ids`：它是 consume-once witness；只有接受扫描 durable history 的复杂度/性能后才能删除。

### 12.4 Schema 4 兼容要求

- checkpoint schema 从 3 明确升级为 4；
- Journal format 保持 2，除非另有独立计划；
- schema 3 checkpoint 完整但不兼容时无损拒绝，不隐式迁移；
- 新增 schema 3 anchor mismatch、future schema、truncated frame、compaction/restart Gates；
- fresh-JVM replay、state-root、equivalence、soak/chaos 全部重新生成；
- 一次提交不能同时混入普通 refactor、schema break 和无关文档修正。

### 12.5 KS17 go/no-go

只有全部满足才执行：

1. 每个删除字段有确定性重建或等价 witness 证明；
2. admission/effect/invariant 判定不依赖被删除的唯一事实；
3. 生产 source、equivalence model 和直接测试合计净减至少 50 行；
4. schema 4 compatibility matrix 和 Gates 已先于生产删除提交落地；
5. 用户明确批准持久化断点。

否则将 KS17 记录为 `not-executed`，schema 3 保持不变。

## 13. Gate 分级

### G0：每个提交

- fresh JVM require 所有受影响 namespace；
- 受影响定向 tests 全过；
- clj-kondo 0 errors、0 warnings；
- `git diff --check` 通过；
- 无意外 untracked source；
- 记录 main/family/nonblank/bytes/max-function delta；
- tests/assertions 下降必须有明确合同删除说明；
- 不修改无关用户工作树内容。

### G1：KS13

- command count 从实际 inventory 派生；
- exact event owner Gate 能捕获 wrong-leaf routing；
- command/event 仍为 66/72；
- invariant obligation matrix 和 baseline evidence 可复算；
- metrics runner 不含手填合同结果。

### G2：KS14–KS16

- Round 18、第一轮补充、第二轮和 KS12 focused Gates 全过；
- Resource borrower subset characterization 全过；
- Process/Receipt/Lease/Recovery mutation matrix 全过；
- public evolve、private API、terminal ordinary Intent authority 性能 Gate 全过；
- event owner 与 progress inventory exact Gate 全过；
- removed-invariant validity matrix 全过；
- command delivery reserve/effect/receipt/terminal trace 完全不变。

### G3：KS16 最终验收

- `clojure -T:build ci` 全部通过并成功构建 JAR；
- `unzip -t` 通过；
- clj-kondo 和 diff check 通过；
- soak 100：valid、quiescent，最终资源归零；
- chaos 100 seed `20260820`、`20260821`：valid、quiescent、manual 0，最终资源归零；
- content-addressed evidence 可从 clean checkout 复算；
- implementation status、proof obligations、refinement argument 与 metrics 同步。

### G4：仅 KS17

- schema 4 compatibility matrix 全过；
- schema 3/future checkpoint 无损拒绝；
- acquisition Receipt consume-once 在 release/restart/checkpoint/compaction 后仍成立；
- equivalence、fresh-JVM crash prefix、state-root、soak/chaos 重新生成；
- Journal format 若保持 2，必须有精确 Gate 证明未漂移。

建议命令：

```bash
clojure -M script/kernel_family_metrics.clj
clojure -T:build ci
unzip -t target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar
clj-kondo --lint src test reference-paper-model/src
git diff --check
clojure -M -m ca.jhuo.cordure.validation soak 100
clojure -M -m ca.jhuo.cordure.validation chaos 100 20260820
clojure -M -m ca.jhuo.cordure.validation chaos 100 20260821
```

## 14. 提交切分

第三轮不需要 pure-move 提交。建议提交组如下：

| 提交组 | 唯一主要理由 |
|---|---|
| KS13-A | 修复 command metrics 与 exact event owner Gate |
| KS13-B | 冻结 invariant obligation/mutation baseline 与 evidence |
| KS14-A | Resource/Shared/Generation 真冗余删除 |
| KS14-B | Main dispatch/evolve 重复删除 |
| KS14-C | 布尔 predicate、Broker overprojection 与 leaf default 收口 |
| KS15-A | Process start provenance canonical projection |
| KS15-B | Inspection subject projection |
| KS15-C | Intent/Receipt/Lease closure projection |
| KS15-D | Generation Release/Outbox/Recovery 小范围 projection |
| KS16-A | 严格蕴含 invariant 删除与诊断账本 |
| KS16-B | 完整验证、最终 evidence 和文档收口 |
| KS17-A | 可选 schema 4 Gates/compatibility matrix |
| KS17-B | 可选字段删除与等价模型更新 |

每个提交说明必须包含：

- 删除了哪个重复事实或被支配条件；
- 保留了哪些独立边界；
- source/main/family/nonblank/bytes/max-function delta；
- command/event/invariant/error/API/state/schema/journal 变化；
- 实际执行的 Gate、tests/assertions 与 evidence ID；
- 若 diagnostics 变化，列出旧/new keyword 或 error type。

## 15. 停止与回退条件

出现以下任一情况，停止当前 KS 并回到最近一个独立可验证提交：

1. command/event inventory 仍依赖硬编码计数；
2. event Gate 不能区分正确 leaf 与错误 leaf；
3. 删除 invariant 后至少一个原本 invalid 的 mutation 变成 valid；
4. admission、effect-time、invariant 任一调用边界消失；
5. helper 需要动态 registry、宏、超过五个行为参数或只服务一个普通调用点；
6. Family LOC 下降但非空行/字节数不降，说明主要是格式变化；
7. completed-but-undelivered Command borrower、Progress 或 cleanup 提前终止；
8. forged Receipt、delivery marker、Recovery token、Process external-ref 或 stale Broker revision 被接受；
9. timeout/Manual/unknown effect custody 回退；
10. KS13–KS16 意外改变 State root、schema、Journal format 或 checkpoint compatibility；
11. application-facing error type 未经记录发生变化；
12. 为达到预算删除诊断上下文、合并领域语义或把代码移出 family；
13. schema 4 未获明确批准，或净收益不足 50 行；
14. soak/chaos 不再 valid/quiescent，或最终资源/Manual 不归零。

回退使用独立提交的普通 `git revert` 或手工反向 patch，不使用会覆盖调用者工作树的 `git reset --hard`。

## 16. 执行记录模板

每个 KS 完成后在本文末尾追加：

```markdown
### KSx 执行记录

- 状态：pending / in-progress / complete / reverted / not-executed
- 基线提交：`<sha>`
- 完成提交：`<sha>`
- 删除的重复事实：
- 新增/复用的 canonical projection：
- 保留的独立边界：
- 行数：main `<before> -> <after>`；family `<before> -> <after>`
- 非空代码行：`<before> -> <after>`
- 字节数：`<before> -> <after>`
- 最大顶层函数：`<name> <before> -> <after>`
- 公共 API：`ns-publics <before> -> <after>`；public defn `<before> -> <after>`
- Command/Event/Invariant：`<before> -> <after>`
- State slots/schema/journal：`<before> -> <after>`
- diagnostics 变化：
- implication/mutation Gate：
- 定向 Gate：`<tests>/<assertions>`
- 完整 CI：`<tests>/<assertions>/<failures>/<errors>`
- JAR / clj-kondo / diff-check：
- soak：
- chaos seed `20260820`：
- chaos seed `20260821`：
- evidence ID：
- 遗留风险：
```

## 17. 最终完成定义

满足以下条件后，才可宣布第三轮强制阶段完成：

1. KS13–KS16 全部完成，或未执行候选均有明确安全/净收益依据；
2. 主 `kernel.clj` 不高于 1980 行，Kernel family 不高于 5550 行；
3. 非空代码行不高于 5485，字节数不高于 308500，最大函数不高于 391；
4. command/event 由 runner 实算并保持精确 66/72；
5. invariant 数量变化有逐项 implication/mutation 证明，不存在 validity 覆盖下降；
6. Kernel public allowlist 保持 24，公开 `defn` 不增加；
7. State schema 3、Journal format 2、State slots 37 在强制阶段不变；
8. admission、effect-time、invariant 三层边界没有减少；
9. G0–G3 全过，最终 evidence 从实际 runner 生成且可复算；
10. implementation status、proof obligations、refinement argument、代码、测试和 evidence 同步；
11. 所有新增 source/test/doc/evidence 已 tracked，工作树没有意外文件；
12. KS17 被明确记录为 complete 或 not-executed，不能保持含糊 pending 后宣布整轮完成。

本计划的完成仅表示实施者本地条件化关闭。真实 Adapter/Journal/Process/容器、跨进程 fencing、目标环境长期
chaos 与未参与实现者的独立 L5 仍是外部验收项。

仓库指令要求命中条件时调用 `$consult-expert`。当前环境没有可调用的对应 skill/tool，因此本计划没有把外部
专家意见计入证据；不得以本文替代独立复核。

## 18. 执行记录

### KS13 执行记录

- 状态：complete
- 基线提交：`5b28d26a463364eb85087b89ee91cf7d4e4ea588`
- 完成提交：`d93b4f0e775b8ba2f1dc692d847be1d51d76be07`、`41235589c736dc15cf79384541e7c1792e3c92c0`
- 结果：runner 从顶层 `case` form 推导 50 application / 16 trusted / 66 routed command；Event owner Gate
  从主/leaf `case` form 推导 72 项精确归属，反向漂移会失败；冻结 72-invariant baseline matrix。
- 行数：main `2032 -> 2032`；family `5678 -> 5678`。本阶段只建立测量与证明工具，不声明源码净删减。
- evidence：`kernel-simplification-round-3-baseline:sha256:2cfc591a9e931090872337cb8395adba64357e4b4de8e390761322810064473d`

### KS14 执行记录

- 状态：complete
- 基线提交：`41235589c736dc15cf79384541e7c1792e3c92c0`
- 完成提交：`c91a45f879c03b66640e86718aa29091c34632fe`、`9e6e59a6ac588cbeeb2d396b2ced1a72b8c68984`
- 删除的重复事实：resource borrower subset、root-pin rebuild、timeout/progress/status/generation wrapper、重复 Process/
  Command 写入、leaf unknown-event default、只作布尔判断的错误向量以及 broker overprojection。
- 新增/复用的 canonical projection：root ids、顶层 command/event closed world 与已有 owner projection。
- 行数：main `2032 -> 2022`；family `5678 -> 5632`；非空 `5610 -> 5567`；bytes `314868 -> 312401`。
- 完整 CI（阶段快照）：`306/2495/0/0`；JAR、`unzip -t`、clj-kondo、diff-check 通过。

### KS15 执行记录

- 状态：complete
- 基线提交：`9e6e59a6ac588cbeeb2d396b2ced1a72b8c68984`
- 完成提交：`5cc8524f65cdaedd3475db824c64def2a72107d6`、`912127f271d72b64af09cb78a5918c5ebb6f0175`
- 新增/复用的 canonical projection：Process start provenance/Receipt owner/inspection subject、Broker provider
  readiness、Generation Release status/workflow closure、Outbox terminal receipt/borrower、Recovery node/token/result sets。
- 行数：main `2022 -> 2022`；family `5632 -> 5594`；非空 `5567 -> 5531`；bytes `312401 -> 309654`。
- 保留的独立边界：admission、effect-time revalidation 与 invariant 仍分别调用规范投影。

### KS16 执行记录

- 状态：complete
- 基线提交：`912127f271d72b64af09cb78a5918c5ebb6f0175`
- 完成提交：`3c914126fb0b0a2d55d0094458d96b0603b1f4a9`
- implication 删除：`:generation/manifest-consistency` 由 exact activation closure 严格蕴含；ordinary live Intent 的
  weak grant closure 由 live authority 严格蕴含；acquisition consumption 最终由 discriminator-independent claim
  projection 统一驱动完整 provenance closure。Recovery completed special diagnostic 被通用 step-state 覆盖。
- diagnostics：外层公开 error type 不变；内部细节合并及被删除关键字逐项记录于
  `doc/evidence/kernel-simplification-round-3-diagnostics.edn`。
- 保留项：R3-D03 的 Process reverse loop 不继续合并，避免改变 multiplicity 且没有足够净行收益；D04 的
  Process public diagnostic 保留；D07 historical grammar arm 因 schema 3 corpus compatibility 尚未证明而保留。
- 最终指标：main `1979`；family `5546`；非空 `5483`；bytes `307629`；words `20937`；最大函数
  `decide-intent-lease` `387` 行；API `24/14`；Command/Event/Invariant `66/72/71`；State/schema/journal `37/3/2`。
- 原 implication Gate：`11/130/0/0`，report
  `gate-evidence:sha256:27c9c466894320f2a496022532df4bf6c819ebafaa764d1fbc85f22ccfd3d397`；route/API/progress
  `3/82/0/0`，report `gate-evidence:sha256:2f3a36cc2b13bebaf71f8d917c2f56c59033c4ab83eb77ad97b3b3e5d66eee59`。
- review mutation matrix：20 cases / 6 tests / 32 assertions / 0 failures / 0 errors。测试集合由 matrix 派生；每个
  case 在运行时回报 test-var/expected/actual 并要求一一对应；缺失 gate、声明或实际非 0/0 均 fail closed。report
  `gate-evidence:sha256:49e7b649c718b6175696c10927091b5eba7dd7340d2c33806f4c9488a93a8a01`。
- G3：`317 tests / 2542 assertions / 0 failures / 0 errors`；JAR、`unzip -t`、clj-kondo `0/0`、diff-check 通过。
- soak 100 与 chaos 100 seeds `20260820`、`20260821` 均 valid/quiescent，Manual 与最终资源集合归零。

### KS17 执行记录

- 状态：not-executed
- 决策快照：`3c914126fb0b0a2d55d0094458d96b0603b1f4a9`
- 原因：未收到 State schema 4 的显式批准；KS13–KS16 已达到全部硬预算，且没有建立净省至少 50 行并值得
  引入 checkpoint/migration 兼容断点的证据。State slots/schema/journal 保持 `37/3/2`。

### 第三轮最终账本

- 本地状态：KS13–KS16 complete；KS17 not-executed；合同/validity change 均为 none。
- 相对基线：main `-53`、family `-132`、非空 `-127`、bytes `-7239`、words `-415`、最大函数 `-4`。
- 全部硬预算通过；未宣称 stretch target，也未把格式压缩或 family 外迁计作收益。
- 最终证据：`doc/evidence/kernel-simplification-round-3-final.edn`，review closure content ID
  `kernel-simplification-round-3-final:sha256:98f14b9540ddccfc0f20f5e8f99f9f7b51ca44c99ebae5c41c4e2d2fba1d5299`。
- 目标环境 L3、真实 Adapter/Journal/Process/容器、跨进程 fencing、长期目标 chaos 与未参与实现者 L5 仍 pending；
  当前环境没有 `$consult-expert` skill/tool，本地自检不替代独立签署。

### Review corrections（2026-08-21–22）

- 修复提交：`adeaf1fa0ac86b82afb2218ac6316a4cf60e6df7`、
  `eeb17669dcc9fe9db0101dc6b71989c5d6036422`、
  `db878562c6c742fd45459d73a2e987fd940536e7`。
- Process table key 对所有状态独立闭合；有 provenance 时，记录的 adapter/domain/fence/external-ref 与 canonical core
  同时闭合，并继续接受正确重新寻址的 schema-3 扩展字段；inspection payload 同样只比较规范 core subject。
- acquisition claim 由 consumed map、effect owner 与现有 physical provenance 的并集驱动；即使 Lease 清空
  physical discriminator，仍执行完整 Receipt/Intent/provenance/token/owner/record closure。Lease table key 与 fence
  均闭合；只有 `:release-succeeded/:released/:revoked` 可按生命周期合同清空 external-ref。acquisition provenance
  恢复 exact equality，正确重新寻址的扩展字段仍按原合同拒绝。
- 通用 table-key closure 明确只作用于 Process/Lease；Generation、Activation、Grant、Intent、Receipt、Outbox
  不因该 projection 改变 validity，并由 Activation substitution 及六表 scope Gate 固化。
- root pin 恢复重复 root role 的计数语义。
- `:lease/acquire` malformed caller token 恢复原 `:recovery/runtime-artifact-ambiguous` 公开错误顺序。
- 原 characterization 中的机械 namespace 标注已更名为 source owner inventory，并明确
  `:mutation-matrix? false`；真实 matrix 位于
  `doc/evidence/kernel-simplification-round-3-mutations.edn`。runner 从 matrix 派生测试集合，要求 gate 声明和实际结果
  均为 0/0，并逐 case 校验运行时 test-var/expected/actual；缺失、重复、未执行或结果不符都会失败。
