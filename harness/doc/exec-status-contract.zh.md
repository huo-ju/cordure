# `exec` 状态合同修正

2026-10-27，真实 GLM 插件编写运行暴露了一个宿主合同问题：`exec` 实际正常结束时返回
`status="exited"`，但公布的输出 schema 只约束为字符串。作者示例因此可以写成
`"completed"` 或 `"ok"` 并通过验证。依赖错误状态的插件安装后才会在真实执行中失败。

修正将状态约束为实际可能返回的七个值：`exited`、`timeout`、`cancelled`、`output-limit`、
`capture-error`、`interrupted` 和 `unknown`。工具说明同时明确正常结束及退出码的含义。
进程执行、取消、输出保留和恢复行为没有变化；未知结果仍不会自动重跑。

## 回归与真实候选复验

新增回归先在旧合同下复现错误：无效的 `completed` 示例被接受，相关 3 条断言失败。
修正后，同一测试的 11 条断言通过：无效示例在任何效果执行之前被拒绝，安装版本保持零；
有效的 `exited` 示例通过验证和安装，实际命令生成标记文件并返回退出码 0。

三份真实模型候选的源码和 manifest 均按原字节复制到新 store 复验，没有修改候选。

| 原始运行 | 作者示例的 `exec.status` | 新合同下的验证 | 真实效果次数 | 安装版本 |
|---|---|---|---:|---:|
| platform-authoring/glm-01 | `completed` | 拒绝，状态枚举不符 | 0 | 0 |
| platform-authoring/glm-03 | `completed` | 拒绝，状态枚举不符 | 0 | 0 |
| platform-authoring/glm-02 | `ok` | 拒绝，状态枚举不符 | 0 | 0 |

glm-02 的原任务、跨 JVM 复用和五个独立输入此前全部通过。其实现检查退出码和完整输出，
没有要求状态必须为 `ok`，因此真实执行成功与作者示例不合合同可以同时成立。
新合同会拒绝这类无效示例；这不改变旧运行已经记录的实际结果。

复验过程保留了两次未通过的记录：首次脚本使用相对目录，隔离进程无法找到启动文件；
第二次修正目录后，脚本错误地预期 glm-02 应被接受。检查其原始 manifest 确认了 `ok`
问题，第三次脚本先独立断言各候选的原始状态，再验证三份候选全部被拒绝。第三次复验
通过 3/3，源码、manifest 的哈希与原文件一致。

完整记录见 [复验档案](exec-status-evidence/replays/verified-status-expectations/summary.json)。
相邻的 `initial-relative-path` 与 `absolute-path-initial-expectation` 目录保留前两次结果、
脚本和调用信息，不能计为通过。

## 验证范围

完整回归覆盖全部 43 个 Harness 测试命名空间，181 个测试、2,156 条断言全部通过；
命令、输出、退出码和 140 份源码文件的哈希在
[回归档案](exec-status-evidence/checks/summary.json) 中记录。Cordure 核心未改动，
其源码和测试文件逐一匹配此前通过的 43 个测试、198 条断言。合计 224 个测试、
2,354 条断言；Lint 为零错误、零警告。

这些检查证明错误示例会提前被拒绝，并保留有效示例的真实执行路径。作者示例仍只是
作者提供的检查，不能替代任务的独立验收。

## 补丁后的真实 GLM 验收

新 store 验收于 2026-10-27 22:10 UTC 完成封存。原任务、会话追加、steer、fork、
新 JVM 复用和五项独立输入全部通过；复用前后均为同一组 3 个包，没有重新生成或安装。
共 39 次模型请求，其中 11 次上下文摘要，已知用量 439,233 tokens，全部请求均有用量
记录。见[验收摘要](exec-status-live-evidence/glm-01/acceptance-summary.edn)与
[归档核验](exec-status-live-evidence/glm-01/verification.edn)。

模型保存了三份候选。首份在验证时因 write 缺少 `expected_version` 被拒绝；第二份作者
验证通过 6/6，但实际读取请求 50,000 行，遇到工作区窗口限制。模型将读取窗口修为
200 行并保留分页后，第三份作者验证通过 6/6，随后完成实际任务和独立检查 5/5。
本轮冻结宿主包含 exec 状态修正，窗口上限遗漏在本轮中暴露；后续窗口补丁及其新运行
单独记录在[窗口合同报告](window-limit-contract.zh.md)，没有改写本轮源码或候选。

构建进程在执行终端重启后继续完成。恢复审计确认 148 条持久事件与观测一致，原构建
退出码记为未知；后续子进程恢复原 rg 路径，配置、宿主源码和 worker 身份全部匹配。
控制台输出的可能缺口、恢复过程与各阶段实际退出码保留在
[阶段记录](exec-status-live-evidence/glm-01/stage-exit-codes.json)中。247 份文件已按
[逐文件清单](exec-status-live-evidence/glm-01/archive-manifest.json)封存，SQLite 完整性
检查与命令结算检查均通过。
