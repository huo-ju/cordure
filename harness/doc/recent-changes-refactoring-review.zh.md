# 近期平台代码的重构评审

评审日期：2026-10-27。代码基线：55cf4c1；主要比较范围：0b765a1..55cf4c1。

2026-11-28 的实施结果与最终回归见[重构实施记录](refactoring-implementation-20261128.zh.md)；
工作区归档与恢复见[清理记录](workspace-cleanup-20261128.zh.md)。

本轮实现和验收已经提交到本地 main。本次工作只阅读、分析和提出方案，没有修改运行时代码。

## 结论

建议在下一轮功能开发前做一次保持既有行为的重构。收益最大的方向是减少重复维护的规则、
收拢会话调度、明确几个大模块的职责，以及简化事件读取。

近期代码增长有明确的功能来源：上下文压缩与流式输出、持久会话控制、效果插件、RPC、
会话归档、服务与 MCP、后台任务和子 Agent。Cordure 内核源码在这段提交中没有变化。
本次静态引用检查没有找到一批可以直接删除的未引用生产私有函数；已经确认的无用状态
是 jobs 中没有消费者的完成 promise。更大的维护负担来自同一条规则的多处实现，以及
配置、协议、调度、持久化操作在少数模块中的交织。

对直接重复和无消费者状态的判断置信度高；对拆分后可读性收益的判断是中等置信度的
工程判断，需要用具体改动验证。没有做性能基准，不宣称重构能带来某个比例的提速，
也不建议预先设定删减行数的目标。

## 范围与证据

这段历史包含 21 个提交，含合并及证据归档。主要实现提交如下：

| 内容 | 提交 |
|---|---|
| 上下文摘要、流式事件 | 58d5fd2 |
| 会话控制、效果插件 | 6eb5ea1 |
| 插件编写与诊断 | b6d90c3 |
| RPC、会话归档与边界修正 | faceafa、64d2aec |
| 服务、MCP、后台任务、子 Agent | f10fb74 |
| exec 状态与窗口上限合同修正 | 52ff76b、10686ed |

按上述比较范围统计，harness/src 涉及 38 个文件，增加 3,776 行、删除 192 行；
test 增加 807 行，integration 增加 2,344 行、删除 7 行。这些数字不包含 doc 中
冻结的源码副本。评审基线的 harness/src 共 49 个文件，约 0.44 MB。

检查包括提交差异、主要生产调用链、静态定义与引用，以及相关测试和验收程序。重点阅读了
app、agent、driver、manager、operations、sessions、session_records、jobs、services、
MCP、子 Agent、模型传输及效果执行。静态检查在 harness 目录运行：

~~~sh
clj-kondo --lint src test integration dev/ca resources --cache false --config '{:output {:analysis true :format :json}}'
~~~

结果：124 个文件，0 error、0 warning。静态引用结果不能证明公共 API 或字符串形式的入口
没有外部使用，也不能替代并发与崩溃测试。

已有最终回归记录为 Harness 184 个测试、2,222 条断言；加上源码哈希未变的核心通过记录，
合计 227 个测试、2,420 条断言，详见[交付记录](platform-development-plan.zh.md)。
这是既有基线，本次文档评审没有重新运行完整测试或真实模型验收。
当前环境没有可用的 consult-expert skill 或工具，因此未做外部专家复核。

## 优先处理的具体问题

### 1. 删除 jobs 中没有消费者的完成 promise

[jobs.clj](../src/ca/jhuo/harness/jobs.clj) 的 submit!、resume-agent! 创建 done，
放入 active 表，并传给 run-job!；正常结束和入队失败时都会 deliver。
仓库内没有读取这个 promise 的路径。join! 实际每 10 ms 查询持久任务状态，
close! 等待 executor 终止。

这是一项可以明确删去的局部状态：删除 promise、done 参数、active 中的对应字段和
deliver 即可。它不承担当前等待或关闭协议的职责。

submit! 与 resume-agent! 还重复了容量检查、注册 active、提交 executor 和失败清理。
可以抽一个私有入队辅助函数，但两种失败回滚必须保留：新提交写入 admission 失败，
恢复失败则还原上一次任务记录。为了利用这个闲置 promise 而新增通知系统，收益不足。

