# Cordure v0.3 第十四次修复后代码复核报告

状态：**未通过。第十三次报告提出的十二条命名反例全部通过，完整 CI、JAR、lint、
soak 100 和 chaos 100 也继续通过；但相邻状态空间仍存在四个 P0、三个 P1 确定性
反例。S13-1～S13-7 可以保留原始窄义 Gate 的关闭结论，不能外推为对应整体性质已经
闭合。R9 目标环境验收和未参与实现者 L5 仍 pending，但不是当前唯一阻塞项。**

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
- [第十三次修复后复核报告](code-review-follow-up-v0.3-round-13.zh.md)
- [修复任务 v0.3](code-review-remediation-tasks-v0.3.zh.md)

> 本文复核第十三次报告末尾“实施者修复记录”及其对应代码。第十三次报告和实施记录
> 保留为历史证据；当前独立复核判定以本文为准。本文只新增复核报告，不修改源代码、
> 测试或既有证明/状态文档，也不构成未参与实现者 L5 签署。

## 1. 总体结论

第十三轮修复确实关闭了报告中列出的原始反例：

- 普通 `:process/start` 不能再省略 Process owner；Process start Receipt、owner claim、
  provenance 和 `running` 状态已在同批提交；
- Process external identity 已不再只依赖 `operation/id`，原始 operation alias 反例通过；
- Process stop Recovery ID 已改为完整 Process/start Receipt/token provenance 的内容身份，
  原始 namespaced Process ID 碰撞通过；
- Adapter result protocol 已升级到 v2，execute、reconcile、recover、inspect 都具有外层 exact、
  versioned、subject-bound 结构；
- canonicalizer 已升级到 v3，写入路径统一使用严格 UTF-8 encoder/decoder 和 value fixed point；
- 独立 oracle 已加入 Process task 的 active/terminal 状态；
- Recovery runner 已能区分未提交、Journal-only commit 和 State 已提交后的 checkpoint/hook 异常；
- 第十三次报告要求的十二条命名反例共 74 个断言全部通过。

因此，本文保留“第十三次报告指出的原始窄义反例已经修复”这一局部结论。

但是，将检查面扩展到合法失败 Receipt 的部分效果、inspection payload 语义、fresh-JVM marker
与当前 subject 的关系、late-command durable identity、重放端的实际 UTF-8 字节、task oracle 的
公开 audit 来源，以及 Recovery 的完整 `Throwable` 域后，仍可构造七类确定性反例：

1. Process Adapter 可以创建真实外部对象后返回一个完全符合 v2 grammar 的 `:failed` Receipt；
   该 Receipt 可携带 `:external-ref`，却不能携带 Recovery token，Kernel 也不建立 owner/provenance；
2. inspection 可以返回 `:present` 加 `nil` observation；Dispatcher 将其记录为成功，Supervisor
   又按 observation 真值把仍存活的 Process 标记为 `orphaned`；
3. 合法旧 Process marker 可被具有相同 intent/op/idempotency、但 Generation/Fence/owner 不同的
   当前 Process subject 接纳，直到 stop 才暴露旧 token authority mismatch；
4. late-command Recovery ID 仍由 `(name command-id)` 派生；不同 namespace 的命令可以复用同一
   已完成 Recovery，第二个资源未回收却报告 `cleaned? true`；
5. FileJournal frame 与 checkpoint 的读取路径使用宽松 UTF-8 解码；非规范/非法字节在重算现有
   checksum/hash 后会被替换为 `U+FFFD` 并成功重放；
6. Process task observable 从公开 audit namespace 推导，调用方可伪造保留 task audit type，令合法
   Kernel State 与独立 Journal fold 分歧；完成轨迹删除 `task-begun` 也不改变 observable；
7. Recovery runner 只捕获 `Exception`。Adapter 抛 `AssertionError` 时同一 reservation 可重复进入
   effect，attempt/fuel 不前进，也不 durable Manualize。

前四项可形成无 owner 外部资源、错误 orphan、错误 subject adoption 或假清理，属于发布阻断级
P0。后三项分别破坏跨 backend durable closure、独立 refinement oracle 和 Recovery 有限进展，
属于 P1。所有反例均可在本地确定性重现，不依赖真实云环境。

截至当前基线，项目级结论仍应限定为：

> 面向论文同等效果的实现原型；尚未成为已验证的替代内核。

## 2. 复核方法与证据边界

本轮继续按 MU（Minimum Update）原则审查：只接受源码、Journal/State、真实或模拟外部效果、
独立 fold 和可重复命令实际强制的结论，不把“指定测试通过”提升为“更一般性质已经证明”。

