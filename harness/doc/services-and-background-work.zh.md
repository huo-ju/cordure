# 服务插件、MCP、后台任务与子 Agent

这些能力位于 Harness 宿主层，Cordure 内核保持不变。`:platform` 是可选配置。
原有模型工具包仍经隔离 worker、评估和安装发布；服务插件则由嵌入宿主的可信代码提供 factory。
运行时不加载模型提供的服务实现，也不因为服务声明或 MCP 工具描述而增加授权。

## 配置与调用

在已有含 `:directory`、`:workspace`、`:provider` 的配置中加入：

```clojure
{:coding {}
 :effects {:allow-tools ["read" "write"]}
 :platform
 {:services
  {:declarations
   [{:id "catalog" :type "mcp"
     :spec {:transport "http"
            :url "https://your-service.example/mcp"
            :credential {:env "CATALOG_TOKEN" :prefix "Bearer "}}}]
   :grants {"catalog" {:tools ["lookup"]}}}
  :jobs
  {:max-running 4 :max-queued 32
   :profiles {"check" {:argv ["/usr/bin/python3" "check.py"] :cwd "."}}}
  :agents
  {:profiles
   {"reviewer" {:instructions "Read input.txt and write your findings to review.txt."
                :input-paths ["input.txt"] :output-paths ["review.txt"]
                :coding? true :effects ["read" "write"]}}}}}
```

服务地址、工具名和命令需要替换成部署环境实际提供的内容。命令 profile 的 argv 是宿主
预先授权的命令，不由模型任意替换；只有 `:allow-arguments? true` 才接受额外参数。
`:timeout-ms` 可显式限制命令时长，默认没有时长预算。命令使用已有 coding 的工作区隔离、
网络隔离、进程组与资源限制；会修改父工作区的命令仍会修改该工作区。

本地 MCP 服务的 `:spec` 示例：

```clojure
{:transport "stdio"
 :argv ["/absolute/path/to/mcp-server" "--stdio"]
 :directory "/absolute/path/to/service-directory"
 :env-refs {"SERVICE_TOKEN" "CATALOG_TOKEN"}}
```

stdio 服务是显式配置的可信宿主程序，拥有宿主用户的文件和网络权限；cgroup 约束其资源和
生命周期，不提供文件系统沙箱。子进程环境清空后只传入最小 PATH/LANG 和声明的变量引用。
配置、数据库和模型工具结果不保存解析后的凭据；精确匹配的凭据值在 MCP 返回内容中被遮盖，
stderr 被排空但不持久化。不要将凭据写进 argv、URL 或普通配置字段。

四个模型工具也可通过 `app/invoke-tool!` 或 RPC `tool.invoke` 使用：

| 工具 | 常用调用 |
|---|---|
| `service_manager` | `list`；`start/stop` 加 `service`；`tools` 查询精确合同；`receipt` 加 `receipt_id` |
| `service_call` | `service`、`tool`、`arguments` |
| `job_manager` | `profiles`；`start` 加 `profile`、可选 `job_id/arguments`；`get/list/cancel/join/output/artifact/resume` |
| `agent_start` | `profile`、`task`、可选 `job_id` |

例如先用 `service_manager` 的 `start` 启动 `catalog`，通过 `tools` 读取被授权工具的
inputSchema/outputSchema，再调用 `service_call`。`job_manager start` 和 `agent_start`
返回 `queued` 任务记录，父会话可继续运行；随后用相同任务 ID 查询或 join。
`join` 单次最多等待 30 秒，不取消任务。任务 ID 在一个 store 内唯一，属于发起会话。
重复 ID 与原输入一致时返回原记录；输入不同则拒绝。省略 ID 时使用持久工具命令 ID。

## 收据、关闭与恢复

服务调用在发送前落库。相同收据身份只返回既有结果，不再次调用远端。
参数不符合 schema 或未授权时不会接纳调用；接纳后断线、取消、输出不符合 schema，
或宿主中断，都可能意味着效果已经发生，因此收据为 `unknown`。
`isError` 是 MCP 工具执行结果的一部分，不会被改写成传输成功或自动重试。

