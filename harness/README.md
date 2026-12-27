# Headless Harness：持久插件包与多步 Agent

这是一个独立的 Clojure sibling 子项目，production namespace 为
`ca.jhuo.harness.*`。它通过 `{:local/root "../cordure"}` 仅从公开 `ca.jhuo.cordure`
façade 单向依赖 Cordure；Harness 不属于 Cordure namespace、源码树或 JAR，也不会
进入 Cordure artifact。

2026-11-28 的维护更新见[重构实施记录](doc/refactoring-implementation-20261128.zh.md)，
包括共享会话调度、增量事件读取、模块拆分及最终完整回归结果。
本地浏览器入口见 [Workbench 使用说明](../workbench/README.md)：持久 RPC 桥接、
流式对话与会话管理、插件卸载、服务控制、后台任务和子 Agent 结果均使用同一个 Harness 宿主。

P2.0—P2.4 在 P1 组合合同之上实现多步执行、持久包、隔离 worker、独立评估、安装、
升级、回退和自动续做。默认 Agent、模型、编写资料和管理工具通过普通插件组合。
P3 已将任务合同抽为普通 seed 插件，支持命名空间依赖和 EDN 配置两类检查器共存；
双工具的独立升级、局部回退和新 JVM 复用已通过集成验证。
P2.5—P2.6 已完成真实模型生成、修正、升级与重启验收。最新固定配置下三组闭环
全部通过；全部尝试、早期失败和适用边界见[真实模型验收记录](doc/p2-real-model-validation.zh.md)。
P2 的固定基线为提交 `85131c1`；P3 的范围与进度见[P3 计划](doc/self-improving-harness-development-plan-p3.zh.md)。
P3 的五项真实仓库任务、56 个测试/590 条断言，以及 20 项 CLI 回退检查均通过，
完整证据与 token 用量见[P3 验证记录](doc/p3-implementation-status.zh.md)。
[P4 实施计划](doc/self-improving-harness-development-plan-p4.zh.md)依据
DeepSeek Harness 与 pi 源码，优先补齐文件、搜索、命令和真实 Coding 闭环，再开放
无需新增宿主任务合同的通用纯工具包。
其中 P4.1—P4.2 已提供七个 Clojure Coding 工具和真实文件/测试进程的离线闭环；
实现边界见 [P4 实施记录](doc/p4-implementation-status.zh.md)。真实模型 Coding 已完成 DeepSeek
和本地 GLM 评估；启动环境修正后的新 GLM 批次完成全部 18 次原始运行，严格整批验收通过。
P4.4 已提供通用纯工具包；真实 GLM 完成生成、安装、实际调用与新 JVM 复用，
13 个独立用例全部通过，见[P4.4 验收](doc/p44-real-model-validation.zh.md)。
验证按 [Coding Agent 能力测试方案](doc/coding-agent-capability-test-plan.zh.md)执行：
六项真实模型任务、独立验收、故障矩阵和完整运行证据；用例定义保存在普通 EDN 中。
首轮真实模型试运行已完成：配置合并修复通过，CLI 开发因 rollback 回归失败；
补丁、用量、复现命令和新增回归见[试运行结果](doc/coding-agent-capability-pilot-results.zh.md)。
CLI 实验补丁随后经定向修复，通过 97 项测试、530 条断言及 12 项独立检查；
修复版和原始失败证据分别留存。
DeepSeek 六类各三次的正式运行也已完成，原评分 8/18，日志证据复核后 9/18；冻结基线的
130 个测试、1,071 条断言及运行审计通过。逐次结果、失败原因、用量与验收器修正见
[完整能力测试报告](doc/coding-agent-capability-full-results.zh.md)。

前轮本地 GLM 无预算运行完成 18 份任务结果，通过 18/18，达到六类各至少 2/3 的功能门槛。
其中 C4 有外部中断重跑，C5 采用修正启动环境后的补测；原始错误保留，严格整批验收未通过。
修正后的冻结基线合计通过 141 个测试、1,155 条断言；随后补充 `/tmp` 生命周期说明，
Harness 全量再次通过 98 个测试、957 条断言。见[前轮 GLM 结果与审计](doc/coding-agent-capability-glm-results.zh.md)。

