# Cordure v0.3 第十五次修复后代码复核报告

状态：**未通过。第十四次报告要求的十四条命名反例全部通过，完整 CI、JAR、lint、
soak 100 和 chaos 100 也继续通过；但相邻状态空间仍存在三个 P0、三个 P1 确定性
反例。S14-2、S14-3、S14-7 可保留原始窄义 Gate 的关闭结论；S14-1、S14-4、
S14-6 的整体性质重新打开，S14-5 仅能保留严格 UTF-8/canonical-byte 窄 Gate，
不能外推为完整 Journal replay admission 已闭合。R9 目标环境验收和未参与实现者 L5
仍 pending，但不是当前唯一阻塞项。**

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
- [第十四次修复后复核报告](code-review-follow-up-v0.3-round-14.zh.md)
- [修复任务 v0.3](code-review-remediation-tasks-v0.3.zh.md)

> 本文复核第十四次报告末尾“实施者修复记录”及其对应代码。第十四次报告和实施
> 记录保留为历史证据；当前独立复核判定以本文为准。本文只新增复核报告，不修改
> 源代码、测试或既有证明/状态文档，也不构成未参与实现者 L5 签署。

## 1. 总体结论

第十四轮修复确实关闭了报告中列出的原始反例：

- Process 部分失败 Receipt 已能携带 `:effect/status`、external-ref、result 和 Recovery token，
  并建立 Receipt owner、Process provenance 与后续 stop Recovery；
- inspection 已保留完整闭合结果，Supervisor 按显式 `:inspection/status` 分支，并对 Process
  external-ref、PID、start instant、alive 和 identity 执行校验；
- Process marker 已升级到 canonical v2，绑定完整 Process subject；原 stale owner/Fence/
  Generation marker 不能再被当前 subject 接纳；
- late-command Recovery 不再只依赖 `(name command-id)`，命名空间不同的 Command 已具有
  不同 Recovery ID，并建立 Command/Recovery 双向关系；
- FileJournal frame 与 checkpoint 的原始字节已经执行严格 UTF-8、strict EDN 和 canonical
  byte equality；
- Process task history 已收回 Kernel-owned 状态，公开 audit 不能伪造保留 task observable；
- Recovery runner 已覆盖本地承诺的 hostile `Throwable`，异常路径能消费 reservation 并持久
  Manualize；
- 第十四次报告要求的十四条命名反例共 63 个断言全部通过。

因此，本文保留“第十四次报告指出的十四条原始窄义反例已经修复”这一局部结论。

但是，将检查面扩展到普通 Intent 的部分效果、Process Recovery token 的实际 Adapter payload、
已知存活外部对象对应的 `orphaned` 终态、late-command token 归一化后的 durable preimage、
Process task 的公开命令 grammar，以及 FileJournal 的批次结构重放后，仍可构造六类确定性
反例：

1. 非 Process 的普通 Intent 可以返回完全符合 v2 grammar 的 `:possibly-applied` Receipt，
   Kernel 接受真实 external-ref 和 Recovery token，却不建立 owner、Recovery、obligation 或 Manual；
2. Process Receipt 可以把 external-ref 绑定对象 A，而 Recovery token payload 指向对象 B；stop
   实际回收 B 后，Kernel 仍把 A 对应的 Process 标记为 `stopped`；
3. 一致的 Process 部分失败 Receipt 会把 Process 置为 `orphaned`；该状态被视为 terminal，
   Supervisor、pending-obligations 和 validation live count 均跳过它，真实外部对象仍存活时
   `quiescent?` 仍为 true；
4. late-command Recovery ID 使用调用方原始 token 计算，但 Kernel 持久化的是归一化 token；
   durable preimage 不能重算现有 ID，同一 late result 的第二次投递也不再幂等；
5. Kernel 允许同一 Process task 重复 begin，并允许 `nil` task ID；独立 fold 拒绝前者，而
   后者可把 Process 留在无法 complete、无法正常 stop 的 `draining` 状态；
6. FileJournal replay 只校验 canonical bytes、frame checksum、batch hash 和相邻 offset，未校验
   `offset/to` 与事件数、首 offset、request-key 唯一性和跨批 event ID 唯一性，因此可加载
   正常 Journal API 不可能产生的历史。

