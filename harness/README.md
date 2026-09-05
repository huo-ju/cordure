# 可动态组合的 Headless Harness：P1

这是一个独立的 Clojure sibling 子项目，production namespace 为
`ca.jhuo.harness.*`。它通过 `{:local/root "../cordure"}` 仅从公开 `ca.jhuo.cordure`
façade 单向依赖 Cordure；Harness 不属于 Cordure namespace、源码树或 JAR，也不会
进入 Cordure artifact。

P1 在 Cordure 函数式内核之上增加了一条可运行的纵向切片：插件目录是普通值，
候选 HarnessBundle 完整构建成功后才能发布；一次 turn 只使用开始时捕获的同一个
bundle。它不改变 `ca.jhuo.cordure` 的五个内核入口。

## 数据合同

Catalog 使用显式、完整、无重复的全序：

```clojure
{:plugins {:prompt/default fragment-a
           :tool/calculator fragment-b}
 :order [:prompt/default :tool/calculator]}
```

每个 fragment 是一个 owner 的完整声明：

```clojure
{:plugin/id :tool/calculator
 :program {:components {} :wiring {} :entries #{}}
 :handlers {}
 :contributions
 {:tool {:target :harness/tools
         :value {:key "calculator"
                 :value {:description "Add two numbers"
                         :input-schema {:type "object"}
                         :adapter :adapter/calculator}}}}
 :adapters {:adapter/calculator calculator-fn}}
```

Host 使用相同结构但没有 `:plugin/id`。它的稳定 owner 是保留的
`:harness/host`，插件不能使用该 id。跨 owner 的 component、wiring、handler 和
adapter key 冲突全部失败，不允许静默覆盖。

固定 target 为：

| target | 组合语义 |
|---|---|
| `:harness/prompt-sections` | plugin rank、local `:order`、owner/id tie-break 的稳定序列 |
| `:harness/tools` | key 唯一的 map |
| `:harness/hooks` | 同上面的稳定序列；每个 hook 引用 pure handler |
| `:harness/models` | key 唯一的 map |

有序 contribution 的 rank 在 assemble 时成为普通 `:value` 数据；交给 Cordure
Refold 的 record 仍严格是 `{:target ... :value ...}`。因此 Harness 没有改变
`ordered-vector` 的既有 owner/id 语义。`:order` 只允许出现在 prompt/hook 这两个
ordered target；tool/model 使用 `:order` 会结构化失败，避免配置被静默忽略。

## 构建和发布

```clojure
(def candidate (runtime/prepare-harness host catalog))
(def active (atom candidate))

;; prepare-harness 失败时 active 不变
(runtime/publish! active host changed-catalog)
```

`prepare-harness` 依次完成 fragment/collision 检查、Program 编译、全部 component
handler 预检、完整 Refold，以及 Root 中 hook handler、tool/model adapter 引用闭合
检查。Bundle 固定 registry 中放入的直接函数值并拒绝 direct Var；普通闭包仍可能
自行解引用 mutable Var 或其他 ambient state，P1 不会动态证明闭包的代码身份。
候选 Program 必须把 `runtime/agent-entry`（当前为 `:harness/agent`）声明为 entry；
缺失时在发布前结构化失败，不会通过调用 handler 做预检。

HarnessBundle 只有一份 Root source of truth：

```clojure
{:runtime cordure-runtime-bundle
 :adapter-registry {...}
 :catalog catalog}
```

`runtime-view` 总是从一次捕获的 `:runtime` 派生，而且不包含 effect adapter。
`run-entry` 把这个 view 显式注入同一 bundle 的 Cordure evaluator。Driver 的每次
Agent transition 都通过固定的 `:harness/agent` Generation entry 执行；演示 host
还包含一个被该 entry 依赖的 Provider，以覆盖固定 Generation 的依赖执行计划。

## Agent 与 Driver

纯状态机接口是：

```clojure
(agent/advance runtime-view state event)
;; => {:state next-state :commands [...]}
```

P1 event 只有 `:user/message`、`:model/result`、`:tool/result`；command 只有
`:model/request`、`:tool/invoke`、`:turn/complete`。一个 turn 最多调用一次工具。
P1 的 ordered hook 只是一条纯 `:model/request` command 改写链，不是通用 pre/post
hook、事件订阅器或生命周期接口。
Driver 是唯一执行 model/tool adapter 的层。`run-current-turn!` 只 deref active atom
一次，之后旧 turn 即使触发 bundle 切换，也继续使用旧 Generation、Root、handler
和 adapter；下一 turn 才看到新 bundle。

`agent/replay` 只把内存事件向量重新交给 `advance` 并丢弃 command，不解析或执行
adapter。因此 replay 可恢复相同 session state，不会重复外部 I/O。

## 动态操作与撤销边界

`install-plugin`、`replace-plugin`、`reorder-plugins` 和 `remove-plugin` 都只返回新
Catalog。撤销就是重新构建并发布先前保留的 Catalog/HarnessBundle 普通值，不需要
inverse 或生命周期协议。

这里的撤销只恢复声明式 Program、Root 和 registry 组合结果。已经执行过的文件、
网络、支付或其他外部副作用不会因 remove/undo 自动回滚；具体 adapter 必须按领域
需要自行实现幂等或补偿。

## 已知限制

- P1 只支持同步 model/tool adapter、每 turn 最多一次工具调用；没有 streaming、
  并行工具、子 Agent、timeout、retry 或 cancel。
- P1 Driver 固定执行 `:harness/agent` entry；可替换插件不能改写这个入口合同。
- Catalog 和 HarnessBundle 含函数，不是 EDN/restart snapshot。内存事件 replay 也
  不提供持久存储、迁移或 crash recovery。
- P1 没有 JAR/ClassLoader/namespace artifact loader，也不承诺 JVM 代码热卸载。
  精确的跨构建代码版本固定需要后续明确 artifact loading discipline；当前只固定
  已放入 registry 的直接函数对象。
- Handler、hook、fold 和 adapter 都是 trusted code；没有 sandbox 或权限系统。
- 外部副作用不会随 plugin remove 或 Catalog 撤销而自动回滚。

## 运行演示与验证

```shell
clojure -M:demo -m ca.jhuo.harness.headless-harness-demo
clojure -M:test -m cognitect.test-runner
clj-kondo --lint src test dev
```

演示依次执行 install、reorder、replace、remove、undo，并用确定性 fake model 与
calculator 完成 user → model → tool → model → final 闭环；不访问网络。

当前 Harness 权威测试结果为 19 tests、84 assertions，另有 1 组 100 次性质测试，
0 failure、0 error。Cordure 内核测试不计入这些数字。

## 下一阶段开发计划

[Harness P2：生成检查插件、验证、激活、续做与重启恢复](doc/self-improving-harness-development-plan-p2.zh.md)
以 Agent 自行生成 Clojure 命名空间检查工具、通过独立评估后用于原任务，并在重启后
复用和继续升级为验收目标。该文档是后续开发计划，所列 P2 能力尚未实现。
