# 基于 Clojure 代码即数据（Code-as-Data）、写时复制（COW）与不可变内核状态（Kernel State）的动态演进内核架构设计

**文档状态**：Draft 0.2  
**日期**：2026-08-15  
**目标读者**：内核开发者、框架开发者、运行时研究人员、智能体运行框架（Agent Harness）研究人员  
**实现语言**：Clojure  
**替代文档**：`code-as-data-architecture.zh.md` Draft 0.1

## 修订摘要

Draft 0.2 在 Draft 0.1 的程序镜像、候选激活、租约、命令和 Outbox 基础上，加入以下核心设计：

- 将写时复制（copy-on-write, COW）推广为内核管理状态的默认版本机制。
- 纯函数只返回新值，内核自动捕获运行前的根节点（Root），不要求普通组件返回逆函数。
- 删除组件时移除其所有者贡献（Owner Contribution），再执行确定性重新折叠（Refold）。
- 将内核语义状态定义为持久化事件日志（Journal）的纯函数折叠（Fold）。
- 用转换（Transition）、意图记录（Intent）、回执（Receipt）和恢复令牌（Recovery Token）管理边界操作与崩溃恢复。
- 用代际清单（Generation Manifest）作为原子发布单元，取代只指向激活实例（Activation）的简单活动指针（Active Pointer）。
- 用显式借用图（Borrow Graph）管理执行（Run）、命令（Command）、流（Stream）、进程任务（Process）、恢复任务（Recovery）与租约（Lease）的使用关系。
- 对 COW 和 Refold 无法覆盖的边界操作，保留适配器（Adapter）或受信任作者提供结构化逆操作的能力。
- 将候选环境（Candidate）隔离、边界恢复和原子代际获取（Generation Acquire）合并为一个日志化不可变状态机。


## 术语约定

本文将英文名同时作为数据类型、协议名和代码标识。正文第一次出现时使用中文名称并附英文原文。后续可直接使用英文标识。

| 中文名称 | 英文标识 | 含义 |
|---|---|---|
| 程序 | Program | 规范化后的完整程序语义内容 |
| 构建产物 | Build Artifact | Program 经固定 Catalog 和编译器处理后的产物 |
| 代际 | Generation | 一次可原子发布的完整逻辑运行版本 |
| 激活实例 | Activation | Generation 内的具体运行实例 |
| 根节点 | Root | 不可变、内容寻址的状态或派生视图入口 |
| 所有者贡献 | Owner Contribution | 某个组件对内部派生视图的声明性贡献 |
| 重新折叠 | Refold | 删除或增加 Contribution 后重新派生 Target Root |
| 转换 | Transition | 构建、发布、回退或清理的一次持久状态机实例 |
| 意图记录 | Intent | 已持久化、待 Adapter 执行的边界操作 |
| 回执 | Receipt | Adapter 对 Intent 的结构化执行结果 |
| 恢复令牌 | Recovery Token | 可持久化的释放、逆操作或补偿证据 |
| 借用图 | Borrow Graph | Run、Command、Process 与资源之间的存活依赖图 |
| 租约 | Lease | 外部资源实例的持久生命周期记录 |
| 围栏令牌 | Fence | 阻止旧 Generation 或旧任务继续写入的递增版本 |


---

## 1. 文档定位

本文档定义一个 Clojure 原生的动态演进内核。它采用 Cordis 论文对时间可组合性和空间可组合性的核心问题划分，同时重新设计运行时语义。

Cordis 通过可撤销 Effect、响应式 Coeffect、Fiber 生命周期和逆函数累积器管理命令式插件。新内核面向可自修改的 Agent Harness 和受控动态系统，优先利用以下 Clojure 特性：

- 代码即数据（code as data）。
- 持久化数据结构（persistent data structures）。
- 值语义和结构共享。
- 纯函数状态转换。
- EDN 形式的数据化协议。
- 内容寻址和不可变历史。

新内核的中心前提是：

> 可修改程序、内核语义状态和内部派生视图都表示为不可变、可寻址的数据。修改产生新 Root 或新 Generation。当前运行版本不被原地修改。

基本演进流程为：

```text
读取旧程序镜像与旧 Kernel Root
→ 生成结构化修改
→ 构造新程序镜像
→ 规范化、验证和编译
→ 建立 Candidate Generation
→ 生成并持久化边界 Intent
→ 执行 Candidate 验证
→ 原子发布新 Generation
→ 旧 Generation 排空、保留或释放
```

任意数据不会直接成为可执行代码。只有通过可信 Reader、宏展开、规范化、能力检查、编译和候选验证的数据，才可进入运行时。

### 1.1 与 Cordis 论文的关系

论文定义：

- 时间可组合性，组件移除后，其对共享环境的修改可安全撤销。
- 空间可组合性，组件声明依赖，Provider 的出现、消失和身份变化会驱动 Consumer 生命周期。

新内核保留这两个目标，但采用不同实现合同：

- 内部声明状态通过 Owner Contribution 和 Refold 恢复。
- 内核管理的版本化状态通过 COW Root 和指针选择恢复。
- 物理资源通过 Lease、Borrow Graph、Drain 和 Release 管理。
- 少量边界操作通过结构化 Recovery Token 或受信任逆操作恢复。
- 已提交外部输出通过 Outbox、幂等和补偿管理，不声明严格撤销。
- 依赖在 Generation 构建时固定，运行期 Provider 故障通过 Broker、Lease Supervisor 或新 Generation 重建处理。

本文将内部状态的保证称为**重建式时间可组合性**：

> 删除一个组件后，根据剩余组件的不可变贡献和版本化状态重新派生结果。派生结果应与从相同最终组件集合重新构建得到的结果一致。

该术语属于本架构，不是论文原有术语。本文不直接继承论文的形式化定理，需要为 Refold、COW、Journal、Borrow Graph 和边界 Adapter 建立新的不变量与验证方法。

### 1.2 适用场景

- 长时间运行的 Agent Harness。
- Agent 自动生成、修改和替换工具、策略、Prompt、路由与工作流。
- 需要保留连接、缓存、Session 和进行中任务的动态系统。
- 需要候选验证、原子切换、快速回退和历史审计的应用框架。
- 可将外部 I/O 限制在受信任 Adapter 后面的系统。

### 1.3 非目标

第一版不提供：

- 任意宿主 Clojure 代码的安全热替换。
- 对任意 Java 对象和第三方库内部状态的自动回滚。
- 对邮件、支付和已送达网络消息的严格撤销。
- 对共享外部数据库的通用跨版本事务。
- 与 Cordis TypeScript 插件的源码或二进制兼容。
- 依赖 JVM Namespace、Var Root 或类重定义的主要版本机制。
- 在没有外部系统支持时提供严格 exactly-once。
- 自动证明候选修改提高了模型能力或业务效果。

---

## 2. 要解决的问题

### 2.1 程序动态演进

系统需要在不中断全部进程状态的情况下完成：

- 新增、删除或替换组件。
- 修改组件配置、依赖和能力。
- 保留未受影响的连接、缓存、线程池和正在执行的任务。
- 让已开始的 Run 继续使用一致的旧版本。
- 候选失败时继续运行最后一个已验证版本。
- 从历史版本建立分支、比较和回退。
- 支持人、自动化程序和 Agent 提交修改。

### 2.2 时间维度

必须回答：

- 删除组件时，哪些状态应消失，哪些状态应保留。
- 多个组件贡献交错后，如何只删除一个组件的贡献。
- 候选构建中途失败时，如何清理已创建资源。
- 进程崩溃后，如何判断某个外部操作是否已经发生。
- 旧 Run 和旧 Command 未完成时，何时可以释放旧资源。
- 已越过系统边界的输出如何避免重复或执行补偿。

### 2.3 空间维度

必须回答：

- Consumer 如何声明并固定依赖。
- Provider 替换后，新旧 Run 分别看到哪个 Provider。
- Provider 退出时，Consumer 的 Drain 如何继续访问旧绑定。
- Provider 运行期失效后，Consumer 如何暂停、重建或切换 Broker 后端。
- 不同 Tenant、Session 和测试环境如何解析同一逻辑依赖。
- 多 Provider 如何选择、负载均衡和滚动更新。

### 2.4 Clojure 提供的简化

Clojure 的持久化 Map、Vector、Set 和 List 在修改时保留旧版本，并共享未改变节点。对内存中的纯状态：

```clojure
(let [old-root current-root
      new-root (pure-step old-root input)]
  ...)
```

内核已经持有 `old-root`。普通组件只需要返回 `new-root`。失败时旧 Root 没有改变，回退时重新选择旧 Root。

对于程序镜像、Fact、路由、策略、工作区 Manifest 和 Reducer State，这种方式可以替代大多数手写逆函数。

### 2.5 仍需命令式处理的边界

以下对象无法只靠持久化值释放：

- Socket、Timer、Thread、Process。
- 文件描述符和数据库连接。
- 分布式锁和远程注册。
- 已启动的模型请求和异步任务。
- 共享外部文件和数据库记录。
- 已提交邮件、支付和消息。

这些对象必须经过受信任 Adapter，并返回 Release、Abort、Reconcile 或 Compensation 所需的结构化数据。

---

## 3. 设计原则

### P1. Program、Kernel State 与派生视图不可变

已登记的程序镜像、Kernel State Root、Generation Manifest、Fact Root 和 Workspace Root 不允许原地修改。变化通过创建新值完成。

### P2. 纯函数只返回新值

普通纯函数的接口保持简单：

```text
旧值 + 输入 → 新值
```

旧 Root 由内核自动捕获。组件不负责返回旧值，也不负责构造内部状态的逆函数。

### P3. 内部删除使用 Owner Contribution 和 Refold

Tool、Route、Prompt Section、Policy、Wiring、Listener 声明等内容必须带 Owner。删除组件时删除其 Contribution，再执行确定性 Fold。

### P4. COW 负责版本共存，增量 Fold 负责计算成本

结构共享降低版本复制和存储成本。增量 Fold 只重算受影响的 Target 和子树。两者必须同时实现。

### P5. Kernel State 是 Journal 的纯 Fold

Kernel State 的权威来源是持久化事件 Journal。内存状态和索引都可以从 Checkpoint 加 Journal 重建。

### P6. 语义决策与外部执行分离

内核用纯函数 `decide` 和 `evolve` 决定事件与状态。文件、网络、数据库和进程操作只由 Adapter 执行。

### P7. Durable-before-effect

任何边界操作执行前，必须先持久化对应 Intent。没有持久 Intent 的操作，Adapter 必须拒绝。

### P8. 边界结果数据化

Adapter 执行后返回 Receipt。可恢复操作必须提供结构化 Recovery Token。生产模式不依赖仅存在于内存中的任意闭包。

### P9. Candidate 与 Production 使用不同能力域

Candidate 只能访问明确允许的只读、Overlay、Ephemeral 或 Shadow 资源。不可逆 Emission 在 Candidate 中禁止真实提交。

### P10. Generation 是原子发布单元

发布操作切换完整 Generation Manifest。Program、Entry Point、Fact、Policy、State Root 和 Lease Binding 不得分别切换。

### P11. Run Acquire 与 Borrower 创建原子完成

Run 选择 Generation 和登记 Borrower 必须由一个持久事件完成。Run 不会处于旧 Generation 与新 Generation 之间。

### P12. 资源释放受 Borrow Graph 保护

存在 Run、Command、Stream、Process、Recovery 或 Outbox Borrower 时，Generation 和 Lease 不能释放。

### P13. Provider 先停止新绑定，后释放旧资源

Provider 进入 Draining 后不再对新 Consumer 可见。旧 Consumer 保留 Committed Binding，完成 Drain 后再允许 Provider Release。

