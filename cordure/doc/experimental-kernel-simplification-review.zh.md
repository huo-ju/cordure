# Cordure 实验内核简化与过度设计审查

状态：历史制定材料；其建议已由 v0.4 实施，不描述当前源码

日期：2026-08-30

审查基线：`9da3c72`（`Harden current runtime contracts`）

关联材料：

- [原始论文：A Programming Paradigm for Spatiotemporal Composability](paper.pdf)
- Code-as-Data 架构计划 v0.2（已从活动树删除，可在审查基线 `9da3c72` 查看）
- 此前的 Kernel 开放边界评估（历史材料，同上）
- [当前 README](../README.md)

## 1. 结论先行

当前项目实现的是一套强调持久化、重放、崩溃恢复、外部资源协调、权限隔离、版本迁移和部署证据的运行平台。它不是一个简洁的函数式实验内核。

这些机制大多不是孤立的坏代码；如果目标是生产级、跨崩溃、可审计的动态部署控制面，它们有合理动机。问题在于，它们被同时提升成了“内核必须负责的约束”，与本项目当前“参考论文问题、采用函数式模型的实验内核”目标不匹配。继续在现有设计内拆文件、抽 helper 或增加通用 Module seam，只会让结构更整齐，不会让内核变小。

本审查的总体建议是：

1. 把普通不可变值和纯函数重新设为默认工具；完整实现 `Program -> Generation -> Run` 与 `Owner Contribution -> Root` 所要求的编译、依赖解析、求值和重建语义，只有这些语义无法直接表达的真实需求才引入运行时状态机。
2. 把论文作为问题来源和概念参考，而不是 API、对象模型或操作语义的规范；不恢复 `ctx`、响应式 coeffect、Fiber lifecycle 或通用 inverse/disposer primitive。
3. 保留 Generation 作为完整、已解析且可直接求值的不可变依赖快照；从当前 `program`、`provider`、`fold`、`root` 和 `equivalence/canonical-build` 中提取仍属于函数式内核的算法。`impact-analysis`、路径修改、Root diff、确定性遍历和现有示例等纯函数资产先进入迁移候选区，由端到端用例决定是否进入核心或相邻工具，而不是随原 namespace 一并删除。之后再删除 Journal、Checkpoint、复杂发布状态机、Lease、Borrow Graph、Intent/Receipt、Recovery、Outbox、Broker、Sandbox 和 Module migration 等生产平台机制。文件 I/O、外部执行、安全隔离等职责仍属于调用者边界。
4. 对可信代码、快照内依赖固定、纯内部状态可重建、外部世界不可回滚等条件采用明确文档合同；不要在运行时假装能够证明本来就不可判定或依赖外部环境的性质。
5. 建立足以约束完整编程模型的直接测试矩阵，包括依赖图编译、Generation 内容、传递依赖求值、handler 调用合同、Run 固定 Generation、按 target Refold 和 owner 删除等价性；删除以 crash matrix、格式兼容、authority provenance 和 deployment gate 为中心的验证体系，历史由 Git 保留。

基于已经确认的函数式实验内核目标，本结论置信度高。

这里的“简化”不是把公开 API 压到四个薄包装，也不是以几百行代码为目标。`compile-program`、`run` 和 `refold` 是三条主要语义流程，不是实现行数、辅助函数、namespace 或测试数量的上限。如果删除某个子系统后，Program 的依赖求值、Generation 的可执行含义或 Contribution 的确定性合并只能由每个调用者重新实现，那么删除已经切穿了内核本身。

## 2. 论文提供目标，不规定本项目的编程模型

以下区分很重要：论文可以帮助界定问题，但它采用的操作接口和生命周期模型不是本项目必须继承的约束。评审应先从本项目已声明的函数式合同出发，再判断某项实现是否必要。

### 2.1 本项目吸收的目标及其函数式表达

本项目参考论文关心的组合问题，但采用自己的函数式解法：

| 采用的目标 | 本项目的最小表达 |
|---|---|
| 声明并解析组件依赖 | 用纯函数验证 Program、建立 Provider 索引和依赖图、解析 wiring，并生成完整的不可变 Generation；缺失、歧义和不可执行的依赖图是构建错误 |
| 执行已编译的组件组合 | Generation 保存 handler 标识、已解析 binding、入口和求值所需的图或计划；`run` 根据这些数据执行传递依赖并把依赖结果交给入口 handler，而不是只查 registry 调用入口函数 |
| 一次执行观察一致的依赖身份 | Run 显式接收并固定 Generation；调用者切换当前引用不改变已有调用使用的组件、binding 和执行计划 |
| 消除某个 owner 的纯内部状态贡献 | Contributions 保留 owner、target 和 contribution 身份；内核按 target 组织当前输入并执行确定性全量 Refold，删除 owner 后的结果等于对剩余输入从头构建 |
| 动态修改和替换代码/数据 | 构建并验证新 Generation，再显式切换当前快照 |
| 外部世界不存在通用回滚 | 外部操作不进入内核模型；释放、幂等和补偿全部由调用者决定 |

这些合同可以由普通 map、不可变快照和纯函数直接表达，但“由纯函数表达”不等于“由调用者自行实现”。依赖解析、执行计划、组件求值、Contribution 分组和 Root 构建仍是 Cordure 的领域语义。除非出现独立且经过证明的需求，不应把中间计算结果提升成带身份、状态枚举和持久工作流的一等内核实体。

### 2.2 有意不继承的论文模型

- `ctx.get/set/use/effect` 操作接口；
- 依赖变化通知和运行期 reactive target；
- inactive/active Fiber 及其局部 deactivate/reactivate 级联；
- 通用 witnessed inverse/disposer accumulator；
- 以论文中间执行轨迹或 Fiber teardown 顺序作为本项目正确性的必要条件。

这些差异是为了利用函数式语言的不可变值、完整快照和重建能力来缩小编程模型，不应在审查中自动登记为缺陷。

### 2.3 明确不属于当前内核的议题

以下内容全部是当前非目标。本文不为它们设计扩展点、迁移位置、兼容合同或实现顺序：

- 隔离与 interception；
- 异步 effect iterator、加载失败和 HMR loader；
- 多 Provider broker、负载均衡、滚动升级和跨进程 RPC；
- capability policy 和不可信代码 sandbox；
- 依赖类型、接口版本和结构兼容；
- emission withholding、幂等、补偿和外部恢复；
- Journal、Checkpoint、crash replay 和 deployment fencing；
- Generation 的多阶段发布、排空、保留、撤销和跨崩溃恢复协议。

这些内容主要位于论文第 5.2 节或第 6 节的工程讨论、限制与开放问题中。尤其是：

- 第 6.1 节把 acquisition 和 emission 分开，并明确外部 emission 只能 withholding 或按应用定义的较粗等价做 compensation；
- 第 6.2 节把 broker 描述为一种组合模式，不是 Context calculus 的原语；
- 第 6.3 节明确说不可信代码需要语言外部 sandbox；
- 第 6.6 节把跨包依赖兼容仍列为开放问题。

当前项目几乎把这一整组非目标都纳入了中央内核。将来若出现真实需求，应根据当时的具体用例重新评估，而不是自动恢复当前实现。

### 2.4 安全边界

Cordure 假设 Program、handler registry 和 snapshot 数据均由可信调用者提供。依赖声明、wiring 检查和 Program shape 验证只用于组合与诊断，不构成 capability 或恶意代码安全边界。

内核不提供不可信代码隔离、文件/网络/进程/反射权限控制、Secret 保护、敌对输入防护、外部副作用回滚或进程逃逸防护。需要执行不可信代码的应用必须在 Cordure 外部使用独立进程、容器、虚拟机、WASM runtime 或其他真正的隔离环境，并自行负责权限、Secret、资源限制、用户审批和输入输出桥接。Cordure 只接收外围已经信任或隔离后的函数与数据。

### 2.5 判别方法

本审查首先询问一个需求能否由普通不可变值、数据变换和小型纯函数直接表达。只有在答案是否定的，并且项目确实需要额外的时间、并发、持久化或外部资源保证时，才接受新增状态机。论文用于解释问题来源和比较设计取舍，不用于要求 API、对象、生命周期或中间执行轨迹一一对应；现有实现也不能因为已经完成就反推为必需。

