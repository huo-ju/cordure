# Draft 0.2 实现验收状态

> 本文保留为 v0.2 功能实现记录，不代表 v0.3 的语义 Gate 已通过。新的证据等级、
> 未验收项和限定性发布声明见 `implementation-status-v0.3.zh.md`。

本文件记录 `code-as-data-architecture-v0.2.zh.md` 的实现映射。架构第 31 节的
Phase 0–9 均已有可执行实现和 Gate 测试；第 34 节明确列出的开放问题仍保持为
开放设计问题，不把外部系统无法提供的语义伪装成内核保证。

| Phase | 实现入口 | Gate 证据 |
|---|---|---|
| 0 | `reference-paper-model/` | Provider 撤回顺序、旧绑定 Teardown、Effect 失败/转移清理、Provider 身份变化和无变化稳定性回归 |
| 1 | `program.clj`、`canonical.clj`、`root.clj`、`merkle.clj`、`fold.clj` | Catalog/核心 Symbol 确定解析、固定数据宏、Tagged Literal 规范化、可执行且内容校验的 SCI Function Artifact、磁盘 Root/Blob、GC、三种内置 Target 的中间缓存与 Delta 差分测试 |
| 2 | `kernel.clj`、`journal.clj`、`coordinator.clj` | fsync Batch、尾部截断、Checkpoint、Compaction、Schema Migration、幂等请求、索引重建和随机事件不变量 |
| 3 | `kernel.clj`、`lifecycle.clj` | Generation 全状态机、Candidate/Production Run Acquire、所有 Borrower 类型、并发 Cutover、Retention、完整 Transition 续提、Receipt-backed Lease、依赖拓扑 Release、Release Intent/Receipt 闭环、失败退避/上限/报警与 Fast Rollback |
| 4 | `adapter/*`、`dispatcher.clj`、`recovery.clj`、`supervisor.clj` | COW Workspace、原子磁盘 Head Manifest、真实 OS Process、Mock DB Branch、Durable-before-effect、Receipt 丢失 Reconcile、逐步骤 Recovery 失败续跑、Handler 版本固定及 Coordinator 启动恢复监督器 |
| 5 | `provider.clj`、`lifecycle.clj` | 多 Provider Binding、Scope、能力收紧、跨进程稳定哈希路由、原子 Stable Broker Route Root、Adapter Observational Equivalence 合同、Process Handoff、Drain/Cancel/Revoke、Lease Supervisor 和迟到结果隔离 |
| 6 | `reducer.clj`、`application.clj` | 校验完整 State Plan、各 State Mode 的退役/保留/重派生语义、持久 Application Log 尾部恢复、输入幂等、并发线性化、纯 Migration、双写水位、显式 State 回退策略和 Writer Fence |
| 7 | `outbox.clj` | Candidate Sink、Commit Policy、幂等提交、Receipt 前后两个崩溃窗口、Manual Reconciliation、可执行且可重试的补偿 |
| 8 | `sandbox.clj`、`worker.clj`、`proposal.clj`、`capability.clj`、`secret.clj` | SCI 禁止面、独立 JVM Worker、Heap/SCI/传输超时、流式输出上限、外部 Launcher 约束证明、运行归属、Sealed Evaluator、受保护 Patch、能力约束和 Secret 防直接逸出 |
| 9 | `examples.clj` | Cordis-like Stable Broker 在线切换、Koishi-like Contribution Refold 在线切换、Agent Proposal→Candidate Run→Cutover 全流程 |

## 验证覆盖

- 当前测试套件为 57 个测试、313 条断言，`clj-kondo` 为 0 error / 0 warning。
- 纯函数和属性测试覆盖随机 Generation/Run 序列、`unique-map`、`ordered-vector`、
  `route-trie` 的增量 Fold 差分，以及 First/Last Winner 删除语义。
- 崩溃测试覆盖 Journal torn tail、Checkpoint tail replay、Intent/Adapter/Receipt、
  Activated Event、Borrower、Recovery、Reducer Event Log 和 Outbox Commit 窗口。
- 并发测试覆盖 Begin Run/Cutover、Command 乱序完成、Health/Drain 和
  Recovery/Revoke；语义提交均由单一 Coordinator 线性化。
- 安全测试覆盖 Java Interop、`eval`、原始 Handle、路径穿越、未授权能力、
  假 Grant、旧 Fence、生产 Emission、Worker 归属和受保护 Proposal 路径。
- 所有持久边界记录均为 EDN；LazySeq、Transient 和宿主 Handle 不可跨边界。
- 耐久测试包含 2,000 个连续 Kernel Event、1,000 次 Component Add/Remove，
  以及实际强制终止 Managed Process 后由新 Coordinator 标记 Orphan。

## 启动与部署入口

- 生产启动使用 `supervisor/start-runtime!`，在返回可服务的 Coordinator 前完成
  Checkpoint/Journal replay、Pending Intent、Transition、Recovery、Outbox、Orphan
  Lease/Process 和 Drain 的统一 Reconcile。
- `sandbox/worker-command` 对 CPU、文件系统、网络和进程数采用强制声明：请求了
  硬约束但 Launcher 未声明执行该约束时直接拒绝启动，不能把普通 JVM 伪装成
  OS Sandbox。

## 有意保留的外部前提

- 多进程 Coordinator 共识/Leader Election 仍是架构第 34.1 节的后续问题；
  当前版本明确采用单一 Coordinator。
- 外部系统既不支持 Idempotency 也不支持 Query 时，Outbox 明确进入
  `:manual-reconciliation`，不声称 exactly-once。
- Worker 的 CPU、文件系统、网络和进程数硬隔离仍由部署时的容器/OS Sandbox
  执行；库会校验 Launcher 的约束声明，并在库内实施 SCI、独立 JVM、Heap、
  Wall-clock、传输超时和输出大小边界。
- Observational Equivalence 已有 Adapter 协议和默认可测试合同；具体业务观察字段、
  Catalog 升级策略、超大规模动态 Instance 分片以及 Progress/Confluence 证明仍按
  第 34 节由具体部署或后续研究决定。
