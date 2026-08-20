# Cordure v0.3 第十二次修复后代码复核报告

状态：**未通过。第十一次报告中的原始定向反例大多已关闭，完整 CI、JAR、lint、soak 与 chaos
也继续通过；但相邻状态空间仍存在三个 P0、四个 P1 确定性反例。S10-3 保持关闭；S10-1、
S10-2、S10-4、S10-5 只能保留原始窄义轨迹的关闭结论，整体 Gate 仍打开。R9 目标环境验收
和未参与实现者 L5 复核仍 pending，但不是当前唯一阻塞项。**

复核日期：2026-08-18

代码基线：`1a3d988` 加当前未提交工作树

适用合同：`:cordure/equivalence-v0.3`

相关材料：

- [架构设计 v0.2](code-as-data-architecture-v0.2.zh.md)
- [论文同等效果计划 v0.3](code-as-data-equivalent-effects-plan-v0.3.zh.md)
- [证明义务 v0.3](proof-obligations-v0.3.zh.md)
- [Refinement 论证 v0.3](refinement-argument-v0.3.zh.md)
- [假设账本 v0.3](assumption-ledger-v0.3.zh.md)
- [实施状态 v0.3](implementation-status-v0.3.zh.md)
- [第十一次修复后复核报告](code-review-follow-up-v0.3-round-11.zh.md)
- [修复任务 v0.3](code-review-remediation-tasks-v0.3.zh.md)

> 本文复核第十一次报告末尾“实施者修复记录”及其对应代码。第十一次报告和实施记录保留为
> 历史证据；当前独立复核判定以本文为准。本文只新增复核报告，不修改源代码、测试或既有
> 证明/状态文档，也不构成未参与实现者 L5 签署。

## 1. 总体结论

第十一次修复确实关闭了报告中列出的若干原始反例：

- Process/Lease 现在共享 Receipt consume-once owner registry；同一 Receipt 不能再跨两类 owner 重用；
- Process start 的成功 Receipt、owner claim、provenance 和 `running` 状态在同一 Journal batch 提交；
- 正常 Supervisor inspection 路径只调用 `inspect!`，不再把业务 `execute!` 当作 inspection；
- inspection ID 在 State lookup/hash 前经过 exact gate；
- Float、NaN 和正负无穷已从 durable scalar 域排除；
- hostile Adapter exception 会投影为 closed evidence，不再直接持久化 raw `ex-data`；
- 独立 Journal fold 已补齐 Lease `:intent/manual -> :orphaned` 的原始遗漏；
- 第十一次新增的九个定向测试、完整 CI、JAR、lint、soak 100 和 chaos 100 均通过。

因此，本文保留“第十一次报告指出的原始窄义反例已被修复”这一局部结论。

但是，继续检查相邻状态、反向唯一性、所有公开 effect 入口、Adapter 返回协议、fresh-JVM 真实
外部观察、encoder/reader 的完整值域、oracle 的可观察面，以及 Recovery 结果发布失败后，仍可
构造七类确定性反例：

1. 同一 Process 可以预绑定两个 live start Intent；第一个 effect 成功后，第二个 effect 已在外部发生，
   Kernel 才发现 owner 冲突，留下无 owner 的外部资源；
2. 公开 `reconcile-intent!` 可以绕过 inspection 专用 replay；已经 `cancelled` 的 inspection 也仍会调用
   Adapter，authority/status 拒绝发生在 effect 之后；
3. strict EDN 只验证表示可持久化，没有验证 Adapter 结果属于闭合协议；`nil` release result 会被当作
   成功，普通 malformed durable result 则可重复物理 effect；
4. fresh-JVM ProcessAdapter 的 `inspect!` 只查进程内 `handles`，会把仍存活的 OS Process 错报为不存在；
5. exact class 白名单仍接受不能满足 `encode -> read -> =` 的构造型 Symbol/Keyword，MemoryJournal 和
   FileJournal admission 分裂；
6. 独立 effect oracle 虽折叠 `:effect-receipt/claimed`，最终 observable 却丢弃 owner registry 和 Process，
   对关键 ownership mutation 不敏感；
7. Recovery result publication 失败路径把宿主 `ExceptionInfo` 当作 durable reason，Manualization 自身
   被 exact gate 拒绝，重试后再次调用 Adapter。

前三项会在 authority/status/schema 校验完成前执行真实 effect，或把尚未完成的外部释放记录为成功，
属于发布阻断级 P0。后四项分别造成 fresh-JVM 外部事实误判、durable backend 分裂、证明 oracle
盲区，以及 Recovery effect 重复，属于 P1。所有反例均可在本地确定性重现，不依赖真实云环境。

截至当前基线，项目级结论仍应限定为：

> 面向论文同等效果的实现原型；尚未成为已验证的替代内核。

## 2. 复核方法与证据边界

本轮继续按 MU（Minimum Update）原则审查：只接受代码、Journal 轨迹、外部 Adapter 调用计数和
独立 fold 明确支持的结论，不从一个已关闭反例外推相邻性质。重点区分以下命题：

- `Receipt -> owner` 是 consume-once，不等于 `owner -> unique live start Intent`；
- Receipt、claim 和 Process 状态能原子提交，不等于 effect 前已唯一保留该 Process；
- 正常 Supervisor inspection 调用 `inspect!`，不等于所有公开 dispatch/reconcile/replay 入口都遵守
  inspection 专用语义；
