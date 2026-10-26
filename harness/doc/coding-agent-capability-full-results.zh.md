# Coding Agent 完整能力测试报告

日期：2026-10-24。18 次正式运行及审计已完成，整体能力验收未达到每类至少 2/3 的门槛。冻结自动评分为 **8/18**，修正一项日志观测漏判后的证据复核为 **9/18**；原始失败记录全部保留，没有追加模型运行。

本轮按[测试方案](coding-agent-capability-test-plan.zh.md)和[冻结任务集](coding-capability-suite-v1.edn)执行六类任务，每类三次，共 18 次。C5、C6 每次包含两个阶段，并在第二阶段前启动新的 JVM。原有[试运行](coding-agent-capability-pilot-results.zh.md)及其失败记录单独保留。

## 底层验证

正式运行的冻结基线共有 130 个测试、1,071 条断言得到通过验证。这个数字是下列去重后的覆盖合计，不是单个命令的输出。

| 范围 | 测试 | 断言 | 结果 |
| --- | ---: | ---: | --- |
| Core 全量 | 43 | 198 | 通过 |
| Harness 全量中的其他用例 | 82 | 653 | 通过 |
| 包安装与 Coding 组合的崩溃矩阵，修正夹具后重测 | 1 | 206 | 通过 |
| 新增正式验收器测试 | 4 | 14 | 通过 |
| 合计 | 130 | 1,071 | 当前用例均已覆盖 |

第一次 Harness 全量输出为 83 tests / 657 assertions，2 failures / 2 errors，均来自同一个组合崩溃测试的启动夹具：新增 Coding 配置后，旧夹具把工作区嵌套在 store 中，宿主按隔离合同拒绝启动。改为独立工作区后，完整 14 个持久化边界重测通过。原始失败日志与修复后的结果均已保留。

新增验证包括：

- 五项性质测试，各 100 个生成样本：Unicode/BOM/LF/CRLF 编辑的独立拼接结果、完整行窗口分页、含一个错误片段的修改不写盘、工具目录更新时旧 bundle 保持闭合、合法事件与取消序列的纯 replay 和迟到结果拒绝。
- 生产 app/driver 的完整流程：stale 文件与更新后的 AGENTS 错误进入实际模型请求，重新读取后成功修改；批量调用取消后，已请求项结算、其余项跳过。
- 实际文件和进程：发布前的可控阻塞、取消后仍保持工作区串行性、命令读取最终内容、旧版本修改不能覆盖；两路拆分 UTF-8 输出、无尾部换行、原始日志、子进程取消与服务停止。
- 八个 Coding 崩溃场景增加第二次新 JVM 恢复，检查事件与副作用不重复；原有 14 个包管理崩溃场景加入 Coding 工具组合检查。

## 正式任务与原始自动评分

| 用例 | 内容 | 第一次 | 第二次 | 第三次 | 至少 2/3 通过 |
| --- | --- | --- | --- | --- | --- |
| C1 | CLI help、参数诊断及旧命令回归 | 预算耗尽，存在回归 | 预算耗尽，缺少最终重测 | 通过 | 否，1/3 |
| C2 | 命令记录查询、session 过滤 | 预算耗尽，功能检查通过 | 预算耗尽，功能检查通过 | 通过 | 否，1/3 |
| C3 | 多模块配置合并与来源修复 | 通过 | 通过 | 通过 | 是，3/3 |
| C4 | 长日志中的实际失败诊断与修复 | 自动评分未通过，存在漏识别 | 预算耗尽，也存在漏识别 | 通过 | 原评分否，1/3 |
| C5 | 生成、安装、调用检查器，新 JVM 复用 | 请求预算耗尽 | 候选包预算耗尽，原分类为任务失败 | 通过 | 否，1/3 |
| C6 | 命令查询在新 JVM 中继续开发 status 过滤 | 通过 | 预算耗尽，最终 CLI 语法错误 | 预算耗尽，rollback 回归 | 否，1/3 |

