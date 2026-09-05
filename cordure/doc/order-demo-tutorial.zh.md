# Cordure 订单报价 demo：组件替换、Refold 与重放

这份练习使用 [`dev/ca/jhuo/cordure/order_demo.clj`](../dev/ca/jhuo/cordure/order_demo.clj)。
场景是一个订单报价服务：catalog 提供商品价格，pricing 计算报价，checkout 返回最终
结果；支付插件则通过 Contributions 注册路由和支付方式。

先记住四条数据流：

```text
Program --compile-program--> Generation
Generation + handler registry + input --run--> Result
Contributions + fold registry --refold--> Root
Program + registries + Contributions --prepare-runtime--> RuntimeBundle
```

“重放”在这个 demo 中是应用层保存输入，然后再次调用纯内核。Cordure v0.4 自己没有
Journal、Checkpoint 或崩溃恢复功能。

## 第 0 步：确认环境和基线

先进入 workspace 的 `cordure/`，在 Cordure 项目根目录执行：

```shell
cd cordure
clojure -Sdescribe
clojure -T:build test
```

当前基线应为 43 tests、198 assertions、0 failures、0 errors。

## 第 1 步：一次运行完整 demo

```shell
clojure -M:demo -m ca.jhuo.cordure.order-demo
```

重点观察三个金额：

- 普通目录的两杯咖啡总价是 `200`；
- 替换成促销目录 Provider 后是 `160`；
- 再切换到带 VIP 九折逻辑的 pricing handler 后是 `144`。

## 第 2 步：进入 REPL，逐块执行

```shell
clojure -M:demo
```

然后加载 namespace：

```clojure
(require '[ca.jhuo.cordure :as cordure]
         '[ca.jhuo.cordure.order-demo :as demo])
```

后面的表达式都在这个 REPL 中执行。

## 第 3 步：从 Program 编译 Generation

先看数据形式的 Program：

```clojure
demo/base-program
```

其中 `:catalog/regular` 和 `:catalog/promotion` 都声明
`:provides #{:catalog}`，而 pricing 用本地依赖名 `:catalog` 请求这个 interface：

```clojure
:pricing {:handler :demo/pricing
          :requires {:catalog :catalog}
          :provides #{:quote}}
```

编译并查看内核选择的 Provider 和执行计划：

```clojure
(def generation (cordure/compile-program demo/base-program))

(get-in generation [:bindings [:pricing :catalog]])
;; => :catalog/regular

(get-in generation [:execution-plans :checkout])
;; => [:catalog/regular :pricing :checkout]
```

把 `:wiring` 去掉再编译，会因为两个 Provider 都提供 `:catalog` 而失败：

```clojure
(try
  (cordure/compile-program (dissoc demo/base-program :wiring))
  (catch clojure.lang.ExceptionInfo error
    (ex-data error)))
;; => {:error/type :binding/provider-ambiguous, ...}
```

这说明替换不是修改某个全局 registry，而是先构造并编译一份新的 Program。

## 第 4 步：替换 Provider 组件

促销版 Program 只改变一条 wiring：

```clojure
(get-in demo/base-program [:wiring [:pricing :catalog]])
;; => :catalog/regular

(get-in demo/promotion-program [:wiring [:pricing :catalog]])
;; => :catalog/promotion
```

运行同一个订单：

```clojure
(demo/run-component-replacement-demo)
```

结果中的 `:before` 总价为 `200`，`:after-provider-replacement` 总价为 `160`。
新 Generation 的 plan 也变成：

```clojure
[:catalog/promotion :pricing :checkout]
```

每个 handler 都收到：

```clojure
{:component/id  当前组件 id
 :dependencies  本地依赖名到 Provider 结果的 map
 :input         本次 run 的原始输入}
```

因此 pricing 读取 `(:catalog dependencies)`，不需要知道实际 Provider 是 regular
还是 promotion。

## 第 5 步：替换同一个组件的代码版本

`promotion-bundle` 和 `vip-bundle` 使用同一个 Program、同一个 handler key
`:demo/pricing`，但 registry 中保存的是不同的函数对象：前者不打折，后者给 VIP
九折。

```clojure
(demo/run-bundle-switch-demo)
```

