# Headless Harness：持久插件包与多步 Agent

这是一个独立的 Clojure sibling 子项目，production namespace 为
`ca.jhuo.harness.*`。它通过 `{:local/root "../cordure"}` 仅从公开 `ca.jhuo.cordure`
façade 单向依赖 Cordure；Harness 不属于 Cordure namespace、源码树或 JAR，也不会
进入 Cordure artifact。

P2.0—P2.4 在 P1 组合合同之上实现多步执行、持久包、隔离 worker、独立评估、安装、
升级、回退和自动续做。默认 Agent、模型、编写资料和管理工具通过普通插件组合。
P3 已将任务合同抽为普通 seed 插件，支持命名空间依赖和 EDN 配置两类检查器共存；
双工具的独立升级、局部回退和新 JVM 复用已通过集成验证。UI 等以后通过插件补充。
P2.5—P2.6 已完成真实模型生成、修正、升级与重启验收。最新固定配置下三组闭环
全部通过；全部尝试、早期失败和适用边界见[真实模型验收记录](doc/p2-real-model-validation.zh.md)。
P2 的固定基线为提交 `85131c1`；P3 的范围与进度见[P3 计划](doc/self-improving-harness-development-plan-p3.zh.md)。
P3 的五项真实仓库任务、56 个测试/590 条断言，以及 20 项 CLI 回退检查均通过，
完整证据与 token 用量见[P3 验证记录](doc/p3-implementation-status.zh.md)。

插件目录仍是普通值，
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
| `:harness/task-contracts` | 工具名唯一的可信任务合同；引用本 bundle 的 schema、用例、比较及升级见证 handler |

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

`apply-event` 只投影已记录事实，`decide` 从捕获的 runtime-view 选择下一 command；
`advance` 组合二者。Driver 每次 transition 都经过固定的 Cordure entry。
`agent/replay` 只调用事实投影，不执行 hook、模型或工具。hook 仍是纯模型 command
改写链，不是通用事件总线。

一次 turn 可以进行多轮模型/工具步骤；同批 tool call 串行执行。输入/输出 schema
错误返回结构化结果。模型请求改写后的实际 envelope、工具内容快照及摘要在 I/O 前
持久记录，结果与 command settlement 联合提交。迟到回复被拒绝；中断调用使用新
attempt，重发模型可能再次计费。

每个 turn 固定一个 bundle。安装成功后剩余调用记为 skipped，关闭旧 turn 并自动
claim 唯一 continuation。续做使用安装收据指定的版本，沿用任务预算和 deadline；
即使另一会话已发布更新版本，也不改变该 continuation 的目标。

## 动态操作与撤销边界

`install-plugin`、`replace-plugin`、`reorder-plugins` 和 `remove-plugin` 都只返回新
Catalog。撤销就是重新构建并发布先前保留的 Catalog/HarnessBundle 普通值，不需要
inverse 或生命周期协议。

这里的撤销只恢复声明式 Program、Root 和 registry 组合结果。已经执行过的文件、
网络、支付或其他外部副作用不会因 remove/undo 自动回滚；具体 adapter 必须按领域
需要自行实现幂等或补偿。

## 运行和验证

以下命令在 `harness/` 中执行。普通测试无需模型凭据；worker 集成测试和持久应用
入口要求 Linux、可用的 systemd user manager/cgroup v2、bubblewrap、Java 和
Clojure CLI。实际验证环境见[实施记录](doc/p2-implementation-status.zh.md)。

```shell
clojure -M:test -m cognitect.test-runner
clojure -M:test:integration -m cognitect.test-runner -d test -d integration
clj-kondo --lint src test dev integration resources
clj-kondo --lint - --lang clj < test/fixtures/edn-required.source
clj-kondo --lint - --lang clj < test/fixtures/edn-types.source
clojure -M:demo -m ca.jhuo.harness.headless-harness-demo
```

离线 P2 演示使用 scripted model 和预写候选，实际执行 worker、SQLite 和发布路径。
第一次使用新目录；第二条命令在新 JVM 中复用检查器，缺失时失败，禁止重新生成：

```shell
clojure -M:demo -m ca.jhuo.harness.p2-demo /tmp/cordure-p2-example build
clojure -M:demo -m ca.jhuo.harness.p2-demo /tmp/cordure-p2-example reuse
```

`build` 先拒绝坏候选，安装直接检查器并自动续做任务 A；任务 B 扩展传递检查。
完整候选只在 `test/fixtures/`，只进入 demo/test classpath，生产种子没有完整算法。

真实 provider 的 CLI 使用可信本地 EDN 配置，例如 `config.edn`：