- Intent 曾经获得 authority，不等于其在每次 effect 前仍为 live、仍绑定 current Fence；
- 一个值是 strict EDN，不等于它属于某个 Adapter operation 的合法结果 grammar；
- 一个值的 JVM class 被允许，不等于它是当前 printer/reader 的固定点；
- FileJournal 能拒绝一个值，不等于它与 MemoryJournal 在 append 前给出同一拒绝和零 offset 变化；
- Journal fold 内部维护 owner map，不等于最终 equivalence observable 实际比较了该 map；
- Recovery effect 前预留 fuel，不等于 effect 后结果无法发布时一定 durable terminalize；
- 单元测试、soak 和 chaos 通过，只约束测试生成器覆盖的轨迹，不能反驳显式构造的邻接反例。

本轮复核覆盖：

- Process start owner admission、Receipt claim 与 fresh-JVM Process inspection；
- inspection 的 plan、dispatch、reconcile、revoke 与 terminal replay；
- ordinary execute、release recover 和 Recovery step 的返回协议与失败发布；
- strict EDN scalar 域及 Memory/File Journal differential；
- independent Journal effect observable 对 Process/Receipt ownership 的覆盖；
- 第十一次定向回归、完整 CI、JAR、lint、soak 100、chaos 100 和工作树一致性检查。

七个反例的存在性判断置信度约为 0.99（doxa，computed carefully）。这不是穷尽性形式证明，也不
声称其余状态空间没有问题。仓库指令要求命中条件时使用 `$consult-expert`，但当前执行环境没有提供
该 skill/tool；因此本文不包含外部专家背书，不能替代 R9 或未参与实现者 L5。

## 3. 发现项

### S12-1（P0）：Process start 缺少 owner 侧唯一预留，第二个真实 effect 可在冲突发现前发生

#### 结论

全局 `effect-receipt-owners` 解决的是“一枚 Receipt 不能属于两个 owner”。它没有解决“一个 Process
在 effect 前只能绑定一个 live start Intent”。在同一 Process 为 `starting` 时创建两个不同 start Intent，
二者都可通过 admission。顺序 dispatch 时，第一个成功；第二个 Adapter effect 也已经发生，随后
Receipt admission 才以 `:receipt/effect-owner-mismatch` 拒绝。

最终 Kernel State 仍合法，但第二个外部资源没有 owner、Receipt 或 continuation。该轨迹直接违反
authority-before-effect 和边界恢复闭包。

#### 代码证据

- `src/ca/jhuo/cordure/kernel.clj:2493` 的 `:intent/create` 会检查 `:effect/owner` Process 当时为
  `starting`，但没有持久化 owner reservation，也没有拒绝同 owner 的第二个 live start Intent；
- `src/ca/jhuo/cordure/kernel.clj:203-221` 的 `intent-authority-errors` 没有复核 effect owner、Process
  当前状态或唯一 start binding；
- `src/ca/jhuo/cordure/kernel.clj:1460-1568` 的 `decide-receipt-record` 在 Adapter effect 后才发现 owner
  mismatch；成功路径把 claim 与 Process `running` 原子提交，这只能保护提交阶段；
- `src/ca/jhuo/cordure/dispatcher.clj:509` 起的 ordinary dispatch 在一般 authority check 后调用 Adapter，
  没有 owner 侧 start reservation gate。

#### 确定性反例

对同一 `:s12-process` 注册两个 production `:process/start` Intent，分别使用不同 Intent ID、
idempotency key 和模拟外部资源；随后依次 dispatch：

```clojure
{:first-receipt
 "receipt:sha256:6673182860f81bc51df53a9779e044559a595ef0bfc6c591161a5705f9fa42f7"
 :second-error :receipt/effect-owner-mismatch
 :adapter-resources #{"s12-1" "s12-2"}
 :process-status :running
 :intent-statuses {:s12-i1 :succeeded
                   :s12-i2 :dispatched}
 :owner-claims
 {"receipt:sha256:6673182860f81bc51df53a9779e044559a595ef0bfc6c591161a5705f9fa42f7"
  {:owner/type :process
   :owner/id :s12-process}}
 :valid true}
```

`"s12-2"` 已经存在于外部 Adapter，但 Kernel 没有对应 owner。`valid-state? = true` 还说明当前 invariant
无法识别该外部泄漏。

#### 必须修复

1. 在 `:intent/create` 或 Process 进入 `starting` 时原子持久化 `Process -> unique start Intent` reservation；
2. 第二个同 owner live start Intent 必须在任何 Adapter 调用前零 effect 拒绝；
3. 每次 effect 前重新验证 Process 仍为 `starting`、绑定 Intent ID 与当前 Intent 相同、Generation/Fence
   仍 current；
4. 为 reservation 对应 Intent 的失败、取消、abandon 和 retry 定义显式 durable continuation；
5. invariant 同时验证 `Receipt -> owner` 和 `owner -> unique start Intent/Receipt` 的双向闭包；
6. 增加串行、并发、restart 和 crash-prefix 测试，外部调用计数必须证明第二个 Intent 为零 effect。

### S12-2（P0）：inspection 的公开 dispatch/reconcile 入口没有统一 live authority gate

#### 结论

inspection 虽然已经成为 Kernel-owned special Intent，但专用语义没有覆盖所有 effect 入口：

- pending inspection 经公开 `reconcile-intent!` 会落入普通 `reconcile-dispatched!`，调用业务 Adapter 的
  `reconcile!`/`execute!`，不会调用 `inspect!`；
- Generation revoke 已把 inspection Intent 变为 `cancelled`、实体变为 `revoked` 后，公开
  `dispatch-intent!` 仍会先调用 `inspect!`，随后才在 Receipt admission 阶段失败。

这说明“special workflow”目前只是部分入口分支，不是统一的 effect fence。

