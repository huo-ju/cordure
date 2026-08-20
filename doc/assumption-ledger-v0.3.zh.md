# Cordure 假设账本 v0.3

状态：Frozen for v0.3 implementation  
合同版本：`:cordure/assumptions-v0.3`

任何证明、模型或测试必须引用本表的假设 ID。违反假设时只能拒绝输入、选择较弱合同或进入
Manual，不能继续使用依赖该假设的结论。

| ID | 假设/强制点 | 依赖结论 | 违反时行为 | 当前强制位置 |
|---|---|---|---|---|
| A1 | 单一 exact Coordinator 对象是同一 Journal 的语义写入者 | E1、E5、E7 | record copy、raw restart、stale/closed writer 与 State 落后 Journal head 时拒绝；拒绝多 leader 部署 | 同一进程、同一 Journal 对象共享 writer/effect lock 与 identity registry；authority 以对象身份而非可复制 epoch 字段登记；受信 Journal 只能由匹配 bootstrap authority/Catalog root 的 trusted restart 认领；batch CAS 使用决策 State offset；跨进程/同一物理文件的不同 Journal 实例租约尚未提供 |
| A2 | Program、Build、Root、Receipt 等内容 ID 读取时可验证且不可覆盖 | E1、E2 | 报 corrupt/immutable，停止使用对象 | Program/Build/Revision/Root/Blob/Receipt 已双侧重验 |
| A3 | 依赖图有限且要求 Progress 时为 DAG | E4、E6、E7 | 构建失败 | `program/validate-ir`、provider/recovery/fold 拓扑检查；随机 DAG 回归 |
| A4 | Journal/Root Store 在声明故障模型内最终可读写 | E1–E8 | 停止推进并报警，不猜测提交 | fsync Journal/Root；介质永久损坏不在合同内 |
| A5 | Coordinator 最终获得运行机会 | E6 | 无活性结论，安全结论仍成立 | 部署公平性假设；有限模型显式排除永久 stutter |
| A6 | Worker、图和单步工作在证明区间内有限 | E6、E7 | admission 拒绝或 timeout/Manual | 限额配置需在 M3/M6 固化 |
| A7 | Adapter 调用可 timeout/cancel/revoke，或可进入 Manual | E6、E8 | deadline 后原子进入 Cancel/Revoke/Manual | `progress/timeout`、dispatcher 四分支、Supervisor hard gate；部署需启用 gate |
| A8 | Retry 次数有限并有退避 | E6、E8 | 上限后 failed/Manual | lifecycle release retry；其它 workflow 需在 M4/M6 完成 |
| A9 | 所有物理效果和 terminal Receipt 只经部署授权的固定 Adapter/Dispatcher ingress，且 durable Intent/Recovery reservation 先于效果；bootstrap secret 至少 256 bit 等价熵、仅由部署 composition root 注入，不交给应用；应用不得用 private Var introspection/reflection 绕过 JVM TCB | E1、E8、E9 | public/untrusted Dispatcher 在任何 Adapter 调用前拒绝；错误 secret、copied/closed/stale authority 拒绝；违反 secret/JVM TCB 时不授予结论 | dispatch、reconcile、recover、abort、stop、late cleanup 与 Supervisor 共用 exact capability、active writer check 和 Journal effect lock；Recovery reserve→effect→result 与 close/restart 线性化；trusted form 绑定固定 Adapter map；部署仍须隔离 secret 与 private API |
| A10 | Intent 的 Generation/Activation/Grant/Fence/domain 来自权威 Run/Manifest | E5、E9 | admission 拒绝 | Generation/Run/Grant/Intent/Outbox 已派生并拒绝冲突覆盖 |
| A11 | Candidate 与 Production 的进程、凭证、文件、网络和 Outbox 结构隔离 | E9 | Candidate 不可发布；缺部署证据时 E9 不得升 L3 | SCI/独立 JVM、domain Adapter、opaque secret 已有；OS/凭证对抗由 deployment evidence gate 阻塞 |
| A12 | 外部系统支持 idempotency 或可靠 query | E8 自动精确恢复 | 两者皆无时进入 Manual | Adapter contract 和 Outbox decision table |
| A13 | 部署 authority 用 A9 bootstrap secret 首次固定 Catalog exact-set root；checkpoint 与 Recovery executable preimage 都必须由该 Journal 信任链闭合；v0.3 授权集合永久不可变 | E1、E5、E8 | 错误 authority、伪造/跨 Journal checkpoint、Catalog 集合变化、lazy/host input、Recovery token/runtime/fence/handler mismatch 均在解释或效果前拒绝/Manual | Journal 持久化 trust root 和 `:checkpoint/anchored` commitment；restart 先比较 Journal authority，再执行零 LazySeq 求值的 strict EDN shape gate，随后才 sort/hash/resolve；Recovery token preimage 持久化并绑定 Generation/Lease/Catalog/Runtime/Fence/handler；变更集合必须建立新 Journal/版本化迁移 |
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