### P14. Revoke 与 Drain 分离

普通升级使用 Drain。安全事故使用 Revoke 和 Fencing，阻止旧代码继续产生有效外部操作。

### P15. 已提交 Emission 不声明严格回滚

Outbox 提交后，只提供幂等、状态查询和应用定义的补偿。架构不声称外部观察可以被删除。

### P16. 普通组件不接触宿主 Handle

组件只接收不可变值、Opaque ID、词法绑定和结构化 Capability。Socket、Connection、Process、Executor 等对象不进入 Program Image 或 Reducer State。

### P17. 单一协调器提交语义状态

第一版采用一个串行协调器。外部 Executor 可以并发执行，所有 Receipt 最终回到协调器提交。

### P18. 所有派生索引可重建

Pin Count、Borrow Index、Pending Intent Queue、Lease Owner Index 和 Metrics View 都是派生数据。权威实体记录保留在 Journal Fold 得到的 Kernel State 中。

---

## 4. 总体架构

```text
┌──────────────────────────────────────────────────────────────┐
│ 应用框架层                                                   │
│ Agent Harness / Web / Tool / Database / Workflow            │
└──────────────────────────────┬───────────────────────────────┘
                               │
┌──────────────────────────────▼───────────────────────────────┐
│ 可演进程序层                                                 │
│ Program Image / Components / Wiring / Policies / Tests      │
└──────────────────────────────┬───────────────────────────────┘
                               │ Reader / Normalize / Validate
┌──────────────────────────────▼───────────────────────────────┐
│ 构建层                                                       │
│ Catalog / Normalized IR / Build Artifact / Candidate Plan   │
└──────────────────────────────┬───────────────────────────────┘
                               │ Roots / Intents / Grants
┌──────────────────────────────▼───────────────────────────────┐
│ 不可变运行时内核                                             │
│ Journal / decide / evolve / Generation / Borrow Graph       │
│ Transition / Intent / Receipt / Recovery / Reconciliation   │
└──────────────────────────────┬───────────────────────────────┘
                               │ Trusted Boundary Protocol
┌──────────────────────────────▼───────────────────────────────┐
│ 宿主适配层                                                   │
│ Filesystem / Network / Process / Database / Timer / Model   │
└──────────────────────────────────────────────────────────────┘
```

### 4.1 构建层

负责：

- Program Image 与 Catalog。
- Reader、宏展开和规范化。
- 依赖、能力与 Schema 验证。
- Normalized IR。
- Build Artifact 与内容哈希。
- Candidate 影响分析。
- Sealed Test 和历史轨迹评估。

构建层可以高权限运行，但不进入每个请求的热路径。

### 4.2 运行时内核

负责：

- Durable Journal。
- Checkpoint。
- 不可变 Kernel State。
- `decide` 和 `evolve`。
- Generation 与 Activation。
- Transition 状态机。
- Intent、Receipt 和 Recovery Token。
- Borrow Graph。
- Lease 与 Process 生命周期。
- Cutover、Drain、Retain、Rollback 和 Revoke。
- Outbox 提交与 Reconciliation。

### 4.3 宿主适配层

负责不可纯化的实际操作：

- 文件和目录。
- 网络监听和连接。
- 数据库连接、分支和事务。
- 子进程和 Worker。
- Timer 和 Scheduler。
- 模型请求。
- 外部消息与邮件。

Adapter 不能直接修改 Kernel State。它只接受已持久化 Intent，并返回 Receipt。

### 4.4 应用状态层

应用状态可以选择：

- 纯 Reducer 和 Event Log。
- COW Root 与 Checkpoint。
- 外部数据库和 Schema Migration。
- Activation-local 状态。
- Shared-compatible 状态。

应用状态层可以作为可选模块，不要求所有应用都采用同一种持久化方式。

---

## 5. 不可变 Kernel State

### 5.1 定义

Kernel State 是内核运行语义的不可变快照。它由 Journal 事件 Fold 得到。

```clojure
{:kernel/root          "kernel:sha256:..."
 :journal/offset       1832

 :programs             {}
 :builds               {}
 :generations          {}
 :activations          {}
 :transitions          {}

 :intents              {}
 :receipts             {}
 :recovery-tokens      {}

 :leases               {}
 :processes            {}
 :borrowers            {}

 :runs                 {}
 :commands             {}
 :streams              {}
 :outbox               {}

 :active-generation    nil
 :errors               {}
 :audit                {}}
```

内存中的 Kernel State 只是最新 Root 的物化值。权威来源是 Checkpoint 和后续 Journal。

### 5.2 纯函数接口

```clojure
(defn decide [state command]
  ;; => {:events [...] :reply ...}
  )

(defn evolve [state event]
  ;; => next-state
  )
```

要求：

- `decide` 不执行外部 I/O。
- `evolve` 不执行外部 I/O。
- 相同输入产生相同输出。
- 时间、随机数和外部读取必须作为显式输入或 Receipt 进入。
- 错误使用普通数据表示，不依赖隐式全局异常状态。

### 5.3 Journal 提交流程

```text
接收 Command
→ decide 生成 Events
→ 原子追加 Events 到 Journal
→ reduce evolve 得到新 Kernel Root
→ 更新内存投影
→ 分派 Pending Intent
→ 返回 Reply
```

若进程在 Journal 追加后、内存 Root 更新前崩溃，重启后重放即可恢复。

### 5.4 单一写入者

第一版由单一 Coordinator 线程提交内核事件。执行器可以并行，但不能直接写 Kernel State。

Clojure 实现可使用：

- 单线程 Executor。
- `core.async` 串行命令通道。
- 一个只由 Coordinator 更新的 Atom。

不在 `swap!` 或 `dosync` 内执行边界操作。两者都可能重试纯函数体。

### 5.5 Checkpoint

Checkpoint 保存：

```clojure
{:checkpoint/id      "checkpoint:..."
 :kernel/root        "kernel:..."
 :journal/offset     1832
 :created-at         0
 :schema/version     3}
```

重启流程：

```text
读取最近 Checkpoint
→ 重放后续 Journal
→ 重建 Kernel State
→ 重建派生索引
→ 对 Pending Intent 执行 Reconcile
```

### 5.6 Kernel Root 的 COW

Kernel State 使用 Clojure 持久化数据结构。每次 Event 只复制修改路径。旧 Kernel Root 在引用存在期间保持有效。

旧 Root 的用途：

- 测试 `evolve`。
- 调试历史状态。
- 对比 Candidate 前后差异。
- 崩溃诊断。
- 快照和时间旅行检查。

运行时回退不直接把整个 Kernel Root 切回过去。Journal 中已经发生的 Run、Command 和外部 Receipt 不能被删除。程序发布回退通过切换 Generation 完成。Kernel Root 历史主要用于审计和重放。


---

## 6. 身份与内容寻址

Draft 0.1 将程序内容、历史父节点和运行实例部分混在同一身份中。新版拆分以下身份。

### 6.1 Revision ID

Revision 描述修改历史：

```clojure
{:revision/id        "revision:..."
 :parents            ["revision:parent..."]
 :patch              [...]
 :author             {...}
 :proposal/id        "proposal-19"
 :created-at         0}
```

两个不同修改路径可以产生相同 Program 内容，因此 Revision ID 不等于 Program ID。

### 6.2 Program ID

Program ID 只由规范化程序语义内容和 Catalog ID 决定：

```clojure
{:program/id         "program:sha256:..."
 :catalog/id         "catalog:sha256:..."
 :definitions        {...}
 :wiring             {...}
 :resources          {...}
 :policies           {...}
 :tests              {...}}
```

父 Revision、作者、时间和诊断信息不进入 Program ID。

### 6.3 Build ID

Build ID 固定：

- Program ID。
- Compiler 版本。
- Catalog 版本。
- 目标平台。
- Adapter Contract Hash。
- 编译选项。

```clojure
{:build/id           "build:sha256:..."
 :program/id         "program:..."
 :compiler/version   "2"
 :target             :jvm-linux-x86_64
 :adapter-contracts  {...}}
```

### 6.4 Generation ID

Generation 是一次可原子发布的完整逻辑版本：

```clojure
{:generation/id      "generation-42"
 :build/id           "build:..."
 :manifest/root      "manifest:..."
 :fence              42}
```

相同 Build 可以建立多个 Generation，因为资源绑定、State Root 和环境不同。

### 6.5 Activation ID

Activation 是 Generation 中一个具体运行实例。一个 Generation 可包含多个 Activation，例如入口 Activation、Broker Activation 和按 Scope 分区的 Process Activation。

### 6.6 Operation、Transition 和 Borrower ID

所有边界操作必须有稳定 ID：

- `transition/id`
- `intent/id`
- `operation/id`
- `receipt/id`
- `recovery/id`
- `run/id`
- `command/id`
- `borrower/id`

网络重试使用稳定 Request Key 映射到同一个实体，不能重复创建语义对象。

---

## 7. Program、Catalog 与编译模型

### 7.1 Program Image

Program Image 是完整、不可变、内容寻址的程序描述。

```clojure
{:program/id      "program:sha256:..."
 :catalog/id      "catalog:sha256:..."

 :definitions
 {:planner
  {:kind          :process
   :requires      {:llm    :interface/llm-v1
                   :memory :interface/memory-v2}
   :provides      {:plan   :interface/plan-v1}
   :state-schema  :planner/state-v3
   :capabilities  #{:llm/request :memory/read}
   :handler
   '(fn [env state event]
      {:state    state
       :facts    []
       :commands []
       :outbox   []})}}

 :wiring
 {:planner/llm    :providers/default-llm
  :planner/memory :memory/session}

 :resources
 {:providers/default-llm
  {:type          :resource/llm-provider
   :config        {...}}}

 :scopes          {...}
 :policies        {...}
 :tests           {...}}
```

### 7.2 Catalog

Catalog 定义 Program Image 使用的语言和宿主契约：

```clojure
{:catalog/id        "catalog:sha256:..."
 :symbols           {...}
 :macros            {...}
 :node-types        {...}
 :schemas           {...}
 :folds             {...}
 :adapters          {...}
 :recovery-handlers {...}
 :compiler/version  "2"}
```

Catalog 自身可以版本化，但普通 Program 修改无权更改 Catalog。

### 7.3 Normalized IR

Normalized IR 是可信编译管线的结果：

```clojure
{:ir/program-id     "program:..."
 :ir/nodes          {...}
 :ir/edges          [...]
 :ir/roots          #{...}
 :ir/fact-plan      {...}
 :ir/resource-plan  {...}
 :ir/state-plan     {...}
 :ir/process-plan   {...}
 :ir/capability-plan {...}}
```

必须满足：

- Symbol 完全限定。
- 宏已展开。
- 默认值已显式化。
- Scope 和 Wiring 已解析。
- Capability 已计算。
- 依赖循环已检测。
- Interface Contract 已验证。
- Recovery Mode 已确定。
- Candidate Policy 已确定。
- 内容序列化稳定。

### 7.4 节点类型

| 节点类型 | 典型内容 | 运行时对象 |
|---|---|---|
| `:value` | 配置、纯函数、Prompt、策略 | 无 |
| `:fact-producer` | Tool、Route、Listener、Middleware 声明 | Contribution |
| `:reducer` | Session、Workflow、Agent State | State Root |
| `:process` | 队列消费者、Agent Loop、Scheduler | Managed Process |
| `:resource` | 连接、Socket、外部 Worker | Lease |
| `:switch` | HTTP 入口、函数路由、Broker | Stable Lease + Route Root |
| `:emission` | 邮件、支付、外部消息 | Outbox Record |
| `:legacy` | Cordis 风格命令式组件 | Managed Process + Recovery Token |