前三项允许无 continuation 的真实外部效果、回收错误对象或在已知资源仍存活时声明静止，属于
发布阻断级 P0。后三项分别破坏 durable content identity、Kernel/oracle 语法一致性和
crash/replay 前缀闭包，属于 P1。所有反例均可在本地确定性重现，不依赖目标云环境。

截至当前基线，项目级结论仍应限定为：

> 面向论文同等效果的实现原型；尚未成为已验证的替代内核。

## 2. 复核方法与证据边界

本轮继续按 MU（Minimum Update）原则审查：只接受源码、Journal/State、真实或模拟外部效果、
独立 fold 和可重复执行结果实际强制的结论，不把“指定测试通过”提升为“更一般性质已经证明”。

本轮区分以下命题：

- “Process 部分失败已经闭合”不等于“结果协议允许的所有部分效果都具有 owner/Recovery”；
- “Recovery token 顶层 authority 来自可信 Receipt”不等于 Adapter 实际消费的 payload 也命名
  同一个物理对象；
- “`orphaned` 是 Kernel terminal status”不等于已知存活且可恢复的外部效果已经安全终结；
- “Recovery ID 对原始输入内容寻址”不等于它对最终持久化、归一化后的 authoritative preimage
  形成 fixed point；
- “task terminal history 由 Kernel 持有”不等于 task begin 命令与独立 fold 使用相同的因果 grammar；
- “frame/checkpoint bytes 已 canonical”不等于 Journal batch 的 offset、request 和 event identity
  结构也已经验证；
- CI、soak 和 chaos 通过只约束其生成器覆盖的轨迹，不能反驳显式相邻反例。

本轮权衡了三个假设：

- H1：S14-1～S14-7 的整体性质已经闭合；
- H2：十四条命名 Gate 已关闭，但相邻合法输入/状态仍存在未建模缺口；
- H3：新反例全部位于 R9、恶意同 JVM 或目标环境故障范围，不能否定本地 Gate。

源码和确定性执行结果支持 H2。H3 不能解释这些反例：它们分别通过正常可信 Dispatcher、
公开 Coordinator/Application 命令，或项目主动支持的 FileJournal restart 边界进入；不需要伪造
Dispatcher capability、夺取 writer authority，也不依赖目标环境特有行为。

六个反例存在性的判断置信度约为 0.99（doxa，computed carefully）。这不是状态空间穷尽证明，
也不声称未列出的路径一定安全。仓库指令要求满足条件时使用 `$consult-expert`，但当前执行环境
没有提供该 skill/tool；因此本文不包含外部专家背书，不能替代 R9 或未参与实现者 L5。

## 3. 发现项

### S15-1（P0）：普通 `:possibly-applied` Receipt 没有通用效果闭包

#### 结论

execute result v2 的失败 grammar 对所有操作开放 `:possibly-applied`，并要求 external-ref、result
和 Recovery token。但是 Receipt admission 只有在 Intent 存在 Process `effect-owner` 时才执行
部分效果的 owner/provenance/continuation 逻辑。普通无 owner Intent 的同类 Receipt 会被记录为
可信终态，外部效果和 token 留在 Receipt 中，却没有任何 Recovery entity、owner、pending
obligation 或 Manual。

这意味着协议的效果代数比 Kernel 的闭包代数更宽：Adapter 可以诚实报告“不确定但可能已生效”，
Kernel 却把它降格成普通失败事实。

#### 代码证据

- `src/ca/jhuo/cordure/adapter.clj:89-124` 的 execute result grammar 一般性允许
  `:failed + :possibly-applied`；
- `src/ca/jhuo/cordure/kernel.clj:1494-1499` 只在 `:effect/owner` 为 Process 时找到 owner；
- `src/ca/jhuo/cordure/kernel.clj:1544-1562` 的失败效果校验被 `(and effect-owner ...)` 包围；
- `src/ca/jhuo/cordure/kernel.clj:1593-1637` 也只为该 Process owner 建立 provenance 和状态延续。

#### 确定性反例

普通 `:mock/write` Intent 返回 exact v2、content-addressed、subject-bound 的
`:failed/:possibly-applied` Receipt：

```clojure
{:receipt-status :failed
 :effect-status :possibly-applied
 :intent-status :failed
 :external #{"s15-ordinary-partial"}
 :recoveries nil
 :owner nil
 :manual nil
 :valid true}
```

#### 必须修复

