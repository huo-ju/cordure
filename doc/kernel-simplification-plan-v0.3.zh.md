# Kernel 代码简化执行计划 v0.3

- 状态：KS0–KS5、KS7 已完成；KS6 经评估不执行
- 制定日期：2026-08-20
- 适用合同：`:cordure/equivalence-v0.3`
- 基线代码：`22f5641e9675` 之后的当前本地工作树
- 范围：`src/ca/jhuo/cordure/kernel.clj` 与 `src/ca/jhuo/cordure/kernel/` 代码族

上游文档：

- [实施状态 v0.3](implementation-status-v0.3.zh.md)
- [证明义务 v0.3](proof-obligations-v0.3.zh.md)
- [Refinement argument v0.3](refinement-argument-v0.3.zh.md)
- [第十八轮复核报告](code-review-follow-up-v0.3-round-18.zh.md)
- [Code Review 修复任务](code-review-remediation-tasks-v0.3.zh.md)

## 1. 目的与当前判断

本计划的目标不是单纯缩短 `kernel.clj`，而是在不削弱 exact grammar、authority、持久化、
崩溃恢复和 invariant 的前提下，降低 Kernel 的总代码量、重复事实数量、跨文件跳转成本和公开
API 面积。

当前主文件已经从基线 `HEAD` 的 6134 行降为 5508 行，但同时新增：

| 文件 | 当前行数 | Git 状态 |
|---|---:|---|
| `src/ca/jhuo/cordure/kernel.clj` | 5508 | modified |
| `src/ca/jhuo/cordure/kernel/outbox.clj` | 403 | untracked |
| `src/ca/jhuo/cordure/kernel/recovery.clj` | 209 | untracked |
| Kernel 代码族合计 | 6120 | — |

因此，相对原 6134 行，当前实际净减少只有 14 行。Outbox/Recovery 拆分已经带来局部可读性，
但尚未形成显著的总量简化；Recovery 还处于 admission/authority 留在主文件、evolve/invariant
位于子模块的水平切分状态。

当前复杂度主要来自状态空间宽度，而不是空行、注释或单个 handler 的异常膨胀：

- 37 个顶层 Kernel State 槽位；
- `decide` 处理 66 个 command keyword，包括可信内部 command；
- `evolve-one` 处理 72 个 event keyword；
- `invariant-errors` 包含约 70 组独立检查；
- 5508 行中只有 249 个空行和 17 个纯注释行。

本计划据此区分两类收益：

1. **结构收益**：代码从主文件迁移到垂直领域模块，降低单文件认知负担；
2. **净简化收益**：Kernel 代码族总行数、重复事实、持久化镜像或公开 API 实际减少。

移动代码只能计入结构收益，不能计入净简化收益。

## 2. 当前代码账本

### 2.1 按处理阶段

| 层次 | 行数 | 占比 |
|---|---:|---:|
| 辅助函数、派生查询、协议基础与文件框架 | 2031 | 36.9% |
| Command admission：`decide` | 1701 | 30.9% |
| Event evolution：`evolve-one` | 972 | 17.6% |
| State validation：`invariant-errors` | 804 | 14.6% |
| 合计 | 5508 | 100% |

### 2.2 按功能域

跨域 helper 归入其主要责任域。表中是完整物理行跨度，合计严格等于主文件 5508 行。

| 功能域 | 辅助/基础 | Decide | Evolve | Invariant | 主文件合计 |
|---|---:|---:|---:|---:|---:|
| Generation release | 57 | 409 | 217 | 67 | 750 |
| Process / Inspection | 407 | 56 | 77 | 191 | 731 |
| Recovery | 473 | 15 | 4 | 43 | 535 |
| Lease / Resource | 76 | 249 | 84 | 113 | 522 |
| Intent / Grant | 181 | 184 | 39 | 47 | 451 |
| Command / Result delivery | 127 | 111 | 75 | 68 | 381 |
| Generation lifecycle | 70 | 113 | 114 | 69 | 366 |
| Broker | 47 | 165 | 56 | 62 | 330 |
| Kernel / Workflow 基础 | 259 | 7 | 14 | 8 | 288 |
| Progress / Timeout | 26 | 58 | 165 | 0 | 249 |
| Program / Build / Catalog | 111 | 69 | 16 | 47 | 243 |
| Receipt / Effect | 185 | 3 | 23 | 31 | 242 |
| Run / Stream | 0 | 118 | 50 | 26 | 194 |
| Transition | 0 | 81 | 19 | 10 | 110 |
| Audit / Refinement | 0 | 30 | 6 | 18 | 54 |
| Checkpoint | 4 | 28 | 8 | 0 | 40 |
| Outbox 主文件转发 | 8 | 5 | 5 | 4 | 22 |
| 合计 | 2031 | 1701 | 972 | 804 | 5508 |

