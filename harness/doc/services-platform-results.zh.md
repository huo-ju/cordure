# 服务平台组合验收

本阶段加入可信宿主服务插件、MCP 工具连接、持久后台命令和独立子 Agent，均位于 Harness。
Cordure 内核没有改动。配置、授权、生命周期和协议范围见
[服务与后台工作说明](services-and-background-work.zh.md)。

## 完整回归

最终回归覆盖 `test/` 和 `integration/` 的全部 43 个测试命名空间，每个恰好执行一次。
清单包含 140 份源码、测试、资源和依赖文件的 SHA-256，后续真实模型运行继续使用同一基线。
四组均以退出码 0 结束：Harness 180 个测试、2,145 条断言，零失败、零错误。
本阶段另行运行的 Core CI 通过 43 个测试、198 条断言，并完成架构检查、lint 与 JAR 构建；
Core 源码在后续修复中保持哈希一致。合计 223 个测试、2,343 条断言。
Harness 最终 lint 为零错误、零警告。命令、分组、源码哈希、失败记录与核验脚本见
[检查摘要](services-platform-evidence/checks/summary.json) 和
[档案索引](services-platform-evidence/checks/archive-manifest.json)。

测试使用独立 Python MCP 服务、真实 RPC JVM、实际受隔离的命令进程和脚本模型，覆盖：

- stdio 与 HTTP JSON/SSE、授权与完整 schema 校验、凭据遮盖、取消、断线和工具清单变化。
- 服务调用的持久收据、未知效果禁止重放、宿主强制退出后的进程清理。
- 后台任务的归属、容量、取消、日志分页、结算失败及同名任务在不同宿主间的隔离。
- 子 Agent 输入快照、独立 store、指定输出封存、禁止递归及显式恢复。

修复前的复现和失败输出保留。后台任务修复包括：离线日志读取沿用持久化的命令输出上限；
子回复和事件索引使用各自上限；上一 attempt 尚未退出调度登记时拒绝恢复，避免并发执行。
首次完整回归还发现构建身份测试的副本缺少依赖文件，修正 fixture 后加入依赖变化的断言。
修正 fixture 时出现过一次使用纯数据编码器写含 symbol 的 `deps.edn` 的测试错误，日志同样保留；
它不发生在产品执行路径中。最终完整回归重新运行全部四组。

## 真实模型流程

使用新的父 store 和工作区，要求真实 GLM 父 Agent 完成以下步骤：

1. 查询并启动配置好的 MCP 服务，调用 `echo`，输入为 17。
2. 以固定任务 ID 启动预授权的后台 `sha256sum input.txt` 命令。
3. 启动独立的真实 GLM 子 Agent，读取输入整数、计算行数与总和，并写出 `summary.txt`。
4. 等待两项后台任务，读取命令日志及子 Agent 封存的输出，再报告结果。

输入文件为 `7\n11\n23\n`。独立验收检查服务调用恰好一次、实际 checksum、子输出的
`rows=3` 和 `sum=41`、父会话读取 artifact 的记录、输入文件未变，以及父工作区没有子输出。
父会话不得直接调用 `write/edit/exec`。完成后在新 JVM 打开并关闭宿主，比较前后全部相关事实，
检查没有重新执行服务、命令或模型。脚本测试与真实模型的结果分别记录。

父子请求均不设请求数、候选数、任务时长或模型时长预算，实际请求体不得包含 `max_tokens`。
隔离、命令输出大小和服务连接等边界仍然生效。模型用量从父子各自的事件记录统计；
缺失的 provider usage 单独列出，不按零计。

## 真实模型结果

2026-10-27 的 `glm-01` 已完成。prepare、run、verify、export 均以退出码 0 结束，
独立验收的 16 项检查全部通过。父会话和两项后台任务均完成，任务各执行一个 attempt；
新 JVM 重开前后的服务请求、父子事件、任务状态与输出完全一致，没有追加执行。
父子 store 均无未结算命令。证据见
[验收结果](services-platform-evidence/glm-01/verification.json)、
[用量与结算](services-platform-evidence/glm-01/usage-and-records.json) 和
[档案索引](services-platform-evidence/glm-01/archive-manifest.json)。

| 模型会话 | 请求数 | Prompt tokens | Completion tokens | Total tokens |
|---|---:|---:|---:|---:|
| 父 Agent | 8 | 49,778 | 3,806 | 53,584 |
| 子 Agent | 5 | 15,452 | 671 | 16,123 |
| 合计 | 13 | 65,230 | 4,477 | 69,707 |

13 次响应均带 provider usage，没有未知用量。实际请求体均没有 `max_tokens`，父子的
四项模型预算均为 nil。父会话曾给固定 checksum profile 额外传入命令参数，宿主在接纳
任务前以 `job/arguments` 拒绝；父会话随后保留原任务 ID、去掉额外参数，成功启动一次。
这条拒绝及后续修正完整保留，不计为实际命令执行。

本次 MCP 对端是可复现的本地 Python 测试服务，父子模型均为真实 GLM。它证明上述固定
组合流程在本次配置中完成，不用于推断其他任务的模型成功率或所有第三方 MCP 服务的兼容性。
档案包含 183 个文件，保存请求、响应、事件、日志、源码快照、工作区结果和 SQLite 备份；
逐文件长度与 SHA-256 已独立复核，未归档 WAL/SHM 临时文件。