二选一并在架构文档中明确：

1. 若普通 Intent 不支持部分效果，则在 Adapter result admission 和 Kernel Receipt admission
   同时拒绝无 durable owner 的 `:possibly-applied`；或
2. 引入通用 Kernel-owned effect subject，任何 `:possibly-applied` Receipt 都必须在同批建立
   unique owner、Recovery/Manual continuation 和 pending obligation。

无论采用哪种设计，都应加入不变量：

```text
trusted Receipt reports possibly-applied
=> exactly one durable effect owner
=> exactly one live Recovery or durable Manual terminal
```

### S15-2（P0）：Process Recovery token payload 可以命名错误物理对象

#### 结论

Process start provenance 从 Receipt 复制 external-ref 与 Recovery token，但没有验证 token payload
中的 `:external-ref`、`:process/identity` 与 Receipt result/Process subject 双向一致。Receipt admission
对 token 只要求 Catalog/runtime/handler/version pin；Recovery plan 归一化顶层
`:resource/external-ref`，却保留原 payload。`process-token-authorized?` 也只比较归一化后的顶层字段。

真实 Process Adapter 的 `recover!` 使用的是 `token[:payload][:external-ref]` 和
`token[:payload][:process/identity]`，不是顶层归一化字段。因此 Receipt 可以记录对象 A，token
payload 指向对象 B；Kernel authority 检查通过，Adapter 回收 B，Kernel 最终把 A 对应 Process
标记为 stopped。

#### 代码证据

- `src/ca/jhuo/cordure/kernel.clj:918-934` 构造 provenance 时只是并列复制 Receipt external-ref
  和原 token；
- `src/ca/jhuo/cordure/kernel.clj:960-978` 的 `process-token-authorized?` 未检查 token payload；
- `src/ca/jhuo/cordure/kernel.clj:1563-1575` 的 Receipt token admission 未检查 adapter、token ID、
  payload external-ref 或 Process identity 的对象语义；
- `src/ca/jhuo/cordure/kernel.clj:1170-1208` 为 Recovery token 添加顶层 authority，但未重写或
  闭合实际 handler payload；
- `src/ca/jhuo/cordure/adapter/process.clj:218-240` 的 Process recovery 实际读取 payload。

#### 确定性反例

```clojure
{:receipt-status :failed
 :process-before :orphaned
 :payload-target "s15-wrong-target"
 :recorded-ref "s15-real-process"
 :recover-calls ["s15-wrong-target"]
 :external-after #{"s15-real-process"}
 :process-after :stopped
 :valid true}
```

#### 必须修复

1. 为 Process execute/reconcile Receipt 建立 operation-specific exact validator；
2. 强制 Receipt external-ref、result `:process/identity`、token payload external-ref/identity、
   marker subject、Process owner 和当前 Intent subject 全部双向一致；
3. token 的 adapter、handler、recovery ID 和 payload schema 必须在 Receipt admission 时验证，
   不能等到 effect 执行时才解释；
4. `process-token-authorized?` 必须验证 Adapter 真正消费的完整 token subject；
5. stop 只有在 Recovery terminal evidence 明确对应同一 Process external identity 时才能写 stopped。

### S15-3（P0）：已知可能存活的 `orphaned` Process 被错误计为静止

#### 结论

部分生效 Process Receipt 会把 Process 从 `starting` 转为 `orphaned`，并持久化 external-ref 和
Recovery provenance。但 `orphaned` 同时被列入通用 terminal statuses、从 Process pending
obligations 中排除、从 validation live-process 统计中排除，Supervisor 也不再处理它。状态演化还会
在进入 `orphaned` 时释放 Process borrower。

因此系统明确知道“这个外部对象可能已经存在，而且有恢复 token”，却可以同时声称：没有 pending
obligation、没有 Manual、borrower 已释放、系统 quiescent。

#### 代码证据

- `src/ca/jhuo/cordure/kernel.clj:1628-1637` 将部分生效 Process 转为 `orphaned`；
- `src/ca/jhuo/cordure/kernel.clj:4313-4314` 在 `orphaned` 时释放 Process borrower；
- `src/ca/jhuo/cordure/progress.clj:6-9` 将 `orphaned` 视为 terminal；
- `src/ca/jhuo/cordure/progress.clj:44-47` 的 Process obligation 不包含 `orphaned`；
- `src/ca/jhuo/cordure/supervisor.clj:482` 跳过 `orphaned` Process；
- `src/ca/jhuo/cordure/validation.clj:69-71` 不把 `orphaned` 计为 live Process。

