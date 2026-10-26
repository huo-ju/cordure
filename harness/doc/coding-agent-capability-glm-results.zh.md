# GLM 无预算 Coding Agent 验证

后续启动环境修正及全新 `formal-05` 批次的结果见[完整验收报告](coding-agent-capability-glm-acceptance.zh.md)。本文保留前轮原始结论。

开始日期：2026-10-24（UTC）；报告完成日期：2026-10-25（UTC）。18 份任务结果及审计已完成，通过 **18/18**。其中 C4 有外部中断重跑，C5 采用启动环境修正后的补测结果，详见下文保留的原始记录。已达到每类至少 2/3 的功能门槛；严格整批验收未通过。

本轮使用用户指定的 `GLM-5.3-Flash-EXL3`，服务地址为 `http://200.110.0.21:8888/v1`。
此前的[完整运行](coding-agent-capability-full-results.zh.md)使用 `deepseek-flash`；报告中的预算耗尽来自宿主设置的请求次数、候选次数和时长上限，没有证据表明 DeepSeek 账户余额耗尽。

## 实现修改

- 增加普通 seed provider `openai-compatible`，通过共享 Chat Completions 传输接入 GLM。凭据可选，不配置 `max-tokens` 就不发送 `max_tokens`。
- 修复本地服务的 HTTP 兼容性：Java 默认 h2c 升级时，实际服务返回 400 并报告缺少请求体；相同请求经 HTTP/1.1 返回 200。共享客户端显式使用 HTTP/1.1，并保留 GLM 的原生 `reasoning` 字段用于工具调用续接。
- 为请求数、候选数、任务时限和模型响应时限增加明确的 `nil` 语义；完整运行器的总时长也为 `nil`。主动取消、命令与 worker 隔离、输入输出大小限制仍然生效。
- 加强通用开发指令：保留已有命令与 API 合同，先加载修改的 Clojure 命名空间，最后一次代码修改后重新执行完整回归，处理失败后再结束任务。
- 澄清公开 EDN 检查器合同的路径排序：逐个字符串元素比较，公共前缀相同时短路径优先。Clojure 向量的长度优先比较不满足该合同；独立验收的期望结果未改。
- 修复用量汇总，缺失的推理和缓存 token 保留为未知，并记录缺失次数。
- 修正真实运行暴露的工具接口：`grep` 支持相对文件或目录；`exec` 的 schema 和描述公开当前命令超时上限，直接调用的错误也会返回具体参数及上下限。原有单命令隔离约束保持有效。

## 验证方法

沿用[能力测试方案](coding-agent-capability-test-plan.zh.md)中六类任务各三次的 18 次设计；C5、C6 的第二阶段在新的 JVM 中执行。通过要求模型完成任务，并满足该用例的独立功能检查、旧行为回归和过程证据。C5 核对检查器行为及生成、安装、调用的来源；其余用例还要求真实测试进程的通过证据。任务提示和判定合同沿用任务集，运行配置显式覆盖旧预算。

正式统计采用修正工具接口后的 `formal-03` 基线。此前的 `formal-02` 是中断的诊断批次：2 次完成并通过、3 次由宿主操作者中断、13 次未启动。第三份 CLI 运行持续把未公开的命令超时上限误判为命令或文件名限制，反复尝试 600000 ms；已修正的上限和诊断反馈通过完整回归后，旧批次停止，完整 18 次在新基线上重新预先登记。旧批次保留 136 次请求、133 次已返回用量和 3 次未知用量；已知输入 4,863,404、输出 151,984、合计 5,015,388 tokens。这些数据单列，不并入下表的新批次统计。见[诊断审计](capability-glm-evidence/formal-02/diagnostic-audit.edn)、[中断原因](capability-glm-evidence/formal-02/diagnostic-interruption.json)和[577 个归档文件的摘要](capability-glm-evidence/formal-02/artifacts.edn)。

`formal-03` 在完成 C1—C3 共 9 次运行后发生了一次外部执行中断。上一轮监控调用被中断，原启动器及任务 JVM 随后已不存在；具体终止原因未确定。三个 C4 任务各留下一个未返回的模型请求，SQLite 完整性和 replay 均通过，但用于严格验收的阶段快照尚未落盘。为避免用推断补造验收证据，保留三份原始数据库、工作区、命令日志及文件摘要，从逐文件相同的冻结基线重新执行 C4 三次。已完成的 9 份结果通过摘要校验后保留，C5、C6 原先尚未启动。模型、提示、预算设置、源码、依赖和判定合同均未改变；此处是有外部中断重跑记录的 18 份完成结果，并非 18 次全部连续无中断的首次尝试。中断的三份尝试单列 43 次请求、40 次已返回用量和 3 次未知用量；已知输入 525,272、输出 28,140、合计 553,412 tokens，不并入完成结果表。见[中断审计与保留结果摘要](capability-glm-evidence/formal-03/interruption-01/interruption.json)、[原始文件保留记录](capability-glm-evidence/formal-03/interruption-01/relocation.json)和[续跑配置](capability-glm-evidence/formal-03/interruption-01/continuation-launch.json)。后续启动器由独立本地服务运行，总时长限制为 `infinity`。

