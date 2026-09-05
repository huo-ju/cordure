# Cordure 纯函数实验内核开发计划 v0.4（含 RuntimeBundle 后续扩展）

- 状态：FK0–FK7、RuntimeBundle 后续扩展、自动 Gate 与主代理独立复核均已完成
- 制定日期：2026-08-30
- 实施基线：`9da3c72`（`Harden current runtime contracts`）
- 目标版本：破坏兼容的实验内核 v0.4
- 适用范围：`src/`、`test/`、`reference-paper-model/`、`script/`、README 与当前架构/证据文档
- 发布授权：无；本计划不批准生产发布，也不要求维持 v0.3 运行平台兼容
- 独立复核：未参与实施的主代理已完成 FK0–FK7 与 RuntimeBundle 扩展的最终架构/code/adversarial review；环境未提供 `$consult-expert` 能力，故没有外部专家签字

上游材料：

- [v0.4 实施状态](functional-kernel-implementation-status-v0.4.zh.md)
- [实验内核简化与过度设计审查](experimental-kernel-simplification-review.zh.md)
- [原始论文：A Programming Paradigm for Spatiotemporal Composability](paper.pdf)
- Code-as-Data 架构计划 v0.2（历史材料，已从活动树删除，可在实施基线 `9da3c72` 查看）
- Equivalent Effects 计划 v0.3（历史材料，同上）
- Theorem Crosswalk v0.3（历史材料，同上）
- Proof Obligations v0.3（历史材料，同上）
- Kernel 第四轮简化计划 v0.3（历史材料，同上）

## 1. 执行结论

后续开发不再继续压缩旧 `decide/evolve` 平台，也不先删除到几个空 API。实施顺序固定为：

1. 先用可执行例子冻结纯函数编程模型；
2. 建立独立于旧运行平台的 `Program -> Generation -> Run Result` 纵向路径；
3. 建立 `Owner Contributions -> Root` 的确定性全量 Refold 路径；
4. 用 Generation 切换、Program 演进和 EDN snapshot 补齐不可变快照语义；
5. 新路径覆盖全部目标能力后，分批删除旧平台、旧测试、旧证据和不再需要的依赖；
6. 最后重新统计规模、收紧 CI、同步文档并进行独立复核。

本计划在未来实施方向上取代 v0.3 第四轮尚未执行的 KS24 及后续平台扩展。它不追溯否定旧文档对当时实现的记录，但旧平台合同、schema、Command/Event grammar、公开 API、checkpoint 和 Journal 格式都不再是 v0.4 的兼容约束。

v0.4 完成时，Cordure 内核必须能独立完成以下四条端到端能力：

1. 编译至少三层传递依赖的 Program，得到闭合、可解释、可直接执行的 Generation，并通过 trusted handler registry 求值得到入口结果；
2. 同一 Program 支持多个 entry；一次 Run 内共享依赖只求值一次，所有依赖按已编译 binding 注入；
3. 调用者切换到新 Generation 后，已持有旧 Generation 的调用仍观察旧依赖，新调用观察新依赖；
4. 多个 owner 向多个 target 提供 Contributions；删除任一 owner 后，全量 Refold 的 Root 等于直接对剩余输入从头构建。

如果调用者仍需自行解析 wiring、遍历依赖图、约定依赖注入、组织 target 分组或组装 Root，不能宣布内核完成。

## 2. 目标边界

### 2.1 内核负责

| 领域 | v0.4 必须提供的语义 |
|---|---|
| Program | 最小 EDN 数据语言、结构检查、不可变数据演进所需的清楚表示 |
| Provider/binding | Provider 索引、显式 wiring、唯一候选推断、缺失/歧义诊断、Provider totality |
| Generation | 闭合的 components、resolved bindings、依赖图、entry 可达子图或执行计划；不含函数 |
| Run | entry 选择、传递依赖求值、一次 Run 内按 component memoize、依赖注入、入口结果返回 |
| Contribution | owner、contribution identity、target 和 value 的普通不可变表示 |
| Refold | target 分组、确定性排序、fold registry 解析、全量 fold 和 Root 组装 |
| RuntimeBundle | 编译、全 component handler 预检、完整 Refold 与同版本 registry/Generation 固定 |
| Snapshot | compiler 产出的 Generation，以及由调用者限制为 EDN 的 Contributions/Root 的可信当前版本往返 |
| 诊断 | 只保留直接决定编译、求值和 Refold 是否成立的结构化错误 |

### 2.2 调用者负责

- 提供可信且按合同为纯函数的 handler registry 与 fold registry；
- 持有和切换当前 Generation 或整个 RuntimeBundle 引用，需要时自行使用 atom；
- 文件读写、持久化介质、并发、调度、timeout、retry、cancel 和异步 handle；
- 网络、进程、数据库和其他外部副作用；
- 幂等、补偿、资源释放、崩溃恢复和跨进程 fencing；
- 不可信代码隔离、权限、Secret、配额和输入防护；
- snapshot 的文件位置、原子写入、备份、迁移和跨版本兼容策略。

### 2.3 明确非目标

v0.4 不实现，也不预留空扩展层：

