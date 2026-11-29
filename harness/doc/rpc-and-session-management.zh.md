# RPC、会话管理与跨构建迁移

入口为 `ca.jhuo.harness.rpc`。协议使用 [JSON-RPC 2.0](https://www.jsonrpc.org/specification)
的请求、响应、通知和批量消息结构；传输是 UTF-8、每行一个 JSON 消息的 stdio。
当前入口供启动宿主进程的可信本地客户端使用。

```shell
clojure -M:run -m ca.jhuo.harness.rpc config.edn
clojure -M:run -m ca.jhuo.harness.rpc config.edn records
```

普通模式打开一个执行宿主；同一连接支持多个会话，各会话仍串行执行。
`records` 模式以 SQLite 只读连接打开已有 store，不初始化模型、worker 或安装，也不创建或迁移数据库表。
因此旧构建的记录可以独立查询和导出；只读连接也能查看正在运行的宿主已经提交的事实。
stdout 只含 JSON 协议消息，stderr 保留诊断。

## 请求与异步结果

客户端启动任务：

```json
{"jsonrpc":"2.0","id":"request-1","method":"session.run","params":{"session":"work","content":"检查当前项目的测试","operation-id":"client-operation-1"}}
```

响应的 `result` 是操作收据，包含 `operation/id`、`rpc/request-id`、`session/id`、
`operation/type`、`status` 和创建时间。`queued` 只说明操作已经持久接受，任务结果在结算收据的 `result` 中。
可以用 `operation.get` 查询，或接收 `harness.event` 中的 `operation/settled`。

启动通知 `harness.ready` 给出 API 版本、模式、数据目录身份 `store/id` 和方法目录。
后续 `harness.event` 的 `params` 含 `operation/id`、`rpc/request-id`、`session/id` 和 `event`。
其中模型的 `request/id` 是模型调用身份，`rpc/request-id` 是客户端请求身份，两者用途不同。
流式 delta 是观察数据；有 `durable?=true` 的会话事实可以按 `event/seq` 从 `session.events` 补读。
操作结算收据独立保存在 operations 表中。

事件可能先于启动响应到达；不同会话、不同请求的响应允许交错。
客户端必须按请求 ID、操作 ID、会话 ID 关联消息，并持续读取输出。
无 `id` 的通知没有响应；显式 `id: null` 仍有响应。批量请求返回对应响应数组，通知不占响应项。
空批量、非法 JSON、错误参数和未知方法分别返回结构化错误。

## 方法

所有方法采用命名参数。表中括号表示可选字段。

| 方法 | 参数 | 作用 |
|---|---|---|
| `system.info` | 无 | 版本、模式、方法、数据目录及当前安装身份 |
| `system.shutdown` | 无 | 停止接收新工作，取消并结算已接受的操作 |
| `runtime.inspect` | `(section, kind, detail, tool-name, tool-names)` | 查询当前运行时或编写合同 |
| `session.list` | `(after, limit, include-archived)` | 按会话 ID 分页浏览 |
| `session.get` | `session, (include-messages)` | 投影状态，按需包含消息与摘要 |
| `session.events` | `session, (after, limit)` | 按事件序号分页读取持久事实 |
| `session.transcript` | `session, (before, limit)` | 有界消息显示页；默认最新 40 条，最多 100 条 |
| `session.message` | `session, index, (part, offset, limit, sha256)` | 读取单条消息的完整文本或工具调用参数，按 Unicode 码点分页 |
| `session.pending` | `session` | 待处理输入 |
| `session.update` | `session, (title, archived)` | 更新标题或归档标记；不重写原事件 |
| `session.run` | `session, content, (operation-id, options)` | 异步运行新的任务 |
| `session.resume` | `session, (operation-id, options)` | 显式恢复及处理剩余输入 |
| `session.enqueue` | `session, content, (input-id, mode, options)` | 持久追加 `steer` 或 `follow-up` 输入 |
| `session.cancel` | `session` | 取消活动操作并暂停该会话的待处理输入 |
| `session.fork` | `source, target, (through)` | 从已关闭 turn 的边界分支 |
| `session.export` | `session, (path)` | 返回完整来源档案，或写入一个新文件 |
| `session.import` | `session, archive` 或 `session, path`，以及 `(through)` | 导入到新的会话 |
| `operation.get` | `operation-id` | 查看一项持久收据 |
| `operation.list` | `(session, limit)` | 查看最近的操作收据 |
| `tool.invoke` | `session, tool, arguments, (operation-id, options)` | 异步执行显式操作工具，返回操作收据 |
| `platform.info` | 无 | 已配置的服务、任务和子 Agent profile |
| `job.get` | `job-id` | 查询任务状态和结果 |
| `job.list` | `(session, after, limit)` | 按持久 cursor 分页，limit 最多 200 |
| `job.output` | `job-id, (stream, offset, limit, attempt)` | 读取 stdout/stderr/events/reply 的行窗口 |
| `job.artifact` | `job-id, path, (offset, limit, attempt)` | 读取子 Agent 的已封存输出文件 |
| `job.output-content` | `job-id, (stream, offset, limit, attempt, sha256)` | 按 Unicode 码点读取原始输出，保留换行并支持超长单行 |
| `job.artifact-content` | `job-id, path, (offset, limit, attempt, sha256)` | 按 Unicode 码点读取已封存文件的完整文本 |
| `job.cancel` | `job-id` | 取消后台任务；与会话取消独立 |

`records` 模式提供查询、导出、操作收据查询和关闭；执行、运行时合同查询、fork、import 和元数据更新需普通模式。
查询与导出不调用模型。导出文件只允许新建，权限为当前用户读写，已有文件不会覆盖。
任务查询、日志及 artifact 读取也支持 `records` 模式；平台运行时检查、工具执行和任务取消需要普通模式。
stdio 连接属于受信任的宿主操作者，可以跨会话查询任务；模型工具只可操作所属会话的任务。

`session.transcript` 在同一个事实快照中返回 `event/seq`、`total`、`state`、`metadata`、`pending`、
`entries` 和 `next-before`。消息 `index` 从零开始，追加事实不会改变既有索引；`before` 是
排他的消息索引游标。文本预览保留完整 Unicode 码点，最多 4096 个，并提供 `truncated?`。
`metadata` 包含标题和归档状态，不依赖客户端当前是否列出了该会话。
`model-request/id` 标识当前等待的模型请求，供客户端丢弃已经过期的流式预览。原始内容仍在
`session.get`、`session.events` 和完整导出中。该查询也支持 `records` 模式。

`session.message` 的 `index` 对应 transcript 索引；`part` 默认为 `content`，也接受 `tool-calls`。
字符串内容保持原样，其他内容和工具调用参数以规范 EDN 文本返回。三种 `*-content` / 消息文本查询
均以零为起点的 `offset` 和码点数 `limit` 分页，默认 8192，最大 16384；返回 `text`、`offset`、
`total`、`next-offset` 和全文 `sha256`，末页的 `next-offset` 为 `null`。空内容返回空字符串、
`total: 0` 和空游标；offset 可以等于 total，但不能超出。

客户端从第二次读取起可携带首个响应的 `sha256`，内容变化时收到 `content/changed`，避免混合
不同版本。任务查询可显式固定 `attempt`；封存文件仍检查所属任务、声明路径和封存摘要。
这些查询支持 `records` 模式，不修改执行事实。原有 `job.output` / `job.artifact` 保留从 1 开始的
行窗口合同；新文本接口不受单行 64 KiB 预览限制，仍遵守原文件和输出总量边界。

`system.info.active-installation` 包含 `host-build-id` 和 `worker-runtime-id`。
`system.info.store/id` 是数据库随机种子与规范化数据目录路径共同生成的不透明身份。
同目录重启和符号链接别名保留该身份；复制或移动到另一目录，以及原位置重新创建数据库，会改变身份。
首次以执行模式打开旧 store 时写入种子；只读 `records` 模式不补写旧数据库，缺少种子时返回 `null`。
[Workbench](../../workbench/README.md) 将页面连接与 stdio 进程生命周期分开；关闭网页
不会触发本节后述的 stdio EOF 行为。其 HTTP 写入边界另外要求 `X-Cordure-Store` 与当前身份一致；
本节的可信 stdio 请求不增加该参数。
工作台支持 `--mode records`，只读 HTTP 入口额外拒绝全部执行与修改方法、运行时查询、未知方法及
带服务器 `path` 的导出；浏览器下载不受影响。关闭只读进程使用 `X-Cordure-Host` 核对当前进程代次，
可兼容 `store/id: null` 的旧记录库。普通执行模式的停止操作仍使用目录身份检查。

`options` 允许 `required-capabilities` 和 `limits`。远程请求可设置以下四项任务预算：

```json
{"limits":{"max-model-requests":null,"max-candidates":null,"task-timeout-ms":null,"model-timeout-ms":null}}
```

`null` 表示无对应预算；worker 的隔离、输出和资源限制由宿主控制。
未指定项继承配置与既有默认值。`max_tokens` 属于 provider 配置，不由 RPC 添加。

## 幂等、关闭与恢复

为有重试可能的 `run`、`resume`、`tool.invoke` 指定稳定的 `operation-id`。相同 ID、相同请求返回已有收据，
不会再次调用模型；相同 ID、不同内容会拒绝。省略时宿主生成 UUID。
追加输入使用独立的 `input-id`，沿用已有持久队列的幂等规则。

同一会话已有执行操作时，新 `run` 或 `resume` 返回 busy；追加输入和取消仍可使用。
输入先落库，再唤醒执行。执行容量释放与当前任务完成的竞态不会丢失这次唤醒。
取消也覆盖已接受但尚未开始的操作；取消后的输入保留，显式 resume 才继续。

EOF、输出管道断开或输出消费者持续落后都会关闭连接并取消活动工作。
宿主等待适配器的持久结算后释放 store；标准输出的错误通过 PrintStream 的 `checkError` 检测。
进程被强制终止后，再次打开会把 queued/running 收据标为 interrupted，不自动执行。
客户端先查询会话和收据，再用新的操作 ID 显式 resume。既有工具的恢复规则仍决定外部效果是否可重试。
取消服务调用时，外层操作可为 `cancelled`，其结果中仍保留 `unknown` 服务收据；
取消不能证明远端效果未发生。后台任务不会随父会话的取消而停止，使用 `job.cancel` 显式取消。
详见[服务平台的收据和恢复规则](services-and-background-work.zh.md)。

边界包括：单帧 16 MiB、每批最多 64 个请求、单项输入 256 KiB；默认 4 个执行线程、
最多 32 个已接受的会话操作。每个会话的输入队列仍为最多 128 项。
这些是传输、内存与并发边界，不是模型请求数或模型时长预算。

## 迁移的身份语义

导出包含原始事件、continuation 记录和原安装的 revision、bundle、host-build、worker-runtime 身份。
JSON 包装中的 canonical EDN payload 保留原有 keyword、数值和事件内容；SHA-256 检查内容一致性。
它是完整性校验，不是来源签名。

导入先检查格式、内容摘要、事件顺序、投影和安装引用，再选择一个已关闭 turn 的边界。
省略 `through` 使用最近边界。目标必须是新的会话；相同导入可重复提交。
目标只追加一个 `session/imported` 事件，并接续该边界的消息与摘要。
原执行事实作为不可变来源档案保存，仍具有原构建身份；旧队列、命令和 continuation 不会成为新会话的待执行工作。
工作区、安装包和 provider 配置由目标宿主提供。

重复迁移时，来源档案按内容摘要展开成一个有引用的集合，避免把旧档案反复嵌套成转义字符串。
再次导出会包含这些来源，保留原始事件以供检查。
归档 payload 的上限为 128 MiB；超过 JSON 单帧边界时应使用 `path` 形式在本机导出、导入。

实现保持原来的事件格式版本 1，为 import 增加新的事件类型；旧代码不应尝试执行含该新事件的 store。
这项兼容性检查与宿主构建身份检查分别生效。

## 验证

新增定向测试目前为 12 个测试、147 条断言，全部通过。
它们使用真实 JVM 子进程验证请求与事件关联、长模型调用期间的控制、强制退出后的显式恢复、
真实输出断流、EOF 结算、错误帧恢复、批量与通知、排队唤醒，以及跨构建和重复迁移。
只读兼容测试使用缺少新表的 v1 数据库，并检查查询前后的数据库文件哈希。
完整回归已通过：Harness 165 个测试、1,972 条断言；Core 43 个测试、198 条断言的源码哈希与原通过记录相同。
合计 208 个测试、2,170 条断言，零失败、零错误。40 个 Harness 测试命名空间恰好各执行一次，
lint 为零错误、零警告。日志、源码哈希、退出码和核验脚本见 `rpc-platform-evidence/checks/`。
此后补上导出外层文件大小的写入前检查，使用同一个读取上限；迁移专项重跑 3 个测试、56 条断言通过，
日志与补丁见 `rpc-platform-evidence/checks-archive-boundary/`。上述完整回归对应补丁前的冻结源码，
没有把它标成修改后的重跑结果。
后续服务平台阶段已在包含该补丁的最终源码上重新执行全部 Harness 回归，结果见
[服务平台完整回归](services-platform-results.zh.md)。