同时，每项删除都必须通过正向能力检查：删除后，内核仍应能独立完成一个包含传递依赖的 Program 编译与执行，能从多个 owner 和 target 的 Contributions 构建 Root，并能在切换 Generation 后让新旧调用分别观察各自固定的依赖快照。不能因为某段逻辑可以写成纯函数，就把这段领域逻辑移交给调用者；纯度决定实现方式，不决定职责归属。

源码行数、测试数和错误分支数只用于定位调查面。最终判断依据是某项机制是否为已确认的函数式合同所必需，以及它带来的复杂度是否与实验目标相称。文中的“高置信度”表示结论可由项目目标、计划中的明确声明和当前源码直接交叉验证；“非目标”表示当前不实现，也不构成未来工作承诺。本审查没有修改或删除任何现有实现。

## 3. 当前规模与复杂度事实

下面的数字不单独证明设计错误，但能显示实现与已确认的最小函数式模型之间的距离。

| 项目 | 当前值 | 说明 |
|---|---:|---|
| 生产源码 | 20,210 行 | 57 个 Clojure namespace |
| 测试源码 | 16,802 行 | 350 个 `deftest`，另有 9 个生成式 `defspec` |
| 论文参考模型 | 138 行 | 基线 `9da3c72` 中的 `reference_paper_model.clj`；只能说明小型行为模型可以很短，不能作为生产内核的规模上限 |
| 两个参考/等价模型合计 | 487 行 | 用于对照特定性质，不包含完整 Program 语言、直接求值器和工程诊断 |
| 审查前 Markdown 文档 | 23,192 行 | 38 个 Markdown 文件，不含本文和 25 个 evidence EDN |
| Gate/验证脚本 | 2,176 行 | 生产证据体系的附加维护面 |
| 顶层生产 State 槽位 | 38 | 基线中的 `kernel/initial-state` |
| 应用可见 Command | 54 | 另有可信内部命令；见基线中的 `command-types` |
| 持久 Event | 78 | 基线中的 `event-types` |
| 顶层 façade 导出 | 79 | 基线中的 `cordure.clj` |
| 顶层 `def`/`defn` | 718 | 另有 331 个 `defn-`；仍有很宽的定义表面 |
| `throw (ex-info ...)` | 380 处 | 尚未计入统一 `fail`/`reject!` 包装调用 |
| `assert-*` 文本调用 | 355 处 | 反映多层重复 admission/closure 检查 |

最大文件包括：`kernel.clj` 2,137 行、`equivalence.clj` 1,000 行、`module_seam.clj` 968 行、`coordinator.clj` 856 行、`lifecycle.clj` 852 行和 `dispatcher.clj` 717 行。基线主测试文件 `cordure_test.clj` 单文件 12,247 行。

此前的开放边界评估已经承认，当时三轮“简化”只改善了组织和证据，并未缩小语义范围；它记录的 inventory 是 37 个 State 槽位、50 个应用 Command 和 72 个 Event。当前对应数字是 38、54、78。以 Module 实验开始前的 `44387c1` 为基线，到当前仓库共有 8,412 行新增、2,189 行删除；其中多数变更服务于后续 Module/Scheduler seam、schema 和证据闭合。仅 Module seam、Module runtime 和两个示例模块就有 2,398 行生产代码，对应三个测试文件 3,160 行。这个结果说明“为了让过宽内核可扩展，再造一层严密扩展协议”没有带来目标意义上的简化。

本次验证结果：`clj-kondo --lint src test reference-paper-model/src` 为 0 error、0 warning；`clojure -T:build test` 共运行 359 个 test、3,018 个 assertion，0 failure、0 error。因此后文批评的是目标、边界和复杂度，不是用测试失败代替架构判断。

## 4. 核心模型的函数式取舍与复杂度边界

### 4.1 生产路径采用函数式编程模型，不需要复制 `ctx` 接口

论文原型中的 `ctx.effect`、响应式 `ctx.set/get/use`、Fiber 和 disposer 属于论文自己的操作模型。本项目不需要为这些对象和操作寻找逐项对应的函数式表示，也不需要用另一套 Context、effect data、生命周期或恢复协议证明自己与论文等价。

本项目直接采用自己的数据关系：Program 声明 handler 标识、入口、提供项和依赖，`compile-program` 建立依赖图、解析 wiring，并产生完整、已解析的不可变 Generation。`run` 将该 Generation、可信 handler registry、入口和输入作为显式参数，按照 Generation 中固定的组件与 binding 求值传递依赖，把不可变依赖结果交给 handler，再返回普通值。需要文件、网络、进程或其他外部操作时，由调用者在内核之外直接处理，不要求先编码成通用 effect/action data。

`run` 不是 Run entity 或生命周期状态机，但也不能退化成“从 registry 取出 entry handler 后直接调用”。实现前必须明确 handler 的输入/输出合同、Provider 结果如何成为 Consumer 依赖、共享依赖在一次 Run 中是重算还是只求值一次、入口子图如何选择，以及异常如何传播。这些是函数式求值器的语义，不是外围 orchestration。

当前 `decide/evolve`、Intent、Receipt、Recovery 及其 Command/Event 工作流不是需要保留的函数式编程模型，而是将被删除的旧平台实现。论文参考代码也不再充当生产实现的正确性 oracle。

后续审查检查本项目已选择的完整函数式合同：Program 编译是否确定且 wiring 完整，Generation 是否包含可解释、可直接求值的闭合依赖计划，Run 是否按该计划执行传递依赖并固定显式传入的 Generation，owner contribution 删除后是否由剩余输入按 target 全量 Refold，以及 Generation、Contributions、Root 是否能作为可信 EDN snapshot 直接往返。

### 4.2 构建期固定依赖是有意的函数式快照模型

Generation 是 `compile-program` 产生的完整不可变依赖快照，直接保存组件声明、入口、handler 标识、已解析 binding、依赖图以及求值所需的确定性计划或等价数据。缺失必需依赖，多个 Provider 未由 Program 显式消除歧义，或者依赖图不能按已选求值语义执行时，编译失败；成功的 Generation 不存在半激活状态。

Program 的依赖或实现描述改变时，调用者编译一个新 Generation。Run 显式接收某个 Generation，因此调用者随后切换 current 引用只影响之后开始的 Run；已有 Run 继续持有旧值。普通 JVM 强引用负责旧值存活，不再需要 pin、Borrower、Retain 或 Drain，引用消失后由 GC 回收。

发布和回滚只是调用者替换普通引用或 atom：发布新值，或者重新放回仍持有的旧值或已读取的 snapshot。内核不定义 Candidate、Ready、Active、Activation、Cutover、Fence、Broker、Lease 或发布状态机。

这是有意选择的 Generation 级组合模型，不模拟同一 Generation 内 Provider 到达、退出或换身份时的响应式激活，也不需要论文式 `target/notify`。

### 4.3 Contribution/Refold 只处理纯内部数据

Contributions 是保留 owner、target 和 contribution 身份的普通不可变数据；一个 owner 可以贡献多个值。调用者增加、更新或删除 owner 后，内核把当前 Contributions 按 target 分组，以确定性顺序解析可信 fold handler，执行全量 Fold，并形成结构明确的新 Root。Refold 是本项目独立选择的数据计算方式，不是论文 inverse 的等价实现，也不推广为外部 effect 或生命周期框架。

调用者可以提供 target-specific 的纯 fold 函数，但 Cordure 仍负责 Contribution 表示与遍历、target 分组、fold handler 解析、确定性调用、未知 target/handler 诊断和 Root 组装。否则 `refold` 只是 `(fold-fn contributions)` 的别名，Owner Contribution 模型实际上已经被移出内核。当前 `fold.clj` 中的 Contribution 索引、按 target 全量构建、`unique-map`/`ordered-vector` 语义和相关性质测试应作为提取候选；Merkle、增量 cache、Delta 和通用 schema 防御仍然删除。

