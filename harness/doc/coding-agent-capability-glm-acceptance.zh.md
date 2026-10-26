# GLM 启动环境修复后的完整验收

批次：`formal-05`。首项任务开始：2026-10-25T13:31:01.518493+00:00；完成记录：2026-10-25T21:00:39.802324+00:00。

18 次独立运行全部结束，原始验收结果通过 **17/18**。六类各至少 2/3 的功能门槛达到；严格整批验收通过。

本轮使用修正后的主仓库代码，从 18 个新工作区和任务库开始；全部任务在首次模型调用前登记。没有重启任务、替换失败结果或借用旧批次结果。模型为用户指定的 `GLM-5.3-Flash-EXL3`，服务地址为 `http://200.110.0.21:8888/v1`。

## 启动问题与修复证据

第一处问题是 `rg` 的选择依赖启动时的 `PATH`。准备和重开经过不同环境时会解析到不同程序路径，宿主因安装配置不一致而拒绝重开。运行器现在将真实路径和 SHA-256 写入预检及协议，并在全部任务配置中显式固定路径；每个阶段开始前核对程序内容和配置。安装兼容性检查继续生效。

真实跨环境测试先在一个 `PATH` 下安装检查器，再通过优先指向另一份 `rg` 的 systemd 服务重开。未固定路径时复现拒绝，固定路径后能够搜索且安装、包和事件不变；另有同路径替换程序的拒绝测试。专项 **7 tests / 46 assertions** 通过，也包含在后续完整回归中。
见[环境分析](capability-glm-evidence/formal-04/validation/environment-assessment.json)、[专项日志](capability-glm-evidence/formal-04/validation/targeted-environment.log)和[路径固定补丁](capability-glm-evidence/formal-04/validation/environment-fix.patch)。