每个部署需持久记录：Coordinator 模式、bootstrap secret 来源/轮换/隔离、同 JVM TCB namespace/classloader/process 边界、Journal/Root 故障模型、Adapter contract IDs、
idempotency/query/compensation 能力、timeout/retry 上限、sandbox launcher attestation、Catalog ID、
canonicalizer version。缺项使对应结论保持 L0/L1，不能沿用测试环境的证据等级。

## 第八轮约束澄清（2026-08-18）

- A9 的“所有物理效果”明确包含 Supervisor inspection。Recovery capability 不是充分条件；effect 还必须
  对应 State 中唯一 active reservation 和 trusted Receipt/Intent provenance。普通 application ingress
  不能创建 Recovery plan 或 nested abort plan；
- A12 的 idempotency 只约束 crash/reconcile 重复的业务语义，不再用于证明非法 result 的活性。Adapter
  result 必须属于闭合 durable data contract；违反时进入 sanitized durable Manual 并终结 reservation；
- A13 的 trust closure 增加 checkpoint trusted admission 和独立 schema compatibility；Recovery token 的
  Generation、Activation、domain、Fence、resource 与 Lease 由 durable Receipt/Intent/manifest 派生；
- A15 的 canonical 表示闭合为明确的 Clojure/JVM scalar 与 persistent collection 实现；任意 Number 子类、
  record、自定义 collection/custom Comparator 均不属于假设。FileJournal checksum 只定义在实际写入的
  immutable payload bytes 上。

这些澄清是代码 admission/fence，而不是把第八轮反例移入环境假设。跨进程 writer lease、永久介质不可用、
真实 Provider 幂等/query 以及 OS/凭证/网络隔离仍保持原有部署假设和 R9 Gate。

## 第九轮约束澄清（2026-08-18）

- A9：一般 Dispatcher capability 不等于 Recovery execution authority；每次 executor invocation 还需要对象身份
  绑定的内部 session、durable parent、active reservation 与 current Fence。normal release 和 inspection 同属
  fenced effect，domain/ref 只能从 Kernel entity 重载；
- A13：Recovery trust closure 必须唯一闭合到 Transition、Process 或 late Command parent，且 parent admission
  与 Recovery preimage 原子持久化。production restart 在任何 Catalog collection 求值前先认证 Journal authority；
- A15：metadata 明确不属于 durable representation；固定 printer bindings、exact top-level representation 和
  encode/read equality 是 Journal frame、checkpoint 与 compaction 的共同编码合同。command/request-key/events/
  reply 也必须在 lookup、decision 或 content hash 前满足该合同。

这些均为代码约束而非新增环境假设。跨进程 writer fencing、真实 Adapter 合同、容器/凭证/网络隔离、R9
目标环境证据和独立 L5 的边界不变。

## 第十轮约束澄清（2026-08-18）

- A9：Dispatcher capability 不能把任意 Kernel record 提升为 effect authority。Process/Lease 必须具有 trusted
  Receipt-backed subject；Process stop 从 State 重载 Token，inspection 自身也必须 durable-before-effect；
- A12：任何 Adapter result 先满足 strict durable contract。无法表示的 release outcome 进入 sanitized
  Manual/release-blocked，幂等假设不授权自动无限重试；