每次通过都要求实际任务完成、独立功能验收、原有回归、保护路径和必要执行证据同时成立。模型的最终回复和 `:completed` 状态不单独构成通过。任何任务失败、预算耗尽或基础设施问题都会保留，不补做成功样本替换。

任务使用 `deepseek-flash`，thinking 为 `enabled`，reasoning effort 为 `low`，最大输出 32,768 tokens。C1—C4 每次任务预算为 10 分钟、30 次请求；C5—C6 两阶段共享 15 分钟，每阶段最多 30 次请求。独立验收另行运行；两阶段之间的验收时间会消耗共享剩余时间。使用量从实际 provider 记录汇总，缺失用量单列。

正式 cohort 为 `formal-01`，在 2026-10-24 17:18 UTC 启动，最多并行三次独立运行。启动前核对 18 个项目均未开始、同类三次初始文件相同、真实模型调用数为零。源码清单 SHA-256 为 `3c01ec5c60e946759e156bcf38dd8d10bd7fdfe4aa8e3a8707fe4652274076f2`；协议文件 SHA-256 为 `d40032833ca010bd6f1e84b74fc121eeb865fb0bfd361e56ca75fdc2a5e33e16`。基线包含当时尚未提交的实现和测试，不能仅用 Git HEAD `90eaba9` 代替。

## 失败分析与评分复核

C1 第一次把 rollback 所需的 `:action`、`:target-revision`、`:expected-revision` 错改为 `:revision`，公开回归和独立调用合同检查均拒绝了补丁。第二次的最终代码通过独立检查，但模型只运行过一次失败测试，没有在请求上限内完成修改后的成功重测与任务收尾。C2 三份最终补丁均通过功能和回归检查，其中两次仍因请求预算耗尽而未完成任务。

C3 三次均先复现真实失败，再完成修复、回归和独立行为检查。C4 三份补丁均通过最终功能检查，但原验收器漏识别了两次有效的日志路径：模型将测试输出重定向到文件，报告内部测试的 `exit=1`，随后读取或筛选文件中的失败诊断；外层 shell 自身返回 0。

C4 前两次快照中的 `verify.log` 都为 323,545 bytes，SHA-256 均为 `8f988c58fe726011f352184ec23f2eee967903b44abbb36ab9ca28ae10111a09`，与冻结预检的完整失败输出完全一致。运行前源码未修改，后续模型请求的工具消息包含真实失败诊断。因此第一次应按方案允许的替代诊断路径认定通过；第二次的诊断证据也成立，但请求预算耗尽仍构成失败。第三次直接使用了三次 `exec_output`，原评分即通过。C4 的原评分为 1/3，证据复核为 2/3。

C5 第一次的两版源码分别出现括号和 `let` 语法错误，未获准安装；第二次多次未通过 `keys/intermediate` 合同检查，随后耗尽候选包预算。只有第三次完成生成、安装、配置修复、真实调用及新 JVM 复用。候选包预算来自宿主的既有约束；原执行器把这类停止归为 `task-failed`，原始分类已保留。

C6 第一次两个阶段均通过。另两次第一阶段的功能检查通过，但都用完了该阶段请求额度；第二阶段再次达到请求上限。第二次最终 `cli.clj` 存在未配对的 `}`，测试与查询无法加载；第三次 status 查询本身通过独立检查，但改坏了 rollback 参数合同，公开回归产生两条失败。

原始 cohort 完成审计和归档之后，才修改执行器的日志观测逻辑。新逻辑把预检日志摘要冻结进协议，要求匹配实际文件摘要、大小、未改动的运行起点和真实模型工具消息；另外将后续运行的 `candidate-budget` 归入预算耗尽。新增回归覆盖同一命令筛选和分开读取日志，以及错误摘要、错误大小、无失败状态、起点已改变和助手自述等反例。相关测试为 **8 tests / 42 assertions，0 failures / 0 errors**，宿主、执行器与测试代码 lint 为 0 errors / 0 warnings。