#### 确定性反例

```clojure
{:process-status :orphaned
 :external #{"s15-quiescent-live"}
 :pending-obligations []
 :quiescent true
 :borrower-status :released
 :manual nil
 :valid true}
```

第十四轮命名测试本身也先观察到 external object 仍存在、Process 为 orphaned，然后由测试代码
显式调用 stop 才完成清理；Supervisor 并不会自动推进该状态。

#### 必须修复

1. 区分“inspection 已确认外部对象不存在”的 orphan 与“possibly-applied/cleanup-required”；
2. cleanup-required 状态必须保留 borrower 和 pending obligation，并由 Supervisor 自动推进
   trusted Recovery；
3. Adapter unavailable、结果不确定或 Recovery 失败必须进入 durable Manual，包含固定 evidence、
   可执行 action 和当前 authority；
4. 只有 Recovery completed、inspection absent 或 durable Manual takeover 可以解除 live obligation；
5. `quiescent?`、validation live counts、independent fold 和 soak/chaos resource oracle 必须使用
   同一终结判据。

### S15-4（P1）：late-command Recovery content ID 对 durable preimage 不闭合

#### 结论

Application 在调用 admission 前，用 command-result 中的原始 token 构造 semantic map 并计算
late Recovery ID。Kernel admission 随后为该 token 补入 Receipt、Intent、operation、Generation、
Activation、domain、Fence、resource external-ref、token ID 和 payload idempotency key。持久化
Recovery 因而不再是原 ID 的 preimage。

第二次投递相同 late result 时，Application 仍用原 token 构造请求，并通过
`same-late-recovery?` 与已归一化的 durable Recovery 比较。两者不相等，于是重复投递抛
`:recovery/late-identity-conflict`，而不是幂等返回已有完成事实。

#### 代码证据

- `src/ca/jhuo/cordure/application.clj:13-27` 在 admission 前对原始 token 计算 ID；
- `src/ca/jhuo/cordure/application.clj:29-35` 直接比较 requested/stored token maps；
- `src/ca/jhuo/cordure/application.clj:96-117` 将该比较用于重复 late delivery；
- `src/ca/jhuo/cordure/kernel.clj:1133-1208` 持久化前归一化 token。

#### 确定性反例

```clojure
{:stored-id
 "late-command-recovery:sha256:ce8067..."
 :recomputed-from-durable-preimage
 "late-command-recovery:sha256:9125ed..."
 :content-address-closed? false}
```

重复投递：

```clojure
{:receipt-token-normalized? false
 :stored-token-normalized? true
 :duplicate-error :recovery/late-identity-conflict
 :recovery-status :completed}
```

#### 必须修复

1. 只在 authority-first 归一化完成后，由 Kernel 对唯一 authoritative preimage 计算 Recovery ID；或
2. 将原始 admission preimage 作为 immutable durable 字段保存，并明确 ID 永远只对该字段寻址；
3. `same-late-recovery?` 比较同一种 canonical representation，不能比较 raw 与 normalized token；
4. 同一 late result 重复投递必须零 Adapter 调用、零新事件或返回同一 durable completed fact；
5. 增加 restart 后 duplicate delivery 和 content-id fixed-point Gate。

### S15-5（P1）：Process task 的 Kernel grammar 与独立 fold 不一致

#### 结论

`:process/task-begin` 只要求 Process 为 running，不检查 task ID 非空，也不检查该 task 是否已经
处于 in-flight。State evolve 使用 set，因此重复 begin 在 Kernel State 中表面幂等，但 Journal
包含两条 begun event；独立 fold 明确把第二条视为非法因果轨迹。

`nil` task ID 更严重：begin 可以成功并把 nil 放入 in-flight；complete/cancel 生成 terminal history
后会触发 State invariant，命令无法提交。stop 又先把 running Process 改为 draining，再检查
in-flight，于是抛错后 Process 留在 draining 且 nil task 无法正常终结。

#### 代码证据