计入子模块后，Recovery 实际为 744 行，Outbox 实际为 425 行。Generation release、Recovery、
Process/Inspection 和 Lease/Resource 是首要简化对象。

### 2.3 防御性代码口径

不得用“防御代码太多”作为删除安全检查的理由。当前可使用两个口径：

- 狭义防御：`invariant-errors` 804 行，占主文件 14.6%；
- 广义防御：加上 authority/admission/closure helper 与 `decide` 中的直接 guard，机械可确认
  下界约 1766 行，占 32.1%。

正确的简化方式是让 admission、effect-time revalidation 和 invariant 继续存在，但共同调用一个
纯 `*-errors` 或 exact-subject 投影；不能把三次边界检查缩成只检查一次。

## 3. 成功标准与目标预算

### 3.1 必须同时满足的目标

| 指标 | 当前值 | KS5 目标 | 可选 KS6 后目标 |
|---|---:|---:|---:|
| 主 `kernel.clj` | 5508 | 不高于 4000 | 不高于 3800 |
| Kernel 代码族总行数 | 6120 | 不高于 5800 | 建议不高于 5500 |
| 主文件公开 `defn` | 36 | 不高于 22 | 不高于 20 |
| Command/Event 类型覆盖 | 66 / 72 | 不减少 | 不减少，除非合同显式删除 |
| Invariant 语义检查 | 约 70 组 | 不减少 | 只允许合并表达，不允许降低覆盖 |
| Checkpoint State schema | 3 | 保持 3 | 只有 KS6 可决定是否提升 |

总行数目标是预算而非删码配额。若为保持独立安全语义必须超过预算，应保留代码并记录原因，
不得通过删除 Gate、合并错误类型、隐藏分支或把实现搬到测试/宏生成中达标。

### 3.2 每批必须记录的四个数字

每个任务完成后记录：

1. 主 `kernel.clj` 行数变化；
2. `src/ca/jhuo/cordure/kernel*.clj` 代码族总行数变化；
3. 新增模块框架/依赖注入开销；
4. 实际删除或合并的重复事实数量。

建议使用：

```bash
wc -l src/ca/jhuo/cordure/kernel.clj \
  src/ca/jhuo/cordure/kernel/*.clj
git diff --numstat -- src/ca/jhuo/cordure/kernel.clj \
  src/ca/jhuo/cordure/kernel
```

## 4. 不可破坏的合同

KS0–KS5 默认都是 schema 3 内的行为保持重构。以下合同必须保持：

1. Process register 继续使用 exact public grammar，Kernel-owned provenance、workflow、task 和 lifecycle
   字段不得重新开放。
2. ordinary Intent 的 terminal 快路径继续避免无意义 authority 扫描；live Intent 仍在 effect 前重验
   Generation、Activation、Grant、Fence、domain、operation 和 borrower。
3. Command result delivery 继续保持 durable
   `reserve -> application effect -> effect receipt -> terminal`，公开 marker 不得获得可信能力。
4. completed-but-undelivered Command 继续计入 borrower、Progress、timeout、cleanup 和 quiescence。
5. Recovery 在 plan、reserve、effect 三处继续重验 parent lifecycle、完整 subject 与 current Fence。
6. Process absent inspection 继续绑定唯一 Process、source Receipt、external-ref、Intent/operation、
   Generation/Activation/Fence 和当前 authority。
7. Generation release 的 physical/shared/virtual obligation、有限 retry、Manual custody 和 crash replay
   语义保持不变。
8. Journal format version 2 与 checkpoint State schema 3 的兼容矩阵保持不变；完整但不兼容的历史只能
   无损拒绝，不能截断或隐式升级。
9. Catalog handler/version 继续从可信、已认证的 Catalog Runtime Artifact 派生。
10. 公开 `evolve` 继续清除所有旧派生字段；`evolve-one`、`evolve-batch` 保持私有。
11. command/event closed-world dispatch 保持显式且可审计，不引入由持久化数据选择任意函数的动态注册表。
12. 所有非法 command 继续在 Journal append 和外部 effect 前拒绝。

## 5. 统一实施规则

1. **先建立特征测试，再改表达。** 行为重构必须先覆盖成功、拒绝、duplicate、Manual、crash/replay
   五类路径；纯移动至少要有 replay/state-root 等价 Gate。
2. **共享事实，不共享边界。** admission、effect-time 和 invariant 可调用相同纯谓词，但三处调用都保留。
3. **按领域垂直切分。** 一个模块尽量同时拥有 command、event、evolution、领域 invariant 和领域 helper；
   不再按“所有 evolve”或“所有 invariant”水平拆分。
4. **移动与简化分提交。** 大模块先做纯移动提交，再做去重提交，便于 `git diff --color-moved` 审查。
5. **先保留双写，再删除镜像。** KS1–KS5 可以统一读写 helper，但不能删除持久化字段；字段删除只在
   KS6 完成 authority/derived ledger 后进行。