旧 Root 只是调用者仍持有的不可变值，不需要独立 COW 框架、版本实体、释放动作或恢复协议。Snapshot 直接保存当前 Generation、Contributions 和 Root；读取后按可信当前版本数据直接使用，不 replay、重新编译或重新证明三者关系。

监听器、文件、网络、进程、已经发送的输出和执行到一半的物理操作都不在 Refold 或 snapshot 的恢复范围内。内核不为它们产生通用 action、inverse、Receipt、Recovery 或 Outbox。Merkle、增量 Delta/cache 和内容身份也不属于这个基础模型。

### 4.4 简单的快照模型被展开成过多生命周期状态机

本项目选择的关系是 `Program -> Generation -> Run Result`、Run 对 Generation 的显式函数参数，以及 `Owner Contribution -> Target Inputs -> Root`。这些关系内部包含真实的编译、图处理、求值和 Fold 算法；不需要的是围绕它们建立的 Generation、Activation、Transition、Run、Command、Stream、Intent、Receipt、Lease、Process、Borrower、Recovery、Outbox 等带 ID、状态、命令、事件和跨域不变量的一等实体。

解决方式不是把这些实体降级、嵌套或重新封装。`compile-program` 直接返回包含完整可执行计划的 Generation，不产生持久 Build 或 Activation；同步 Run 是纯数据驱动的图求值，不建立 Run entity；异步 handle 由应用自行持有。Transition、Operation、Candidate、Lease、Receipt、Process、Borrower、Recovery 和 Outbox 全部删除，不迁移到其他层。

当前 Generation 的普通引用或 atom、EDN 文件写读以及任何外部操作都由调用者处理。内核保留完整的直接纯函数语义，不建立中央生命周期。

### 4.5 精简必须保留端到端能力

公开函数数量不是架构边界。一个有意义的实验内核至少必须独立完成以下四个端到端场景：

1. 编译包含两层以上传递依赖的 Program，得到可解释且闭合的 Generation，并由 `run` 执行入口子图；
2. 编译并切换到新 Generation 后，已经持有旧 Generation 的调用仍使用旧 Provider，新调用使用新 Provider；
3. 多个 owner 向多个 target 提供 Contributions，删除其中一个 owner 后，全量 Refold 的 Root 与直接对剩余输入从头构建相同；
4. 对 Program 做一次普通不可变数据变换，能解释组件或 wiring 的变化并编译出新 Generation；原 Program 和由它产生的旧 Generation 保持不变。

若实现这些场景还需要调用者自己解析 wiring、遍历组件图、约定依赖注入或组织 target Fold，则内核职责被错误外包。后续源码处置和测试选择都以这四个场景为最低保真度，而不是以删除率、函数数量或 LOC 为目标。

## 5. 源码中的简化清单

本节按问题面列出当前可简化情况。