本轮区分以下命题：

- “成功 Process Receipt 建立 owner”不等于“任何报告外部对象存在的 Receipt 都有 owner/Recovery”；
- “result map 的 key/tag/version/subject 外壳 exact”不等于 payload 语义闭合且各状态互斥；
- “reconciliation 外层 subject 绑定当前 Intent”不等于其内嵌 Receipt/marker 也绑定当前 subject；
- “Process stop Recovery ID 已内容寻址”不等于所有 Recovery 派生 ID 都不再使用 `(name id)`；
- “写入端严格 UTF-8”不等于 frame/checkpoint 重放端也执行同一 byte fixed point；
- “task 事件已进入 fold”不等于 Kernel 与 Journal 从不可伪造、相同的语义来源构造 observable；
- “Adapter exception 会闭合”不等于 `Throwable` 域中的 `Error` 也会消费 reservation；
- CI、soak 和 chaos 通过只约束其生成器覆盖的轨迹，不能反驳显式邻接反例。

本轮权衡了三个假设：

- H1：S13-1～S13-7 的整体性质已经闭合；
- H2：十二条命名 Gate 已关闭，但相邻输入/状态仍存在未建模缺口；
- H3：新反例全部位于文档明确排除的环境故障或 R9 范围，不能否定本地 Gate。

代码路径和确定性执行结果支持 H2。H3 不能解释本轮反例：A12 明确要求 method-specific closed
result grammar、subject binding，并允许 Adapter 抛任意 hostile `Throwable`；FileJournal/checkpoint
和 Process marker 也是本地实现主动读取的 durable 输入，不是目标云环境才会出现的行为。

七个反例存在性的判断置信度约为 0.99（doxa，computed carefully）。这不是状态空间穷尽证明，
也不声称未列出的路径一定安全。仓库指令要求满足条件时使用 `$consult-expert`，但当前执行环境
没有提供该 skill/tool；因此本文不包含外部专家背书，不能替代 R9 或未参与实现者 L5。

## 3. 发现项

### S14-1（P0）：失败 Process Receipt 可显式报告外部对象，却无法建立 owner 或 Recovery

#### 结论

execute result v2 的 `:failed` 分支允许 `:external-ref` 和 `:result`，但不允许
`:recovery-token`。Process Receipt admission 又只在 `:succeeded` 时创建 Process provenance、
Receipt owner claim 和 `running` 状态；合法 `:failed` Receipt 只把 Process 转为 `failed`。

因此，一个可信但发生部分效果的 Adapter 可以明确报告“外部对象已经存在”，协议却把它放入
不可自动检查、不可停止、不可恢复的终态。Supervisor 排除 `failed` Process，Process State 自身也
没有保存该 external-ref/token。这不是 Adapter 静默说谎，而是当前闭合 grammar 主动允许、Kernel
主动接受的语义。

#### 代码证据

- `src/ca/jhuo/cordure/adapter.clj:84-108` 的 `failed-allowed` 包含 `:external-ref`、`:result`，
  不包含 `:recovery-token`；
- `src/ca/jhuo/cordure/kernel.clj:1559-1595` 只为成功 Receipt 建立 provenance、owner claim 和
  `running` 状态；
- `src/ca/jhuo/cordure/kernel.clj:1597-1601` 对合法失败 Receipt 只写 Process `failed`；
- `src/ca/jhuo/cordure/supervisor.clj:475` 起排除 `failed` Process 的稳定对象 inspection。

#### 确定性反例

测试 Adapter 创建一个外部对象，再返回符合 v2、content-addressed 且 subject attribution 正确的
`:failed` Receipt：

```clojure
{:valid true
 :process-provenance nil
 :receipt-external-ref "s14-partial-process"
 :receipt-status :failed
 :intent-status :failed
 :external-after #{"s14-partial-process"}
 :receipt-token nil
 :adapter-calls 1
 :process-external-ref nil
 :process-status :failed
 :owner-count 0}
```

#### 必须修复

1. 把 execute failure 拆成互斥代数，例如 `:not-applied`、`:possibly-applied`、`:applied-with-failure`；
2. `:not-applied` 必须禁止 `external-ref/result/recovery-token`；
3. 任何携带 `external-ref` 的结果必须携带 subject-bound Recovery token，并原子建立 owner/provenance，
   或进入 durable Manual/Recovery；
4. Process invariant 增加 `Receipt reports external-ref -> unique owner + Process + continuation`；
5. 增加真实部分效果、restart、Supervisor 和 stop/recover 反例。

### S14-2（P0）：`:present` inspection 的 nil payload 会把活对象判为 orphaned

#### 结论

