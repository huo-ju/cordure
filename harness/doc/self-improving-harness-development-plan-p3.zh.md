# P3：多任务纯工具与真实仓库验证

P2 基线提交：`85131c1`。该提交固定了实现、真实模型配置、9 次尝试的完整证据和离线验证结果。凭据及运行数据库未进入提交。

实施结果与完整证据见[P3 验证记录](p3-implementation-status.zh.md)。

P3 保持 Cordure 的五个公开 API 和纯函数内核，继续使用普通 seed 插件、不可变 bundle、独立 worker、受信任评估、SQLite 事务发布和续接协议。UI 留待后续插件补充。

## 里程碑

| 阶段 | 工作与验收 | 当前状态 |
| --- | --- | --- |
| P3.0 | 提交 P2 基线 | 已完成 |
| P3.1 | seed 插件提供任务合同；包管理、worker 和评估调度不再固定某一检查任务 | 已实现，单元与真实 worker 验证通过 |
| P3.2 | EDN 配置检查器与命名空间检查器共存；独立升级、局部回退、新 JVM 复用 | 77 条集成断言及 P2 全部回归通过 |
| P3.3 | 真实模型在 Cordure 仓库完成自然语言任务，自行选择复用、创建或升级；记录调用、失败、耗时和 token | 五项真实任务通过；源码来源、usage 和 CLI 局部回退已核验 |

## 任务合同与边界

`seed.task/dependencies` 和 `seed.task/edn-config` 通过 `:harness/task-contracts` 提供纯数据描述符。描述符引用同一 bundle 的受信任 handler registry 中的 schema、用例、结果比较和升级见证函数。生成包只能提供 manifest 和实现源码，不能注册合同、评估函数或 host handler。

包 manifest 保留 `pure-checker` 和固定 `plugin/check` 入口，`tool-name` 选择受信任任务，能力集合必须满足该任务的必需能力及允许能力。相同 `plugin-id` 不能改成另一任务。评估绑定具体合同、suite、host/worker identity、候选安装与基线 revision。

worker 只处理通用 JSON 协议和由 host 合同提供的枚举转换路径，不含任务名、图算法或 EDN 检查语义。任务参数中的 `paths` 在 host 端转成不可变 `files`；后缀由受信任任务声明，workspace allowlist、路径及符号链接限制继续生效。

命名空间合同升级为 `namespace-dependencies-v2`，新增常见 `ns` 文档字符串和属性映射的语义及独立用例。原有边、可达性、最短路径、排序和拒绝不支持读入形式等要求保留。

EDN 合同 `edn-config-v1` 定义两种能力：`required-keys` 检查关键词路径存在，`value-types` 增加类型检查。必须准确区分缺失值与存在的 nil；只读取一个 EDN map；拒绝所有 tagged literal、第二个值、无效语法；结果按稳定顺序输出。输入和输出 schema、文字合同及小型公开例子对模型可见，隐藏用例的期望答案不会发给模型。

## 共存与局部发布

安装与升级只替换相同 `plugin-id` 的包，其他包及顺序保持不变。回退以 `plugin-id` 和历史 revision 确定目标包，将它重新评估后放入当前安装，产生新的单调 revision。多插件环境必须指定 `plugin-id`；单插件调用保留 P2 的省略写法。回退不撤销另一工具的后续升级。

任务要求可写成工具名到能力列表的 map，发布前检查候选安装中的完整能力集合。旧的平面能力列表仍表示对本次变更包的要求。旧 turn 与续接仍使用各自捕获的 bundle。

## 验证方法

先执行任务合同单元验证、真实 worker 和双工具生命周期集成验证，再跑 P2 的拒绝、竞争、旧 turn 固定、崩溃恢复等回归。双工具测试需要看到实际 worker 结果，不能只检查工具描述符。

真实模型使用独立新 store 和真实仓库只读 allowlist，不挂载离线候选 fixture，不强制模型先提交坏模板。固定配置后记录所有尝试，保留候选精确源码和来源核验；不得把模型 final 文本作为成功依据。用工具结果和独立预期确认任务，关闭进程后再复用两种已安装工具。

这项工作涉及合同、发布与隔离边界，符合需要额外审阅的情形。当前环境仍未提供 `consult-expert` skill 或工具，已检查但无法调用；不把内部测试表述为外部专家审阅。
