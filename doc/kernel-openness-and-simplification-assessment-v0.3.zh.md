# Kernel 开放边界与下一轮简化判别备忘录 v0.3

状态：讨论结论与判别方法；作为下一轮简化计划的输入，不是已批准的重构方案  
日期：2026-08-22  
范围：`src/ca/jhuo/cordure/kernel.clj`、`src/ca/jhuo/cordure/kernel/`、Kernel State、Command/Event alphabet，以及 Program、Catalog、Reducer、Adapter 与 Kernel 的扩展边界

关联文档：

- [Code-as-Data 架构 v0.2](code-as-data-architecture-v0.2.zh.md)
- [论文同等效果计划 v0.3](code-as-data-equivalent-effects-plan-v0.3.zh.md)
- [Kernel 第一轮简化计划](kernel-simplification-plan-v0.3.zh.md)
- [Kernel 第二轮简化计划](kernel-simplification-plan-v0.3-round-2.zh.md)
- [Kernel 第三轮简化计划](kernel-simplification-plan-v0.3-round-3.zh.md)
- [Refinement argument v0.3](refinement-argument-v0.3.zh.md)

---

## 1. 文档目的

前三轮 Kernel 简化主要完成了事实去重、模块拆分、单一 inventory、canonical projection 和 Gate 加固。它们改善了代码组织与证据质量，但没有显著缩小 Kernel 承担的语义范围。当前 Kernel 仍集中定义：

- 37 个持久 State 顶层槽位；
- 50 种应用可见 Command 和 16 种可信内部 Command；
- 72 种持久 Event；
- Generation、Run、Command、Stream、Intent、Receipt、Lease、Recovery、Process、Broker、Outbox 和 Progress 等多个子系统的状态机与跨域不变量。

这些数字本身不证明设计错误。Cordure 的目标比进程内 Cordis runtime 更强：它还必须处理 Journal replay、durable-before-effect、崩溃恢复、外部资源、权限、Fence、幂等和审计。因此，一部分新增状态和封闭 grammar 是目标性质所强制的。

本备忘录要回答的不是“怎样继续减少若干行代码”，而是更前置的问题：

> 当前 Kernel 是否把必须封闭的安全核心，与本可由 Program、Catalog、Reducer 或受信任模块扩展的工作流种类，一起固化进了同一个中央 schema 和 alphabet？

如果答案为是，下一轮简化的主要目标应从“继续拆文件、合并 helper”转向“缩小核心语义边界”。如果答案为否，则应保留当前 closed world，只继续局部事实去重。

---

## 2. 当前结论

当前证据支持以下判断：

> Kernel 的封闭性本身是必要的，但封闭边界可能画得过宽。现有设计符合项目的可靠性目标，只部分符合论文的组合性精神，也没有充分利用 Clojure 的纯函数、持久化数据和数据化注册表来形成开放的扩展层。

这个判断包含三个不能混淆的层次。

### 2.1 必须保持封闭的部分

以下事实属于持久化权威、安全和重放语义，不应为了“灵活”而开放：

- Journal 顺序、schema/version、offset 和 writer authority；
- Program、Build、Catalog、Generation 和内容身份；
- active Generation、binding snapshot 和 Fence；
- request/event 幂等身份与 tombstone；
- Intent 必须 durable-before-effect；
- Receipt 的可信来源、内容身份和 consume-once；
- Lease、Borrower、Recovery 与 effect owner 的权威关系；
- 外部结果和 Recovery Token 的严格、版本化数据 grammar；
- `decide`/`evolve` 的纯度、确定性和历史可解释性；
- 未知核心 envelope、未知 authority transition 和未知历史版本必须 fail closed。

这些约束是 Cordure 相对 Cordis 的必要加强。删除它们不会使系统更“函数式”，只会使它不可可靠重放或允许扩展代码伪造权威。

### 2.2 应当开放的部分

以下内容原则上不必全部成为顶层 Kernel 的永久知识：