6. **不建立通用状态机解释器。** 只对真正同构的投影、状态传播和错误收集做表驱动；涉及 effect、
   Manual、retry 或 authority 的分支继续使用显式 handler。
7. **保持错误可诊断。** 不把不同安全失败统一成无上下文的 `:kernel/invalid`。
8. **每个提交只有一个主要理由。** 不把模块移动、schema 变化、行为修复和文档数字更新混入同一提交。

## 6. 任务总览

| ID | 任务 | 类型 | 主要收益 | 依赖 |
|---|---|---|---|---|
| KS0 | 冻结可复算基线并提交当前拆分 | 基线 | 防止漏文件和错误计数 | 无 |
| KS1 | 收口共享叶子函数、机械重复与公开 API | 低风险重构 | 净减 80–150 行 | KS0 |
| KS2-A | 统一 Generation release obligation 判定 | 中风险语义去重 | 净减 60–120 行 | KS1 |
| KS2-B | 统一 Recovery parent/current authority | 中风险语义去重 | 净减 80–130 行 | KS1 |
| KS2-C | 统一 Receipt/Process/Inspection exact subject | 中风险语义去重 | 净减 100–180 行 | KS1 |
| KS3-A | 完成 Recovery 垂直模块 | 模块化 | 主文件减少约 500 行 | KS2-B、KS2-C |
| KS3-B | 提取 Generation release 垂直模块 | 模块化 | 主文件减少约 700 行 | KS2-A |
| KS3-C | 提取 Process/Inspection 垂直模块 | 模块化 | 主文件减少约 650 行 | KS2-C |
| KS4 | 收口 Progress kind 与 lifecycle 机械传播 | 低/中风险重构 | 净减 80–150 行 | KS2、KS3 |
| KS5 | 领域 invariant 聚合与公开 API 封口 | 结构+净简化 | 净减 50–100 行 | KS3、KS4 |
| KS6 | 评估并删除持久化镜像，必要时 schema 4 | 可选模型变化 | 净减 150–400 行 | KS5 |
| KS7 | 全量证据、账本和状态文档回填 | 验收 | 固化结果 | KS5 或 KS6 |

推荐顺序：

```text
KS0 -> KS1 -> KS2-A -> KS3-B --+
           |                    |
           +-> KS2-B -> KS3-A --+-> KS4 -> KS5 -> [KS6] -> KS7
           |                    |
           +-> KS2-C -> KS3-C --+
```

KS2-A/B/C 可以分别提交，但同一时间只保持一个未完成的语义重构，避免失败时无法定位责任域。

## 7. 详细实施任务

### KS0：冻结基线与提交卫生

#### 工作项

1. 将 `kernel/outbox.clj` 和 `kernel/recovery.clj` 加入 Git；禁止用只包含 tracked 文件的提交方式
   遗漏这两个已被主 namespace require 的模块。
2. 提交当前 schema 3、派生索引删除、eager authority 修复、私有 evolve API、Outbox/Recovery 转发
   合并及对应测试和文档。
3. 记录提交 SHA、主文件行数、Kernel 代码族行数、公开 var 数、command/event/invariant 数。
4. 保存当前全量 CI、Round 18 Gate、soak/chaos evidence ID，作为简化前基线。
5. 确认工作树没有与简化无关的未跟踪文件。

#### 退出门

- Kernel 子模块均已跟踪且 JAR 包含对应 namespace；
- `clojure -T:build ci`、JAR `unzip -t`、clj-kondo、`git diff --check` 全部通过；
- schema 3 checkpoint compatibility Gate 仍通过；
- 基线明确记录为主文件 5508 行、Kernel 代码族 6120 行，或记录执行 KS0 时发现的实际差异。

### KS1：共享叶子函数与机械重复

#### 工作项

1. 建立不依赖顶层 `ca.jhuo.cordure.kernel` 的叶子 namespace，例如
   `ca.jhuo.cordure.kernel.shared`。只容纳：
   - `fail`、`require-entity`、`event`、`result`；
   - `borrower-id`；
   - trusted workflow grammar、workflow fields、禁止调用者控制 workflow 的检查；
   - exact field projection、timeout evidence 等无领域状态转换的纯 helper。
2. 删除 Outbox、Recovery 与主文件之间重复的基础 helper 和 `outbox-dependencies` service-locator
   式传参；领域模块只能依赖叶子 namespace，不能反向依赖顶层 Kernel。
3. 将完全相同的 `generation-statuses`/`activation-statuses` 来源统一，但保留两个语义名称；不得在本阶段
   删除 Activation status。
4. 提取 `set-generation-lifecycle` 一类私有 helper，收口当前约 14 处 Generation/Activation 状态传播。
   helper 必须支持 Generation status 与 Activation status 在 timeout cancel 等路径中不同。