- A13：Recovery parent closure 增加具体 object ownership，late Command 的全部 Token 在 admission append 前
  必须闭合到 Command Intent；
- A15：canonicalizer version 升为 2。Cons 明确排除且不得为判定而遍历；String 不执行 NFC 改写而保留原始
  code points。Memory/File Journal、checkpoint、compaction 和 restart 接受同一 exact representation set。

这些是代码 admission/refinement 约束，不是新增环境假设。跨进程 writer fencing、真实 Adapter、容器/凭证/
网络隔离、R9 与独立 L5 的边界不变。

## 第十一次约束澄清（2026-08-18）

- A9：trusted Receipt 的真实性不足以授予 effect authority；独占 Receipt 还必须在统一 owner registry 中永久
  consume-once。Process start owner 在 effect 前预绑定，Receipt 与 owner attachment 同批；inspection 是独立
  special workflow，不能退化为 source business operation；
- A12：Adapter 可抛任意 hostile Throwable，但 Cordure 不信任 message/ex-data/getter。异常只投影为 fixed
  closed evidence；已产生 terminal Receipt/Manual 的同一 Intent 不自动重复 effect；
- A13：Receipt trust closure 增加 owner 的正反向唯一性，并由 checkpoint/compaction State 保留。Process start
  的未终态 phase 必须由 Supervisor 枚举，不再以已有 external-ref 作为唯一恢复索引；
- A15：canonicalizer 仍为 version 2，但 durable scalar 子域明确拒绝所有 Float 和非 finite Double。exact JVM
  class 白名单只是必要条件，encoder/reader closure 与跨 backend 同 admission 也是必要条件。

这些修复没有把 S11 反例改写成环境假设。跨进程 leader、永久介质故障、真实 Adapter contract、目标环境
隔离、R9 与独立 L5 的边界不变。

## 第十二轮约束澄清（2026-08-18）

- A1/A13：Process start 必须先原子建立唯一 owner reservation；Receipt owner registry 不替代反向唯一性；
- A9：所有 inspection effect 入口重验 pending/dispatched、current Generation/Activation/Fence 和
  Receipt-backed subject；terminal inspection 不因旧 provenance 获得 Adapter authority；
- A12：每个 Adapter method 有闭合、版本化 result grammar。strict EDN 是必要而非充分条件；语义非法
  result 是 Kernel terminalization 责任；
- A12（Process）：fresh-JVM present/absent 依赖 durable PID + start instant；marker 认证、checksum 和目标
  OS 行为仍需 R9 原始证据；
- A15：Symbol/Keyword exact class 只是必要条件，最终 durable domain 是 encode/read/equality fixed point；
- A4：Recovery semantic publication error 固定 Manual terminal；介质 outage 只允许同 reservation/
  idempotency reconciliation，永久不可用仍是环境假设；
- `≃P`：Processes、Process provenance、Receipt owner 与 consumed acquisition ownership 都是 observable。

这些是代码约束而非免责假设。跨进程 leader、真实目标 Adapter/容器、永久介质故障、R9 与未参与实现者
L5 的 pending 边界不变。

## 第十三轮约束澄清（2026-08-18）

- A1/A9/A13：任何真实 `:process/start` 都必须闭合到唯一 Kernel owner。Process external identity、PID、
  start instant、owner 与 authority provenance 是同一 subject；stop Recovery ID/parent/token 与 Process 指针
  必须双向闭合，不能把 ID 命名空间或 operation ID 唯一性当作环境假设；
- A12：Adapter result protocol v2 是 exact、tagged、versioned、subject-bound union。合法负状态不等价于
  成功；extra/missing/contradictory field 和 wrong subject 均是本地协议错误；
- A15：canonicalizer 升为 version 3。durable domain 要求 canonical EDN 的严格 UTF-8 encode/decode/read
  byte fixed point；JDK replacement bytes 不属于协议。v2 artifact/evidence 需要显式重建或迁移，不能静默
  解释为 v3；
- A4：Recovery runner 依据稳定 request key 观察 commit fact。post-commit hook 是 notification，不授权把
  已提交 success 改写为 Manual；Journal-only commit 依靠恢复重放，不授权同 runtime 二次调用 Adapter；