固定工具路径、禁用 systemd 提前展开命令参数，并补充 CLI 的 `require` 词形匹配后，
新批次 `formal-05` 完成全部 18 次原始运行，通过 17/18，达到六类各至少 2/3 的功能门槛，严格整批验收通过。
运行前验证的同一源码基线合计通过 145 个测试、1,195 条断言；Harness 为
102 个测试、997 条断言。复用检查、源码一致性、真实结果和审计见[本轮验收报告](doc/coding-agent-capability-glm-acceptance.zh.md)。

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
| `:harness/middleware` | 同上面的稳定序列；每项引用可信宿主的环绕 adapter，可选 pure preparation handler |
| `:harness/models` | key 唯一的 map |
| `:harness/task-contracts` | 工具名唯一的可信任务合同；引用本 bundle 的 schema、用例、比较及升级见证 handler |

有序 contribution 的 rank 在 assemble 时成为普通 `:value` 数据；交给 Cordure
Refold 的 record 仍严格是 `{:target ... :value ...}`。因此 Harness 没有改变
`ordered-vector` 的既有 owner/id 语义。`:order` 适用于 prompt、hook 和 middleware
这三个 ordered target。

### 插件服务作用域

可信插件 fragment 可声明 `:scope`。插件的 `:plugin/id` 同时标识该作用域，
`:parent` 引用另一个声明了 `:scope` 的插件，默认父级是 `:harness/host`。
用 `:scope {}` 建立一个继承父级的作用域。省略 `:scope` 的现有 fragment
继续在根作用域参与 Program 组装。

```clojure
{:scope {:parent :plugin/parent
         :isolate {:service/search :realm/search}
         :inject {:service/search {:provider :search/local
                                   :defaults {:limit 20}}}
         :overrides {:service/search {:limit 5}}}}
```

每项 `:isolate` 只对对应服务建立一个新的继承边界。隔离前的 provider、
注入和元数据在该边界内停止自动继承。相同的 realm 标签也会创建新边界。
显式 `:inject` 可以在同一 realm 中重新选择祖先 provider。选择同一自定义
realm 标签的独立作用域也可通过 `:inject` 共享指定的 provider。根 realm 标签
`:harness.scope/root` 与 `true` 创建的私有 realm 只支持从本级或祖先显式注入。
可见范围内，
每个服务从最近的作用域开始查找，先取显式注入，否则取该级唯一的 provider。
显式 Program `:wiring` 可选择可见范围内的 provider，跨继承边界的绑定需要已有
显式注入。

组件可用 `:requires {alias interface}` 声明必需服务。组装也会把当前可见的
`:inject` 加到该作用域和子树的组件依赖中，默认依赖名称就是服务名。
已有别名优先，同名异接口会拒绝组装。为本作用域提供注入服务的组件
可以继承祖先的注入，并用 `:requires` 声明同级服务依赖。
必需服务缺失或最接近一级有多个候选时，候选 bundle 构建失败。

handler 从 `:dependencies` 读取服务值，从 `:service-metadata` 按同一个依赖名
读取元数据。默认先取 `:defaults`，再按可见作用域从祖先到叶节点合并
`:overrides`，后面的同名键优先。`:inject` 也可指定
`:merge-metadata :handler/merge-search`。该纯 handler 接收按相同顺序排列的
元数据 map 向量，返回合并结果。组装会将服务依赖和 provider 选择变成普通
`:requires` 与 `:wiring`，替换和移除插件后重新构建候选 bundle。

持久宿主可在 `app/open!` 的 options 中传入一组有序的可信 fragment。

```clojure
{:host-plugins [{:build-id "search-v1" :fragment search-plugin}
                {:build-id "consumer-v3" :fragment consumer-plugin}]}
```

这些 fragment 在宿主内置插件之后、持久安装包之前进入同一 Catalog。
安装记录保存有序的 `:plugin/id` 和 `:build-id`，调用方提供对应代码。
重开原数据目录时须提供相同身份和顺序。代码发生变化时使用新的 build id。
子 Agent 按自己的 profile 构建宿主，父级的 `:host-plugins` 只用于父宿主。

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

`runtime-view` 从一次捕获的 bundle 提供 Root 和 fragment 声明的纯 handler。
作用域元数据 handler 由 evaluator 专用。`run-entry` 把这个 view 显式注入同一
bundle 的 Cordure evaluator。Driver 的每次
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
`agent/replay` 只投影已记录事实。`:harness/hooks` 组成纯模型 command 改写链。

一次 turn 可以进行多轮模型/工具步骤；同批 tool call 串行执行。输入/输出 schema
错误返回结构化结果。模型请求改写后的实际 envelope、工具内容快照及摘要在 I/O 前
持久记录，结果与 command settlement 联合提交。迟到回复被拒绝；中断调用使用新
attempt，重发模型可能再次计费。