| ID | 当前情况与证据 | 判断 | 建议 |
|---|---|---|---|
| S01 | `kernel/initial-state` 有 38 个顶层槽位，同时覆盖快照、外部执行、资源占用、发布、持久化、权限、应用和运维证据 | 把多个正交领域聚合进一个不可变 map，并不会因为使用 persistent data 就自动成为简洁的函数式设计；这个中央值本身就是旧平台状态机的容器 | 整体删除中央 Kernel State。Generation、Contributions 和 Root 直接作为普通函数参数；同步 Run 由无持久状态的 evaluator 完成组件图求值，current Generation 的普通引用或 atom 由调用者持有 |
| S02 | 54 个公开 Command、78 个持久 Event，加上可信内部命令；其中大部分描述 Generation release、Lease、Process、Broker、Outbox、Recovery 和 Module 等外围工作流 | Command/Event 把普通函数调用提升成需要 admission、schema、replay、invariant 和证明的核心语言 | 整体删除 Command/Event 字母表与 `decide/evolve`。用直接纯函数实现 Program 编译、Generation 求值和 Refold；`validate-program`、`compile-program`、`run`、`refold` 是主要流程名称，不是辅助函数或公开查询数量的硬上限 |
| S03 | 基线中的 `decide-base` 和 `evolve-one` 统一路由 Generation、Lease、Process、Recovery、Run、Broker、Outbox、Module 等多个领域 | 中央 dispatcher 是旧 Command/Event 模型的组成部分；换成 multimethod、插件 ABI 或更小的 `case` 仍会保留不必要的间接层 | 删除 Command dispatcher，不保留缩小版总线。直接求值器按 Generation 的执行计划和调用者传入的 handler registry 解析可信函数；这属于 `run` 的核心实现，不承担命令路由、生命周期或扩展协议 |
| S04 | 基线中的 `global-and-cross-domain-invariant-errors` 反复检查 Program/Build/Generation、Audit、Recovery、Intent/Receipt、Lease、Borrower、Grant 等完整历史表及交叉引用，部分检查还会嵌套遍历 | 新模型没有需要全局证明的中央历史 State；保留诊断版 `validate-state` 也会继续维护已经删除的实体关系 | 整体删除全局 invariant、closure scan 和中央 `validate-state`。保留局部、单源的领域诊断：Program/Generation 的结构与 wiring、entry/handler 可求值性，以及 Contribution target/fold 的闭合性；不在每步之后重新证明整个历史 |
| S05 | 基线中的 `validate-next-state` 在提交前再次检查 Command/Event、重演整批 Event 并扫描 runtime invariant；Journal replay 还会重新 `decide` 并逐项比较 Event | 这是防篡改持久日志的第二验证路径，不属于直接纯函数调用 | 删除 `validate-next-state`、Event 重演、Journal admission 及其测试，不保留可选 Journal 边界或 replay 路径 |
| S06 | 基线中的 `submit-command!` 用约 70 行拒绝 Catalog、Receipt、Module、Inspection、Release、Recovery、Checkpoint、Application 等“可信专用”命令及伪造 provenance 字段 | 在同一可信 Clojure 进程内，用 Command 类型、map 标志和 opaque capability 建立权限协议既复杂，也不构成真正的安全隔离；Program 结构检查是数据语义，不能与调用者身份验证混为一谈 | 随 Command 总线删除 ingress、provenance 和 capability 分支。Cordure 只接受调用者已经信任的数据和函数；函数可见性仅用于代码组织，不再设计 Reader、Adapter 或 sandbox 权限边界 |
| S07 | 基线中的 `replay-admitted-batch` 验证 request envelope，用历史 State 重新 `decide`，逐项比较 Event/Reply，再执行状态校验和 hash-root 推进 | 这是防篡改、跨崩溃 Event Sourcing 的第二执行和验证路径，会连带产生 schema、migration 与行为兼容负担 | 删除 Command/Event replay admission、envelope 比较、历史重决策、hash-root 推进及相应测试；不提供替代 replay 协议 |
| S08 | Journal 维护精确 envelope、Event/Batch ID、offset、request/event tombstone、canonical bytes、hash chain、fsync、tail repair、compaction、writer epoch 和 checkpoint suffix replay | 这是完整的追加日志与崩溃恢复系统；直接保存当前不可变值即可满足已确认的内部 snapshot 需求 | 删除 Journal、Checkpoint 及其 API。调用者直接构造 `{:generation generation :contributions contributions :root root}`，并自行使用 `pr-str` 与 `clojure.edn/read` 写读；不设 snapshot version、`snapshot/restore`、`save!/load!`、persistence namespace、原子文件策略或恢复工作流 |
| S09 | 基线中的 `canonical.clj` 按 `PersistentHashMap`、`PersistentVector` 等 JVM 精确 class 白名单区分 strict/inert/general EDN，并检查 metadata、Comparator、LazySeq、UTF-8/reader fixed point | 这些敌对输入防御把值语义绑定到宿主实现类，使语义相同的普通 Clojure 值因构造方式不同而被拒绝，损害纯函数和数据组合的灵活性 | 整体删除 exact-class 白名单、strict/inert/general 谓词、metadata/Comparator/LazySeq 防御、fixed-point 检查和 content hash。核心只检查 Program/Generation 能否编译和求值、Contribution/Root 能否确定性 Refold 所必需的结构与关系 |
| S10 | 合法 EDN 只因空白、map/set 书写顺序或其他等价文本表示不同，就会被基线中的 `read-canonical-bytes` 判为不是 canonical byte fixed point | 函数式输入语义是解析后的值，而不是唯一文本编码 | 删除 canonical byte reader/writer 和所有 hash 路径；调用者只使用普通 `clojure.edn/read` 与 `pr-str`，不把文本表示差异视为非法输入 |
| S11 | Revision、Program、Build、Root、Blob、Generation、Activation、Operation、Transition、Borrower 等普通中间值分别拥有 ID、顶层表和相互引用 | 把普通不可变值提升成实体会连带产生 foreign-key closure、唯一性、content hash、生命周期、history 和 tombstone | Program、Generation、Contributions 和 Root 直接作为值传递；Build、Activation、Operation、Transition、Borrower 和 Run entity 全部删除。保留 component、entry、handler、owner、contribution 和 target 等直接参与编译或 Refold 的普通 map key，不为它们建立独立生命周期表 |
| S12 | 基线中的 `build-program-closure-errors` 在 `program.clj` 已产生 Build 后，又于运行时重新推导 binding、graph、function artifact、state/recovery plan 等预期值并逐项比较 | 这是把 Build 当作可伪造实体后产生的第二套编译器；重复实现会漂移，也让运行时重新证明受信任纯函数的输出；但基线中的 `canonical-build` 展示的“从最终 Program 和当前输入一次纯构建”思路仍然有用 | 删除持久 Build、`:build/register`、`build-program-closure-errors` 和第二套 closure 检查；把 `canonical-build` 中 definitions、bindings 和 Roots 从头构建的有用部分合并进唯一的 `compile-program`/Generation 管线，而不是连同 proof harness 一起丢弃 |
| S13 | 545 行的 `program.clj` 同时实现 EDN/tagged-literal Reader、危险符号扫描、Catalog qualification、自定义宏、defaults/canonical normalization、schema/capability policy、cycle/lifecycle group、state/recovery plan、SCI artifact、content ID、revision/patch 和 impact analysis | Program 纯编译与普通不可变数据演进是 code-as-data 核心，但当前把语言前端、安全边界、部署规划、版本控制和有用的纯变换混成一个编译步骤；不能因前几类过度设计就删除最后一类 | 从现有 `program.clj` 与 `provider/compile-bindings` 提取 Program 必要结构、component/handler key、requires/provides、wiring、依赖图、环检测和确定性 binding，形成 `validate-program` 与 `compile-program`；Generation 还要包含入口和直接求值所需的计划。删除 Reader 便利层、macro/template、state/recovery plan、SCI、安全策略、content ID 和部署 artifact；把 `impact-analysis` 及 `apply-patch` 中与普通 map 路径修改有关的纯逻辑列为迁移候选，去掉安全扫描和内容哈希耦合后用动态演进场景决定保留形状 |
| S14 | `fold.clj` 的通用 Fold Contract 同时规定 identity、schema、valid/output-valid、conflict、before/after、cycle 和多类 fold，并维护 contribution reverse index、Merkle root、专用增量 cache 及自定义 delta init/add/remove/value | 通用排序语言和多套增量实现过宽，但 Contribution/owner/target 表示、按 target 分组、确定性 full fold、冲突诊断和 Root 组装本身就是内核语义，不能退化成调用者传入一个函数后原样调用 | 从当前 `validate-contribution!`、`contribution-index`、`fold-target`、`full-refold` 以及确有通用性的 built-in fold 中提取一个全量 Refold 核心；允许 trusted fold registry 承载 target-specific 合并函数，但由内核负责分组、确定性调用和结果组装。删除 Merkle、增量 cache/Delta、重复的 add/remove 算法、通用 schema 防御及没有核心用例的排序 DSL |
| S15 | 不可变 Generation snapshot 周围建立了 Candidate、Ready、Active、Drain、Retain、Release、Revoke、Fail、Manual-Reconciliation、Activation、Cutover 和 Fence 等完整部署生命周期 | Generation 值本身足够表达编译结果；把引用替换提升成部署实体和状态机没有必要 | `compile-program` 直接返回 Generation 或错误。调用者用普通引用或 atom 保存当前值：失败时不替换，回滚时重新放入仍持有或从 EDN 读取的旧值。内核不提供 `publish`、active/candidate 状态或任何部署 workflow |
| S16 | Run、Command、Stream 都成为带 parent、status、Generation/Lease/Root pin 的 Borrower，并参与 Drain 与 Release closure | Borrower 图在数据中重复 JVM 引用关系，并服务于不属于内核的跨崩溃资源释放；这不意味着 Run 没有求值语义 | 删除 Borrower、parent、pin、release closure、Command 和 Stream。同步 Run 是一次不持久化的函数式图求值：固定 Generation、选择 entry、解析 handler、求值传递依赖并返回结果；异步 handle、future、channel、取消和资源存活完全由应用定义 |
| S17 | Lease、Receipt、Recovery Token、effect owner、acquisition tombstone、durable-before-effect 和 release/manual-reconciliation workflow 形成多重外部资源所有权闭包 | 这套协议试图让内核判断外部操作是否执行、归谁所有以及崩溃后如何恢复，但这些问题不属于纯内部数据模型 | 删除 Lease、Receipt、Recovery Token、effect owner、tombstone、持久恢复/释放状态机和相关测试，不引入 disposer 或通用 action data。Handler 返回普通值；外部操作、句柄、错误、清理和重试全部由调用者处理且不进入 snapshot |
| S18 | Process 被提升为内核实体，具有 register/start reservation、task begin/complete/cancel、inspection，以及多阶段状态并关联 Lease/Receipt/Recovery | OS Process 是调用者的外部副作用和临时宿主 handle，不是内核数据 | 删除 Process entity、Command/Event、状态、inspection/task/recovery、Adapter 示例及专用测试，不在新核心展示或封装 `ProcessBuilder` |
| S19 | Broker 被提升为特殊内核实体，维护 route Root/content ID、revision CAS/head/history、publish/delete、request begin/complete、Borrower、Generation ownership、health、Fence 和 Lease | 路由、健康检查和负载均衡是应用能力，不属于 Program wiring 或 Generation snapshot | 删除 Broker State、Command/Event、route helper、稳定 Provider 示例、revision history、invariant 及相关测试，不提供最小替代版本 |
| S20 | Reducer 被绑定到 durable application log、watermark、state migration、recovery-required、Command/Stream、Outbox stage/commit/compensate 和 result-delivery reserve/ack/manual，并整体进入 façade | 普通 reducer 是 Clojure 语言能力；可靠消息、持久化和迁移框架都不属于 Cordure 的已选模型 | 删除 Reducer、application log、watermark/migration、Outbox、result-delivery 框架及相关测试，不在新核心提供 reducer 示例；应用需要时直接使用普通函数和 `clojure.core/reduce` |
| S21 | Candidate domain、Grant、Fence、Secret policy、SCI 编译/执行、Worker 和 sealed evaluator 全部与 Catalog、Build、Generation 及内核身份闭合；生产依赖还包含 `org.babashka/sci`，并产生 `:sci` target 与 function artifact | Cordis 的依赖中介不是不可信代码 containment，SCI 也不能隔离可接触宿主 JVM 的恶意代码；这些机制无法兑现真正安全保证 | 整体删除 SCI 依赖、`:sci` target/artifact、`sandbox.clj`、Candidate/Grant/Fence/Secret/Worker/sealed-evaluator 协议及相应测试。`run` 只接收可信 handler registry；Cordure 不提供 sandbox、权限、Secret 保护或连接外部隔离环境的 Worker/bridge 接口 |
| S22 | `coordinator`、`dispatcher`、`lifecycle`、`supervisor`、`application`、顶层 `recovery/outbox` 分别把 Command/Journal、Intent/Receipt、Generation transition、恢复推进、Run/Command/Stream 和可靠输出包装成相互回调的生产工作流 | 这些生产工作流在删除相应实体后没有剩余职责，但当前项目也没有一个完整的直接 Generation 求值器；不能把缺失的 evaluator 当成调用者责任 | 删除上述 orchestration namespace，同时建立小而完整的纯 evaluator namespace，承载 entry 选择、依赖子图求值、handler registry 解析和调用合同。atom、EDN 写读、I/O 和外部操作仍由调用者处理 |
| S23 | Lifecycle、Dispatcher、Recovery、Application、Supervisor 和 Coordinator 大量用 `ns-resolve` 相互调用 private var，测试也依赖这些隐藏入口；真实调用图与 namespace `:require` 图不同 | 这些解析绕过 private 和循环依赖，使编译器无法检查 API 变更，并掩盖工作流层之间的反向依赖 | 旧 namespace 随 S22 删除。重写后按真实职责划分的文件只使用普通 `:require` 与公开函数；handler registry 是调用者显式传入的 map 参数，不扫描 JVM namespace，也不承担扩展框架职责 |
| S24 | Coordinator/Dispatcher 用全局 `defonce IdentityHashMap` 保存 dispatcher/application authority、active Journal runtime、opaque capability 和 recovery session；Reducer 另有全局 `AtomicLong` sequence | 这些隐藏状态依赖 JVM 对象身份，无法从函数参数观察、作为值比较或重建，并产生锁、reload 残留和测试泄漏 | 直接删除所有 IdentityHashMap registry、authority/session/writer 状态、进程级 sequence 及相应测试，不迁移到运行壳、ID 生成规则或 REPL `defonce`；核心函数只接收显式参数 |
| S25 | `module_runtime.clj` 和 `module_seam.clj` 在 Program/Generation 之外另建 Module 安装、升级、生命周期和扩展协议 | Module runtime/seam 与 `Program -> Generation` 重复，形成第二套运行时和插件 ABI | 整体删除 Module runtime/seam 及相关测试；程序变更直接表示为新 Program 并编译成新 Generation，不预设未来插件 ABI 项目 |
| S26 | Scheduler 和 DeadlineQuota 是为验证 Module seam 建立的实验模块，不是内核自身能力 | Module seam 删除后，两者不再承担独立职责 | 删除 Scheduler、DeadlineQuota 及相关测试，不补 timer/mock-effect 替代示例；直接用 Program、Generation、Contribution/Root Refold 和 snapshot 测试展示函数式核心 |
| S27 | `equivalence.clj`、`refinement.clj` 及相关 proof/evidence 文档为 Journal、Effect、Process、Module 和部署生命周期建立了第二套可观察模型与执行 harness | 本项目不要求与论文运行模型等价，且多数被证明的平台实体将删除；但 `canonical-build` 的纯全量构建模式、拓扑 Provider 图测试、owner 删除等价性质和旧 Run 固定 Generation 场景直接适用于新内核 | 删除 shared event alphabet、production refinement harness、平台 observable 和相关 proof/evidence；把上述纯构建算法与直接性质测试迁入新编译器、evaluator 和 Refold 测试，不保留“第二模型对生产模型”的双实现结构 |
| S28 | `progress.clj`、`progress_spec.clj` 和 `kernel/progress_timeout.clj` 为持久工作流、Module obligation、重试预算、timeout 和 `manual-reconciliation` 建立统一进度模型 | 这些工作流将被删除，而且内核无法证明任意调用者函数或外部操作最终取得进展 | 删除 progress/spec/timeout 实现及专用测试，同时删除 pending obligation、ranking tuple、quiescence、finite-exit proof 和 `manual-reconciliation`。核心只同步调用约定会终止的可信函数；异步任务的 timeout、retry、cancel 和调度完全由调用者处理 |
| S29 | `ca.jhuo.cordure` 将多个 namespace 的大量函数重新绑定一次，覆盖存储、编译、部署、恢复、应用和验证等不同职责 | 这层批量 re-export 没有形成新的抽象，只是把平台规模隐藏在一个入口后面 | 删除当前 `ca.jhuo.cordure` 批量 façade。新 API 留在实际实现编译、求值和 Refold 的 namespace；不为追求“只有四个函数”而隐藏必要的纯 helper、查询或诊断函数，也不预设新的统一入口 |
| S30 | 旧状态机引入了 `manual-reconciliation`、tombstone、late-result、provenance 等状态以及相应的异常类型和分支 | 这些错误协议主要服务于将被删除的部署、恢复、权限和外部效果语义；但缺失 entry/handler、不可执行依赖图、未知 target 和 fold 冲突是内核真实语义，不应只写成文档前提 | 删除旧状态和中央错误层级；为 Program、wiring、Generation 求值和 Refold 保留小而稳定的结构化错误数据。Handler 自身异常仍原样传播，外部操作失败仍由调用者处理 |
| S31 | 现有测试、fixture 和 evidence 文档主要验证 crash recovery、compensation、cutover、Generation release、Module seam 及 equivalence/refinement | 它们大多把将被删除的平台固化为维护约束；但其中仍包含可直接提取的 compiler、topological graph、Program 纯变换、full Refold、Generation snapshot 和端到端组合场景 | 删除全部 `fresh_jvm_*` helper 及 crash、Module、mutation/gate、部署证据测试和 evidence 文件；迁移或重写 `canonical-program-pipeline` 中的纯编译与数据变换部分、`v03-provider-builder-*`、`v03-random-topological-provider-graphs-compile`、`contribution-refold`、owner removal 性质、旧 Run snapshot 场景，以及 `examples.clj` 中可去除 Broker/Coordinator 后复用的 service graph 与 plugin contribution 场景。新测试数量由语义分支决定，不预先压到五个 |
| S32 | `inspector.clj`、`telemetry.clj`、`validation.clj`、`evidence.clj` 和 `gate_evidence.clj` 将状态解释、动态指标、soak、mutation gate 与部署证据接入生产源码，telemetry 还通过动态变量和 atom 进入 Program/Fold 路径 | 新核心的不可变值可直接查看，这些工具所观察和证明的旧平台也将删除；把它们迁到另一层只会继续维护已经失效的抽象 | 整体删除这些 namespace、公开入口及专用测试，不建立新的开发工具层。性能测量由调用者在函数外使用普通 benchmark/profiler，测试结果直接交给 `clojure.test` 和 CI，内核不承担观察、指标或发布证据职责 |
| S33 | README 以旧平台能力清单开篇，最小示例只创建 Journal/Coordinator 并检查内部状态 | 它既没有展示选定的函数式编程模型，也继续把 Journal、部署、恢复、安全和外部效果协议描述为内核能力 | 重写 README：首屏用至少三层依赖的可信纯函数 handler 示例完整展示 `Program -> Generation -> Run Result`，再展示多 owner/multi-target Refold、Generation 切换和 EDN snapshot。明确 handler 受信任、只恢复不可变内部快照，外部副作用、安全隔离和持久工作流不属于内核；删除旧平台能力清单、Gate evidence 和阶段状态入口 |