它在应用层创建一个 atom，先保存旧 bundle，再一次 `reset!` 为新 bundle。观察结果：

```text
before-code-switch total = 160
after-code-switch  total = 144
old-bundle-still-runs total = 160
```

关键点是旧调用者持有的旧 bundle 没变；切换只替换应用的当前指针。一次业务操作若
还要读取 Root，应只解引用一次：

```clojure
(let [active-bundle demo/vip-bundle]
  {:result (cordure/run-runtime active-bundle
                                :checkout
                                demo/sample-order)
   :root (:root active-bundle)})
```

不要把 `#'demo/pricing-v2` 放进 registry。直接 Var 的 root 会变化，内核会以
`:run/handler-not-pinned` 拒绝它；map 中的 `demo/pricing-v2` 表达式则求值得到当前
函数对象，可以固定版本。

## 第 6 步：删除插件并全量 Refold

先查看两个 owner 的 Contributions：

```clojure
demo/contributions
```

构建 Root：

```clojure
(cordure/refold demo/target-specs
                demo/fold-registry
                demo/contributions)
;; => {:payment-methods [:card :paypal]
;;     :routes {"/checkout" :checkout/page
;;              "/pay/paypal" :paypal/page}}
```

删除 PayPal owner 后从剩余输入重建：

```clojure
(def without-paypal (dissoc demo/contributions :plugin/paypal))

(cordure/refold demo/target-specs demo/fold-registry without-paypal)
;; => {:payment-methods [:card]
;;     :routes {"/checkout" :checkout/page}}
```

也可以一次查看前后对比：

```clojure
(demo/run-refold-demo)
```

这里没有增量撤销操作。owner 身份保存在输入 map 中；删除 owner 后，`refold` 对全部
剩余 Contributions 确定性排序、按 target 分组，并为每个 target 调一次 fold。

## 第 7 步：理解两种重放

运行：

```clojure
(demo/run-replay-demo)
```

第一种是“固定版本重放”：对同一 `regular-bundle` 重放同一个
`recorded-orders` 两次，`:same-bundle-replay-equal?` 为 `true`。这是因为 demo 的
handlers 是纯函数；内核只固定调用关系和函数对象，并不能证明任意 handler 都确定。

第二种是“用新版本重新解释历史输入”：把同一批 `recorded-orders` 交给
`vip-bundle`，输出会因促销目录和 VIP 规则而变化。这适合做 what-if、回归对比或
迁移验算，但它不是恢复旧世界状态。

demo 还把下面三项做 EDN 往返：

```clojure
{:generation (:generation demo/regular-bundle)
 :contributions (:contributions demo/regular-bundle)
 :root (:root demo/regular-bundle)}
```

`:snapshot-round-trip?` 和 `:restored-generation-replay-equal?` 都应为 `true`。恢复后
运行仍需另外提供匹配版本的 handler registry，因为 RuntimeBundle 含函数，本身
不是 EDN snapshot。

## 第 8 步：改成你自己的小场景

建议按下面顺序修改，每次都重新执行 `clojure -M:demo -m
ca.jhuo.cordure.order-demo`。

1. 在 `regular-catalog` 和 `promotion-catalog` 中增加一个 SKU，例如 `:cake`，再在
   `recorded-orders` 中加入订单，观察两版重放结果。
2. 增加 `:catalog/wholesale` 组件，让它也提供 `:catalog`；把 pricing 的 wiring 指向
   它，确认执行计划和结果都替换成功。
3. 在 `contributions` 中增加 `:plugin/alipay` owner，同时贡献一个 route 和一个
   payment method；然后 `dissoc` 它并比较两次 Root。
4. 修改 `pricing-v2` 的 VIP 折扣，再用未改动的 `recorded-orders` 重放，比较旧、新
   bundle 的输出。
5. 故意删掉 `:demo/pricing` registry 项，捕获 `ExceptionInfo` 并查看稳定的
   `:error/type`、`:component` 和 `:handler` 字段。

完成这五步后，你已经覆盖了 Cordure v0.4 最重要的边界：Program 是组合描述，
Generation 是固定执行图，registry 固定行为版本，Contributions/Root 表示可全量重建
的插件聚合，而 RuntimeBundle 是应用可以原子替换的完整版本值。