inspection v2 对 `:present` 只要求存在 `:observation` 键，不约束其非空、实体类型、external-ref、
PID/start instant 或 alive 状态。Dispatcher 按 status 将其记录为成功 Receipt，却只向 Supervisor 返回
裸 observation；Supervisor 随后又通过该值的真值重新推断 present/absent。

结果是同一闭合结果在 Dispatcher 层表示 `present`，在 Supervisor 层表示 `absent`。

#### 代码证据

- `src/ca/jhuo/cordure/adapter.clj:159-183` 只检查 `:present` 包含 `:observation`；
- `src/ca/jhuo/cordure/dispatcher.clj:268-276` 把 `:present` 投影成裸 observation、`:absent` 投影成
  `nil`；
- `src/ca/jhuo/cordure/dispatcher.clj:365-398` 将 `:present`/`:absent` 都记录为成功 Receipt；
- `src/ca/jhuo/cordure/supervisor.clj:480-489` 按 observation 真值及 `:alive?` 决定是否 orphan。

#### 确定性反例

对已成功启动的 Process 返回 `(inspection-outcome external-ref :present nil)`：

```clojure
{:before-status :running
 :inspect-calls 1
 :inspection-result
 {:result/version 2
  :result/type :inspection
  :subject/id "inspection-subject:sha256:..."
  :inspection/status :present
  :observation nil}
 :inspection-receipt-status :succeeded
 :after-status :orphaned
 :external-still-present true
 :report-errors []
 :valid true}
```

Lease inspection 使用同一裸 observation 真值模式，也受相同协议缺口影响。

#### 必须修复

1. Dispatcher 向调用者返回完整闭合 inspection result，不得抹掉 status；
2. `:present` observation 必须是 exact、非空、subject-bound 的实体协议；
3. Process observation 至少闭合 external-ref、PID、start instant、owner/subject identity 和 liveness；
4. Supervisor 必须按 tag/status 分支，不得从 payload 真值反推 tag；
5. present payload 矛盾应 durable Manual/blocked，不能写 orphaned；
6. 增加 `present+nil`、`present+false alive`、wrong subject/identity 和 Lease differential。

### S14-3（P0）：合法旧 Process marker 可被不同的当前 subject 接纳

#### 结论

Process marker 文件名只由 `idempotency-key` 的 hash 决定。reconcile 当前 Intent 时，代码直接读取
该文件中的旧 Receipt；虽然 reconciliation 外壳的 `subject/id` 根据当前 Intent 生成，但内嵌 execute
Receipt 只验证 intent ID 和 operation ID，不验证 Generation、Activation、domain、Fence、owner、
external-ref 或 Process identity。

因此，旧部署/旧 subject 合法写入的 marker 可以在 fresh JVM 中被新 subject 采用。这不需要伪造
marker，也不依赖破坏 checksum；只需旧、新 Intent 复用相同 intent/op/idempotency，而 authority
字段发生变化。

#### 代码证据

- `src/ca/jhuo/cordure/adapter/process.clj:18-32` 的 Process subject/external identity 包含完整
  Generation/Fence/owner 等字段；
- `src/ca/jhuo/cordure/adapter/process.clj:42-44` 的 marker path 只取 `idempotency-key`；
- `src/ca/jhuo/cordure/adapter/process.clj:65-67` 的 reconcile 读取路径没有使用现有
  `verified-marker-file`；
- `src/ca/jhuo/cordure/adapter/process.clj:146-172` 直接返回 marker 内 Receipt；
- `src/ca/jhuo/cordure/adapter.clj:35-39` 的 reconciliation 外层 subject 包含完整 authority；
- `src/ca/jhuo/cordure/adapter.clj:84-108` 的内层 execute Receipt 只绑定 intent/op ID。

#### 确定性反例

纯协议反例中，旧、新 subject 具有不同 Process owner 和 Fence，外层 reconciliation 仍被接受：

```clojure
{:accepted true
 :current-owner {:owner/type :process :owner/id :new-process}
 :receipt-owner {:owner/type :process :owner/id :old-process}
 :receipt-fence 1
 :current-fence 2
 :same-ref false
 :returned-ref "process-external:sha256:old..."
 :expected-ref "process-external:sha256:new..."}
```

真实 Process/Kernel 路径进一步得到：

```clojure
{:process-status-before :running
 :process-status-after :draining
 :current-owner :s14-new-process
 :embedded-old-owner {:owner/type :process :owner/id :s14-old-process}
 :token-fences {:receipt 99 :current 1}
 :adopted-receipt true
 :old-os-alive true
 :stop-error :recovery/token-authority-mismatch
 :valid true}
```