```clojure
{:directory "/absolute/path/to/new-store"
 :workspace "/absolute/path/to/fixture-project"
 :allowed-paths ["src/demo/domain/a.clj" "src/demo/infra/db.clj"]
 :limits {:model-timeout-ms 120000}
 :provider {:kind "deepseek"
            :model "REPLACE_WITH_EXPLICIT_MODEL_ID"
            :base-url "https://api.deepseek.com"
            :max-tokens 32768
            :thinking "enabled"
            :reasoning-effort "low"
            :api-key-env "DEEPSEEK_API_KEY"}}
```

将 model 改为明确选择的模型 ID，在环境中设置引用的凭据。配置/数据库只保存
变量名，宿主在实际请求时取值。workspace 必须存在，路径由精确 allowlist 限定。
以下 `run` 和 `resume` 会实际访问已配置 provider：

```shell
clojure -M:run -m ca.jhuo.harness.cli inspect config.edn
clojure -M:run -m ca.jhuo.harness.cli run config.edn session-a '检查 domain 对 infra 的直接依赖'
clojure -M:run -m ca.jhuo.harness.cli resume config.edn session-a
clojure -M:run -m ca.jhuo.harness.cli list config.edn packages
clojure -M:run -m ca.jhuo.harness.cli list config.edn evaluations
clojure -M:run -m ca.jhuo.harness.cli list config.edn installations
clojure -M:run -m ca.jhuo.harness.cli list config.edn sessions
clojure -M:run -m ca.jhuo.harness.cli rollback config.edn rollback-session 1
clojure -M:run -m ca.jhuo.harness.cli rollback config.edn config-rollback 2 checker/config
```

同一 store 只允许一个宿主打开。恢复需兼容源码、运行时和配置；`app/open!` 只给
`:directory` 时可以读取已保存的生产 provider/workspace 配置。`list` 只打开数据库，
host/worker 版本不兼容时仍能查看已有记录。`rollback` 经同一工具、发布与续做协议
执行显式操作，不调用模型；它会重新验证目标包。CLI 成功退出 0、失败退出 1、预算
耗尽等未完成状态退出 2。配置可用 `:limits` 覆盖任务限额、用
`:required-capabilities` 声明本次任务不可丢失的能力。多工具任务使用
`{"check_edn_config" ["required-keys"] "check_namespace_dependencies" ["direct"]}`；
旧的平面 vector 仍表示对本次变更包的要求。

P3 的自然任务入口直接使用仓库的两份 `deps.edn` 和四个明确列出的源码文件。
任务依次提出必需键、直接依赖、值类型、传递依赖需求，由模型选择复用、创建或升级；
另一 JVM 重新执行两项完整检查。以下命令会调用真实 provider：

```shell
clojure -M:live -m ca.jhuo.harness.p3-live build target/p3-live/example .. deepseek-flash
clojure -M:live -m ca.jhuo.harness.p3-live reuse target/p3-live/example .. deepseek-flash
clojure -M:live -m ca.jhuo.harness.p3-live export target/p3-live/example unused target/p3-live/example-evidence
```

该入口没有预写候选或强制坏模板；精确校验实际工具参数、结果、另一包保持不变以及
新 JVM 不重新生成。导出同时核对每份候选是否与记录的模型提交逐字相同，并汇总 usage。
源码和输入文件在 build/reuse 之间必须保持一致。

真实模型验收入口使用 `:live`，其 classpath 不包含预写检查器。先在新目录生成并
升级，再通过另一条命令启动全新 JVM 复用；最后导出全部候选源码与验收摘要：

```shell
clojure -M:live -m ca.jhuo.harness.p2-live build target/p2-live/example deepseek-flash
clojure -M:live -m ca.jhuo.harness.p2-live reuse target/p2-live/example deepseek-flash
clojure -M:live -m ca.jhuo.harness.p2-live export target/p2-live/example unused target/p2-live/example-evidence
```

该入口固定使用 `thinking=enabled`、`reasoning_effort=low`、32768 输出 token 上限和
120 秒单请求时限；每任务仍限 3 个候选、30 次模型请求、10 分钟。
任务 A 先提交公开的不完整模板以强制覆盖拒绝及自主修正；任务 B 扩展传递检查；
任务 C 禁止创建、验证和安装包。宿主另行检查实际工具结果，模型的最终答复不能
代替验收。每个任务使用固定有限预算，实际请求、规范化回复与 usage 记录保存在 store。

## 持久包与模型工具

| 工具 | 合同 |
|---|---|
| `runtime_inspect` | section 为 runtime、authoring 或 workspace；authoring 返回任务目录，另加 tool-name 获取单项 schema 和编写合同 |
| `workspace_read` | 只读指定 allowlist 文件，内容快照记录在 command 中 |
| `plugin_manager` | save_package、validate_package、install_package、inspect_package、rollback |