## 6. 必要语义检查与文档合同

最小内核只在拥有相应信息的单一边界检查真实领域条件。这些检查用于让可信开发者获得局部诊断，不构成安全边界，也不需要在每次纯函数之后重新扫描整个世界。

| 领域 | 必须由内核定义或检查的内容 |
|---|---|
| Program 结构 | component、entry、handler 标识、requires、provides 和 wiring 的最小数据语法；只检查会影响编译或求值的字段，不要求 JVM 精确实现类、canonical bytes 或通用 schema 系统 |
| Wiring 完整性 | Consumer 和 dependency 存在；Provider 存在并声明对应 provide；必需依赖不缺失；多个候选未显式选择时返回歧义错误 |
| 依赖图 | 从 resolved bindings 得到确定性图；若所选求值语义不能处理循环，则编译时返回包含路径的循环诊断，不以 lifecycle group 绕过 |
| Generation 闭合性 | 每个 entry、component、binding 和 handler 标识都属于同一次编译结果；Generation 包含 `run` 所需的完整图或计划，不要求运行期重新编译 |
| Run 入口 | entry 必须存在；可达组件引用的 handler key 必须能在本次调用的 trusted registry 中解析为函数 |
| Run 求值 | 明确定义依赖结果如何传入 Consumer、共享依赖在一次 Run 中的求值次数、入口 input 的传播方式和结果返回方式；不得让每个调用者自行遍历 Generation |
| Handler 失败 | registry 缺失或不可调用属于内核诊断；handler 自身异常原样传播，不转成 lifecycle、retry 或 recovery 状态 |
| Contribution | 表示必须保留 owner、target 和 contribution 身份，并能表达一个 owner 的多个 contribution；删除不存在的 owner 沿用 `dissoc` 的 no-op 语义 |
| Refold | target 必须能解析到可信 fold handler；内核按确定性顺序组织每个 target 的完整输入，报告未知 target 和必要冲突，并组装 Root |
| Root 一致性 | Root 是对当前全部 Contributions 的一次全量结果；owner 删除后的 Root 必须等于对剩余 Contributions 直接从头 Refold |
| Snapshot 读取 | 使用普通 `clojure.edn/read` 读取可信的当前版本数据；不做 canonical、hash、来源、迁移或敌对输入验证；函数仍只存在于 registry 中 |