#### 必须修复

1. reconcile 必须使用经过 grammar/canonical admission 的 verified marker；
2. marker 必须保存并核对完整 `process-subject` 与 `intent-subject-id`；
3. inner execute Receipt 需要显式 `:subject/id`，并对 execute/reconcile 共享同一 subject validator；
4. 从 Receipt/token/identity 精确重算 external-ref，并与当前 Intent 预期值比较；
5. owner、Generation、Activation、domain、Fence、catalog/runtime 任一不一致必须返回 conflict/Manual，
   不能返回 `:applied`；
6. 增加 legitimate-stale-marker、restart、新 Fence、新 owner 和相同 idempotency differential。

### S14-4（P0）：late-command Recovery ID 仍会碰撞并假报 cleaned

#### 结论

Process stop 已改用内容寻址 Recovery ID，但 late-command cleanup 仍使用
`(keyword (str "late-" (name command-id)))`。`:alpha/work` 和 `:beta/work` 都映射为
`:late-work`。

第二个 late result 看到该 Recovery 已存在后跳过 admission，直接执行传入的新 plan/tokens；runner
实际复用第一个已完成 Recovery，不调用第二个 token。调用方随后无条件把 `cleaned?` 设为 true，
因此 audit/reply 同时掩盖资源泄漏。

#### 代码证据

- `src/ca/jhuo/cordure/application.clj:73-81` 用 `(name command-id)` 构造 Recovery ID 和 plan；
- `src/ca/jhuo/cordure/application.clj:83-87` 只按 ID 是否存在决定是否 admission，不验证 existing
  Recovery 的 parent/token；
- `src/ca/jhuo/cordure/application.clj:88-90` 忽略 runner 对当前 command 的精确完成关系，并无条件
  返回 `true`；
- `src/ca/jhuo/cordure/application.clj:91-101` 将该布尔值持久化为 `cleaned? true`。

#### 确定性反例

两个正确 late command 各自持有一个真实资源和 token：

```clojure
{:results [{:status :isolated :cleanup-required? false :cleaned? true}
           {:status :isolated :cleanup-required? false :cleaned? true}]
 :recover-calls [:s14-token-a]
 :external-after #{:s14-token-b}
 :command-recoveries {:alpha/work :late-work
                      :beta/work nil}
 :recovery-parent {:parent/type :late-command
                   :parent/id :alpha/work
                   :run/id :s14-late-run}
 :recovery-status :completed
 :valid true}
```

#### 必须修复

1. 对完整 exact EDN command ID、Run、Generation/Activation、Intent/Receipt 和 token provenance 做
   content-addressed Recovery ID 派生；
2. 已有 Recovery 必须精确匹配 parent/run/token graph，否则在 effect 前拒绝或 Manual；
3. 建立 `Command late cleanup <-> Recovery parent/token` 双向 invariant；
4. `cleaned? true` 只能来自当前 command 对应 Recovery 的 durable completed evidence；
5. 审计所有剩余 `(name id)`、`str id` 截断型 durable identity；
6. 增加 namespaced keyword、string、number、vector/map command ID 碰撞测试。

### S14-5（P1）：FileJournal/checkpoint 重放未执行 canonical UTF-8 byte fixed point

#### 结论

canonicalizer v3 和写入端已经使用 REPORT 模式的严格 UTF-8 fixed point，但 FileJournal frame
读取通过 `new String(bytes, UTF_8)` 解码；该 API 会把 malformed byte 替换为 `U+FFFD`。checkpoint
读取使用 `slurp`，同样没有将磁盘原始字节与 canonical bytes 比较。

frame checksum 当前只证明“被提供的原始 bytes 与 checksum 相符”，semantic batch/checkpoint hash
则在宽松解码后的值上重算。攻击者、旧 writer 或错误迁移只要同步现有无密钥 checksum/hash，就可
让非 canonical bytes 被当作新的 canonical 值重放。MemoryJournal 与 FileJournal 的 replay admission
因此并不相同。

#### 代码证据

- `src/ca/jhuo/cordure/canonical.clj:63-101` 已提供严格 encoder/decoder 和 `canonical-bytes`；
- `src/ca/jhuo/cordure/journal.clj:78-92` 的本地写入路径使用该 fixed point；
- `src/ca/jhuo/cordure/journal.clj:94-103` 的 frame reader 使用宽松 `String` 解码，且不比较
  `payload-bytes` 与 `canonical-bytes(batch)`；
- `src/ca/jhuo/cordure/journal.clj:178-186` 的 checkpoint reader 使用 `slurp`，只校验解码后语义 hash。

#### 确定性反例