- `≃P`：Process task begun/completed/cancelled 与 terminal result/reason 均属于 observable。

这些是代码强制边界，不把 S13 反例外推为环境免责条件。跨进程 leader/fencing、真实 Adapter/Journal、
marker trust、目标 OS/容器隔离、R9 和未参与实现者 L5 继续 pending。

## 第十四轮约束澄清（2026-08-18）

- A1/A9/A13：任何 Process Receipt 只要报告 external-ref，即使业务 status 为 failed，也必须拥有唯一
  Process owner、完整 subject provenance 与 Recovery token；`:not-applied` 不得携带效果字段；
- A9/A12：inspection status 是权威 tag，payload 真值不是状态。present envelope 绑定 external-ref，Process
  payload 还必须匹配 source Receipt 的 PID、start identity 与 liveness；
- A12/A13：Process marker 是不受信 durable input，只有 canonical bytes、marker v2、完整 Process/Intent
  subject、Receipt/token/identity/external-ref 全部闭合时才能 adoption；
- A13：late-command durable identity 不假设 `(name id)`、字符串化 ID 或 namespace 唯一；完整 exact EDN
  command ID 与 Run/authority/Receipt/token graph 都属于 Recovery preimage；
- A15：读取端与写入端使用同一 byte fixed point。checksum/hash 不是 canonical admission 的替代品，frame、
  checkpoint、compaction 和 restart 均先验证原始 bytes；
- `≃P`：Kernel-reserved Process task history 与 public audit 分离；terminal task 必须有 active begun；
- A4/A12：catch 边界能取得控制权的 hostile `Throwable` 被投影为固定 Manual evidence并消费 reservation。
  若 `VirtualMachineError` 等直接终止 JVM，保证退化为 fail-stop + durable reservation + Adapter
  idempotency/reconciliation，而不是承诺内存中继续执行或无条件 exactly-once。

这些是本地代码合同，不把 S14 反例转嫁为环境假设。真实 fatal-runtime 行为、marker/OS trust、目标
Journal/Adapter、跨进程 fencing、容器隔离、R9 与独立 L5 仍需外部证据。

## 第十五轮约束澄清（2026-08-19）

- A1/A9/A13：ordinary partial effect、Process token/Receipt 对象同一性和 cleanup continuation 都是本地
  protocol obligation，不是假设 Adapter 会“碰巧返回同一对象”；普通 `:possibly-applied` 被拒绝；
- A9/A12：Process recovery handler 只能作用于 Receipt result 与 token payload 共同命名的 external identity；
  顶层 external-ref 不能替代 payload authority；
- A4/A13：`:cleanup-required` 外部对象在 Recovery completed、verified absent 或 durable Manual 前仍是 live；
  borrower、ranking、Supervisor 和 quiescence 必须共同承认该事实；
- A13/A15：late Recovery identity 的 raw authoritative preimage 必须持久化且可重算；normalized token 是执行
  数据，不能被假设为与 raw preimage 相同；
- `≃P`：nil/duplicate Process task begin、失败 stop 的零前缀，以及 batch offset/first-anchor/ID uniqueness
  都是 Kernel/independent fold/Journal backend 共同语法，不能依赖调用方或文件写入者自律；
- A4/A15：checksum、frame length 和 canonical EDN 仍不足以单独授权 replay；append 可产生性要求 exact batch
  schema、canonical batch ID/hash、offset/event-count 与跨批唯一性。

这些是代码强制条件，不把 S15 反例转嫁为环境假设。真实介质原子性、跨进程 leader/fencing、目标
Adapter/Process/OS、容器隔离、1000+ 轮目标 chaos、R9 与未参与实现者 L5 继续 pending。

## 第十六轮约束澄清（2026-08-19）

- A9/A12/A13：Process orphan 不能假设公开调用方会诚实报告资源不存在。只有 Dispatcher 执行的 current
  inspection 及其 trusted `:absent` Receipt 是本地授权，Process identity/evidence/borrower mutation 同批闭合；
- A4/A12/A13：late-result 调用方 map 不是 cleanup authority。Command Intent、Receipt 与 token 从 Kernel
  State 解析；Receipt 副本只是 exact equality assertion，不能用删除 token 表示“无需 cleanup”；