- 特定业务或基础设施工作流的操作种类；
- 只拥有自身状态的子系统；
- 可由版本化 schema 解释的模块 payload；
- 纯应用 Reducer 与 application event；
- Catalog 声明的 node type、fold、Adapter operation 和 recovery handler；
- 不改变 Kernel authority 规则的 Broker、Scheduler、Inspection 等策略；
- 可通过核心 Intent/Receipt/Lease 协议表达的具体外部操作。

开放不等于接受任意函数或任意未知 Event。这里的“开放”应理解为：可以通过受信任、版本化、可重放的模块描述扩展，而不必修改中央 Kernel 源码和根 schema。

### 2.3 当前主要风险

当前添加一种新的“内核级工作流”，往往需要同时修改：

1. `initial-state`；
2. 顶层 Command inventory；
3. 全局 Event inventory；
4. `decide` 路由；
5. `evolve` 路由；
6. invariant；
7. progress/obligation inventory；
8. Journal/equivalence fold；
9. migration；
10. Gate、mutation matrix 和测试。

如果这是新增普通可组合能力的必经路径，那么系统动态修改的是 Program 内容，而不是运行时语义本身。66/72 也会从某个版本的实现清单，逐渐变成不可改变的架构常量。

---

## 3. 与 Cordis、论文和项目目标的关系

### 3.1 Cordis 提供的判据

Cordis 的开放性不主要来自 TypeScript 的动态性，而来自其核心只理解少数通用生命周期概念：

- Context/Scope；
- dependency/provider identity；
- active/inactive 与 load/unload；
- Effect ownership；
- disposer/reload。

新增 Plugin、Service 或普通 Effect 不要求修改 Fiber runtime。Cordis runtime 不枚举所有应用服务、插件类型和业务 Event。

Cordure 不需要复制 Cordis 的对象、Proxy、Promise 或 closure disposer，但应保留相同层级的组合性判据：

> 新增一个只使用既有生命周期和 authority 合同的组件或工作流，不应要求修改生命周期内核本身。

### 3.2 论文思想

论文要求的核心效果是：

- 组件移除后，其影响可以被安全撤销或重建消除；
- Provider 的出现、消失和身份变化驱动 Consumer 生命周期；
- 组件依赖与 Effect lifetime 可以独立组合。

当前 Generation、binding snapshot、Lease、Recovery 和 release workflow 保留了这些安全性质。因此，当前实现没有因为比 Cordis 更封闭而直接违反论文。

但如果每增加一种组件能力都必须修改 Kernel 的中央状态机，那么实现虽然保护了组合后的结果，却削弱了“组件可独立加入而无需内核预知”的组合性精神。

### 3.3 项目自身目标

[Code-as-Data 架构](code-as-data-architecture-v0.2.zh.md)明确要求优先利用：

- code as data；
- Clojure persistent data structures；
- pure state transition；
- EDN protocol；
- content addressing 和 immutable history。

它还把 Catalog 定义为 symbols、node types、schemas、folds、Adapters 和 recovery handlers 的版本化宿主合同，并声明应用状态层可以是可选模块。

当前实现已有正确的开放基础：

- Reducer domain 可注册纯函数；
- application event 的业务 payload 由 Reducer 解释；
- Adapter 通过协议抽象；
- Adapter operation/recovery contract 由 Catalog Runtime 描述；
- Program、Wiring、Policy 和 Component definition 是不可变数据。

因此，缩小 Kernel 并不要求发明完全不同的架构。更可能的方向是把现有开放机制提升为明确的 Kernel extension boundary。

---

## 4. 对 37/66/72 的分别判断

### 4.1 37 个 State 槽位

槽位数量不是首要判据。持久化系统必须显式保存 Cordis 可以留在对象、调用栈、Promise 和 closure 中的事实。

需要关注的是：

- 某槽位是否保存跨模块 authority 或 replay 必需事实；
- 某槽位是否只是单一子系统的私有投影；
- 新增模块是否必然要求增加根 State key 和 checkpoint schema migration；
- 某槽位能否由权威事实按需投影，而无需持久化；
- 某槽位能否进入版本化 `:kernel/modules` 空间而不污染核心 schema。