将 canonical payload 中 `U+FFFD` 的 UTF-8 bytes 替换为单个非法字节 `0x80`，再按现有算法重算
frame checksum 和 batch hash：

```clojure
{:invalid-byte-present true
 :loaded? true
 :offset 1
 :decoded-value "�"
 :valid-batch true
 :payload-is-canonical false}
```

checkpoint 也得到同样结果：

```clojure
{:loaded? true
 :decoded-value "�"
 :hash-valid true
 :payload-is-canonical false}
```

#### 必须修复

1. frame/checkpoint 读取都必须从原始 bytes 使用 REPORT 模式 decoder；
2. 解析、strict EDN admission 后要求原始 payload bytes 精确等于 `canonical-bytes(decoded)`；
3. checkpoint 不应通过 `slurp` 丢失原始 byte identity；
4. 明确区分 torn/corrupt frame、valid checksum but noncanonical payload 和 schema/hash mismatch；
5. 增加非法 UTF-8、替代编码、非规范空白/排序、frame/checkpoint/compaction/restart differential。

### S14-6（P1）：Process task observable 可被公开 audit 伪造，且不验证因果前缀

#### 结论

独立 Journal fold 已处理 task begun/completed/cancelled；Kernel observable 却没有从 Kernel-owned
task history 读取，而是扫描公开 `:audit` 中的 `:process/task-result` 和
`:process/task-cancelled`。公开 `:audit/record` 没有保留这些系统类型，调用方可以合法写入伪造 task
结果，使 Kernel observable 多出 Journal fold 不可能产生的记录。

另外，fold 只让 begun 改变当前 `in-flight`，terminal 后从集合删除并仅保存 terminal history。
删除一个已完成轨迹的 `task-begun` 不改变最终 observable，说明 oracle 不验证
`begun -> completed/cancelled` 的因果闭包。

#### 代码证据

- `src/ca/jhuo/cordure/equivalence.clj:387-407` fold begun 到 `in-flight`，terminal 只保存结果/原因；
- `src/ca/jhuo/cordure/equivalence.clj:649-659` Kernel observable 从 `state.audit` 推导 task history；
- `src/ca/jhuo/cordure/kernel.clj:1627-1647` 公开 `:audit/record` 接受任意 task-like audit type；
- `src/ca/jhuo/cordure/kernel.clj:4268-4288` Kernel-owned task terminal 也写入相同公开 audit collection。

#### 确定性反例

删除完成轨迹中的 begun 事件：

```clojure
{:removed 1
 :observable-equal true
 :history [{:event/type :process/task-completed ...}]
 :kernel-equal true
 :valid true}
```

通过公开 audit 伪造保留 task type：

```clojure
{:kernel-history
 [{:process/id :forged-process
   :task/id :forged-task
   :result {:forged true}
   :event/type :process/task-completed}]
 :journal-history []
 :observable-equal false
 :valid true}
```

#### 必须修复

1. 建立 Kernel-owned `process-task-history`，由 task events 专用 evolve 分支维护；
2. equivalence observable 不得从公开 audit namespace 推导语义状态；
3. 禁止应用通过 `:audit/record` 写入任何 Kernel-reserved audit type，或彻底分离 system/user audit；
4. independent fold 验证 terminal task 必须有对应 active begun，重复/缺失 terminal 必须报 trace error；
5. mutation Gate 至少覆盖删除 begun、伪造 audit、重复 completed、wrong Process/task 和 result/reason mutation。

### S14-7（P1）：Recovery 对 `Error` 不闭合，reservation/fuel 可停滞并重复 effect

#### 结论

Recovery 在 Adapter 调用前正确 durable reserve attempt，但围绕 handler、Dispatcher 和 result validation
的 catch 只覆盖 `Exception`。`AssertionError` 等 `Error` 会越过 failure/manual publication，留下
`:reserved` reservation 和不变的 attempt。再次调用 runner 会复用同一 reservation 并再次执行 Adapter。

这直接违反假设账本 A12“Adapter 可抛任意 hostile Throwable，异常投影为 closed evidence”，也破坏
E6 的有限进展。它不是 S13-7 已修复的 post-commit hook 分类反例；后者的窄 Gate 本轮保持关闭。

#### 代码证据

- `src/ca/jhuo/cordure/recovery.clj:169-203` 在 reservation 后调用 Adapter；
- `src/ca/jhuo/cordure/recovery.clj:204-216` 只捕获 `Exception` 并记录 failure/manual；
- `doc/assumption-ledger-v0.3.zh.md:91` 明确把任意 hostile `Throwable` 纳入闭合异常合同；
- 其他 Dispatcher effect 入口已经使用 `catch Throwable`，Recovery 与统一边界不一致。