- Context/Fiber、响应式 Provider 到达/退出通知和 deactivate/reactivate 级联；
- inverse/disposer accumulator 或外部 effect 通用回滚；
- Journal、Checkpoint、Command/Event 状态机和 replay；
- Candidate/Activation/Cutover/Drain/Retain/Release；
- Run entity、Borrower、Borrow Graph、Lease、Intent、Receipt、Recovery Token；
- Outbox、Broker、Process、Workspace、Reducer application log；
- capability policy、SCI、Worker、sandbox 或不可信模块；
- Module seam/runtime、Scheduler、DeadlineQuota 或版本化 Module migration；
- Merkle、content address、增量 Fold cache、Delta 和 Root/Blob Store；
- canonical byte identity、敌对 EDN validator、snapshot schema migration；
- 与论文 Context calculus、参考实现或 v0.3 平台的操作轨迹等价。

未来若出现真实需求，必须重新说明用例、边界和为何普通不可变值不足；不得仅因旧实现中已有该机制就恢复它。

## 3. 设计原则与论文关系

### 3.1 函数式默认

内核生产 namespace 只接受显式参数并返回普通值或抛出局部异常。不得包含全局 registry、`defonce` 可变状态、atom、对象身份表、线程、文件/网络 I/O、动态 namespace 扫描或 `ns-resolve` 调用图。

`run` 会调用调用者传入的函数，因此“整个进程没有副作用”无法由内核证明。v0.4 的保证是：内核自身的编译、遍历、分组和组装逻辑是纯的；handler/fold 属于 trusted computing base，其纯度、确定性和终止由作者保证。重复调用得到相同结果的探针不能被表述为纯度或隔离证明。

### 3.2 普通值优先于生命周期实体

- Program 改变产生新 Program；
- `compile-program` 产生新 Generation；
- 一次 Run 显式接收一个 Generation；
- Contributions 改变后调用同一个 `refold` 产生新 Root；
- Program、registries 或 Contributions 改变后调用 `prepare-runtime` 产生新 RuntimeBundle；
- 旧值由调用者持有，失去引用后由宿主 GC 回收。

只有需求不能由上述普通值关系表达，并且项目明确承担时间、并发、持久化或物理资源保证时，才允许新增状态机。本计划当前没有这样的需求。

### 3.3 论文是问题来源，不是 API 规范

| 论文关注点 | v0.4 的函数式表达 | 有意不复制的机制 |
|---|---|---|
| 组件依赖组合 | Program 编译、Provider 解析、闭合 Generation | `ctx.get/use`、reactive target |
| Provider 身份的一致观察 | Run 显式固定一个 Generation | Fiber activation、withdrawal cascade |
| 移除组件后消除内部影响 | 删除 owner 后从剩余 Contributions 全量 Refold | inverse/disposer 顺序 |
| 依赖顺序与解析一致性 | 确定性 binding、无环图和 entry execution plan | 论文中间执行轨迹 |
| 外部 emission 不可普遍回滚 | 完全留在内核外，由应用决定 withholding/幂等/补偿 | 通用 Intent/Receipt/Recovery 协议 |

这些是本项目自己的替代命题。测试成功不能被描述成继承或证明论文定理。

## 4. v0.4 最小合同

本节是实施的规范性起点。若端到端例子证明某项合同不足，必须先修改本节并记录理由，再修改代码；不得在实现中悄悄加入第二套语义。

### 4.1 Program

初始 Program 采用普通 EDN map：