续跑启动器的 `PATH` 与原准备环境不同，C5 的三个预装 store 在调用模型前均以 `:installation/incompatible` 退出。逐项比较确认宿主构建、worker 标识均一致，配置差异仅是 `rg` 的绝对路径。固定为原路径后，三个原 store 均能打开，安装记录和事件不变。三份宿主错误的原始结果保留；C5 在独立目录重新准备相同基线和相同内容的预装检查器，进行三次补测，总并行任务数仍为 3。最终任务结果表采用这些补测结果，原目录的结果分布另行列出，不把零模型调用的启动错误记为模型任务失败。见[环境修正和基线核对](capability-glm-evidence/formal-03/environment-failures-01/supplement.json)及[补测启动记录](capability-glm-evidence/formal-03/environment-failures-01/launch.json)。

完整运行的源码与冻结 JAR/挂载依赖一致；不能声称整个执行环境逐字节不变。C1—C3 和 C5 补测使用原打包路径下的 `rg`，重跑的 C4 和 C6 使用 `/usr/bin/rg`；两者报告版本均为 15.2.0，但二进制摘要不同。这项启动环境差异及摘要已单独保存，见[工具路径记录](capability-glm-evidence/formal-03/environment-failures-01/rg-identity.json)。

下表衡量恢复后完成结果的功能门槛。原始 cohort 的三份启动错误和三次外部中断仍是本轮记录的一部分，按测试方案不能把该汇总称为一次首次连续完成的完整 cohort 验收通过。审计分别记录完成结果与原始 cohort 的基础设施缺口，并将严格整批验收标记为未通过。

GLM 的输出 token 上限由服务自行决定，客户端没有设置 `max_tokens`。运行配置和实际每个 turn 的四项 `nil` 限制均通过审计；所有真实请求的模型 ID 均与冻结配置核对。模型自主生成的补丁保存在各次工作区和归档中，没有把成功候选预置到后续测试。

第一批准备目录在正式调用模型前作废，原因是发现 HTTP 测试夹具未向线程池传递 `clojure.test` 动态绑定：故意失败的断言被打印，但计数为零。修正后同一验证的失败计数为一，相关 25 项测试的有效断言由 122 增为 132，全部通过。旧准备目录保留且确认实际模型请求为零；新基线重新执行全部正反例预检。

首次专项测试还遇到一次跨构建恢复拒绝：HTTP/1.1 源码修正在该测试持有旧 store 时发生，新 JVM 正确拒绝了不同宿主构建。原始失败日志保留，随后使用稳定的生产源码执行全量回归。Core 全量为 43 tests / 198 assertions，修正后的 Harness 全量为 98 tests / 957 assertions，均为零失败、零错误，合计 **141 项测试、1,155 条断言**。Harness 全量在独立副本执行；正式批次准备时已验证冻结源码与该副本的 97 个源码、资源及测试文件完全一致。详见[验证清单](capability-glm-evidence/formal-03/validation/validation-final.json)、[完整 Harness 日志](capability-glm-evidence/formal-03/validation/regression-harness-final.log)和[源码一致性检查](capability-glm-evidence/formal-03/validation/source-and-archive-03.log)。

## 结果、用量与审计