#### 代码证据

- `src/ca/jhuo/cordure/dispatcher.clj:580-593` 的 `reconcile-intent!` 只特殊处理 Lease release，
  `:entity/inspect` 落入 generic `reconcile-dispatched!`，且没有 terminal status gate；
- `src/ca/jhuo/cordure/dispatcher.clj:509-578` 的 dispatch 在 `:entity/inspect` 分支前没有统一拒绝
  `cancelled`、`manual` 或 terminal Intent；
- `src/ca/jhuo/cordure/kernel.clj:223-282` 的 `inspection-intent-authority-errors` 只在 Intent 为
  `pending/dispatched` 时检查 terminal/missing entity，没有显式比较 current Generation/Fence/lifecycle；
- `src/ca/jhuo/cordure/kernel.clj:417-439` 撤销 Generation 时会把 pending inspection 取消、dispatched
  inspection Manualize，但 Dispatcher 入口没有先执行统一状态门。

#### 确定性反例 A：pending replay 走普通业务 Adapter

在 `:inspection/planned` 后模拟崩溃，此时 Intent 为 `pending`；重启后直接调用公开
`dispatcher/reconcile-intent!`：

```clojure
{:crash :test/crash
 :before-status :pending
 :calls-after-crash [[:reconcile :entity/inspect :pending]
                     [:execute :entity/inspect :pending]]
 :result-status :succeeded
 :final-status :succeeded
 :inspect-calls 0
 :valid true}
```

系统成功终结了一个没有执行 `inspect!` 的 inspection workflow。

#### 确定性反例 B：cancelled/revoked 后仍执行 inspection effect

规划 pending inspection 后撤销 Generation。Intent 已为 `cancelled`，Process 已为 `revoked`；再调用公开
`dispatch-intent!`：

```clojure
{:intent-before-dispatch :cancelled
 :process-status :revoked
 :dispatch-error :receipt/duplicate
 :inspect-calls 1
 :intent-after :cancelled
 :valid true}
```

错误发生在 `inspect!` 已调用之后，违反零 effect rejection。

#### 必须修复

1. 建立所有 dispatch/reconcile/replay/Supervisor 共享的 effect-entry gate；
2. gate 必须先验证 exact operation grammar、Intent 仅为 `pending/dispatched`、current Generation/
   Activation/Fence，以及 subject entity 仍为允许 inspection 的非终态；
3. `reconcile-intent!` 对 inspection 只能委托给 dedicated inspection executor，禁止 generic business
   `reconcile!`/`execute!`；
4. `cancelled`、`manual`、`succeeded`、`failed` 或 authority 已撤销的 inspection 必须零 Adapter 调用；
5. 增加 plan/reconcile、plan/revoke/dispatch、manual redispatch、并发 revoke 与 restart 测试，并断言所有
   非 live 轨迹的宿主调用计数为零。

### S12-3（P0）：strict EDN 不是 Adapter result grammar，非法 durable 结果可产生假成功或重复 effect

#### 结论

当前 Dispatcher 把“结果可以 durable 编码”近似为“结果在协议上合法”。这两个性质不同：`nil`、
`false`、空 map 和缺字段 map 都可能是 strict EDN，却不是合法 Receipt、release acknowledgment 或
reconciliation result。

release 路径把任何不显式标记为 `failed/conflict/unknown` 的 strict EDN 值当作成功；ordinary execute
路径则在 Adapter 已执行后才由 Receipt admission 拒绝 malformed map，Intent 保持 `dispatched`，再次
dispatch 可重复 effect。

#### 代码证据

- `src/ca/jhuo/cordure/dispatcher.clj:391-436` 的 release executor 只先验证 strict EDN，并把
  `:status` 不是 `failed/conflict/unknown` 的其余结果解释为 success；
- `src/ca/jhuo/cordure/dispatcher.clj:447-476` 的 ordinary executor 同样只做 strict EDN gate；durable 但
  malformed 的 Receipt 在 `record` 时才失败；
- `src/ca/jhuo/cordure/adapter.clj:20-34` 对 reconciliation 做了部分 normalization，但没有形成 Kernel-owned
  闭合返回 grammar，也没有为所有 operation 统一验证 required attribution。

#### 确定性反例 A：`nil` 被记录为 release 成功

release Adapter 的 `recover!` 返回 `nil`，且不删除真实外部资源：

```clojure
{:adapter-result nil
 :receipt-status :succeeded
 :receipt-result nil
 :lease-state :released
 :external-present true
 :adapter-calls 1
 :valid true}
```

Kernel 宣称 Lease 已 released，但外部资源仍在。这是 E3/E8 的直接反例。

#### 确定性反例 B：malformed durable Receipt 导致重复 ordinary effect

ordinary `execute!` 每次真实执行并返回 strict map `{:status :succeeded}`，缺失 Intent/operation/Receipt
attribution；`reconcile!` 返回 `:not-executed`。连续 dispatch 两次：

```clojure
{:adapter-calls 2
 :errors [:kernel/not-found :kernel/not-found]
 :intent-status :dispatched
 :receipt-count 0
 :manual nil
 :valid true}
```

表示层合法值绕过了“一次 effect 后必须 durable terminalize”的目标。

#### 必须修复

1. 为 `execute!`、`reconcile!`、`recover!`、`inspect!` 分别定义 Kernel-owned、闭合、版本化的 result
   grammar；
2. 在解释结果之前检查 status enum、required IDs、Intent/operation attribution、Receipt content ID、
   release subject 和 Recovery Token policy；