验收重点是取消、容量拒绝、收据写入失败、恢复时仍在结算和关闭等待。
删除 done 不应改变持久记录格式或任务状态。

### 2. 让工具合同与执行实现共享有限的事实定义

最近两次真实验收暴露的状态和窗口问题，都说明“作者看到的合同”与“实际执行边界”
需要一起维护。当前修正已经生效：
[coding.clj](../src/ca/jhuo/harness/coding.clj) 的 plugins 从实际 workspace 配置生成
read/glob/grep 上限，也从命令配置生成 timeout_ms 上限。

仍可简化的地方是：

- exec_output 的最大值 2,000 同时写在描述、schema 和
  [command_tools.clj](../src/ca/jhuo/harness/command_tools.clj) 的 output! 中；
  默认值 200 也分别写在描述和执行实现中。
- exec 的状态集合写在 coding 的合同中，状态产生路径分布于
  [process.clj](../src/ca/jhuo/harness/process.clj) 和命令恢复代码。
- tool-contracts 同时承担静态模板的角色，plugins 又内联完成实际合同的修订，
  阅读者需要区分模板与生效后的描述。

建议把可共享的常量放在所属领域，把生效合同的生成整理为一个明确的纯函数。
运行时检查、schema 和文字说明消费同一份配置或常量；用真实结果验证合同。
现有动态上限机制应保留。这里的建议是降低以后再次漂移的概率，没有证据表明当前
已修正的两个问题仍然存在。

不要把这项整理扩展成合同生成 DSL，也不要合并不同领域的状态名称。
exec 返回 exited，job 在进程成功退出后返回 completed，二者的含义本来就不同。
作者 trace 验证仍不能取代实际执行和独立任务检查。

### 3. 用增量 SQL 读取替代每次全量读取后过滤

[app.clj](../src/ca/jhuo/harness/app.clj) 的 options 提供 events-since!，
实现是先 store/events 读出整个会话，再按 seq-no 过滤。
[driver.clj](../src/ca/jhuo/harness/driver.clj) 的 record-transition 和 synchronize
在执行循环中反复调用它；app 的 finish-task! 也重复读取全量事件。

这里可以直接简化为 store 层的增量查询：

~~~sql
SELECT data FROM events WHERE session_id=? AND seq>? ORDER BY seq
~~~

[store.clj](../src/ca/jhuo/harness/store.clj) 已有主键 (session_id, seq)，
[session_records.clj](../src/ca/jhuo/harness/session_records.clj) 的 events-page
也已经使用相同形式的查询。这个改动不需要新缓存、快照格式或事件总线。
执行循环必须读尽新增事实，不能直接套用面向 UI 的分页上限。

可确认的是当前存在重复扫描和解码。随着历史增长，其额外工作会增长；具体耗时占比
尚未测量。先做这一步，再决定是否值得优化 sessions/record! 等路径的重复 replay。
不要同时引入需要额外一致性协议的状态缓存。

验收重点是事件顺序、并发 steer 的可见性、管理操作原子提交的事实、恢复后状态，
以及增量重放与完整重放得到相同结果。

### 4. 收拢 CLI 与 RPC 的会话调度

[cli.clj](../src/ca/jhuo/harness/cli.clj) 的 chat! 自建单线程 executor，
处理 pump、显式 resume、取消、排队唤醒及关闭等待。
[operations.clj](../src/ca/jhuo/harness/operations.clj) 为 RPC 实现了另一套控制器，
还包含操作收据、容量控制、会话占用及完成后的唤醒。

二者最终都调用 app 的会话操作。今后修复“任务结束同时收到输入”的竞争问题时，
需要同时检查两条路径，这是比几行重复更值得处理的维护成本。

优先尝试让 CLI 通过一个薄适配层使用现有 operations 控制器，保留 CLI 的命令解析和
输出格式。若这会强迫 CLI 引入不需要的持久 operation 语义，则只抽出双方共同的
会话串行调度部分。不要创建一个同时管理会话、后台 job、服务和模型请求的通用调度器。