5. 提取重复的 timeout evidence 投影和 Process task command 公共 admission 前缀。
6. 将反复出现的 authority key vector/set 变成有名称、版本明确的常量；不同 subject 类型不得为了
   减行而误用同一个 key set。
7. 审计 36 个公开 `defn`。静态无 Kernel 外生产调用者的函数默认私有化，测试通过公开入口或显式
   test helper 验证，不以测试直接调用作为公开 API 的理由。

#### 禁止事项

- 不改变 command/event 数据形状；
- 不改变 State 字段；
- 不改变错误类型；
- 不引入宏生成大段不可见 handler；
- 不把安全检查从多个边界删成一次检查。

#### 退出门

- 主文件和子模块不再各自定义 `fail`、`require-entity`、`event`、`result`、`borrower-id`；
- namespace 依赖图无环；
- 相同输入的 `decide` event batch、reply、`evolve` state-root 与基线一致；
- Kernel 代码族净减少至少 80 行；若未达到，记录新增抽象成本并决定是否保留该抽象。

### KS2-A：Generation release 单一完成判定

#### 当前重叠

- `:generation/release-finalize` 依据 Lease `:state` 判断 unfinished；
- `:generation/release-resolve` 依据 workflow obligation `:status` 判断 unfinished；
- `:lease/release-result` 同时更新 Lease 与 obligation；
- Intent status、Receipt 与 release obligation 共同表达相邻事实。

#### 工作项

1. 先新增手工构造 Gate：Lease state 与 obligation status 不一致时，`valid-state?` 必须报告精确错误。
2. 定义纯 `release-obligation-errors` 与 `release-obligation-complete?`：
   - 验证 physical/shared/virtual mode；
   - 验证 Lease、Intent、Receipt、recovery token 和 workflow attribution；
   - 对“不存在”“已确认 absent”“成功 Receipt”“Manual/blocked”分别返回明确结果；
   - 不把 unknown external state 当作 completed。
3. finalize、resolve、retry coverage、special Intent authority 和 invariant 共用该谓词。
4. KS2-A 只统一读取和验证，继续由现有 event 原子更新双份状态；是否删除镜像字段留到 KS6。
5. 添加 crash/replay Gate，覆盖 release result event batch 中间不能被 checkpoint 观察到不一致状态。

#### 退出门

- finalize 与 resolve 对 unfinished 集合的定义来自同一函数；
- 伪造 Lease/obligation/Intent 任一侧均被 invariant 拒绝；
- generation release、retry、Manual confirm、abandon、timeout、fresh-JVM crash Gate 全部通过。

### KS2-B：Recovery parent authority 单一事实

#### 当前重叠

`assert-recovery-current-authority!` 与 `assert-recovery-parent-admission!` 都分别实现
Transition、Process、late Command 三种 parent；Recovery invariant 还有相邻闭包表达。

#### 工作项

1. 建立纯函数：

   ```clojure
   (recovery-parent-errors state recovery
                           {:phase :admission|:reserve|:effect|:invariant
                            :token/id token-id
                            :admission admission})
   ```

2. phase 只能决定额外要求，不能让后期检查弱于创建时已固定的 subject commitment。
3. 现有 assert helper 改成薄 wrapper；plan、reserve、effect 和 invariant 都调用纯函数。
4. 将 cleanup Fence、Process token subject、Transition candidate、late Command Intent/Run 关系保留为
   命名子谓词，避免一个巨型布尔表达式。
5. 每个 parent type 添加逐字段 mutation Gate；任意 Generation、Activation、Lease、Intent、Receipt、
   Fence、external-ref 或 lifecycle 不一致都必须在对应边界拒绝。

#### 退出门

- 三种 parent 的共同 attribution 只表达一次；
- admission/reserve/effect/invariant 四个边界仍全部存在；
- forged token/parent/current-authority Gate、late cleanup 和 fresh-JVM Recovery Gate 全部通过。

### KS2-C：Exact effect subject 与 provenance 投影

#### 当前重叠

Receipt、ordinary Intent、special Intent、Process start、Process absent inspection、Lease acquisition 和
Recovery token 多次逐字段比较相同或相邻的 subject。

#### 工作项

1. 为不同合同定义独立、版本化的 exact projection，例如：
   - Intent current-authority subject；
   - execute Receipt subject v2；
   - Process start effect subject；
   - inspection source/target subject；
   - Recovery token subject。
2. 使用完整 map equality 或 content ID 比较，替换重复的逐字段 `not=`；字段集必须 exact，不能用
   容忍额外字段的松散 `select-keys` 代替 grammar 检查。