#### 确定性反例

Recovery Adapter 每次抛出 `AssertionError`，连续运行两次：

```clojure
{:errors ["class java.lang.AssertionError"
          "class java.lang.AssertionError"]
 :adapter-calls 2
 :status :in-progress
 :attempts {:step 1}
 :reservation {:attempt 1 :status :reserved ...}
 :manual nil
 :valid true}
```

#### 必须修复

1. Adapter/result 边界捕获并投影文档承诺的 hostile `Throwable` 域；
2. `AssertionError` 等可隔离边界错误必须消费 reservation并写 fixed evidence；
3. 对 `VirtualMachineError`、`ThreadDeath` 等真正 fatal 类定义明确的 runtime fencing/restart 语义，
   不应让 live runtime 无期限复用同一 reservation；
4. attempt/fuel 必须在任何返回/抛出前形成严格下降或 durable terminal；
5. 增加 Exception、AssertionError、result validation Error、restart 和并发共享 reservation 测试。

## 4. S13 Gate 分层判定

| 原 Gate | 原命名反例 | 本轮整体性质判定 | 关联新发现 |
|---|---|---|---|
| S13-1 Process owner 闭包 | 关闭 | 重新打开：failed Receipt 可报告无 owner external-ref | S14-1 |
| S13-2 Process identity/subject | 关闭 | 重新打开：stale legitimate marker 可跨 owner/Fence adoption | S14-3 |
| S13-3 Process stop Recovery ID | 保持关闭 | 原性质保持；late-command 存在同类独立 durable ID 缺陷 | S14-4 |
| S13-4 Adapter result v2 | 关闭 | 重新打开：failed partial effect、inspection nil、inner Receipt 未完整 subject-bound | S14-1～S14-3 |
| S13-5 canonicalizer v3 | 写入侧关闭 | 重放侧重新打开：FileJournal/checkpoint 接受非 canonical bytes | S14-5 |
| S13-6 Process task oracle | 原 active/terminal mutation 关闭 | 重新打开：公开 audit spoof 与 causal-prefix 盲区 | S14-6 |
| S13-7 Recovery commit fact | 保持关闭 | 原三分法保持；通用 hostile Throwable 有限进展仍打开 | S14-7 |

本表中的“原命名反例关闭”是代码和执行结果支持的事实，不应被本轮新发现抹去；“整体性质重新
打开”则表示原结论的量词不能扩展到当前明确可达的相邻输入/状态。

## 5. 建议新增的长期反例测试

建议至少加入以下命名 Gate，并在修复实现中保留为长期回归：

1. `failed-process-receipt-with-external-ref-cannot-lose-owner-or-recovery`
2. `failed-no-effect-execute-result-rejects-external-ref-and-result`
3. `inspection-present-nil-cannot-orphan-a-live-process`
4. `supervisor-branches-on-inspection-status-not-observation-truthiness`
5. `legitimate-stale-process-marker-cannot-cross-owner-fence-or-generation`
6. `reconciled-process-receipt-is-bound-to-the-current-complete-subject`
7. `namespaced-late-command-ids-have-distinct-recovery-identities`
8. `late-command-cleaned-requires-its-own-durable-completed-recovery`
9. `file-journal-replay-rejects-valid-checksum-noncanonical-utf8-bytes`
10. `checkpoint-replay-rejects-valid-semantic-hash-noncanonical-bytes`
11. `public-audit-cannot-forge-process-task-history`
12. `completed-task-trace-without-begun-is-rejected-by-independent-fold`
13. `recovery-assertion-error-consumes-reservation-before-retry`
14. `hostile-throwable-cannot-repeat-recovery-effect-at-the-same-attempt`

每个 effect 相关测试都应同时断言：Adapter 调用次数、Journal offset、reservation/fuel、owner/token、
external state、restart 后状态和 `kernel/valid-state?`。只断言抛错类型不足以关闭这些 Gate。

## 6. 修复顺序

建议按以下顺序实施，以减少后续协议返工：

1. **结果代数与 subject 模型**：先修 S14-1、S14-2，定义 execute/inspection 的闭合语义；
2. **Process marker/reconcile**：基于新的完整 subject Receipt 修 S14-3；
3. **Recovery durable identity**：修 S14-4，并全仓审计截断型 ID 派生；
4. **读取端 canonical admission**：修 S14-5，统一 Journal/checkpoint/compaction/restart；
5. **oracle 独立语义源**：修 S14-6，避免证明依赖公开 audit；
6. **Recovery Throwable/进展**：修 S14-7，并补 fatal runtime fencing 说明；
7. 最后统一更新证明义务、Refinement、假设账本和实施状态，再运行完整本地 Gate。