可信宿主插件可向 `:harness/middleware` 贡献执行中间件。例如，在插件的
`:contributions` 中添加下列项，并将函数放入相应 registry。

```clojure
{:inspect-tool {:target :harness/middleware
                :value {:command/type :tool/invoke
                        :adapter :my-plugin/around
                        :prepare :my-plugin/prepare}}}
```

可选的 `:prepare` 引用 `:handlers` 中的纯函数，接收 command 并返回 map patch。
`:tool/invoke` 允许更新 `:arguments`，`:model/request` 允许更新 `:system` 和
`:messages`。Driver 在模型 hooks 之后按贡献顺序应用 patch，再生成并记录模型
envelope 或工具输入快照。每次重试保留已记录的请求。

`:adapter` 引用 `:adapters` 中的 `(fn [{:keys [command]} next!] ...)`。第一个匹配
的中间件在最外层。`(next!)` 委托下一层或实际 adapter，返回其值并传播异常。
回调可以处理异常、替换普通结果，或直接返回以跳过剩余操作。返回值仍经过 Driver
的响应检查。每层只允许委托一次，包括并发调用。回调结束时，Driver 等待已开始的
委托完成并关闭未使用的 `next!`。原有取消和超时边界仍适用。中断的效果在 reconcile
或 unknown 恢复时直接调用固定的恢复 adapter。已经提交的 activation 收据始终由
Driver 保留。移除插件并重新构建 bundle 会移除它贡献的中间件，执行中的 turn 继续
使用捕获的 bundle。

每个 turn 固定一个 bundle。安装成功后剩余调用记为 skipped，关闭旧 turn 并自动
claim 唯一 continuation。续做使用安装收据指定的版本，沿用任务预算和 deadline；
即使另一会话已发布更新版本，也不改变该 continuation 的目标。

## 会话输入、取消与分支

`chat` 在同一宿主中并行读取终端输入和串行执行任务：

```shell
clojure -M:run -m ca.jhuo.harness.cli chat config.edn session-a
```

普通文本或 `/steer TEXT` 先持久入队，在当前模型响应及整批工具调用结束后加入当前任务。
`/queue TEXT` 等当前任务成功完成后启动新任务，使用新的预算；失败或取消保留队列，
通过 `/resume` 显式继续。`/pending` 查看队列，`/cancel` 取消当前调用并暂停后续输入，
`/quit` 或 EOF 取消并等待已发出的操作结算后关闭宿主。`/resume` 可以在当前执行
尚未结算时排队；后续取消或关闭会撤销尚未开始的恢复请求，持久输入仍保留到下次显式恢复。

嵌入式 API 为 `app/enqueue!`、`app/pending-inputs`、`app/cancel!`、`app/resume!` 和
`app/fork!`。enqueue 接收 `{:input-id "client-id" :mode :steer}` 或 `:follow-up`；
同一 ID、同一输入可重复提交，内容不同则拒绝。队列最多 128 项，单项最多 256 KiB UTF-8。
追加与取消不等待长时间持有的会话执行锁，也不会改写已准备或发送的模型请求。

`/fork NEW-SESSION [EVENT-SEQ]` 从指定的已关闭 turn 复制消息、已提交摘要和来源摘要；
省略序号选择最近边界。它不复制待处理输入或未完成命令，不复制工作区或回滚插件安装。
新分支使用当前安装，因此共享工作区中的修改仍然可见。

CLI 另有 `enqueue CONFIG SESSION TEXT [steer|follow-up]`、`pending CONFIG SESSION`、
`cancel CONFIG SESSION` 和 `fork CONFIG SOURCE TARGET [EVENT-SEQ]`。store 仍由一个
执行宿主进程独占；运行中的控制可使用同一宿主的 chat/API，或下面的跨进程 RPC。

## RPC 与会话管理

```shell
clojure -M:run -m ca.jhuo.harness.rpc config.edn
clojure -M:run -m ca.jhuo.harness.rpc config.edn records
```

RPC 使用标准输入、标准输出上的 UTF-8 JSON-RPC 2.0，每行一个消息；诊断输出到 stderr。
一个连接可以操作多个会话。`session.run`、`session.resume` 先返回持久操作收据，随后
通过 `harness.event` 推送流式事件和操作结算；查询、追加和取消可以在模型等待期间执行。
操作 ID 支持相同请求的幂等重试；重启后的未结算操作标为 interrupted，显式 resume 才继续。

