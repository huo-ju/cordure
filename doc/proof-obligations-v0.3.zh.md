# Cordure 证明义务 v0.3

状态：Active  
合同：`:cordure/equivalence-v0.3`  
假设：`:cordure/assumptions-v0.3`

论文 Theorem 59、61、63、64、66、73 的替换命题、假设变化与证据边界见
`theorem-crosswalk-v0.3.zh.md`。

证据等级：L0 声明、L1 示例、L2 反例搜索、L3 生产等价系统证据、L4 一般性论证或机器
检查模型、L5 独立复核。测试数量不提高证据等级。

| 义务 | 命题与主要假设 | 当前等级 | 代码强制点 | 仍缺证据/已知反例 |
|---|---|---:|---|---|
| E1 状态保持 | 每个公开 command 保持 I1–I24；A1、A2、A9 | L4 argument | `kernel/decide/evolve/validate-next-state/invariant-errors`、Generation/domain/intent-kind 授权矩阵、effect-time recheck | Released/failed/revoked authority、Grant、Intent borrower 闭包已纳入回归；待独立复核 |
| E2 重建精确性 | owner deletion、完整/增量 Refold 等于 from-scratch；A2、A3、A15 | L4 argument（内建 Fold） | `fold.clj`、Root Store | 自定义 delta Fold 必须另证同态法则；边界效果归 E3/E8 |
| E3 终态恢复 | transition 关闭后无 deleted owner contribution，acquisition 满足 Adapter 基线；A4、A7、A12 | 多个本地 workflow L3 | Supervisor、atomic Generation release、Workspace/File DB/Process、Cutover/checkpoint/compaction/Recovery/compensation matrices | 真实外部系统仍由部署 gate 阻塞 |
| E4 依赖顺序 | provider 先 ready、最后 borrower 后 release；A3、A5 | L4 argument | readiness Receipt、Generation/Broker gate、route/request borrower、release guard | 真实 Provider 事实仍归部署 E8 |
| E5 解析一致性 | Run 生命周期内 manifest/binding/fence/Catalog 固定；A1、A10、A13 | L4 argument | Generation/Run snapshot、durable broker route、统一 Catalog Runtime Artifact | provider add/remove/fail/change 的生产 Kernel refinement 为补充 L2/L3 本地证据 |
| E6 明确终止 | 每个 obligation 成功、回收、失败或 Manual；A3–A8 | L4 argument | finite work budget、spawning multiset explorer、logical-time driver、timeout Manual borrower | 公平调度与持久介质最终可用仍是 A4/A5 环境假设 |
| E7 静止规范形 | 独立完成次序达到相同 `≃P`；A1–A6 | L4 argument | Paper→真实 Coordinator/Kernel harness、canonical-build、fresh-JVM reconcile、permutation | 仅对明确定义的独立成功操作；failure confluence 非目标 |
| E8 边界恢复 | 每个 Adapter 按 `≃A` 收敛；A4、A7、A12 | Workspace/File DB/Process 局部 L3 | 四分支 reconciliation、持久 marker/identity、atomic commit/compensation、50 点 fresh-JVM suite | Network/真实目标系统证据必须通过 deployment evidence gate |
| E9 Candidate 非干扰 | Candidate trace 对 Production observable 仅 stutter；A9–A13 | L2 | Worker 强杀、artifact receipt、domain-bound Adapter、opaque secret | 部署级容器/凭证/网络对抗证据仍缺，不能升 L3 |

## 引理登记

| ID | 引理 | 前置条件 | 投影/允许忽略 | 方法 | 状态 |
|---|---|---|---|---|---|
| L1 | Canonical identity | A2、A15 | 忽略存储位置 | 固定 printer binding 的线程无关内容重算 + immutable put/read | L2；待跨实现 canonicalizer 证据 |
| L2 | Replay determinism | A1、A4、A15 | offset/checkpoint 布局 | 同 checkpoint/suffix 差分 | L1 |
| L3 | Admission soundness | A1、A9 | 无 | pre-append barrier + inventory + 全 command 合法/非法 case + argument | L4 argument |
| L4 | Index reconstruction | 权威实体完整 | 派生索引全部忽略 | 删除/重建后 command differential | L1 |
| L5 | Refold deletion | Fold contract、A3 | cache/结构共享 | from-scratch/metamorphic + builtin case proof | L4 argument |
| L6 | Incremental equivalence | Fold deterministic | cache/事件顺序中的独立步 | property test + builtin case proof | L4 argument |
| L7 | Binding closure | A10、A13 | 无 | Manifest/Run/Command snapshot 归属检查 + induction | L4 argument |
| L8 | Borrow protection | A1、有限图 | 审计时间 | readiness + route/request borrower + release guard + induction | L4 argument |
| L9 | Resolution stability | A1、A10 | PID/request ID | Run snapshot/fence/provider replacement + non-mutation proof | L4 argument |
| L10 | Boundary reconciliation | A4、A7、A12 | Adapter 允许字段 | 四分支判定 + atomic Outbox/compensation + persistent marker/identity | 多个本地 workflow L3；真实目标待验收 |
| L11 | Progress measure | A3–A8 | wall-clock 数值 | phase/work budget、child spawn 消耗、retry fuel、logical-time driver、bounded explorer | L4 argument |
| L12 | Quiescent canonical form | L1–L11 | 合同忽略字段 | adjacent-swap + Paper→生产 Kernel refinement + canonical-build/permutation | L4 argument |
| L13 | Candidate noninterference | A9、A11、A13 | candidate 自有状态 | process kill/domain/opaque secret tests | L2，部署 L3 未完成 |

## I1–I24 责任分类

- 构造时：I1、I2、I9–I12、I24。
- command admission：I5–I8、I12–I19、I22、I23。
- `evolve`/统一下一状态校验：I3、I4、I6、I11–I21、I24。
- Adapter：I5、I7、I8、I17、I19、I22、I23。
- 部署：I2、I5、I8、I17、I20、I23，以及 A1/A4/A5/A11。

一个不变量可由多个层共同承担；“部署保证”不能替代 admission 对可伪造输入的拒绝。

## 发布阻塞条件

当前项目只能称为“面向论文同等效果的实现原型”。E1–E9 全部至少 L3、指定六项达到
L4、全部完成 L5 独立复核之前，不得使用“已验证替代内核”或无边界的“论文等价”表述。