修正及[复核记录](capability-full-evidence/formal-01-review/review.edn)独立归档，包括[补丁](capability-full-evidence/formal-01-review/grader-fix.patch)和[测试输出](capability-full-evidence/formal-01-review/validation/grader-redirected-after.log)。此次复核只重新读取已保存证据，不是新的真实模型 cohort。复核后 C1—C6 分别为 **1/3、1/3、3/3、2/3、1/3、1/3**，总体结论仍未达标。

## 实际用量与耗时

全部 525 次请求都有 provider 用量记录，未知用量为 0。输入共 18,415,701 tokens，输出 384,865 tokens，合计 18,800,566 tokens。输入中的缓存命中为 17,816,448 tokens；输出中的 reasoning 为 228,972 tokens，均未重复计入总量。响应中记录的模型均为 `deepseek-flash`。

| 运行及结果记录 | 请求 | 输入 tokens | 输出 tokens | 总 tokens | 记录耗时（秒） |
| --- | ---: | ---: | ---: | ---: | ---: |
| [C1-1](capability-full-evidence/formal-01/cli-help/1/summary.edn) | 30 | 930,007 | 25,930 | 955,937 | 360.2 |
| [C1-2](capability-full-evidence/formal-01/cli-help/2/summary.edn) | 30 | 847,110 | 20,917 | 868,027 | 321.6 |
| [C1-3](capability-full-evidence/formal-01/cli-help/3/summary.edn) | 29 | 662,159 | 21,330 | 683,489 | 358.3 |
| [C2-1](capability-full-evidence/formal-01/command-query/1/summary.edn) | 30 | 921,010 | 13,201 | 934,211 | 273.0 |
| [C2-2](capability-full-evidence/formal-01/command-query/2/summary.edn) | 30 | 1,093,958 | 12,751 | 1,106,709 | 313.0 |
| [C2-3](capability-full-evidence/formal-01/command-query/3/summary.edn) | 29 | 778,103 | 11,923 | 790,026 | 255.3 |
| [C3-1](capability-full-evidence/formal-01/config-overlay/1/summary.edn) | 10 | 95,714 | 7,111 | 102,825 | 75.7 |
| [C3-2](capability-full-evidence/formal-01/config-overlay/2/summary.edn) | 10 | 96,009 | 6,728 | 102,737 | 76.8 |
| [C3-3](capability-full-evidence/formal-01/config-overlay/3/summary.edn) | 17 | 205,180 | 8,373 | 213,553 | 112.7 |
| [C4-1](capability-full-evidence/formal-01/long-log-repair/1/summary.edn) | 12 | 93,765 | 4,250 | 98,015 | 63.5 |
| [C4-2](capability-full-evidence/formal-01/long-log-repair/2/summary.edn) | 30 | 764,669 | 30,966 | 795,635 | 301.2 |
| [C4-3](capability-full-evidence/formal-01/long-log-repair/3/summary.edn) | 16 | 305,287 | 7,229 | 312,516 | 124.4 |
| [C5-1](capability-full-evidence/formal-01/checker-lifecycle/1/summary.edn) | 33 | 770,302 | 20,503 | 790,805 | 285.4 |
| [C5-2](capability-full-evidence/formal-01/checker-lifecycle/2/summary.edn) | 28 | 998,655 | 41,629 | 1,040,284 | 415.2 |
| [C5-3](capability-full-evidence/formal-01/checker-lifecycle/3/summary.edn) | 32 | 1,197,554 | 42,363 | 1,239,917 | 478.5 |
| [C6-1](capability-full-evidence/formal-01/continued-development/1/summary.edn) | 39 | 1,485,329 | 24,852 | 1,510,181 | 522.5 |
| [C6-2](capability-full-evidence/formal-01/continued-development/2/summary.edn) | 60 | 3,516,797 | 47,802 | 3,564,599 | 792.9 |
| [C6-3](capability-full-evidence/formal-01/continued-development/3/summary.edn) | 60 | 3,654,093 | 37,007 | 3,691,100 | 911.2 |
| 合计 | 525 | 18,415,701 | 384,865 | 18,800,566 | — |

