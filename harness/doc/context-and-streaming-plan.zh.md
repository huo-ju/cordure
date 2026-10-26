# 上下文管理与流式交互

日期：2026-10-26。接在 P4.4 通用纯工具之后；Web 按用户要求留作后续插件。

实现与两次真实模型尝试见[验证记录](context-and-streaming-results.zh.md)。首轮发现并
保留摘要触发问题，修复后完成工具调用和新 JVM 复用；全量回归结论以该记录为准。

## 本阶段交付

1. 长会话自动摘要：纯函数选择完整消息组，由现有模型 adapter 生成摘要，结果按普通
   model request/result 事实持久记录。保留原始事件、当前任务原文和最近消息；摘要不删除
   历史，不截断工具调用与结果配对。重启直接复用已记录摘要，中断请求沿用现有 attempt 协议。
2. Chat Completions SSE：增量显示文本、汇集分段工具参数，只有完整响应通过验证后才执行
   工具。保留最终 usage；取消、超时、大小上限和不完整流继续产生明确失败。
3. 宿主事件回调与 CLI 输出：向调用者提供提交后的事实和带 request-id 的临时模型增量。
   CLI 可实时显示进度，最终结果仍保持现有 EDN 合同。未来 Web 插件复用会话、事件和执行接口。

不改 Cordure 内核。上下文策略由普通可信 seed 插件的纯 hook 提供；网络和观察回调位于
边缘。模型生成的 pure-tool 不因此获得宿主回调权限。会话分支、运行中追加指令、多宿主
服务与 Web 界面另行推进。

## 合同与验证

上下文限额按 UTF-8 字节计算，避免把字符数冒充 token 数。默认保留全部历史；显式
`:context {}` 启用自动摘要，可配置触发阈值、保留的近期内容和摘要大小。模型摘要请求计入
原任务请求预算；不能完成摘要时不假装压缩成功。真实请求记录实际使用的摘要和消息范围。

流式响应配置通过 provider 的 `:stream true` 启用。增量是临时显示事件，正式结果仍只
落库一次；中断后的增量不能作为完成结果或可执行工具参数。每次重试有不同 request-id，
调用者据此替换尚未完成的显示。回调异常不回滚已经提交的事实或重复执行工具。

覆盖长历史、配对边界、连续摘要、摘要失败、预算、取消与新 JVM 恢复；覆盖 UTF-8 分片、
多行 SSE、交错工具参数、usage 空 choices、缺少结束标记、过大/损坏/取消流，以及提交后
回调异常。跑 Harness 和 Cordure 回归，并用已配置 GLM 做端到端验证。

协议依据：[Chat Completions 流式事件](https://developers.openai.com/api/reference/resources/chat/subresources/completions/streaming-events)
定义 delta、工具调用 index 和最终 usage；[请求合同](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create)
定义 stream、include_usage 与 `[DONE]`。本地 GLM 的 reasoning 字段继续作为兼容扩展保留。
