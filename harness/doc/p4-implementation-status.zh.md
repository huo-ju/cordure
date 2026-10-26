# P4：Clojure Coding 工具与真实模型验收

更新：2026-10-26（UTC）。基于 P3 提交 `90eaba9`，按 [P4 计划](self-improving-harness-development-plan-p4.zh.md)
实现基础工具和离线开发闭环。P4.3 启动环境修正后的 GLM 新批次已完成六类各三次，严格整批验收通过；
P4.4 通用 `pure-tool` 合同、安装与隔离调用已实现；真实 GLM 完成生成、使用和新 JVM
复用，13 个独立用例全部通过，见[P4.4 验收](p44-real-model-validation.zh.md)。

## 已实现

- [coding.clj](../src/ca/jhuo/harness/coding.clj)：三个普通 seed 插件，提供 `read`、`glob`、
  `grep`、`write`、`edit`、`exec`、`exec_output` 的 schema、说明、adapter 引用与项目指令。
- [workspace.clj](../src/ca/jhuo/harness/workspace.clj)：纯文本编辑、行窗口和 glob 编译；
  边缘函数负责 UTF-8 文件读取、版本检查、ripgrep 进程、同步和原子发布。
- [command_tools.clj](../src/ca/jhuo/harness/command_tools.clj)：项目命令的独立执行配置、
  有界日志、结果收据、旧进程回收和日志读取。
- [containment.clj](../src/ca/jhuo/harness/containment.clj)：从既有 worker 提取真正共享的
  systemd 启动参数和整组终止逻辑。纯检查器与项目命令保留不同挂载、资源和权限。

schema、插件描述、修改意图和结果都是数据。`edit-content` 接收原文与 edits，先验证
唯一匹配及无重叠，再对同一原文倒序应用。文件和进程 I/O 只在边缘 adapter 中执行。
Cordure 源码和五个内核入口未改；不增加 Context、Fiber、全局工具注册表或 disposer。

`app/open!` 的 `:coding` 配置显式启用工具，配置与初始根目录 `AGENTS.md` 快照持久化。
即使重新显式传入同一配置，也复用保存的初始快照；项目指令变化不会因此把旧会话
误判为配置不兼容。这个行为不放宽对 workspace 或其他配置变更的兼容性检查。
后续 read 返回根目录到目标父目录的适用指令；未读过的新指令会先作为结构化结果
返回，写入准备和提交时都检查其版本。配置和运行示例见 [Harness README](../README.md)。

## 文件与命令的合同

读文件返回原始字节 SHA-256，默认最多读取 200 行/64 KiB，文件上限 4 MiB；不存在
返回版本 `"absent"`。路径相对 workspace，拒绝符号链接、路径回退、`.git` 和 `.cordure`。
搜索包含未忽略的隐藏文件，遵守 `.gitignore`；超出结果数返回 `complete=false`，进程
错误或硬输出上限返回明确错误。glob 首先枚举未忽略文件，再用纯函数筛选，避免
正向 `rg --glob` 覆盖忽略规则。

write/edit 要求 `expected_version`。临时文件位于同一目录，先同步再发布；创建使用
no-clobber hard link，替换使用 atomic rename。保留已有文件权限；edit 保留 BOM 和
统一 LF/CRLF，拒绝混合换行。返回行号和修改前后片段，长片段明确截断。同一宿主
workspace 的写入和命令共用串行锁，不承诺对不协作的外部写入者提供原子 CAS。

exec 接收 argv，默认限时 120 秒、内存 1 GiB、128 tasks、输出合计 8 MiB；任务剩余
时限仍优先。workspace 可写，Git metadata、系统工具和显式依赖只读，`/tmp` 为独立
256 MiB 临时空间，不联网、不继承凭据、不挂载 store。分发版 JDK 的 `java.security`
可能链接到 `/etc`；只读挂载其真实文件路径，避免 JVM 在隔离环境中无法启动。

日志保存在 workspace 外，stdout/stderr 总量有硬界限，内联只返回末尾摘要。
非零退出、超时、取消、输出超限均有明确状态。`exec_output` 按 execution_id 与
session 校验读取权限，结果是否 settled 与日志是否完整分别表示。

## 持久恢复

Driver 在外部操作前记录准备好的输入和可信描述符的恢复策略。

- write/edit 的意图包含 before/after 摘要、目标内容、权限和指令版本。当前内容已是
  after 时只补结果；仍为 before 时可继续应用；其他内容返回冲突。这里确认的是当前
  目标状态，不宣称证明历史上只写过一次。
- exec 在请求中固定执行 ID 和 service 名称。正常完成先同步日志与收据，再提交
  SQL 结果；恢复验证已有收据，否则先终止旧进程组再返回 unknown，不重新启动命令。
