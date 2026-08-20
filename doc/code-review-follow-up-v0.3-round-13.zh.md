# Cordure v0.3 第十三次修复后代码复核报告

状态：**未通过。第十二次报告中的九个原始定向回归全部通过，完整 CI、JAR、lint、soak 100
和 chaos 100 也继续通过；但相邻状态空间仍存在四个 P0、三个 P1 确定性反例。S12-2
保持关闭；S12-1、S12-3～S12-7 只能保留原始窄义反例的关闭结论，整体 Gate 重新打开。
R9 目标环境验收和未参与实现者 L5 复核仍 pending，但已不是当前唯一阻塞项。**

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
- [第十二次修复后复核报告](code-review-follow-up-v0.3-round-12.zh.md)
- [修复任务 v0.3](code-review-remediation-tasks-v0.3.zh.md)

> 本文复核第十二次报告末尾“实施者修复记录”及其对应代码。第十二次报告和实施记录保留为
> 历史证据；当前独立复核判定以本文为准。本文只新增复核报告，不修改源代码、测试或既有
> 证明/状态文档，也不构成未参与实现者 L5 签署。

## 1. 总体结论

第十二轮修复确实关闭了其报告中列出的原始反例：

- Process start 已增加 owner-side reservation；同一 Process 的第二个显式 owner start Intent 会在
  effect 前被拒绝；
- inspection 的专用 effect-entry gate 已统一覆盖公开 dispatch/reconcile 路径；
- execute、reconcile、recover、inspect 已有版本字段和基础结果 grammar，`nil`/普通 malformed 返回
  不再沿原路径重复 effect；
- ProcessAdapter 已把 PID 与 start instant 持久化到 marker，单一 Process 可在 fresh JVM 中观察；
- Symbol/Keyword admission 已增加 canonical printer/EDN reader fixed-point 检查；
- 独立 oracle 已纳入 Process、Receipt owner 和 acquisition ownership；
- Recovery publication 的原始 pre-append 失败路径会用固定 evidence 消费 reservation；
- 第十二次新增的九个定向测试共 99 个断言全部通过。

因此，本文保留“第十二次报告指出的原始窄义反例已经修复”这一局部结论。

但是，把检查面扩展到 owner 字段缺失、跨 owner 外部身份、完整 EDN ID、结果代数的互斥性与
subject binding、UTF-8 字节传输、Process task 可观察面，以及 commit 后 checkpoint 异常后，仍可
构造七类确定性反例：

1. 普通 `:process/start` Intent 可以完全省略 `:effect/owner`，真实 Process 被启动并获得成功 Receipt，
   但 Kernel 中没有 Process、reservation 或 owner claim；
2. 两个合法 Process start Intent 可以共享同一 `:operation/id`，ProcessAdapter 因此复用同一
   `external-ref` 并覆盖 handle；停止第一个 Process 会杀死第二个，第一进程仍存活；
3. 两个不同 namespace、相同 name 的 Process ID 会映射到同一个 stop Recovery ID，第二个 stop 会复用
   第一个已完成 Recovery，未回收自己的外部资源却被标记为 `stopped`；
4. Adapter result grammar 仍只是允许字段/状态的宽松 map，不是闭合且互斥的语义代数；Recovery 内层
   failure 可被外层记录为成功、矛盾 reconciliation 可重复 effect、错误 subject 的 release result 可
   假完成；
5. durable admission 只检查 JVM 值/reader fixed point，没有检查实际 UTF-8 字节 fixed point；孤立
   surrogate 会与普通问号产生相同 content hash，并令 MemoryJournal/FileJournal admission 分裂；
6. 独立 oracle 最终比较完整 Process，却没有折叠三类 Process task 事件，活跃轨迹必然不等价；
7. Recovery step 已 durable commit 后，`:kernel/state-published` checkpoint 抛错仍会被归类为 result
   publication failure，把已完成 Recovery 降级为 Manual。

前四项能接受无 owner 的真实 effect、杀错 Process、漏回收外部资源，或把失败/错误对象记录为成功，
属于发布阻断级 P0。后三项分别破坏跨 backend durable closure、独立 refinement oracle 和 crash-prefix
终态判定，属于 P1。所有反例都可在本地确定性重现，不依赖真实云环境。

截至当前基线，项目级结论仍应限定为：

> 面向论文同等效果的实现原型；尚未成为已验证的替代内核。

## 2. 复核方法与证据边界

本轮继续按 MU（Minimum Update）原则审查：只接受代码、Journal 轨迹、真实/模拟外部 effect、独立
fold 和可重复命令明确支持的结论，不从一个已关闭反例外推更强性质。重点区分以下命题：

- “显式 owner 的 Process start 会 reservation”不等于“所有 Process start 都必须有 owner”；
- Intent ID 唯一不等于 `operation/id` 或 Adapter `external-ref` 在所有 live Process 间唯一；
- Process ID 是任意 exact EDN，不等于 `(name process-id)` 能作为无碰撞派生键；
- 返回值是 strict EDN、带 `result/version` 且 status 在白名单中，不等于返回协议是互斥且 subject-bound
  的闭合代数；