服务需要显式启动；工具清单在当前连接内固定。收到清单变更通知后拒绝后续调用，需要显式
stop/start 重新获取合同。重启清理已记录的 stdio 服务进程组，将未结算收据标为未知，
不自动连接、初始化或重发请求。HTTP 关闭会尽力删除已建立的远端会话。

任务也先持久接纳再调度，日志和结果收据归属于同一个任务与 attempt。正常关闭等待已接纳
工作结算；强制终止后，宿主先清理遗留进程组，再使用可验证的收据恢复已知结果。
无收据的运行中命令标为 `unknown`，排队任务和被中断的子 Agent 标为 `interrupted`。
不会自动重启命令。子 Agent 只有显式 `job_manager resume` 才在原 child store 继续，
增加 attempt，保留先前日志，并沿用已有工具的恢复规则。
上一 attempt 尚未退出调度登记时，resume 返回 `job/busy`，不会创建并发的替代 attempt。

任务独立于父会话：取消父会话不取消已经接纳的后台任务；使用 `job_manager cancel`
或 RPC `job.cancel`。取消排队任务会阻止其执行；运行中的命令终止整个已记录进程组。
收据写入失败时保留 `unknown`，不会把内存中的成功返回当成持久完成。

## 子 Agent 的边界

启动时只复制 profile 指定的 UTF-8 输入文件，拒绝路径逃逸和符号链接，总输入最多 4 MiB。
子 Agent 使用自己的工作区、store、会话和事件记录，继承 provider 与上下文配置。
`:coding? true` 授予子工作区内的 coding 工具；`:effects` 约束它编写的效果插件可调用的
宿主工具，必须是父宿主授权的子集。它不继承平台服务、命令 profile 或进一步创建子 Agent 的能力。

四项模型预算继承当前任务，再由 profile 的 `:limits` 显式覆盖；未提供预算时保持 nil。
profile 可用的键是 `:max-model-requests`、`:max-candidates`、`:task-timeout-ms` 和
`:model-timeout-ms`。执行隔离的资源边界仍然生效。

父工作区不因子 Agent 的编辑改变。完成后只封存 `:output-paths` 指定的文件，总量最多
512 KiB，记录 SHA-256；缺失文件列在 `:missing`。通过 `job_manager artifact` 或
RPC `job.artifact` 分页读取封存副本，后续子工作区修改不改变副本。父会话决定如何采用结果。
回复预览最多 16,384 个 Unicode 码点；完整回复用 `output` 的 `reply` 流读取。
`events` 提供最多 1 MiB 的事件身份索引，完整事件仍在子 store 中；截断有显式标记。
日志窗口最多 64 KiB，支持 `offset/limit/attempt`，不把大段日志塞回模型上下文。
命令日志的总上限来自原 coding 配置，离线读取沿用持久化配置；子回复和事件索引分别使用
8 MiB 和 1 MiB 上限，不受较小的命令输出上限影响。

## 原生服务插件接口

嵌入式 `app/open!` 接受 `:service-types`，将类型名映射到可信 factory：

```clojure
{"my-service"
 {:build-id "my-service-v1"
  :configure! (fn [spec] validated-spec)
  :open! (fn [spec {:keys [context unit dependencies]}]
           {:info {:name "my-service"}
            :tools [{:name "lookup" :inputSchema input-schema :outputSchema output-schema}]
            :alive? (fn [] connected?)
            :invoke! (fn [tool arguments context] mcp-shaped-result)
            :close! (fn [] close-resources)})}}
```

示例中的实现和变量由宿主提供。`configure!` 只规范化声明，不启动服务；`open!` 才创建资源。
factory 必须响应 context 中的取消/截止时间，并正确关闭资源。build-id 随实现语义变化，
与规范化声明一起持久绑定到安装身份；内置 `mcp` 类型不可覆盖。普通 EDN 配置不能加载函数。
不同服务的关闭均会被尝试，单个 factory 报错不会跳过其余服务。

### 服务依赖和实例关闭

需要在运行或清理期间使用其他服务的 factory，可以在本服务的声明中指定精确的依赖和工具。

```clojure
{:id "indexer" :type "my-service"
 :spec {}
 :dependencies {"catalog" ["lookup"]}}
```