### 7.5 Component 的定位

Component 主要承担：

- 编辑边界。
- Owner 边界。
- 依赖声明边界。
- Capability 审核边界。
- 测试边界。
- 错误归属边界。

纯 Value 和 Fact Producer 不创建通用 Fiber。只有 Process 和 Resource 创建 Managed Instance。

---

## 8. COW Root 与 Root Store

### 8.1 Root 的基本模型

内核管理的版本化状态通过 Root 标识：

```clojure
{:root/id          "root:sha256:..."
 :root/type        :workspace
 :root/schema      :workspace/v2
 :root/content     {...}
 :root/parents     ["root:parent..."]}
```

Root Store 可以保存：

- Clojure 持久化值的序列化表示。
- Merkle DAG 节点。
- 内容寻址 Blob。
- 不可变目录 Manifest。
- Checkpoint。
- Fact Target Root。
- Policy Root。
- Wiring Root。

### 8.2 纯步骤自动捕获旧 Root

```clojure
(defn apply-pure-step [root step input]
  (let [next-root (step root input)]
    {:previous-root root
     :next-root     next-root}))
```

`previous-root` 由内核保存。组件只负责 `step`。

在 Candidate 分支中，旧 Root 不变。失败时让新 Root 不再可达即可。

### 8.3 文件和大型二进制数据

大型文件不全部保存在 JVM Heap 中。使用：

```text
内容寻址 Blob
+ 不可变目录树
+ Root Hash
```

示例：

```clojure
{:workspace/root "tree:sha256:..."
 :entries
 {"src/a.clj" {:type :blob :hash "blob:..."}
  "data"      {:type :tree :hash "tree:..."}}}
```

修改一个文件时，只创建：

- 新 Blob。
- 修改路径上的新目录节点。
- 新 Root。

未修改节点继续共享。

### 8.4 Root 发布

Root 只有在所属 Generation 发布后才对生产入口可见。Candidate Root 在私有 Namespace 中构建。

对需要暴露给其他进程的文件树，可以使用：

- 原子 Symlink 替换。
- Manifest Pointer。
- Mount Namespace。
- 对象存储版本指针。

物理发布动作仍是边界 Intent，不能只依赖内存 Root 切换。

### 8.5 Root GC

Root 只有在以下条件同时满足时才能回收：

- 没有 Generation Manifest 引用。
- 没有 Run、Command 或 Recovery Borrower 引用。
- 不在 Retention Window。
- 不被 Revision、Checkpoint 或审计策略保留。

Blob Store 使用 Mark-and-Sweep 或引用计数加周期性全量校验。

---

## 9. Contribution 与 Refold

### 9.1 Contribution

每个内部声明必须带稳定 Owner：

```clojure
{:contribution/id     [:tool :search]
 :contribution/owner  [:component :search-tools]
 :target              :tool-registry
 :value               {...}
 :order               {...}}
```

Owner 可以是 Program Component、Activation 或显式 Scope，具体由 Target Contract 决定。

### 9.2 Fold Contract

每个 Target 必须定义：

- 身份键。
- 空值。
- 输入 Schema。
- 稳定排序。
- 冲突检测。
- 合并规则。
- `before` 和 `after` 约束。
- 循环检测。
- 输出 Schema。
- Canonical Hash。
- 增量重算接口。

示例：

```clojure
{:target/id       :tool-registry
 :identity        :tool/id
 :conflict        :reject
 :fold            'kernel.fold/unique-map
 :incremental     'kernel.fold/unique-map-delta}
```

### 9.3 删除组件

```text
找到 Component Owner
→ 删除该 Owner 的 Contributions
→ 识别受影响 Target
→ 对受影响 Target 增量 Refold
→ 形成新 Target Roots
→ 构建新 Generation Manifest
```

这一流程保留其他组件的贡献。它解决了直接切回历史 Root 会同时删除后来合法修改的问题。

### 9.4 增量 Fold

COW 不会自动降低完整 Fold 的 CPU 成本。实现必须维护：

- Owner 到 Target 的反向索引。
- Target 到输入 Contribution 的索引。
- 每个 Target 的 Merkle Root。
- 子树内容哈希。
- Fold 中间结果缓存。
- Delta 应用和撤销。

核心测试条件：

```text
增量 Fold 的结果
=
对当前全部 Contributions 执行完整 Fold 的结果
```

### 9.5 非交换 Target

Middleware、Prompt Section 和有序 Handler Chain 可能顺序敏感。它们不依赖操作交换性，而依赖显式顺序约束和确定性 Fold。

发生以下情况时拒绝 Candidate：

- 排序循环。
- 相同唯一 ID 的重复提供。
- 不可解析的优先级冲突。
- 依赖缺失。
- Fold 输出不满足 Schema。

---

## 10. 统一恢复模型

所有状态变化必须归入以下恢复模式之一。

| 模式 | 适用对象 | 恢复方式 |
|---|---|---|
| `:refold` | Fact、Route、Tool、Policy、Wiring | 删除 Owner Contribution 后重新 Fold |
| `:restore-root` | Reducer State、Workspace、版本化文件树 | 选择旧 Root 或丢弃 Candidate Root |
| `:release` | Socket、Connection、Process、Timer、Lock | Adapter 执行结构化 Release Token |
| `:custom` | 特殊可逆边界操作 | 受信任 Handler 执行结构化逆操作 |
| `:compensate` | 已提交外部写入 | 执行应用定义的补偿 |
| `:retain` | 审计、订单、用户输入 | 组件删除后保留 |

### 10.1 `:refold`

不保存行为性逆函数。恢复证据是 Owner 和当前 Contribution 集合。

### 10.2 `:restore-root`

恢复证据是旧 Root ID：

```clojure
{:recovery/type      :restore-root
 :root/type          :workspace
 :previous-root      "tree:old"
 :candidate-root     "tree:new"}
```

在 Candidate 未发布时，通常只需丢弃新 Root。已发布 Generation 的回退通过选择旧 Generation Manifest 完成。

### 10.3 `:release`

资源获取返回 Lease 和结构化 Release Token：

```clojure
{:recovery/type      :release
 :adapter            :process
 :handler            :process/terminate
 :payload            {:process-id "process:18842"}
 :expected-version   7
 :fence              42}
```

### 10.4 `:custom`

少量特殊操作可以由受信任作者提供逆逻辑。生产格式必须是代码身份加数据：

```clojure
{:recovery/type      :custom
 :handler
 {:catalog/id        "catalog:17"
  :symbol            my.adapter/restore-object
  :version           "3"}
 :payload
 {:object-id         "object-42"
  :expected-current  "sha256:new"
  :restore-to        "sha256:old"}
 :fence              42}
```

要求：

- Handler 已登记在 Catalog。
- Handler 版本固定。
- Payload 可序列化。
- 操作幂等。
- 有所有权和版本检查。
- 不能通过 Token 调用任意宿主 Symbol。

开发模式可以允许进程内闭包，但必须标记 `:ephemeral`。进程崩溃后不承诺继续执行该闭包。

### 10.5 `:compensate`

```clojure
{:recovery/type      :compensate
 :operation          :payment/refund
 :original-operation "payment:123"
 :payload            {...}}
```

补偿只达到应用定义的业务状态。邮件已被阅读、支付已触发其他流程时，无法恢复到“从未发生”。

### 10.6 `:retain`

适用于：

- 审计日志。
- 用户输入。
- 订单和支付事实。
- 已确认的消息历史。
- 不应随代码回退删除的数据。

### 10.7 Recovery Graph

恢复顺序使用不可变依赖图：

```clojure
{:recovery/graph
 {"callback-H" #{"connection-C"}
  "connection-C" #{"process-P"}
  "process-P" #{}}}
```

边表示前者必须先恢复。执行使用反向拓扑顺序。独立节点可以并行。

同一线性操作链默认产生 LIFO 边。Provider 和 Consumer 的资源依赖产生显式图边。


---

## 11. Transition、Intent、Receipt 与 Journal

### 11.1 Transition

一次 Candidate Build、Cutover、Rollback 或 Cleanup 表示为 Transition：

```clojure
{:transition/id          "tx-42"
 :transition/type        :generation/build
 :status                 :applying
 :base-generation        "generation-41"
 :candidate-generation   "generation-42"

 :roots
 {:program-root          "program:..."
  :fact-root             "facts:..."
  :workspace-root        "tree:..."
  :policy-root           "policy:..."}

 :intent-ids             #{"intent-db" "intent-worker"}
 :recovery-graph         {...}
 :failure                nil}
```

状态机：

```text
:planned
→ :applying
→ :ready
→ :committing
→ :committed

失败路径：
:planned / :applying / :ready / :committing
→ :aborting
→ :aborted

无法自动清理：
→ :recovery-failed
→ :manual-reconciliation
```

### 11.2 Intent

Intent 是已授权、待执行的边界操作：

```clojure
{:intent/id          "intent-92"
 :operation/id       "operation-92"
 :transition/id      "tx-42"
 :generation/id      "generation-42"
 :activation/id      "activation-42"
 :grant/id           "grant-42"
 :domain             :candidate

 :adapter            :filesystem
 :operation          :write
 :idempotency-key    "tx-42:intent-92"
 :payload            {...}
 :recovery-policy    :required
 :status             :pending}
```

### 11.3 Receipt

Receipt 是 Adapter 对 Intent 的观察结果：

```clojure
{:receipt/id          "receipt-92"
 :intent/id           "intent-92"
 :operation/id        "operation-92"
 :status              :succeeded
 :external-ref        "file-version:7"
 :observed-version    7
 :result              {...}
 :recovery-token      {...}
 :completed-at        0}
```

Receipt 必须作为 Event 进入 Journal，随后由 `evolve` 合入 Kernel State。

### 11.4 Durable-before-effect

外部执行器只消费 Kernel State 中已持久化且状态为 `:pending` 的 Intent。

```text
Intent Event 持久化
→ Dispatcher 领取
→ Adapter 执行
→ Receipt Event 持久化
→ Transition 继续
```

### 11.5 崩溃窗口

#### Intent 未持久化

没有边界操作。重启后不处理。

#### Intent 已持久化，尚未执行

重启后重新分派。Idempotency Key 保证重复安全。

#### 外部操作已执行，Receipt 未持久化

Adapter 执行 `reconcile!`：

```text
确认未发生 → 重新执行
确认已成功 → 重建 Receipt 和 Recovery Token
确认部分成功 → 生成恢复计划或冲突
无法判断 → manual-reconciliation
```

#### Receipt 已持久化，Transition 未提交

重放 Journal 后继续剩余步骤，或者进入 Aborting 并执行 Recovery Graph。

### 11.6 Adapter 基础协议

```clojure
(defprotocol BoundaryAdapter
  (execute!   [adapter intent])
  (reconcile! [adapter intent])
  (recover!   [adapter recovery-token])
  (inspect!   [adapter external-ref]))
```

所有方法返回结构化数据，不直接修改 Kernel State。

### 11.7 Event Schema

关键事件包括：

```text
:transition/planned
:transition/status-changed
:intent/created
:intent/dispatched
:receipt/recorded
:recovery/planned
:recovery/completed
:generation/ready
:generation/activated
:generation/draining
:generation/revoked
:run/begun
:run/completed
:command/issued
:command/completed
:borrower/created
:borrower/released
:lease/acquired
:lease/released
:outbox/committed
```

Event 必须版本化。旧 Event Schema 的解释由固定 Kernel Schema Version 决定。


### 11.8 Event Batch 与去重

一次 `decide` 产生的 Events 作为一个 Journal Batch 原子追加：

```clojure
{:batch/id           "batch-991"
 :request-key        "request-991"
 :expected-offset    1832
 :events             [...]}
```

