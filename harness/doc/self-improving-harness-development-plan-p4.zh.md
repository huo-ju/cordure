# P4：基础 Coding 插件与自主扩展

状态：源码调研完成；后续已按 Clojure 方式实现 P4.1—P4.2 的基础工具和离线闭环。
实际交付与验证见 [P4 实施记录](p4-implementation-status.zh.md)。P4.3 已完成 DeepSeek
和本地 GLM 评估；启动环境修正后的新 GLM 批次严格整批验收通过，见[完整验收](coding-agent-capability-glm-acceptance.zh.md)；P4.4 通用合同、真实生成/使用/重启复用及 13 个独立用例已通过，见[P4.4 验收](p44-real-model-validation.zh.md)。

日期：2026-10-24。本地基线：P3 提交 `90eaba9b6351220338b5d68e08eb4519526656ef`。已有结果见 [P3 验证记录](p3-implementation-status.zh.md)。

## 1. 上游已经提供哪些能力

**DeepSeek Harness 已经提供这些基础插件。pi 也提供对应工具。** 当前缺口在本项目 Harness 的种子组合与可安装包合同，Cordure 的纯函数内核不需要为此增加文件系统或进程 API。

本次先查询当前分支，再按固定提交读取实现与相关测试：

- DeepSeek Harness：`master`，[`22ddee3792402c3e70ec5f86a63c3e3e895a2f60`](https://github.com/deepseek-ai/deepseek-harness/tree/22ddee3792402c3e70ec5f86a63c3e3e895a2f60)。
- pi：从 [pi.dev](https://pi.dev/) 追踪到当前官方仓库 `earendil-works/pi`；`main`，[`136b87e8a7f5a3e5186de0289523ba327dc592fc`](https://github.com/earendil-works/pi/tree/136b87e8a7f5a3e5186de0289523ba327dc592fc)。以下结论针对这个版本。

| 能力 | DeepSeek Harness 源码 | pi 源码 | 对 P4 的结论 |
| --- | --- | --- | --- |
| 文件读取、创建、编辑 | `tool-fs` 注册 `read`、`write`、`edit`，通过 `ctx.fs` 调用后端；读取有行窗口和输出上限。[D1]、[D2]、[D3]、[D4] | 默认 Coding 工具工厂包含 `read`、`bash`、`edit`、`write`；文件操作可由 `operations` 注入。[P1]、[P2]、[P3]、[P4] | 用普通 seed 插件提供工具描述和 I/O adapter。沿用窗口读取、明确错误及编辑结果中的 diff。 |
| 文件发现、内容搜索 | `tool-fs-search` 注册 `glob`、`grep`，用固定 argv 调用打包的 ripgrep，经过 subprocess 边界。[D7] | 提供 `grep`、`find`、`ls`；当前 `grep` 用 ripgrep，`find` 默认用 fd。它们不全在四工具 Coding 默认组合里。[P1]、[P7]、[P8] | 首版增加 `glob`、`grep`，统一使用本机已配置的 ripgrep，减少执行依赖。 |
| 命令与测试 | `tool-bash` 经 `ctx.shell` 执行，返回退出码、超时、输出；组合 jobs 时还支持后台运行。[D8] | `bash` 支持退出码、取消、超时、截断和输出文件；执行后端可替换。[P5] | 测试是通用命令调用，首版不需要独立的“测试执行引擎”。 |
| 防止旧内容覆盖新内容 | `fs-observation-policy` 保存已观察版本；`fs-local` 在串行修改中检查版本，并区分只创建与替换。[D5]、[D6] | `edit`/`write` 共用按文件串行队列；`edit` 验证匹配与重叠后才写入。[P3]、[P4]、[P6] | 文件修改需要版本前提和明确的提交边界。进程内队列本身不构成对所有外部写入者的原子 CAS。 |
| 新增工具 | 普通 bundle 提供插件，由 `plugin_manager` 安装和应用。[D9]、[D10] | 扩展通过 `registerTool` 提供名字、schema、execute；loader 导入模块并执行扩展工厂。[P9]、[P10] | 通用扩展不应要求每一种新工具都先增加宿主领域合同。执行资格与任务正确性必须分开表述。 |
| 项目规则与工具说明 | 基础组合包含 `agent-instructions`；各工具贡献对应 prompt。[D11]、[D2]、[D3]、[D4] | resource loader 读取项目指令；工具可贡献 prompt snippet/guidelines。[P11]、[P9] | Coding 指令和项目规则也由 seed 插件提供，测试命令来自项目本身。 |

DeepSeek 的基础 bundle 已组合 `tool-bash`、`fs-observation-policy`、`tool-fs`、`tool-fs-search`。[D11]

阅读实现还发现两点需要保留区别：

1. pi 当前 `edit` 支持同一原文件上的多处不重叠修改，实际匹配还包括 fuzzy fallback、BOM 和换行处理。P4 首版选择精确匹配，明确保留未修改内容和换行格式；不把 pi 的工具描述当成完整实现语义。[P3]、[P12]
2. DeepSeek 的已读版本策略是可选插件；未组合时写入可无条件覆盖。P4 的 Coding 组合直接采用有版本前提的修改合同。[D5]、[D13]

本次阅读了相关实现和测试用例，未安装或运行上游项目。测试源码用来识别合同分支，不作为本项目已经通过验证的证据。

## 2. 本地已有基础与真正缺口

| 本地现状 | 直接影响 | 实施位置 |
| --- | --- | --- |
| [`manager/workspace-files`](../src/ca/jhuo/harness/manager.clj) 和 [`files/snapshot`](../src/ca/jhuo/harness/files.clj) 只读取精确 allowlist 中、符合任务后缀的文件 | 能做 P3 两类检查，不能自主探索目录、编辑一般项目文件 | 新增工作区工具；保留已有纯检查器的快照入口 |
| [`process/run!`](../src/ca/jhuo/harness/process.clj) 已有 argv、cwd、环境、输出限额、取消与进程终止 | 已有执行基础，但没有模型可调用的项目命令工具；现有 worker 的环境只适合纯检查器 | 新增命令 seed adapter 和适合项目测试的执行配置 |
| [`agent/advance`](../src/ca/jhuo/harness/agent.clj) 与 [`driver/continue-turn!`](../src/ca/jhuo/harness/driver.clj) 已支持多轮工具调用 | 修改—测试—修正可以使用现有循环 | 增加工具和 Coding 指令，不另建一套 Agent loop |
| `:command/interrupted` 当前直接产生新 attempt；`app/resume!` 会继续执行 | 对文件修改、任意命令直接重试可能重复产生效果 | 在 Harness 的 adapter/driver 层明确恢复方式 |
| [`tasks/resolve!`](../src/ca/jhuo/harness/tasks.clj) 要求已存在的任务描述符；manifest 只接受 `pure-checker` | 每个新工具类别都需要人先增加宿主合同 | 增加自描述的通用纯工具包，保留现有检查器合同 |
| [`seed/authoring-plugin`](../src/ca/jhuo/harness/seed.clj) 的说明针对纯检查器生产 | 对一般代码修改缺少工作流和验收指导 | 增加普通 Coding 指令插件，并按组合选择适用说明 |

这里要区分两种“插件”：可信 seed 插件可以注册文件、进程 adapter；模型生成的持久包目前只在隔离 worker 中运行。提供 Coding seed 能力，不等于让生成包直接取得宿主 I/O 权限。

## 3. 目标与架构决策

首个可用里程碑是：用户提出一个真实仓库的小功能，Agent 自行定位代码、修改文件、运行项目测试、处理失败，并交付可审阅 diff 与实际测试结果。

随后完成自主扩展里程碑：Agent 编写一个宿主未预先定义领域合同的新纯工具，安装、调用，并在新 JVM 中复用；整个过程无需再修改宿主源码。

沿用 [v0.4 的函数式边界](../../cordure/doc/functional-kernel-development-plan-v0.4.zh.md)：

- Cordure 继续负责 Program、Generation、求值与 Refold；五个公开 API 保持现状。
- 工具 schema、说明和 adapter 引用仍通过 `:harness/tools` 组合；Coding 说明使用 `:harness/prompt-sections`。
- Agent 决策和编辑内容变换是纯函数。文件、进程、输出落盘由 Harness adapter 执行。
- 沿用完整 bundle 准备、turn 固定版本、安装后 continuation 和局部回退。插件回退不撤销已经修改的仓库文件。
- 首版保持 Linux、headless、串行工具执行。UI、后台 jobs、远程文件系统、MCP 和通用生命周期不进入这个交付。

不直接引入上游 TypeScript/Cordis 运行时；借鉴工具合同与可观察行为，在现有 Clojure 组合方式中实现。若实施时复用上游代码片段，应保留对应许可与来源。

## 4. 基础工具合同

建议由 `:seed/workspace`、`:seed/commands`、`:seed/coding` 三个普通插件提供能力。初始名称如下，实际 schema 在各阶段开始时固定并加入 `runtime_inspect`。

| 工具 | 最小输入与结果 | 要解决的问题 |
| --- | --- | --- |
| `read` | `path`、可选 `offset/limit`；返回行窗口、文件版本、截断信息与下一窗口位置 | 能读取源码、测试、README、配置等 UTF-8 文本 |
| `glob` | 相对目录、glob；返回稳定排序的相对路径和是否完整 | 找到未知路径，遵守忽略规则 |
| `grep` | pattern、相对目录、可选 glob/literal/limit；返回文件、行号、文本片段和是否完整 | 定位实现与测试，区分“无匹配”和执行失败 |
| `write` | path、content、`expected_version`；创建使用明确的 absent 前提，替换使用 read 返回的版本 | 创建文件或完整替换，避免覆盖读后变化 |
| `edit` | path、`expected_version`、`edits[{old_text,new_text}]`；返回新版本和实际 diff | 所有片段对同一原文匹配；唯一且不重叠；任一失败则该文件不变 |
| `exec` | argv、相对 cwd、可选 timeout；返回执行状态、退出码、stdout/stderr 摘要、耗时与日志引用 | 执行编译、测试、lint 和 Git 只读检查 |
| `exec_output` | 已有执行 ID、输出窗口 | 读取截断后保存的日志，不重新执行命令 |

### 4.1 工作区与文本修改

- 配置一个明确的 Coding workspace。验收使用独立 Git worktree，保留运行 Harness 自身的代码与 store 在工作区之外。先记录基线 diff，最终结果相对于任务起点比较。
- 路径统一为工作区内的相对路径。沿用当前符号链接拒绝策略；创建时检查所有已有父目录。仓库控制目录和宿主 store 不作为可修改目标。
- `glob`、`grep` 用 argv 调用配置的 `rg`，固定 `--no-config`，用 `--` 分隔用户 pattern/path；遵守 `.gitignore`，明确隐藏文件规则。搜索上限达到时返回不完整标记，不把截断当成穷尽结果。参考两者的搜索实现。[D7]、[P7]
- 文件版本基于实际字节摘要。编辑算法接受原文与 edits，纯计算新文和 diff；匹配失败、不唯一或重叠时没有写入。
- 写入在工作区串行执行区内重新检查版本，在同目录暂存并完成同步后发布。新文件使用真正的 no-replace 发布，不能用“先检查不存在，再普通覆盖”模拟；DeepSeek 的对应实现使用暂存文件和 hard-link 发布。[D12]
- 修改保留权限与可明确支持的 BOM/LF/CRLF；混合换行或不支持的编码返回明确诊断，避免隐式重写整文件。首版不承诺多文件事务。

上述串行保证覆盖本 Harness 的写工具和命令。受控 worktree 是首版并发前提；普通文件系统上的摘要检查加 rename，不应宣称能对任意外部编辑器实现线性化 CAS。

### 4.2 命令执行与输出

- 复用 `process/run!` 的执行、排空、取消及终止逻辑；默认按 argv 执行。确需 shell 语义时显式传入 shell 可执行文件和参数。
- 命令执行预算独立于纯检查器的 15 秒限额，并受任务剩余时间限制。起始配置可用 120 秒命令超时、64 KiB 模型内联输出、8 MiB 持久日志上限；真实验收前固定具体值。命令 adapter 自行执行这些界限，调整 driver 的工具描述符处理，避免继续统一套用 worker timeout。
- 保留 stdout/stderr、退出码、timeout/cancel/output-limit 状态。非零退出是 Agent 可读的失败结果；未正常结束或没有退出码不能记为测试通过。
- 完整日志在宿主边缘写入不可由工作区命令修改的位置；超过日志硬上限时停止并记录不完整。`exec_output` 只读取已有记录。纯 worker 的既有输出限制语义保持独立。
- 采用现有 Linux 隔离方式建立项目命令执行配置：任务 worktree 可写，工具链和预备依赖按需只读挂载，临时目录可写，宿主 store 与模型凭据不挂载。命令环境显式构造。首批任务预先准备依赖，不把联网安装依赖作为功能闭环的必要条件。
- Git worktree 的控制文件可能指向工作区外的 Git metadata；若命令需要 `git status/diff`，将必要 metadata 显式只读挂载，并核验 worktree 路径解析。验收 diff 由外层 runner 独立生成。
- 复用 systemd/cgroup 的整组终止方式；不能认为设置 cwd 或调用 `Future.cancel` 就完成了文件限制或进程回收。命令配置与纯检查器配置分开，测试不被迫在四个基础 JAR 的检查器环境里运行。

### 4.3 写入与命令的恢复

只补当前 Coding 操作需要的恢复分支，仍由现有事实、command 和 adapter 合同承载。

| 操作 | 中断后的处理 |
| --- | --- |
| 纯检查器、只读操作 | 保持可重试；已有准备输入继续使用记录值。新的实时读取记录本次观察结果。 |
| `write` / `edit` | 执行前持久保存路径、before/after 摘要及目标内容引用。恢复时检查实际文件：等于 after 则记录“目标状态已满足”，不重复修改；等于 before 才可应用已准备的修改；其余情况返回冲突，由 Agent 重新读取。 |
| `exec` | 在 requested 中记录确定的执行组身份。缺少完成收据时先回收可能残留的组，记录 unknown outcome，禁止按原 command 自动重跑。Agent 可检查现状后发起新的测试命令。 |
| 插件安装 | 继续使用已有事务发布、收据与唯一 continuation。 |

“当前内容等于 after”只证明目标状态满足，不证明历史上恰好由本次调用写入一次。文件发布完成后的取消也不能被简单映射为“没有发生修改”。修改 adapter 应等待提交及结果记录的明确边界；从 pi 对取消期间 mutation queue 的测试借鉴这一点。[P6]、[P13]

恢复策略由可信工具描述符选择并随 requested 固定。生成包不能把任意外部命令声明为可安全重试。`agent/replay` 继续只投影事实，不做文件检查或运行进程。

## 5. 接通 Coding 工作流

`seed/coding` 提供简短工作规则：先发现项目结构和适用指令；读取实现与测试；作小范围修改；运行项目给出的检查；依据实际输出修正；最终给出 diff 与验证结果。

项目指令由边缘读取为普通数据并记录来源摘要，再进入模型上下文。启动时加载工作区内适用的 `AGENTS.md`；准备修改子目录时若还有未读的局部指令，先返回该指令并让 Agent 重新决策。项目文件中的说明不改变已配置的执行权限。借鉴 pi 的指令发现方式，但按本项目工作区范围落实。[P11]

首版不建设自动支持所有语言的测试发现框架。Agent 使用 README、`deps.edn` 等文件选择命令。对本仓库，先执行相关测试，再执行必要回归；交付信息至少包括修改文件、实际命令、退出码、失败或限制，以及可审阅 diff。

默认 Agent 保持普通插件身份。通用代码修改不要求每次先制造一个新插件；当任务确有可复用能力缺口时，使用下一节的包生产流程。

## 6. 开放通用纯工具包

### 6.1 新包合同

在保留现有 `pure-checker` 的同时，新增版本化的 `pure-tool` 包：

- 包自描述工具名、说明、输入 schema、输出 schema、固定调用入口和公开示例。
- 输入/输出使用现有 JSON 数据及已支持的 JSON Schema 子集。未知 schema 关键字明确拒绝，不宣称实现完整 JSON Schema。
- worker 执行普通 `input -> output` 函数。输入可以是 Agent 从 `read` 或 `exec` 结果取得的文本/结构化值，首版不增加任意 I/O 回调或嵌套工具执行协议。
- 候选继续在独立 worker 中执行；宿主只解释声明、构建贡献和调用 adapter。包不注册宿主 handler、领域 oracle、动态权限或恢复策略。

实现时按包 kind/version 选择合同解析器。现有 `pure-checker` 仍通过可信 `:harness/task-contracts`；新工具经过通用合同路径，`tool-name` 不再必须是两种既知检查任务之一。

### 6.2 安装资格与正确性证据

上游 `registerTool` / bundle 安装说明了通用工具注册的机制，并没有因为注册成功就证明业务正确。[P9]、[P10]、[D9] 本项目应把证据拆开记录：

| 证据 | 谁提供判定 | 能说明什么 |
| --- | --- | --- |
| 包/协议验证 | 可信宿主：格式、schema、名称冲突、加载、实际调用、结果形状、资源界限 | 包满足运行合同，可以组合和执行 |
| 作者示例 | 模型可提交输入与预期，可信 runner 执行比较 | 当前实现在作者例子上的结果；不能冒充独立验收 |
| 任务验收 | 既有项目测试、事先固定的独立用例及实际使用结果 | 具体任务是否达到要求，范围由测试决定 |
| P3 检查器领域验证 | 现有可信合同与隐藏 suite | 保留原有接受条件、能力保留和升级见证 |

通用包的安装条件为完整的协议验证及随包示例通过，记录清楚验证级别；不要求为每个新工具把领域 evaluator 写进宿主。真实任务成功仍必须有独立结果证据。

同一 plugin-id 的更新不允许通过更换 kind 或任务身份把旧 `pure-checker` 降为较弱验证类型。通用包不得声称已满足 P3 的受信任能力要求。工具名冲突、包不可变性、验证绑定、局部回退与新 JVM 复用继续走现有管理路径。

## 7. 实施顺序与可交付结果

| 阶段 | 工作 | 完成条件 |
| --- | --- | --- |
| P4.1 读取与搜索 | 工作区合同、`read/glob/grep`、Coding 指令与检查命令发现 | Agent 能在未给定文件路径的任务中找到实现和测试，读取结果有版本、窗口与完整性信息 |
| P4.2 修改与执行 | `write/edit/exec/exec_output`，文件版本前提、命令执行配置，以及对应恢复分支 | scripted Agent 在真实文件与真实进程上完成一次修改—失败测试—修正—通过；中断恢复不重复执行未知命令 |
| P4.3 真实 Coding 验收 | 使用真实模型，在独立仓库 worktree 上完成两个小功能任务 | 可审阅代码、独立验收通过、真实执行结果和完整尝试记录；这是第一个可用 Coding Agent 版本 |
| P4.4 自主补充工具 | `pure-tool` 通用包合同、作者资料、安装和运行证据分层 | 新工具无需新增宿主任务描述符；真实模型完成生成、安装、实际使用、新 JVM 复用，且已有 P3 工具仍可用 |

P4.1—P4.3 优先交付实际功能开发能力。P4.4 紧接着消除“每新增一类工具先改宿主”的限制。跨宿主版本迁移不作为这些阶段的前置工作；P4 使用新 store，P3 的固定提交与证据仍可复现。

### 7.1 预计代码落点

文件名是实现建议，可以按实际职责合并；不为将来的服务类型预建抽象层。

| 文件/模块 | 预计变更 |
| --- | --- |
| 新 `workspace.clj` | 工作区路径、窗口读、搜索、纯编辑变换与有版本前提的文件 adapter |
| 新 `command_tools.clj`，现有 `process.clj` | 命令工具、日志读取；按需要补流式有界日志，复用取消与终止实现 |
| `worker.clj` 中已有启动逻辑 | 提取真正共享的 Linux 启动/终止部分；保留纯 worker 和项目命令各自的挂载与资源配置 |
| `seed.clj`、`manager.clj`、`app.clj` | 组合 Coding seed、配置工作区与命令环境、通过 inspect 展示合同 |
| `driver.clj`、`agent.clj`、`protocol.clj`、`store.clj` | 随请求固定恢复方式；持久修改意图、结果协调与 unknown outcome |
| `contracts.clj`、`tasks.clj`、`packages.clj`、`worker.clj`、`evaluator.clj`、`manager.clj` | P4.4 的包类型分派、通用 schema/worker 调用、验证级别、安装与回退 |
| `test/`、`integration/`、`dev/ca/jhuo/harness/p4_live.clj` | 有语义的边界测试、文件/进程集成和真实模型任务记录 |
| `cordure/` | 不需要生产代码变更；运行现有内核回归确认依赖方向 |

## 8. 验证安排

更完整的分层覆盖、六项真实模型任务及验收协议见 [Coding Agent 能力测试方案](coding-agent-capability-test-plan.zh.md)
和 [EDN 用例规格](coding-capability-suite-v1.edn)。下文保留原始阶段验收方向，执行时以该测试方案的具体协议为准。

### 8.1 离线与边缘集成

- **读/搜索**：窗口连续性、UTF-8、空文件、超过上限、忽略规则、以 `-` 开头的 pattern、无匹配与执行错误；路径和符号链接边界。
- **修改**：唯一匹配、多处不重叠匹配、零匹配/重复/重叠时无修改，读后文件改变，新文件竞争，BOM/换行/权限；同一工作区的 edit/write/exec 串行性。
- **命令**：正常退出与非零退出、输出截断后读取、超时/取消/输出超限、子进程回收；工作区可写、宿主 store 与凭据不可达。
- **恢复**：至少覆盖写入意图已记但未发布、文件已发布但结果未记、命令已启动但结果未记、结果已提交四个真实边界；检查磁盘/进程实际状态及工具调用次数。
- **Coding 循环**：scripted model 驱动真实文件和测试进程，证明失败结果进入后续模型请求，并能据此修正。测试失败不能仅由伪造 tool result 代替。
- **通用包**：未经宿主预定义的新工具能安装调用；不支持的 schema、名称冲突、坏结果、加载异常被拒；作者示例与独立验收标签不能混淆；禁止旧检查器降级绕过验证。

借鉴上游已经覆盖的分支，例如 DeepSeek 的 stale-write/未读覆盖、pi 的编辑不部分应用与取消期间队列保持，但使用本项目生产路径和独立断言验证。[D13]、[D14]、[P13]、[P14]

每个阶段执行相关验证；发布 P4 前完成既有 Harness 和 Cordure 回归。P3 的 56 tests / 590 assertions 是现有基线，不是 P4 预先宣称的结果或要求凑出的测试数量。

### 8.2 真实模型验收任务

建议在固定的 Cordure 仓库副本上采用下列任务；运行 Harness 与被修改的仓库是不同路径，避免模型改动影响正在执行的宿主身份。

1. **CLI 帮助功能**：增加 `help/--help`，无配置和模型凭据也能输出用法并退出 0；无效参数提供可读诊断并退出 1。验收由独立新进程检查输出、退出码及没有模型调用。
2. **CLI 命令记录查询**：增加只读命令记录列表和 session 过滤，保持不初始化 provider/worker 的查询能力。验收使用事先固定的小数据库检查过滤、空结果、排序和无写入。
3. **自主扩展**：让 Agent 为真实测试输出生成 `summarize_test_output` 纯工具，自行定义 schema，安装后实际调用；以预先固定的正常、失败、异常输出检查结果。新 JVM 只复用已有包，不重新生成。该工具不在宿主 `tasks` registry 中。

前两项是具体候选任务，开跑前核对基线仍存在对应缺口并固定验收；不把已实现功能重新包装成新任务。独立验收数据放在候选可写工作区之外。模型新写的测试保留，但不能作为唯一成功依据。

记录所有尝试、模型调用、tokens、耗时、实际命令和日志摘要、任务起点与最终 diff、失败原因及是否发生自动修正。真实模型若一次通过，应如实记录；修正路径已有离线证据，不人为要求真实模型先写坏代码。出现失败后保留证据，按固定预算处理，不只汇报成功样本。

## 9. 本次调研边界

本计划记录调研时的上游事实、本地基线缺口和拟议合同。文件修改、项目命令执行、恢复和真实模型验收的最新状态见实施记录及验收报告；通用纯工具包的完成证据见上述 P4.4 验收。

已按仓库要求查找 `consult-expert` skill 与可调用工具；当前环境未提供，无法调用。本次没有外部专家复核，源码阅读不替代该复核。

[D1]: https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/fs/tool-fs/src/index.ts
[D2]: https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/fs/tool-fs/src/read.ts
[D3]: https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/fs/tool-fs/src/write.ts
[D4]: https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/fs/tool-fs/src/edit.ts
[D5]: https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/fs/fs-observation-policy/src/index.ts
[D6]: https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/fs/fs-local/src/index.ts
[D7]: https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/fs/tool-fs-search/src/index.ts
[D8]: https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/shell/tool-bash/src/index.ts
[D9]: https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/boot/plugin-manager/src/tools.ts
[D10]: https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/boot/plugin-manager/src/operations.ts
[D11]: https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/bundle/base/cordis.patch.yml#L281-L306
[D12]: https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/fs/fs-local/src/fsio.ts
[D13]: https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/fs/tool-fs/tests/integration.spec.ts
[D14]: https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/fs/fs-local/tests/filesystem.spec.ts
[P1]: https://github.com/earendil-works/pi/blob/136b87e8a7f5a3e5186de0289523ba327dc592fc/packages/coding-agent/src/core/tools/index.ts
[P2]: https://github.com/earendil-works/pi/blob/136b87e8a7f5a3e5186de0289523ba327dc592fc/packages/coding-agent/src/core/tools/read.ts
[P3]: https://github.com/earendil-works/pi/blob/136b87e8a7f5a3e5186de0289523ba327dc592fc/packages/coding-agent/src/core/tools/edit.ts
[P4]: https://github.com/earendil-works/pi/blob/136b87e8a7f5a3e5186de0289523ba327dc592fc/packages/coding-agent/src/core/tools/write.ts
[P5]: https://github.com/earendil-works/pi/blob/136b87e8a7f5a3e5186de0289523ba327dc592fc/packages/coding-agent/src/core/tools/bash.ts
[P6]: https://github.com/earendil-works/pi/blob/136b87e8a7f5a3e5186de0289523ba327dc592fc/packages/coding-agent/src/core/tools/file-mutation-queue.ts
[P7]: https://github.com/earendil-works/pi/blob/136b87e8a7f5a3e5186de0289523ba327dc592fc/packages/coding-agent/src/core/tools/grep.ts
[P8]: https://github.com/earendil-works/pi/blob/136b87e8a7f5a3e5186de0289523ba327dc592fc/packages/coding-agent/src/core/tools/find.ts
[P9]: https://github.com/earendil-works/pi/blob/136b87e8a7f5a3e5186de0289523ba327dc592fc/packages/coding-agent/src/core/extensions/types.ts#L579-L656
[P10]: https://github.com/earendil-works/pi/blob/136b87e8a7f5a3e5186de0289523ba327dc592fc/packages/coding-agent/src/core/extensions/loader.ts#L562-L654
[P11]: https://github.com/earendil-works/pi/blob/136b87e8a7f5a3e5186de0289523ba327dc592fc/packages/coding-agent/src/core/resource-loader.ts
[P12]: https://github.com/earendil-works/pi/blob/136b87e8a7f5a3e5186de0289523ba327dc592fc/packages/coding-agent/src/core/tools/edit-diff.ts
[P13]: https://github.com/earendil-works/pi/blob/136b87e8a7f5a3e5186de0289523ba327dc592fc/packages/coding-agent/test/file-mutation-queue.test.ts
[P14]: https://github.com/earendil-works/pi/blob/136b87e8a7f5a3e5186de0289523ba327dc592fc/packages/coding-agent/test/tools.test.ts