- A9/A12：Process Recovery token 的 outer keys、release type、Catalog/runtime、Fence、handler 与 payload
  subject 是 Receipt admission obligation，不能假设 Recovery planner 会在以后替 Adapter 补正；
- A4/A13：`cleanup-required` 是 timeout grammar 中的 pending obligation。pre-plan/missing Adapter/timeout 的
  finite exit 是 completed Recovery 或 durable Manual，不能假设 Supervisor 正常路径永不失败；
- `≃P`：Process task ID 是 execution identity，并永久 consume-once；业务方若需要重复业务 key，必须在 key
  外生成新的唯一 execution ID，不能把无 epoch 复用作为环境惯例；
- A4/A15：Journal frame 的 canonical/hash/offset 正确仍不足以授权 replay。唯一 committed event、batch
  request-key/reply、closed event type 与 current/explicitly-migratable schema 必须语义闭合。

这些是代码强制条件，不把 S16 反例转嫁为诚实调用方、可靠 Supervisor 或可信文件输入等环境假设。
真实介质原子性、跨进程 leader/fencing、目标 Adapter/Process/OS、容器隔离、1000+ 轮目标 chaos、R9 与
未参与实现者 L5 继续 pending。

## 第十七轮约束澄清（2026-08-19）

- A4/A9/A13：不能假设 `failed`/`revoked` 意味着外部 Process 已消失，也不能以同 Generation 的任意 completed
  Recovery 代替对象证据；本地 Kernel 校验 exact Process token subject 或 current trusted absence；
- A4/A12/A13：不能假设 late-result 总有 Dispatcher。存在 authoritative token 而缺 capability 时零事件拒绝，
  Supervisor 从 durable Command/Receipt 闭包继续；active target/domain 也不是调用方诚信条件；
- A9/A12：adapter/operation/recovery-type 到 handler/version 的对应关系属于 Receipt admission，不假设 Adapter
  和 token 作者自行协调；linked Manual/重试耗尽传播是 Kernel transition，不依赖 Supervisor report；
- `≃P`：Process 注册者不能预置 task tombstone 或 in-flight 集合。terminal execution identity 的 begun predecessor
  是 durable causal grammar，而不是 checkpoint 最终集合相等的外部假设；
- A4/A15：Journal backend 中的 bytes、known keyword、canonical hash 或 event allowlist 都不是语义 authority。
  只有 post-migration command-proved batch admission 成功的前缀才进入 Kernel replay；逐 event migration 不能假设
  保持 request-key/reply/command envelope；
- A15：event ID 是 request occurrence identity（request-key、index、body），重复 payload 在不同 occurrence 中不
  应被误判为重复 event；错误 ID 则必须在 semantic admission 前拒绝。

这些均为代码强制条件，不把 S17 反例转嫁为可靠 Supervisor、诚实 delivery caller、可信日志写入者或自然消失
的 OS Process。真实介质/Process/Adapter、跨进程 fencing、容器隔离、R9 与未参与实现者 L5 继续 pending。

## 第十八轮约束澄清（2026-08-19）

- 不假设 Process 注册者不会注入 inspection/Recovery/task/workflow provenance；exact grammar 在 append 前拒绝；
- 不假设 delivery caller 会先执行 Reducer，也不假设所有 caller 共享一个 AppEventLog；Kernel reservation、
  Application capability、runtime-bound target 与 effect Receipt 是代码强制条件；
- 不假设 completed 意味着 Command 已无外部义务；borrower/progress 直到 delivery、cleanup 或 durable Manual；
- 不假设 Generation current Fence 等同 cleanup Fence；revoke 后只允许原 subject 的 pinned cleanup authority；
- 不假设 hash-valid history 就是当前格式，也不假设 admission failure 是 torn tail；unsupported format 无损失败；
- 不假设 `:mock`/非 `:mock` 名称决定 Recovery handler；exact Catalog contract 在 effect 前与 Receipt admission 校验。

这些均不是新增环境假设。真实介质、跨进程 fencing、目标 Adapter/OS/容器、R9 和 L5 仍 pending。