要求：

- 相同 Request Key 只提交一次语义结果。
- Offset 不匹配时重新运行 `decide`。
- Event ID 全局唯一。
- 重放时按 Batch 内顺序 Fold。
- Batch 部分写入不能对读者可见。

### 11.9 Journal Compaction

Journal 不永久保留所有热路径细节。可以在满足审计要求后执行：

- Checkpoint。
- 已完成 Borrower 压缩。
- 已释放 Lease 的摘要化。
- 已完成 Transition 的归档。
- 大型 Receipt Payload 移入 Blob Store。

Compaction 不能删除：

- Active 和 Retained Generation 所需事件。
- 未完成 Intent 和 Recovery。
- Outbox 审计链。
- Recovery Token 的解释依据。
- 法规或应用要求保留的历史。


---

## 12. Candidate 能力域与 Effect 中介

### 12.1 Capability Grant

```clojure
{:grant/id          "grant-42"
 :generation/id     "generation-42"
 :activation/id     "activation-42"
 :domain            :candidate
 :operations        #{:filesystem/read :filesystem/write}
 :constraints
 {:read-roots       #{"workspace:base"}
  :write-roots      #{"workspace:candidate"}
  :network-domains  #{}}
 :fence             42
 :status            :active}
```

Intent 只引用 `grant/id`。可信中介查找真实 Grant。伪造 ID 不获得权限。

### 12.2 Candidate Policy

每个 Adapter Operation 必须声明 Candidate 行为：

| Policy | Candidate 行为 |
|---|---|
| `:pure` | 纯计算，不访问宿主状态 |
| `:read-only` | 只读取审核过的数据 |
| `:overlay` | 写入 Candidate 私有 COW Root |
| `:ephemeral` | 创建临时 Namespace、数据库或进程 |
| `:shadow` | 使用生产输入副本，不提交生产输出 |
| `:recoverable` | 允许执行，成功必须返回 Recovery Token |
| `:emission` | 只写模拟 Outbox，不执行真实提交 |
| `:production-only` | Candidate 阶段拒绝 |

没有声明 Policy 的操作默认拒绝。

### 12.3 组件可见对象

普通组件可以获得：

- 不可变配置。
- 词法绑定的纯函数接口。
- Opaque Resource ID。
- Capability 描述。
- Run Context。
- Activation 和 Generation ID。
- 纯数据输入。

普通组件不能获得：

- JDBC Connection。
- Socket。
- Process 对象。
- Executor。
- 全局 Atom、Ref 或 Agent。
- Java 可变集合。
- Adapter 实例。
- 生产凭证原文。

### 12.4 中介完整性

以下行为必须被静态或运行时拒绝：

- Java Interop。
- 任意 `eval`。
- 动态加载宿主 Namespace。
- 直接调用 `clojure.java.io`、`java.net` 或进程 API。
- 修改 Var Root。
- 访问未声明环境变量。
- 将宿主 Handle 放入 Reducer State。
- 在 Lazy Sequence 中延迟执行边界操作。

### 12.5 执行边界

建议组合：

- 小型 Clojure 解释器（Small Clojure Interpreter, SCI）限制语言表面。
- 独立 JVM Worker 隔离 Namespace、线程和内存。
- 容器或操作系统沙箱限制 CPU、内存、文件和网络。

SCI 单独不构成完整安全边界。

---

## 13. Generation 与 Activation

### 13.1 Generation Manifest

Generation Manifest 是原子发布对象：

```clojure
{:generation/id       "generation-42"
 :generation/status   :ready
 :fence               42

 :program/id          "program:..."
 :build/id            "build:..."

 :entrypoint-root     "entrypoints:..."
 :fact-root           "facts:..."
 :workspace-root      "tree:..."
 :policy-root         "policy:..."
 :binding-root        "bindings:..."
 :state-roots         {:planner "state:..."}

 :activation-ids      #{"activation-42"}
 :lease-ids           #{"lease-db-7" "lease-http-2"}
 :process-ids         #{"process-consumer-4"}
 :state-plan          {...}
 :handoff-plan        {...}}
```

### 13.2 Activation

Activation 是具体运行实例：

```clojure
{:activation/id       "activation-42"
 :generation/id       "generation-42"
 :kind                :entrypoint
 :status              :ready
 :entrypoints         {...}
 :bindings            {...}
 :committed-view      {...}
 :failure             nil}
```

### 13.3 Generation 生命周期

```text
:candidate
→ :ready
→ :active
→ :draining
→ :retained
→ :released
```

异常状态：

```text
:failed
:revoked
:release-failed
```

### 13.4 Candidate Build

```text
Program + Catalog
→ Normalized IR
→ Build Artifact
→ 纯 Roots
→ Candidate Grants
→ Resource Intents
→ Receipts 与 Lease
→ Candidate Activation
→ Candidate Tests
→ Generation Ready
```

### 13.5 原子 Cutover

发布一个事件：

```clojure
{:event/type          :generation/activated
 :new-generation      "generation-42"
 :previous-generation "generation-41"
 :transition/id       "tx-42"}
```

`evolve` 同时完成：

- `generation-42` 变为 `:active`。
- `generation-41` 变为 `:draining`。
- `:active-generation` 指向 `generation-42`。
- 更新 Fence。
- 停止旧 Generation 接受新 Run。

### 13.6 Fast Rollback

旧 Generation 仍处于 Retained Window 时，发布新的 `:generation/activated` Event，重新选择旧 Generation。

回退不删除：

- Journal。
- Revision DAG。
- 已完成 Run。
- 已提交 Outbox。
- Shared Durable State。

### 13.7 Rebuild Rollback

旧 Generation 已释放时：

```text
历史 Program ID
→ 重建 Build 或复用 Build Artifact
→ 获取新 Lease
→ 验证关键入口
→ 建立新 Generation
→ 原子激活
```

---

## 14. Run Acquire 与 Borrow Graph

### 14.1 Borrower Record

Borrower 是资源存活的权威记录：

```clojure
{:borrower/id        [:run "run-17"]
 :borrower/type      :run
 :generation/id      "generation-42"
 :activation/id      "activation-42"
 :lease-ids          #{"lease-db-7"}
 :parent             nil
 :status             :live}
```

### 14.2 Borrower 类型

- `:run`
- `:child-run`
- `:command`
- `:stream`
- `:process`
- `:recovery`
- `:outbox-commit`
- `:migration`

### 14.3 原子 Begin Run

Coordinator 处理 Begin Run：

1. 读取当前 Active Generation。
2. 验证其状态允许新 Run。
3. 分配 Run ID。
4. 解析入口和必需 Lease。
5. 持久化一个 `:run/begun` Event。
6. Event 同时创建 Run 与 Borrower。
7. 持久化成功后返回 Run Context。

```clojure
{:event/type        :run/begun
 :request-key       "request-991"
 :run/id            "run-17"
 :generation/id     "generation-42"
 :activation/id     "activation-42"
 :lease-ids         #{"lease-db-7"}}
```

这个 Event 是线性化点。Run 要么属于旧 Generation，要么属于新 Generation。

### 14.4 子 Run

子 Run 默认继承父 Run 的精确 Generation。显式升级只能发生在应用声明的安全边界，并创建新的 Run。

### 14.5 Command Borrower

Command 执行前持久化：

```clojure
{:event/type        :command/issued
 :command/id        "cmd-81"
 :run/id            "run-17"
 :generation/id     "generation-42"
 :lease-ids         #{"lease-db-7"}}
```

Command 完成后删除 Command Borrower。Run 已结束但 Command 未结束时，Command Borrower 继续保护 Generation 和 Lease。

### 14.6 Stream Borrower

流式响应在结束、取消或超时前保持 Borrower。客户端断开必须产生显式 Stream Closed Event。

### 14.7 派生索引

```clojure
{:borrow-index
 {"generation-42" #{[:run "run-17"] [:command "cmd-81"]}
  "lease-db-7"    #{[:run "run-17"] [:command "cmd-81"]}}}
```

Borrow Index 由 `evolve` 更新，可从 Borrower Records 全量重建。数字计数不是权威来源。

### 14.8 Releasable Predicate

```clojure
(defn releasable? [state resource-id]
  (and (not (active-resource? state resource-id))
       (empty? (borrowers-of state resource-id))
       (empty? (dependents-of state resource-id))
       (not (recovery-in-progress? state resource-id))))
```

发现可释放后，纯函数生成 Release Intent。Adapter 不自行删除 Lease Record。

---

## 15. Lease 与边界资源

### 15.1 Lease

```clojure
{:lease/id            "lease-db-7"
 :lease/type          :database/pool
 :adapter             :database
 :spec-hash           "sha256:..."
 :share-key           [:database "main" :contract-v2]
 :contract-hash       "sha256:contract..."
 :owner-generations   #{"generation-41" "generation-42"}
 :state               :ready
 :external-ref        "pool:7"
 :recovery-token      {...}
 :fence               42
 :error               nil}
```

宿主 Handle 不进入 Kernel State。Kernel State 只保存 `external-ref` 和可持久化 Token。Executor 进程维护本地 Handle Cache。

### 15.2 Lease 状态

```text
:requested
→ :preparing
→ :ready
→ :draining
→ :releasing
→ :released
```

异常状态：

```text
:degraded
:failed
:release-failed
:orphaned
```

### 15.3 资源复用

新 Generation 复用旧 Lease 的条件由 Adapter Contract 决定：

- Spec Hash 兼容。
- Contract Hash 兼容。
- Share Key 相同。
- 允许跨 Generation 共享。
- Capability 和数据隔离规则兼容。
- Fence 规则允许。

仅比较 Resource Spec 相等不足。

### 15.4 Observational Equivalence

Adapter 需要定义资源的可观察等价：

```clojure
(equivalent? adapter lease-a lease-b observation-contract)
```

数据库连接池可以忽略 Socket 身份，但必须保持：

- 相同逻辑数据库。
- 相同权限。
- 相同事务语义。
- 相同接口契约。
- 健康检查通过。

### 15.5 Release

释放条件满足后：

```text
生成 Release Intent
→ Adapter recover! 或 execute!
→ Receipt
→ Lease :released
→ 删除本地 Handle Cache
```

Release 失败时保留 Lease Record，进入重试或人工 Reconciliation。


---

## 16. Provider、Consumer 与空间可组合性

### 16.1 依赖声明

```clojure
{:requires
 {:llm      {:interface :interface/llm-v1
             :selection :one}
  :tools    {:interface :interface/tool-v2
             :selection :many}
  :models   {:interface :interface/model-v3
             :selection :broker}}}
```

### 16.2 Wiring

基础内核要求编译结果中的 Wiring 显式：

```clojure
{:wiring
 {:planner/llm      :providers/default-llm
  :planner/tools    #{:tools/search :tools/calc}
  :planner/models   :brokers/model-router}}
```

自动发现可以作为 Catalog 扩展，但最终必须生成显式边和稳定 Hash。

### 16.3 Committed Binding

Activation 构建时固定：

- Provider Identity。
- Interface Contract。
- Scope Resolution。
- Lease ID 或 Broker ID。
- Capability Policy。

旧 Run 使用旧 Activation 的 Committed Binding。新 Generation 不改变旧闭包或旧 Binding Root。

### 16.4 Withdrawal Ordering

Provider 退出顺序：

1. Provider 标记为 Draining，不再进入新 Generation 或新 Run 的解析结果。
2. 已绑定 Consumer 保留旧 Committed Binding。
3. Consumer Process 停止接收新任务。
4. Consumer 的 Drain、Command 和 Recovery 继续借用 Provider Lease。
5. Consumer Borrower 全部释放。
6. Provider Lease 才能进入 Release。