P0 未关闭前，不建议以增加 deployment assumption 的方式将其移入 R9；这些问题均存在于当前
本地 Kernel/Adapter/Journal 协议自身。

## 7. 对证明与架构结论的影响

### 7.1 E3/E8：边界恢复与 Process owner 闭包

S14-1 和 S14-3 表明：成功 start 的正向闭包已经加强，但“所有已发生/可能发生的外部效果都有
durable owner/continuation”仍不成立。当前不能从 Process start 正常成功路径推广到部分失败和
fresh-JVM stale marker 路径。

### 7.2 E5：解析/身份一致性

S14-3、S14-4 和 S14-5 分别展示 subject、durable ID 和 byte identity 的信息缩减。内容身份只有在
其 preimage 完整且读取 bytes 唯一时才提供证明价值；外层 hash/subject 不能补偿内层 Receipt 或
payload 的缺失绑定。

### 7.3 E6：明确终止

S14-1 可形成没有 Recovery 的失败 Process；S14-7 可让同一 Recovery reservation 永久停留并重复
effect。二者都否定“每个 admitted workflow 最终进入 success/recovered/failed/manual”的一般结论。

### 7.4 E7：静止规范形和独立 oracle

S14-6 允许公开 audit 改变 Kernel observable，却不改变 Journal fold；因此当前 oracle 并非对所有
公开可达状态保持等价。修复前，Process task 相关 refinement 只能视为选定轨迹证据，而非一般论证。

### 7.5 论文同等效果

论文同等效果要求 authority、效果归属、恢复、明确终止和独立可观察关系共同闭合。四个 P0 足以
阻止“可替代论文内核”的声明，三个 P1 足以阻止 durable/refinement 证明升级。它们不否定当前
函数式内核方向，也不否定已关闭 Gate；它们限定了当前证据实际支持的范围。

## 8. 独立验证记录

### 8.1 第十三轮十二条命名 Gate

逐个执行第十三次报告要求的十二条测试：

```text
Ran 12 tests containing 74 assertions.
0 failures, 0 errors.
```

这直接支持“原命名反例已修复”。

### 8.2 完整 CI 与构建

```text
Ran 227 tests containing 2022 assertions.
0 failures, 0 errors.

Writing pom.xml...
Copying source...
Building JAR... target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar
```

- JAR `unzip -t`：无 archive error；
- clj-kondo（`src`、`test`、`reference-paper-model/src`）：0 errors，0 warnings；
- `git diff --check`：通过。

### 8.3 soak 100

```clojure
{:validation/type :cutover-soak-v1
 :iterations 100
 :valid-state? true
 :quiescent? true
 :journal/offset 1304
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
 "validation-report:sha256:1ffb7a25a973c63319cf28fa5c51b2c49190356fdb9f89cd835062b53d9be8ec"}
```

### 8.4 chaos 100

固定 seed `20260818`：

```clojure
{:validation/type :equivalent-effects-chaos-v1
 :iterations 100
 :seed 20260818
 :valid-state? true
 :quiescent? true
 :manual-count 0
 :journal/offset 1762
 :counters {:candidate-failures 14
            :cutovers 86
            :rollbacks 17
            :logical-timeouts 29
            :coordinator-restarts 9
            :worker-crashes 7
            :provider-failures 5}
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
 "validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43"}
```

这些验证说明现有生成轨迹继续保持 valid、quiescent 且没有遗留资源；其生成器没有覆盖 failed
Receipt partial effect、present+nil、legitimate stale marker、late-command namespaced collision、
noncanonical replay bytes、public audit spoof 或 Recovery `AssertionError`，因此不能关闭本轮发现项。

## 9. 推理审计

本轮没有发现需要否定既有全部修复的证据。相反，原十二条 Gate 和全量验证都是真实正面证据。
需要避免的推理外推只有一项：

> 从“指定反例已经全绿”推断“该性质的全部相邻输入与状态已经闭合”。

这属于 MU Smuggling Audit 中的选择性证据/过度更新风险。最小更新应是：提高对原路径正确性的
置信度，同时在新反例明确击中的量词范围内重新打开整体 Gate。若后续修复使本文全部反例在相同
或更强环境下失败，且源码消除了共同机制，本文判定应相应更新。

## 10. 退出条件

第十四轮 Gate 至少满足以下条件后，才可重新评估本地条件化关闭：