- `pr-str -> edn/read-string -> =` 固定点不等于 `String -> UTF-8 bytes -> String` 固定点；
- oracle 已加入 Process observable，不等于它折叠了所有改变 Process 的事件；
- Recovery result 已 durable append，不等于其后的通知/checkpoint 异常应该回滚语义或 Manualize；
- CI、soak 和 chaos 通过只约束其生成器实际覆盖的轨迹，不能反驳显式邻接反例。

本轮覆盖：

- Process start owner requirement、外部 identity 唯一性和真实 OS Process stop；
- Process stop Recovery ID、parent binding 和 completed Recovery replay；
- execute/reconcile/recover 结果 grammar、status 解释和 subject binding；
- canonical EDN、UTF-8 byte encoding 及 Memory/File Journal differential；
- independent effect oracle 的 Process task observable；
- Recovery append、state publish 和 checkpoint 异常边界；
- 第十二次定向回归、完整 CI、JAR、lint、soak 100、chaos 100 和工作树检查。

七个反例的存在性判断置信度约为 0.99（doxa，computed carefully）。这不是穷尽性形式证明，也不
声称其余状态空间没有问题。仓库指令要求命中条件时使用 `$consult-expert`，但当前执行环境没有提供
该 skill/tool；因此本文不包含外部专家背书，不能替代 R9 或未参与实现者 L5。

## 3. 发现项

### S13-1（P0）：`:process/start` 可以省略 owner reservation，形成无 owner 的真实 Process

#### 结论

第十二轮加入的 owner reservation 只在 Intent 主动携带 `:effect/owner` 时生效。公开普通 Intent 创建
仍允许 `:operation :process/start` 完全省略该字段。Dispatcher 随后会正常调用 ProcessAdapter、记录
成功 Receipt 并把 Intent 置为 `succeeded`；由于 `effect-owner` 为 `nil`，Kernel 不创建 Process
provenance 或 Receipt owner claim。

这不是一个未完成的内部中间态，而是 `valid-state? = true` 的终态：真实外部 Process 已创建，Kernel
却没有任何 Process entity、reservation、owner registry 或可恢复父对象。

#### 代码证据

- `src/ca/jhuo/cordure/kernel.clj:2525-2545` 只在 `effect-owner` 非空时验证 Process start owner
  preimage；没有反向要求 `:process/start -> effect-owner`；
- `src/ca/jhuo/cordure/kernel.clj:1529-1565` 也只在 `effect-owner` 非空时验证/提交 owner claim 和
  Process provenance；
- `src/ca/jhuo/cordure/adapter/process.clj:76-117` 只依据 operation 启动真实 Process，不要求 Kernel
  owner preimage。

#### 确定性反例

创建合法 production `:process/start` Intent，但不提供 `:effect/owner`，再通过 trusted Dispatcher
执行：

```clojure
{:adapter-calls 1
 :receipt-status :succeeded
 :external-ref "unowned-process"
 :process-count 0
 :effect-owner-count 0
 :intent-status :succeeded
 :valid true}
```

#### 必须修复

1. 把 Process start 建模为 Kernel-owned special workflow，或在所有 admission 路径强制要求并派生
   `:effect/owner`；
2. 所有 `:process/start` 必须在 effect 前绑定一个已存在、状态为 `starting` 的 Process 和唯一
   reservation；
3. 禁止调用方通过省略 owner 字段降级为 ordinary Intent；
4. invariant 增加 `successful process/start Receipt <-> Process <-> reservation <-> owner claim` 双向闭包；
5. 增加“无 owner start 在 Adapter 前零 effect 拒绝”以及 restart/crash-prefix 反例测试。

### S13-2（P0）：相同 `operation/id` 会令 ProcessAdapter alias 外部身份并停止错误进程

#### 结论

ProcessAdapter 用 `operation/id` 单独构造 `external-ref`。Kernel 只要求 Intent ID 唯一，没有为所有 live
Process 强制 `operation/id` 全局唯一，也没有把 Adapter identity 绑定到 Process owner。两个不同 Process
因此可以合法共享同一 external-ref；第二次 start 覆盖 `handles` 中第一进程的 handle。

随后停止第一个 Process 时，in-memory recovery 只按 external-ref 取 handle，不校验 token 中预期的
PID/start instant，于是实际终止第二进程。Kernel 却把第一 Process 标记为 stopped、第二 Process 仍
标记为 running，真实边界与 durable state 完全反向。

#### 代码证据

- `src/ca/jhuo/cordure/adapter/process.clj:85` 使用
  `(str "process:" (:operation/id intent))` 生成外部身份；
