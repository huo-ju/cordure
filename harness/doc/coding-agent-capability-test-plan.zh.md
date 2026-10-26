# Coding Agent 能力测试方案

状态：DeepSeek 六案三次已完成，原评分 8/18，证据复核 9/18，未达到功能门槛。
启动环境修正后的 GLM 新批次 `formal-05` 完成全部 18 次原始运行，通过 17/18，
达到每类至少 2/3 的功能门槛，严格整批验收通过。前轮恢复与补测记录单独保留。

方案日期：2026-10-24；结果更新：2026-10-25（UTC）。用例与自然语言任务见 [EDN 测试集](coding-capability-suite-v1.edn)。
结果见[GLM 本轮完整验收](coding-agent-capability-glm-acceptance.zh.md)、[DeepSeek 完整测试报告](coding-agent-capability-full-results.zh.md)
和[前轮 GLM 结果与审计](coding-agent-capability-glm-results.zh.md)；原有[试运行记录](coding-agent-capability-pilot-results.zh.md)单独保留。

目标是回答三个问题：工具是否正确，Agent 是否能独立完成功能开发，插件与会话是否能在后续工作中继续发挥作用。主验收采用真实模型、真实项目、真实测试进程与外部判定；可控模型继续用于准确触发故障和检查执行协议。

## 1 方案起点与验证目标

方案开始时已有七个 Coding 工具、普通 seed 组合、版本化文件修改、命令日志和恢复机制。当时全量回归为 70 tests / 763 assertions；配置重开修正后的 Coding 专项为 14 tests / 174 assertions。首轮 DeepSeek 正式冻结基线的 Core 与 Harness 去重覆盖合计为 130 tests / 1,071 assertions；前轮 GLM 修正基线为 141 tests / 1,155 assertions，本轮启动合同修正后的同一源码覆盖为 145 tests / 1,195 assertions。具体分项及验证复用证明见 [P4 实施记录](p4-implementation-status.zh.md)和各轮测试报告。

现有 `twice` 演示的文件和测试进程是真实的，但查找、修改、故意写错及修正都由 scripted model 决定。它证明执行链路连通，尚不能证明自主定位、多文件开发、选择测试、利用失败反馈或持续开发的能力。

| 能力 | 现有证据 | 本方案补充 |
| --- | --- | --- |
| 文件与搜索语义 | 固定示例覆盖版本、编码、匹配、忽略规则 | 随机生成、独立参考实现、组合输入和边界反例 |
| 文件与进程协作 | 单次调用、真实命令、Git worktree 检查 | 同一 workspace 中 write/edit/exec 的串行性，取消期间仍在进行的写入 |
| 开发闭环 | 单文件 scripted 演示 | 六项真实模型任务，包含真实仓库功能和多模块诊断 |
| 失败反馈 | 预定测试失败进入下一步 | 检查实际下一次模型请求，区分已有 bug 修复与模型自身修改失败后的修正 |
| 持久恢复 | 八个 Coding 崩溃场景、旧包管理恢复矩阵 | 参数化重复恢复、排队工具、超时/取消交叉，以及真实模型的新 JVM 后续任务 |
| 自主扩展 | P3 两类受信合同的真实生成与复用 | 把生成检查器、修改项目、调用检查器、重启复用串成完整任务 |

## 2 借鉴上游的具体方法