3. representation gate 只能作为 grammar gate 的前置条件，不能代替 protocol validation；
4. Adapter 已经 effect 后返回语义非法的 durable 值，必须以 closed evidence 一次性 durable Manual/block，
   restart 后不得重新执行；
5. 对 `nil`、`false`、空 map、unknown status、wrong Intent/op/Receipt ID、malformed reconciliation 和
   restart 建立跨所有 Adapter 的反例矩阵。

### S12-4（P1）：fresh-JVM ProcessAdapter inspection 会把仍存活的 OS Process 错报为 absent

#### 结论

ProcessAdapter 的 start reconciliation 能读取 durable marker 并恢复 Receipt，但 `inspect!` 只查询当前
JVM 的内存 `handles`。fresh-JVM adapter 没有旧 handle，因此即使 OS Process 仍存活，也返回 `nil`。
Supervisor 随后把 Process 标记为 `orphaned`。

现有 fresh-JVM 测试接受 `running` 或 `orphaned` 两种结果，并在 `finally` 中手工 kill 子进程，因而没有
验证 Kernel observation 与真实 OS 状态一致，也没有证明 Kernel 自己完成收敛。

#### 代码证据

- `src/ca/jhuo/cordure/adapter/process.clj:95-115` 的 `reconcile!` 能读取 marker 并重建 Receipt；
- `src/ca/jhuo/cordure/adapter/process.clj:154-157` 的 `inspect!` 仅查看 in-memory `handles`；
- `src/ca/jhuo/cordure/supervisor.clj:479-489` 把 false/nil observation 解释为 Process `orphaned`；
- `test/ca/jhuo/cordure_test.clj:8681-8693` 的 fresh-JVM 断言允许 `running` 或 `orphaned`，后续测试清理
  直接杀死进程，掩盖了错误 absent observation。

#### 确定性反例

在 `:process/marker-persisted` crash，使用 fresh ProcessAdapter 重启并运行 Supervisor：

```clojure
{:child-exit 73
 :process-status :orphaned
 :receipt-status :succeeded
 :supervisor-manual []
 :os-process-alive true
 :adapter-inspection-result nil}
```

Kernel 认为 Process orphaned，但真实 OS Process 仍存活。

#### 必须修复

1. durable inspection subject 必须携带足以 fresh-JVM 查询的进程身份，例如 PID、start instant 和
   operation ID；或由 Adapter 安全扫描经过认证的 marker；
2. 使用 `ProcessHandle` 重建观察时必须校验 PID 与 start instant，避免 PID reuse；
3. 只有经过验证的 absent 才能转为 orphaned；present 必须保持 running/present；conflict/unknown 必须
   durable Manualize，不能当作 absent；
4. fresh-JVM gate 必须断言 OS process alive 与 Kernel Process observation 一致；测试 `finally` 的宿主
   kill 只能做卫生清理，不能算协议收敛证据；
5. marker 的 trust、checksum、strict parsing 和目标 OS 行为还需纳入 R9。

### S12-5（P1）：构造型 Symbol/Keyword 仍破坏 Memory/File durable closure

#### 结论

当前 strict scalar gate 按 exact JVM class 接受 Symbol 和 Keyword，但同一 class 的值不一定能由当前
EDN printer/reader 往返。Clojure API 可以构造包含空格、空串、保留字或分隔符的 Symbol/Keyword；
它们打印出的文本会被读成另一值，或直接触发 reader error。

MemoryJournal 不经过文本 round-trip，因而接受；FileJournal 在 append/read 时失败，形成 backend
admission 分裂。

#### 代码证据

- `src/ca/jhuo/cordure/canonical.clj:97-107` 按 exact `clojure.lang.Symbol`/`Keyword` class 接受值；
- `src/ca/jhuo/cordure/canonical.clj:150-160` 只补充了 finite Double 等限制，没有验证 Symbol/Keyword
  token grammar 或完整 round-trip；
- `src/ca/jhuo/cordure/journal.clj:78-88` 的 FileJournal 会编码、读取再做 equality check，但 reader error
  可发生在 equality check 之前；
- `test/ca/jhuo/cordure_test.clj:8707-8721` 的 fixed-point property 只从固定 `gen/elements` 选择普通
  Symbol/Keyword，没有生成名称空间和任意 name。

#### 最小表示反例

```clojure
(symbol "a b")   ;; encode: "a b", read: a
(keyword "a b")  ;; encode: ":a b", read: :a
(symbol "")      ;; encode: "", read: nil
(keyword "")     ;; encode: ":", reader error
(symbol "nil")   ;; encode: "nil", read: nil
(symbol "true")  ;; encode: "true", read: true
```

#### 完整 Coordinator differential

以 `(symbol "a b")` 作为 command durable scalar：

```clojure
{:strict true
 :memory {:reply {:status :recorded}}
 :file {:error/type :java.lang.RuntimeException
        :message "Map literal must contain an even number of forms"}
 :memory-offset 5
 :file-offset 3
 :memory-valid true}
```

同一 command 在 MemoryJournal 已提交，在 FileJournal 以 raw reader exception 失败。

#### 必须修复

1. durable scalar domain 必须定义为 encoder/reader fixed-point，而不是只按 class 白名单；
2. 在任何 hashing、State lookup 或 backend append 前，集中验证 Symbol/Keyword token grammar，或执行
   canonical round-trip 并拒绝非固定点；
3. 生成器必须覆盖任意 namespace/name，包括空白、delimiter、`nil/true/false`、数字、空串、斜线和
   control characters；
4. Memory/File/checkpoint/restart 必须同受理或同拒绝，拒绝时两端 offset 均不变化；
5. File reader failure 必须投影为 closed error evidence，不能暴露 raw `RuntimeException` 造成 backend
   语义差异。