1. execute failure 是 exact、互斥的效果代数；任何 external-ref 都闭合到 owner/provenance/Recovery；
2. inspection 保留 tag/status，present payload subject-bound，Supervisor 不再使用真值推断 status；
3. Process marker、reconciliation 和内层 Receipt 均绑定完整当前 subject，legitimate stale marker
   在任何 adoption/stop effect 前拒绝；
4. late-command Recovery 使用完整内容身份并具有 Command/Recovery 双向 parent/token invariant；
5. FileJournal、checkpoint、compaction/restart 都执行原始 bytes 的 strict UTF-8 canonical equality；
6. Process task observable 来自 Kernel-owned 状态，公开 audit 不可伪造，fold 拒绝非法因果轨迹；
7. Recovery 对承诺的 hostile Throwable 域形成 closed evidence，reservation/fuel 每次严格进展或终止；
8. 第 5 节建议反例、原 S13 命名 Gate、完整 CI、JAR、lint、soak、chaos 和 backend differential
   全部通过；
9. 证明义务、Refinement、假设账本和实施状态只在代码与反例证据一致后同步；
10. 最后分别完成 R9 目标环境验收和未参与实现者 L5。

## 11. 最终判定

本轮判定为 **FAILED**。

更精确地说：

- 第十三次报告要求的十二条原始定向回归全部通过，对应局部修复真实存在；
- S13-3 的 Process stop Recovery ID 窄义性质和 S13-7 的 commit-fact 三分法保持关闭；
- S13-1、S13-2、S13-4～S13-6 的整体性质被相邻反例重新打开；
- S13-3 之外另有 late-command durable ID 的同类独立缺陷；
- S13-7 之外仍有 hostile Throwable 下的 Recovery 有限进展缺口；
- 四个 P0 阻止发布和“论文同等效果”声明，三个 P1 阻止 durable/refinement/crash-prefix 证明闭包；
- R9 与 L5 仍 pending，但不再是唯一剩余工作。

在第 10 节退出条件满足前，项目仍应表述为：

> 已具备大量本地安全性、恢复性和 refinement 证据的函数式内核原型；尚不能替代论文本身的
> 内核设计，也尚未达到论文同等效果。

## 12. 实施者修复记录（2026-08-18）

本节是报告之后的实施记录，不改写第 11 节独立复核的历史 FAILED 判定，也不构成未参与实现者 L5。

- S14-1：execute failure 已拆为 exact `:not-applied`/`:possibly-applied`。后者必须携带 external-ref、
  result 与 Recovery token，并与 Process provenance、owner claim 和 orphaned continuation 原子提交；
- S14-2：Dispatcher 返回完整 inspection result；present 使用 exact external-ref-bound envelope，Process
  payload 还校验 PID、alive 与完整 identity；Supervisor 仅按 status 分支；
- S14-3：Process marker 升为 canonical v2，文件与 receipt 绑定完整 current subject。旧 owner/Fence/
  Generation marker返回 conflict，不再被 reconciliation adoption；
- S14-4：late Recovery 对完整 command/Run/authority/Receipt/token preimage 内容寻址，Command/Recovery
  双向 invariant 已加入 Kernel，cleaned evidence 只读取对应 durable completion；
- S14-5：frame 与 checkpoint 重放从原始 bytes 执行严格 UTF-8、strict EDN 和 canonical byte equality；
- S14-6：Process task history 收回 Kernel 专用状态，public audit 保留类型被拒绝；独立 fold 强制 begun/
  terminal 因果闭包；
- S14-7：Recovery effect、validation 与 publication 边界捕获 hostile `Throwable`；可捕获 Error 消费
  reservation并 durable Manualize，进程级 fatal 仍服从既有 fail-stop/idempotency/reconcile 模型。

第 5 节十四条命名 Gate 已全部加入并通过。最终完整测试运行结果为 241 tests、2086 assertions、
0 failures / 0 errors；`clojure -T:build ci` 成功生成
`target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar`，`unzip -t` 无 archive error；clj-kondo 为 0 error /
0 warning，`git diff --check` 通过。

soak 100 为 valid/quiescent、offset 1304，最终 obligation/pending/manual/borrower/process 均为 0，report
`validation-report:sha256:8f1faa498509a9750819ab88f27e69b05f972aec464955a15a3479b026490340`。
chaos 100（seed `20260818`）为 valid/quiescent、offset 1762、Manual 为 0，最终上述集合同样归零，report
`validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43`。

因此 S14-1～S14-7 可恢复为“实施者本地条件化关闭”。R9、目标环境 marker/OS/Adapter/Journal/容器、
跨进程 writer fencing、1000+ 轮目标 chaos 与未参与实现者 L5 仍 pending；项目发布声明继续限定为实现原型。