- 取消或 deadline 不阻止收尾旧效果；需要进行新文件写入时仍检查原任务上下文。
  事实 replay 本身继续是纯计算。

持久格式沿用现有 commands/events，不增加另一套事件框架。工作区必须由单个宿主
管理，store 在工作区之外。恢复仍限兼容 host/worker 源码和配置，不做跨构建迁移。

## 验证证据

`coding-loop-integration-test` 使用 [p4_demo.clj](../dev/ca/jhuo/harness/p4_demo.clj)：
scripted model 发现并读取项目，把 `twice` 暂时改为加一，实际 JVM 执行
`clojure.test` 得到 **2 failures, 0 errors**，再按工具结果改成乘二，重新运行得到
**0 failures, 0 errors**。外层检查退出码 `[1 0]`、最终文件内容和七次工具调用。
JVM 启动失败等环境错误不能充当预期的测试失败。

`workspace-test` 检查窗口、UTF-8、版本冲突、创建竞争、BOM/CRLF、权限、唯一匹配、
重叠、适用指令更新和搜索忽略语义。`coding-tools-integration-test` 使用真实命令
检查文件隔离、环境、非零退出、日志读取、超时与输出限额。

`coding-crash-integration-test` 在独立 JVM 中用 `Runtime.halt` 覆盖请求已记未写、
文件已发布、命令未启动/运行中、收据已同步、SQL 结果已提交等边界。另一 JVM
恢复后检查文件、修改时间、命令计数及全部 command 已结算，同时覆盖取消和 deadline。

这组离线证据验证工具和恢复机制，不声称真实模型已经能自主完成仓库功能开发。
完整验证命令为：

```shell
# harness/
clojure -M:test:integration -m cognitect.test-runner -d test -d integration
clj-kondo --lint src test dev/ca integration resources

# cordure/
clojure -T:build ci
```

Harness 全量回归通过 **70 tests / 763 assertions**，包括原有 14 个跨 JVM 崩溃
场景、单/多检查器安装升级回退、worker 资源限制以及新增 Coding 用例。
随后补充“同一配置重开但 `AGENTS.md` 已更新”的用例，先复现兼容性错误，再修正
配置复用。最终重跑全部 Coding 相关验证，通过 **14 tests / 174 assertions**，
包含该新增断言和八个独立 JVM 恢复场景；未重新执行未受这项配置修正影响的旧包管理矩阵。
Cordure CI 通过 **43 tests / 198 assertions**，以及 lint、生产 namespace 加载、
纯函数架构检查与 JAR 构建。Harness lint 为 **0 errors / 0 warnings**。

## 范围与后续

进一步验证自主开发、长日志诊断、检查器复用和新 JVM 持续开发的安排见
[Coding Agent 能力测试方案](coding-agent-capability-test-plan.zh.md)。首轮 C1/C3 真实模型
试运行已完成：配置修复通过，CLI 因 rollback 参数回归失败，见[试运行结果](coding-agent-capability-pilot-results.zh.md)。
新增公开回归能拒绝该失败补丁；该次试运行未通过 P4.3 整体验收。

随后完成六类各三次的[完整能力测试](coding-agent-capability-full-results.zh.md)：
冻结基线的底层覆盖合计为 130 tests / 1,071 assertions；18 次真实运行、持久化与用量审计齐全。
原评分 8/18，修正重定向日志观测漏判后的证据复核为 9/18。C1、C2、C5、C6 均仅 1/3，
所以该轮 P4.3 的每类至少 2/3 门槛未满足。原始结果和事后修正分别归档，未重跑模型替换失败。

随后接入用户指定的本地 `GLM-5.3-Flash-EXL3`，取消请求、候选、任务、模型响应与运行器总时长预算，
不发送输出 token 上限；修正 HTTP/1.1 兼容性、工具参数反馈、文件搜索及缺失用量统计，
并加强保留 API 合同和修改后回归的开发指令。修正后的冻结基线通过 Core 43 tests / 198 assertions
和 Harness 98 tests / 957 assertions，合计 141 tests / 1,155 assertions；lint 零错误、零警告。

[GLM 评估](coding-agent-capability-glm-results.zh.md)的 18 份完成结果通过 18/18，
达到每类至少 2/3 的功能门槛。C4 有外部中断重跑，C5 采用修正启动环境后的补测；
原始记录和错误仍保留，因此严格整批验收未通过。评估结束后，另行补充每次 `exec` 的 `/tmp`
不跨调用保留的工具说明；完整 Harness 回归再次通过 98 tests / 957 assertions，
应用后的源码与测试副本一致。这项后续说明修正不计入上述真实模型结果的冻结基线。

