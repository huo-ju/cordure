# DeepSeek Harness 与 Cordure 种子能力对比

- 日期：2026-10-23。
- 本地比较基线：workspace `13e1692`，Cordure v0.4 和 Harness P1。
- 上游基线：[`22ddee3792402c3e70ec5f86a63c3e3e895a2f60`](https://github.com/deepseek-ai/deepseek-harness/tree/22ddee3792402c3e70ec5f86a63c3e3e895a2f60)。
- 后续实施：[Harness P2 计划](self-improving-harness-development-plan-p2.zh.md)。本文保留比较时的状态，实施状态以 P2 及其验收记录为准。

现有 Cordure 内核已经具备支撑种子能力的组合基础。主要工作在 Harness：把查询能力、编写插件、验证、安装、继续任务和重启复用接成完整流程。P2 已规划其中大部分工作；本次批准实施 P2.0—P2.4，P2.5—P2.6 的真实模型自生成验收另行记录。UI 等产品能力以后通过插件补充。

## 1. 有意选择的函数式设计

判断依据是[历史简化评审](../../cordure/doc/experimental-kernel-simplification-review.zh.md)、[v0.4 计划](../../cordure/doc/functional-kernel-development-plan-v0.4.zh.md)和[教程中的语义对照](../../cordure/doc/cordure-functional-kernel-tutorial.zh.md#10-与-cordis-的可观察语义对照)。早期平台中的 Journal、Fiber、Lease 和通用生命周期机制已明确删除，不能因上游存在相似机制而恢复。

| 上游机制 | 本项目对应方式 | 种子阶段判断 |
|---|---|---|
| Context、动态 service registry、依赖生命周期 | Program 声明依赖，编译成固定 binding，由 Generation 求值 | 已有组合基础，无需移植 Context/Fiber |
| 注册效果撤销、disposer | 删除 owner 后从剩余 Contributions 全量 Refold | 声明式内部数据无需逆操作 |
| HMR、配置协调 | 完整准备 bundle 后发布，旧 turn 持有旧 bundle | 已有版本切换基础 |
| 事件监听链、middleware | 显式数据和普通函数组合；已有模型请求改写链 | 按实际执行点补纯函数合同，无需通用事件总线 |
| deep-freeze 和请求快照 | Clojure 不可变请求值、显式捕获 bundle | 保留版本一致性目标，无需复制冻结实现 |

这些合同不声称与 Cordis 的中间运行轨迹、卸载顺序或资源生命周期等价。进程取消、释放、文件写入和网络请求仍由具体边缘 adapter 负责；GC 不等于 worker 释放，Refold 不撤销外部效果。

## 2. 最新上游插件创建流程的变化

旧 P2 引用 `d347e703908d0406b7a7ef80e3a0e594d86b2215` 的动态定义流程。当前 [`tool-cordis`](https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/extensions/tool-cordis/README.md) 只向模型提供 `cordis_inspect_list` 和 `cordis_inspect_query`，用于查询接口、工具 schema 和配置声明。

当前 Creator 的[插件编写流程](https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/preset/agent-preset/skills/cordis-plugin-development/SKILL.md)是查询接口、在普通工作区文件中编写 bundle、检查语法和 manifest，再通过 [Plugin Manager](https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/boot/plugin-manager/README.md) 安装并检查实际生效情况。安装声明跨会话和进程重启保留。

上游 host runner 仍有进程内动态定义 API，但模型工具已不提供创建入口；它不能作为持久插件生产流程的基线。P2 据此分离只读运行时查询和持久包管理，保留本项目不可变 package、完整 bundle 发布和 turn 级固定的方案，不复制 npm、YAML、配置 HMR 或上游工具名称。

## 3. 当前缺少的基础能力

| 基础能力 | P1 状态 | 种子最小补充 |
|---|---|---|
| 真实模型与多步循环 | 有 adapter 接口和纯状态机；每 turn 最多一次工具调用 | 一个真实 provider，连续模型／工具步骤、批次串行调用、错误、取消和任务预算；P2.1 |
| 工具调用合同 | 有描述和 adapter 引用检查 | 输入／输出 schema、统一结果与错误、调用关联 ID、超时和输出限制；P2.0／P2.1 |
| 查询与插件编写资料 | Catalog、Generation、Root 可检查，尚无模型管理工具 | 查询依赖、版本、工具合同和准许扩展类型；最小模板、示例、编写约束和诊断；P2.4，前置冻结接口 |
| 插件包与加载路径 | fragment 含函数，无持久 package loader | manifest、源码、摘要和运行时标识经可信 resolver 转成 fragment，重启后重建函数；P2.2／P2.3 |
| 执行和验证环境 | 无候选 worker 和独立 evaluator | 受控保存、加载与执行候选，正确性及回归验证，有限诊断反馈；P2.3 |
| 模型可用的安装与升级 | 已有 Catalog 操作、prepare 后发布 | 管理工具、评估绑定、发布冲突处理、回退、激活后 continuation；P2.4 |
| 持久化与事实恢复 | 内存 replay，Catalog／bundle 含函数 | 保存包、安装声明、会话事实和执行结果；重建 bundle，独立投影事实；P2.2 |

对应上游参考：[模型调用合同](https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/llm/llm/README.md)、[Agent loop](https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/core/agent-loop/README.md)、[工具协议](https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/core/tools/README.md)、[整体架构](https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/docs/architecture.md)。独立 evaluator 是本项目为验收目标选择的方案；上游安装成功不证明插件正确，也不证明自动持续改进。

`compile-program` 编译组件关系，不编译生成的 Clojure 源码。源码到可执行实现、精确版本加载以及进程重启复用属于 package／worker 边界。P1 replay 虽然不调用 adapter，仍会经过 `advance` 和 hooks；P2 持久恢复必须只投影已记录事实，不重新运行最新插件的决策逻辑。

## 4. 一切都是插件的种子边界

文件访问和进程执行能力需要由宿主执行环境提供。Agent 可以生成使用这些能力的工具，但不能通过纯函数创造尚未提供的外部权限。首版只需 artifact 保存／读取、允许的源码快照和受控 Clojure worker；这些是可信种子插件或 adapter，不进入 Cordure core。

插件编写合同应描述 Program 的依赖和提供能力，以及 prompt／tool／hook contribution。四个固定 target 不限制 Program component 的用途；新服务可先用既有依赖图表达。固定 `:harness/agent` 是组合后的入口合同，不要求 Agent 逻辑由 host owner 提供。默认 Agent、模型和管理工具可通过种子插件组合。

P2 生成插件仍仅限纯检查工具。loader、worker、evaluator、发布器和恢复入口属于本阶段固定可信实现，不允许候选自我替换。P2 后增加第二类插件，例如声明式提示词或纯上下文选择，用“新增包和配置即可接入，无需修改内核”验证更广泛的插件组合能力。

## 5. 已确认的推进顺序

1. P2.0 冻结 package、工具、预算、fixture 和隔离前提；把接口查询及模板提前明确。
2. P2.1—P2.2 完成一个 provider、多步执行、事实投影、持久 package 和安装声明。
3. P2.3—P2.4 使用 scripted model 和预先编写的候选，验证执行、拒绝坏包、安装、续做、回退和重启恢复。
4. P2.5—P2.6 再验证真实模型无人编辑候选的生成、升级及三组完整闭环；不以 scripted model 结果代替。
5. UI、多 provider、MCP／PTC、子 Agent、调度和完整上下文压缩留给后续插件。外部写工具出现时再定义其 unknown outcome、幂等或补偿合同。

当前环境未找到 `consult-expert`，未取得外部专家复核。隔离、发布和恢复的实施证据记录在 P2 验收文档中，不把文档评审当作执行边界已经验证。