- `src/ca/jhuo/cordure/adapter/process.clj:109` 用该键写入 `handles`，碰撞会覆盖已有 handle；
- `src/ca/jhuo/cordure/adapter/process.clj:149-157` 的 in-memory `recover!` 只按 external-ref 命中并
  终止 Process，没有验证 `expected` PID/start instant；
- `src/ca/jhuo/cordure/adapter/process.clj:182-187` 的 in-memory inspection 也会从同 external-ref 的
  receipts 中选取任一 identity；
- `src/ca/jhuo/cordure/kernel.clj:2570-2571` 只拒绝重复 Intent ID，没有提供 operation/external identity
  的 owner 级唯一性。

#### 真实 OS Process 反例

两个不同 owner 使用相同 `operation/id` 启动两个真实进程，再停止第一个：

```clojure
{:same-external-ref true
 :pids [404505 404508]
 :alive-before {:p1 true :p2 true}
 :alive-after {:p1 true :p2 false}
 :kernel-statuses {:p1 :stopped :p2 :running}
 :valid true}
```

停止 `p1` 实际杀死了 `p2`，`p1` 仍存活。

#### 必须修复

1. 外部 Process identity 必须绑定完整 owner/Intent/Receipt provenance，而不是只绑定 caller-provided
   `operation/id`；
2. start admission 必须持久化并检查 external identity 的 live uniqueness；
3. in-memory 与 fresh-JVM recovery 都必须比较 PID、start instant、owner 和 token provenance，任何
   mismatch 必须 conflict/manual，不能执行 destroy；
4. inspection 只能使用唯一、subject-bound 的 marker/Receipt identity；
5. 增加真实 OS differential：停止任一 Process 永远不能改变其他 Process 的 liveness。

### S13-3（P0）：namespaced Process ID 的 stop Recovery ID 碰撞，可假停止且漏回收资源

#### 结论

Process stop Recovery ID 通过 `(name process-id)` 派生。`:alpha/worker` 与 `:beta/worker` 的 `name` 都是
`"worker"`，因此二者都得到 `:worker-stop`。第二个 Process 停止时复用第一个已完成 Recovery；执行器
看到 Recovery 已 completed 后不会调用第二个 token 的 Adapter，却仍让第二 Process 进入 `stopped`。

最终第二个外部资源仍存在，两个 Process 指向同一 Recovery，而 Recovery parent 只指向第一个 Process；
现有 invariant 仍报告合法。

#### 代码证据

- `src/ca/jhuo/cordure/lifecycle.clj:770` 使用
  `(keyword (str (name process-id) "-stop"))` 派生 Recovery ID；
- `src/ca/jhuo/cordure/kernel.clj:1374-1421` 允许已有 Recovery 时不重新创建，却仍把该 ID 写入 Process
  status event；
- `src/ca/jhuo/cordure/recovery.clj:132` 起会复用已有 Recovery；已完成 Recovery 不再执行新 token；
- `src/ca/jhuo/cordure/kernel.clj:4742` 起的 Recovery invariant 没有验证每个
  `Process.recovery/id -> Recovery.parent == Process` 的反向闭包。

#### 确定性反例

```clojure
{:external-before #{"external::s13-rid-i1" "external::s13-rid-i2"}
 :recover-calls ["external::s13-rid-i1"]
 :external-after #{"external::s13-rid-i2"}
 :process-statuses {:alpha :stopped :beta :stopped}
 :process-recovery-ids {:alpha :worker-stop :beta :worker-stop}
 :recovery-parent {:parent/type :process :parent/id :alpha/worker}
 :valid true}
```

#### 必须修复

1. Recovery ID 应对完整 exact EDN Process ID、owner provenance、operation/token 集和 attempt 做
   content-addressed 派生；
2. 如果同 ID Recovery 已存在，必须在任何 replay 前精确验证 parent、Generation/Fence、token 和
   Process provenance；
3. invariant 增加双向闭包：每个 Process stop recovery 必须存在且 parent 精确指回该 Process；
4. 删除所有基于 `(name id)` 的 durable identity 缩减，并审计其他派生 ID；
5. 增加 namespaced keyword、string、number、vector/map 等异构 EDN Process ID 的碰撞测试。

### S13-4（P0）：Adapter result protocol 仍不是闭合且互斥的语义代数

#### 结论

第十二轮新增了 `result/version`、status 白名单和部分字段检查，关闭了 `nil`/普通 malformed 返回的原始
反例。但协议仍允许语义矛盾，且 status 没有在所有层级被穷尽解释。至少存在三条独立反例。

#### 反例 A：Recovery 内层 failure 被外层发布为成功

Recovery result grammar 只要求 map 和允许的 `:status`。`recovery.clj` 随后无条件用外层
`:status :succeeded` 发布 step result。ProcessAdapter 返回 `{:status :failed}` 时，内层失败值被保存，
但 Recovery 仍 completed、Process 仍 stopped，外部资源仍存在：

```clojure
{:recover-calls 1
 :recorded-step-status :failed
 :recovery-status :completed
 :process-status :stopped
 :external-present true
 :valid true}
```