- `src/ca/jhuo/cordure/kernel.clj:3054-3061` 的 task begin 缺少 ID 和重复检查；
- `src/ca/jhuo/cordure/kernel.clj:4316-4318` 通过 set 吸收重复 begin；
- `src/ca/jhuo/cordure/kernel.clj:4810-4817` 只在 terminal history 中拒绝 nil task ID；
- `src/ca/jhuo/cordure/equivalence.clj:387-399` 的独立 fold 拒绝重复 begin；
- `src/ca/jhuo/cordure/lifecycle.clj:785-790` 在检查 in-flight 之前先进入 drain。

#### 确定性反例

重复 begin：

```clojure
{:begin-events 2
 :in-flight #{:same-task}
 :valid true
 :oracle-error :equivalence/invalid-process-task-trace}
```

nil task：

```clojure
{:in-flight-after-begin #{nil}
 :valid-after-begin true
 :complete-error :kernel/invariant-violation
 :stop-error :process/in-flight
 :final-status :draining
 :final-in-flight #{nil}
 :valid-final true}
```

#### 必须修复

1. task ID 在任何 State lookup、hash 或 event 构造前执行 exact、non-nil admission；
2. Kernel decide 在 append 前拒绝重复 active begin；
3. Kernel command grammar、State evolve、invariant 和 independent fold 共享同一因果规则；
4. stop 的 in-flight admission 必须发生在不可逆状态切换之前，或将 drain+拒绝建模为可恢复工作流；
5. 增加 duplicate/nil/restart/interleaving 的公开 Coordinator Gate。

### S15-6（P1）：FileJournal replay 接受 API 不可能产生的批次历史

#### 结论

写入路径 `append-to-state` 会根据实际事件数生成 offset，并维护 request-key 和 event ID 唯一集合；
但是 FileJournal replay 的 `valid-batch?` 只验证 batch hash。loader 只检查后一批
`:offset/from` 等于前一批 `:offset/to`，不验证：

- `offset/to = offset/from + count(events)`；
- 首批 offset 与 checkpoint/起始 anchor 相符；
- `expected-offset` 与 `offset/from` 相符；
- request-key 在跨批次中唯一；
- event ID 在批内、跨批中唯一；
- batch exact schema/ID 与 append 路径一致。

因为 frame checksum 和 batch hash 都是非密钥内容校验，只要重新计算即可构造 canonical、checksum
正确但结构不可能的持久历史。loader 会接受并从最后一个声明的 `offset/to` 建立 Journal state。

#### 代码证据

- `src/ca/jhuo/cordure/journal.clj:21-31` 的 `valid-batch?` 只重算 hash；
- `src/ca/jhuo/cordure/journal.clj:33-59` 的正常 append 才执行 offset/request/event ID 约束；
- `src/ca/jhuo/cordure/journal.clj:94-103` 完成 canonical bytes/checksum/hash 校验；
- `src/ca/jhuo/cordure/journal.clj:105-123` 的 loader 未复用 append 结构验证。

#### 确定性反例

零事件但声明跳到 offset 999：

```clojure
{:events 0
 :expected-to 0
 :declared-to 999
 :loaded-offset 999
 :loaded-count 1}
```

两个具有相同 request-key 的合法 canonical frame：

```clojure
{:loaded-batches 2
 :journal-offset 2
 :request-points-to {:offset/from 1 :offset/to 2}
 :audit-count 2
 :invariant-errors ()}
```

正常 MemoryJournal 或 FileJournal append 会把第二个 request 当作 duplicate，不可能形成该历史。

#### 必须修复

1. 提取 append/replay 共用的 batch structural validator；
2. validator 覆盖 exact keys/schema、offset/event-count、expected offset、anchor continuity、
   request-key 唯一性、批内/跨批 event ID 唯一性和 batch identity；
3. FileJournal、MemoryJournal、checkpoint 后 restart 和 compaction replay 使用同一验证器；
4. 对非法完整 frame 采用明确 fail-stop 或安全截断策略，不能静默加载 impossible history；
5. 增加 Memory/File/restart/compaction differential Gate。

## 4. S14 Gate 重新判定