3. 建立纯 `*-errors`，让 admission、Dispatcher effect-time 和 invariant 共享投影。
4. 保留各边界独有的 lifecycle、trusted ingress、duplicate claim 和 terminal policy 检查。
5. 为每个 projection 建立“一次只改一个字段”的 mutation Gate，确保抽取过程中没有漏字段。

#### 退出门

- Process/Inspection/Receipt/Recovery 不再各自手写同一组基础 attribution；
- terminal ordinary Intent 的零 authority 调用性能 Gate 保持通过；
- full-subject/current-authority、Receipt claim 唯一性和 Catalog runtime pinning Gate 全部通过。

### KS3：垂直领域模块化

#### 统一模块合同

领域模块可以提供：

```clojure
(def command-types #{...})
(def event-types #{...})
(defn decide [state command] ...)
(defn evolve [state event] ...)
(defn invariant-errors [state] ...)
```

顶层 Kernel 继续拥有 closed-world dispatch，并在测试中验证：

- 各领域 `command-types`、`event-types` 两两不相交；
- 它们与顶层显式类型集合完全相等；
- unknown command/event 仍以明确错误拒绝；
- 持久化数据不能指定任意 Clojure Var 作为 handler。

不要通过每次调用传递大型 dependency map。跨域共享只能依赖 KS1 的叶子 namespace 或明确的纯
subject/policy namespace。

#### KS3-A：Recovery

1. 先做纯移动提交，把 Recovery admission、token/provenance、parent authority、reserve/result/manual、
   evolve 和领域 invariant 放入同一模块。
2. Process/Transition/Command 拥有的跨域 invariant 留在其 owner 模块；Recovery 模块只拥有 Recovery
   自身状态闭包。
3. 第二个提交再删除移动后暴露的重复投影和 wrapper。

预期：主文件减少约 500 行；代码族总量不得因模块框架增加超过 30 行。

#### KS3-B：Generation release

1. 将 release plan/block/finalize/resolve、obligation builder、release Intent、release evolution、retry/Manual
   和领域 invariant 迁入 `kernel/generation-release`。
2. Generation 普通 stage/ready/activate/retain/drain/revoke 可以继续留在 Generation lifecycle owner；模块
   通过明确事件与其交互。
3. 保持 release event batch 顺序和内容完全不变。

预期：主文件减少约 700 行；代码族总量不得因模块框架增加超过 40 行。

#### KS3-C：Process / Inspection

1. 将 Process register/status/task、effect owner、start provenance、absent inspection 和相应 invariant
   迁入同一模块。
2. Receipt 通用 admission 仍属于 Receipt owner；Process-specific Receipt policy 通过纯 predicate 被调用，
   不复制整个 Receipt handler。
3. Recovery plan 由 Recovery module 拥有，Process status command 只能调用明确的 Recovery plan API，
   不重新内嵌 Recovery 规则。

预期：主文件减少约 650 行；代码族总量不得因模块框架增加超过 40 行。

#### KS3 退出门

- 主文件仅保留顶层 dispatch、真正跨域 orchestration、State root、全局 validation 和公共 facade；
- 任一领域 command/event/invariant 不再分散在三个以上文件；
- 主文件不高于 4200 行；完成 KS3-C 后建议不高于 3800 行；
- Kernel 代码族行数不得把纯移动误报为净减少。

### KS4：Progress 与简单 lifecycle 收口

#### 工作项

1. 建立私有 `progress-kind-spec`，统一每个 kind 的：
   - State table/path；
   - pending predicate；
   - deadline/timeout-policy 读取；
   - 默认 terminal status；
   - borrower 终结策略。
2. 特殊行为继续由显式 handler 实现，包括 completed-undelivered Command、physical Process、
   Generation release、Outbox external effect、broker request 和 Manual custody。
3. `progress/pending-obligations`、timeout admission 和 timeout evolution 必须从同一支持 kind 集合派生或
   由 Gate 证明集合相等。
4. 对 Run/Stream 等真正同构的简单 terminal evolution 提取 helper；不把 Process、Recovery、Outbox
   强行塞入通用状态机。
5. 对 on-demand borrower/progress 查询建立一次性 ephemeral view，避免在同一次 invariant/progress
   计算中反复全表扫描；禁止重新持久化 `:borrow-index`。

#### 退出门

- 支持的 Progress kind 只维护一份；
- 1000 个 terminal Intent authority 调用仍为 0；
- completed-undelivered Command 仍是 pending obligation；
- timeout/revoke/cancel/manual、quiescence、soak/chaos 最终资源归零保持通过。

### KS5：Invariant 聚合与公共 API 封口

#### 工作项

1. 将领域 invariant 放入对应领域模块，顶层只聚合：
   - 全局 canonical EDN；
   - active pointer/single-active；
   - 真正跨域的 closure；
   - 各模块的 `invariant-errors`。
2. 对 enum status、ID/key fixed point、简单 parent attribution 等完全同构检查使用小型数据表；复杂
   authority 和 Manual invariant 保持显式。