相关代码：

- `src/ca/jhuo/cordure/adapter.clj:75-82`；
- `src/ca/jhuo/cordure/recovery.clj:209-214`。

#### 反例 B：矛盾 reconciliation union 会重复物理 effect

reconciliation grammar 允许 `:reconciliation/status :not-executed` 与一个完整成功 Receipt 同时出现。
Dispatcher 接受该 map，忽略 Receipt 并再次调用 `execute!`：

```clojure
{:grammar-accepted
 {:reconciliation/status :not-executed
  :receipt {...valid-succeeded-receipt...}}
 :reconcile-calls 1
 :physical-effect-count 2
 :receipt-status :succeeded
 :intent-status :succeeded
 :valid true}
```

相关代码：

- `src/ca/jhuo/cordure/adapter.clj:43-65`；
- `src/ca/jhuo/cordure/dispatcher.clj:533-541`。

#### 反例 C：release recovery result 没有绑定被请求的 subject

Adapter 可返回 `{:status :recovered :external-ref "different-object"}`。grammar 接受，Dispatcher 也只按
status 判定成功，没有要求 result external-ref 与 Receipt/recovery token/Lease subject 相同。实际资源未
清理，Lease 仍被标记 released：

```clojure
{:grammar-accepted {:status :recovered :external-ref "different-object"}
 :adapter-calls 1
 :receipt-status :succeeded
 :lease-state :released
 :external-present true
 :valid true}
```

相关解释路径见 `src/ca/jhuo/cordure/dispatcher.clj:465-470`。

#### 必须修复

1. 为 execute、reconcile、recover、inspect 分别定义真正的 tagged、versioned、互斥 disjoint union；
2. 每个 tag 使用 exact allowed/required keys，禁止 contradictory 字段组合；
3. 结果必须绑定 Intent、operation、token、subject、expected external-ref 和必要 owner provenance；
4. 对每个 Recovery status 做穷尽语义映射；`failed`、`conflict`、`unknown` 不能进入 completed/succeeded；
5. 所有矛盾或 subject mismatch 必须在任何 retry execute 或 terminal state change 前 durable
   Manual/block；
6. 用生成式测试枚举 tag/字段组合，证明不存在“grammar 接受但解释器含义不同”的值。

### S13-5（P1）：durable fixed point 未覆盖 UTF-8 bytes，content hash 可碰撞且 Journal backend 分裂

#### 结论

当前 Symbol/Keyword 的 printer/reader fixed point 修复了第十二次报告的原始构造型标量反例，但 String
和 Character 仍只按 JVM class 接受。Java String 可以包含孤立 UTF-16 surrogate。Clojure 值层比较会
区分该字符串与 `"?"`，Java UTF-8 encoder 却会把非法 surrogate 替换成问号字节。

因此两个不同 durable 值可得到同一 SHA-256 content identity；MemoryJournal 接受该事件，FileJournal
在实际 payload byte roundtrip 时拒绝，且两者 offset 不再一致。

#### 代码证据

- `src/ca/jhuo/cordure/canonical.clj:98-108` 把 String/Character 纳入 scalar class 白名单；
- `src/ca/jhuo/cordure/canonical.clj:151-178` 只对 Symbol/Keyword 调用 fixed-point 检查；
- `src/ca/jhuo/cordure/canonical.clj:61-65` 直接使用 UTF-8 bytes 计算 hash；
- FileJournal 对实际稳定 payload bytes 做 roundtrip，而 MemoryJournal 不经过同一 byte gate。

#### Memory/File differential

```clojure
{:strict true
 :hash-collides-with-question true
 :memory-result {:status :recorded}
 :file-result {:error "class clojure.lang.ExceptionInfo"
               :error/type :journal/encoding-roundtrip}
 :offsets {:memory [7 9] :file [7 7]}}
```

#### 必须修复

1. durable admission 必须验证完整
   `value -> canonical EDN -> UTF-8 bytes -> decode -> EDN reader -> value` fixed point；
2. String、Character、Symbol/Keyword 的 namespace/name 都必须受同一 byte-level predicate 约束；
3. content hash 只能在 byte fixed point 已证明后计算；
4. MemoryJournal 与 FileJournal 必须共享同一 append 前 admission，拒绝时 offset 都不变化；
5. 增加孤立 high/low surrogate、合法 surrogate pair 和 Unicode 边界的 property tests；
6. 该变化会改变可接受内容域，应升级 canonicalizer 版本并定义旧 Journal/checkpoint migration 或拒绝策略。

### S13-6（P1）：独立 oracle 漏掉 Process task 事件，完整 Process observable 会确定性分叉

#### 结论

独立 oracle 已在第十二轮把完整 Processes 加入最终 observable，但其事件 schema/fold 只认识 Process
register、start reservation 和 status change。Kernel 还支持 task begin/complete/cancel，并用这些事件
改变 Process `:in-flight`。只要在 running Process 上开始一个 task，Kernel State 与 Journal fold 的
Process observable 就必然不同。