先显式启动 `catalog`，再启动 `indexer`。依赖图必须无环，每个依赖工具必须已在对应服务的
`:grants` 中授权。空工具列表只建立生命周期依赖。上例的 factory 可从
`(get dependencies "catalog")` 读取 `:generation` 和 `:invoke!`。调用形如
`(invoke! "lookup" {:id 42})`，也可传入第三个参数指定取消或截止时间。调用使用绑定代际的
工具 schema 和输出上限，属于可信 factory 自己的操作。模型的 `service_call` 仍使用独立的
持久收据。

停止提供者会立即撤下它和传递依赖者的当前代际，阻止新的绑定和普通调用。每个依赖者清理完毕后，
宿主才会关闭它所持有的提供者。factory 的 `:close!` 可同步完成，也可返回代表全部清理已完成的
`CompletionStage` 或 JVM `Future`，包括 Clojure future。清理可以用已捕获的 `:invoke!`
继续访问原代际，且无需沿用启动请求的取消上下文。清理结算后，能力撤销。可信 factory 须让返回值
涵盖所有清理工作，并自行释放启动失败前尚未交给宿主的资源。

原代际正在清理时，显式启动可以发布新的代际，新的依赖者可绑定到它。旧能力始终指向原实例，
旧的关闭结果也不会覆盖新代际的状态。已停止的依赖者需要显式启动。关闭宿主会等待所有代际
及已接纳的收据操作结算。清理报错时，当前代际状态记为 `failed` 并保留待清理标记，宿主仍会
尝试关闭同批其他资源。每个代际的 systemd unit 单独记录，异常退出后重开会尝试清理尚未结算的
进程组，包括已被替换的代际。重开不会重新执行 factory 的清理回调或重放远端调用。

## MCP 与 schema 支持范围

实现明确支持 [MCP 2025-11-25 生命周期](https://modelcontextprotocol.io/specification/2025-11-25/basic/lifecycle)
和该版本的 [stdio / Streamable HTTP](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports)：
initialize、initialized、版本及 tools 能力校验、分页 tools/list、tools/call、JSON/SSE 响应、
会话与版本 header，以及[请求取消通知](https://modelcontextprotocol.io/specification/2025-11-25/basic/utilities/cancellation)。
不协商其他协议版本；不实现 resources/prompts、sampling/elicitation、OAuth、GET 订阅、
SSE 续传或自动重连。HTTP 默认要求 HTTPS，开发测试需显式 `:allow-http? true`；不跟随重定向。

外部工具使用独立的 [networknt JSON Schema Validator](https://github.com/networknt/json-schema-validator)
2.0.8，保持原 schema 的约束；不转换成已有包合同的小型 schema 方言。
支持 Draft 4/6/7/2019-09/2020-12，默认 2020-12；format 沿用对应方言的 annotation 语义。
支持本地无环 JSON Pointer `$ref`，拒绝远程/classpath 引用、递归引用、动态引用、ID/anchor
作用域；pattern 使用 RE2，拒绝其不支持的反向引用和环视。schema 最多 256 KiB、展开节点
4096、深度 40；值最多 1 MiB。以上边界会明确拒绝不支持的合同。

服务最多 32 个，每个最多 256 个工具。每个服务代际的普通调用和可信依赖调用各最多 32 个并发。
MCP 消息默认最多
1 MiB，可配置至 4 MiB；单次 SSE 流最多消息上限的 8 倍。默认请求超时 30 秒，可配置至
300 秒。任务默认同时运行 4 个、排队 32 个，可配置上限分别为 16 和 256。

## 验证

集成测试启动独立 Python MCP 服务和真实 RPC JVM，覆盖 stdio、HTTP JSON/SSE、凭据遮盖、
schema、取消、清单变化、断线后未知收据，以及宿主强制退出后的进程清理和禁止自动重放。
命令在实际隔离进程中执行；子 Agent 用脚本模型验证快照、独立 store、输出封存、禁止递归、
中断后显式恢复和父会话继续运行。脚本模型测试不等同于真实模型成功率。
完整回归和真实模型流程见[组合验收记录](services-platform-results.zh.md)，失败记录保留。