`records` 模式只读已有数据库，不启动模型、worker 或安装恢复，也不迁移旧表。
会话可以分页浏览、修改标题、归档、导出，以及将已关闭边界的对话导入新的会话。
迁移保留原事件和构建身份作为来源档案，新会话通过 import 事件接续消息与摘要。
详见 [RPC 协议、恢复和迁移](doc/rpc-and-session-management.zh.md)。

## 服务、MCP、后台任务与子 Agent

配置可选的 `:platform` 后，运行时提供 `service_manager`、`service_call`、`job_manager`
和 `agent_start`。服务声明与工具授权分别配置；服务需要显式启动。MCP 支持固定版本
2025-11-25 的 stdio 和 Streamable HTTP 工具调用，凭据通过环境变量引用。

后台命令按预先声明的 profile 启动，提供持久任务 ID、取消和分页日志。子 Agent 使用
输入文件快照、独立工作区与 store，回复和指定输出文件通过任务结果读取。
重启只恢复记录并清理遗留进程，不重新发送服务调用或自动启动任务。

RPC 的 `tool.invoke` 异步执行这些工具；`job.get/list/output/artifact` 也能在 `records`
模式读取。配置示例、原生服务接口、恢复规则及协议边界见
[服务平台说明](doc/services-and-background-work.zh.md)。
服务平台交付时的回归通过 223 个测试、2,343 条断言；真实 GLM 父子 Agent 与 MCP、后台命令组合
通过全部 16 项验收检查，见[组合验收记录](doc/services-platform-results.zh.md)。

本轮会话操作与效果插件的实现及验证见[验证记录](doc/session-and-effect-plugins-results.zh.md)。

## 长会话上下文与流式输出

在本地配置中启用可信上下文插件和 provider streaming：

```clojure
{:context {:trigger-bytes 131072 :recent-bytes 32768 :summary-bytes 16384
           :summary-input-bytes 65536}
 :provider {:kind "openai-compatible" :model "YOUR_MODEL" :base-url "YOUR_BASE_URL"
            :stream true}
 :events :text}
```

`:context {}` 使用上面的默认字节数；省略 `:context` 保留原来的完整历史模式。
大小按 UTF-8 计，不是 token 估算。超阈值且可移除的历史足够多时，纯 hook 选择完整的消息组，现有模型
adapter 生成有界摘要；当前任务的全部用户输入（包括 steering）和近期消息继续保留，
普通模型请求中的工具调用与结果不会拆开。
原始事件与完整消息仍保存在 store；摘要请求、实际输入范围及结果也落库，重启可以复用。
近期大结果和不可移除的当前任务原文，不会触发无收益的反复摘要；阈值不是强制裁剪上限。
摘要请求计入原任务预算，摘要失败不会替换历史或执行它提出的工具调用；被拒响应和用量仍保留。
摘要属于有损模型输出，不能替代源码、日志或独立验证；单条无法缩减的大输入仍受原模型输入上限约束。

明确的 provider 上下文溢出会触发一次强制压缩，再重试普通请求；其他 400、认证或限流错误
不会当作溢出。强制压缩可以覆盖最近的完整工具组，但仍保留当前任务的用户输入；没有
可缩减历史时明确失败。摘要的 transcript 按 UTF-8 安全边界分片，保存滚动摘要及偏移，
最后一片成功后才替换已提交摘要。摘要输入仍溢出时逐步缩小片段；每次尝试均落库并计入预算。
摘要输入保留可见对话、调用和工具结果，省略 provider 推理字段；原始事件和近期普通请求
仍保留这些字段。摘要输出超长时，同一片段会在原字节上限内重试一次；再次超长则明确失败，
不推进该片段，也不替换已提交摘要。

`:provider {:stream true}` 接收 SSE 增量，CLI 默认把文本与工具进度实时写到 stderr，
最终 EDN 结果继续写到 stdout。`:events :none` 关闭显示，`:events :edn` 输出完整事件流。
临时增量带 request-id 和顺序号，只有完整响应通过协议验证后才提交模型结果并执行工具。
流在结束标记前中断、超时、取消或超限，都不会执行半成品工具调用。汇集的文本及工具调用字段限 8 MiB，
包含 SSE 框架开销的原始流限 64 MiB；最终 usage 与 provider metadata 保存在正式结果中。