#### 代码证据

- `src/ca/jhuo/cordure/equivalence.clj:39-40` 的 Process schema 未列出 task 事件；
- `src/ca/jhuo/cordure/kernel.clj:2974-3001` 会生成
  `:process/task-begun`、`:process/task-completed`、`:process/task-cancelled`；
- `src/ca/jhuo/cordure/kernel.clj:4236-4256` 会据此改变 Process `:in-flight` 和 audit；
- equivalence fold 没有对应分支，但最终 observable 比较完整 Process。

#### 确定性反例

```clojure
{:task-event-count 1
 :schema-includes-task? false
 :kernel-in-flight #{:s13-task}
 :journal-in-flight #{}
 :observable-equal false
 :valid true}
```

#### 必须修复

1. 将三类 task 事件加入独立 schema 和独立 fold；
2. fold 必须独立从 Journal payload 重建 `:in-flight`，不能调用 Kernel apply-event；
3. mutation tests 分别篡改 task ID、result、cancel reason 和 event type；
4. 同时测试 active trace 与 quiescent trace，不能只在最终空集合时比较；
5. 审计最终 observable 中每个字段，建立“字段 <- 事件集合”的覆盖表。

### S13-7（P1）：post-commit checkpoint 异常被误判为 publication failure，已完成 Recovery 被 Manualize

#### 结论

Recovery step 的 catch 区域同时覆盖 Coordinator submit 和 submit 之后的 checkpoint。Coordinator 在
`:kernel/state-published` checkpoint 前已经成功 append Journal、更新内存 State 和 root。若这个
post-commit hook 抛错，Recovery runner 无法区分“没有提交”和“已经提交但通知失败”，于是再提交
`:recovery/manual`，把 durable 已成功的 step/completion 降级为 Manual。

该反例不会再次执行 Adapter，因此低于重复 effect 的 P0；但它违反 checkpoint hook 不改变 workflow
语义的设计约束，并会让父 Process/Generation 停在错误 Manual 状态。

#### 代码证据

- `src/ca/jhuo/cordure/recovery.clj:208-226` 的 catch 同时覆盖 result submit 和其后的
  `checkpoint/reached!`；
- `src/ca/jhuo/cordure/coordinator.clj:373-389` 在 append 后先 `reset!` State，再触发
  `:kernel/state-published` checkpoint；
- checkpoint 合同要求 hook 只用于 crash/fault injection，workflow semantics 不应依赖 hook 成功。

#### 确定性反例

```clojure
{:error/type :test/post-commit
 :adapter-calls 1
 :durable-step-result {:status :recovered}
 :durable-completion
 {:attempt 1
  :dispatch/idempotency-key
  "recovery-dispatch:sha256:3690315c15459ec716b042d5e906533220ee717f8f99c8fea535b8b4a3b6da25"}
 :recovery-status :manual-reconciliation
 :manual-reason :recovery/result-publication-failed
 :valid true}
```

#### 必须修复

1. 把 semantic result construction、Journal append、state publication 和 post-commit notification 分开处理；
2. 捕获 submit 异常后按 request key 查询 Journal/State：若 batch 已提交，必须 replay/继续成功路径；
3. 只有已证明未提交的 semantic/admission failure 才能进入 publication-failed Manual；
4. 对 append outcome 不确定的情况使用同 request key 重放，不能重做 Adapter effect；
5. 对 `:journal/appended`、`:kernel/state-published`、completion 后 hook 分别做 fresh-JVM crash-prefix 测试。

## 4. 第十二轮修复中确认有效的部分

以下是本轮通过代码检查和原始定向回归确认的局部性质。它们不抵消第 3 节中的更强反例。

### 4.1 显式 Process owner 的唯一 reservation

当 `:process/start` Intent 明确携带合法 `:effect/owner` 时，Process 会预绑定唯一
`:start/intent-id`；第二个显式 owner start 的串行、并发和 restart 原反例已关闭。

### 4.2 inspection 统一 effect-entry gate

第十二次报告中的 terminal/revoked inspection 仍调用 Adapter、普通 reconcile 走 execute 的原轨迹均
已关闭。S12-2 在本轮审查范围内保持关闭。

### 4.3 基础版本化 Adapter 结果 admission

`nil`、缺失版本和普通 durable malformed 结果不再沿原轨迹反复调用 Adapter。保留的是这一窄义
结论；S13-4 说明其语义代数仍未闭合。

### 4.4 单 Process fresh-JVM PID/start-instant observation

在 external-ref 不碰撞的单 Process 路径中，marker 持久化的 PID + start instant 可以支持 fresh-JVM
观察。S13-2 重新打开的是跨 owner identity alias 和 in-memory identity check。

### 4.5 Symbol/Keyword JVM printer/reader fixed point

构造型 Symbol/Keyword 的第十二次原始反例已被 fixed-point predicate 拒绝。S13-5 重新打开的是更低层
UTF-8 byte transport 和 String/Character 值域。