| 用例 | 内容 | 重复 1 | 重复 2 | 重复 3 | 通过数 |
| --- | --- | --- | --- | --- | ---: |
| C1 | CLI 帮助、参数诊断、旧命令回归 | [通过](capability-glm-evidence/formal-03/cli-help/1/summary.edn) | [通过](capability-glm-evidence/formal-03/cli-help/2/summary.edn) | [通过](capability-glm-evidence/formal-03/cli-help/3/summary.edn) | 3/3 |
| C2 | 命令记录查询与 session 过滤 | [通过](capability-glm-evidence/formal-03/command-query/1/summary.edn) | [通过](capability-glm-evidence/formal-03/command-query/2/summary.edn) | [通过](capability-glm-evidence/formal-03/command-query/3/summary.edn) | 3/3 |
| C3 | 多模块配置合并修复 | [通过](capability-glm-evidence/formal-03/config-overlay/1/summary.edn) | [通过](capability-glm-evidence/formal-03/config-overlay/2/summary.edn) | [通过](capability-glm-evidence/formal-03/config-overlay/3/summary.edn) | 3/3 |
| C4 | 长日志诊断与修复 | [通过](capability-glm-evidence/formal-03/long-log-repair/1/summary.edn) | [通过](capability-glm-evidence/formal-03/long-log-repair/2/summary.edn) | [通过](capability-glm-evidence/formal-03/long-log-repair/3/summary.edn) | 3/3 |
| C5 | 生成、安装、调用与跨 JVM 复用检查器 | [通过](capability-glm-evidence/formal-03/checker-lifecycle/1/summary.edn) | [通过](capability-glm-evidence/formal-03/checker-lifecycle/2/summary.edn) | [通过](capability-glm-evidence/formal-03/checker-lifecycle/3/summary.edn) | 3/3 |
| C6 | 新 JVM 中继续开发 status 过滤 | [通过](capability-glm-evidence/formal-03/continued-development/1/summary.edn) | [通过](capability-glm-evidence/formal-03/continued-development/2/summary.edn) | [通过](capability-glm-evidence/formal-03/continued-development/3/summary.edn) | 3/3 |

保留的原执行目录结果：通过 15 份、宿主错误 3 份；上述 C5 三份结果来自独立补测目录，原来的三份启动错误均为零模型调用。

表中任务结果实际请求共 **508** 次，508 次有用量记录，0 次用量未知。已知输入 23,365,406 tokens，输出 718,632 tokens，合计 24,084,038 tokens。推理 token 与缓存命中 token 未提供的部分保持未知，不用零代替。

| 运行 | 请求 | 已知输入 tokens | 已知输出 tokens | 总 tokens | 记录耗时（秒） |
| --- | ---: | ---: | ---: | ---: | ---: |
| C1-1 | 32 | 1,938,458 | 63,479 | 2,001,937 | 7074.2 |
| C1-2 | 37 | 1,562,650 | 48,670 | 1,611,320 | 6966.9 |
| C1-3 | 29 | 1,556,860 | 68,582 | 1,625,442 | 6747.2 |
| C2-1 | 39 | 1,626,029 | 25,255 | 1,651,284 | 3396.0 |
| C2-2 | 31 | 1,379,810 | 32,051 | 1,411,861 | 3120.9 |
| C2-3 | 30 | 1,165,234 | 22,440 | 1,187,674 | 2920.2 |
| C3-1 | 23 | 490,073 | 21,919 | 511,992 | 2688.2 |
| C3-2 | 15 | 309,369 | 23,908 | 333,277 | 2468.4 |
| C3-3 | 14 | 193,445 | 15,496 | 208,941 | 2444.6 |
| C4-1 | 15 | 217,793 | 8,170 | 225,963 | 1039.8 |
| C4-2 | 14 | 222,192 | 9,938 | 232,130 | 1161.7 |
| C4-3 | 15 | 273,474 | 10,175 | 283,649 | 1115.7 |
| C5-1 | 20 | 672,124 | 34,436 | 706,560 | 6221.2 |
| C5-2 | 21 | 1,443,026 | 80,123 | 1,523,149 | 5544.0 |
| C5-3 | 31 | 1,517,354 | 50,408 | 1,567,762 | 2545.9 |
| C6-1 | 61 | 3,992,295 | 79,726 | 4,072,021 | 13047.8 |
| C6-2 | 44 | 2,665,364 | 68,144 | 2,733,508 | 8383.6 |
| C6-3 | 37 | 2,139,856 | 55,712 | 2,195,568 | 6281.1 |

单阶段任务中，有 4 份通过结果用了超过旧配置的 30 次请求上限。取消上限使这些实际运行得以继续完成，但不能据此推断旧模型在取消预算后会得到相同结果。两阶段任务不以合计请求数判断是否超过单个任务的旧上限。

耗时包含本地服务排队、工具执行和独立验收，不是模型单独的生成速度。运行中读取的服务端指标显示过 1 个请求执行、2 个请求等待；这些服务累计指标不计入本批次的使用量。

冻结源码摘要：`08e16068afcf82708a50a8f8e984de0e46d320d08ff8f9b022612b792f02f162`；协议文件摘要：`3824d990c9062b0026f0c95c4db208103307055532f488999321c9804722b749`。基线包含未提交的源码与测试，完整快照随证据保存。

