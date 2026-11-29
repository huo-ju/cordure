# Cordure 本地工作台

通过浏览器操作同一个持久 Harness 宿主：对话、流式输出、运行中补充要求、任务排队、
暂停与继续、会话分支、插件卸载与回退、服务控制、后台命令和子 Agent 结果。

## 启动

需要 Node.js 22 或更高版本，以及能运行 [Harness](../harness/README.md) 的 Clojure、
JVM、Linux user systemd、cgroup v2 和 bubblewrap 环境。日常运行只使用 Node 内置模块，
不需要 `npm install` 或前端构建。

1. 复制 [config.example.edn](config.example.edn)，填写独立的数据目录、项目工作区和模型配置。
   现有 [GLM 配置](../harness/config/local-glm.edn) 的 `:provider`、`:limits` 可以直接复制使用。
   所有目录建议使用绝对路径；宿主进程的工作目录固定为仓库的 `harness/`。
2. 在仓库根目录启动：

   ```sh
   node workbench/server.mjs --config /absolute/path/config.edn --port 8766
   ```

3. 打开终端打印的完整链接。链接包含本次启动的连接密钥；页面保存到当前浏览器标签的
   sessionStorage 后会移除地址栏中的密钥。服务只监听 `127.0.0.1`。

`--port 0` 自动选择空闲端口。`--clojure /absolute/path/clojure` 指定启动器。
`--check` 只检查配置文件可读性与启动器路径，不打开 store；真正启动时由 Harness 检查
配置、构建身份和隔离环境。错误可在终端或页面的“运行状态 / 启动诊断”查看。

浏览器刷新或关闭只会断开观察连接，任务仍由 Node 桥接进程持有的宿主执行。
关闭终端或按 Ctrl+C 会关闭桥接服务，并让宿主取消、结算已接受的工作后释放 store。
需要长期运行时，可将以上命令交给已有的本机进程管理器。

## 日常操作

- **对话**：默认在空闲时开始任务，运行中发送的输入作为补充要求。输入方式可显式选择
  “排队为下一个任务”或“补充到当前任务”。Ctrl/⌘ + Enter 发送，Enter 换行。
- **暂停和继续**：暂停会持久保留尚未消费的输入。宿主崩溃或停止后，需要启动宿主并在
  对应会话点击“继续”。重新连接、刷新和启动宿主都不会自动重放任务。
- **请求结果未知**：页面按数据目录保存原操作 ID 或输入 ID。“核对并重试”先查询收据；没有收据时
  沿用原身份提交。同目录重启后仍可核对；连接另一目录时，原请求留在原目录，不会带入新目录。
  旧版页面留下的请求没有目录身份，只能查看原文并核对原会话的操作记录，不提供自动重发。
- **管理操作中断**：选择侧栏的“工作台操作”，在会话详情核对收据，再点击“继续”显式恢复。
  该会话不接收普通聊天输入；插件和服务等新操作仍从对应页面发起。
- **会话管理**：重命名、归档、浏览历史和从已关闭的 turn 创建分支。分支共享项目工作区，
  不复制文件。在“运行状态”导出当前会话，或导入已有 JSON 档案。
- **插件**：查看工具合同；按历史安装版本回退单个插件；从当前安装卸载插件。
  创建和安装插件仍可在对话中交给 Agent 完成。内置工具单独展示。
- **任务与服务**：启动或停止已经配置的服务，查看工具目录；从配置的 profile 启动后台
  命令或子 Agent；查看状态、分页日志、封存 artifact，取消任务或显式恢复子 Agent。
  子 Agent 的输出不会自动合入父工作区。

页面一次加载最近 40 条消息，可继续向前翻页。每条消息最多显示 4096 个 Unicode 码点，
超出的内容会明确标为预览；原始事件和导出内容保持完整。浏览器导入上限为 15 MiB，
更大的档案使用[本机 RPC 的 path 导入](../harness/doc/rpc-and-session-management.zh.md)。
即时流式文本是观察数据，断线后以宿主的持久会话投影恢复内容。
会话和任务列表的刷新会保留已加载的分页范围。切换归档过滤条件时重新加载列表；
切换任务、日志流、日志页或执行次数后，旧请求的晚到结果不会覆盖当前选择。