Program、handler registry、fold registry 和 snapshot 数据来自可信调用者。要求纯函数的 handler/fold 应由作者保证纯度、确定性和终止；内核通过自己的遍历和调用顺序保证结构性确定性，但不尝试动态证明任意函数的数学纯度。外部副作用不能由内核恢复；并发发布、timeout、retry、cancel、安全隔离和跨版本兼容由调用者负责。Snapshot 只包含可写读的不可变内部数据，不包含函数、线程、连接、进程或其他宿主 handle。

这些文档声明不是未来必须逐项补成敌对输入防御的 backlog；上表列出的依赖编译、求值和 Refold 语义却是内核本身，不能降级为文档前提。

## 7. 项目计划本身的过度设计

### 7.1 P1–P18 的处置

| 原原则 | 对实验内核的处置 |
|---|---|
| P1 Program、Kernel State、派生视图不可变 | **保留并缩小。** 只把 Program、Generation、Contribution 和 Root 作为普通不可变值，不再建立中央 Kernel State 或逐层内容身份 |
| P2 纯函数只返回新值 | **保留。** 这是内核的默认编程方式 |
| P3 Owner Contribution + Refold | **保留完整的函数式小模型。** 使用 owner-indexed contributions、target 分组、trusted fold registry 和普通全量纯 fold；内核负责确定性遍历与 Root 组装，只处理声明式内部状态，不推广为通用 effect 语义 |
| P4 COW 与增量 Fold 必须同时实现 | **删除。** 普通不可变值已经允许调用者保留旧 Root；COW 框架、增量 Fold、Merkle、cache 和 Delta 都不进入当前项目 |
| P5 Kernel State 是 Journal 的纯 Fold | **删除。** 内核不维护 Journal 或中央事件状态机；调用者可直接把当前 Generation、Contributions 和 Root 写成 EDN |
| P6 语义决策与外部执行分离 | **缩小为普通边界。** 内核执行纯计算，调用者自行处理外部操作；内核不规划其生命周期 |
| P7 durable-before-effect | **删除。** 不属于纯内部状态保证 |
| P8 Receipt/Recovery Token 数据化 | **删除。** 不以另一种 disposer、token 或可靠执行协议替代 |
| P9 Candidate/Production 能力域 | **删除。** 内核假定可信代码，不承担 sandbox 或权限域 |
| P10 Generation 原子发布 | **保留最小形式。** 调用者用一次普通引用替换或 `reset!`/`swap!` 切换当前 Generation，不建立部署状态机 |
| P11 Run Acquire/Borrower 原子 | **删除。** 调用显式接收 Generation，不建立 Acquire、Borrower 或 Run entity |
| P12 Borrow Graph 保护释放 | **删除。** 普通 JVM 引用已经表达进程内值的存活关系，不引入 Fiber 或资源图替代 |
| P13 Provider withdrawal ordering | **删除。** 本项目采用 Generation snapshot；旧 Run 保持旧视图，新 Run 使用新 Generation，不模拟响应式 withdrawal |
| P14 Revoke/Drain/Fencing | **删除。** 这些是部署、安全和外部资源协议，不属于内核 |
| P15 emission 不严格回滚 | **保留为文档边界。** 外部 emission 不在 snapshot 或 Refold 的恢复保证内 |
| P16 不暴露宿主 handle | **缩小为 snapshot 规则。** 函数、线程、连接、进程等 handle 不进入 EDN snapshot；可信外围代码仍可正常持有它们 |
| P17 单一协调器 | **删除。** 内核不规定 event loop、线程或协调器；需要可变当前值时由调用者持有 atom |
| P18 派生索引可重建 | **保留纯派生原则。** Generation 中的 Provider 索引、依赖图和执行计划由 `compile-program` 一次派生；Refold 的 target 分组由当前 Contributions 派生。它们可以作为输出值保存，但不建立需要独立维护或持久恢复的增量 cache |

I1–I24 中关于 Journal、Intent/Receipt、Borrow Graph、Lease、Recovery、Fence 和外部效果的约束随旧平台删除；不能据此把全部不变量一并丢弃。需要提取并重新命名的函数式性质至少包括：编译确定性、binding 完整性、Generation 内部闭合、依赖图可求值、Run 按 Generation 执行、Run 固定 Generation、Refold 确定性、owner 删除等于从剩余输入全量重建，以及 EDN snapshot 往返。它们直接测试一个实现，不建立第二套生产模型。

### 7.2 实现阶段的优先级倒置

原计划先隔离论文式 Component/Fiber/Effect/Coeffect 参考实现，再按 Phase 1–9 建设编译、持久化、Generation、Recovery、Process、Reducer、Outbox、Sandbox 和大型案例（见基线中的历史架构计划）。此前建议把 Phase 0 提升为唯一核心仍然受论文操作模型约束，也不符合本项目已经选择的函数式快照模型。

新实现不沿用旧 Phase 编号，顺序应由可运行的纵向切片驱动：

1. 先写出至少一个三层依赖 Program、一个 Generation 切换场景和一个多 owner/multi-target Refold 场景，明确 handler、Provider 结果、entry、Contribution 和 Root 的语义；
2. 从 `program.clj`、`provider/compile-bindings` 和 `equivalence/canonical-build` 提取唯一的纯编译管线，使 Generation 包含可解释、可直接求值的闭合计划；
3. 实现直接 evaluator，让上述 Program 真正通过 Generation 和 trusted handler registry 得到结果；
4. 从 `fold.clj` 提取 Contribution/target/full Refold 核心，删除增量和持久化耦合，并迁移现有等价性质测试；
5. 形成覆盖编译、求值、Generation 快照和 Refold 的直接测试矩阵；需要保存时由调用者构造 snapshot map，并使用标准 EDN 写读；
6. 每个纵向能力由新路径覆盖后，再删除对应旧平台实现、测试、文档和依赖，避免先删后重新猜测语义。

论文参考模型只作为历史材料和概念对照，不再成为实现起点、生产依赖或正确性 oracle。

### 7.3 计划中的提前优化和生产假设

旧计划在最小模型得到验证前，就把潜在的生产、性能、安全、恢复和案例需求设成必经 Phase 与 Gate。每个尚未发生的问题因而提前产生实体、协议、不变量和证据体系，颠倒了实验项目的举证责任。

新计划只记录已经确认的核心需求。当前非目标不建立独立计划，也不在核心中预留位置；将来若要改变项目范围，需要重新进行目标和边界审查。具体的重复验证、提前优化和生产协议已在第 5 节逐项记录，此处不再复述。

## 8. Namespace 处置建议

这里描述从当前实现提取新内核的方向，而不是先决定文件数量再把逻辑压进去。被删除内容由 Git 历史保存，不在源码树中迁移成 optional、archive、plugin、orchestrator 或 dev-tools 层；仍有用的纯算法则在解除旧平台耦合后进入新实现。

