# Cordure v0.4 函数式内核教程

## 先说结论

Cordure 把动态组合问题拆成两次“先准备普通值，再显式使用普通值”的操作：

```text
Program --compile-program--> Generation --run--> Result

Contributions --refold--> Root

Program + registries + Contributions --prepare-runtime--> RuntimeBundle
RuntimeBundle --run-runtime--> Result
```

如果你只记住一件事：**不要边执行边修改运行环境；先完整准备一个新
RuntimeBundle，全部验证成功后，再由应用一次替换当前 bundle。** 旧 bundle 仍是
旧值，新 bundle 是新值。Cordure 不在内部保存“当前版本”。

本教程的可执行调用都直接使用
[`ca.jhuo.cordure.examples`](../src/ca/jhuo/cordure/examples.clj) 中的已测试示例。
先进入 workspace 的 `cordure/`，在 Cordure 项目根目录启动 REPL，并加载两个
namespace：

```shell
cd cordure
clojure
```

```clojure
(require '[ca.jhuo.cordure :as cordure]
         '[ca.jhuo.cordure.examples :as examples])
```

## 1. 心智模型：数据描述组合，函数实现行为

Cordure 中有六类值：

- **Program**：组件、依赖、Provider 和 entry 的 EDN 描述；
- **Generation**：Program 编译后的闭合依赖图和执行计划，不含函数；
- **handler registry**：handler key 到可信函数对象的显式 map；
- **Contributions**：按 owner 保存、准备合并到各 target 的普通数据；
- **Root**：对当前 Contributions 做一次完整 Refold 的结果；
- **RuntimeBundle**：把 Generation、两个 registry、Contributions 和 Root 固定在
  一起的普通 map。

Generation 是 EDN snapshot 的一部分；RuntimeBundle 包含函数，所以**不是 EDN
snapshot**。Bundle 不带线程、atom、生命周期或发布状态，也没有隐藏的全局
registry。

## 2. 最小 Program：一个组件，一个 entry

已测试的最小 Program 是：

```clojure
examples/minimal-program
;; => {:components {:hello {:handler :handlers/hello}}
;;     :entries #{:hello}}

(examples/run-minimal-example {:name "Ada"})
;; => "Hello, Ada!"
```

这相当于直接调用低层 API：

```clojure
(def minimal-generation
  (cordure/compile-program examples/minimal-program))

(cordure/run minimal-generation
             examples/minimal-handler-registry
             :hello
             {:name "Ada"})
;; => "Hello, Ada!"
```

`:handler` 是 keyword，不是函数。函数只在显式 registry 中出现，因此 Generation
可比较、可打印并可做可信当前版本的 EDN 往返。

## 3. 三层依赖：Provider 结果逐层注入

`examples/program-v1` 描述四个组件：

```text
database -> repository -> application
       `-> health
```

其中 `application` 是三层链的 entry，`health` 是第二个 entry：

```clojure
(def generation-v1
  (cordure/compile-program examples/program-v1))

(get-in generation-v1 [:execution-plans :application])
;; => [:database :repository :application]

(get-in generation-v1 [:execution-plans :health])
;; => [:database :health]

(cordure/run generation-v1
             examples/handler-registry
             :application
             {:request/id "tutorial"})
;; => {:application/repository
;;     {:repository/database
;;      {:database/version 1
;;       :request {:request/id "tutorial"}}}}
```

编译器负责 Provider 推断/显式 wiring、binding totality、cycle 检查和逐 entry
execution plan。调用者不需要遍历依赖图。

## 4. Handler 收到什么

每个 handler 都接收同一形状：

```clojure
(fn [{:keys [component/id dependencies input]}]
  ;; id           当前 component keyword
  ;; dependencies local dependency name -> Provider 返回值
  ;; input        本次 run 的原始 input
  result)