### S12-6（P1）：independent effect observable 丢弃 Process 与 Receipt ownership

#### 结论

独立 Journal fold 能处理 `:effect-receipt/claimed`，但最终 effect observable 不输出
`effect-receipt-owners`，也完全不输出 Processes。结果是：删除 claim event、修改 claim owner、修改
Process status/provenance，都可能不改变 oracle 比较结果。

也就是说，代码中存在 fold 分支不代表该分支已经进入 `≃P` 的可观察面；目前关于 Process owner
闭包的部分“独立 oracle 证据”是空洞的。

#### 代码证据

- `src/ca/jhuo/cordure/equivalence.clj:17-44` 的 event schema 包含 `:effect-receipt/claimed`，但没有
  Process event category；
- `src/ca/jhuo/cordure/equivalence.clj:277-278` 会把 claim 折叠进内部 state；
- `src/ca/jhuo/cordure/equivalence.clj:483-544` 的 final observable 输出 roots、intents、receipts、leases、
  grants 和 intent borrowers，却丢弃 `effect-receipt-owners`，也不输出 Processes；
- `src/ca/jhuo/cordure/equivalence.clj:546-594` 的 Kernel effect observable 同样省略 Processes 和 owner
  registry。

#### 确定性 mutation 反例

对一个正常成功的 Process start Journal，删除或修改 Receipt owner claim：

```clojure
{:claim-events 1
 :claim-owner {:owner/type :process
               :owner/id :s12-oracle-process}
 :remove-claim-detected false
 :mutate-owner-detected false
 :process-key-present false
 :authority-keys (:grants :intent-borrowers)}
```

owner event 的 mutation 没有进入 equivalence 判定。

#### 必须修复

1. effect observable 至少纳入 Processes、Process start provenance、`effect-receipt-owners` 和
   `consumed-acquisition-receipts`，或定义等价的 canonical ownership relation；
2. 独立实现 Process registered/status/provenance 与 Lease ownership event fold，禁止调用 Kernel fold；
3. 删除/修改 owner claim、Process ID/status/provenance、Process/Lease cross-type alias 的 mutation 必须
   全部被检测；
4. 以 Kernel State、独立 Journal fold 和真实外部 observation 三侧 differential 作为退出 Gate；
5. 在完成前，只能说 S11-6 的 Lease `:intent/manual -> :orphaned` 原始分支已关闭，不能声称 ownership
   oracle 已完整。

### S12-7（P1）：Recovery result publication failure 的 Manualization 使用了不可持久化宿主异常

#### 结论

Recovery effect 前 reservation/fuel 已 durable 预留，这是正确改进。但当 Adapter 已返回、结果发布
阶段失败时，catch 分支把一个新建的 `ExceptionInfo` 对象本身作为 `error-type` 传给
`record-terminal-manual!`。后者把该对象写入 manual reason，exact gate 以 raw handle 拒绝整个 command。

因此 reservation 仍为 `reserved`、没有 durable result/manual；再次执行会重新调用 Adapter。原有
“所有 Adapter exception 都投影为 closed evidence”的修复没有覆盖 publication failure 这一宿主异常
构造路径。

#### 代码证据

- `src/ca/jhuo/cordure/recovery.clj:104-113` 的 `record-terminal-manual!` 期待 durable `error-type`，并将其
  直接作为 reason 的组成部分；
- `src/ca/jhuo/cordure/recovery.clj:219-230` 的 result publication catch 把 `(ex-info ...)` 对象本身传入
  `error-type`。

#### 确定性反例

在 Adapter 已返回后，让 checkpoint hook 于 `:recovery/step-result` 的 `:command/validated` 阶段抛错：

```clojure
{:first-error :kernel/raw-handle
 :calls-after-first 1
 :reservation-after-first :reserved
 :result-after-first nil
 :total-adapter-calls 2
 :second-result [[:step {:status :recovered}]]
 :final-status :completed
 :valid true}
```

第二次调用 Adapter 证明 once-only 结论不成立。

#### 必须修复

1. publication semantic failure 只记录固定 keyword，例如 `:recovery/result-publication-failed`，以及
   closed constant evidence；
2. 若结果因 schema/admission 错误无法发布，必须原子消费或 fence reservation，并进入 durable
   Manual/block，之后零 Adapter redispatch；
3. 区分 Journal crash/outage 与语义 publication error：前者可用同一 idempotency reservation 查询/
   reconcile，后者必须终止而不能重做 effect；
4. 增加 pre-append validation error、append failure、checkpoint hook、restart 和调用计数测试。

## 4. 第十一次修复中确认有效的部分

本轮发现不应抹去已经获得的局部证据。以下原始反例可继续标记为关闭：

### 4.1 Receipt 的跨 Process/Lease consume-once

同一成功 Receipt 不能再先归属 Process、再归属 Lease，或反向复用；owner registry 的原始 alias 轨迹
已关闭。S12-1 是反方向的 owner uniqueness 缺口，不是该原反例复现。

### 4.2 成功 Process start 的单批原子 attachment

一旦 Receipt 进入成功提交，Receipt、claim、Process provenance 与 `running` 状态同批出现。第十一次
报告指出的 Receipt/link crash window 已关闭。S12-1 发生在提交前的 owner admission，S12-4 发生在
fresh-JVM observation，属于相邻性质。

### 4.3 正常 Supervisor inspection 专用执行

正常 Supervisor 计划和 dispatch 的 inspection 会调用 `inspect!`，不会调用业务 `execute!`。S12-2
针对的是公开 generic reconcile 与 terminal/revoked redispatch，原正常路径回归仍有效。