同一标签页打开另一个工作台的完整连接链接时，会更新连接密钥并核对数据目录身份，
即使两个工作台先后使用同一端口。选中的会话和未确认请求按目录分别保存。
重新连接原目录可恢复原选择；复制数据库到另一目录或在原位置新建数据库会得到不同身份。

store 绑定宿主构建和 Worker 运行时。升级 Harness 源码后，如原 store 不兼容，使用原构建
或 RPC `records` 模式导出会话，在新数据目录导入。导入接续已关闭的对话，不移植旧执行身份、
未完成命令或已安装插件。完整语义见[会话迁移文档](../harness/doc/rpc-and-session-management.zh.md)。

## 插件卸载

`plugin_manager` 的 `uninstall` 要求 `plugin-id` 和 `expected-revision`。宿主构建一个移除该插件的
完整安装，原子提交安装、操作结果和唯一 continuation。并发修改导致 revision 变化时拒绝旧请求。

卸载影响后续 turn。已经捕获旧安装的 turn 和 continuation 继续使用其原版本；历史包、
安装记录和执行事实保留。卸载不撤销文件修改、命令或远端效果。被当前任务要求的工具不能移除；
旧式非空候选能力要求也会阻止卸载。重新安装历史包需要针对当前 revision 重新验证。

也可以使用 CLI：

```sh
cd harness
clojure -M:run -m ca.jhuo.harness.cli uninstall /absolute/path/config.edn operator-session workflow/labels
```

CLI 与工作台不能同时持有同一个执行 store；已经运行工作台时，直接使用页面操作。

## 实现边界

`server.mjs` 持有唯一 `RpcHost`，通过 stdio 连接 Harness；每个页面通过 HTTP 请求和 SSE
观察该宿主。不同页面的 RPC 请求 ID 会重新映射，断开或落后的 SSE 消费者只影响自己的连接。
HTTP 请求校验连接密钥、Host 和 Origin；页面用文本节点显示模型与工具内容。

`harness.ready` 和 `system.info` 提供 `store/id`。HTTP 写请求及 `/api/host/stop` 必须携带
与当前宿主一致的 `X-Cordure-Store` 请求头；缺失、未取得或不匹配时返回 HTTP 409，
不会把请求转发给宿主。包括带 `path` 的 `session.export`，以及未知的 RPC 方法。
只读查询和首次启动宿主不要求这个请求头；可信 stdio RPC 的原参数合同保持不变。

桥接层不保存另一份会话或插件状态，不执行模型循环，不改变 worker 的隔离和效果收据规则。
运行请求必须提供稳定身份；宿主退出后不自动重启，也不自动恢复操作。

## 验证

开发测试需要安装固定版本的 Playwright；系统 Chromium 可用时不需要下载浏览器：

```sh
cd workbench
npm ci
npm test
npm run test:browser
```

默认浏览器路径为 `/usr/bin/chromium`；可用 `PLAYWRIGHT_CHROMIUM_EXECUTABLE` 覆盖。
`npm test` 包含桥接故障测试和真实 Harness 进程测试；浏览器测试使用真实 Harness 与脚本模型，
覆盖刷新、断网恢复、排队、暂停、插件与服务操作、后台结果和窄屏导航。
另用两个真实数据目录验证丢失响应后的同目录去重和跨目录拒绝，并用可控 RPC 响应验证
多标签页分页、过滤切换、任务详情和日志的乱序返回。

真实模型验收是显式运行项，需要一个**尚不存在**的输出目录：

```sh
npm run test:live -- ../harness/config/local-glm.edn ../harness/target/workbench-live-new
```

该任务通过浏览器提交代码修复、效果插件创建、新 JVM 复用和服务/后台/子 Agent 工作流。
代码修复另在只读隔离进程中运行公开测试、独立输入和 CLI 检查，效果插件再接受五组独立输入。
目录保留源文件哈希、输入、RPC 事件、操作收据、生成结果、截图与 `summary.json`。
真实模型预算沿用无上限配置，隔离、单次工具调用和传输边界仍生效。

首轮结果见[工作台验收记录](../harness/doc/workbench-validation.zh.md)，后续目录绑定、分页与
响应一致性修复见 [P0 验收记录](../harness/doc/workbench-p0-validation.zh.md)。