直接嵌入时，给 `app/run-task!`、`app/resume!` 或 `app/operate!` 的 options 传入
`:on-event` 函数，可接收提交后的事实（`:durable? true`）与临时 `:model/delta`
（`:durable? false`）。回调应迅速返回；它的异常不会回滚事实或触发工具重跑。重试使用
新的 request-id，界面应丢弃失败 attempt 的临时显示。已有 `:cancelled?` 可取消正在读取的流。
这套边缘接口供后续 Web 插件复用；实现范围见[阶段计划](doc/context-and-streaming-plan.zh.md)，
首轮失败、修复及新 JVM 真实模型复用见[验证记录](doc/context-and-streaming-results.zh.md)。

## 动态操作与撤销边界

`install-plugin`、`replace-plugin`、`reorder-plugins` 和 `remove-plugin` 都只返回新
Catalog。撤销就是重新构建并发布先前保留的 Catalog/HarnessBundle 普通值，不需要
inverse 或生命周期协议。

这里的撤销只恢复声明式 Program、Root 和 registry 组合结果。已经执行过的文件、
网络、支付或其他外部副作用不会因 remove/undo 自动回滚；具体 adapter 必须按领域
需要自行实现幂等或补偿。

## 运行和验证

以下命令在 `harness/` 中执行。普通测试无需模型凭据；worker 集成测试和持久应用
入口要求 Linux、systemd 254 或更新版本的 user manager、cgroup v2、bubblewrap、Java 和
Clojure CLI。实际验证环境见[实施记录](doc/p2-implementation-status.zh.md)。

```shell
clojure -M:test -m cognitect.test-runner
clojure -M:test:integration -m cognitect.test-runner -d test -d integration
clj-kondo --lint src test dev/ca integration resources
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
变量名，宿主在实际请求时取值。workspace 必须存在，检查器快照路径由精确 allowlist 限定。

本地 GLM 使用 `:kind "openai-compatible"`，示例见
[local-glm.edn](config/local-glm.edn)。该配置不要求凭据，不发送 `max_tokens`；
如果服务需要认证，添加 `:api-key-env` 引用即可。明文 HTTP 需要显式
`:allow-http? true`。传输使用 HTTP/1.1，保留服务返回的 `reasoning` 或
`reasoning_content` 字段供后续工具调用使用。

`:max-model-requests`、`:max-candidates`、`:task-timeout-ms` 和
`:model-timeout-ms` 可以分别设为 `nil`，表示取消相应预算。省略键仍使用默认限额。
取消预算不会关闭主动取消、命令/worker 隔离及输入输出大小限制；安装后的续做和
重开恢复保留原任务的 `nil` 设置。CLI 配置需补充 `:directory` 和已存在的
`:workspace`；编码工具另需 `:coding {}`。示例中的 `:wall-time-ms` 是完整能力
测试运行器的总时长配置，不是 CLI 参数。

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

### Coding 工具

在 `app/open!` 或 CLI 的可信本地配置中加入 `:coding {}` 即可启用：

```clojure
{:directory "/absolute/path/to/new-store"
 :workspace "/absolute/path/to/project-worktree"
 :coding {:rg "/usr/bin/rg"
          :limits {:command-timeout-ms 120000}
          :read-only-mounts [{:source "/absolute/path/to/prepared-dependencies"
                             :target "/absolute/path/to/prepared-dependencies"}]}
 ;; :provider 使用上面的凭据引用配置。
 }