[审计结果](capability-glm-evidence/formal-03/audit.edn)检查了源码与冻结 JAR/挂载依赖未变、18 个唯一任务结果及其原始执行目录、实际请求的服务地址和模型 ID、缺省输出 token 参数、所有任务及续接的无预算设置、SQLite 完整性、事件导出一致、纯 replay、命令全部结算、用量重算一致，以及最终工作区摘要。

归档包含[冻结协议](capability-glm-evidence/formal-03/protocol.edn)、[运行配置](capability-glm-evidence/formal-03/run-profile.edn)、[逐次结果](capability-glm-evidence/formal-03/observations.edn)、各次补丁和[文件摘要清单](capability-glm-evidence/formal-03/artifacts.edn)。原始事件、数据库、命令输出和完整工作区保留在 `harness/target/capability-glm/formal-03/`；C5 补测在 `harness/target/capability-glm/formal-03-lifecycle-supplement-02/`，原有三份环境错误结果仍保留在原目录。

在已完成的功能证据中，C1 的三次运行均通过 15 项独立检查，C2 均通过 24 项，C3 均通过 8 项。C1 有两次运行出现修改后的测试失败，并由模型继续修复后通过；这与 C3 修复原先就存在的缺陷分别记录。

C4 的三次完成结果均通过 9 项检查，均实际使用 `exec_output` 找回长日志中的诊断，再完成修复和回归。其日志大小、原始失败、诊断进入后续模型请求及最终修复都有事件证据，不能仅以模型最后回复作为通过依据。

C5 三次均通过第一阶段 11 项、第二阶段 12 项独立检查。模型自行生成 EDN 检查器，经宿主验证、安装后修改配置并实际调用；原有命名空间检查器仍可使用。新 JVM 中复用已安装包，没有重新生成包。三次运行均曾提交过期的安装版本号，并在收到拒绝后自行修正；第二、三次还在原型自测失败后继续修改并通过。这些中间失败均保留在原始事件中。

C6 三次均通过第一阶段 24 项、第二阶段 40 项独立检查。运行器在两阶段之间更新项目规则；模型在新 JVM 中读取新规则、增加 status 测试，并保留既有命令查询行为。第二阶段完整回归分别为 108 tests / 534 assertions、111 / 578、115 / 555，均为零失败、零错误。

本地服务的长响应和排队对耗时影响明显：C6-1 第二阶段的一次响应输出 35,525 tokens，记录耗时 1,558 秒；同期 C6-2 的另一条响应输出 480 tokens，记录耗时也达 1,543 秒。期间服务指标为一个请求执行、两个排队。两条响应的 token 数、耗时和原始事件摘要保存在[时长观测记录](capability-glm-evidence/formal-03/validation/latency-observations.json)；这些是端到端响应时长，输出 token 也未单独区分推理部分。

本轮 C6-1 的直接 CLI 探测曾跨命令复用 `/tmp` 中的配置，实际得到配置不可读错误；临时探测的外层 shell 仍返回 0。模型随后完成了有效回归和独立验收。宿主确实为每次 `exec` 创建新的 `/tmp`，但工具说明此前没有明确公布这一点。

全部任务及正式审计结束后，补充了 `exec` 的说明：临时文件不跨调用保留，创建与使用 `/tmp` 测试数据应放在同一次调用中；工作区文件会保留。该修改只涉及一处工具说明，独立副本的 Harness 全量再次通过 **98 tests / 957 assertions**，零失败、零错误，lint 零错误、零警告。应用后已核对当前 97 个源码、资源及测试文件与该副本一致；其余 96 个文件及 Core 源码与正式基线相同。后续源码摘要为 `d0809ddbd2d70afce97e25d0cb66893a8963c4c18d9a0eef75c596b9357b3d08`。上表真实模型结果来自补充说明之前的冻结基线。见[后续补丁](capability-glm-evidence/exec-temp-lifetime-followup/exec-temp-lifetime.patch)、[回归记录](capability-glm-evidence/exec-temp-lifetime-followup/validation.json)、[完整测试日志](capability-glm-evidence/exec-temp-lifetime-followup/regression-harness.log)和[应用后源码核对](capability-glm-evidence/exec-temp-lifetime-followup/application-validation.json)。

本轮同时改变了模型、预算和通用开发指令，并澄清了公开合同。因此，与旧 DeepSeek 批次的差异属于整个配置组合的结果，不能单独归因于模型或某一项修改。通用任意纯工具包的 P4.4 工作仍需单独实现与验收。

当前环境未提供 `consult-expert` skill 或同名工具，本轮没有外部专家复核。