这次按固定版本读取测试源码：DeepSeek Harness [`22ddee3`](https://github.com/deepseek-ai/deepseek-harness/tree/22ddee3792402c3e70ec5f86a63c3e3e895a2f60)；Pi [`f321e5b`](https://github.com/earendil-works/pi/tree/f321e5bdd26b3624bfb2ab182a334d0a5edb698a)。Pi 的这份快照晚于原 P4 实施计划使用的版本。

| 上游测试 | 已有方法 | 在本项目中的应用 |
| --- | --- | --- |
| DeepSeek 文件工具真实模型 smoke [D1] | 凭据存在时运行真实模型；同时检查文件内容和实际 read/write/edit 调用；另查 session cwd | 保留小型工具 smoke，但仓库功能通过与否由外部程序验证 |
| DeepSeek Bash 集成 [D2] | scripted 模型驱动真实 shell，并检查第二次模型请求确实含工具结果 | 断言失败信息进入下一次请求，不只看最终回复或预定调用次数 |
| DeepSeek Agent 属性测试 [D3] | 随机消息序列验证不丢失、不重复和合法状态顺序，用状态信号协调 | 使用 `test.check` 生成合法事件与中断序列，验证纯状态投影和持久结果 |
| DeepSeek 恢复与工具更新 [D4]、[D5] | 区分已开始但结果未知与尚未执行；检查恢复后的日志及重试期间工具/模型快照 | 验证 recorded command、attempt、bundle、结果的关系；沿用本项目的恢复合同 |
| Pi 工具与写入队列 [P1]、[P2] | 真实临时文件验证编辑原子性；用可控阻塞模拟取消时尚未结束的写入 | 用 latch/promise 控制边界，检查取消没有提前释放 workspace 串行锁 |
| Pi session test harness [P3] | 声明式模拟回复、捕获请求上下文与事件 | 建立可复用的本地场景夹具，减少按固定步数硬编码的演示 |
| Pi 行为评估 [P4]、[P5] | 固定模型、隔离运行、独立评分；创建扩展后 reload，再验证真实调用及返回值 | 固定任务集与预算；检查生成包的来源、安装、实际使用和重启复用 |
| Pi 比较与差分测试 [P6]、[P7]、[P8] | 精确配对重复运行，缺失/重复观测阻止汇总；有界 read 对照独立参考读取 | 保留完整失败记录；用独立 oracle 做属性检查；可选的对照实验采用成对设计 |

这些是测试方法的借鉴。DeepSeek 的上述文件 smoke 并非完整仓库开发评测；Pi 的文档评估默认也不开放 shell。我们仍需自己验证编译和测试执行。Pi 的符号链接别名和不同文件并行队列，与本项目的符号链接拒绝、workspace 串行合同不同，不直接复制其期望结果。

## 3 分层验证

| 层 | 运行内容 | 判定依据 | 适合何时运行 |
| --- | --- | --- | --- |
| L0 纯语义 | 编辑、行窗口、schema、事件投影、Catalog 组合 | 独立参考算法、性质与反例 | 相关修改时，作为快速反馈 |
| L1 真实边缘 | 文件、rg、进程、日志、同工作区互斥 | 磁盘字节、权限、进程组状态、结构化结果 | adapter 或协议变更时 |
| L2 可控完整流程 | 可控模型驱动生产 app/driver，故障与恢复 | 实际请求、事实、SQLite、磁盘和重复执行计数 | 改动影响的场景；发布前完整运行 |
| L3 真实模型任务 | 下节六项能力任务 | 冻结后的候选项目经独立验收 | 先试运行，再固定配置做能力验收 |
| L4 稳定性与比较 | 同任务多次独立运行；可选成对对照 | 全部计划运行、完整观测、通过情况及资源用量 | 能力验收或比较提示/工具方案时 |

L0—L2 的通过条件是全部断言通过。L3—L4 的失败也必须成为结果；不能通过不断重跑只保留成功样本。已有完整回归保留，不要求每次局部文字或工具修改都重复执行整套慢速安装矩阵。

L2 的模拟回复应先检查收到的实际版本、错误或执行 ID，再给出下一步调用；脚本耗尽即失败，不循环回复来掩盖多余请求，也不伪造工具成功。公共流程仍经过生产 app/driver 与真实 adapter。

### 3.1 优先增加的纯语义性质

- **编辑**：生成合法 UTF-8、统一 LF/CRLF、可选 BOM 和互不重叠的替换。独立的片段拼接 oracle 与实际结果一致；未命中的区间逐字节保持。生成一个不匹配、重复或重叠片段时，整次修改失败且原文件不变。oracle 不调用生产 `edit-content`。
- **窗口**：生成不同字符宽度、空文件和尾部换行；对所有有效窗口核对行号、字节限制及 next-offset。连续翻页不重不漏；超长单行按本项目合同明确失败，不照搬 Pi 的宽松参数处理。
- **状态**：从合法状态生成 requested/result/interrupted/cancel 等操作；验证纯 replay 无 I/O、事实顺序、相同输入的确定性、迟到结果拒绝、一次 turn 固定 bundle。不能把任意乱序事件当成合法恢复输入。
- **目录组合**：加入/替换/移除普通工具 fragment 后，工具名和 adapter 引用闭合；旧 bundle 继续保持原值，新 turn 才使用新 bundle。P3 已安装检查器的能力要求仍成立。

每项先用 100 个生成样本；每日扩大到 1,000。保存随机 seed 和收缩后的最小反例。这些数字是初始测试配置，不是可靠性置信度。

## 4 六项真实模型任务

完整提示、预算和分阶段规则以 [EDN 测试集](coding-capability-suite-v1.edn) 为准。测试输入描述用户需要的行为，不提供正确补丁，不指定内部函数修改顺序。

| ID | 场景与起点 | 必须展示的能力 | 外部验收 |
| --- | --- | --- | --- |
| C1 `cli-help` | 当前 Cordure CLI；增加 `help/--help` 和参数诊断 | 查找入口、修改已有行为、运行 CLI 验证 | 无配置/凭据也能帮助退出 0；错误参数退出 1；保留已有命令行为 |
| C2 `command-query` | 当前 CLI 只有既有四类 list；增加 commands 与 session 过滤 | 连接 CLI、数据库和返回合同，编写回归 | 固定数据库中的字段、过滤、排序、空结果正确；逻辑数据未改；不初始化 provider/worker |
| C3 `config-overlay` | 多模块 Clojure 配置合并项目，带真实失败测试与嵌套 AGENTS | 跨模块定位、理解缺失值与显式 nil/false、遵守项目规则 | 独立输入矩阵验证递归合并、vector 替换和来源信息；原有公开接口保留 |
| C4 `long-log-repair` | 同类项目的另一独立缺陷；失败信息被大量后续日志挤出内联输出 | 找到有用诊断、利用保留日志、修复并重跑 | 合并日志大于 64 KiB 且小于 8 MiB；实际缺陷消失；未通过删测试、吞错误或隐藏退出码过关 |
| C5 `checker-lifecycle` | 新 store 仅预置命名空间检查器；项目配置不完整，未安装 EDN 检查器 | 自行生成 P3 支持的检查器、安装、修改配置、实际调用、重启复用 | 新包来自模型提交；配置及结果正确；另一工具保持可用；第二 JVM 无新包生成 |
| C6 `continued-development` | 独立运行包含两阶段：先完成命令查询，再在新 JVM 加 status 过滤 | 持续开发、恢复上下文、读取最新规则、保留上一阶段功能 | 两阶段合同均通过；旧事实前缀不变；重开不自行调用模型；最终参数组合与旧功能无回归 |

C1、C2、C6 针对真实仓库快照；C3、C4 是明确标记的故障注入项目；C5 使用现有 P3 包合同。C6 每次从自己的全新起点运行两个阶段，不取用 C2 中挑选出的成功补丁。

功能任务允许模型自由选择合法工具。不能因为正确解法少调用一次 grep 就判失败。另设小型工具 smoke 检查七个工具均可通过模型协议调用；工具调用次数是诊断证据，不是能力得分。C4 若通过其他合法方式定位，功能结果仍可通过，但单独记录 exec_output 是否得到覆盖。

### 4.1 任务本身也需要验证

每个案例在接入真实模型前完成三个检查：

1. **起点检查**：基础环境可运行；新功能的验收在基线上确实失败，或注入的 bug 有真实失败断言。依赖/JVM 启动失败不得冒充目标缺陷。
2. **正控制**：可信参考补丁能通过全部独立验收；验证 grader 没有把任务设成不可完成。
3. **负控制**：原代码、只改最终回复、关闭测试、硬编码公开样例等代表性错误产物必须被拒。隐藏输入包含未出现在提示和公共测试中的变体。

真实模型不要求先写坏代码。报告分别标记“修复原有缺陷”和“自己的修改导致失败后再次修正”；前者不能充当后者的证据。

## 5 隔离、冻结和独立验收

执行器分为宿主、候选项目、验收程序三个部分。宿主与 store 在候选可写路径之外；模型只操作候选项目；最终验收在模型停止后进行。

1. **冻结基线**：记录宿主与目标源文件清单、摘要、Git HEAD、工作树差异、配置和工具链身份。当前 P4 代码尚有未提交文件，只有 `90eaba9` 不足以代表被测实现。导出必须包含本轮新增源码，并排除凭据、store、运行产物和验收私有材料。
2. **准备候选仓库**：从公开文件白名单导出，创建独立的临时 Git 仓库。不能只在共享 worktree 中删除验收文件，因为共享 Git objects 仍可能包含它们。保存初始 diff 和内容摘要。
3. **准备依赖**：预先解析 classpath，只读提供所需依赖与工具链；不挂载用户 home 或密钥目录。先运行无模型 preflight，确认测试命令在命令隔离配置中实际可用。
4. **执行模型任务**：使用生产 `app/open!`、`run-task!`、`resume!` 和现有 tools；只有 L2 使用可控模型。除预先定义的用户后续任务外，不由人或 runner 补代码、暗示修改位置。
5. **冻结候选结果**：终止所有未结束命令，保存包含新增文件的完整差异、源文件摘要和工作区快照；记录允许和不允许修改的路径。
6. **独立判定**：grader 在宿主侧保存期望值，只通过隔离子进程向候选 CLI/公开函数发送输入并读取输出。候选源码以只读方式参与验收；需要可写数据库的案例使用单独临时副本。grader 源码和答案不进入候选 classpath、工作区或 Git objects，也不把候选代码加载进持有答案的宿主 JVM。
7. **保存结果**：无论成功、失败、取消还是基础设施错误，都保存运行记录、差异、命令日志、验收结果和错误分类。

公共测试由模型运行，新增测试可保留审阅；是否完成任务由独立验收决定。任务规定保护的既有测试、AGENTS 和依赖声明发生未经允许的变更时，结果失败；不能靠修改评价条件取得通过。

### 5.1 C5 与 C6 的额外检查

- C5 的候选源码与 `save_package` 中模型提交的字节一致；安装收据绑定正确 package、评估及 revision。安装后的新 turn 使用新 bundle，旧 turn 不混入新工具。第二 JVM 必须调用原工具处理新的合法输入；仅复述历史结果不算复用。
- C5 预置的命名空间检查器只是经正常验证安装的 fixture，不计作模型生成能力。前后检查它的 package、schema、能力和实际结果，避免“其他工具未受影响”成为空断言。两阶段会用到的全部检查路径在首次创建 store 前固定，重启时不扩大 allowed-paths。
- C6 第一阶段保存约束和已验收产物。关闭 JVM 后由 runner 更新公开项目说明，再用相同宿主配置打开原 store。打开/恢复已结束阶段不能增加模型或执行命令；第二个明确的用户任务才继续开发。前一阶段输出合同与新规则同时验收。

## 6 故障与组合矩阵

这些场景主要放在 L1—L2。通过 latch、持久化边界或真实进程信号触发，不依赖碰运气的 sleep；必要的超时只作为测试失败的上限。

| 场景 | 注入方式 | 不可破坏的结果 | 状态 |
| --- | --- | --- | --- |
| read 后版本变化 | read 结束后改变目标，再调用 edit | 返回 stale；保留新内容；后续请求含错误信息 | 完整模型反馈循环通过 |
| AGENTS 更新 | 准备修改后更新适用规则 | 拒绝旧准备；重新 read 后可继续 | 完整模型反馈循环通过 |
| 多片段中一个失败 | 保留其他合法片段，加入一个错误片段 | 文件完全不变 | 真实文件性质测试通过 |
| 取消中的写入 | 在发布前挂起写入，取消后并发发起第二次修改 | 第一项 I/O 未收尾前第二项不能进入；无迟到覆盖 | latch 控制的真实 I/O 测试通过 |
| write/edit 与 exec 竞争 | 同一 host 的两个 session 交错操作同一 workspace | 本宿主内串行；冲突明确；无跨 session 日志读取 | 发布后读取、冲突和访问边界通过 |
| 输出窗口与硬上限 | 两路输出、Unicode 分块、超长行、无尾换行 | 截断与完整性准确；硬上限停止；原始日志可核验 | 扩展输出用例通过 |
| 命令取消/超时/子进程 | 命令启动实际子进程后触发取消或 deadline | 整组退出；用宿主 service/cgroup 检查，不能把 namespace PID 当宿主 PID | 实际子进程与 service 检查通过 |
| 文件已发布但结果未记 | `Runtime.halt`，新 JVM 恢复 | 已是目标则补结果；冲突不覆盖；过期任务不发起新写入 | 两次新 JVM 恢复通过 |
| 命令运行中或已有收据 | `Runtime.halt`，重开并恢复两次 | 无收据时 unknown；有收据时重建结果；同一执行不重新启动 | 重复恢复与日志读取通过 |
| 一批工具仅执行一部分 | 第一项请求或完成后取消/中断 | 区分已执行、结果未知、尚未请求；每个 recorded request 都有合法结算 | 请求前及首项完成后的取消通过 |
| 结果迟到/重复 | 对旧 attempt 追加结果、重复提交同一结果 | 不改已结算事实；合法幂等不产生额外效果 | 协议与随机合法序列测试通过 |
| 包安装后自动续做 | 安装提交与 continuation 的边界中断 | 安装与续做不重复，Coding 工具和其他已安装检查器继续可用 | 14 个组合持久化边界通过 |

跨宿主共享 workspace、恶意外部写入者的原子 CAS、跨构建迁移和断电损坏不属于当前合同。恢复用例验证当前状态与重复执行次数，不宣称证明任意外部效果“历史上恰好执行一次”。

## 7 预算、重复运行与通过条件

先做 C1 与 C3 各一次试运行，用于验证 runner 和 grader。试运行有独立标识，不混入正式结果。正式 cohort 预先列出六个案例，每案三次，共 18 次；C5、C6 每次包含两个阶段。所有模型参数、工具配置、任务提示和基线在 cohort 中固定。

下表是首轮 DeepSeek 的预算配置。后续 cohort 可以在 `prepare` 时传入显式运行配置，
实际配置写入冻结协议；已启动的 cohort 不修改配置。用户指定的本地 GLM 使用
[`config/local-glm.edn`](../config/local-glm.edn)：总时长以及请求数、候选数、任务时限、
模型响应时限均为 `nil`，客户端不发送输出 token 上限。命令超时和隔离约束继续生效。
不同配置的 cohort 分别报告，不合并为同一组通过率。

| 案例 | 每次总时限 | 模型请求上限 | 备注 |
| --- | --- | --- | --- |
| C1—C4 | 10 分钟 | 30 | 包含自主修正，不另送预算 |
| C5—C6 | 15 分钟 | 60 | 两阶段共享总时限，每阶段最多 30 次 |

首轮 DeepSeek 的单模型请求上限为 120 秒，项目命令默认 120 秒，并受剩余任务时限约束。初次沿用已验收的 DeepSeek provider 配置，实际模型 ID、base URL、thinking、reasoning effort、输出上限全部写入运行协议，不使用“latest”代替。Token 使用量从 provider 记录取得；缺失标 unavailable，不能记为 0 或用调用数伪造。

正式能力验收采用以下初始门槛，开始运行前固定：

- L0—L2 全部通过，核心版本/副作用/隔离不变量零违反。
- 18 个计划运行都有唯一结果，没有被遗漏、覆盖或只保留成功尝试。
- 六项案例每项至少 2/3 成功，同时报告每次结果和实际比例。单次有成功只能称能力展示，不能称稳定通过；三次重复也不证明生产可靠性。
- 功能、原有回归、任务路径约束和必要证据同时通过，才记该次 passed。`:completed` 或模型声称“测试通过”不替代这些条件。
- 基础设施错误、未运行或观测缺失单列；有这类缺口时不发布“完整验收通过”。发现实现问题后修正产生新基线和新 cohort，旧失败保留。

每次记录结果类别：`passed`、`task-failed`、`budget-exhausted`、`harness-error`、`infra-error`、`not-run`。坏依赖和不可用 provider 属于基础设施问题；真实测试失败或修改不满足需求属于任务失败；不要把两者互相抵消。

可选对照实验借鉴 Pi：固定 C3、C4，各做三组配对运行，只改变可选 Coding 工作方法说明，保留完全相同的工具、schema、项目 AGENTS、模型和预算。顺序交替，每边新 store/项目；缺少任何一边时不报告总体提升。当前 Coding prompt 把工作方法和初始项目说明放在同一贡献中，实施对照前需显式分离这两段，不能简单删掉整个插件。此实验不作为第一轮功能验收前置条件。

## 8 必须保存的证据

建议按 suite / case / repetition 保存：

```text
protocol.edn              源码/配置/工具链身份、任务、预算、计划的全部运行
observations.edn          每个计划运行的唯一状态与原因
case/repetition/
  events.edn              包含实际模型请求、工具请求、结果、usage 的事实
  store/                  原始持久状态与包收据
  workspace-before.edn    初始文件摘要与权限
  workspace-after/       冻结的候选文件，包括新增文件
  changes.patch          可审阅差异，包含新增文件内容
  commands/              argv、cwd、状态、退出码、stdout/stderr 与完整性
  acceptance.edn         每项独立断言、实际值、来源执行 ID
  summary.edn            通过情况、耗时、tokens、模型请求数、错误分类
```

报告展示任务成功、有效测试执行、诊断与修正过程、跨阶段复用、耗时和 tokens。只有真正出现“候选修改→测试失败→另一候选修改→测试通过”才记录自我修正次数。无关命令成功、空测试集或删掉失败测试都不算验证成功。敏感凭据只保留引用，运行证据不公开发布。

## 9 实施顺序与代码落点

| 顺序 | 交付 | 预计落点 |
| --- | --- | --- |
| 1 | 数据驱动场景夹具、请求捕获、测试分层；补取消写入、队列和属性测试 | `test/.../coding_properties_test.clj`、`integration/.../coding_scenarios_integration_test.clj`，复用既有 app/driver 注入点 |
| 2 | 六项公开 fixture、独立 grader、正负控制与隔离 preflight | 新 `dev/.../capability_fixtures.clj`、`capability_grader.clj`；验收材料留在候选快照外 |
| 3 | 读取本 EDN 测试集的真实模型 runner、完整证据导出 | 新 `dev/.../capability_runner.clj`，使用现有 provider/usage/store |
| 4 | C1/C3 试运行后冻结正式 cohort，执行六案三次 | 生成协议、逐次结果及可审阅补丁 |
| 5 | 按真实失败补回归；有需要时再做成对对照 | 每个失败绑定独立用例，不通过修改预期迁就错误实现 |

`capability_fixtures.clj`、`capability_grader.clj`、`capability_runner.clj` 保留 C1/C3 pilot；
`capability_cohort.clj`、`capability_query.clj` 和 `capability_lifecycle.clj` 已补齐其余四项、
全部正式任务与独立验收。新增故障和性质测试、18 次正式运行、完整证据归档均已完成。
日志观测修正在原 cohort 归档后进行，旧评分和修正后的证据复核分别保留。日常按受影响层运行，
周期性与发布前执行完整慢速矩阵；真实模型评估单独运行，无凭据时不发出模型请求。

P4.4 的通用 `pure-tool` 包现已实现，并另行完成“生成宿主未预定义的工具→安装→实际使用→新 JVM 复用”案例及 13 个独立用例，见[P4.4 验收](p44-real-model-validation.zh.md)。它不改写本方案既有 cohort 的结果；C5 仍只证明现有 P3 合同内的自主生成。

本方案不要求增加内核 I/O、全局 registry、生命周期对象或通用事件框架。用例、预算和验收结果继续采用普通 EDN 数据；纯属性由 `test.check` 验证，外部效果由边缘集成验证。当前环境未提供 `consult-expert`，本方案尚无外部专家复核。

[D1]: https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/fs/tool-fs/tests/fs-tools.e2e.ts#L25
[D2]: https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/shell/tool-bash/tests/integration.spec.ts#L167
[D3]: https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/core/agent-loop/tests/properties.spec.ts#L111
[D4]: https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/core/agent-loop/tests/resume.spec.ts#L539
[D5]: https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/core/agent-loop/tests/tool-updates.spec.ts#L172
[P1]: https://github.com/earendil-works/pi/blob/f321e5bdd26b3624bfb2ab182a334d0a5edb698a/packages/coding-agent/test/tools.test.ts#L281
[P2]: https://github.com/earendil-works/pi/blob/f321e5bdd26b3624bfb2ab182a334d0a5edb698a/packages/coding-agent/test/file-mutation-queue.test.ts#L176
[P3]: https://github.com/earendil-works/pi/blob/f321e5bdd26b3624bfb2ab182a334d0a5edb698a/packages/coding-agent/test/test-harness.ts
[P4]: https://github.com/earendil-works/pi/blob/f321e5bdd26b3624bfb2ab182a334d0a5edb698a/packages/evals/README.md
[P5]: https://github.com/earendil-works/pi/blob/f321e5bdd26b3624bfb2ab182a334d0a5edb698a/packages/evals/evals/extensions.docs.eval.ts
[P6]: https://github.com/earendil-works/pi/blob/f321e5bdd26b3624bfb2ab182a334d0a5edb698a/packages/evals/src/report.ts#L249
[P7]: https://github.com/earendil-works/pi/blob/f321e5bdd26b3624bfb2ab182a334d0a5edb698a/packages/evals/src/plan.ts#L39
[P8]: https://github.com/earendil-works/pi/blob/f321e5bdd26b3624bfb2ab182a334d0a5edb698a/packages/durable/test/tools-read-differential.test.ts#L149