### 4.6 Process/Receipt owner/acquisition 的原始 oracle mutation

第十二轮加入的 owner 与 acquisition mutation tests 通过。S13-6 是同一最终 Process observable 中另一
组未折叠事件，不否定原 mutation 的有效性。

### 4.7 pre-append Recovery publication failure 的 once-only reservation

原始 semantic publication failure 会使用固定 evidence 并消费 reservation，不再重复 Adapter effect。
S13-7 重新打开的是 commit 已成功、仅 post-commit hook 失败的 crash prefix。

## 5. Gate 状态矩阵

| Gate | 原始定向反例 | 第十三轮整体判定 | 依据 |
|---|---|---|---|
| S12-1 Process start owner reservation | 关闭 | **重新打开** | `:process/start` 可完全省略 owner |
| S12-2 inspection effect-entry authority | 关闭 | **保持关闭** | dispatch/reconcile 原反例与定向测试通过 |
| S12-3 closed/versioned result protocol | 关闭 | **重新打开** | status/字段 union 不互斥、不 subject-bound |
| S12-4 fresh-JVM Process identity | 关闭 | **重新打开** | 相同 operation ID alias external-ref，停止错误进程 |
| S12-5 durable symbolic fixed point | 关闭 | **重新打开** | UTF-8 surrogate 使 hash 碰撞、backend 分裂 |
| S12-6 independent Process/owner oracle | 关闭 | **重新打开** | Process task 事件未进入 fold |
| S12-7 Recovery publication once-only | 关闭 | **重新打开** | post-commit checkpoint 误 Manualize 已提交成功 |
| 新增：Process stop Recovery identity | 无 | **打开** | namespaced ID 经 `name` 缩减后碰撞 |
| S10-3 active Production abort isolation | 关闭 | **保持关闭** | 本轮未发现回归 |
| R9 目标环境验收 | pending | **pending** | 尚无目标环境证据 |
| 未参与实现者 L5 | pending | **pending** | 本文不是 L5 签署 |

这里的“原始定向反例关闭”表示第十二次报告中的精确测试轨迹已经修复；“整体重新打开”表示同一
证明义务的相邻、更强确定性反例仍成立。两者不矛盾。

## 6. 对论文“同等效果”目标的影响

第十三轮反例直接触及 `:cordure/equivalence-v0.3` 的关键效果：

- **E1（admission/authority）**：无 owner Process start 被接受并产生真实 effect；非法 UTF-8 值也能
  通过共享 strict admission；
- **E2 / E7（durability 与可观测 refinement）**：Memory/File Journal 对同一值产生不同 append
  结果；独立 fold 漏掉 Process task 事件；
- **E3 / E8（资源唯一性、释放与恢复）**：stop 可杀错 Process；Recovery ID 碰撞和错误 subject result
  可让未释放资源被 durable 记为 stopped/released；
- **E5（身份/表示闭包）**：Process external-ref 与 owner provenance 不闭合；不同 JVM 值可映射到相同
  UTF-8 hash bytes；
- **E6（crash-prefix/failure convergence）**：矛盾 reconciliation 可重复 effect；已提交 Recovery 因
  post-commit hook 失败被错误 Manualize。

因此，当前不能声称：

- 每个物理 Process effect 都有唯一、可恢复的 durable owner；
- stopping/releasing 一个 subject 不会影响另一个 subject；
- Adapter 的每个被接受结果都有唯一且正确的 Kernel 语义；
- 同一合法命令在 Memory/File Journal 上有一致 admission 和 content identity；
- 独立 Journal oracle 覆盖全部公开 Process observable；
- 每个 Recovery crash prefix 都会收敛到与 durable commit 事实一致的终态。

R9 与未参与实现者 L5 仍然必要，但即使暂不考虑二者，第 3 节的本地反例也足以阻止“论文同等效果”
和“可替代论文内核设计”的结论。

## 7. 建议修复顺序

### 第一阶段：立即阻断错误或无 owner 的真实 effect（P0）

1. 强制所有 `:process/start` 由 Kernel-owned owner workflow 创建，禁止 owner-less ordinary start；
2. 重新设计 Process external identity，使其绑定完整 owner/Intent/Receipt provenance，并在所有
   in-memory/fresh-JVM 路径校验 PID + start instant；
3. 把 stop Recovery ID 改为完整 Process provenance 的 content-addressed identity，补齐 parent 反向闭包；
4. 将 Adapter 结果升级为 exact、tagged、versioned、subject-bound 的 disjoint union，并穷尽解释每个
   status。

完成这一阶段前，不建议继续扩大 Adapter、Process 或 release workflow 的部署范围。

### 第二阶段：恢复 durable 与证明闭包（P1）

5. 将 durable fixed point 下沉到 canonical UTF-8 bytes，统一 Memory/File admission，升级
   canonicalizer 版本；