因此，下一轮不应设定“把 37 减到某个任意数字”的目标。更合理的指标是：新增独立模块时，核心 State schema 是否保持不变。

### 4.2 66 种 Command

作为当前完整产品功能的 inventory，66 可以被准确统计；作为单一核心 Kernel 的永久 API，它可能过宽。

应区分：

- 核心 authority/lifecycle Command；
- 受信任模块 Command；
- 普通应用 Command；
- Adapter operation。

这四类不应因为都使用 `:command/type` 就被视为同一个扩展层。尤其不应把“当前精确等于 66”继续作为未来简化不可改变的验收条件。数量应由安装的核心和模块 inventory 派生，而不是手工冻结。

### 4.3 72 种 Event

某个已发布 schema 下的 Event alphabet 必须封闭，否则 Journal 无法稳定解释。这一点应保留。

需要重新评估的是封闭的层级：

- 顶层 Journal/Core envelope 必须封闭；
- 每个已安装模块自己的 Event alphabet 也必须封闭、版本化；
- 但所有模块不一定必须共享一个永久的中央 `event-types` 文件；
- 未安装、未知版本或缺少迁移器的模块 Event 必须 fail closed，不能忽略；
- application event 可作为被核心 envelope 包裹的数据，由其固定 Reducer/Schema 解释。

因此，目标不是“开放接受任意 Event”，而是“把一个过大的 closed world 分解为多个可组合、分别封闭的 versioned worlds”。

---

## 5. 候选架构方向：极小封闭核心与版本化模块

本节只定义待验证的候选方向，不表示已经批准采用。

### 5.1 窄腰 State

一种可能的结构是：

```clojure
{:kernel/core
 {:journal/offset       0
  :active-generation    nil
  :fence                0
  :intents              {}
  :receipts             {}
  :leases               {}
  :recoveries           {}
  :borrowers            {}
  :request-tombstones   {}
  :event-tombstones     #{}}

 :kernel/modules
 {:broker  {:module/version 1 :state {}}
  :outbox  {:module/version 2 :state {}}
  :process {:module/version 1 :state {}}}}
```

实际哪些字段属于 core 必须按 authority 和跨模块不变量决定，不能直接照抄这个示例。

### 5.2 版本化 ModuleSpec

受信任模块可以由固定 Catalog/registry entry 提供纯函数规范：

```clojure
{:module/id          :broker
 :module/version     1
 :command-types      #{...}
 :event-types        #{...}
 :command-schema     {...}
 :event-schema       {...}
 :decide             'trusted.registry/broker-decide-v1
 :evolve             'trusted.registry/broker-evolve-v1
 :invariant-errors   'trusted.registry/broker-invariants-v1
 :obligations        'trusted.registry/broker-obligations-v1
 :migrations         {...}}
```

这里的函数不能作为任意 closure 持久化。Journal 和 checkpoint 只保存模块 ID、版本和严格 EDN；宿主函数必须由已认证 Catalog 中固定的 registry key/version 解析。

### 5.3 必须保留的隔离规则

模块化不能成为绕过 Kernel 的后门：

- 模块只能修改自己的 module state；
- 模块不能直接写其他模块或核心 authority state；
- 跨模块关系必须通过核心事实或显式、版本化消息建立；
- 物理 Effect 仍只能通过核心 Intent/Receipt；
- Lease、Receipt、Recovery、Fence 和 capability 仍由核心校验；
- 模块 `decide/evolve/invariants` 必须纯且确定；
- 模块版本必须被 Generation/Catalog/Journal preimage 固定；
- module upgrade 必须提供可审计 migration；
- 缺失模块、未知版本、未知 Event 或 migration 不完整时必须拒绝启动或进入明确 Manual，不能静默跳过。

### 5.4 初步核心归属判据

某事实满足以下任一条件时，倾向保留在核心：