| Gate | 原命名反例 | 本轮整体判定 | 原因 |
|---|---|---|---|
| S14-1 | 通过 | **重新打开** | 普通部分效果无 owner；Process token 可回收错误对象；已知 live orphan 可被判静止 |
| S14-2 | 通过 | 保持窄义关闭 | 未发现新的 inspection status/identity 反例 |
| S14-3 | 通过 | 保持窄义关闭 | 未发现新的 marker complete-subject 反例 |
| S14-4 | 通过 | **重新打开** | raw token 计算 ID、normalized token 持久化，durable fixed point 和重复幂等失败 |
| S14-5 | 通过 | **窄义关闭、整体打开** | UTF-8/canonical bytes 已闭合，但 batch 结构 replay admission 未闭合 |
| S14-6 | 通过 | **重新打开** | task begin command grammar 与独立 fold 分歧，nil task 可造成 stuck prefix |
| S14-7 | 通过 | 保持窄义关闭 | 未发现新的 hostile Throwable/reservation 反例 |

因此，不能将 S14-1～S14-7 统一标为“实施者本地条件化关闭”。当前精确状态应为：

- S14-2、S14-3、S14-7：原始命名范围内保持关闭；
- S14-5：严格 UTF-8/canonical-byte 原始范围关闭，Journal replay 总体性质打开；
- S14-1、S14-4、S14-6：整体 Gate 重新打开；
- R9 和未参与实现者 L5：继续 pending。

## 5. 建议新增的长期回归 Gate

以下名称用于固定语义，具体测试 namespace 可按现有布局调整：

1. `ordinary-possibly-applied-requires-durable-owner-or-is-rejected`
2. `process-partial-receipt-token-payload-must-name-recorded-external-ref`
3. `process-token-identity-must-equal-result-and-marker-identity`
4. `cleanup-required-orphan-cannot-be-quiescent-or-release-borrower`
5. `supervisor-recovers-partial-process-or-durably-manualizes`
6. `late-recovery-id-is-a-fixed-point-of-durable-authoritative-preimage`
7. `duplicate-late-result-is-idempotent-before-and-after-restart`
8. `duplicate-process-task-begin-is-rejected-before-append`
9. `nil-process-task-id-is-rejected-before-state-lookup-or-hash`
10. `failed-stop-with-in-flight-task-does-not-leave-an-unrecoverable-prefix`
11. `file-journal-rejects-offset-event-count-mismatch`
12. `file-journal-rejects-duplicate-request-key-across-frames`
13. `file-journal-rejects-duplicate-event-id-within-and-across-batches`
14. `memory-file-restart-and-compaction-share-batch-admission-semantics`

这些测试应同时断言：

- 非法输入在 effect 或 Journal/State append 前零事件拒绝；
- 合法部分效果必须始终对应 owner、continuation 和 liveness obligation；
- Adapter 实际接收的 token payload 与 Kernel 授权的物理对象相同；
- restart 后 content identity、幂等结果和 independent fold 不改变；
- Kernel State、独立 Journal fold 和真实外部 observation 三侧一致。

## 6. 独立验证结果

### 6.1 第十四轮十四条命名 Gate

通过 `clojure.test/test-var` 独立执行第十四轮新增的十四条定向测试：

```text
14 tests
63 assertions
0 failures
0 errors
```

这证明第十四次报告列出的原始反例确已关闭，但不覆盖第 3 节的相邻量词。

### 6.2 完整 CI、构建与静态检查

独立运行结果：

```text
clojure -T:build ci
Ran 241 tests containing 2086 assertions.
0 failures, 0 errors.
```

- JAR 成功生成：`target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar`；
- `unzip -t`：无 archive error；
- `clj-kondo --lint src test reference-paper-model/src`：0 error / 0 warning；
- `git diff --check`：通过。

### 6.3 soak 100

```clojure
{:valid-state? true
 :journal/offset 1304
 :iterations 100
 :quiescent? true
 :final-live {:obligations 0
              :pending-intents 0
              :manual 0
              :outbox 0
              :borrowers 0
              :processes 0}
 :validation/report-id
 "validation-report:sha256:8f1faa498509a9750819ab88f27e69b05f972aec464955a15a3479b026490340"}
```

### 6.4 chaos 100

seed：`20260818`

```clojure
{:valid-state? true
 :journal/offset 1762
 :iterations 100
 :quiescent? true
 :manual-count 0
 :counters {:candidate-failures 14
            :cutovers 86
            :rollbacks 17
            :logical-timeouts 29
            :coordinator-restarts 9
            :worker-crashes 7
            :provider-failures 5}
 :final-live {:obligations 0
              :pending-intents 0
              :manual 0
              :outbox 0
              :borrowers 0
              :processes 0}
 :validation/report-id
 "validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43"}
```