这项重构风险高于普通函数提取。必须保持：输入先持久化、一个会话不并发执行、
取消后 follow-up 保持暂停、显式 resume 才解除暂停、完成竞争不丢唤醒、
EOF/退出等待已接纳工作结算。现有
[会话测试](../integration/ca/jhuo/harness/session_integration_test.clj) 已覆盖 CLI 在模型
等待时接收控制；[RPC 测试](../integration/ca/jhuo/harness/rpc_integration_test.clj)
覆盖容量释放、关闭、断流和完成竞争。共享实现后应让两种入口验证这些共同语义。

### 5. 按职责拆分 manager、app 与 MCP

以下行数只是定位信息；拆分依据应是职责和依赖，不是文件长度。

| 模块 | 当前交织的职责 | 建议边界 |
|---|---|---|
| [manager.clj](../src/ca/jhuo/harness/manager.clj)，494 行 | 包组合、作者查询、工具入口、验证、原子发布、continuation、启动恢复 | 先提取作者查询与描述生成；发布事务和 continuation 的原子关系继续集中 |
| [app.clj](../src/ca/jhuo/harness/app.clj)，271 行 | 构建身份、provider/config 组装、资源启动、会话 API 与执行循环 | 将配置和启动准备移出会话门面；保留明确的资源所有权和失败清理 |
| [mcp.clj](../src/ca/jhuo/harness/mcp.clj)，408 行 | 配置、进程启动、stdio 帧、HTTP/SSE、协议会话和工具查询 | 分离 stdio 与 HTTP 传输，MCP 层保留握手和工具语义 |

MCP 已经返回 request!、notify!、close!、alive? 等闭包，具备自然的拆分边界，
无需另建 transport 插件注册系统。manager 的 inspect 主要是组装视图，是更安全的
第一步；publish! 的 prepare/commit/continuation 顺序不宜为了缩短函数而散落到
多个带副作用的辅助层。

[agent.clj](../src/ca/jhuo/harness/agent.clj) 的 apply-event 约 200 行，但它集中呈现
确定性的状态迁移，便于核对重放规则。可以提取重复校验，不建议仅按行数拆成一套
动态事件处理器注册框架。

### 6. 提取确实相同的执行辅助逻辑，保留不同的语义

前台 command execute! 与 jobs/run-command! 都组装 systemd 资源限制、sandbox argv、
日志路径、停止回调，再调用 process/run!。可以共享启动规格或很小的执行辅助函数。
前台持有 workspace 锁，并受当前调用 deadline/cancel 影响；后台任务使用独立取消
信号和任务时限。这些差异不能在提取过程中消失，收据也继续由各自领域管理。

模型 HTTP、效果 HTTP、MCP 中还有重复的 Future 等待与取消检查；
[streaming.clj](../src/ca/jhuo/harness/streaming.clj) 与 MCP HTTP 都有 SSE 帧读取。
适合共享的是有界读取、等待机制和纯帧解析。以下行为必须留在调用方：

- 模型流的结束标记、tool-call 拼装和最终完整性检查。
- MCP 的响应 ID 匹配、通知、会话头和连接生命周期。
- HTTP 效果的截断结果、凭据处理，以及发送后取消时的未知结果。

如果一个辅助函数需要越来越多的开关来表达这些区别，就不值得合并。
完整 HTTP adapter、统一收据框架和通用异步任务框架都超出了这次清理所需的范围。

### 7. 合并少量重复的领域规则

[sessions.clj](../src/ca/jhuo/harness/sessions.clj) 的 fork! 和
[session_records.clj](../src/ca/jhuo/harness/session_records.clj) 的 import-session!
都选择已关闭的 turn/end 边界，截取事件前缀，再重放消息和摘要。
可以提取一个纯粹的“选择边界并生成会话快照”函数，使两条路径共用同一条边界规则。
fork 来源身份与跨构建归档来源图仍然分别处理。

operations/options! 与 [subagents.clj](../src/ca/jhuo/harness/subagents.clj)
重复定义四种可调整的任务预算及合法值。可共享键集合和纯验证函数；
各入口保留自己的错误码、授权及上下文约束。sessions/enqueue! 是更宽松的本地入口，
不应因为共享验证就无意缩窄既有 API。

这些提取有具体规则作依据，规模也足够小。无需为所有配置建立统一 schema 层。

### 8. 清理当前文档与兼容入口造成的阅读负担