Borrow Graph 显式表示：

```text
Consumer Process → Provider Lease
Consumer Recovery → Provider Lease
Run → Consumer Activation
Command → Provider Lease
```

### 16.5 运行期 Provider 失效

Lease Supervisor 将健康变化写成事件：

```clojure
{:event/type      :lease/health-changed
 :lease/id        "lease-db-7"
 :from            :ready
 :to              :degraded
 :reason          {...}}
```

可选响应：

- 暂停依赖该 Lease 的新 Run。
- Broker 切换后端 Root。
- 原地重连并创建新 Lease Generation。
- 构建替代 Generation。
- 回退到旧 Generation。
- Revoke 受影响 Capability。

响应策略由 Resource Contract 和 Application Policy 决定。

### 16.6 Stable Broker

高频变化的 Provider 应放在稳定 Broker 后面：

```text
Consumer → Stable Broker Lease → Provider Route Root
```

Provider 增删只产生新 Route Root。Consumer Binding 不变。

Broker 支持：

- Round-robin。
- Least-loaded。
- 权重路由。
- Canary。
- Rolling Update。
- 显式目标。
- 跨进程 RPC Provider。

Broker Route Root 也使用 COW，并由 Run 或 Command 固定其版本。

### 16.7 Scope

Scope 使用不可变路径：

```clojure
[:global]
[:tenant "a"]
[:tenant "a" :session "s1"]
```

解析策略：

- `:exact`
- `:nearest`
- `:global-only`
- `:explicit`

Scope Resolution 在 Build 时物化为 Binding Root。高频动态 Session Instance 可以由受控 Instance Manager 创建独立 Activation 或 Process Record。

### 16.8 Capability Interception

Capability Policy 沿 Scope 合并：

```clojure
{:filesystem
 {:read-roots  #{"workspace:session"}
  :write-roots #{"workspace:tmp"}}
 :network
 {:domains     #{"api.example.com"}}}
```

外层约束只能收紧权限。Policy Root 是 Generation Manifest 的组成部分。


### 16.9 Interface Identity 与版本兼容

依赖 Key 不能只使用短名称。建议使用：

```clojure
{:interface/id        [:org.example.llm :completion]
 :interface/version   3
 :schema-hash         "sha256:..."
 :behavior-contract   "contract:..."}
```

Build 时至少检查：

- Namespace 无冲突。
- Provider 输出 Schema 覆盖 Consumer 需求。
- Operation Signature 兼容。
- Effect 和 Capability Contract 兼容。
- 版本范围满足。

行为兼容无法仅靠结构类型完整判断。需要 Contract Test、Sealed Test 和显式版本策略。

### 16.10 Provider Totality

Provider 声明 `:provides` 后，Generation 进入 Ready 前必须完成对应 Binding 或 Contribution。可选 Provider 必须在接口中显式标记 Optional。

这避免 Program 声明和运行时实际提供内容不一致。

### 16.11 依赖循环

静态依赖图中的非法循环在 Build 阶段拒绝。常见处理方式：

- 将双向关系拆成两个 Integration Component。
- 引入 Stable Broker。
- 将一方改为 Event 或 Command，而非同步依赖。
- 将必须共同启停的资源声明为 Lifecycle Group。

Lifecycle Group 使用专用 Prepare、Health、Drain 和 Recovery Contract，不能通过普通单节点顺序隐式处理。


---

## 17. Managed Process

### 17.1 Process 状态机

```text
:planned
→ :starting
→ :running
→ :draining
→ :stopping
→ :stopped
```

异常状态：

```text
:failed
:revoked
:orphaned
```

### 17.2 Process Record

```clojure
{:process/id          "process-consumer-4"
 :generation/id       "generation-42"
 :activation/id       "activation-42"
 :process/type        :queue-consumer
 :status              :running
 :handoff-mode        :exclusive-fenced
 :lease-ids           #{"lease-queue-1"}
 :in-flight           #{"task-1" "task-2"}
 :fence               42
 :external-ref        "worker:18842"}
```

### 17.3 Handoff Mode

| 模式 | 语义 |
|---|---|
| `:overlap-safe` | 新旧两代可同时运行 |
| `:exclusive-fenced` | 新代取得更高 Fence 后，旧代写入失效 |
| `:stop-then-start` | 先停旧代，再启新代 |
| `:start-then-drain` | 新代 Ready 后，旧代停止接收新任务 |
| `:manual` | 应用 Adapter 提供专用交接协议 |

### 17.4 Drain

Drain 必须定义：

- 停止接受新任务的时点。
- In-flight Task 的归属。
- 子 Command 和 Stream Borrower。
- 最大等待时间。
- 可取消任务的 Cancel Intent。
- 不可取消任务的迟到结果策略。
- 超时后的 Revoke 或 Manual 状态。

### 17.5 长期 Agent Run

长期 Run 可以：

- 全程固定一个 Generation。
- 在显式 Checkpoint 结束旧 Run，创建继承状态的新 Run。
- 使用应用定义的 State Migration。

不得在任意函数调用中间替换 Generation。

### 17.6 动态实例

按 Session、Tenant 或任务动态创建的实例表示为：

- Process Record。
- Activation-local State Root。
- 显式 Parent Borrower。
- 固定 Program 和 Catalog ID。

父实例结束时，内核按 Borrow Graph 关闭子实例。动态实例不能绕过 Program、Capability 和 Recovery Contract。

---

## 18. Command、Reducer 与异步结果

### 18.1 纯 Reducer

```clojure
(fn [state coeffects event]
  {:state     next-state
   :facts     [...]
   :commands  [...]
   :outbox    [...]})
```

要求：

- Reducer 保持纯函数。
- State 是持久化值或 Root ID。
- 外部读取结果通过 Event 输入。
- Command 只包含数据。
- 不在 Reducer 中启动 Future、线程或 I/O。

### 18.2 Command

```clojure
{:command/id       "cmd-81"
 :command/type     :filesystem/read
 :run/id           "run-17"
 :generation/id    "generation-42"
 :activation/id    "activation-42"
 :grant/id         "grant-42"
 :payload          {...}
 :idempotency-key  "run-17:step-4"
 :status           :pending}
```

### 18.3 Command 执行

```text
Reducer 返回 Command
→ Coordinator 持久化 command/issued
→ 创建 Command Borrower
→ 转换为 Intent
→ Adapter 执行
→ Receipt
→ command/completed
→ Reducer 接收结果 Event
→ 删除 Command Borrower
```

### 18.4 迟到结果

目标 Run 已完成或被取消时：

- 普通值进入 Audit，不写入新 Run State。
- 新资源必须登记为 Lease，再立即 Release 或转交。
- 外部 Emission Receipt 进入 Outbox 审计。
- 旧 Generation 已 Revoke 时，结果不能产生新外部 Command。

### 18.5 随机性与时间

随机数、当前时间和模型输出必须作为 Coeffect 或 Receipt 输入。

Replay 需要保存：

- 时间值。
- 随机种子或随机结果。
- 模型请求和实际响应。
- 外部读取结果。
- Command 重试次数。
- 超时和取消事件。

---

## 19. Outbox 与外部 Emission

### 19.1 Outbox Record

```clojure
{:outbox/id          "out-12"
 :run/id             "run-17"
 :generation/id      "generation-42"
 :type               :email/send
 :payload            {...}
 :idempotency-key    "run-17:email-1"
 :commit-policy      :after-state-commit
 :compensation       nil
 :status             :pending}
```

### 19.2 Candidate 行为

Candidate Outbox 进入模拟 Sink。不会调用真实邮件、支付或消息系统。

### 19.3 Production Commit

```text
Outbox Record 已持久化
→ Commit Policy 满足
→ 创建 Outbox Commit Borrower
→ 持久化 Commit Intent
→ 外部系统执行
→ Receipt
→ Outbox :committed
→ 释放 Borrower
```

### 19.4 幂等与查询

Adapter 应优先支持：

- Idempotency Key。
- Operation Status Query。
- External Reference。
- Duplicate Detection。
- Reconcile。

### 19.5 补偿

补偿是新的业务操作，不删除原始操作历史。示例：

- 退款。
- 发送更正邮件。
- 删除已发布对象。
- 追加反向会计记录。

补偿失败需要独立状态和重试，不把原 Outbox 伪装为未发生。

---

## 20. State Plan 与数据版本

### 20.1 State Mode

每个状态域必须声明：

| Mode | 语义 |
|---|---|
| `:derived` | 从 Contributions 或权威输入重新派生 |
| `:activation-local` | Generation 释放后可丢弃 |
| `:versioned` | 由 COW Root 保存多个版本 |
| `:shared-compatible` | 新旧 Generation 可按同一 Schema 并发访问 |
| `:migrate` | 发布前或发布中执行 Schema Migration |
| `:retain` | 代码回退不删除数据 |

### 20.2 State Plan

```clojure
{:state/domain       :session-memory
 :mode               :versioned
 :schema             :memory/v3
 :read-compat        #{:memory/v2 :memory/v3}
 :write-compat       #{:memory/v3}
 :migration          :migration/v2-to-v3
 :rollback-policy    :read-newer
 :fencing            :required}
```

### 20.3 多版本并发写入

A1 和 A2 同时存在时，需要明确：

- 是否允许同时写。
- 哪个 Generation 拥有 Writer Fence。
- 旧 Run 的迟到写入如何处理。
- 是否使用双写。
- 是否使用事件水位。
- 回退后能否读取新版本写入的数据。

### 20.4 Migration

```clojure
{:migration/id       :memory/v2-to-v3
 :from               :memory/v2
 :to                 :memory/v3
 :form               '(fn [old] ...)
 :mode               :pure-root
 :tests              [...]}
```

要求：

- 纯函数优先。
- 旧 Root 不覆盖。
- Candidate 中执行。
- Migration 结果内容寻址。
- 失败不影响 Active Generation。
- 边界 Migration 使用 Intent 和 Recovery Token。

### 20.5 Checkpoint 与 Event Log

应用状态可以记录：

```clojure
{:checkpoint/id      "state-checkpoint:..."
 :state/root         "state:..."
 :event/offset       1832
 :program/id         "program:..."
 :schema             :memory/v3}
```

程序回退、State Root 回退和 Event Offset 回退是不同操作，不能用一个指针隐式完成。


---

## 21. Code-as-Data 编译管线

```text
文本、EDN 或结构化 Patch
→ Reader
→ 受限宏展开
→ Surface AST
→ 规范化
→ Schema、依赖和 Capability 验证
→ Normalized IR
→ 内容哈希
→ Build Artifact
→ Candidate Generation Plan
```

### 21.1 Reader

默认拒绝：

- Reader Eval。
- 未登记 Tagged Literal。
- 任意 Java 构造和静态方法。
- Reader 阶段文件、网络和进程操作。
- 依赖宿主 Namespace 当前状态的解析。

### 21.2 宏

- 默认只允许 Catalog 中固定的宏。
- 宏展开在受限环境运行。
- 宏不得读取时间、随机数、文件或网络。
- 宏展开结果参与 Program 语义哈希。
- Catalog 升级可能改变宏语义，因此需要高权限流程。

普通 Agent 是否可以定义局部宏属于后续扩展。第一版不允许。

### 21.3 Canonicalization

规范化至少处理：

- Symbol 完全限定。
- Map 和 Set 的稳定序列化。
- 数字、Ratio、BigInt 和浮点表示。
- 默认值显式化。
- 非语义 Metadata 删除。
- Tagged Literal 规范化。
- Source Location 与语义内容分离。
- Unicode 和字符串编码固定。

Canonical Format 必须跨 JVM 小版本稳定，或显式将 Canonicalizer Version 纳入 Program ID。

