# 平台重构实施记录

日期：2026-11-28。起点：80cb5d0，依据[近期代码重构评审](recent-changes-refactoring-review.zh.md)。
本轮完成报告中第 1—5 步的主要范围，以及第 6 步中前后台命令的启动规格共享。
最终运行时代码基线为 3aaac86；Cordure 内核源码没有修改。

## 实施结果

| 范围 | 结果 |
|---|---|
| jobs 入队 | 删除没有消费者的完成 promise，共用容量检查和调度；新提交失败与恢复失败的回滚仍各自处理 |
| 工具合同 | exec 状态、输出窗口默认值和上限由所属模块提供；coding 的纯函数从运行配置生成生效合同 |
| 任务预算 | operations 与 subagents 共用预算键和校验；可信本地会话入口保留原有范围 |
| 会话边界 | fork 与 import 共用关闭 turn 的对话快照，保留各自来源信息和错误边界；replay 增加直接接收 events 的入口 |
| 事件读取 | store/events-since 按 session_id 与 seq 游标查询全部新增事件，执行循环与结算通知使用该查询 |
| 作者视图 | inspection 负责 authoring/runtime/workspace 查询；manager 继续集中负责发布事务和 continuation |
| 宿主启动 | bootstrap 负责构建身份、配置及资源获取；app 保留会话 API、执行顺序和关闭责任 |
| MCP | 主模块负责配置、握手及工具目录；stdio 与 HTTP 分别管理连接，共用消息校验、凭据处理和请求期限 |
| 会话调度 | CLI 与 RPC 共用 session-scheduler 的执行、取消、容量释放、待执行唤醒及关闭等待；RPC 收据仍在 operations，CLI 保留命令解析和输出 |
| 命令启动 | command-tools/launch-spec 共用 systemd 资源限制、sandbox argv、输出捕获和停止回调；前台锁与截止时间、后台时限与收据各自保留 |
| 当前说明 | 修正不支持子 Agent 与对话迁移的过时说明，标明历史测试数字的所属阶段，补充 CLI 关闭行为 |

执行循环不对新增事件套用面向 UI 的分页上限。新增存储测试包含 1,027 个事件，
检查游标后的完整性、顺序、会话隔离、事务回滚及增量重放与完整重放的一致性。
本轮未做性能基准；能够确认的是减少了执行循环中重复读取、解码旧事件的工作。

调度器只处理宿主会话。RPC 保留操作 ID 幂等、远端选项限制、容量拒绝及持久收据；
CLI 的显式恢复可以等待当前执行结束，并继续接受可信本地 options。
后台 jobs、服务和模型请求仍按各自生命周期处理。

## 修复的 CLI 取消竞争

原实现允许以下顺序：当前任务取消后尚未结算，用户输入 /resume，随后再次取消、
输入 /quit 或遇到 EOF。旧 executor 队列仍会执行先前的 resume，重新解除暂停并
消费下一项输入。

新增测试通过阻塞 turn/end 回调精确固定这个窗口，在改动前复现三种关闭或取消路径：
在 e5e9293 的生产源码上，27 条断言中 9 条失败，均表现为下一项输入被执行、
暂停消失、队列被消费。
共享调度器现在撤销未开始的调度请求，对已接纳执行传递独立取消信号，并在恢复与取消
竞争时重新保持持久暂停。已持久化输入继续保留；之后的显式恢复仍可继续处理。
另一个测试固定“当前执行仍在结算时请求恢复”的窗口，验证正常排队恢复没有丢失。

## 验证

最终源码上的结果：

| 检查 | 测试数 | 断言数 | 结果 |
|---|---:|---:|---|
| Harness 单元与集成测试，43 个命名空间 | 186 | 2,260 | 0 failure、0 error |
| Cordure 核心测试 | 43 | 198 | 0 failure、0 error |
| 合计，不重复累计定向测试 | 229 | 2,458 | 全部通过 |

clj-kondo 对 src、test、integration、dev/ca、resources 的检查为 0 error、0 warning。
两个 EDN source fixture 的 stdin lint 也为 0 error、0 warning，仅有已有冗余 ignore 的 info。

复现命令：

```sh
# harness/
clojure -M:test:integration -m cognitect.test-runner -d test -d integration
clj-kondo --lint src test dev/ca integration resources --cache false
clj-kondo --lint - --lang clj < test/fixtures/edn-required.source
clj-kondo --lint - --lang clj < test/fixtures/edn-types.source
# cordure/
clojure -T:build test
```

定向验证记录保存在本地 target/refactor-20261128/：

- jobs-tests.log：8 个测试、74 条断言通过。
- tool-contract-tests.log：15 个测试、221 条断言通过。
- incremental-events-tests.log：19 个测试、196 条断言通过。
- module-boundaries-tests.log：24 个测试、340 条断言通过。
- cli-close-regression-before.log：上述竞争的改动前复现。
- scheduling-command-tests.log：31 个测试、374 条断言通过。
- harness-full-tests.log、core-tests.log、lint.log：最终回归及静态检查。

所有验收使用新 store。本轮没有重新运行付费真实模型验收，历史模型通过记录仍只
对应其封存基线。本环境未找到 consult-expert skill 或工具，未取得外部专家复核。

## 构建身份与归档

源码拆分会改变 host-build-id，旧执行 store 仍需原构建恢复。构建指纹继续覆盖实际
生产源码与依赖，额外 test/dev classpath 不能替代源码身份。需要接续对话时，使用
现有离线导出和关闭边界导入；这不会迁移活跃命令、已安装包或旧候选的验证资格。

历史验收源码、故障证据和收据协议保持原有边界。Future 等待及 SSE 解析继续跟随
各自协议，后续可在有具体重复需求时进一步整理。

工作区从 14 个减至 1 个，本地分支从 16 个减至 main，清除 3 条失效记录。
保留归档标签和经读回校验的未提交文件、运行产物备份后，净释放约 1.28 GiB。
详情与恢复步骤见[工作区清理记录](workspace-cleanup-20261128.zh.md)。