### 4.4 hostile inspection ID 的 lookup-before-gate 原反例

inspection ID 已在 State lookup/hash 前 exact gate；原 hostile ID 无求值/零事件测试通过。S12-2 是
合法 ID 但 stale authority/status 的 effect-entry 问题。

### 4.5 Float、NaN 与无穷

Float、NaN 和正负无穷已被 durable scalar gate 拒绝，原 Memory/File differential 关闭。S12-5 说明
Symbol/Keyword class 内仍有非 fixed-point 值，不能外推为整个 scalar domain 已闭合。

### 4.6 hostile Adapter exception 与 Lease manual fold

Adapter 自身抛出携带 raw `ex-data` 的异常时，当前代码会产生 closed failed evidence，同一 Intent 不重复
effect；独立 fold 也已实现 Lease release `:intent/manual -> :orphaned`。S12-3 是 durable malformed return，
S12-7 是 effect 后 publication catch，S12-6 是更广的 ownership observable 缺口。

## 5. Gate 状态矩阵

| Gate | 第十一次修复的窄义证据 | 第十二次相邻反例 | 当前判定 |
|---|---|---|---|
| S10-1 Process provenance/owner | Receipt 跨 Process/Lease consume-once；成功 start 单批 attachment | S12-1 同 owner 多 live start Intent；S12-4 fresh-JVM false absent | **整体打开；原窄义关闭** |
| S10-2 inspection | 正常 Supervisor 只调用 `inspect!`；hostile ID 先 gate | S12-2 generic reconcile 与 terminal/revoked dispatch 在 effect 前未拒绝 | **整体打开；原窄义关闭** |
| S10-3 active Production abort | active Production 仍不能进入 Candidate abort | 未发现相反证据 | **保持关闭** |
| S10-4 durable representation | Float、NaN、正负无穷、Cons/Unicode 原反例关闭 | S12-5 constructed Symbol/Keyword 导致 Memory/File 分裂 | **整体打开；原窄义关闭** |
| S10-5 invalid result/once-only | hostile Adapter exception closed；普通 non-strict return Manualize；Lease manual fold 已补齐 | S12-3 durable malformed protocol；S12-7 publication failure 重做 effect | **整体打开；原窄义关闭** |
| S11-6 independent oracle | Lease `:intent/manual -> :orphaned` mutation 已可检测 | S12-6 Process/Receipt ownership 未进入 observable | **更广 oracle Gate 打开** |

因此不能把 S10-1、S10-2、S10-4、S10-5 写成无条件关闭；准确表述应是“指定原反例已关闭，
第十二轮邻接 Gate 待修复”。

## 6. 对论文“同等效果”目标的影响

当前发现不是“未继承论文全部形式定理”的范围差异，而是已选 equivalence contract 本身仍有可执行
反例：

| 证明目标 | 受影响发现 | 影响 |
|---|---|---|
| E1 状态保持 | S12-1、S12-5 | `valid-state?` 接受已产生无 owner 外部 effect 的状态；backend 对同一 durable command 的 admission 不一致 |
| E2 重建精确性 | S12-5、S12-6 | Memory/File Journal 轨迹分裂；independent observable 无法重建并比较完整 ownership |
| E3 终态恢复 | S12-1、S12-3、S12-4 | 外部资源可无 owner、假 released，或 live OS Process 被误判为 absent/orphaned |
| E5 解析一致性 | S12-2、S12-5 | stale Generation/Fence 的 inspection 仍 effect；durable scalar 的解析结果依赖 backend |
| E6 明确终止 | S12-3、S12-7 | malformed durable result 与 result publication failure 可以重复执行 Adapter |
| E7 静止态规范形 | S12-5、S12-6 | 不同 Journal backend、Kernel State 与独立 oracle 不能保证同一可观察规范形 |
| E8 边界恢复 | S12-1～S12-4、S12-7 | authority/schema/真实外部 observation 未在每个 effect 边界闭合 |

S10-3 的局部关闭和现有绿色回归仍是有效进展，但不足以支持“已达到论文同等效果”或“本地实现项
已全部关闭”。R9/L5 也不是当前仅剩工作；在进入独立 L5 前，至少必须先关闭本文七项本地确定性
Gate。

## 7. 建议修复顺序

### 第一阶段：立即阻断错误或未授权 effect（P0）

1. **S12-1 owner-side Process start reservation**
   - 先建立 `Process -> unique live start Intent` 的 durable admission；
   - effect 前复核 owner binding、状态和 current Fence；
   - 用外部调用计数证明第二个 start 为零 effect。
2. **S12-2 inspection 统一 effect gateway**
   - 合并 dispatch/reconcile/replay/Supervisor 的状态与 authority gate；
   - inspection 禁止进入 generic business adapter path；
   - terminal/revoked/manual Intent 必须零 effect。
3. **S12-3 Adapter closed result grammar**
   - 为每个 method/operation 建立闭合 schema；
   - malformed durable return 在一次 effect 后 durable Manual/block；
   - release 不得用“不是失败即成功”的开放解释。

### 第二阶段：恢复 durable 与观测闭包（P1）

4. **S12-4 ProcessAdapter fresh-JVM observation**
   - 持久化并认证可重建的 OS Process identity；
   - present/absent/conflict/unknown 分流；
   - 真实 OS 状态必须进入 Gate。
5. **S12-5 durable scalar fixed-point domain**
   - 收紧 Symbol/Keyword grammar；
   - arbitrary-name property + Memory/File/checkpoint/restart differential。