| 处置 | Namespace / 文件 | 理由 |
|---|---|---|
| **提取并简化** | `program.clj`、`provider.clj` 的编译部分 | 保留 Program 基本结构、dependency edges、Provider 索引、binding 解析、环检测和结构化诊断；删除 Reader/macro、Catalog 安全策略、SCI artifact、Revision identity/Repository workflow、scope/broker/lease 和部署计划 |
| **提取并简化** | `fold.clj`、`root.clj` 的纯数据部分 | 保留 Contribution/owner/target、确定性 full Refold、必要冲突语义和 Root 组装；删除 Root/Blob Store、内容哈希、GC、Merkle、增量 cache/Delta 和文件 I/O |
| **先提取、再由用例裁决** | `program/impact-analysis`、`program/apply-patch` 的普通路径操作、`root/diff-roots`、现有确定性排序 helper | 这些函数具有普通值输入输出，并直接支持 code-as-data 的查看、修改与解释；先去掉 content hash、安全扫描、平台字段和 Root entity 耦合，再由 Program 演进与调试用例判断它们属于核心、相邻工具还是可由 `clojure.core` 清楚替代 |
| **建立直接实现** | evaluator / `run` namespace | 当前生产路径没有一个与新模型匹配的直接组件图求值器。新 namespace 负责 entry 选择、可达依赖求值、handler registry 解析、依赖注入和结果返回，不承接生命周期、异步或外部执行 |
| **提取后删除其余部分** | `equivalence.clj` | 将 `canonical-build` 的纯全量构建思路并入唯一编译管线；删除平台 observable、Event fold、双模型比较和 proof harness |
| **迁移语义测试** | 当前 `cordure_test.clj`、`equivalent_effects_test.clj` 的相关片段 | 拆出 Program/Provider/Fold/Run 的直接测试；不保留巨型 fixture、Journal、Coordinator 或 fresh-JVM harness |
| **改写并保留示例意图** | `examples.clj` 中的 service graph、plugin contribution 和 Program evolution 场景 | 删除其中 Broker、Coordinator、SCI、Proposal 安全协议和 lifecycle 调用，但保留能够检验依赖组合、owner 删除、Generation 更新和不可变 Program 变换的领域场景 |
| **删除** | 当前 `src/ca/jhuo/cordure.clj`，以及其余只服务于旧平台的生产 namespace | 删除 Kernel State、Provider 运行时/Adapter、Journal/Checkpoint、部署恢复、Reducer/Outbox、SCI/security、Module、proof/evidence 和观测工作流；删除前先由新纵向场景覆盖对应核心语义 |
| **删除参考实现代码** | `reference-paper-model/src/**` | 论文实现不再是生产依赖或正确性 oracle；只保留 `doc/paper.pdf` 作为概念材料 |

文件名和 namespace 数量不是新的兼容合同。按 Program、compile、evaluate、contribution/fold 等真实职责拆分或合并即可；既不为未来子系统预留空层，也不为追求极少文件把不同算法挤进一个 namespace。

## 9. 建议的精简函数式内核

### 9.1 数据模型

新内核不定义统一的 Runtime 或 Kernel State schema，但必须为自身的编译和求值语义定义足够明确的普通不可变值：

- **Program**：component、entry、handler 标识、requires、provides、wiring，以及 Refold 需要时的 target 声明；
- **Generation**：由 Program 纯编译得到的组件表、已解析 bindings、依赖图、入口和确定性执行计划；仍然是可写入 EDN 的普通值，不包含函数；
- **Handler Registry**：调用者提供的可信 `handler-key -> function` 映射，不进入 Generation 或 snapshot；
- **Contributions**：能表达 `owner -> 多个 contribution` 的声明式输入，每项保留 contribution identity、target 和 value；
- **Fold Registry**：调用者提供的可信 `fold-key -> pure function` 映射；target-specific 合并函数在这里，target 分组和调用语义仍由内核负责；
- **Root**：按 target 保存本次全量 Refold 结果的普通不可变值。

下面只说明关系，不冻结最终 key 命名：

```clojure
{:definitions
 {:database {:handler :handlers/database
             :provides #{:database}}
  :repository {:handler :handlers/repository
               :requires {:database :database}
               :provides #{:repository}}
  :application {:handler :handlers/application
                :requires {:repository :repository}}}
 :wiring {[:repository :database] :database
          [:application :repository] :repository}
 :entries #{:application}}
```

`compile-program` 的结果不能只是原 Program 加一个标签。Generation 至少要让开发者直接看到并让 evaluator 直接使用以下信息：

```clojure
{:components ...
 :bindings {[:repository :database] :database
            [:application :repository] :repository}
 :dependency-graph ...
 :execution-plan ...
 :entries #{:application}}
```

同步 Run 不是持久实体或状态记录，只是一次普通调用：

```clojure
(run generation handler-registry entry input)
```

函数参数自然固定本次调用观察到的 Generation。可信 handler 由 registry 临时解析；evaluator 使用 Generation 的 binding 和执行计划求值入口所需的整个依赖子图。函数不进入 Generation 或 snapshot。异步调用若需要 handle，由应用自己建立并持有，其生命周期不进入内核。

Snapshot 直接保存当前值：

```clojure
{:generation generation
 :contributions contributions
 :root root}
```

这只是关系示意，不是要求精确 keys 的持久格式。模型中不再出现 Fiber、status、parent/children、committed、dispose 或中央 runtime state；`target` 仍作为 Contribution 分组的领域概念保留，编译和求值错误也仍以简单数据存在。

### 9.2 Program 到 Generation 的纯编译管线

`compile-program` 是一条完整编译管线，不是 map 包装器。它至少包含：

1. 解析并检查 Program 的最小结构；
2. 建立 provide 索引和 dependency requirements；
3. 应用显式 wiring，或按已选规则识别缺失和歧义；
4. 验证 Provider 确实提供 Consumer 所需的 key；
5. 建立确定性依赖图，并按求值模型处理循环；
6. 验证 entry 存在并计算各 entry 的可达子图或执行计划；
7. 生成不含函数、可比较、可打印并可直接供 evaluator 使用的 Generation。

当前 `provider/compile-bindings`、`program/dependency-edges`、环检测和 `equivalence/canonical-build` 已经分别实现了其中一部分。重构应统一这些算法并去除接口版本、安全、内容身份、生命周期和 proof 层耦合，而不是从一个只检查 map shape 的空实现重新开始。

### 9.3 Generation 的直接求值

`run` 的外部形状仍可保持简洁：

```clojure
(run generation handler-registry entry input)
```

但实现必须定义并承担以下语义：

- 从 entry 选择 Generation 中已经编译的可达依赖子图；
- 按 binding 得到每个 Consumer 的依赖，而不是让 handler 自行查表；
- 从 registry 解析每个 handler 标识，缺失时报告 component 和 handler key；
- 明确 handler 的最小调用合同，例如 `(handler dependencies input)`，以及 Provider 结果如何映射到其 declared provides；
- 明确共享依赖在一次 Run 中是按 component 求值一次还是按引用重算，并用测试固定选择；
- 返回入口结果，handler 异常原样传播，不创建 Run record、状态机或恢复流程。

精确的 handler arity、Provider 输出表示和 input 传播规则必须先由端到端示例确定；在这些问题确定前，`run` 不能被视为已经设计完成。

### 9.4 Contribution 到 Root 的全量 Refold

一个可能的直接形状是：

```clojure
(refold target-specs fold-registry contributions)
```

具体参数命名可以调整，但内核职责不能被缩成 `(fold-fn contributions)`。Refold 至少完成：

1. 从 owner-indexed Contributions 导出当前完整 contribution 集；
2. 按 target 分组并采用明确的确定性遍历顺序；
3. 从 trusted fold registry 解析 target 声明的 fold handler；
4. 执行必要的 identity/conflict 语义或让具体 fold 明确返回冲突；
5. 将所有 target 输出组装成 Root；
6. 对同一输入重复计算得到相等值。

Contribution 增删仍可直接使用 `assoc`、`update` 和 `dissoc`；无需为这些 map 操作建立命令。删除 owner 后调用同一个全量 Refold，不维护 Merkle、reverse index、增量 cache 或 Delta 状态机。

### 9.5 主要流程不是函数数量上限