```

`:rg`、`:limits`、`:read-only-mounts` 都可省略。store 必须在 workspace 之外；一个
workspace 由一个 Harness 宿主管理，避免其他写入者在版本检查与发布之间更改文件。
原来的 `:allowed-paths` 继续约束检查器快照；Coding 工具使用整个显式 workspace。

| 工具 | 合同 |
|---|---|
| `read` | 相对 path、可选 offset/limit；返回 UTF-8 行窗口、字节摘要版本、续读位置和适用的 `AGENTS.md` |
| `glob` | 相对目录 path、pattern；支持 `*`、`**`、`?`，遵守 ignore 规则，结果排序且标记完整性 |
| `grep` | 相对文件或目录 path、pattern、可选 literal/limit；返回路径、行号和文本预览，执行失败与无匹配有不同结果 |
| `write` | path、content、expected_version；版本来自 read，新建使用 `"absent"`，不会覆盖竞争创建的文件 |
| `edit` | path、expected_version、edits；对同一原文唯一匹配且不重叠，全部验证后才写入 |
| `exec` | argv、可选 cwd/timeout_ms；返回状态、退出码、stdout/stderr 摘要和 execution_id |
| `exec_output` | execution_id、可选 stream/offset/limit；读取本 session 已保存日志，标记输出是否完整 |

这些工具来自普通 `:seed/workspace`、`:seed/commands`、`:seed/coding` 插件。schema 和
dispatch 引用是 map，编辑变换是纯函数；文件与进程 I/O 位于 adapter。无需添加
Cordure 内核 API。`runtime_inspect` 的 workspace section 显示启用的 Coding 工具。

`read` 默认读取 200 行，上限 2,000 行；`glob`、`grep` 默认返回 100 项，上限 1,000 项。
可信配置可在 `:coding :limits` 中分别设置 `:read-lines`／`:max-read-lines` 和
`:search-results`／`:max-search-results`。`exec_output` 默认读取 200 行，上限固定为
2,000 行。当前上限写入工具 schema，作者 trace 和真实调用都检查 `limit`；`read` 和
`exec_output` 读取更多内容时使用返回的 `next-offset` 续读。
修正与验证见[窗口上限合同](doc/window-limit-contract.zh.md)。

命令使用独立 Linux 执行配置：workspace 可写、Git metadata 和工具链只读；不联网，
不继承模型密钥，不挂载 store。每次 `exec` 使用新的 `/tmp`，临时文件不跨调用保留；
创建与使用 `/tmp` 测试数据应放在同一次调用中，工作区文件会保留。
需提前准备依赖；Clojure CLI 等工具需要缓存时，按
配置只读挂载依赖，并在 argv 中选择适当的缓存/临时目录。默认命令限时 120 秒，
`timeout_ms` 必须在 1 到 300000 之间；可信配置可通过
`:coding {:limits {:max-command-timeout-ms ...}}` 调整上限。实际上限写入工具 schema
和描述，越界错误返回参数名、提供值及允许范围。任务预算设为 `nil` 时该命令限制
仍然生效。默认内联输出 64 KiB、日志总量 8 MiB；超限停止并保留不完整状态。shell 语法需要显式
传入 `["/bin/sh" "-c" "..."]`，普通 argv 不经过 shell 解释。

文件恢复使用已持久化的前后版本和目标内容：已是目标版本则记录 reconciled；仍为
原版本且任务可继续则执行；其他版本返回冲突。命令恢复读取已有收据，或停止旧进程
后返回 unknown，绝不自动重跑。即使任务已取消或超时，也先收尾已发出的副作用。
使用同一配置重开时复用初始项目指令快照；后续 read 仍会返回当前适用的指令。

以下离线演示使用 scripted model 决定步骤，实际创建 Clojure 项目、修改代码、运行
`clojure.test`，先得到两个失败断言，再修正并得到退出码 0。参数须为新目录：

```shell
clojure -M:demo -m ca.jhuo.harness.p4-demo /tmp/cordure-p4-example
```

它验证工具与循环连接，不能代替 P4.3 的真实模型自主开发验收。

`ca.jhuo.harness.capability-runner` 保留 `cli-help`、`config-overlay` 两项 pilot 入口。
正式入口 `ca.jhuo.harness.capability-cohort` 支持全部六项任务，以及 `preflight`、
`prepare`、`run` 模式：先运行正负控制并冻结源码、任务合同和挂载依赖，再独立验收模型结果。
已有 cohort 不能重复启动，也不能在源码变化后继续使用。[试运行结果](doc/coding-agent-capability-pilot-results.zh.md)、
[DeepSeek 18 次结果](doc/coding-agent-capability-full-results.zh.md)和
[前轮 GLM 无预算结果](doc/coding-agent-capability-glm-results.zh.md)分别保留。
启动环境修正后的完整新批次见[GLM 验收报告](doc/coding-agent-capability-glm-acceptance.zh.md)。

`prepare` 的可选第四个参数是运行配置文件；省略时保留原 DeepSeek 参数和预算。
使用本地 GLM 时，配置中的 provider、`limits` 和总时长设置会写入冻结协议：

```shell
clojure -M:test:integration -m ca.jhuo.harness.capability-cohort preflight target/glm-preflight ..
clojure -M:test:integration -m ca.jhuo.harness.capability-cohort prepare target/glm-formal target/glm-preflight config/local-glm.edn
clojure -M:test:integration -m ca.jhuo.harness.capability-cohort run target/glm-formal cli-help 1
```

运行器在 `preflight` 时冻结 `rg` 的真实路径和 SHA-256，`prepare` 将该路径写入
每个任务的 `host-config.edn`，并把工具身份保存到 `protocol.edn`。任务和各阶段启动前
都会检查工具文件未变、配置与协议一致；跨服务启动会使用已保存的路径。
工具文件更换后需要重新预检和准备批次。共享启动器为项目命令和检查器统一使用
`systemd-run --expand-environment=no`，使 argv 中的 `$`、`${...}` 等原样进入隔离进程；
Shell 解释发生在目标进程中。该选项要求 systemd 254 或更新版本。

直接使用宿主配置时，可通过 `:coding` 的 `:rg` 指定固定的绝对路径。显式传入一份
与已安装配置不同的工具配置仍会触发 `:installation/incompatible`；仅省略配置重开
store 时使用已持久化的配置。

前两步不调用模型；`prepare` 创建六类各三次的 18 个独立项目，`run` 按用例和重复
编号启动其中一次。`local-glm.edn` 取消总时长、请求次数、候选次数和模型响应时限，
不发送输出 token 上限；进程取消和工具隔离仍然生效。所有运行应使用同一份冻结源码。

### 通用纯工具与检查器包管理

| 工具 | 合同 |
|---|---|
| `runtime_inspect` | section 为 runtime、authoring 或 workspace；默认返回紧凑目录，kind 选择编写合同，tool-name/tool-names 选择完整工具 schema，detail=full 获取完整目录 |
| `workspace_read` | 只读指定 allowlist 文件，内容快照记录在 command 中 |
| `plugin_manager` | check_source、save_package、validate_package、install_package、inspect_package、rollback |

`save_package` 接收 manifest 和源码文本，保存不可变 artifact，不在宿主加载代码。
编写效果工具时，一次定向查询可获取该类型合同和所需宿主工具的精确输入、输出 schema：

```clojure
{:section "authoring" :kind "effect-tool" :tool-names ["read" "write" "exec"]}
```

默认目录省略重复 schema，完整内容仍可用 `:detail "full"` 查询。已有检查器通过
`:tool-name` 选择具体任务合同；尚未安装的效果工具应显式指定 `:kind "effect-tool"`。
效果合同包含一个经过同一 worker 验证的单步读取示例，完整 manifest 与源码可配合参考。

`plugin_manager` 的 `check_source` 接收 `:entry` 和 `:source`，在普通隔离 worker 中
加载源码并解析入口；顶层表达式在隔离 worker 中求值，入口函数不调用，也不保存包或创建可安装的 evaluation。语法或加载
错误返回原有的有界编译诊断。成功返回 `validation-level=isolated-load-only` 和
`installation-eligible=false`；之后仍须 save、validate、install。源码与检查结果作为
命令事实保留。候选源码不会在宿主中加载，隔离与执行资源限制不变。

真实模型编写、跨 JVM 复用、独立输入检查及尚未结束的运行，见
[效果插件编写验收](doc/platform-authoring-results.zh.md)。

新增普通计算工具使用 `pure-tool`，不必先修改宿主任务目录，例如：

```clojure
{:format 1 :plugin-id "tool/sum" :kind "pure-tool" :tool-name "sum_values"
 :description "Sum the supplied integers." :entry "plugin/invoke"
 :input-schema {:type "object"
                :properties {:values {:type "array" :items {:type "integer"}}}
                :required ["values"] :additionalProperties false}
 :output-schema {:type "integer"}
 :examples [{:input {:values [2 3]} :output 5}
            {:input {:values []} :output 0}]}