### 21.4 静态验证

- 所有引用存在。
- Interface Contract 兼容。
- Wiring 无歧义。
- Scope Resolution 成功。
- 依赖图无禁止循环。
- Capability 不超过上层 Policy。
- State Mode 完整。
- Recovery Mode 完整。
- Resource Type 有 Adapter。
- Candidate Policy 已登记。
- Fold Target Contract 完整。
- 修改未触碰受保护对象。

### 21.5 编译

可选执行方式：

1. SCI 独立 Context。
2. 独立 JVM Worker 加受限入口。
3. AOT 编译到独立 Artifact。
4. 容器化 Worker。

Program 中的函数引用进入 Build Artifact，不写入宿主全局 Var。

### 21.6 Lazy Value

跨 Activation 边界的数据应及时实现化。Lazy Sequence 可能：

- 延迟执行到 Cutover 之后。
- 长期持有旧 Root。
- 在不正确的 Capability Context 中执行。

规则：

- Program Image 和 Kernel State 不保存未实现化 Lazy Sequence。
- 跨 Worker 边界只传序列化值。
- Stream 使用显式 Stream Borrower，不使用普通 Lazy Sequence 表示长期 I/O。

### 21.7 Transient

Transient 只作为局部 Fold 优化。发布前必须转回 Persistent Value。Transient 不得跨线程、跨 Event 或进入 Root Store。

---

## 22. Agent 自修改协议

Agent 是 Proposal 生产者，不是可信内核的一部分。

```text
轨迹、指标和错误
→ Agent 读取 Program、Catalog 和允许的 API
→ 生成结构化 Patch
→ 构造 Candidate Program
→ 编译与静态验证
→ Candidate Generation
→ 历史 Replay、Sealed Test 和 Shadow Run
→ 接受、拒绝或人工审查
```

### 22.1 Proposal

```clojure
{:proposal/id          "proposal-19"
 :base-revision        "revision-18"
 :candidate-revision   "revision-19"
 :base-program         "program-18"
 :candidate-program    "program-19"
 :patch                [...]
 :author               {:type :agent :id "agent-7"}
 :hypothesis           "..."
 :dependency-delta     {...}
 :capability-delta     {...}
 :state-delta          {...}
 :tests                {...}
 :metrics              {...}
 :decision             :pending}
```

### 22.2 Patch

```clojure
{:op              :replace
 :path            [:definitions :planner :handler]
 :expected-hash   "sha256:old"
 :value           '(fn [env state event] ...)}
```

`expected-hash` 防止把基于陈旧 Program 的 Patch 静默应用到新版本。

### 22.3 Agent 可修改范围

默认允许：

- 业务组件 Form。
- Wiring。
- Tool、Prompt 和 Policy。
- Reducer。
- 资源配置中的受限字段。
- Candidate Test。

默认禁止：

- Reader。
- Canonicalizer。
- Journal。
- `decide` 和 `evolve` 内核实现。
- Active Generation 控制器。
- Capability Mediator。
- Sandbox。
- Recovery Handler Registry。
- Sealed Evaluator。
- 生产指标定义。
- Outbox Committer。

### 22.4 机器可读反馈

内核向 Agent 提供：

- 当前 Program 和 Revision DAG。
- Catalog 和允许 Form。
- Component Schema。
- 依赖图和 Scope。
- Capability 列表。
- Recovery Mode 要求。
- 结构化编译错误。
- Candidate Transition 状态。
- 测试和评估结果。
- 历史 Proposal。

这些接口从运行时使用的同一份 Catalog 和 Schema 生成。

---

## 23. 故障与崩溃恢复

### 23.1 Reader、Normalize 或 Compile 失败

- 不创建 Candidate Generation。
- 不产生边界 Intent。
- Active Generation 不变。
- 保存结构化错误和 Proposal 状态。

### 23.2 Refold 失败

发生冲突、排序循环或 Schema 错误时：

- Candidate Transition 进入 `:aborting`。
- 新 Root 变为不可达。
- 已创建边界资源按 Recovery Graph 清理。
- Active Generation 不变。

### 23.3 Resource Prepare 失败

- 记录失败 Receipt。
- Transition 停止创建后续依赖资源。
- 对已成功资源生成 Recovery Intent。
- 清理完成后 Transition `:aborted`。

### 23.4 Candidate Test 失败

- Candidate Generation 标记 `:failed`。
- Candidate Outbox 丢弃。
- Ephemeral Process 停止。
- 可复用共享 Lease 只移除 Candidate Owner，不关闭生产 Owner。

### 23.5 Cutover 前崩溃

Journal 重放后：

- Active Generation 仍是旧值。
- Candidate Transition 根据状态继续或 Aborting。
- Pending Intent 执行 Reconcile。

### 23.6 Cutover 事件已持久化后崩溃

重放后新 Generation 仍为 Active。旧 Generation 为 Draining。无需猜测 Cutover 是否发生。

### 23.7 外部操作成功、Receipt 丢失

Adapter 通过 Operation ID 和 Idempotency Key 查询。无法查询时进入 Manual Reconciliation，不能假装操作未发生。

### 23.8 Release 失败

- Lease 保持 `:release-failed`。
- Recovery Borrower 保持存活。
- 重试采用退避和上限。
- 达到阈值后报警并进入人工处理。
- 不删除审计记录。

### 23.9 Worker 崩溃

- Worker 进程拥有的 Ephemeral OS 资源由操作系统回收。
- Kernel State 中对应 Process 和 Intent 进入 Reconcile。
- 稳定外部资源根据 Token 重新连接或释放。
- Worker 本地 Handle Cache 不是权威状态。

### 23.10 Coordinator 崩溃

新 Coordinator：

1. 读取 Checkpoint。
2. 重放 Journal。
3. 重建 Borrow Index 和 Pending Intent Queue。
4. 恢复 Active Generation。
5. Reconcile Pending Intent。
6. 检查 Orphan Lease 和 Process。
7. 继续 Draining、Recovery 和 Outbox Commit。

### 23.11 Storage 故障

Journal Append 失败时，不执行后续边界操作。已分派操作必须已经有 Durable Intent，因此可以在存储恢复后 Reconcile。

---

## 24. Drain、Revoke 与 Fencing

### 24.1 Drain

Drain 用于正常升级：

- 停止新 Run。
- 停止新任务进入旧 Process。
- 保留旧 Committed Binding。
- 等待 Borrower 归零。
- 超时后按 Policy 继续等待、取消或升级为 Revoke。

### 24.2 Revoke

Revoke 用于：

- 凭证泄漏。
- 危险工具。
- 恶意候选。
- Provider 被攻陷。
- 严重数据错误。

Revoke 后：

- 新 Command 拒绝。
- 可取消任务产生 Cancel Intent。
- 迟到结果只进入审计和清理。
- 旧 Capability Grant 失效。
- 支持 Fence 的外部写入被拒绝。

### 24.3 Fence

Generation、Lease、Process 和 Grant 都携带递增 Fence：

```clojure
{:generation/id "generation-42"
 :fence         42}
```

Intent 携带相同 Fence。Adapter 执行前验证：

- Generation 状态。
- Borrower 是否存在。
- Grant 是否 Active。
- Fence 是否匹配。
- Operation 是否仍允许。

### 24.4 原始 Handle 禁止外泄

Revoke 有效的前提是所有边界调用都经过中介。组件若持有原始 Connection 或 Socket，旧闭包仍可绕过 Fence。因此原始 Handle 不进入组件环境。

---

## 25. 安全边界

### 25.1 可信计算基

必须保持较小：

- Reader 和 Canonicalizer。
- Catalog Validator。
- Journal Store。
- `decide` 和 `evolve`。
- Coordinator。
- Capability Mediator。
- Intent Dispatcher。
- Recovery Handler Registry。
- Generation Cutover。
- Borrow Graph 和 Lease Manager。
- Outbox Committer。
- Sandbox Bridge。

### 25.2 语言边界

候选代码默认禁止：

- Java Interop。
- 任意 `eval`。
- 动态 Namespace 加载。
- 宿主 Var 和 Atom。
- 直接文件、网络和进程 API。
- 反射访问宿主对象。

### 25.3 进程边界

不可信代码使用独立 Worker 或容器。限制：

- CPU。
- 内存。
- Wall-clock Timeout。
- 文件系统视图。
- 网络域名。
- 进程数量。
- 输出大小。

### 25.4 数据边界

传入 Worker 的数据必须：

- 可序列化。
- 通过 Schema。
- 不包含宿主 Handle。
- 不包含不必要凭证。
- 绑定 Generation、Run 和 Grant ID。

### 25.5 Recovery Handler 权限

Recovery Handler 具有较高权限。必须：

- 固定 Catalog ID 和版本。
- 审核操作范围。
- 限制到 Token 指定对象。
- 记录每次执行。
- 支持幂等和版本检查。



### 25.6 Inspector View

Inspector 从 Kernel State 派生以下只读视图：

- 当前 Active Generation。
- Generation、Activation 和 Lease 状态。
- Borrow Graph。
- Pending Intent 和 Recovery。
- Process Handoff。
- Outbox Commit 状态。
- Root Reachability。
- Candidate Capability Grant。

Inspector 不直接读取 Adapter 本地 Handle 作为权威状态。需要物理信息时，通过显式 `inspect!` Intent 获取 Receipt。

### 25.7 Trace 与审计

每个边界调用记录：

- Program、Generation、Activation。
- Run、Command、Intent。
- Grant 和 Fence。
- Adapter Operation。
- Receipt 和 Recovery Token。
- 调用结果与错误。

敏感 Payload 使用脱敏视图或 Blob 引用。原始密钥不写入普通 Journal Event。

### 25.8 Secrets

Program 和 Recovery Token 只保存 Secret Reference：

```clojure
{:secret/ref          "secret://provider/key-7"
 :required-scope      :llm/request}
```

真实 Secret 由受信任 Secret Adapter 在执行时解析。Candidate 默认获得独立测试 Secret 或无 Secret 权限。


---

## 26. 内核不变量

### I1. Program 不可变

相同 Program ID 永远对应相同规范化语义内容。

### I2. Catalog 固定

一个 Build 和 Recovery Handler 的解释由固定 Catalog ID 决定。

### I3. Kernel Replay 确定

相同 Checkpoint 和 Journal 必须得到相同 Kernel State Root。

### I4. Pure Semantic Transition

`decide` 和 `evolve` 不执行外部 I/O。

### I5. Durable-before-effect

任何边界操作执行前，必须存在已持久化 Intent。

### I6. Complete Attribution

每个 Intent、Receipt、Recovery Token、Command、Run、Process 和 Lease 都有明确 Transition、Generation 或 Run 归属。

### I7. Recovery Evidence

声明 `:release` 或 `:custom` 可恢复的 Intent 成功后，Receipt 必须包含合法 Recovery Token。

### I8. Candidate Domain Isolation

Candidate Intent 只能使用 Candidate Grant。Emission 不能进入真实 Adapter。

### I9. Refold Determinism

相同 Contribution 集合和 Catalog Fold Contract 必须得到相同 Target Root。

### I10. Incremental Fold Equivalence

增量 Fold 与对当前全部 Contributions 的完整 Fold 结果相同。

### I11. Root Immutability

已登记 Root 的内容不允许原地修改。

### I12. Generation Internal Consistency

Program、Entry Point、Fact、Policy、State Root 和 Lease Binding 必须来自同一个 Generation Manifest。

### I13. Atomic Run Acquisition

Run 的 Generation 选择和 Borrower 创建由同一个持久事件完成。

### I14. Run Version Pinning

Run 创建后，Generation ID 不变。子 Run 默认继承父 Run 的 Generation。