`validate-program`、`compile-program`、`run` 和 `refold` 是主要公开流程。为保持单一职责和可测试性，允许存在 `program-errors`、`resolve-bindings`、`dependency-graph`、`execution-plan`、`evaluate-entry`、`group-contributions`、`fold-target` 等有真实语义的纯函数；是否公开由可用性决定，而不是以 API 数量作为质量指标。

仍然不建立 `runtime`、`install`、`retire`、`settle!`、`provide!`、`effect!`、transition engine 或中央 runner 对象。当前 Generation 切换由调用者使用普通引用或 atom；Snapshot 直接构造 map，并用 `pr-str` 与 `clojure.edn/read` 写读。

### 9.6 从现有实现提取的具体候选

| 当前实现 | 提取内容 | 删除的耦合 |
|---|---|---|
| 基线 `program.clj` | dependency edges、环检测、Program 到 IR/Generation 的纯构建框架 | Catalog 身份、lifecycle/state/recovery/capability plan、SCI 和 artifact hash |
| 基线 `provider.clj` | binding 解析、Provider existence/totality、必要的 ambiguity 与 cycle 诊断 | interface version/schema hash、scope、policy、broker、readiness 和 lease |
| 基线 `canonical-build` | 从最终 Program 与当前 inputs 一次构建 components、bindings 和 Roots 的思路 | 独立 oracle 身份、effect/module observable 和 production comparison |
| 基线 `fold.clj` | Contribution/owner/target 表示、target 分组、full Refold，以及经过用例证明通用的 fold | Merkle、incremental cache/Delta、telemetry、Root content hash 和过宽 contract |
| 基线 `root.clj` | 普通旧值/新值关系和纯 diff 若端到端用例确实需要 | RootStore、BlobStore、文件存储、GC、content address 和 hostile-value 防御 |
| 基线 `impact-analysis` / `apply-patch` | definitions 与 wiring 的变化解释、普通路径 add/replace/remove；先作为 code-as-data 工具候选 | capability/state/resource 部署分析、expected content hash、危险 Form 扫描、Revision identity 和 Repository workflow |
| 基线 `canonical.clj` | 只有在异构 EDN 标识确实需要稳定遍历时，提取最小排序规则并用性质测试固定 | canonical bytes、SHA/content ID、exact JVM class 白名单、UTF-8/reader fixed point 和来源防御 |
| 当前 [examples.clj](../src/ca/jhuo/cordure/examples.clj) | service dependency、plugin Contributions 和不可变 Program 演进的用例意图 | Broker route lifecycle、Journal/Coordinator、SCI Candidate、Proposal authority 和部署状态 |
| 当前测试 | 随机无环 Provider 图、cycle/ambiguity、owner removal 等于 full Refold、旧 Run 固定 Generation | Journal/Coordinator fixture、fresh JVM、部署状态和 proof evidence |

### 9.7 直接测试矩阵

测试数量由语义分支决定，不预设为五个。至少覆盖：

1. **Program/compile**：合法最小 Program、三层依赖、多个 entry、缺失 Consumer/Provider、Provider 未声明 provide、歧义及显式选择、循环路径、确定性编译、随机无环图；若保留 Program 修改工具，还要覆盖 add/replace/remove、变化解释和原值不变；
2. **Generation**：components/bindings/graph/entry plan 完整且可解释；同一 Program 得到相等 Generation；EDN 往返后仍可与 registry 配合执行；
3. **Run**：单组件、传递依赖、共享依赖求值策略、不同 entry、缺失 handler、Provider 输出到 Consumer 输入、handler 异常传播，以及显式 Generation 不受 current 引用切换影响；
4. **Refold**：多个 owner、一个 owner 多项、多个 target、确定性顺序、必要冲突、未知 target/fold、删除不存在 owner、owner 删除等于对剩余 Contributions 全量重建；
5. **端到端演进**：修改 Program 并编译新 Generation，旧调用仍使用旧 binding，新调用使用新 binding；同时 snapshot 中的 Generation、Contributions 和 Root 经 `pr-str`/EDN reader 往返相等。

这些测试直接调用同一个生产编译器、evaluator 和 Refold 实现，不建立第二模型、事件 alphabet、生命周期 fixture 或 fresh-JVM crash harness。普通 `clojure.test` 用于示例与错误分支；现有随机拓扑图和 owner removal 等价性质说明 `test.check` 对少数真正的函数式性质仍然有价值，不应因追求测试数量少而删除。

### 9.8 规模估算更正

此前把新实现估为 150–300 行生产代码、6–8 个测试，并据此推导接近 99% 的删除率，是无效估算。它只数了几个拟议 API 外壳，没有计入 Program 语法与诊断、binding 编译、图算法、Generation 计划、直接 evaluator、handler 结果映射、完整 Refold、built-in fold、Program 数据演进以及相应错误分支和性质测试。138 行论文参考模型也没有覆盖这些职责，不能作为行数锚点。

目前能确认的是，有用候选散布在 `program.clj`、`provider.clj`、`fold.clj`、`root.clj`、`canonical.clj` 和 `equivalence.clj` 等合计约 2,936 行的混合实现中，此外还有当前没有实现的新 evaluator 和需要迁移的示例、测试。这不表示 2,936 行都会原样保留，也不能据此给出另一个精确行数；它说明“只剩几百行和几个测试”没有证据。

合理做法是在四条纵向场景可运行后再测量：分别记录被提取、重写和删除的生产代码，按语义分支统计直接测试，并检查旧平台 namespace 是否仍被新路径引用。LOC、测试数和删除率只能是实现完成后的观察结果，不能成为裁剪目标或验收门槛。

## 10. 不建议的“简化”方式

- 只移动、拆分或重命名旧代码，却保留原有实体、协议和状态机；
- 用 Module DSL、multimethod、宏或通用 `:extensions` map 隐藏复杂性；
- 把已决定删除的机制改名为 optional、plugin、dev-tool 或 archive 后继续维护；
- 为复用旧测试而兼容 Journal、schema、Command/Event 或其他旧格式；
- 因为某个操作可以写成纯函数，就把依赖解析、组件图求值、Contribution 分组或 Root 组装交给调用者；
- 把四条主要流程误当成四个薄函数的数量上限，或为了极少 namespace/LOC 合并不同领域算法；
- 先删除现有语义实现和性质测试，再依据过度抽象的接口说明从头猜测行为；
- 用 LOC、API 数量或“测试全绿”证明范围合理；测试只能验证选定合同的实现，不能证明合同适合实验目标；
- 删除防御检查时，也误删直接决定 Generation 能否成立和能否执行的语义检查，例如缺失/歧义 wiring、未知 entry/handler、不可求值依赖图或未知 fold target。

## 11. 最终判断

当前 Cordure 值得保留的不只是四个 API 名称，而是普通 Clojure 不可变值与纯函数之上的完整领域语义：Program 数据语言及其不可变演进、Provider/binding 编译、可直接求值的 Generation、组件依赖图 evaluator、Run 通过显式参数固定 Generation、按 owner/target 组织的全量 Refold，以及直接保存 Generation、Contributions 和 Root 的可信 EDN snapshot。

论文只提供组合问题与设计背景，不规定 Context、Fiber、inverse 或 reactive lifecycle。当前部署平台也不作为第二个活跃项目保留；但删除前应从当前 `program`、`provider`、`fold`、`root`、`canonical-build`、纯数据变换、示例及相关测试中提取上述函数式核心，不能把有用算法与平台状态机一起清空。某个函数所在 namespace 将被删除，不等于该函数表达的纯数据语义也应删除。

最终边界是：内核负责可信进程内 Program 的完整编译、Generation 驱动的组件求值以及 Contributions 到 Root 的确定性重建；调用者负责提供可信 handler/fold registry、持有当前 Generation 引用，以及处理文件 I/O、并发、外部副作用、应用错误策略和安全隔离。

因此下一步不是继续重构旧 Kernel，也不是先把仓库删到四个空接口，而是以端到端场景为约束，从现有项目逐步提取上述函数式内核；每条新路径能够独立完成 Program 变换、编译、执行或 Refold 后，再删除对应的生产平台实现。新内核最终多大、需要多少测试，应由这些语义的实际实现决定，本文撤回此前“几百行、几个测试、接近全部删除”的估算。