- 决定谁有权执行外部 Effect；
- 决定 Journal 的唯一顺序、重放或幂等身份；
- 跨越多个模块并保护资源 lifetime；
- 决定 active Generation、binding、Fence 或版本一致性；
- 任意模块伪造它都会造成越权、重复 Effect、资源泄漏或历史不可解释。

某事实满足以下大部分条件时，倾向进入模块：

- 只服务一个业务或基础设施域；
- 只拥有自己的 State；
- 可通过核心 Intent/Receipt 表达全部物理 Effect；
- 不改变核心 authority 和 lifetime 规则；
- 可用独立 schema、invariant、progress projection 和 migration 解释；
- 增删该功能不应改变其他模块的 Command/Event grammar。

Broker、Process Inspection、Scheduler/Timer 是优先评估对象。Outbox、Run/Command/Stream 和 Generation Release 与跨域 lifetime/authority 联系较强，不能在没有 projection 和反例证明前简单移出核心。

---

## 6. 判别测试：新增独立 Scheduler/Timer 模块

### 6.1 测试目的

用一个真实、可执行、可能失败的扩展实验判断当前架构是否过度中央化。测试不以 mock registration 成功为验收，而要求覆盖 State、Command、Event、Effect、Recovery、Progress、Replay 和 Upgrade 的完整闭环。

### 6.2 选择测试模块

建议实现一个最小 `:scheduler` 或 `:timer` 模块，原因是它同时需要：

- 自有持久状态；
- 至少两种 Command，例如 schedule/cancel；
- 至少三种 Event，例如 scheduled/fired/cancelled；
- 一个外部或逻辑 Effect，例如注册计时器；
- late result；
- timeout/cancel/restart；
- Recovery 或 reconcile；
- progress obligation；
- module schema migration。

它足够小，不会把实验变成完整产品开发；同时又足够完整，可以暴露扩展边界是否只是表面上的 registry。

### 6.3 强制约束

实验目标是新增模块而不修改以下中央实现：

- `src/ca/jhuo/cordure/kernel.clj`；
- `kernel/initial-state` 的核心 key set；
- 全局核心 `kernel/event_types.clj`；
- Coordinator 的通用提交算法；
- Journal batch/envelope 格式；
- 核心 Intent/Receipt/Lease/Recovery authority 规则。

允许新增或修改：

- Scheduler module namespace；
- ModuleSpec/registry 基础设施；
- Catalog entry 和严格 schema；
- 模块自身 migration；
- 模块测试、Gate 和 evidence；
- 为建立通用扩展 seam 所必需的一次性核心改造。

“一次性核心改造”必须与 Scheduler 语义无关。若核心新增了 `:timer/*`、`scheduled-at` 或其他 Scheduler 特判，则测试失败。

### 6.4 功能轨迹

至少覆盖以下轨迹：

1. 注册并加载 Scheduler v1；
2. 提交 schedule Command；
3. 先持久化模块 Event/核心 Intent，再执行 Timer Adapter；
4. 记录成功 Receipt，并使 timer 进入等待状态；
5. 进程在 Effect 前、Effect 后 Receipt 前、Receipt 后 State publish 前分别崩溃；
6. fresh runtime replay 后 reconcile，确保不重复注册或进入明确 Manual；
7. timer fired 后生成模块 Event；
8. cancel 与 late fired result 竞争；
9. 删除拥有该 timer 的组件或 Generation，验证 borrower/release；
10. Scheduler v1 升级到 v2，迁移 module state；
11. 使用旧 checkpoint + 新 Journal suffix 重放；
12. 缺失 v1 handler、未知 module version、未知 module event 分别 fail closed。

### 6.5 安全性质

实验必须证明：

- durable-before-effect 不退化；
- Adapter 调用只能来自有效核心 Intent；
- Scheduler 不能伪造 Receipt、Lease、Fence 或 Generation；
- 模块不能修改其他 module state；
- 同一 timer identity 至多产生一个有效 registration；
- cancel/fired 的任意允许顺序收敛到一个明确终态；
- replay 与在线执行得到相同 observable；
- 模块卸载不会留下未报告 obligation；
- 未知模块数据不会被当成已成功处理；
- v2 代码不能重新解释未迁移的 v1 Event。