3. 复用 KS2 的纯 `*-errors`，禁止 admission 与 invariant 再次手写相同字段比较。
4. 建立公共 API allowlist Gate。默认公开面只包括 Coordinator/Dispatcher/Progress/Inspector 等生产调用
   必需的 facade；纯内部 query、content helper 和领域 policy 私有化或放入 internal namespace。
5. 检查测试是否因直接调用内部 helper 而固定实现。应优先通过公开 command、effect boundary、replay 和
   invariant 观察行为；只有纯 policy 单元测试可以直接测试领域内部函数。

#### 退出门

- invariant 语义覆盖不低于基线约 70 组；
- 主文件公开 `defn` 不高于 22；
- 主 `invariant-errors` 成为可快速审计的聚合层；
- Kernel 代码族总量不高于 5800 行，或对超出预算逐项给出不可合并理由。

### KS6：持久化字段账本与可选 schema 4

KS6 不是 KS1–KS5 的默认组成部分。只有当净复杂度仍主要来自持久化镜像，而且收益足以承担新的
兼容性断点时才执行。

#### 先建立字段分类

对 37 个 State 槽位逐项标记：

| 分类 | 定义 | 处理原则 |
|---|---|---|
| Authoritative fact | command/effect 后唯一业务事实 | 保留 |
| Derived view/cache | 可从其他事实无损重建，不提供唯一性或安全证明 | 删除或按需计算 |
| Uniqueness witness | 防止 Receipt、external-ref、revision 等被重复消费 | 不能按普通 cache 删除 |
| Authority commitment | 固定 Fence、Catalog、subject 或 owner | 保留，除非有等价 commitment |
| Tombstone/history | 防止重放、ABA 或丢失 CAS predecessor | 保留或证明替代结构 |

优先评估但不得预设删除：

- Generation status 与 Activation status 是否永远同步，还是 Activation 未来允许独立生命周期；
- Generation release obligation status 与 Lease/Intent/Receipt 的关系；
- `:trusted-receipt-ids` 是否可安全并入 immutable Receipt，而不是简单移除；
- `:recovery-tokens` 是否是查询视图还是认证 commitment；
- `:effect-receipt-owners`、`:consumed-acquisition-receipts` 是否承担唯一消费证明；
- Broker revision head/history 是否承担 CAS、ABA 和 route tombstone 语义；
- `:borrowers` 是当前 authority/liveness 事实，不得按已删除的派生 index 对待。

#### 删除字段的证明要求

一个字段只有同时满足以下条件才可删除：

1. 对所有可达 State 存在确定性重建函数；
2. 重建不依赖 Adapter、时间、进程内 registry 或 host object；
3. 删除后所有 command admission 和 effect-time authority 判定不变；
4. 删除后仍能证明 uniqueness、anti-replay、ABA 和 crash custody；
5. replay/state-root/checkpoint 变化已被明确归类为 schema 变化；
6. 建立旧 schema 无损拒绝或显式离线迁移方案；不得伪装成透明兼容。

#### schema 4 退出门

- 一次只做一个明确的持久化兼容断点；
- 更新完整 checkpoint 兼容矩阵和 anchor Gate；
- legacy/future checkpoint 与 Journal 历史继续无损拒绝；
- fresh-JVM checkpoint、compaction、crash prefix、soak/chaos 全部重新生成证据；
- 删除字段后的 Kernel 代码族建议不高于 5500 行，否则重新评估 schema break 是否值得。

### KS7：最终证据与文档回填

1. 更新 `implementation-status-v0.3.zh.md`，分别报告结构收益和净简化收益。
2. 更新 `refinement-argument-v0.3.zh.md` 中涉及 State authority、Recovery、release 和 Progress 的函数位置。
3. 若 command/event/schema 合同未变，明确记录“behavior-preserving refactor”；若有变化，更新证明义务和
   compatibility matrix。
4. 生成最终 LOC/API/State-slot/command/event/invariant 账本和 content-addressed Gate evidence。
5. 原复核历史和 FAILED 判定保留，不把实施者自检写成独立复核。

## 8. Gate 分级

### G0：每个提交

- 目标 namespace 可在 fresh JVM 中 require；
- 相关定向单元测试通过；
- `clj-kondo --lint src test reference-paper-model/src`：0 error、0 warning；
- `git diff --check` 通过；
- 无意外 untracked source 文件；
- 记录主文件和 Kernel 代码族行数。

### G1：每个 KS 阶段

- `clojure -T:build ci` 全部通过并成功构建 JAR；
- `unzip -t` 通过；
- 所有 fresh-JVM crash/replay 测试通过；
- 当前完整 Journal/checkpoint corpus replay 后 `state-root` 与该阶段预期一致；
- 测试数量和 assertions 不得无解释下降。