6. **S12-6 independent observable completeness**
   - 加入 Processes 与 Receipt/Lease ownership；
   - 建立删除、替换、cross-type alias mutation tests。
7. **S12-7 Recovery publication terminalization**
   - raw exception 改为固定 closed evidence；
   - semantic publication failure 消费 reservation 并 durable terminalize；
   - crash/outage 使用同一 reservation reconcile，不能直接重复 effect。

完成上述本地 Gate 后，再执行 R9 目标 Adapter/容器/跨进程 writer fencing 验收和未参与实现者 L5。

## 8. 建议新增的反例测试

至少新增以下确定性测试，并确保测试名称表达安全性质而非具体实现：

```text
process-owner-admits-only-one-live-start-intent-before-effect
second-process-start-intent-is-zero-effect-under-concurrency-and-restart
pending-inspection-reconcile-never-calls-business-adapter
cancelled-or-revoked-inspection-is-zero-adapter
release-nil-or-unknown-result-manualizes-without-false-success
malformed-durable-receipt-terminalizes-without-repeat
fresh-jvm-process-inspection-uses-persisted-process-identity
constructed-symbol-keyword-have-identical-memory-file-admission
effect-oracle-detects-process-and-receipt-owner-mutations
recovery-publication-failure-uses-closed-manual-evidence-once
```

每类测试应同时断言：

- Journal append 前拒绝时 offset 不变；
- effect 后失败时存在 durable terminal/manual evidence；
- restart 后 Adapter 调用计数不增加，除非协议明确进入同 reservation reconcile；
- Kernel State、independent Journal fold 和真实外部 observation 三侧一致；
- `valid-state?` 不能把无 owner effect、假 release 或 false absence 判为合法收敛；
- MemoryJournal 和 FileJournal 对同一 command 同受理或同拒绝。

## 9. 独立验证结果

### 9.1 第十一次定向回归

第十一次修复新增的九个定向 test vars 已独立执行，进程退出码为 0。它们确认原始 Receipt alias、
atomic Process attachment、正常 inspection、hostile ID、Float/NaN、hostile exception 和 Lease manual fold
路径没有回归。

### 9.2 完整 CI、JAR 与 lint

- `clojure -T:build ci`：退出码 0，JAR 构建成功；
- 实施记录报告为 206 tests、1893 assertions、0 failures / 0 errors；本次 runner 的成功输出未再次打印
  汇总计数，因此本文把 206/1893 标记为“实施记录值”，不冒充独立计数；
- JAR `unzip -t`：未发现 archive error；
- `clj-kondo`：0 error、0 warning；
- `git diff --check`：通过。

### 9.3 soak 100

```clojure
{:max-live {:obligations 2
            :generations 2
            :roots 2
            :pending-intents 0
            :manual 0
            :blobs 2
            :outbox 0
            :borrowers 1
            :processes 0
            :retained-generations 0}
 :performance {:elapsed-ms 87753.273259
               :ms-per-iteration 877.5327325899999}
 :valid-state? true
 :journal/offset 1304
 :iterations 100
 :final-live {:obligations 0
              :generations 1
              :roots 1
              :pending-intents 0
              :manual 0
              :blobs 1
              :outbox 0
              :borrowers 0
              :processes 0
              :retained-generations 0}
 :validation/report-id
 "validation-report:sha256:28c6bc4dd8ea387aefa56924532dfe757deec4dcdecbc1dbd6cd83fcaad89348"
 :quiescent? true}
```

### 9.4 chaos 100

seed：`20260818`

```clojure
{:max-live {:obligations 2
            :generations 2
            :roots 2
            :pending-intents 0
            :manual 0
            :blobs 2
            :outbox 1
            :borrowers 1
            :processes 1
            :retained-generations 0}
 :final-non-released-generations 1
 :performance {:elapsed-ms 184032.432879
               :ms-per-iteration 1840.32432879}
 :valid-state? true
 :counters {:candidate-failures 14
            :cutovers 86
            :rollbacks 17
            :logical-timeouts 29
            :coordinator-restarts 9
            :worker-crashes 7
            :provider-failures 5}
 :seed 20260818
 :manual-count 0
 :journal/offset 1762
 :iterations 100
 :final-live {:obligations 0
              :generations 1
              :roots 1
              :pending-intents 0
              :manual 0
              :blobs 1
              :outbox 0
              :borrowers 0
              :processes 0
              :retained-generations 0}
 :validation/report-id
 "validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43"
 :quiescent? true}
```

soak/chaos 均 valid 且 quiescent，是重要回归证据；但它们的 generator 没有生成同 owner 双 start、
terminal inspection redispatch、strict-but-malformed result、constructed Symbol/Keyword、fresh-JVM live OS
inspection、oracle owner mutation 或 Recovery publication failure，因此不能推翻本文反例。

## 10. 退出条件

本文七项只有在下列证据同时具备时才可关闭：

1. S12-1～S12-7 的最小反例全部由测试先复现、修复后转绿；
2. 所有 effect 入口在 Adapter 调用前共享 current authority/status/schema gate；
3. 同一 Process 无法拥有两个 live start Intent，串行、并发和 restart 都是零第二 effect；
4. Adapter 每种方法均有 closed result grammar，strict EDN 不再被当作协议充分条件；
5. fresh-JVM Process observation 与真实 OS Process 状态一致，且无需测试 harness 才完成资源收敛；
6. 任意 admitted durable scalar 都满足 canonical encode/read fixed-point，所有 Journal backend 同受理/
   同拒绝；
