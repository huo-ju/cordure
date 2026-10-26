# 上下文摘要与流式交互验证

日期：2026-10-26（UTC）。本阶段接在 P4.4 通用纯工具之后，按
[阶段计划](context-and-streaming-plan.zh.md)实现上下文摘要、Chat Completions SSE、
提交后事件回调和 CLI 实时输出。Web 保留为后续插件；Cordure 内核未改。

## 实现与边界

显式配置 `:context {}` 后，普通可信 seed 插件选择完整历史消息组，并通过既有模型
adapter 请求摘要。原始历史不删除，当前任务原文和最近工具调用/结果保持完整。
摘要及其覆盖范围随模型事实保存；新 JVM 直接复用，未完成请求仍走既有 attempt 协议。
触发阈值按 UTF-8 字节计算，是压缩触发条件，不是输入 token 上限；无法移除的当前
任务或最近工具结果可能超过该阈值。可移除内容不大于摘要上限时不再反复请求摘要。

provider 的 `:stream true` 启用 SSE。文本和分段工具参数随流汇集，只有完整响应通过
验证后才执行工具；截断、缺失 `[DONE]`、损坏数据、取消和超限均不能执行半成品调用。
线缆数据默认限 64 MiB，汇集文本默认限 8 MiB，最终 usage 继续保存。
观察者接收提交后的事实和带 request-id 的临时增量；观察回调异常不改变已提交结果。
CLI 向 stderr 写实时文本和进度，stdout 保留最终 EDN 合同。配置示例见
[README](../README.md#长会话上下文与流式输出)。

## 全部真实模型尝试

两次尝试均使用本地 `GLM-5.3-Flash-EXL3`，没有请求数、候选数、模型时长、任务时长
或输出 token 预算。上下文参数固定为 `trigger-bytes=4096`、`recent-bytes=512`、
`summary-bytes=1024`；每次从全新 store 开始，原结果不覆盖。

任务先提供约 9 KB 的历史及精确标记 `CERULEAN-417`，再要求调用实际 `runtime_inspect`
并回忆该标记。第二阶段另起 JVM，先恢复已完成会话，确认没有新请求或事件且摘要不变，
然后提交新任务再次回忆标记。

| 尝试 | 生成/工具阶段 | 新 JVM 复用 | 模型请求 | 已观测输入/输出 tokens | 临时增量 |
|---|---|---|---:|---:|---:|
| [glm-01](context-stream-evidence/glm-01/build.edn) | 失败：无效的第二次摘要 | 未运行 | 4 | 4,882 / 730；缺 1 次响应用量 | 348 |
| [glm-02](context-stream-evidence/glm-02/build.edn) | 通过：一次摘要、实际工具调用、正确标记 | [通过](context-stream-evidence/glm-02/reuse.edn) | 4 + 2 | 9,099 / 1,457；6 次齐全 | 120 + 229 |

首轮在大工具结果之后错误地尝试压缩很小的旧前缀；第二份摘要为 1,084 UTF-8 字节，
超过未改变的 1,024 字节上限，任务明确失败。第一份有效摘要和全部原事件仍保存。
当时被拒绝响应的 usage 未落库，因此该行用量只是下界，不记为完整总量。

据此新增回归，修复前出现 3 个失败断言；修复后要求可移除内容大于摘要上限才发起
新摘要，同时提示模型以硬上限的一半为目标。模型仍必须满足原硬上限，未放宽验收。
被拒绝的正规模型响应现在连同 metadata 保留为 `:rejected-response`，并记录实际字节数。
相关上下文、SSE 和跨 JVM 集成验证共 14 tests / 94 assertions 通过后，才启动第二轮。

第二轮的首次任务和新 JVM 任务分别返回准确标记。恢复完成会话本身没有模型调用；
随后新任务按正常策略再次摘要并继续。6 次模型响应均成功，provider elapsed-ms
合计 140,479，usage 合计 10,556 tokens。这个时长是请求耗时之和，不是吞吐基准。
[审计](context-stream-evidence/glm-02/audit.edn)还确认旧事件前缀不变，23 个持久事实
全部恰好通知一次，349 个增量仅作为临时观察事件。

## 离线验证与归档

覆盖摘要选择、消息配对、当前任务原文、摘要失败和预算；覆盖新 JVM 在摘要已提交、
后续模型请求未执行时恢复并复用准备好的输入；覆盖 UTF-8 分片、多行 SSE、交错工具
参数、最终 usage、截断工具流、损坏/过大/取消流，以及观察回调抛错后的持久事实。

修正后的完整 Harness 回归通过 **122 tests / 1,222 assertions，0 failures / 0 errors**。
命令为 `clojure -M:test:integration -m cognitect.test-runner -d test -d integration`，
包含全部既有包管理、跨 JVM 崩溃恢复、多工具、通用工具和新增上下文/SSE 用例。
`clj-kondo --lint src test dev/ca integration resources` 为 0 errors / 0 warnings。
初版全量回归在真实测试发现问题后主动停止，不计为通过。Cordure 源码未变，本次
已完成的回归为 43 tests / 198 assertions；两项目合计 **165 tests / 1,420 assertions**。

两个尝试分别保留协议、runner、事件、观察增量、结果、store 记录、源码和 SHA-256
清单。首轮 host 为 `host-cb62362c916619cb0be0cedcdf94ab9ded9f9c3605df4dbc460ed61285e1fe9c`；
修复版为 `host-ea45a89dcb90193ff86e77cdc99795b4a2fcf3deabbbe9abac47eb81c7a96f1c`。
两份快照各含 39 个生产源码/资源文件；修复版与实际运行源码逐字节一致。
原始失败记录保持原样，修复版的全部 6 次模型请求均有 usage。

这是一次保留失败的功能闭环验证，不是多次重复的稳定性评估，也不属于早先的 18 项
Coding cohort。摘要仍可能丢失语义或超过硬上限；无效摘要会使当前任务失败并留下证据。
本阶段未增加会话分支、运行中追加指令、多宿主服务或 Web UI。

复现入口（需要预配置本地 provider 和既有 worker 运行环境）：

```shell
# harness/，使用新目录以保留既有尝试
clojure -M:live -m ca.jhuo.harness.context-stream-live build target/context-stream-new config/local-glm.edn
# 独立新 JVM
clojure -M:live -m ca.jhuo.harness.context-stream-live reuse target/context-stream-new
```