### I15. Borrower-protected Release

存在任意 Borrower 时，相关 Generation、Activation、Lease 和 Process 不能释放。

### I16. Provider Withdrawal Ordering

Provider Lease 在所有已绑定 Consumer、Command 和 Recovery Borrower 释放前不能 Release。

### I17. Fence Enforcement

Revoke 后，旧 Fence 的新边界操作必须被拒绝。

### I18. Late-result Isolation

旧 Run 或旧 Generation 的结果不能写入新 Run 的过程状态。

### I19. Outbox Safety

Candidate Outbox 不提交到真实外部系统。Production Outbox 只有在 Commit Policy 满足后执行。

### I20. History Preservation

Rollback 不删除 Revision、Journal、Receipt 或已发生外部操作的记录。

### I21. Rebuildable Indexes

Borrow Index、Pin Count、Pending Queue 和 Lease Owner Index 可以从权威实体记录重建。

### I22. Recovery Handler Version Pinning

旧 Recovery Token 的解释不受后续 Program 或 Catalog 默认版本变化影响。

### I23. No Raw Handle Escape

Program、Reducer State、Command 和 Outbox 中不允许出现宿主原始 Handle。

### I24. State Plan Completeness

每个持久状态域都必须声明 State Mode、Schema、兼容、Migration 和 Rollback Policy。

---

## 27. 关键 API 草案

### 27.1 Revision 与 Program

```clojure
(store-revision! revision)
(read-revision revision-id)
(apply-patch revision-id patch)
(resolve-program revision-id)
(read-program program-id)
(list-parents revision-id)
(list-descendants revision-id)
```

### 27.2 编译

```clojure
(read-program-form catalog source)
(normalize-program catalog program)
(validate-ir catalog ir)
(build-artifact catalog ir target)
```

### 27.3 Kernel Command

```clojure
(submit-command! coordinator command request-key)
(read-kernel-state)
(read-kernel-root root-id)
(read-journal from-offset to-offset)
(create-checkpoint!)
```

### 27.4 Transition

```clojure
(plan-generation! program-id options)
(start-transition! transition-id)
(abort-transition! transition-id reason)
(resume-transition! transition-id)
(inspect-transition transition-id)
```

### 27.5 Generation

```clojure
(stage-generation! build-id options)
(validate-generation! generation-id suite)
(mark-ready! generation-id)
(activate-generation! generation-id request-key)
(drain-generation! generation-id)
(revoke-generation! generation-id reason)
(retain-generation! generation-id policy)
(release-generation! generation-id)
```

### 27.6 Run

```clojure
(begin-run! entrypoint metadata request-key)
(begin-child-run! parent-run-id entrypoint metadata request-key)
(complete-run! run-id result)
(cancel-run! run-id reason)
(inspect-run run-id)
```

### 27.7 Command

```clojure
(issue-command! run-id command request-key)
(record-command-receipt! command-id receipt)
(cancel-command! command-id reason)
(inspect-command command-id)
```

### 27.8 Intent 与 Receipt

```clojure
(dispatch-intent! intent-id)
(record-receipt! receipt)
(reconcile-intent! intent-id)
(plan-recovery! transition-id)
(execute-recovery! recovery-id)
```

### 27.9 Lease

```clojure
(request-lease! generation-id resource-spec)
(attach-generation-owner! lease-id generation-id)
(detach-generation-owner! lease-id generation-id)
(inspect-lease lease-id)
(reconcile-lease! lease-id)
```

### 27.10 Contribution 与 Root

```clojure
(store-root! root)
(read-root root-id)
(add-contributions program-id contributions)
(remove-owner-contributions program-id owner-id)
(refold-target target-id contribution-root)
(diff-roots root-a root-b)
```

### 27.11 Outbox

```clojure
(stage-outbox! run-id item)
(commit-outbox! outbox-id)
(reconcile-outbox! outbox-id)
(compensate-outbox! outbox-id reason)
```

---

## 28. 端到端示例

### 28.1 只修改 HTTP Handler

#### 初始状态

```text
Generation G1
Program P1
Handler H1
Database Lease DB-1
HTTP Server Lease HTTP-1
Active Generation G1
```

Run Q1 开始，产生 Borrower：

```text
Q1 → G1
Q1 → DB-1
Q1 → HTTP-1
```

#### 构建新版本

Agent 修改 Handler Form，得到 P2。

Build 分析结果：

- Handler 改变，编译 H2。
- Database Spec 未变化，复用 DB-1。
- HTTP Server Spec 未变化，复用 HTTP-1。
- 新 Entry Point Root 指向 H2。
- 新 Generation G2 进入 Candidate。

#### Candidate 验证

- Candidate Run 使用 G2。
- Candidate Outbox 进入模拟 Sink。
- Candidate 文件写入 Overlay Root。
- 测试通过后 G2 标记 Ready。

#### Cutover

持久化 `generation/activated`：

```text
Active: G1 → G2
G1: Draining
G2: Active
```

Q1 继续使用 H1。新 Run Q2 固定 G2，使用 H2。

Q1 结束后，G1 Borrower 归零。G1 进入 Retained Window。

### 28.2 删除一个 Tool Component

初始 Contributions：

```text
Component A → Tool search
Component B → Tool calculator
Component C → Prompt Section tools
```

删除 Component A：

1. 删除 A 的 Tool Contribution。
2. Tool Registry Target 增量 Refold。
3. Prompt Target 未受影响，直接复用旧 Root。
4. 形成新 Fact Root。
5. 构建新 Generation。

结果保留 Calculator 和 Prompt Section。无需恢复历史 Registry 快照，也不会覆盖 B 的贡献。

### 28.3 Candidate 创建临时进程后失败

1. Transition T1 持久化 Process Start Intent。
2. Adapter 创建 Worker P1。
3. Receipt 返回 Process External Ref 和 Terminate Token。
4. 后续测试失败。
5. T1 进入 Aborting。
6. Recovery Graph 生成 Terminate Intent。
7. Adapter 终止 P1。
8. Receipt 记录 Recovery 完成。
9. Candidate Roots 不再可达。
10. T1 标记 Aborted。

### 28.4 外部操作成功但 Receipt 未写入

1. Email Commit Intent 已持久化。
2. 外部邮件服务接受请求。
3. Coordinator 在 Receipt 持久化前崩溃。
4. 重启后发现 Pending Intent。
5. Adapter 使用 Idempotency Key 查询邮件服务。
6. 服务返回已提交和 External Message ID。
7. Adapter 重建 Receipt。
8. Outbox 标记 Committed，不重复发送。

若邮件服务不能查询也不支持 Idempotency，Outbox 进入 Manual Reconciliation。内核不自动重试发送。

### 28.5 Provider 故障与 Broker 切换

1. Consumer 固定 Stable Broker Lease B1。
2. Provider P1 健康失败。
3. Lease Supervisor 记录 Health Changed Event。
4. Broker 创建新 Route Root，移除 P1，保留 P2。
5. 新 Command 使用新 Route Root。
6. 已分派给 P1 的 Command 依据超时和重试策略处理。
7. Consumer Activation 不重建，因为 Broker Identity 未变化。

### 28.6 正常 Drain 与紧急 Revoke

正常升级：

```text
G1 Draining
→ 停止新 Run
→ 等待 Run、Command、Stream Borrower 归零
→ Release Lease
```

安全事故：

```text
G1 Revoked
→ Grant 失效
→ Fence 增加
→ 新 Command 拒绝
→ Cancel 可取消任务
→ 迟到结果只清理和审计
```

---

## 29. 与 Cordis 的映射

| Cordis 概念 | 新内核对应 |
|---|---|
| Context | Program Binding、Scope、Policy、Run Context |
| Effect Accumulator | Refold、COW Root、Recovery Token、Recovery Graph |
| Component | Program 编辑与 Owner 单元 |
| Fiber | 只在 Process 和 Resource 中保留 Managed Instance |
| target view | Generation Build 的解析目标或 Broker Route Root |
| committed view | Activation Binding Root 和词法闭包 |
| ctx.effect | Intent + Receipt + Recovery Token，或纯 Root 更新 |
| ctx.provide | Provider Contribution、Lease 或 Broker Registration |
| reactive notify | Lease Health Event、Broker Route 更新或 Generation Rebuild |
| isolation | Scope Path 和 Binding Root |
| interception | Capability Policy Root |
| HMR | Candidate Generation 加原子 Cutover |
| disposer | Adapter Recovery Handler |
| withdrawal guard | Borrow Graph 和 Releasable Predicate |

### 29.1 新内核保留的论文职责

- Provider 先停止新绑定，后释放旧资源。
- Consumer Teardown 继续访问旧 Committed Binding。
- 异步步骤完成前资源不释放。
- 失败 Candidate 不污染 Active Generation。
- 外部 Emission 与内部可恢复状态分离。
- 依赖变化需要传播到受影响 Consumer。

### 29.2 新内核不直接提供的 Cordis 能力

- 任意组件运行时调用 `ctx.plugin()` 创建无界子 Fiber。
- 任意 Effect Callback 返回内存闭包并自动进入通用 LIFO 累积器。
- 运行期任意 Context Realm 和 Interception 的原地修改。
- 任意宿主模块的 Node.js 缓存级 HMR。
- 开放插件对宿主对象的直接命令式访问。

需要这些能力时，可以使用 `:legacy` 节点。Legacy Adapter 将整个组件视为 Managed Process，收集其 disposer，并限制在独立 Worker 中。

---

## 30. 与 Koishi 和 Agent Harness 的映射

### 30.1 Koishi 类系统

- Command、Tool、Route、Listener、Middleware，使用 Contribution 和 Refold。
- Database、Adapter、Server，使用 Lease。
- Plugin Group，使用 Program 展开器。
- Context Filter，使用 Scope 和 Policy。
- 动态禁用，生成新 Program，删除 Owner Contributions。
- HMR，使用 Candidate Generation。
- 长连接 Server，使用 Stable Switch 和 Handler Root。

### 30.2 Agent Harness

- Preset，表示为 Program 子图或 Revision 分支。
- Session Run 固定 Generation。
- 子 Agent 默认继承父 Run Generation。
- Session State 使用 Reducer、Event Log 和 Root。
- Tool、Prompt Section、Projection 使用 Contribution。
- Agent 修改产生 Proposal。
- Candidate 在隔离 Worker 中评估。
- 不可逆 Tool 操作使用 Command 和 Outbox。
- Model 请求保存实际响应，支持 Replay。

---

## 31. 实现阶段

### Phase 0，参考模型与行为基线

保留论文式 Component、Fiber、Effect 和 Coeffect 实现到：

```text
reference-paper-model/
```

用途：

- 理解 Cordis 语义。
- 移植生命周期测试。
- 对 Provider Withdrawal、异步失败和依赖变化做差分比较。

**Gate**：参考模型测试可重复运行，生产内核不依赖参考实现。

### Phase 1，Program、Catalog 与 Root Store

实现：

- Revision、Program、Build 身份。
- Reader 和固定宏。
- Normalized IR。
- Canonical Serialization。
- Root Store 和 Blob Store。
- Contribution Schema。
- 完整 Fold 和增量 Fold 原型。

**Gate**：

- 相同语义内容得到相同 Program ID。
- 增量 Fold 与完整 Fold 一致。
- Candidate 规范化阶段无法执行宿主副作用。

### Phase 2，不可变 Kernel State 与 Journal

实现：

- Event Schema。
- `decide` 和 `evolve`。
- Journal Append。
- Checkpoint。
- 单一 Coordinator。
- Transition、Intent 和 Receipt 的纯模型。

全部 Adapter 使用 Mock。

**Gate**：