7. independent effect observable 能检测 Process、Receipt owner、Lease owner 和 cross-type mutation；
8. Recovery result publication 的每个 crash/error prefix 都不会重复 physical effect；
9. `valid-state?` 增加相应反向闭包，不能接受已知无 owner/假 release 状态；
10. 完整 CI、JAR、lint、soak、chaos 和 `git diff --check` 继续通过；
11. 证明义务、refinement、假设账本和实施状态明确同步“局部关闭”与剩余假设；
12. 最后完成 R9 目标环境验收和未参与实现者 L5 复核。

任何一项缺失，都只能标记为“实施者本地条件化关闭”或“原始窄义反例已修复”，不能声明项目已
达到论文同等效果。

## 11. 最终判定

第十一次修复是实质性进展：跨 Process/Lease Receipt reuse、成功 start attachment crash window、正常
inspection replay、hostile inspection ID、Float/NaN、hostile Adapter exception 和 Lease manual fold 的
指定反例都有相应实现和绿色回归；完整 CI、JAR、lint、soak 与 chaos 也继续通过。

但本轮仍确定性复现三个 P0：同 owner 双 start 在冲突前产生无 owner 外部 effect；inspection 可经 generic
reconcile 或 terminal redispatch 绕过 live authority gate；strict-but-malformed Adapter result 可制造假
release 或重复 ordinary effect。另有四个 P1：fresh-JVM Process false absence、constructed Symbol/Keyword
backend 分裂、ownership oracle 盲区，以及 Recovery publication failure 重复 effect。

所以，截至本代码基线：

> **第十二次复核未通过。S10-3 保持关闭；S10-1、S10-2、S10-4、S10-5 只保留原始窄义轨迹的关闭
> 结论，整体 Gate 仍打开。项目仍是面向论文同等效果的实现原型，不能声明已达到论文同等效果，
> 也不能把 R9/L5 视为唯一剩余工作。**

本文仅新增复核报告，没有修改源代码、测试或既有实施/证明文档；当前工作树中的其他修改仍属于
实施者，并保持未提交状态。

## 12. 实施者修复记录（2026-08-18）

S12-1～S12-7 已按本文退出门实施；以下是实施者本地条件化关闭，不构成未参与实现者 L5：

- `:intent/create` 与 `:process/start-reserved` 同批建立唯一 Process start reservation；第二个同 owner
  Intent 在串行、并发和 restart 中均于 effect 前拒绝。effect-entry 与 Receipt admission 都重新核对
  Process `starting`、reservation、Generation/Activation/Fence；
- Dispatcher 的 dispatch/reconcile 共用 status/authority gate。inspection pending reconcile 只调用
  `inspect!`；revoked/cancelled/manual/terminal inspection 均零 Adapter 调用。Outbox durable Manual query
  保留为显式、owner-bound 的只读 reconcile，不扩大 inspection authority；
- Adapter 边界新增 execute/reconcile/recover/inspect closed result grammar。execute Receipt 先验证 Intent/
  operation attribution、content ID、status，再运行 Kernel pure admission；malformed durable return 一次
  effect 后 durable Manual/block，restart 不重复。Journal append crash 与 semantic admission failure 分流；
- ProcessAdapter fresh-JVM inspection 扫描 strict marker，读取 PID + start instant，并用 `ProcessHandle`
  检测 live、verified absent 与 PID reuse；marker 不足时返回 unknown，而不是 false absent；
- Symbol/Keyword durable admission 改为 canonical encode/read equality fixed point；arbitrary namespace/name
  property 与 Memory/File zero-offset rejection 覆盖构造型反例；
- independent effect fold 新增 Process registered/reserved/status/provenance，并把
  `effect-receipt-owners`、`consumed-acquisition-receipts` 与 Processes 纳入最终 observable。删除/修改 claim、
  owner、Process status 的 mutation 均被检测；
- Recovery result publication failure 只记录固定 `:recovery/result-publication-failed`，durable Manualize
  并清空 reservation；第二次执行 Adapter 调用计数不增加。

新增长期 Gate 包括：Process owner reservation 的串行/并发/restart、inspection pending reconcile 与 revoke、
release nil 和 malformed Receipt once-only、四类 result grammar matrix、fresh-JVM live OS Process、构造型及
生成式 Symbol/Keyword、ownership oracle mutation、Recovery publication checkpoint failure。原有 Managed
Process fresh-JVM matrix 也收紧为 marker 存在后 Kernel 必须观察为 `running`，不再接受 false orphan。

最终验证：

```text
clojure -T:build ci
Ran 215 tests containing 1992 assertions.
0 failures, 0 errors.

JAR: target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar
unzip -t: no errors

clj-kondo --lint src test reference-paper-model/src
0 errors, 0 warnings

git diff --check
passed
```

soak 100：`valid-state? true`、`quiescent? true`、offset 1304，最终
obligation/pending/manual/borrower/process 为 `0/0/0/0/0`，report
`validation-report:sha256:28c6bc4dd8ea387aefa56924532dfe757deec4dcdecbc1dbd6cd83fcaad89348`。

chaos 100（seed `20260818`）：`valid-state? true`、`quiescent? true`、offset 1762，最终上述集合仍全部为
0，report `validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43`。

因此 S12-1～S12-7 恢复为实施者本地条件化关闭；S10-3 保持关闭，S10-1、S10-2、S10-4、S10-5
在覆盖本轮相邻反例后恢复为本地 Gate 关闭。R9、跨进程 writer fencing、真实目标 Adapter/容器、Process
marker trust/目标 OS 证据与未参与实现者 L5 仍 pending。项目发布声明继续限定为“面向论文同等效果的
实现原型”。