`save_package` 接收 manifest 和源码文本，保存不可变 artifact，不在宿主加载代码。
命名空间任务的首版 manifest 如下；扩展传递检查时增加 `"transitive"` capability：

```clojure
{:format 1 :plugin-id "checker/dependencies" :kind "pure-checker"
 :tool-name "check_namespace_dependencies"
 :description "Check namespace dependency rules."
 :entry "plugin/check" :capabilities ["direct"]}
```

源码定义 `(ns plugin)` 与 `check` 函数。已安装工具接收 paths/rule，宿主读取快照；
worker 中的 `plugin/check` 接收 files/rule。wire JSON 的 reachability 是字符串，
bootstrap 转为 Clojure keyword。完整合同由 authoring 查询返回。结果必须包含
violations；不支持的源码返回 errors，不得执行被检查源码。

EDN 任务使用 `tool-name "check_edn_config"`，先声明 `"required-keys"`，升级时保留它并
增加 `"value-types"`。工具接收 `paths/rules`，worker 接收 `files/rules`；每条 rule 为
`{:path ["aliases" "test"] :type "map"}`，仅检查必需键时 type 为 `"any"`。结果含
`issues`，读入失败则包含 `errors`；存在的 nil 与缺失值有不同语义。

任务合同、允许能力、schema 和评估用例由受信 seed 插件提供；模型包不能修改它们。
合同与 suite 身份绑定到评估记录，相同 plugin-id 不能切换到另一任务。worker 的输入
转换使用合同提供的数据路径，不含命名空间图或 EDN 检查逻辑。

`validate_package` 需要 package-id 和 expected-revision。宿主比较独立 oracle 与
worker 结果，保存绑定精确 package、候选组合、配置、host/worker、policy/suite 的
评估。`install_package` 还需 evaluation-id；过期评估和竞争失败不覆盖现有安装。
`inspect_package` 返回精确源码、摘要、声明和评估，不返回宿主路径或可执行函数。
`rollback` 接收 target-revision、expected-revision 和 plugin-id，重验目标旧包后生成
新 revision；其余插件保持当前版本。安装了多个插件时必须指定 plugin-id，单插件可省略。
暂不支持通过回退移除插件或退回空安装。

SQLite 使用 WAL、synchronous=FULL、store 独占锁，保存事实、commands、包、评估、
安装与 continuation。包先同步落盘再被数据库引用，函数不入库。发布事务联合提交
安装、tool result、发布事实和 continuation 意图，之后更新 active bundle。提交后
内存更新失败会关闭新 turn 捕获，重启从数据库重建。

## 执行边界与限制

候选加载和调用都在全新 worker 中完成。systemd cgroup 限定总内存 512 MiB、96 tasks、
100% CPU；bubblewrap 隔离文件、PID 和网络，只挂载固定运行时、bootstrap 和当前包。
包只读，`/tmp` 为 64 MiB；工作区、数据库、测试答案和凭据不挂载。宿主启动探测实际
资源限额，不满足则拒绝启用。取消终止整个 service；宿主意外死亡后 service 仍受
RuntimeMaxSec 限制。

默认每任务最多 3 个候选、30 次模型请求，每批 8 个调用，总时限 10 分钟。模型
请求 60 秒，worker 加载加执行 15 秒；源码 256 KiB，worker 输入 4 MiB、合并输出
1 MiB，模型请求/响应 4/8 MiB。取消、错误和预算耗尽都有明确结束状态。
候选异常可返回有长度限制的阶段、异常原因及行列位置；这些内容是非可信诊断数据，
不会改变宿主的通过判定或披露保留测试的预期答案。

当前支持同 host-build-id/worker-runtime-id 的源代码发行版恢复；不支持 JAR
发行版、跨构建迁移、worker 池、自动 artifact GC、streaming、并行工具或子 Agent。
SQLite 持久性依赖底层存储，未验证断电损坏；隔离、重复性和 oracle 测试不证明任意
程序纯度。外部副作用不随 Catalog 撤销或事实 replay 自动回滚。

[上游种子能力对比](doc/upstream-seed-capabilities-comparison.zh.md)记录有意保留的
函数式取舍；[P2 计划](doc/self-improving-harness-development-plan-p2.zh.md)定义阶段及验收条件。
[前阶段实施记录](doc/p2-implementation-status.zh.md)保留 P2.0—P2.4 的离线证据，
P2 的真实生成与完整故障验证结果见[真实模型验收记录](doc/p2-real-model-validation.zh.md)。
多工具扩展的合同、作用域和验收要求见[P3 计划](doc/self-improving-harness-development-plan-p3.zh.md)。
当前多工具与真实仓库结果见[P3 验证记录](doc/p3-implementation-status.zh.md)。