```clojure
{:components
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

初始语义固定为：

- component id、local dependency、interface、entry 和 handler key 使用 keyword；
- `:requires` 是 `local-dependency -> interface`；所有依赖均为必需且 single-selection；
- `:provides` 是 interface set；一个 component 的普通返回值可作为它声明的每个 interface 的实现值；
- `:wiring` 是 `[consumer-id local-dependency] -> provider-component-id`；
- 显式 wiring 优先；没有显式 wiring 时，编译器可按 interface 推断唯一 Provider；零个为缺失，多个为歧义；
- `:entries` 至少包含一个存在的 component；
- 循环依赖在编译期失败，并返回可定位的 cycle path；
- 不支持 optional/many dependency、scope、interface version/schema、lifecycle group、resource、capability、Catalog macro 或内嵌函数。

若实际核心用例确实需要 multi-provider 或一个 component 为不同 interface 产生不同投影，应另立范围决策；FK0 不得为假设中的未来需求提前加入它们。

### 4.2 Generation 与 `compile-program`

推荐外部形状：

```clojure
(compile-program program) ; => generation
```

Generation 至少包含：

```clojure
{:components ...
 :bindings {[:repository :database] :database
            [:application :repository] :repository}
 :dependency-graph ...
 :execution-plans {:application [...]}
 :entries #{:application}}
```

合同：

- 输出是可比较、可打印、可 EDN 往返的普通值，不含函数、atom、宿主 handle 或内容哈希身份；
- 同一 Program 重复编译得到相等 Generation；
- Generation 自己包含 `run` 所需的完整 component、binding 和 plan，不要求运行期重新解析 Program；
- 每个 execution plan 只包含相应 entry 可达的 component，并保证 Provider 先于 Consumer；
- 不可执行 Program 通过带 `:error/type` 的 `ex-info` 失败；错误数据不得包含不稳定宿主对象；
- 可提供 `program-errors` 等辅助纯函数，但不得维护与 `compile-program` 不同的第二套规则。

### 4.3 Handler registry 与 `run`

推荐外部形状：

```clojure
(run generation handler-registry :application input) ; => entry result
```

初始 handler 合同：

```clojure
(fn [{:keys [component/id dependencies input]}]
  result)
```

其中：

- `dependencies` 按 Consumer 的 local dependency 命名；
- 每个依赖值是已选 Provider component 的普通返回值；
- 同一个 `input` 显式传给 entry 可达子图中的每个 handler，handler 可忽略它；
- 一次 Run 内同一 component 最多求值一次；两个 local dependency 指向同一 Provider 时复用同一个结果；
- 不同 Run 之间不共享隐式 cache；
- `run` 返回 entry handler 的原始结果；
- 未知 entry、Generation 中缺失 component/plan、registry 缺失 handler 或值不可调用属于内核结构化诊断；
- handler 自己抛出的异常保持原异常和 cause，不转换成 retry、lifecycle 或 recovery 状态；
- registry 是显式 map 参数，不扫描 namespace，不进入 Generation 或 snapshot。

如果实现者选择不同 arity，必须证明它减少而不是隐藏语义，并先更新本节及全部端到端例子。

### 4.4 Contributions、fold registry 与 `refold`

推荐 Contributions 形状：

```clojure
{:plugin/a
 {:route/home {:target :routes :value {:path "/" :handler :home}}
  :hook/start {:target :hooks :value :start-a}}
 :plugin/b
 {:route/admin {:target :routes :value {:path "/admin" :handler :admin}}}}
```

推荐 target spec 与调用形状：

```clojure
(refold {:routes {:fold :fold/routes}
         :hooks  {:fold :fold/hooks}}
        {:fold/routes routes-fold
         :fold/hooks hooks-fold}
        contributions)
;; => {:routes ... :hooks ...}
```

初始语义固定为：

- owner id 和 contribution id 使用 keyword 或 string；一项 contribution 的身份是 `[owner-id contribution-id]`；
- 同一 local contribution id 可由不同 owner 使用，不会冲突；
- 内核把 owner-indexed 输入展开成包含 owner、id、target、value 的记录；
- 记录先按 target 分组，再按明确的 `[owner-id contribution-id]` 总序排列；不同允许类型必须有固定 type tag，不依赖 map 迭代顺序；
- fold handler 接收 `{:target target-id :contributions ordered-records}` 并返回该 target 的普通值；
- 每个已声明 target 都被调用一次，没有 contribution 时收到空 vector；
- contribution 指向未知 target，或 target 的 fold key 在 registry 中缺失/不可调用时返回结构化错误；
- Root 是 `target-id -> fold result` 的普通 map；
- 删除不存在的 owner 沿用 `dissoc` no-op 语义；修改 Contributions 后总是重新全量 `refold`；
- 不维护 reverse index、Merkle、增量 cache、Delta、Root identity 或存储状态。

`unique-map`、`ordered-vector` 等现有 fold 只有在 FK4 的直接用例中仍有价值时才提取为普通 built-in fold；不得为了保留旧测试而把整个旧 Fold Contract 搬入新内核。

### 4.5 Snapshot

Snapshot 是调用者构造的普通值：

```clojure
{:generation generation
 :contributions contributions
 :root root}
```

合同：

- 只在调用者确保 Contributions 的任意 `:value` 与 Root fold 输出也属于 EDN 时，
  保证可信、当前 v0.4 数据的 `pr-str` / `clojure.edn/read-string` 等值往返；内核不
  验证该限制；
- 受支持 snapshot 由调用者排除 handler/fold registry、函数、线程、连接、进程和
  其他宿主 handle；compiler 产出的 Generation 自身不含函数；
- 内核不提供文件 I/O、atomic write、checksum、版本迁移、来源证明或敌对输入验证；
- 读取 snapshot 不 replay、不重新编译，也不动态证明 handler/fold 的纯度。

### 4.6 错误合同

错误分类保持小而稳定，初始至少覆盖：

| 类别 | 必需上下文 |
|---|---|
| `:program/invalid` | path、reason |
| `:binding/provider-missing` | consumer、dependency、需要的 interface |
| `:binding/provider-ambiguous` | consumer、dependency、候选 Providers |
| `:binding/provider-not-total` | consumer、dependency、provider、interface |
| `:binding/dependency-cycle` | cycle path |
| `:generation/entry-missing` | entry |
| `:generation/not-closed` | 缺失的 component/binding/plan |
| `:run/handler-missing` | component、handler key |
| `:run/handler-not-callable` | component、handler key |
| `:run/handler-not-pinned` | component、handler key |
| `:refold/target-missing` | target、owner、contribution id |
| `:refold/handler-missing` | target、fold key |
| `:refold/handler-not-callable` | target、fold key |
| `:refold/handler-not-pinned` | target、fold key |
| `:runtime/invalid` | path、reason |

不要建立跨全部领域的错误继承树。Handler/fold 自身异常原样传播；只有 registry 解析和内核数据关系错误由内核包装。

### 4.7 RuntimeBundle 后续扩展

RuntimeBundle 是含函数的普通 Clojure map，不是状态机、宿主对象或 EDN snapshot：

```clojure
(prepare-runtime {:program program
                  :handler-registry handler-registry
                  :target-specs target-specs
                  :fold-registry fold-registry
                  :contributions contributions})
;; => {:generation ... :handler-registry ... :target-specs ...
;;     :fold-registry ... :contributions ... :root ...}

(run-runtime bundle entry input)
```

合同：

- `prepare-runtime` 编译 Program，在不调用 handler 的前提下按明确总序预检
  Generation 中全部 component，并通过唯一 `refold` 实现验证全部 target/fold/
  contribution 后产生 Root；
- handler/fold registry 都成为 bundle 的版本固定部分；同 key 的旧/new 实际函数
  对象分别留在旧/new bundle 中；
- 被引用 handler 或 fold 若是直接 Var 则拒绝，因为 reload、`with-redefs` 或
  `alter-var-root` 会改变 Var root；这不被夸大为对普通闭包传递纯度的证明；
- `run-runtime` 只从 bundle 取 Generation 与 handler registry，并在执行前重新
  预检手工组装 bundle 的结构、全 Generation closure、全部 handler、Refold 关系及
  Root target key 集合；预检不重新执行 fold，因而不能证明手填 Root value 等于
  fold 输出；
- 应用可一次 `reset!` 自己持有的 atom 来切换整个 bundle；生产 core 不持有当前
  指针、atom、发布状态、线程或 HMR watcher。

## 5. 必须保持的性质

| ID | 性质 | 直接证据 |
|---|---|---|
| C1 | 编译确定性 | 同一 Program 重复编译得到相等 Generation |
| C2 | binding 完整 | 每个 required local dependency 恰有一个合法 Provider |
| C3 | Generation 闭合 | component、binding、entry 和 execution plan 全属于同一编译结果 |
| C4 | 图可求值 | execution plan 无环、Provider 在 Consumer 之前 |
| R1 | Run 遵循 binding | Consumer 得到的依赖值来自 Generation 选定 Provider |
| R2 | Run 局部共享 | 一次 Run 内共享 component 只求值一次，不跨 Run 隐式缓存 |
| R3 | Generation 固定 | 旧/new Generation 并存时，各 Run 只观察显式参数中的快照 |
| R4 | RuntimeBundle 固定 | old/new bundle 同 key 不同 handler/fold 函数时分别产生各自 Result/Root；手工 bundle 重验 Generation、引用 registry、Refold 关系、shape 和 Root target keys |
| F1 | Refold 确定 | 相同 target specs、registry 和 Contributions 得到相等 Root |
| F2 | Owner removal exactness | 删除 owner 后结果等于从剩余 Contributions 直接全量构建 |
| F3 | 多 target 隔离 | 一个 target 的输入不进入另一个 target 的 fold |
| S1 | Snapshot 往返 | 调用者确保 Contributions/Root 为受支持 EDN 时，可信当前版本数据 round-trip 后等值 |
| B1 | 边界显式 | 新内核无 ambient registry、I/O、线程、生命周期或旧 runtime import |

这些性质直接测试唯一生产实现。不得再建立一个 event alphabet、reference fold 或生命周期 harness 与生产实现做双模型对照。

## 6. 实施策略

### 6.1 依赖方向

共存阶段使用暂定 namespace `ca.jhuo.cordure.functional.*` 隔离新路径。最终是否保留该名字，在 FK6 只做一次决定；namespace 数量和名字不是产品合同。

依赖方向必须是：

```text
examples / public API
        -> runtime -> compiler / evaluator / refold
        -> compiler / evaluator / refold
        -> small EDN + graph helpers
        -> clojure.core / clojure.set / clojure.edn
```

新路径不得 require `kernel`、Journal、Coordinator、Dispatcher、Lifecycle、Recovery、Module、SCI、Catalog runtime、Root Store、telemetry、evidence 或任何 external adapter。旧平台在共存期可以单向调用已稳定的新纯 helper，但新路径绝不反向依赖旧平台。

### 6.2 纵向切片先于删除

每个旧领域只有在对应的新能力通过直接测试后才可删除：

| 旧领域 | 删除前必须存在的新证据 |
|---|---|
| Program/Provider/Catalog build | 三层与多 entry Program 能编译，错误矩阵通过 |
| Run/Generation/Activation/Borrow | 直接 evaluator、共享依赖和 old/new Generation 测试通过 |
| Fold/Root/Merkle | multi-owner/multi-target Refold 与 owner-removal 性质通过 |
| Checkpoint/Journal | 当前值 snapshot EDN round-trip 示例通过，并明确不承诺 crash protocol |
| Coordinator/Application/Facade | README 和 public example 已只调用新路径 |
| Equivalence/Refinement/Progress | C1–B1 直接测试已成为唯一证据 |

### 6.3 不建立长期双系统

`functional.*` 是迁移隔离，不是第二个可选 runtime。FK1 开始后必须持续向 FK6 收敛；不得为旧平台增加新功能、compatibility adapter 或双写。旧代码由 Git 历史保存，不迁入 `legacy/`、`archive/`、plugin 或 dev-tools。

## 7. 分阶段开发计划

### FK0：合同冻结与基线封存

目标：在改生产代码前消除求值器和 Refold 的关键歧义。

工作项：

1. 以第 4 节为唯一 v0.4 合同，逐项确认 Program keys、Provider 推断、handler 输入、共享依赖语义、Contribution identity、排序和 fold 输入；
2. 把四条端到端场景写成最小示例数据和预期结果；先不复制旧 fixture；
3. 记录当前基线：生产 20,210 行、测试 16,802 行、Kernel family 5,717 行、38 State slots、54 application commands、71 routed commands、78 events；
4. 记录当前验证：359 tests、3,018 assertions、0 failure、0 error；clj-kondo 0 error、0 warning；
5. 明确 `script/kernel_family_metrics.clj` 当前因路由移到 `decide-base` 且硬编码旧 inventory 而失败，在修复或退役前不得作为 Gate；
6. 给 v0.3 状态/计划文档标明历史状态，停止向旧平台增加新阶段；
7. 安排一次独立架构复核，重点反证第 4 节是否把真实领域语义错误外包。

退出门：

- 第 4 节没有未记录的语义分叉；
- 四个示例的输入、预期输出和失败条件可由实现者直接编码；
- 没有生产代码或旧代码删除；
- 独立复核结果已记录，或明确标为 pending 且不冒充签字。

### FK1：首条 `Program -> Generation -> Run` 纵向切片

目标：用最小新实现跑通一个三层依赖例子，而不是先建设完整框架。

工作项：

1. 建立最小 Program validator、Provider index、显式 binding、无环图和 entry plan；
2. 建立 Generation 普通值；
3. 建立直接 evaluator 和显式 handler registry；
4. 实现三层 `database -> repository -> application` 例子；
5. 增加一个共享 Provider 被两个上层 component 使用的例子，并用计数型测试 fixture 验证一次 Run 内只调用一次；计数只存在于测试，不进入生产内核；
6. 保证新 namespace 不 require 旧 runtime。

允许提取：

- `program/dependency-edges` 与环检测思路；
- `provider/compile-bindings` 的 existence、totality、selection 和 cycle 诊断；
- `equivalence/canonical-build` 中一次性全量构建的思路。

不得带入：Catalog identity、SCI artifact、capability、scope、broker、lifecycle、lease、hash 或部署 plan。

退出门：

- 三层例子通过 `compile-program` 与 `run` 得到预期结果；
- Generation 不含函数且 EDN 可打印；
- 共享依赖一次 Run 内只求值一次，不同 Run 各自重新求值；
- focused tests、完整旧测试和 clj-kondo 全绿；
- 不删除旧生产路径。

### FK2：编译器与 evaluator 合同闭合

目标：把首条 happy path 扩展为完整、可诊断的最小语言。

工作项：

1. 增加唯一 Provider 自动推断和显式 wiring 覆盖；
2. 覆盖缺失、歧义、Provider 不存在、未声明 interface、未知 entry 和 cycle path；
3. 为每个 entry 生成独立可达 execution plan；
4. 覆盖 registry 缺失 handler、不可调用值和 handler 原异常传播；
5. 增加随机 DAG 的编译性质测试，验证 plan 覆盖且 Provider 先于 Consumer；
6. 检查 Generation closure，不在 `run` 时重新执行 Provider 解析；
7. 删除新路径内所有与第 4 节无关的兼容字段和防御层。

退出门：

- 编译/求值错误矩阵全部通过；
- 相同 Program 的 Generation 相等；
- 多 entry 只执行各自可达子图；
- 调用者无需自行遍历图或解析 wiring；
- 新路径仍无旧 runtime import。

### FK3：Generation 固定与 Program 演进

目标：证明不可变值本身足以表达版本切换，而不引入 Activation/Borrow/Drain。

工作项：

1. 用 Provider v1/v2 编译两个 Generation；
2. 显式持有旧 Generation，切换调用者当前引用后分别调用 old/new；
3. 验证旧 Run 只观察 v1，新 Run 只观察 v2；
4. 用普通 `assoc-in`/`update-in` 表达至少一次 Program 修改，原 Program 和旧 Generation 保持不变；
5. 评估 `impact-analysis`、`apply-patch` 普通路径操作是否明显改善该用例；有价值则解除平台耦合后保留为相邻纯工具，否则删除；
6. 不在内核中增加 current pointer、atom、generation id、retention 或 rollback API。

退出门：

- old/new snapshot isolation 测试通过；
- Program 演进例子不调用 Proposal、Revision、Repository、Coordinator 或生命周期 API；
- `impact-analysis` / `apply-patch` 的保留或删除决策有用例证据。

### FK4：`Contributions -> Root` 全量 Refold

目标：从旧 Fold/Root 中提取完整但不增量化的 owner/target 语义。

工作项：

1. 实现 Contributions flatten、target 分组和稳定排序；
2. 实现 target spec、fold registry 解析和 Root 组装；
3. 覆盖多个 owner、一个 owner 多项、多个 target、空 target 和不存在 owner 删除；
4. 覆盖未知 target、缺失/不可调用 fold 和必要的 fold 冲突；
5. 从旧实现选择性提取确有用例的 `unique-map` / `ordered-vector`，保持它们为普通纯函数；
6. 用 `test.check` 保留 owner removal 等于从剩余输入全量重建的性质测试；
7. 不实现 Merkle、incremental add/remove、cache、Delta、RootStore 或 telemetry。

退出门：

- multi-owner/multi-target 例子通过；
- F1–F3 通过直接和生成式测试；
- 修改 Contributions 后只需再次调用同一个 `refold`；
- 调用者不负责 target 分组或 Root 组装。

### FK5：Snapshot、公开 API、示例和 CI 切换

目标：让新内核成为仓库的默认入口，同时旧平台暂时仍可删除式共存。

工作项：

1. 增加 Generation、Contributions、Root snapshot 的 EDN round-trip 测试；
2. 建立一个整合示例，同时展示三层依赖、多 entry、Generation 切换和 Refold；
3. 重写 README 首屏，只描述 v0.4 目标、trusted function 边界和非目标；
4. 将公开入口切到新编译器、evaluator 和 Refold；删除 79 项旧 façade re-export，不以另一个大 façade 隐藏实现；
5. 更新 `build.clj`：CI 至少执行测试、clj-kondo、namespace load smoke test 和架构依赖检查，再构建 JAR；
6. 架构检查必须阻止新 core require 旧平台 namespace，并检查 core 内没有 ambient state/I/O；
7. 将新直接测试标记为权威合同测试，停止新增旧 crash/evidence 测试。

退出门：

- README 示例可直接运行；
- 新 public API 不暴露 Journal、Coordinator、Generation lifecycle、Intent/Receipt 或 Module；
- S1、B1 通过；
- CI 的每一项 Gate 都由当前源码动态计算，不硬编码旧 command/event 数量。

### FK6：旧平台删除

目标：在绿色纵向能力之后移除全部非目标，不留下长期双系统。

删除按依赖图拆成可独立变绿的提交，建议顺序如下；实际可再细分，但不得跨过对应 replacement gate。

#### FK6A：旧入口与 orchestration

- 删除旧 `ca.jhuo.cordure` 批量 façade；
- 删除 `kernel.clj`、`kernel/**`、Coordinator、Dispatcher、Lifecycle、Application、Supervisor；
- 删除 Journal、Checkpoint、Recovery、Outbox 及它们的 fresh-JVM crash tests；
- 删除相应 Command/Event/invariant/progress grammar。

前置：FK1–FK5 全部退出门通过，README 与 public API 已切换。

#### FK6B：外部资源、安全和发布平台

- 删除 Adapter、Process、Workspace、Worker、Sandbox、Secret、Capability；
- 删除 Proposal、Repository、Catalog runtime、SCI artifact/build；
- 删除 Reducer application log、Broker、Lease/Borrow、Candidate/Activation/Cutover 等剩余实现和测试；
- 若源码已无 SCI 使用，从 `deps.edn` 删除 SCI 依赖。

前置：确认这些 namespace 不被新 core 或保留示例 require。

#### FK6C：Module、证明与证据平台

- 删除 `module_seam`、`module_runtime`、Scheduler、DeadlineQuota、KS23 支持和测试；
- 删除旧 equivalence/refinement/progress/validation/telemetry/evidence/gate harness；
- 将其中仍适用的 DAG、Generation 固定和 owner-removal 性质迁入唯一生产实现测试后，删除双模型代码；
- 删除旧 evidence EDN、mutation/soak/chaos/fresh-JVM 脚本，不另建 archive 目录。

前置：C1–B1 均有直接测试，且新 CI 不引用旧 Gate。

#### FK6D：参考模型与文档收口

- 删除 `reference-paper-model/src/**` 及其测试路径依赖；保留论文 PDF 作为概念材料；
- 删除或明确标记仅有历史价值的 v0.2/v0.3 实施状态、证明和简化计划入口；
- 更新 README、build metadata 和项目描述，使它们只陈述当前真实能力；
- 删除失效的 `kernel_family_metrics.clj`，或改成不带架构结论的通用源码 inventory 工具。

前置：不再有生产或测试代码引用参考模型和旧证据。

FK6 每个提交的硬门：

- 当前测试全绿；
- clj-kondo 0 error、0 warning；
- 每个剩余生产 namespace 可加载；
- `rg` 不存在悬空 require、旧 public symbol 和失效文档入口；
- `git diff --check` 通过；
- 删除内容可从 Git 恢复，源码树中不复制归档。

### FK7：最终审计与完成判决

目标：确认得到的是完整小内核，不是删空接口，也不是隐藏旧平台。

工作项：

1. 按第 10 节矩阵重跑全部直接、错误和性质测试；
2. 对新 core 做人工依赖审计，确认没有 ambient state、I/O、动态 registry 和宿主 handle；
3. 逐项检查 C1–B1 与四条端到端能力；
4. 重新统计生产/测试/文档 LOC、namespace、公开 API 和依赖；只报告结果，不设删除率目标；
5. 检查所有文档数字、状态和链接与最终源码一致；
6. 进行独立架构/code review，重点尝试证明 evaluator、Provider output、Refold 或 snapshot 的职责被错误外包或遗漏；
7. 生成一份简短的 v0.4 implementation status，记录已知限制而不是生产级证据。

退出门：第 11 节 Definition of Done 全部满足。任何一项不满足时状态只能是“部分完成”，不得以测试总数、LOC 下降或旧代码已删除代替。

## 8. 源码处置账本

| 处置 | 当前资产 | v0.4 动作 |
|---|---|---|
| 提取并重写 | `program.clj`、`provider.clj` | 保留最小 Program、Provider index、binding、graph、cycle 和诊断；去掉 Catalog/SCI/部署耦合 |
| 新建 | evaluator / run | 实现当前缺失的传递依赖直接求值器 |
| 提取并重写 | `fold.clj`、`root.clj` | 保留 owner/target/full Refold 与必要 built-in fold；去掉 Merkle/cache/store/hash |
| 用例裁决 | `impact-analysis`、`apply-patch`、`diff-roots`、确定性排序 helper | 只在 Program 演进/调试用例明显受益时作为纯工具保留 |
| 提取后删除 | `equivalence/canonical-build` | 将一次全量构建思路并入唯一 compiler；删除第二模型 |
| 改写 | `examples.clj` | 保留 service graph、Program evolution、plugin contribution 意图，改用新 API |
| 删除 | Kernel/Journal/Checkpoint/Coordinator/Lifecycle/Recovery/Outbox/Resource platform | FK6A–FK6B |
| 删除 | Module/Progress/Equivalence/Refinement/Evidence/Telemetry | FK6C |
| 删除 | `reference-paper-model/src/**` | FK6D；论文 PDF 保留 |

处置对象是语义，不是文件名。某个旧 namespace 被删除，不表示其中所有图算法或性质测试都应丢弃；反过来，保留一个 helper 也不能成为保留其整个平台依赖链的理由。

## 9. 提交与回退纪律

- 每个 FK 阶段单独提交；FK6 的 A–D 至少各自形成绿色提交；
- 不在同一提交同时改变 handler 合同、重写 evaluator 并批量删除旧测试；
- 新旧共存期不做双写，不建立 compatibility layer；
- 若阶段失败，回到最近绿色语义边界，修正合同或实现；不得关闭错误测试、放宽未知数据或恢复隐式状态换取通过；
- 删除前用 `rg` 和 namespace load 检查精确依赖，避免依据文件名猜测；
- 不以压缩格式、合并无关函数、减少错误上下文或迁出统计目录获取 LOC 改善；
- 不预先承诺最终 LOC、namespace 或测试数量；每个数字只在 FK7 作为实现结果报告。

## 10. 测试与 Gate 矩阵

### 10.1 正向场景

| 场景 | 预期 | 阶段 |
|---|---|---|
| 三层依赖 | Provider 结果逐层注入，entry 返回预期值 | FK1 |
| 共享依赖 | 同一 Run 求值一次，两个 Consumer 得到同一结果 | FK1 |
| 多 entry | 每个 entry 只执行自己的可达子图 | FK2 |
| 显式 wiring | 多候选时按 Program 选择 Provider | FK2 |
| Generation v1/v2 | old/new Run 分别观察固定快照 | FK3 |
| Program 纯修改 | 原 Program/Generation 不变，新值可重新编译 | FK3 |
| multi-owner/multi-target | 每个 target 只看到自身有序输入 | FK4 |
| 删除 owner | 等于对剩余 Contributions 从头 Refold | FK4 |
| 空 target | fold 收到空 vector，Root 仍含 target | FK4 |
| Snapshot | EDN round-trip 后等值且可继续 run/refold | FK5 |
| RuntimeBundle | prepare 固定 Generation、registries、Contributions 与 Root；old/new 代码隔离 | 后续扩展 |
| 应用侧切换 | atom 一次替换整个 bundle 后，新旧引用分别运行 | 后续扩展 |

### 10.2 失败场景

必须覆盖：

- Program shape 错误、空 entries、未知 entry；
- 必需 Provider 缺失、候选歧义、显式 Provider 不存在或未声明 interface；
- 自环和多节点循环，诊断包含 cycle path；
- Generation 缺失 component/binding/plan；
- handler key 缺失或 registry value 不可调用；
- RuntimeBundle 参数/registry/bundle shape 非法、全 component 预检失败或直接 Var；
- handler 自身异常保持 cause；
- contribution 指向未知 target；
- fold key 缺失或不可调用；
- built-in fold 的真实冲突分支；
- snapshot 中意外出现函数只作为合同负例说明，不扩展成 hostile-value 安全框架。

### 10.3 生成式性质

保留少数高价值 `test.check`：

1. 随机 DAG 编译后，每个 execution plan 覆盖 entry 可达节点，所有 Provider 位于 Consumer 之前；
2. 随机 Contributions 删除任意 owner 后，`refold remaining` 等于直接从剩余输入构建；
3. 对受支持 EDN 值，Generation/Contributions/Root snapshot 往返等值。

Compiler 与内核自带 pure fold 的重复相等由直接确定性测试覆盖，不另计为第四组
`test.check`。这些性质不尝试证明任意用户函数的纯度或终止。

### 10.4 每次提交 Gate

最终 CI 至少包含：

```shell
clojure -T:build test
clj-kondo --lint src test
clojure -T:build ci
git diff --check
```

另加两个仓库内自动 Gate：

1. require/load 每个生产 namespace，防止未被测试加载的 namespace 已损坏；
2. 检查新 core 的 require graph 和禁用符号，阻止旧 runtime、I/O、ambient state 或动态 registry 回流。

Gate 必须从当前源码发现 namespace 和依赖，不硬编码某一阶段的文件数、Command/Event inventory 或 LOC。

## 11. Definition of Done

只有同时满足以下条件，v0.4 才能标记完成：

### 功能

- `compile-program` 完整负责最小 Program 的验证、Provider 解析、依赖图和 entry plan；
- `run` 完整负责传递依赖求值、注入、共享和入口结果；
- `refold` 完整负责 owner 展开、target 分组、排序、fold 解析和 Root 组装；
- `prepare-runtime` 完整负责 Generation、全部 handler、Refold 与 Root 的单值准备，
  `run-runtime` 只使用同一 bundle 固定的 Generation/handler registry；
- Program 演进、Generation 固定和 snapshot 往返均有可运行示例；
- 四条端到端能力全部通过。

### 边界

- 新 core 不含 Journal、Checkpoint、生命周期、外部效果、资源、安全或部署状态机；
- handler/fold registry 只通过显式参数传入；
- RuntimeBundle 含函数且明确不是 snapshot；直接 Var 不作为版本固定函数；
- 生产 core 没有 atom、`defonce` 可变 registry、对象身份表、I/O、线程或 `ns-resolve`；
- 受支持 snapshot 由调用者确保不含函数或宿主 handle；内核不验证 Contributions/
  Root 的任意值是否为 EDN；
- README 明确 trusted code 与外部副作用边界。

### 删除与依赖

- v0.3 旧运行平台和只服务于它的 tests/scripts/evidence 已从活动源码树删除；
- 不存在 `legacy`、`archive`、optional runtime 或 compatibility façade；
- SCI、test path 和其他依赖已按最终使用情况清理；
- 所有剩余 namespace、公开 API 和文档入口都有当前用途。

### 证据

- C1–B1 各有直接测试或静态 Gate；
- 完整测试、clj-kondo、namespace load、架构 Gate、JAR 和 diff check 全部通过；
- 最终 LOC/API/dependency 数字已重新统计，但没有被当作正确性证明；
- v0.4 implementation status 记录限制；
- 独立复核已完成，或者项目状态明确保持“等待独立复核”，不得宣称全面完成。

## 12. 风险与停止条件

| 风险 | 早期信号 | 应对 |
|---|---|---|
| 删掉平台时连同核心算法一起丢失 | 调用者开始自行遍历 graph 或分组 Contributions | 停止删除，先迁移语义和直接测试 |
| 新旧双系统长期并存 | 新功能同时修改两条路径，出现 adapter/dual-write | 冻结旧平台，只允许删除式修改 |
| API 过窄 | handler 无法表达三层、多 entry 或共享依赖例子 | 先修订第 4 节，不以隐式 Context 绕过 |
| 纯度被误当成已验证 | 用双调用或 mutation test 宣称无 I/O | 改成 TCB 合同，只保证内核自身纯度 |
| 确定性依赖偶然 map 顺序 | 测试在不同构造顺序下产生不同 plan/Root | 使用显式总序并增加重排测试 |
| snapshot 范围膨胀 | 开始加入 checksum、migration、writer fencing | 停止并重新做范围审查；文件可靠性属于调用者 |
| 为复用旧测试恢复旧实体 | 新 core 出现 Run record、Receipt、Lease 或 Event | 删除兼容层，改写为直接语义测试 |
| 只追求 LOC | 主要流程变成薄包装，领域工作交给调用者 | 以四条端到端能力和 C1–B1 判决 |
| 文档再次漂移 | metrics/README/schema 数字与源码不符 | CI 动态发现；旧数字只保留在有日期的历史文档 |

遇到以下任一条件必须暂停当前阶段并修改计划，而不是继续堆代码：

1. 真实核心用例要求 optional/many Provider、异步求值或外部资源生命周期；
2. `run` 无法在不依赖旧 runtime 的情况下完成传递依赖求值；
3. `refold` 删除增量层后无法表达已确认的 owner/target 用例；
4. 新 core 为通过旧兼容测试而重新引入中央状态、Journal 或 lifecycle；
5. 删除后只能依靠调用者实现 Cordure 自己的编译、求值或 Refold 语义。

暂停后的决策应说明：新增约束是什么、为什么普通不可变值不足、它属于内核还是外围库、需要新增哪些直接测试。不得用“论文里有”或“旧代码已经实现”作为充分理由。

## 13. 完成后的预期项目形态

最终项目应是一组围绕普通 Clojure 数据和纯函数组织的、小而完整的领域实现：

```text
Program --compile-program--> Generation --run + handler registry--> Result

Contributions --refold + fold registry--> Root

Snapshot = {:generation ... :contributions ... :root ...}

Program + registries + Contributions --prepare-runtime--> RuntimeBundle
RuntimeBundle --run-runtime--> Result
```

它不需要与论文对象模型逐项对等，也不承担 v0.3 运行平台的生产保证；但它必须完整承担自己选择的函数式编程模型。最终规模由实现这些语义所需的代码与测试自然决定，不设“几百行”“几个测试”或固定删除率目标。

## 14. 后续扩展实施收口（2026-08-31）

RuntimeBundle 后续扩展保持 FK0–FK7 的普通值、显式参数和无 ambient runtime
边界，未恢复任何 v0.3 平台实体。顶层 façade 现有 5 个公开入口：
`compile-program`、`run`、`refold`、`prepare-runtime`、`run-runtime`。教程见
[Cordure v0.4 函数式内核教程](cordure-functional-kernel-tutorial.zh.md)。

稳定树动态结果为：生产源码 854 行/6 个 namespace，测试源码 996 行/5 个
namespace；权威测试 43 tests/198 assertions，另有 3 组各 100 次的性质测试；
文档均保留在 Cordure 项目自己的 `doc/`。workspace 拆分后不再用全 workspace
Markdown 总量作为内核 Gate，以免 downstream sibling 文档改变内核指标。
最终 test、lint 0/0、namespace-load、architecture、CI/JAR、unzip、JAR-only load、diff、本地链接及 8 个外链 HTTP 200 均通过；
对抗脚本覆盖全组件预检先于执行、same-key handler/fold 新旧版、forged Root 信任边界、低层 Var 与 5 个公开入口。
主代理独立复核完成；这些结果仍不构成生产发布授权或外部专家签字。