### G2：KS2、KS4、KS5

- Round 18 的 14 个 Gate 重新执行并生成 content-addressed evidence；
- schema 2 anchor 无损拒绝与 schema 3 compatibility Gate 通过；
- terminal Intent authority 性能 Gate 通过；
- public `evolve` invariant/私有 API Gate 通过；
- release、Recovery、Process、Command delivery、Progress 的逐字段 mutation Gate 通过。

### G3：KS3 完成、KS6 完成和最终验收

- soak 100：`valid=true`、`quiescent=true`，最终 obligation/pending/manual/outbox/borrower/process 归零；
- chaos 100 使用固定 seed：`valid=true`、`quiescent=true`、`manual=0`，最终资源归零；
- 若 KS6 修改 schema，额外运行完整 checkpoint/fresh-JVM/compaction crash matrix；
- 最终计划目标若用于发布或证据升级，仍需目标环境 L3 与未参与实现者 L5，实施者本地 Gate 不能替代。

## 9. 提交切分建议

推荐一个任务至少按以下方式拆分：

```text
commit A: characterization/equivalence Gates
commit B: pure move or shared predicate introduction
commit C: callers switched to shared predicate; old code deleted
commit D: phase evidence and documentation update
```

Generation release、Recovery、Process 等大型模块不得在同一提交中同时“移动 + 改行为”。若纯移动提交
导致 JAR、namespace 或 replay 变化，应先修正移动，不得继续做后续简化。

提交说明必须包含：

- 本提交合并了哪一个重复事实；
- 哪些边界仍分别调用该事实；
- main LOC delta 与 family LOC delta；
- 是否改变 State、command、event、error 或 schema；
- 执行了哪些 Gate。

## 10. 停止与回退条件

出现以下任一情况，应停止当前任务并回到最近的独立提交：

1. 标称 pure refactor 改变 event batch、reply、state-root 或 Journal offset；
2. admission、effect-time、invariant 任一边界被意外删除；
3. assertion 数下降但没有删除合同的明确决策；
4. terminal Intent authority 性能 Gate 回退；
5. completed-undelivered Command 不再阻止 quiescence 或 borrower 被提前释放；
6. release/Recovery 的 unknown effect 被自动当成成功，而不是 retry/Manual；
7. namespace 出现循环依赖，或为避开循环而引入大型 dependency map/service locator；
8. 纯模块移动令 Kernel 代码族增加超过该任务预算且没有后续净删除依据；
9. KS1–KS5 意外要求 schema 变化；
10. 完整但不兼容的 Journal/checkpoint 被修改、截断或隐式接受。

## 11. 执行记录模板

每个任务完成后在本文或独立 evidence 文档追加：

```markdown
### KSx 执行记录

- 状态：pending / in-progress / complete / reverted
- 提交：`<sha>`
- 行数：main `<before> -> <after>`；family `<before> -> <after>`
- 公共 API：`<before> -> <after>`
- 合并的重复事实：
- 保留的独立边界：
- State/command/event/schema 变化：无 / 说明
- 定向 Gate：
- 完整 CI：
- soak/chaos：
- evidence ID：
- 遗留风险：
```

## 12. 最终退出条件

KS5 完成即可关闭“不改变持久化模型的 Kernel 简化”；KS6 是独立可选决策。最终必须满足：

1. 主 `kernel.clj` 不高于 4000 行，完成可选字段简化后建议不高于 3800 行；
2. Kernel 代码族不高于 5800 行，执行 schema 4 后建议不高于 5500 行；
3. 公开 `defn` 不高于 22，且存在明确生产调用者或公共合同；
4. Recovery、Generation release、Process/Inspection、Outbox 都是垂直领域模块；
5. release completion、Recovery parent authority、effect subject 各自只有一个规范化事实来源；
6. Progress kind 集合只维护一份；
7. invariant 语义覆盖不低于基线，admission/effect/invariant 三层边界保持；
8. schema 继续为 3，或 schema 4 兼容矩阵、无损拒绝和 fresh-JVM evidence 完整；
9. G0–G3 对应 Gate 全部通过，所有 source 文件均已跟踪；
10. 实施状态、证明义务、refinement argument 和 evidence 账本已同步。

本计划只定义本地实施与验证路径，不构成目标环境 L3 或独立 L5 签署。当前环境没有可调用的
`$consult-expert` skill/tool，因此执行结果仍应标记为实施者本地条件化关闭，直到完成独立复核。

## 13. 2026-08-20 第一批执行记录

- 状态：partial（KS0–KS2、KS3-A/B、KS4 complete；KS3-C/KS5 in-progress；KS6 未执行）
- 提交：未提交；保留在当前工作树，避免擅自提交调用者已有的 schema 3/测试/文档改动
- 行数：main `5508 -> 3871`；family `6120 -> 5794`
- 公共 API：主文件公开 `defn` `36 -> 15`
- 合并的重复事实：Kernel leaf constructors、workflow grammar/control、borrower construction、
  Generation/Activation lifecycle propagation、timeout evidence、Progress kind inventory、release completion、
  Recovery parent/current authority、Process start/recovery exact subject