### 6.6 变更面指标

实验报告至少记录：

| 指标 | 含义 |
|---|---|
| core files changed | 新增模块触及多少中央 Kernel/Coordinator/Journal 文件 |
| core semantic LOC delta | 排除通用 registry 后，核心出现多少 Scheduler 专属代码 |
| root schema delta | 是否增加核心顶层 State key |
| global alphabet delta | 是否修改核心 Command/Event alphabet |
| module-only LOC | 模块 schema、decide/evolve/invariant/migration 的规模 |
| cross-module writes | 模块是否可直接修改其他模块或核心 State |
| replay matrix | v1、v2、缺失版本、未知 Event 的结果 |
| effect matrix | effect 前后崩溃、重复结果、late result、cancel 的结果 |
| registration steps | 新模块需要修改多少中央 registry/allowlist |

### 6.7 通过标准

测试通过需要同时满足：

1. Scheduler 语义全部位于模块和 Catalog/ModuleSpec；
2. 核心没有 Scheduler 专属 key、Command、Event 或条件分支；
3. 核心 State schema 和核心 Event alphabet 不因安装 Scheduler 改变；
4. 模块的 Command/Event alphabet 自身精确、封闭且版本化；
5. 核心 authority、effect 和 replay Gate 全部继续通过；
6. fresh-process crash/replay 与 upgrade/missing-version matrix 通过；
7. 模块可以被移除，历史仍可由固定版本或 migration 解释；
8. 新增第二个同类独立模块时，不需要再次修改通用 extension seam。

### 6.8 结果解释

#### A. 完整通过

说明现有或小幅改造后的 extension seam 足以支持“极小核心 + 版本化模块”。下一轮可以选择 Broker 或 Process Inspection 做第一项真实迁移。

#### B. 部分通过

若 Scheduler 可以注册，但仍需要修改根 State、全局 Event alphabet 或中央 invariant，说明当前开放机制只覆盖业务计算，没有覆盖持久化编排。下一轮应先建设 module state、versioned routing、module invariant/progress projection 和 replay registry。

#### C. 失败

若任何新工作流都必须进入 `kernel.clj` 的中央 `case`，则确认当前 Kernel 对扩展过度封闭。下一轮不应继续冻结 37/66/72，也不应只做文件拆分；应先定义最小核心 authority，并建立一个可证明安全的模块 envelope。

#### D. 因安全性质失败

若模块化导致未知 Event 被接受、历史无法解释、Receipt 可伪造或 effect Gate 退化，这不说明中央枚举必然正确，只说明候选 extension contract 不充分。应保留失败反例，收紧 module boundary 后重新测试，不能以“开放性”为由降低性质。

---

## 7. 下一轮简化的建议决策顺序

在判别测试完成前，不建议直接把多个现有子系统同时迁出 Kernel。

### 阶段 A：边界 Characterization

- 从源码派生 37/66/72 inventory，禁止手填；
- 为每个 State slot、Command family、Event family 标注 authority owner；
- 标注 cross-module invariant、effect capability、replay dependency 和 migration dependency；
- 区分核心事实、模块事实、派生 projection 和历史兼容字段；
- 记录“添加此 family 是否必须修改核心”的原因。

### 阶段 B：执行 Scheduler 判别测试

- 先按当前架构实现最小 baseline，记录中央变更面；
- 再实现最小通用 extension seam；
- 用相同功能、安全和 replay matrix 比较两者；
- 不以总 LOC 更少作为唯一判据，优先比较核心耦合和新增第二模块的边际成本。

### 阶段 C：只迁移一个现有子系统

判别测试通过后，从边界相对清晰的 Broker 或 Process Inspection 中选择一个：

- 迁移其私有 State、Command/Event inventory、decide/evolve 和 invariant；
- 跨域 authority 仍保留在核心；
- 建立旧 Event 到 module Event 的 migration/replay 路径；
- 对比迁移前后 observable、错误类型、crash matrix 和性能。