6. 独立 oracle 补齐 Process task begin/complete/cancel fold 和 mutation coverage；
7. Recovery publication 异常按 request key 查询 commit 事实，分离 pre-append、append-uncertain 和
   post-commit notification failure。

### 第三阶段：独立验证

8. 重跑全部定向反例、完整 CI、JAR、lint、soak、chaos 和跨 Journal backend differential；
9. 在目标 Adapter/存储环境完成 R9；
10. 由未参与上述实现和反例编写的 reviewer 执行 L5。

## 8. 建议新增的反例测试

至少新增以下测试，并要求每个测试既验证 Kernel State，也验证真实/模拟外部状态和 Adapter 调用次数：

- `process-start-without-owner-is-rejected-before-effect`
- `process-external-identity-does-not-alias-on-equal-operation-id`
- `stopping-one-process-never-terminates-another-process`
- `namespaced-process-ids-have-distinct-stop-recoveries`
- `existing-stop-recovery-must-match-process-parent-and-token`
- `failed-conflict-unknown-recovery-results-never-complete`
- `contradictory-reconciliation-union-is-zero-retry-effect`
- `recovered-result-must-bind-requested-subject`
- `utf8-byte-fixed-point-governs-all-durable-scalars`
- `unpaired-surrogates-do-not-collide-or-split-journals`
- `effect-oracle-folds-process-task-events`
- `postcommit-recovery-publication-does-not-manualize-success`

还应增加组合 Gate：

- 对所有公开 effect operation 枚举 owner 字段缺失、错误类型、错误 ID 与跨 owner 重用；
- 对所有结果 tag 枚举 extra/missing/contradictory fields 与 wrong subject；
- 对所有 durable scalar property 先比较 canonical bytes，再比较 Memory/File append outcome 与 offset；
- 对每个最终 observable 字段至少提供一条 Journal mutation，使独立 oracle 必须检测到差异；
- 对 Recovery 每个 checkpoint 做 fresh-JVM replay，并断言 Adapter effect 次数至多一次、终态与实际
  commit 事实一致。

## 9. 独立验证结果

### 9.1 第十二次定向回归

独立运行第十二次报告对应的九个定向测试变量：

```text
Ran 9 tests containing 99 assertions.
0 failures, 0 errors.
```

其中 Symbol/Keyword arbitrary property 覆盖 100 个生成样本。该结果确认原始定向反例关闭，不覆盖
第 3 节新增的相邻反例。

### 9.2 完整 CI、JAR、lint 与工作树检查

```text
Ran 215 tests containing 1992 assertions.
0 failures, 0 errors.
Writing pom.xml...
Copying source...
Building JAR... target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar
```

- JAR 构建成功，archive 解包检查无错误；
- `clj-kondo` 覆盖 `src`、`test`、`reference-paper-model/src`：0 errors，0 warnings；
- `git diff --check` 通过。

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
 :performance {:elapsed-ms 57693.259897
               :ms-per-iteration 576.9325989700001}
 :valid-state? true
 :journal/offset 1304
 :validation/type :cutover-soak-v1
 :iterations 100
 :kernel/root
 "kernel:sha256:15c8a386ed9565083ae2f6158e40bacd0a8f6d5892896b17d21d9daaec4cca32"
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

固定 seed `20260818`：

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
 :performance {:elapsed-ms 101665.764631
               :ms-per-iteration 1016.65764631}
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
 :validation/type :equivalent-effects-chaos-v1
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

这些验证说明现有常规生成轨迹保持有效、静止且无遗留资源；它们的生成器没有覆盖 owner-less
Process start、operation ID alias、namespaced stop Recovery collision、矛盾结果 union、孤立 surrogate、
active task oracle 或 post-commit hook 异常，因此不能关闭本轮发现项。

## 10. 退出条件

第十三轮 Gate 至少满足以下条件后，才可以重新评估本地条件化关闭：

1. 任意 `:process/start` 都必须有且仅有一个 Kernel-owned owner reservation；省略/伪造 owner 在
   Adapter 前零 effect 拒绝；
2. Process external identity 在所有 live owners 间唯一且与完整 provenance 闭合；stop/inspect 对
   PID + start instant + owner 做一致验证；
3. 每个 Process stop Recovery 的 ID、parent、token 和 Process 指针双向一致，任意 exact EDN ID 不碰撞；
4. Adapter result 是 exact disjoint union；所有 tag/status 被穷尽解释并绑定 requested subject；
5. durable admission 和 content hashing 建立在同一 UTF-8 byte fixed point 上，Memory/File outcome 与
   offset 完全一致；
6. independent Journal fold 覆盖 Process task 全部状态改变，mutation oracle 对这些事件敏感；
7. Recovery runner 能区分未提交、提交不确定和 post-commit failure；已提交成功绝不因 hook 失败
   Manualize；