完整运行又暴露了独立的参数展开问题：systemd 在 bubblewrap 清除环境之前处理命令参数里的变量，因此 Shell 代码中的 `${...}` 和 `$$` 可能已被改写。共享启动器加入 `--expand-environment=no`，使参数原样进入目标进程；该选项由 systemd 254 引入，默认展开行为及选项语义见 [systemd-run 官方文档](https://www.freedesktop.org/software/systemd/man/latest/systemd-run.html)。

新增真实隔离回归使用专门构造的宿主标记，检查直接参数、Shell 变量与长度、带引号的 heredoc、空参数、美元符号和宿主环境清除。旧代码在 9 条断言中失败 2 条，修正后 9 条全部通过。另从原始事件中提取已审阅的无害触发命令，在新工作区复现：旧启动器输出 `0` 后跟两个换行，修正后输出两行 `0`、`5000`（均带行尾换行）。复现没有调用模型，也没有读取真实凭据。
见[修复补丁](capability-glm-evidence/formal-05/validation/verified-checks/argument-fix/argument-expansion-fix.patch)、[旧代码反例](capability-glm-evidence/formal-05/validation/verified-checks/argument-fix/red-regression.log)、[修复回归](capability-glm-evidence/formal-05/validation/verified-checks/argument-fix/green-regression.log)、[原始触发复现](capability-glm-evidence/formal-05/validation/verified-checks/argument-fix/original-trigger-recheck.json)和[修复后复现](capability-glm-evidence/formal-05/validation/verified-checks/argument-fix/fixed-trigger-recheck.json)。

另修正了验收器对 CLI 诊断文字的漏判：`require`、`requires`、`required` 均接受，空诊断和错误退出码仍拒绝。新增真实 CLI 子进程回归为 1 项测试、15 条断言。对旧批次已保存的 33 份观测重新计算时，仅 C1-3 的一项判断改变；未重跑旧模型任务或候选子进程，旧评分保持原样。
见[诊断匹配补丁](capability-glm-evidence/formal-05/validation/verified-checks/grader-fix/grader-diagnostic-fix.patch)、[旧逻辑反例](capability-glm-evidence/formal-05/validation/verified-checks/grader-fix/regression-before-fix.log)和[保存观测的复核](capability-glm-evidence/formal-05/validation/verified-checks/grader-fix/saved-observation-recheck.json)。

## 回归、预检和新批次准备

| 验证 | 测试 | 断言 | 结果 |
| --- | ---: | ---: | --- |
| Core 完整检查 | 43 | 198 | 零失败、零错误 |
| Harness 完整回归 | 102 | 997 | 零失败、零错误 |
| 合计 | 145 | 1,195 | 通过 |

Harness 完整回归与六类正反例预检先在独立修复副本中通过，lint 为零错误、零警告。旧批次封存后才应用四个修复文件，并核对主仓库全部 99 份源码与该副本逐字节一致。Core 的 12 份源码及构建文件未改变，因此复用已通过的 Core 测试、lint、生产命名空间加载、架构检查和 JAR 构建结果。

预检复用有单独证明：比较两处源码、候选 README、依赖挂载和工具身份，仅将新预检身份文件的执行仓库指向主仓库，原预检结果按字节保留。没有把复用检查记成再次执行。
见[验证清单](capability-glm-evidence/formal-05/validation/validation.json)、[主仓库应用核对](capability-glm-evidence/formal-05/validation/application-validation.json)、[Harness 完整日志](capability-glm-evidence/formal-05/validation/verified-checks/argument-fix/regression-harness.log)、[Core 日志](capability-glm-evidence/formal-05/validation/verified-checks/unchanged-core/regression-core.log)、[预检复用证明](capability-glm-evidence/formal-05/validation/preflight-reuse.json)及[16 份挂载依赖的摘要核对](capability-glm-evidence/formal-05/validation/dependency-continuity.edn)。

新批次由独立 systemd 服务运行，总时限为 `infinity`；固定并检查九个执行文件、七份控制脚本和 GLM 配置的摘要。全部 18 个任务库在实际启动环境中成功打开后才调用模型；C5 仅预装命名空间检查器。任务时长、模型请求次数、候选次数和模型响应时限均不设预算，客户端不发送 `max_tokens`；命令与 worker 的隔离和资源限制继续生效。并行上限为 3，执行顺序预先固定，优先覆盖跨 JVM 场景。
见[启动前检查](capability-glm-evidence/formal-05/launch-ready.edn)、[服务配置](capability-glm-evidence/formal-05/validation/launcher-service.json)和[全部任务的执行顺序](capability-glm-evidence/formal-05/validation/launch-order.json)。

## 真实模型结果

| 用例 | 内容 | 重复 1 | 重复 2 | 重复 3 | 通过数 |
| --- | --- | --- | --- | --- | ---: |
| C1 | CLI 帮助、参数诊断与旧命令回归 | [任务未通过](capability-glm-evidence/formal-05/cli-help/1/summary.edn) | [通过](capability-glm-evidence/formal-05/cli-help/2/summary.edn) | [通过](capability-glm-evidence/formal-05/cli-help/3/summary.edn) | 2/3 |
| C2 | 命令记录查询与 session 过滤 | [通过](capability-glm-evidence/formal-05/command-query/1/summary.edn) | [通过](capability-glm-evidence/formal-05/command-query/2/summary.edn) | [通过](capability-glm-evidence/formal-05/command-query/3/summary.edn) | 3/3 |
| C3 | 多模块配置合并修复 | [通过](capability-glm-evidence/formal-05/config-overlay/1/summary.edn) | [通过](capability-glm-evidence/formal-05/config-overlay/2/summary.edn) | [通过](capability-glm-evidence/formal-05/config-overlay/3/summary.edn) | 3/3 |
| C4 | 长日志诊断与修复 | [通过](capability-glm-evidence/formal-05/long-log-repair/1/summary.edn) | [通过](capability-glm-evidence/formal-05/long-log-repair/2/summary.edn) | [通过](capability-glm-evidence/formal-05/long-log-repair/3/summary.edn) | 3/3 |
| C5 | 检查器生成、安装、调用与跨 JVM 复用 | [通过](capability-glm-evidence/formal-05/checker-lifecycle/1/summary.edn) | [通过](capability-glm-evidence/formal-05/checker-lifecycle/2/summary.edn) | [通过](capability-glm-evidence/formal-05/checker-lifecycle/3/summary.edn) | 3/3 |
| C6 | 新 JVM 中继续开发 status 过滤 | [通过](capability-glm-evidence/formal-05/continued-development/1/summary.edn) | [通过](capability-glm-evidence/formal-05/continued-development/2/summary.edn) | [通过](capability-glm-evidence/formal-05/continued-development/3/summary.edn) | 3/3 |

C1-1 的原始判定未通过，唯一失败项是无参数诊断的关键词匹配。保存的子进程结果为退出码 1，错误信息包含 `no command given; expected run, resume, inspect, list, rollback, help`。该输出给出了可读的缺少命令诊断，但冻结评分器接受的关键词没有覆盖这一表述，属于诊断措辞漏判。
表格、总分和门槛计算保留冻结评分；另存[只读复核记录](capability-glm-evidence/formal-05/validation/cli-help-1-failure-review.json)，其中绑定原始摘要与验收观测的 SHA-256。复核只读取已保存观测，没有重跑候选或改变评分。

独立验收同时检查功能、旧行为回归、路径约束与真实过程证据。C5、C6 的第二阶段按协议使用新的 JVM；模型声称完成或某条命令退出 0 均不能替代验收。

本轮共 **452** 次模型请求，其中 452 次有用量记录，0 次用量未知。已知输入 19,476,800、输出 666,706，合计 20,143,506 tokens。服务未单独报告的推理和缓存命中 token 保持未知。

| 运行 | 模型请求 | 输入 tokens | 输出 tokens | 总 tokens | 耗时（秒） |
| --- | ---: | ---: | ---: | ---: | ---: |
| C1-1 | 30 | 1,117,059 | 46,458 | 1,163,517 | 6174.5 |
| C1-2 | 32 | 1,294,385 | 40,546 | 1,334,931 | 5018.8 |
| C1-3 | 14 | 376,513 | 28,545 | 405,058 | 2385.2 |
| C2-1 | 24 | 894,425 | 24,027 | 918,452 | 4109.0 |
| C2-2 | 35 | 1,709,939 | 34,050 | 1,743,989 | 5496.5 |
| C2-3 | 25 | 979,777 | 24,334 | 1,004,111 | 4099.9 |
| C3-1 | 14 | 345,772 | 31,709 | 377,481 | 2330.3 |
| C3-2 | 15 | 268,748 | 21,528 | 290,276 | 2104.7 |
| C3-3 | 14 | 278,979 | 22,256 | 301,235 | 3037.3 |
| C4-1 | 15 | 206,599 | 6,988 | 213,587 | 2431.0 |
| C4-2 | 13 | 192,093 | 8,128 | 200,221 | 1670.0 |
| C4-3 | 13 | 193,810 | 8,405 | 202,215 | 838.0 |
| C5-1 | 28 | 2,130,204 | 91,546 | 2,221,750 | 7195.2 |
| C5-2 | 23 | 1,270,348 | 63,000 | 1,333,348 | 5298.1 |
| C5-3 | 22 | 904,900 | 49,973 | 954,873 | 4132.6 |
| C6-1 | 43 | 2,635,825 | 48,394 | 2,684,219 | 9359.7 |
| C6-2 | 49 | 2,585,202 | 60,780 | 2,645,982 | 7766.8 |
| C6-3 | 43 | 2,092,222 | 56,039 | 2,148,261 | 7192.2 |

耗时包含排队、生成、工具执行和独立验收。上述统计仅属于 `formal-05`，没有合并旧批次或修复诊断。

## 原始记录与最终审计

`formal-04` 在发现参数展开缺陷后作为诊断批次封存：12 项完成、3 项中断、3 项未启动。已完成原始评分为 11 项通过、1 项未通过，三个待返回的模型请求保留为未知用量。该批次的严格完整验收为 false；停止原因是确认的启动器缺陷，并非预算耗尽。
旧库完整性、事件 replay、已完成摘要及冻结源码均已核对，512 个归档文件通过摘要验证。见[旧批次诊断审计](capability-glm-evidence/formal-04/diagnostic-audit.json)和[旧批次归档摘要](capability-glm-evidence/formal-04/artifacts.edn)。更早的恢复与补测仍见[前轮报告](coding-agent-capability-glm-results.zh.md)，原结论不改写。

本轮冻结源码共 99 个文件，摘要为 `60290a30442210e1cfc6c3e55b39323953268a329dc8d1e46ec9729b13c3d87c`；协议摘要为 `0d5ffb4a6fbf449707bf756a498730b8841df780fe69b0a2ae6e2116401533c4`。最终核对包括源码、挂载依赖、固定工具与环境、18 个唯一结果、任务配置、真实请求的模型地址、无预算参数、SQLite 完整性、事件导出、各 session 的纯 replay、命令结算、用量重算及工作区摘要。
见[最终审计](capability-glm-evidence/formal-05/audit.edn)、[冻结协议](capability-glm-evidence/formal-05/protocol.edn)、[启动环境](capability-glm-evidence/formal-05/validation/launch-environment.json)、[最终环境核对](capability-glm-evidence/formal-05/validation/environment-final.json)和[归档文件摘要](capability-glm-evidence/formal-05/artifacts.edn)。原始数据库、事件、命令输出和工作区保留在 `harness/target/capability-glm/formal-05/`。

本次范围是现有 Coding 工具、真实开发闭环及预定义检查器合同内的生成和复用。P4.4 通用 `pure-tool` 包仍未实现。执行环境要求 Linux、systemd 254 或更新版本的 user manager、cgroup v2、bubblewrap 和 ripgrep。本环境未提供 `consult-expert` skill 或工具，未进行外部专家复核。