### 阶段 D：再决定是否扩大

只有第一项真实迁移证明以下性质后，才继续迁移其他 family：

- Kernel family 语义范围真实下降；
- 新模块不需要第二次修改 extension seam；
- replay/migration 没有依赖 ambient code；
- cross-module invariant 没有被复制到多个模块；
- mutation Gate 能发现模块漏执行、未知版本和跨域写入；
- 性能没有因通用动态分派或全模块扫描不可接受地退化。

---

## 8. 下一轮不得采用的“伪简化”

以下做法即使减少行数，也不满足本备忘录的目标：

- 把 72 个 Event 包进一个 `:module/event`，但不校验 module/version/op/payload；
- 用开放 multimethod 接受任意未知 Command/Event；
- 把任意 Clojure closure、Var 或 Namespace 名写进 Journal；
- 把跨模块 invariant 从核心复制到每个模块；
- 用一个无 schema 的 `:extensions {}` map 隐藏所有复杂性；
- 将 Receipt、Lease 或 Recovery authority 交给模块自行声明；
- 删除显式中间状态，重新依赖 Promise、内存 handle 或调用栈恢复；
- 为保持“精确 66/72”而给 module operation 建立同义顶层 Event；
- 只把代码移动到新 namespace，根 State、中央路由和修改面保持不变；
- 以测试通过替代旧 Journal、未知版本和 fresh-process replay 证据。

---

## 9. 后续计划的验收原则

下一轮简化计划应采用以下原则：

1. **不预设必须模块化。** 先通过判别测试比较中央 closed world 与 versioned module 两种解释。
2. **不冻结历史数字。** 37/66/72 是当前 inventory，不是未来正确性的定义。
3. **核心按 authority 切分。** 不是按文件大小、代码风格或关键词数量切分。
4. **开放边界仍须 fail closed。** 开放指可注册版本化已知模块，不指接受未知行为。
5. **应用灵活性与核心安全分层。** Program/Reducer/Adapter operation 应开放；Journal authority 和 effect lifetime 应封闭。
6. **迁移必须保持旧成功。** 新架构必须继续解释既有 Journal，或提供显式、可验证的迁移边界。
7. **用第二模块检验抽象。** 只支持 Scheduler 的 seam 仍可能是特判；第二个模块不改核心才说明抽象成立。
8. **以边际成本衡量组合性。** 新增普通模块的成本应主要落在模块自身，而不是重复修改中央 Kernel。
9. **保留可证伪性。** 每个开放性主张必须对应一个会失败的 replay、authority 或 change-surface Gate。
10. **不牺牲已有性质换 LOC。** E1–E9、关键 crash matrix、mutation Gate 和 public error contract 必须按实际变化重新定级。

---

## 10. 最终判断

当前 Kernel 不是因为使用 37 个 State 槽位、66 种 Command 和 72 种 Event 就必然错误。它们中的相当一部分来自 Cordure 比 Cordis 更强的持久化与外部系统合同。

真正需要验证的是：

> Kernel 是否只预先定义不可伪造的生命周期和 authority 规则，还是还预先定义了所有未来可组合工作流的种类？

前者符合论文思想和本项目目标；后者会让 Code-as-Data 只停留在 Program 内容层，使 Kernel 自身越来越固定。

因此，下一轮简化最有价值的第一步不是继续压缩 `kernel.clj` 行数，而是执行 Scheduler/Timer 判别测试。该测试的结果将决定后续路线：

- 若通过，建立并逐步采用版本化 Kernel Module；
- 若部分通过，先补齐 module state、routing、invariant、progress 和 replay seam；
- 若因安全性质失败，保留小型封闭核心并重新设计扩展合同；
- 若证明现有中央模型确有必要，则记录证明和反例，继续在 closed world 内做事实去重。

这使下一轮简化成为一次可证伪的架构选择，而不是基于“开放更优”或“封闭更安全”的偏好判断。