```

例如 repository 声明 `{:requires {:database :database}}`，所以它读取
`(:database dependencies)`，而不是按 Provider component id 自行查询。依赖选择已
固定在 Generation 的 `:bindings` 中。

Handler registry 是 trusted computing base。Cordure 检查 key 是否存在、值是否
callable，但不执行探针来“证明”函数纯净，也不证明闭包内部没有 atom、Var、I/O
或不终止行为。

## 5. 多 entry 与共享依赖

一次 `run` 只执行所选 entry 的可达 plan。不同 entry 不会因为同属一个
Generation 就一起运行。

同一次 Run 中，一个 component 即使被两个 consumer 使用，也只求值一次。以下
已测试示例的 `left` 和 `right` 共享 `shared`：

```clojure
(examples/run-shared-example (constantly :shared-value)
                             {:request/id "shared"})
;; => {:left [:left :shared-value]
;;     :right [:right :shared-value]}
```

缓存只存在于这次函数调用的局部结果 map；下一次 Run 会重新求值，没有跨 Run
隐式 cache。

## 6. Contributions 与全量 Refold

Contributions 先按 owner 保存，再由内核按 target 分组，并按
`[owner-id contribution-id]` 的明确总序交给 fold：

```clojure
examples/contributions
;; => {:plugin/a {...}
;;     :plugin/b {...}}

(def root
  (cordure/refold examples/target-specs
                  examples/fold-registry
                  examples/contributions))

root
;; => {:routes {"/" :home, "/admin" :admin}
;;     :hooks [:start-a :start-b]
;;     :empty []}
```

Fold handler 接收 `{:target target-id :contributions ordered-records}`；records 已按
`[owner-id contribution-id]` 排序。下面的可复制调用使用已测试的自定义
`examples/capture-fold`，把排序后的身份和值直接展示出来：

```clojure
(cordure/refold examples/capture-target-specs
                {:fold/capture examples/capture-fold}
                examples/capture-contributions)
;; => {:items
;;     {:target :items
;;      :identities [[:plugin/a :first] [:plugin/b :second]]
;;      :values [:a :b]}}
```

`ordered-vector` 与 `unique-map` 只是
`ca.jhuo.cordure.functional.refold` 提供的 convenience folds；它们不是顶层 façade
的五个入口之一。应用也可以像上例一样提供自己的 fold。

删除 owner 就是普通 `dissoc`，然后再次调用同一个 `refold`：

```clojure
(def remaining-contributions
  (dissoc examples/contributions :plugin/a))

(cordure/refold examples/target-specs
                examples/fold-registry
                remaining-contributions)
;; => {:routes {"/admin" :admin}
;;     :hooks [:start-b]
;;     :empty []}
```

这里没有增量 cache、reverse index 或 Delta。删除后的结果就是从剩余输入完整重建
的结果；不存在 owner 的 `dissoc` 自然是 no-op。

## 7. RuntimeBundle：准备、验证、切换

低层 API 适合分别使用 compiler、evaluator 和 Refold。应用需要把“代码版本、
依赖图和当前 Root”作为一个整体切换时，使用 `prepare-runtime`：

```clojure
(def bundle-v1
  (cordure/prepare-runtime examples/runtime-options-v1))

(cordure/run-runtime bundle-v1
                     :application
                     {:request/id "bundle-v1"})
;; database/version => 1
```

`prepare-runtime` 在返回前完成三件事：

1. 编译 Program；
2. 确定性检查**所有 component** 的 handler key 存在且 callable，但不执行 handler；
3. 执行完整 Refold，验证 target/contribution/fold 并产生 Root。

返回值至少包含：

```clojure
(set (keys bundle-v1))
;; => #{:generation :handler-registry :target-specs :fold-registry
;;      :contributions :root}
```

### 用 atom 做应用侧原子切换

Atom 不在 Cordure core 中。应用若需要一个当前指针，可以一次替换整个 bundle：

```clojure
(def old-bundle
  (cordure/prepare-runtime examples/runtime-options-v1))

(def new-bundle
  (cordure/prepare-runtime examples/runtime-options-v2))

(def current-runtime (atom old-bundle))

(cordure/run-runtime @current-runtime :application {:request/id "before"})
;; database/version => 1

(reset! current-runtime new-bundle)

(cordure/run-runtime @current-runtime :application {:request/id "after"})
;; database/version => 2