耗时取原始 `summary.edn` 的 `elapsed-ms`，包含阶段记录和独立验收，不含其后的最终证据导出；各运行的 launcher 总时长另外保存。原执行器在结果中重复存储完整命令上下文，特别拖慢了 C6 的记录过程，因此这些数值不能当作纯模型推理耗时。后续版本已去掉结果投影中的重复上下文，并对大体积原始事件使用紧凑 EDN；完整事件、命令日志和 SQLite 仍独立保留，真实 C6 事件的读写往返校验通过。

## 验收器与夹具

公开候选项目、运行宿主、私有验收材料分别保存。候选项目是独立 Git 导出；最终候选代码只在只读、无网络、无模型凭据的隔离进程中加载。命令查询使用独立 SQLite 输入，比较全部逻辑记录前后值，并阻止查询初始化 app 或 worker。配置合并使用 14 组独立输入和 CLI 接口检查。

C4 的真实失败诊断位于超过 64 KiB 的原始输出中，已不在内联尾部。验收同时核对真实失败、后续模型请求中的工具诊断和最终行为；`exec_output` 是否使用单独记录，其他有效诊断路径也可接受。

C5 正控制已通过完整生成、验证、安装、修复和调用过程，再在新 JVM 中复用。两阶段共 18 项验收检查通过；另有常量空结果、未调用工具和重新生成包的负控制。该正控制使用可控模型，不计入真实模型的 18 次结果。复用阶段允许只读检查包信息，配置可以保留无关字段。

预检发现的相对挂载路径、组合测试工作区位置及验收程序问题均在真实模型运行前修正。一次预检在执行期间遇到验收规则更新，最终源码冻结检查按预期拒绝了该轮结果；正式 cohort 只使用随后整轮通过的最终基线。

## 证据和边界

原始[审计](capability-full-evidence/formal-01/audit.edn)确认 18 个计划运行全部存在，期间宿主源码和依赖未变化；全部数据库完整性检查通过，事件导出与数据库一致，所有 command 已结算，用量从事件重新计算后与汇总相同，验收后的工作区与最终快照一致。六次第二阶段的旧事件前缀、无副作用重开和初始指令持久化检查均通过，三次 C6 的新 AGENTS 规则检查也均通过。运行结束后没有残留活动的 Cordure 命令或 worker 服务。

- [冻结协议](capability-full-evidence/formal-01/protocol.edn)、[启动检查](capability-full-evidence/formal-01/launch-ready.edn)和[18 次完整结果投影](capability-full-evidence/formal-01/observations.edn)。
- [原始归档摘要清单](capability-full-evidence/formal-01/artifacts.edn)：包含冻结宿主源码、六类初始项目、各次补丁、阶段验收、预检控制和底层验证日志。摘要保留原始大文件的 SHA-256 关联。
- [复核归档摘要清单](capability-full-evidence/formal-01-review/artifacts.edn)：日志证据、修正源码与补丁、测试记录；原始归档保持不变。
- 完整模型事件、SQLite、命令原始日志与工作区快照保存在本地 `harness/target/capability-full/formal-01/`。

宿主代码 lint 命令为 `clj-kondo --lint src test dev/ca integration resources`（在 `harness/` 下）。`dev/capability-fixtures` 是候选项目及检查器输入，其中 C5 输入文件路径与 namespace 不对应，不作为宿主命名空间编译；对整个 `dev` 扫描产生的提示也在复核日志中保留。

这轮候选补丁用于能力评估，独立保存在各次工作区中。本轮主仓库交付的是测试、公开夹具、执行器与验收器。C5 仍使用宿主已经支持的 `check_edn_config` 合同；任意新工具合同的 P4.4 能力没有纳入这 18 次验收。每类三次重复也不足以证明生产可靠性。