这些结果说明现有生成轨迹继续保持 valid、quiescent 且报告哈希可重复。其生成器没有覆盖普通
possibly-applied、token payload/Receipt 对象分裂、cleanup-required orphan、raw/normalized late
token 重投、重复/nil task begin 或 impossible FileJournal batch，因此不能关闭本轮发现项。

## 7. 对“论文同等效果”的影响

本轮发现不要求项目继承论文全部形式化定理；它们直接命中新计划自己承诺的替代效果：

- **唯一物理效果所有权**：S15-1 允许真实效果没有 durable owner；
- **恢复 authority 与物理对象同一性**：S15-2 允许授权对象与 Adapter 执行对象不同；
- **有限进展与可观测静止**：S15-3 允许 live resource 在无 obligation/Manual 时被判 quiescent；
- **内容身份和重放幂等**：S15-4 的 durable preimage 无法重算 identity；
- **Kernel 与独立 refinement oracle 一致**：S15-5 对同一 Journal task trace 给出相反判定；
- **crash-prefix 只包含 API 可产生历史**：S15-6 允许 restart 接纳 append API 不可能形成的批次。

因此这些问题不是“缺少论文形式化证明”的文档缺口，而是当前可执行语义中的反例。在其关闭前，
现有证据不足以支持“达到论文同等效果”或“可以替代论文本身的内核设计”。

## 8. 修复优先级

建议按共同机制而不是逐测试打补丁：

1. **先关闭物理效果 subject**：统一 Receipt、result、token payload、owner、Process identity 和
   Adapter handler 的 operation-specific exact grammar；
2. **再关闭 liveness**：把 cleanup-required partial effect 纳入 Supervisor、borrower、ranking、
   pending obligation、Manual 和 quiescence；
3. **统一 content preimage**：authority-first normalization 后只计算一次 durable Recovery identity；
4. **统一 task grammar**：Kernel decide、evolve、invariant 与 independent fold 共享因果前置条件；
5. **统一 Journal admission**：append 与 replay 复用同一结构验证器；
6. 加入第 5 节 Gate 后，再运行完整 CI、JAR、lint、soak、chaos 和 backend/restart differential；
7. 最后同步证明义务、Refinement、假设账本、实施状态和部署验收文档。

前三项 P0 在关闭前不应继续扩大论文等效声明；后三项 P1 在关闭前不能签署 durable/refinement/
crash-prefix 证明闭包。

## 9. 推理审计

本轮没有证据否定第十四轮全部修复。相反，十四条原始 Gate、完整 CI、soak 和 chaos 都是有效
正面证据。需要避免的推理外推是：

> 从“命名反例已经全绿”推断“结果代数、对象身份、liveness、content identity、命令 grammar
> 和 replay admission 的全部相邻输入已经闭合”。

这属于 MU Smuggling Audit 中的选择性证据和量词扩大。最小更新应是：提高对原命名路径正确性的
置信度，同时只在新反例实际击中的整体性质上重新打开 Gate。

本轮反例也没有偷渡以下额外假设：

- 不要求攻击者取得同 JVM Dispatcher capability；
- 不要求伪造 trusted Receipt ingress；
- 不要求并发夺取 Journal writer；
- 不要求目标云、OS 或容器发生未建模故障；
- 不把尚未执行的 R9/L5 当作反例证据。

反例仅使用协议已经允许的可信 Adapter result、公开命令、Kernel 自己持久化的数据或 FileJournal
明确支持的 restart 输入。

## 10. 退出条件

第十五轮 Gate 至少满足以下条件后，才可重新评估本地条件化关闭：

1. 任意 `:possibly-applied` Receipt 要么在 admission 前拒绝，要么原子闭合到唯一 owner 和
   Recovery/Manual continuation；
2. Process Receipt external-ref、result identity、marker subject、token payload 和 Adapter handler
   实际对象形成双向 exact equality；
3. cleanup-required Process 不会释放 borrower，也不会在无 completed Recovery/absent inspection/
   durable Manual 时被判 quiescent；