随后修正启动路径依赖和 systemd 提前展开命令变量的问题，并补齐 CLI 诊断匹配回归。
新批次 `formal-05` 的 18 次原始运行全部结束，通过 17/18，达到每类至少 2/3
的功能门槛，严格整批验收通过。全部任务从新工作区和 store 开始，没有重启或替换结果。
运行源码与修复副本的 99 份文件一致；已完成的 Core 43 tests / 198 assertions 和
Harness 102 tests / 997 assertions 合计 145 tests / 1,195 assertions，lint 零错误、零警告。
六案预检、验证复用、旧批次封存、启动合同修复和完整审计见[本轮验收报告](coding-agent-capability-glm-acceptance.zh.md)。

`dev/capability-fixtures` 中的源码是候选项目和检查器输入，宿主 lint 使用 `dev/ca`；
完整记录包含该目录作为输入数据时的验证结果和整目录 lint 提示。

当前支持 Linux、systemd 254 或更新版本的 user manager、cgroup v2、bubblewrap 和 ripgrep。依赖需预备并
显式挂载，未提供联网安装、交互终端、后台任务或多宿主共享工作区。编辑采用精确
匹配，没有 fuzzy fallback、多文件事务或图片工具。基础工具是受信 seed，模型生成
的包支持 P3 纯检查器与下述通用纯工具合同。

当前环境未提供 `consult-expert` skill/工具，本轮没有外部专家复核。

## 验收后的 CLI 判分修正（2026-10-26）

`48ea805` 保存了上述源码和完整历史证据。随后修正当前开发版 CLI grader：退出码为 1
且明确提示未提供命令（例如 `no command given`、`No command was supplied`）应通过
无效参数诊断检查。空提示、无关的 `No command output was captured`、退出码为 0
仍被拒绝。新增用例在修复前得到 2 failures，修复后 1 test / 27 assertions 全部通过；
每种诊断都通过真实隔离 JVM 检查，且其余 CLI 路由与帮助合同继续通过。
历史 `formal-05` 的冻结 grader、报告和原始 17/18 分数保持原样。

## P4.4 通用纯工具

`pure-tool` format 1 使用固定入口 `plugin/invoke`，由包声明工具名称、输入与输出 schema
及 1–16 个公开示例。输入必须为 JSON 对象，输出可为已支持 schema 的任意 JSON 类型。
对象键在 worker 中转为 Clojure keyword；字符串、数字、布尔值、数组与 null 保持数据含义。
工具参数直接进入隔离 worker，不隐式读取 `paths`，也不注册宿主 handler、权限或领域 evaluator。

宿主保存包前验证 schema 子集和示例形状，整个包记录限 64 KiB，源码仍限 256 KiB。
验证执行组合预检、每个作者示例与重复调用，并检查每次真实输出的 schema。
结果明确标记 `protocol-and-author-examples`、`independent-task-validation=false`；这只是
安装资格。具体用途另由独立任务测试判断。P3 包仍走 `trusted-checker-suite`，保留能力
检查、领域 oracle 与升级见证；相同 plugin-id 禁止更换 kind、format 或工具身份。
通用包不能声明 P3 capabilities，也不能占用可信检查器名称。

`pure-tool-test` 的 3 tests / 27 assertions 通过；`pure-tool-integration-test` 的
2 tests / 85 assertions 通过，覆盖真实 worker 调用、参数透传、错误源码/入口/输出、
名称冲突、能力要求、检查器降级、工具共存、更新、局部回退与新 JVM 复用。
真实验收 runner 的 1 test / 7 assertions 检查实际命令输出与工具调用的对应关系。
Cordure 回归 43 tests / 198 assertions 通过；完整 Harness 回归通过 107 tests /
1,121 assertions。随后增加的真实验收 runner 用例单独通过 1 test / 7 assertions，
同一生产源码的 Harness 覆盖合计 108 tests / 1,128 assertions。

[p44_live.clj](../dev/ca/jhuo/harness/p44_live.clj) 冻结源码、依赖、模型配置、任务和 13 个
独立用例，再让 GLM 自行生成 `summarize_test_output`。工作区只提供真实测试夹具，
不含工具实现或保留测试。生成阶段和新 JVM 复用阶段都必须执行通过/失败两套测试，
再把实际 stdout、stderr、退出码和完整性传给已安装工具；作者示例不替代独立验收。
本轮生成一个候选包，安装后真实调用通过；另一 JVM 直接复用同一包且没有再生成。
13 个独立用例全部通过，15 次模型请求都有用量记录；完整事件、候选源码、源码快照
和审计见[P4.4 验收](p44-real-model-validation.zh.md)。这项结果不计入此前的 18 项
Coding 批次，也不把作者示例的安装资格表述为领域正确性保证。