(cordure/run-runtime old-bundle :application {:request/id "still-old"})
;; database/version => 1
```

若一次业务操作同时使用 Result 和 Root，只读取当前 atom 一次，避免切换恰好发生在
两次读取之间而混用两个版本：

```clojure
(let [active-bundle @current-runtime]
  {:result (cordure/run-runtime active-bundle
                                :application
                                {:request/id "same-version"})
   :root (:root active-bundle)})
```

也可以直接运行完整的已测试 workflow：

```clojure
(examples/run-runtime-example)
;; => {:before-switch ...version 1...
;;     :after-switch  ...version 2...
;;     :pinned-old    ...version 1...
;;     :root ...}
```

这是一种函数式 HMR 替代：先在旁边准备完整新值，成功后替换指针。它只保证
bundle 引用的切换和代码/Generation 固定，不提供模块卸载、in-flight drain、
disposer、文件监视、自动 reload 或外部资源回收。

### 为什么拒绝直接 Var

两个 bundle 可以使用同一个 handler key，但 registry 必须保存两个实际函数对象。
直接 Var 的 root 可通过 `alter-var-root`、reload 或 `with-redefs` 改变，因此不能固定
代码版本：

```clojure
;; 推荐：从已测试示例取出的值是当前实际函数对象
{:handlers/database
 (:handlers/database examples/runtime-handler-registry-v1)}