4. late Recovery ID 可从唯一 durable authoritative preimage 重算，重复投递在 restart 前后均幂等；
5. task ID 和重复 begin 在 append 前拒绝，Kernel 与独立 fold 使用相同因果 grammar；
6. stop 的失败前缀不会留下无 continuation 的 draining Process；
7. append/replay/checkpoint/compaction 使用同一 batch structural validator；
8. 第 5 节建议反例、第十四轮十四条命名 Gate、完整 CI、JAR、lint、soak、chaos 和 backend
   differential 全部通过；
9. 证明义务、Refinement、假设账本和实施状态只在代码与反例证据一致后同步；
10. 最后分别完成 R9 目标环境验收和未参与实现者 L5。

## 11. 最终判定

本轮判定为 **FAILED**。

更精确地说：

- 第十四次报告要求的十四条原始定向回归全部通过，对应局部修复真实存在；
- S14-2、S14-3、S14-7 在本轮检查面内保持窄义关闭；
- S14-1 被普通部分效果、token payload 对象分裂和错误 orphan terminal 三条反例重新打开；
- S14-4 被 raw/normalized durable preimage 与重复投递反例重新打开；
- S14-5 的 UTF-8/canonical bytes 窄 Gate 关闭，但完整 Journal replay admission 仍打开；
- S14-6 被 task begin grammar 与独立 fold 分歧重新打开；
- 三个 P0 阻止发布和“论文同等效果”声明，三个 P1 阻止 durable/refinement/crash-prefix 证明闭包；
- R9 与 L5 仍 pending，但不是唯一剩余工作。

在第 10 节退出条件满足前，项目仍应表述为：

> 已具备大量本地安全性、恢复性和 refinement 证据的函数式内核原型；尚不能替代论文本身的
> 内核设计，也尚未达到论文同等效果。

## 12. 实施者修复记录（2026-08-19）

本节记录第 11 节 FAILED 判定之后的实施结果，不改写复核历史，也不构成未参与实现者签署。

- S15-1：Adapter 与 Kernel 均拒绝普通 Intent 的 `:possibly-applied`。该分支只允许 effect 前已预留唯一
  Process owner 的 start Intent，并在 Receipt 同批建立 owner/provenance/continuation；
- S15-2：Process execute Receipt 使用 operation-specific exact grammar。external-ref、result PID/identity、
  完整 Intent subject、owner 与 Recovery payload 必须双向相等；recover 只消费 payload 命名的同一对象；
- S15-3：partial Process 进入 live `:cleanup-required`，不释放 borrower，仍进入 pending/ranking/live-resource
  与 quiescence。Supervisor 自动执行 stop Recovery；无法继续时持久化 Process/Recovery Manual；
- S15-4：late Recovery 保存 immutable `:recovery/identity-preimage` 并只从它计算 ID。normalized token 与
  identity preimage 分离，restart 前后重复结果均命中既有 Recovery；
- S15-5：task ID 在 State lookup/hash 前执行 non-nil strict-EDN gate，active duplicate begin 在 append 前
  拒绝；stop 在写 draining 之前检查 in-flight，失败命令没有不可恢复前缀；
- S15-6：Memory/File append、File restart、checkpoint 与 compaction 复用同一 batch admission，检查 exact
  schema、canonical ID/hash、offset/event-count、first anchor、request-key 与 event-id 唯一性。

第 5 节十四条命名测试已全部加入并通过。最终本地验证如下：

- `clojure -T:build ci`：255 tests、2157 assertions、0 failures / 0 errors，JAR 构建成功；
- `unzip -t target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar`：无 archive error；
- `clj-kondo --lint src test`：0 error / 0 warning；`git diff --check`：通过；
- soak 100：valid、quiescent、offset 1304，最终 obligation/pending/manual/borrower/process 为 0，report
  `validation-report:sha256:8f1faa498509a9750819ab88f27e69b05f972aec464955a15a3479b026490340`；
- chaos 100（seed `20260818`）：valid、quiescent、offset 1762、Manual 为 0，最终上述集合归零，report
  `validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43`。

据此，S15-1～S15-6 恢复为**实施者本地条件化关闭**。第 11 节 FAILED 是修复前的有效复核结论，继续
保留；本节只陈述当前代码与本地证据。R9、真实目标 Adapter/Journal/Process/OS/容器、跨进程 writer
fencing、1000+ 轮目标 chaos 与未参与实现者 L5 仍 pending，因此项目发布声明仍限定为“面向论文同等效果
的实现原型”。