[Harness README](../README.md) 第 620—621 行仍称不支持跨构建迁移和子 Agent，
与前面已经交付的功能矛盾。应明确区分“会话对话导入”和“完整执行存储迁移”：
前者已提供，后者仍受构建身份约束。阶段性的测试数字也应标注所属基线，
当前使用说明与历史实施记录分开。

CLI 等模块仍有 P2 字样，可随职责整理修正。agent/replay 的 runtime-view 参数已经
明确被忽略，当前调用大量传 nil；可提供直接接收 events 的清晰入口，必要时保留旧
arity 作为兼容垫片。这个问题优先级低于调度和事件读取。

deepseek/decode-response 在仓库中没有调用，但它是公共别名；仅凭内部引用为空，
不足以认定可以删除。rpc/-main 和 service-launcher/-main 也不能按静态引用数删除，
后者由 MCP 通过字符串命名的子进程入口实际调用。

## 实验过程中增加的内容，如何处理

需要区分当前程序、可重复运行的验收程序和历史证据。

| 位置或内容 | 检查结果 | 处理建议 |
|---|---|---|
| harness/src | 新能力有实际调用链；未发现按 GLM 轮次或验收目录分支的生产逻辑 | 按上述具体重复点整理，不批量删除 |
| fault、effect-hook | 被真实崩溃和边界测试使用，覆盖结果已产生但尚未提交等窗口 | 保留窄注入点，避免扩展成生产配置功能 |
| dev 中 context-stream-live、session-effects-live、platform-services-live | 验证的能力不同；有重复的文件读写、源码冻结和结果导出辅助代码 | 保留场景；后续维护时可共享少量验收辅助函数，不改写历史 runner |
| doc 下源码快照、失败候选、原始运行输出、恢复脚本 | 用于解释具体运行及其限制；不在默认生产 classpath | 保持已封存字节，另做索引与归档管理 |

[deps.edn](../deps.edn) 的默认路径只有 src 和 resources；test、integration、dev
由对应 alias 加入。历史源码副本并没有进入默认生产加载路径。

在评审基线，harness/doc 含 5,567 个受版本控制的文件，未压缩内容合计约 259.5 MB；
这是当前树中这些文件的字节累计，不是 .git 磁盘占用。最大的部分是验收档案，
其中 platform-authoring-evidence 约 121.6 MB。把这些副本当成待重构生产代码，
会夸大运行时的冗余程度。

未来可以让新验收复用按哈希标识的源码基线，并增加统一索引，减少重复复制。
这属于归档方式改进，前提是仍能独立还原任务、配置、代码和失败。
不建议在代码重构中删除旧失败、覆盖旧源码快照或重新封存以改变历史内容。
同样，没有必要为了本次执行终端中断而把临时恢复脚本升级成新的运行时管理框架；
恢复过程及原退出码未知的限制已有[记录](platform-development-plan.zh.md)。

## 看起来复杂、目前应保留的部分

| 机制 | 保留理由 |
|---|---|
| 效果执行前的 prepare、效果收据、结果与 continuation 的原子提交 | 外部效果不能随数据库回滚；缩短流程可能导致重复写入或重复执行 |
| 不可变包、验证资格、安装 revision、固定 turn bundle | 防止运行中的任务悄悄切换代码；源码检查、作者示例和独立验收保证的事情不同 |
| operations、jobs、services 各自的生命周期 | 宿主请求、独立后台工作、外部服务调用的完成与取消语义不同 |
| 内部 schema 与 external-schema 两套边界 | 包合同使用受控子集；MCP 面对外部 JSON Schema，适用范围不同 |
| 服务工厂及生命周期接口 | 对应已要求并测试的原生服务插件能力，不能因当前内置类型少就判为过度设计 |
| 上下文分段摘要及重启进度 | 保留长上下文处理和精确恢复所需的事实；简化必须维持已准备请求及片段身份 |
| 归档引用图、摘要校验与有界读取 | 保护跨构建会话来源和导入边界，已有损坏输入与旧 store 读取测试 |

这些判断有现有用例支撑，仍可被新证据修正。例如，如果某种扩展能力被明确移出产品范围，
其接口可以重新评估；当前没有这样的范围变化。不能从“代码在实验期间加入”推导出
“实验结束后可以删除”。

## 重构必须提前处理的构建身份问题