- 相同 Journal 得到相同 Kernel Root。
- 派生索引可以重建。
- 随机 Event Sequence 不破坏不变量。

### Phase 3，Generation 与 Borrow Graph

实现：

- Generation Manifest。
- Candidate、Ready、Active、Draining、Retained。
- 原子 `run/begun`。
- Run、Command 和 Stream Borrower。
- Cutover、Rollback 和 Retention。

**Gate**：

- Begin Run 与 Cutover 无竞态。
- 旧 Run 不受 Cutover 影响。
- Borrower 存在时 Generation 不释放。

### Phase 4，真实边界 Adapter 与 Recovery

先实现：

1. COW Workspace Adapter。
2. Process Adapter。
3. Mock Database Branch Adapter。

加入：

- `execute!`
- `reconcile!`
- `recover!`
- Recovery Token。
- Recovery Graph。
- 崩溃注入。

**Gate**：

- 连续失败 Candidate 不泄漏 Root、Process 或 Lease。
- 外部操作成功但 Receipt 丢失时可以 Reconcile。
- Recovery Handler 版本固定。

### Phase 5，Process、Provider 与 Drain

实现：

- Managed Process。
- Handoff Mode。
- Provider、Consumer Borrow Edge。
- Drain、Cancel、Revoke 和 Fence。
- Lease Supervisor。
- Stable Broker 原型。

**Gate**：

- Provider 不会在 Consumer Drain 前释放。
- Revoke 后旧代码不能产生有效边界操作。
- 旧 Process 的迟到结果不污染新 Generation。

### Phase 6，Reducer、State Plan 与 Migration

实现：

- Reducer Runtime。
- Application Event Log。
- State Root 和 Checkpoint。
- State Mode。
- Pure Migration。
- 多版本写入实验。

**Gate**：

- 相同输入 Event 得到相同 State Root。
- Migration 失败不修改旧 Root。
- 回退策略对 Shared State 有明确结果。

### Phase 7，Outbox

实现：

- Candidate Sink。
- Production Committer。
- Idempotency。
- Reconcile。
- Compensation Record。

**Gate**：

- Candidate 无法真实发送 Emission。
- 崩溃恢复不会重复提交支持幂等的外部操作。
- 不支持查询的 Adapter 会进入明确 Manual 状态。

### Phase 8，Sandbox 与 Agent Proposal

实现：

- SCI Context。
- 独立 Worker。
- Proposal 和 Patch。
- API Catalog。
- Sealed Evaluator。

**Gate**：

- Candidate 无法访问宿主 Handle 和生产凭证。
- Candidate 无法修改 Active Generation、Journal 和 Evaluator。

### Phase 9，三个案例

1. Cordis-like 动态服务图。
2. Koishi-like Command、Middleware、Adapter 系统。
3. Agent Harness-like Session、Tool、Preset 和自修改流程。

---

## 32. 测试与验证

### 32.1 纯状态属性测试

使用 `test.check` 生成随机：

- Program Patch。
- Contribution 增删。
- Generation Cutover。
- Run Begin 和 Complete。
- Command Issue 和 Receipt。
- Lease Acquire 和 Release。
- Crash Point。

检查所有内核不变量。

### 32.2 Fold 差分测试

每次增量 Fold 后，同时执行完整 Fold，比较 Canonical Root。

覆盖：

- 唯一 Key 冲突。
- Middleware 顺序。
- Prompt 合并。
- Route Trie。
- Owner 删除。
- 多 Target 复用。

### 32.3 崩溃注入

在以下位置强制终止进程：

```text
Intent 追加前
Intent 追加后
Adapter 执行前
Adapter 执行后
Receipt 追加前
Receipt 追加后
Generation Activated 后
Borrower 创建后
Release 中
Outbox Commit 中
```

重启后检查：

- Active Generation 明确。
- 不重复创建资源。
- Pending Intent 可 Reconcile。
- Candidate 能继续或清理。
- Borrow Graph 不丢边。

### 32.4 并发测试

虽然语义提交串行，外部操作并发。测试：

- 多 Command 乱序完成。
- Cutover 与 Begin Run 同时到达。
- Run Complete 与 Command Complete 乱序。
- Provider Health Failure 与 Drain 同时发生。
- Recovery 与 Revoke 同时发生。

### 32.5 长期稳定性

连续数千次执行：

- 新增和删除 Component。
- Candidate 失败。
- Cutover 和 Rollback。
- Process Handoff。
- Provider 故障。
- Coordinator Restart。
- Worker Crash。

检查：

- Root 和 Blob 增长。
- Lease 泄漏。
- Borrower 泄漏。
- Pending Intent。
- Release Failed。
- Retained Generation。
- Outbox 积压。

### 32.6 安全测试

候选尝试：

- Java Interop。
- `eval`。
- 访问宿主 Namespace。
- 写生产路径。
- 访问未授权网络。
- 伪造 Grant ID。
- 使用旧 Fence。
- 把 Handle 放入 State。

所有操作必须被拒绝并留下审计记录。

### 32.7 论文语义回归测试

从参考模型移植：

- Provider 先于 Consumer 激活。
- Consumer 先于 Provider 释放。
- Consumer Teardown 可访问旧 Provider。
- 异步加载失败清理已完成步骤。
- Provider 身份变化触发新绑定。
- 无依赖变化的组件不重建。

新内核允许实现路径不同，但外部可观察结果应满足对应合同。

---

## 33. 性能模型

### 33.1 结构共享

COW 降低：

- Program 版本复制。
- Kernel State 快照复制。
- Workspace 和 Fact Root 的存储。
- 新旧 Generation 并存成本。

### 33.2 增量 Fold

删除或修改一个 Component 时，成本应与受影响 Target 和子树规模相关，不与整个 Program 规模线性相关。

### 33.3 内容哈希缓存

可缓存：

- Normalized IR。
- Build Artifact。
- Fold 子树。
- Policy Root。
- Wiring Root。
- Migration 结果。
- Candidate Test 结果的纯部分。

### 33.4 热路径

请求热路径应只包含：

1. Coordinator 或本地只读缓存获得 Active Generation。
2. 原子 Begin Run 事件。
3. 取得固定 Entry Point。
4. 执行业务函数。

复杂 Build、Refold 和 Reconciliation 不进入普通请求执行链。

### 33.5 指标

| 指标 | 内容 |
|---|---|
| Program Normalize | Reader、宏展开、规范化时间 |
| Incremental Fold | 单一 Component 变化的重算时间 |
| Full Fold | 全量重建时间 |
| Root Storage Delta | 每次修改新增节点和 Blob |
| Generation Build | 编译、绑定和资源准备时间 |
| Cutover | Activated Event 提交延迟 |
| Begin Run | Run Event 与 Borrower 创建成本 |
| Lease Reuse | 新 Generation 复用资源比例 |
| Drain | 旧 Generation 排空时间 |
| Reconcile | 重启后 Pending Intent 恢复时间 |
| Replay | 每秒 Fold Event 数量 |
| Fast Rollback | Retained Generation 回退延迟 |

---

## 34. 关键开放问题

### 34.1 多进程 Coordinator

第一版采用单 Coordinator。后续需要决定：

- Active Generation 的一致读取。
- 跨进程 Begin Run。
- Worker 崩溃后的 Borrower 回收。
- 分布式 Fence。
- Journal Leader 和故障转移。

建议先采用单 Coordinator 加多执行 Worker。

### 34.2 外部系统缺少 Idempotency 和 Query

无法查询执行状态的 Adapter 不能提供自动精确恢复。需要：

- 更强外部 Wrapper。
- 应用级 Dedup Store。
- Manual Reconciliation。
- 明确风险等级。

### 34.3 Shared State 多版本写入

需要通过真实应用实验确定：

- Writer Fence。
- 双写。
- Event Watermark。
- Backward-compatible Schema。
- Rollback 后读取新数据的规则。

### 34.4 Catalog 升级

Catalog 改变 Program 和 Recovery Token 的解释。需要：

- 高权限升级。
- 旧 Catalog 保留。
- Recovery Handler 长期可执行。
- 必要时整进程重启。

### 34.5 Dynamic Instance 规模

大量 Session Process 会扩大 Borrow Graph 和 Journal。需要：

- 分区。
- 压缩完成实体。
- 分层 Checkpoint。
- Instance TTL。

### 34.6 Observational Equivalence

每个 Adapter 需要定义可测试的逻辑等价合同。行为契约通常比类型签名更难验证。

### 34.7 Stable Switch 的归属

HTTP、Broker 和 Middleware Switch 是内核通用节点，还是框架层资源，需要通过三个案例比较。

### 34.8 Progress

Drain、Recovery 和 Release 可能永久等待。必须给每类 Managed Instance 定义：

- Timeout。
- Cancel。
- Revoke。
- Manual 状态。
- 资源泄漏报警。

工程上保证系统最终进入明确终态，不能只依赖组件自愿返回。

### 34.9 Confluence

内部 Refold 可以要求唯一结果。边界 Intent 的完成顺序和外部系统行为可能产生不同历史。需要区分：

- Program 和派生 Root 的确定性。
- Kernel Journal 的确定重放。
- 外部世界只能达到应用定义的等价状态。

---

## 35. 最终架构判断

新版内核由五个相互约束的部分构成：

```text
Program 与 Contribution
→ Code-as-Data + Refold

版本化内部状态
→ COW Root + Pointer Selection

内核语义状态
→ Durable Journal + Pure decide/evolve

物理资源与异步任务
→ Lease + Borrow Graph + Recovery Token

外部不可逆输出
→ Outbox + Idempotency + Compensation
```

普通组件的主要编程模型为：

```text
不可变输入
→ 纯函数
→ 新状态、Contribution、Command、Outbox 数据
```

内核自动保存旧 Root。删除组件时删除 Owner Contribution 并 Refold。COW 和 Refold 无法覆盖的少量边界操作，由受信任 Adapter 提供 Release、Reconcile、Recovery Token 或自定义逆 Handler。

该设计将 Cordis 中普遍存在的“每个原子 Effect 作者必须提供正确逆函数”收缩到少量边界 Adapter。程序、内部注册、工作区和 Reducer State 使用不可变值和重建语义。资源释放和外部输出保留明确边界。

完整运行时可以概括为：

> 一个版本化 Program 编译器，一个由 Journal Fold 得到的不可变 Kernel State，一个原子 Generation 切换器，以及一个以 Intent、Receipt、Borrow Graph 和 Recovery Token 管理边界 Effect 的协调器。

最重要的正确性条件不再是“每个内部操作都有手写逆函数”，而是：

- 所有共享状态都经过 Root、Contribution 或 Adapter 中介。
- Refold 和增量 Fold 结果确定。
- 边界操作先持久化 Intent。
- Recovery Token 可持久化、幂等并固定版本。
- Begin Run 与 Generation 选择原子完成。
- Borrower 未释放前资源保持可用。
- Provider 撤销遵循 Consumer 先退出的顺序。
- Candidate 无法访问生产 Emission 权限。
- 崩溃后可以从 Journal 继续或清理未完成 Transition。

---

## 36. 参考基础

- Yifan Shi、Wei Zhang、Tianyi Cui，《A Programming Paradigm for Spatiotemporal Composability》，2026-08-13 预印本。本文采用其时间可组合性、空间可组合性、系统边界、Provider 撤销顺序、Acquisition 与 Emission 等问题划分。
- Cordis v4 与 DeepSeek Harness 中的 Context、Fiber、Effect、Reactive Dependency、Loader 和 HMR 实现，用于提取工程行为和兼容要求。
- `code-as-data-architecture.zh.md` Draft 0.1，作为 Program Image、Activation、Lease、Run Pin、Command、Outbox 和 Agent Proposal 的初始设计基线。