```

对应源码是 `(ns plugin) (defn invoke [{:keys [values]}] (reduce + 0 values))`。
输入必须为 JSON 对象，字段名转为 keyword；输出可为声明 schema 支持的任意 JSON 类型。
输入参数直接传入 worker；需要文件或命令输出时，先调用 Coding 工具，再把结果数据传给新工具。
schema 使用现有子集，不支持 `oneOf`、`anyOf`、`$ref`、`pattern` 等关键词；authoring 查询列出支持项。
提供 1–16 个包含且仅包含 input/output 的示例；整个包记录含 schema 和示例不得超过 64 KiB。

通用工具通过完整组合预检、输出 schema 检查和全部作者示例后才可安装，记录级别为
`protocol-and-author-examples`，并标明 `independent-task-validation=false`。它不证明工具
在新输入上的业务正确性，仍需独立任务验证。通用包不接受 capabilities，也不能占用可信
检查器名称。同一 plugin-id 的后续版本不能更换 kind、format 或 tool-name；名称冲突仍拒绝。

### 带副作用的工具包

`effect-tool` 用纯 Clojure 组织宿主已授权的操作。固定入口 `plugin/step` 每次在新隔离
worker 中执行，接收 `{:input 原始参数 :results 已完成步骤}`；结果历史中的每项为
`{:tool 名称 :arguments 参数 :result 结果}`。入口只能返回以下两种对象：

```clojure
{:type "call" :tool "read" :arguments {:path "notes.txt"}}
{:type "done" :output 最终JSON值}
```

manifest 使用 `:kind "effect-tool"`、`:entry "plugin/step"`，提供 input/output-schema、
`:effects ["read" "write"]` 和 1–16 个 `{:input ... :effects [...] :output ...}` 示例。
示例 effects 按执行顺序记录 tool、arguments 和模拟 result。安装只运行纯 worker 与模拟
trace，逐项核对调用参数、结果 schema、最终输出及重复性，不执行真实 I/O。验证标记为
`protocol-and-author-traces`、`independent-task-validation=false`。
样例及每步 trace 的字段集合是封闭的。缺少字段、额外字段、未声明工具等错误通过
`details.problems` 返回样例索引、步骤索引和字段路径，一次最多返回 20 项，便于模型修正。
运行作者 trace 后的拒绝也保留失败 case、步骤和 schema 字段路径；调用或最终输出不同
时返回预期与实际值的预览，每项最多 1,024 个字符，不影响原有接受条件。

可信宿主配置单独授予工具，声明本身不会扩大权限：

```clojure
{:coding {}
 :effects {:allow-tools ["read" "glob" "grep" "write" "edit" "exec" "exec_output" "http_request"]
           :http {:origins {"https://api.example.com"
                            {:methods ["GET" "POST"]
                             :credential {:env "EXAMPLE_API_TOKEN"
                                          :header "Authorization" :prefix "Bearer "}}}
                  :timeout-ms 30000 :response-bytes 262144}}}