[app/host-build-id](../src/ca/jhuo/harness/app.clj) 对 Harness 与核心源码、依赖声明等
内容取哈希；源码空白和函数搬移也会改变身份。
[manager](../src/ca/jhuo/harness/manager.clj) 打开已安装的 store 时比较配置、
host-build-id 和 worker-runtime-id。

因此，行为不变的重构也可能使旧执行 store 无法由新版本直接打开。这是现有合同的
结果，不应为了方便复用验收库而绕过检查。

本轮重构可采用以下边界：

1. 保存旧源码与已封存证据；旧执行恢复继续使用原构建。
2. 新代码的测试和验收使用新 store。
3. 需要延续对话时，使用现有的离线会话导出和关闭边界导入。它不迁移已安装包、
   活跃 continuation 或外部命令状态，也不授予旧候选新宿主的安装资格。
4. 若以后需要完整执行存储跨构建迁移，另行设计兼容性协议；不把它塞进这轮代码整理。

## 建议实施顺序与完成标准

建议分成下列小步，每类改动独立提交，便于核对和回退。拆文件与改变调度不要混在
同一个大提交里。

| 顺序 | 改动 | 必须核对的结果 |
|---|---|---|
| 1 | 删除无消费者的 done；修正文档当前能力与阶段标记 | jobs 持久记录和状态不变；文档不再相互矛盾 |
| 2 | 收拢合同常量、预算校验和会话关闭边界规则，分别提交 | 实际工具结果仍满足生效合同；非法 trace 在真实效果前被拒绝；fork/import 边界不变 |
| 3 | store 增量事件查询，替换执行循环的全量过滤 | 新旧读取返回相同事件序列；完整和增量重放一致；并发输入不会漏读 |
| 4 | 提取 manager 作者视图和 app 启动准备；分离 MCP 传输，分别提交 | 发布事务、资源清理、协议响应与取消行为不变 |
| 5 | 合并 CLI/RPC 的共同会话调度 | 两入口都覆盖取消、暂停、显式恢复、排队唤醒及关闭结算 |
| 6 | 根据前面形成的边界，提取命令启动、等待或帧解析的小辅助函数 | 减少重复且不增加多模式开关；前后台工作生命周期保持独立 |

第 1—5 项是下一轮整理的主要范围。第 6 项只做能用少量参数表达清楚的共享部分。
历史归档减重、通用任务框架、worker 池、状态缓存和完整跨构建迁移不纳入这轮。

验证按改动对应到现有测试，不为文件移动或私有函数名称单独写测试：

- 合同：[coding_tools_integration_test](../integration/ca/jhuo/harness/coding_tools_integration_test.clj)、
  [authoring_integration_test](../integration/ca/jhuo/harness/authoring_integration_test.clj)。
- 会话与调度：[session_integration_test](../integration/ca/jhuo/harness/session_integration_test.clj)、
  [rpc_integration_test](../integration/ca/jhuo/harness/rpc_integration_test.clj)、
  [session_records_integration_test](../integration/ca/jhuo/harness/session_records_integration_test.clj)。
- 持久化与效果：[effect_crash_integration_test](../integration/ca/jhuo/harness/effect_crash_integration_test.clj)、
  [effect_boundary_integration_test](../integration/ca/jhuo/harness/effect_boundary_integration_test.clj)、
  [platform_integration_test](../integration/ca/jhuo/harness/platform_integration_test.clj)。
- 传输与上下文：[mcp_integration_test](../integration/ca/jhuo/harness/mcp_integration_test.clj)、
  [streaming_test](../test/ca/jhuo/harness/streaming_test.clj)、
  [effect_http_integration_test](../integration/ca/jhuo/harness/effect_http_integration_test.clj)、
  [context_integration_test](../integration/ca/jhuo/harness/context_integration_test.clj)。

先完成相关定向检查，在最终源码上运行完整回归与 lint，再冻结新的基线。若做真实模型
验收，应在最终版本的新 store 上复用既有任务和独立检查，保留失败与恢复记录。
无需为每次机械移动重复整套历史模型运行，也不能把旧版本通过记录直接当作新版本通过。

这轮完成的判据是：修改一条规则所需的位置更少，模块职责能直接从入口看出，
关键状态变化仍能沿着一条清楚的调用链核对，既有恢复与隔离约束全部保留。