- 保留的独立边界：Recovery admission/reserve/effect/invariant；release admission/result/finalize/invariant；
  Process Receipt/effect/inspection/invariant；公开 `decide`/`evolve` closed-world dispatch
- State/command/event/schema 变化：无；继续为 checkpoint State schema 3、Journal format 2
- 定向 Gate：Generation release/Recovery/Process/Progress 相关 19 tests、241 assertions；0 failure/0 error
- 完整 CI：301 tests、2371 assertions；0 failure/0 error；JAR 构建及 `unzip -t` 通过
- 静态 Gate：clj-kondo 0 error/0 warning；`git diff --check` 通过
- soak/chaos：本批未重跑，沿用 KS0 前基线只作比较，不计作本批新证据
- evidence ID：未生成新的 content-addressed G2/G3 evidence
- 遗留风险：Process/Inspection command、evolve 与领域 invariant 尚未全部迁入垂直模块；顶层
  `invariant-errors` 尚非纯聚合层；新 source 尚未提交/跟踪；R9、L3、独立 L5 仍 pending

## 14. 2026-08-20 最终执行记录

- 状态：complete（KS0–KS5、KS7 complete；KS6 不执行）
- 实现快照：`200c461fb821a0a56a904974ff42fa4a64eb410f`；该 commit 包含实现、测试、证据与
  状态文档的自洽 cached snapshot，本节 SHA 回填由后续独立账本 commit 记录
- 行数：main `5508 -> 3157`（净减 2351）；完整 family（含 `progress_spec.clj` 与
  `kernel/event_types.clj`）`6120 -> 5800`（净减 320）
- 公共 API：主文件公开 `defn` `36 -> 14`；`ns-publics` `33 -> 24`，由精确 allowlist Gate 固定
- 合同账本：37 个 State slot；Command/Event 覆盖保持 `66 / 72`；72 个 invariant 关键字；
  checkpoint State schema 3、Journal format 2 均未改变
- KS3-C：Process register/status/task、Inspection plan、start/cleanup subject、Process evolve 与 11 组
  Process invariant 统一到 `kernel.process-inspection`；Receipt 通用 admission 仍由顶层 Receipt owner 持有
- KS5：Generation release invariant 回归其领域模块；公开 `invariant-errors` 只聚合 global/cross-domain、
  Recovery、Generation release、Process/Inspection、Outbox 五个来源
- KS4：`progress-spec/kind-sources` 是包含 `broker-request` 的唯一 kind/source inventory；批量 progress
  discovery 只构建一次 cleanup authority ephemeral view，不再形成 Command × Receipt 扫描
- KS2-A：Generation release finalize/resolve 与 invariant 共用 `release-obligation-completion` 规范投影
- Event 合同：`evolve-one` 先按共享 alphabet 拒绝未知类型，Journal ingress 共用同一 72 项集合；
  逐项路由 Gate 证明集合内每个类型都有 evolve 分支
- 完整 CI：304 tests、2451 assertions；0 failure/0 error；JAR 构建与 `unzip -t` 通过
- 静态 Gate：全仓 clj-kondo 0 error/0 warning；`git diff --check` 通过
- Round 18 G2：14 tests、43 assertions；0 failure/0 error；content-addressed report 保持
  `gate-evidence:sha256:c627d25e3d4279de849d751a44dc9a6f6c16d823925640f084988ff6a4c1fda5`
- 简化补充 Gate：3 tests、80 assertions；0 failure/0 error；证据见
  `doc/evidence/kernel-simplification-gates.edn`，report
  `gate-evidence:sha256:8bfc6e98ade6ee1cc4df47a89ca94d14375888a9ec228c4707adf214e2dfc377`
- G3 soak 100：valid/quiescent，最终 obligation/pending/manual/outbox/borrower/process 归零；report
  `validation-report:sha256:c8ef55f1884b9d625676f4bbc2665d93556c3d5decdc668337784960ef0adc4c`
- G3 chaos 100（seed `20260820`）：valid/quiescent、manual 0，最终资源归零；report
  `validation-report:sha256:d1a5c6f871fecfcb31615d09c36455faf26ba4ee093068a0f90dfc6a28a218f0`
- KS6：净复杂度已满足 KS5 三项预算，且删除持久化字段会引入不必要的 schema break，因此不执行
- 外部状态：R9、目标环境 L3、真实介质/Adapter/容器、跨进程 fencing 与独立 L5 仍 pending；当前环境
  无 `$consult-expert` skill/tool，本记录仅是实施者本地条件化关闭