```

省略 effects 时不授予可安装包任何效果。授权只能引用已有可信 seed 工具；不允许调用
包管理、其他安装包或递归。HTTP 需要精确 origin/method 授权，不跟随重定向；凭据在发送时
按环境变量名读取，不进入候选 worker 或持久请求。请求体最多 256 KiB，响应有独立上限，
超出部分标为 truncated。HTTP 实现使用 JDK 的异步请求与取消接口，参见
[JDK HttpClient 合同](https://docs.oracle.com/en/java/javase/21/docs/api/java.net.http/java/net/http/HttpClient.html)。

一次工具调用最多 32 个效果步骤；任务 options 的 `:limits {:max-effect-steps 8}` 等配置
可以进一步降低上限。调用固定开始时的 bundle。每步先保存决策及准备好的
请求，再执行并保存结果。重启复用已完成步骤；写入按既有文件版本合同核对，exec 或
非幂等 HTTP 结果 unknown 时停止工作流并返回收据，不自动重发或继续下一步。取消和
deadline 阻止新操作，已发出的效果仍先结算。插件内部读到的 AGENTS.md 不算模型已见；
需要新的项目指令时返回诊断，由模型看到后再调用。

包升级与局部回退沿用原有发布协议；已经发生的文件、命令和网络效果不会随包回退撤销。

### 可信检查器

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

`validate_package` 需要 package-id 和 expected-revision。检查器使用可信 suite，纯工具
和效果工具分别使用作者示例与 trace；评估绑定精确 package、候选组合、配置、host/worker
及 policy/suite。`install_package` 还需 evaluation-id；过期评估和竞争失败不覆盖现有安装。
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

当前支持同 host-build-id/worker-runtime-id 的源代码发行版恢复，以及在关闭边界导出、
跨构建导入会话对话。对话导入不迁移已安装包、活跃 continuation 或外部命令状态。
服务、后台任务和隔离的子 Agent 已提供；JAR 发行版、完整执行存储的跨构建迁移、
worker 池、自动 artifact GC 和同一工具批次内的并行执行尚未提供。
SQLite 持久性依赖底层存储，未验证断电损坏；隔离、重复性和 oracle 测试不证明任意
程序纯度。外部副作用不随 Catalog 撤销或事实 replay 自动回滚。

[上游种子能力对比](doc/upstream-seed-capabilities-comparison.zh.md)记录有意保留的
函数式取舍；[P2 计划](doc/self-improving-harness-development-plan-p2.zh.md)定义阶段及验收条件。
[前阶段实施记录](doc/p2-implementation-status.zh.md)保留 P2.0—P2.4 的离线证据，
P2 的真实生成与完整故障验证结果见[真实模型验收记录](doc/p2-real-model-validation.zh.md)。
多工具扩展的合同、作用域和验收要求见[P3 计划](doc/self-improving-harness-development-plan-p3.zh.md)。
当前多工具与真实仓库结果见[P3 验证记录](doc/p3-implementation-status.zh.md)。