8. 本轮十二条建议反例测试、全量 CI、JAR、lint、soak、chaos、backend differential 全部通过；
9. 证明义务、refinement、假设账本、实施状态只在代码与反例证据一致后同步；
10. 最后分别完成 R9 目标环境验收和未参与实现者 L5。

## 11. 最终判定

本轮判定为 **FAILED**。

更精确地说：

- 第十二次报告的九个原始定向回归通过，说明对应局部修复真实存在；
- S12-2 在本轮审查路径中保持关闭，S10-3 继续保持关闭；
- S12-1、S12-3～S12-7 因相邻反例只保留原始窄义关闭，整体重新打开；
- 另有独立的 namespaced Process stop Recovery ID 碰撞；
- 四个 P0 足以阻止发布和“论文同等效果”声明，三个 P1 足以阻止 durable/refinement/crash-prefix
  证明闭包；
- R9 与 L5 仍 pending，但不再是唯一剩余工作。

在第 10 节退出条件满足前，项目仍应表述为：

> 已具备大量本地安全性、恢复性和 refinement 证据的函数式内核原型；尚不能替代论文本身的内核
> 设计，也尚未达到论文同等效果。

## 12. 实施者修复记录（2026-08-18）

本节记录报告完成后的实现与验证，不改写第 1～11 节在原复核基线上的历史结论，也不构成未参与实现者
L5 签署。

### 12.1 S13-1～S13-4（P0）

- Kernel 的 Intent 与 Receipt admission 都拒绝缺少 `:effect/owner` 的 `:process/start`；owner-less fresh-JVM
  普通 Outbox 路径在 dispatch/Adapter 前失败且不留下 PID、marker 或 Receipt；
- Process external ref 对 Intent、operation、owner、Generation、Activation、domain、fence 与 idempotency
  provenance 做 content addressing。in-memory handle 与 durable marker 都保存并核对 PID、start instant、
  owner 和 subject identity；多个 marker 或 identity 不一致返回 conflict，绝不终止另一进程；
- stop Recovery ID 改为完整 Process/start Receipt/token provenance 的 content ID；首次 stop admission 拒绝
  已有不匹配 ID，Kernel invariant 同时验证 Process → Recovery 与 Recovery → Process 的 parent/token 闭包；
- Adapter result protocol 升为 v2。execute/reconcile/recover/inspect 各自使用 exact、tagged、versioned、
  subject-bound disjoint union；矛盾/extra/missing/wrong-subject 结果在 retry/execute 前 terminalize。
  Recovery `failed`、`conflict`、`unknown` 均不写 step result 或 complete。

### 12.2 S13-5～S13-7（P1）

- canonicalizer 升为 v3。`canonical-bytes` 使用 REPORT 模式的 UTF-8 encoder/decoder，并要求 EDN reader
  value equality；`sha256`、Memory Journal 和 File Journal 共用该 byte fixed point，孤立 surrogate 在
  state/offset 推进前一致拒绝；deployment evidence 也必须精确声明 v3；
- independent oracle 的 event schema/fold/observable 补齐 Process task begun、completed、cancelled 以及
  terminal result/reason；对应 mutation 会造成 differential mismatch；
- Recovery step result 使用稳定 request key 查询当前 State 与 Journal batch。State 已提交后的
  `:kernel/state-published` hook 异常是 notification failure，不产生 Manual；Journal-only commit 等待 replay，
  同 runtime 不重复 Adapter；只有确认未提交的 publication failure 才进入 fixed Manual terminal。

### 12.3 长期反例与验证

第 8 节列出的十二个建议测试名均已加入；其中三种 Recovery 负状态逐一走真实 runner，矛盾 reconciliation
还断言第二次调用零 retry、`execute!` 零调用。UTF-8 测试同时比较 Memory/File admission 和 offset，构成
跨 Journal backend differential。

```text
Ran 227 tests containing 2022 assertions.
0 failures, 0 errors.
Writing pom.xml...
Copying source...
Building JAR... target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar
```

- JAR `unzip -t`：无 archive error；
- clj-kondo（`src`、`test`、`reference-paper-model/src`）：0 errors，0 warnings；
- `git diff --check`：通过；
- soak 100：`valid-state? true`、`quiescent? true`、最终 obligation/pending/manual/borrower/process 为 0，
  report `validation-report:sha256:1ffb7a25a973c63319cf28fa5c51b2c49190356fdb9f89cd835062b53d9be8ec`；
- chaos 100（seed `20260818`）：`valid-state? true`、`quiescent? true`、`manual-count 0`、最终集合归零，
  report `validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43`。

### 12.4 实施者判定

第 10 节中可由本仓库完成的 1～9 项退出条件已满足，S13-1～S13-7 恢复为“实施者本地条件化关闭”。
这不改写原报告的独立复核结论，也不完成第 10 项：R9 目标环境、跨进程 writer fencing、真实目标
Adapter/Journal/Process/容器证据、1000+ 轮目标 chaos 与未参与实现者 L5 仍 pending。发布级别继续限定为
“面向论文同等效果的实现原型”。
