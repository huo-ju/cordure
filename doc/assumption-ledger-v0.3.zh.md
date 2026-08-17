# Cordure 假设账本 v0.3

状态：Frozen for v0.3 implementation  
合同版本：`:cordure/assumptions-v0.3`

任何证明、模型或测试必须引用本表的假设 ID。违反假设时只能拒绝输入、选择较弱合同或进入
Manual，不能继续使用依赖该假设的结论。

| ID | 假设/强制点 | 依赖结论 | 违反时行为 | 当前强制位置 |
|---|---|---|---|---|
| A1 | 单一 Coordinator 是 Journal 的语义写入者 | E1、E5、E7 | 拒绝多 leader 部署 | `coordinator.clj` 的进程内锁；跨进程租约尚未提供 |
| A2 | Program、Build、Root、Receipt 等内容 ID 读取时可验证且不可覆盖 | E1、E2 | 报 corrupt/immutable，停止使用对象 | Program/Build/Revision/Root/Blob/Receipt 已双侧重验 |
| A3 | 依赖图有限且要求 Progress 时为 DAG | E4、E6、E7 | 构建失败 | `program/validate-ir`、provider/recovery/fold 拓扑检查；随机 DAG 回归 |
| A4 | Journal/Root Store 在声明故障模型内最终可读写 | E1–E8 | 停止推进并报警，不猜测提交 | fsync Journal/Root；介质永久损坏不在合同内 |
| A5 | Coordinator 最终获得运行机会 | E6 | 无活性结论，安全结论仍成立 | 部署公平性假设；有限模型显式排除永久 stutter |
| A6 | Worker、图和单步工作在证明区间内有限 | E6、E7 | admission 拒绝或 timeout/Manual | 限额配置需在 M3/M6 固化 |
| A7 | Adapter 调用可 timeout/cancel/revoke，或可进入 Manual | E6、E8 | deadline 后原子进入 Cancel/Revoke/Manual | `progress/timeout`、dispatcher 四分支、Supervisor hard gate；部署需启用 gate |
| A8 | Retry 次数有限并有退避 | E6、E8 | 上限后 failed/Manual | lifecycle release retry；其它 workflow 需在 M4/M6 完成 |
| A9 | 所有物理效果只经可信 Adapter，且 durable Intent 先于效果 | E1、E8、E9 | 未持久 Intent 时 Adapter 拒绝 | dispatcher + Adapter authorization；部署审计仍需 M3 |
| A10 | Intent 的 Generation/Activation/Grant/Fence/domain 来自权威 Run/Manifest | E5、E9 | admission 拒绝 | Generation/Run/Grant/Intent/Outbox 已派生并拒绝冲突覆盖 |
| A11 | Candidate 与 Production 的进程、凭证、文件、网络和 Outbox 结构隔离 | E9 | Candidate 不可发布；缺部署证据时 E9 不得升 L3 | SCI/独立 JVM、domain Adapter、opaque secret 已有；OS/凭证对抗由 deployment evidence gate 阻塞 |
| A12 | 外部系统支持 idempotency 或可靠 query | E8 自动精确恢复 | 两者皆无时进入 Manual | Adapter contract 和 Outbox decision table |
| A13 | Catalog artifact 在编译、运行和 Recovery registry 间内容一致 | E1、E5、E8 | catalog mismatch，拒绝执行 | Program/Build/Grant/Intent/Recovery Token/Worker evaluation 已 pin Catalog/content ID |
| A14 | 时钟仅用于 deadline，不参与语义排序 | E3、E6、E7 | Journal 顺序仍唯一；过期判定保守进入 Manual | 显式 `now`/deadline 输入 |
| A15 | canonicalizer 版本固定，迁移显式 | E1、E2、E7 | 旧对象需受支持迁移，否则拒绝 | Program ID 含版本；其它实体需在 M2 审计 |

## 不受信任或明确排除的条件

- 不假设 Java 对象、ambient I/O 或第三方库全局状态可恢复。
- 不假设邮件、支付和已送达消息可严格撤销。
- 不假设操作超时意味着外部未执行。
- 不假设 PID 在重启后仍唯一标识同一进程。
- 不假设随机测试或 bounded exploration 构成一般性证明。
- 不假设 Candidate 看不到的 secret 派生值可以靠黑名单完整检测。

## 环境声明模板

每个部署需持久记录：Coordinator 模式、Journal/Root 故障模型、Adapter contract IDs、
idempotency/query/compensation 能力、timeout/retry 上限、sandbox launcher attestation、Catalog ID、
canonicalizer version。缺项使对应结论保持 L0/L1，不能沿用测试环境的证据等级。