;; 拒绝：bundle 保存的是可变 Var
{:handlers/database #'examples/run-minimal-example}
```

同一规则适用于被 target 引用的 fold。这个检查只排除显式 Var；普通函数闭包仍
可能自行读取 Var、atom、时钟或网络，Cordure 不声称能证明传递纯度。

### Bundle 不是 snapshot

不要对 RuntimeBundle 做 `pr-str` / `clojure.edn/read-string` 往返，因为两个 registry
含函数。编译器产出的 Generation 不含函数；当调用者还保证 Contributions 与 Root
只含 EDN 值时，下面的可信当前值才可做 EDN 往返：

```clojure
{:generation (:generation bundle-v1)
 :contributions (:contributions bundle-v1)
 :root (:root bundle-v1)}
```

内核不会验证 Contributions 的任意 `:value` 或 fold 返回值是否属于 EDN；这个限制
由构造 snapshot 的调用者负责。

`run-runtime` 会重新预检手工组装 bundle 的 Generation、所有 handler、所有
target/contribution/fold 关系和 Root target key 集合，但不会重新执行 fold。因而它
无法证明手工填写的 Root value 等于 fold 输出；把 bundle 视为可信数据并优先只用
`prepare-runtime` 构造。

## 8. 读懂结构化错误

错误是带稳定 `:error/type` 的 `ex-info`。例如删掉 database handler：

```clojure
(try
  (cordure/prepare-runtime
   (update examples/runtime-options-v1
           :handler-registry
           dissoc
           :handlers/database))
  (catch clojure.lang.ExceptionInfo error
    (ex-data error)))
;; => {:error/type :run/handler-missing
;;     :component :database
;;     :handler :handlers/database}
```

常见错误类别：

- `:program/invalid`：Program shape、entry 或 wiring 结构错误；
- `:binding/provider-missing` / `:binding/provider-ambiguous`：Provider 无法唯一选择；
- `:binding/provider-not-total`：显式 Provider 不存在或未声明所需 interface；
- `:binding/dependency-cycle`：依赖图有环，`:cycle/path` 给出闭合路径；
- `:generation/not-closed`：手工或损坏的 Generation 关系不闭合；
- `:run/handler-missing` / `:run/handler-not-callable`：registry 错误；
- `:run/handler-not-pinned`：直接 Var 不能固定代码版本；
- `:refold/target-missing`：Contribution 引用未知 target；
- `:refold/handler-missing` / `:refold/handler-not-callable`：fold registry 错误；
- `:refold/handler-not-pinned`：被引用的 fold 是直接 Var；
- `:runtime/invalid`：prepare 参数或 bundle 外层结构错误。

Handler/fold 自己抛出的异常保持原对象，不会被转换成 retry、recovery 或 lifecycle
状态。

## 9. 外部副作用边界与 adapter

Cordure core 自己不做文件、网络、进程、数据库、线程、timeout、retry、cancel、
资源释放或安全隔离。常见选择是：

1. **纯数据优先**：外围先读取数据库/文件，把数据放进 `input`，handler 只计算；
2. **可信 adapter handler**：handler 调用应用提供的 adapter，但这段调用属于 TCB，
   不再享有“纯函数”保证；
3. **两阶段应用流程**：Cordure 先产出普通决策值，外围再执行副作用并自行处理
   幂等、补偿、重试和释放；
4. **真实资源生命周期需求**：在应用层使用连接池、supervisor、队列或专门
   lifecycle 库，不把句柄放入 Generation/snapshot。

当需求包含“不可信代码”“跨崩溃 exactly-once”“自动撤销监听器/定时器”“Provider
消失后级联停机”时，需要外围 runtime 或另一种编程模型；RuntimeBundle 不伪装成
这些机制。

## 10. 与 Cordis 的可观察语义对照

[Cordis 官方仓库](https://github.com/cordiverse/cordis)把自身描述为时空可组合性的
meta-framework；[DeepSeek Harness 的 Cordis primer](https://deepseek-harness.github.io/deepseek-harness/reference/cordis-primer)
介绍了 Plugin、Context、service dependency、typed event 和可逆注册；
[论文](https://arxiv.org/abs/2608.25512)讨论 revertible effects、reactive coeffects
以及由 Context/Fiber 支撑的动态组合。

语义表可进一步追溯到官方源码中的
[`context.ts`](https://github.com/cordiverse/cordis/blob/main/packages/core/src/context.ts)、
[`fiber.ts`](https://github.com/cordiverse/cordis/blob/main/packages/core/src/fiber.ts)、
[`events.ts`](https://github.com/cordiverse/cordis/blob/main/packages/core/src/events.ts)，以及
[`loader`](https://github.com/cordiverse/cordis/tree/main/packages/loader) 与
[`hmr`](https://github.com/cordiverse/cordis/tree/main/packages/hmr) package。

下表比较调用者能观察到的行为，不做 API 名称一一对应：

| 可观察问题 | Cordis | Cordure v0.4 |
|---|---|---|
| 如何声明依赖 | 插件声明 service dependency，Context/registry 反应式满足 | Program 声明 `:requires`/`:provides`，编译为固定 binding |
| Provider 到达或消失 | Fiber 可随依赖满足/丢失而激活、卸载或重载 | 不观察到达事件；应用准备新 bundle 后显式切换 |
| 一次执行看到哪个版本 | 当前 Context/Fiber 生命周期决定 | `run-runtime` 参数中的 bundle 完全决定 |
| 组件移除后的内部数据 | 生命周期和 effect/disposer 语义处理 | 删除 owner 后从剩余 Contributions 全量 Refold |
| 外部副作用撤销 | Cordis 提供可逆注册/effect 机制 | 不负责；应用/adapter 自行释放、幂等或补偿 |
| HMR | loader、配置 reconciliation 和组件生命周期 | prepare 新 bundle + 应用 atom 切换；无 watcher/drain/dispose |
| 事件通信 | typed events 与多种分发模式 | 没有事件总线；使用普通函数、数据或外围库 |
| 持久快照 | 不是这里的直接对应目标 | Generation 不含函数；仅当调用者把 Contributions/Root 限制为 EDN 时支持当前值往返，内核不验证该限制 |

因此，Cordure 没有 Context、Fiber 或事件 API 不是对 Cordis 的“不完整移植”；两者
选择了不同合同。Cordure 只主张本仓库测试覆盖的编译、固定求值、全量 Refold 和
bundle 切换性质，**不声称继承论文定理，也不声称与 Cordis 的中间运行轨迹、卸载
顺序或观察等价**。

## 11. 下一步

- 直接运行所有已测试示例：`examples/run-minimal-example`、
  `examples/run-shared-example`、`examples/run-example`、
  `examples/run-runtime-example`；
- 查阅 [README](../README.md) 获取最短入口；
- 查阅 [v0.4 实施状态](functional-kernel-implementation-status-v0.4.zh.md) 获取错误、
  Gate、规模和已知限制；
- 查阅本地 [论文 PDF](paper.pdf) 或上面的 arXiv 页面理解概念来源，但不要把论文
  API 当作 Cordure 合同。
