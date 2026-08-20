# Cordure v0.3 第十一次修复后代码复核报告

状态：**未通过；第十轮指定的六个原始定向回归、完整 CI、JAR、lint、soak 与 chaos 均通过，
但相邻状态空间仍存在两个 P0、四个 P1 确定性反例。S10-3 继续保持关闭；S10-1、S10-2、
S10-4、S10-5 只能保留其原始窄义轨迹的关闭结论，整体 Gate 重新打开。R9 目标环境验收与
未参与实现者 L5 仍 pending，但不是当前唯一阻塞项**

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
- [第十次修复后复核报告](code-review-follow-up-v0.3-round-10.zh.md)
- [修复任务 v0.3](code-review-remediation-tasks-v0.3.zh.md)

> 本文复核第十次报告末尾“实施者修复记录”及其对应代码。第十次报告与实施记录保留为历史证据；
> 当前复核判定以本文为准。本文只新增复核报告，不修改源代码、测试或既有证明/状态文档，也不
> 构成未参与实现者 L5 签署。

## 1. 总体结论

第十轮修复包含多项真实、可独立复现的改进：

- Process stop 已从 Process State 重载 start Recovery Token，并拒绝调用者提供的另一枚真实 Token；
- active Production Generation 已在 Candidate abort effect 前被拒绝；
- 正常 inspection 已具有 Receipt-backed subject、durable Intent 和 terminal Receipt；
- late-command wrong Token 已在 Journal admission 前零事件拒绝；
- `Cons`/`LazySeq` 原始反例已关闭，String canonicalizer v2 保留原始 Unicode code points；
- Adapter 正常返回非 strict EDN release result 时只调用一次，并 durable Manualize；
- 第十轮指定的六个定向测试、197/1770 完整 CI、JAR、lint、soak 100 与 chaos 100 全部通过。

因此，本文保留“第十轮指定的原始反例已经修复”这一局部结论。

但是，把验证面扩展到 authority 的**唯一所有权**、durable workflow 的**每个崩溃前缀**、编码器的
**真实往返值域**、异常通道的**闭合表示**以及独立 oracle 的**完整事件副作用**后，仍可构造六类
确定性反例：

1. 同一 trusted Process start Receipt 可以绑定两个 Process；停止影子 Process 会删除真实 Process 的
   外部资源，而真实 Process 仍为 running，`valid-state?` 仍为 true；
2. inspection Intent 在 `intent/create` 后崩溃，会由 Supervisor 经通用业务 dispatcher 重放为
   `execute!`/`reconcile!`，而不是 `inspect!`；inspection entity ID 还会在 strict EDN gate 前进入
   Kernel map lookup；
3. Process start 的 Receipt 与 Process provenance 分属两个 Journal batch；二者之间崩溃会遗留
   `starting` Process、已成功 Receipt 和仍存活外部资源，但 Supervisor 不会计划该 Process；
4. strict EDN 白名单仍接受不能通过 FileJournal `encode -> read -> =` 合同的 `Float` 和 NaN，导致
   MemoryJournal 与 FileJournal admission 分裂；
5. Adapter 抛出的 `ExceptionInfo` 若携带非 durable `ex-data`，release 失败 Receipt 自身无法编码，Intent
   保持 dispatched，再次调度会重复物理 effect；
6. 独立 Journal effect oracle 没有实现 `:intent/manual` 对 physical Lease 的 `:orphaned` 副作用，真实
   S10-5 轨迹在 Kernel 与独立 fold 之间已经不等价。

前两项可导致错误外部删除/写入或在 authorization 前执行宿主代码，属于发布阻断级 P0。后四项分别
造成资源无人接管、durable backend 语义分裂、无限重复 effect，以及证明 oracle 与被证明对象不一致，
属于 P1。它们均可在本地确定性复现，不依赖目标云环境或真实 Provider。

截至当前基线，更准确的项目级结论仍是：

> 面向论文同等效果的实现原型；尚未成为已验证的替代内核。

## 2. 复核方法与证据边界

本轮继续使用 MU（Minimum Update）约束结论：只接受当前代码、Journal 轨迹、真实 Adapter 调用计数和
独立 fold 所强制支持的结论，不把相邻但尚未验证的性质带入已关闭 Gate。特别区分：

- Receipt 是 authentic/trusted，不等于它已经唯一归属于一个 Process；
- provenance 内各字段彼此一致，不等于同一 provenance 不能被另一个 owner 重用；
- Process stop 不再接受 wrong Token，不等于 Process start Receipt 已具有 consume-once 语义；
- inspection 已先写 durable Intent，不等于 crash recovery 会按 inspection 语义重放该 Intent；
- happy-path inspection 调用 `inspect!`，不等于 Supervisor 对 pending/dispatched inspection 也只调用
  `inspect!`；
- 一个值属于 exact JVM class 白名单，不等于该值是当前 canonical EDN encoder/reader 的不动点；
- Adapter 正常**返回**非法值后会 Manualize，不等于 Adapter **抛出**携带非法 `ex-data` 的异常也能
  durable 收敛；
- Kernel State 合法且业务测试通过，不等于独立 Journal fold 已覆盖该 Event 的全部派生副作用；
- CI、soak 与 chaos 只约束被生成轨迹，不能反驳 generator 未生成的 Receipt alias、精确 crash prefix、
  hostile exception evidence 或 scalar round-trip 反例。

六个反例的存在性判断置信度约为 0.99（doxa，computed carefully）。这不是穷尽性形式证明，也不声称
其余状态空间不存在反例。仓库指令要求命中条件时调用 `$consult-expert`，但当前环境没有提供对应
skill/tool；因此本轮没有把外部专家意见计入证据，R9/L5 继续保持 pending。

## 3. Findings

### S11-1 — P0：同一 trusted Process start Receipt 可重复绑定多个 owner

#### 根因

[`process-start-provenance`](../src/ca/jhuo/cordure/kernel.clj#L823) 会验证 Receipt/Intent 是 trusted、状态为
`succeeded`，并检查 Generation、Activation、operation、adapter 等字段一致；但是其 semantic preimage
不包含 `process/id`，也不检查该 Receipt 是否已经被另一个 Process 消费。

[`process/change-status`](../src/ca/jhuo/cordure/kernel.clj#L1263) 在 `starting -> running` 时接受调用者提供的
`:start/receipt-id`，只调用上述 provenance 构造函数。于是同一 Receipt 可以对任意具有相同
Generation/Activation 的 Process 重复生成完全相同的 `:start/provenance`。

[`valid-state?` 的 Process provenance closure](../src/ca/jhuo/cordure/kernel.clj#L4367) 逐个检查 Process 到
Receipt/Intent 的字段闭合，却没有反向检查：

```text
trusted Receipt -> exactly one effect-owning entity
```

也没有跨 Process/Lease 的统一 Receipt consume-once registry。

#### 确定性反例

通过生产公开调用链执行：

1. 正常启动 Process A，获得真实 start Intent、trusted Receipt、Recovery Token 和外部资源；
2. 在同一 Generation/Activation 下注册 Process B，并推进到 `starting`；
3. 使用 Process A 的 `:start/receipt-id` 将 Process B 推进到 `running`；
4. 调用正常 `stop-process!` 停止 Process B。

结果：

```clojure
{:owner-status :running
 :alias-status :stopped
 :owner-resource-present false
 :same-provenance true
 :valid true}
```

Process B 从自己的 State 重载了“合法”的 Token，因此 S10-1 的 wrong-token guard 不会拒绝。Adapter 删除
Process A 的真实外部资源；Process A 仍被 Kernel 记录为 running，而 State 仍通过 invariant。

在停止 B 之前，A 与 B 也可以同时处于 running、共享完全相同的 effect provenance；B 能借此通过
inspection authority 检查。这说明当前 closure 证明了真实性，但没有证明唯一所有权。

#### 影响

- 重新打开 S10-1，并使 S10-2 的 subject authority 依赖可别名化；
- 破坏 E1 状态保持：State 允许两个 owner 对应同一独占外部 effect subject；
- 破坏 E3/E8：一个 owner 的终止恢复可以删除另一个仍存活 owner 的外部资源；
- 当前 Process provenance invariant 无法检测该错误。

#### 修复与验收条件

1. Process start Intent 必须在 effect 前持久绑定 `process/id`，Receipt 只能完成该预绑定 Process；
2. 建立 Kernel-owned、永久 consume-once 的 effect Receipt tombstone/ownership registry；
3. Registry 必须跨 Process、physical Lease 及其他 effect-owning entity 统一，除非 grammar 显式声明可
   fan-out 的共享语义；
4. Receipt admission 与 owner provenance attachment 必须在同一 Kernel event batch 中原子完成；
5. `valid-state?` 增加 Receipt 到 owner 的反向唯一性与 owner/Receipt 双向闭包；
6. 增加 Process→Process、Process→Lease、restart、checkpoint 和 compaction 后重复消费 Gate；所有拒绝
   都必须发生在 Adapter/inspection 前且 Journal 不产生错误 ownership event。

### S11-2 — P0：durable inspection Intent 在崩溃恢复时会退化为业务 effect Intent

#### 根因 A：inspection 没有独立的 replay grammar

[`inspect-external!`](../src/ca/jhuo/cordure/dispatcher.clj#L279) 创建的 Intent 使用
`:intent/kind :entity/inspect`，但从 source Intent 继承 `:operation`、Grant、Generation、Activation、Catalog
与 Fence。正常调用在持久化 `intent/create` 和 `intent/dispatch` 后直接调用 `adapter/inspect!`。

然而：

- [`special-intent-kinds`](../src/ca/jhuo/cordure/kernel.clj#L64) 不包含 `:entity/inspect`；
- [`recovery-plan`](../src/ca/jhuo/cordure/supervisor.clj#L108) 把所有 pending/dispatched 非 release Intent
  收入通用恢复计划；
- [`recover-runtime!`](../src/ca/jhuo/cordure/supervisor.clj#L199) 对这些 Intent 调用通用
  `dispatcher/dispatch-intent!`；
- [`dispatch-intent!`](../src/ca/jhuo/cordure/dispatcher.clj#L545) 没有 inspection 分支。pending Intent 会进入
  `execute!`，dispatched Intent 会先 `reconcile!`，并可能再次进入 `execute!`。

因此，“持久化 inspection Intent”与“可按 inspection 语义恢复”是两个不同性质；当前只实现了前者。

#### 确定性反例 A：create 后崩溃，restart 执行业务写 effect

使用 crash injection 在 inspection `intent/create` 已 durable、`intent/dispatch` 尚未发生时终止调用；重启后
让 Supervisor 处理该 pending Intent。source Intent 的 `:operation` 为 `:process/start`。

结果：

```clojure
{:crash-error :test/crash
 :pending-kind :entity/inspect
 :pending-operation :process/start
 :adapter-calls [[:execute :entity/inspect]]
 :final-status :succeeded
 :valid true}
```

一个应为只读的 inspection 在 crash recovery 后进入业务 `execute!`，并被记录为成功。若真实 Adapter 依照
`:operation` 写入外部系统，这会在 restart 时产生未授权业务 effect。

#### 根因与反例 B：hostile entity ID 在 strict gate 前参与 map lookup

[`inspection-subject`](../src/ca/jhuo/cordure/dispatcher.clj#L234) 直接使用调用者提供的 `entity-kind/entity-id`
读取 State。`inspect-external!` 在此之前没有对二者执行 exact strict EDN gate。

当 Process map 进入 `PersistentHashMap` 表示后，传入带副作用 `hashCode` 的宿主对象作为 entity ID，得到：

```clojure
{:host-hash-calls 1
 :error/type :inspection/entity-authority
 :offset-unchanged true
 :valid true}
```

虽然最终 authority check 拒绝且 Journal 未写入，但宿主代码已经在 Kernel lookup 阶段执行。“最终拒绝”
不能替代“在任何求值前拒绝”。

#### 影响

- 重新打开 S10-2；
- 破坏 E3/E6/E8：restart 会把 read workflow 重放为 write workflow，且终止语义依赖通用业务 dispatcher；
- inspection 的 durable Intent/Receipt 证据目前只覆盖无崩溃 happy path；
- exact EDN boundary 尚未覆盖 inspection lookup 的完整入口。

#### 修复与验收条件

1. 在任何 State lookup、hash、compare 或 content hash 前，对 `entity-kind/entity-id` 做 exact strict EDN gate；
2. 把 `:entity/inspect` 纳入 Kernel-owned special/internal workflow grammar；
3. 为 inspection 定义独立 replay executor：restart 后只能调用 `inspect!`，或在结果不可判定时 durable
   Manualize；绝不能进入业务 `execute!`/`reconcile!`；
4. inspection 的 operation attribution 必须与 source business operation 分离；source 只能作为受信 provenance，
   不能决定重放执行器；
5. 持久化足够的 entity subject/preimage，使 pending、dispatched、Adapter-returned、Receipt-recorded 每个
   crash prefix 都可确定恢复；
6. 对上述每个 prefix 增加 restart Gate，并断言 `execute!`/business `reconcile!` 调用计数恒为零；
7. hostile ID 的 `hashCode`、`equals`、comparator 和 sequence 求值计数必须全部为零。

### S11-3 — P1：Process start 的 effect Receipt 与 owner provenance 不是崩溃原子的

#### 根因

[`start-process!`](../src/ca/jhuo/cordure/lifecycle.clj#L623) 依次提交多个独立 durable 动作：

```text
process/register
process/change-status -> starting
intent/create
intent/dispatch + adapter effect + receipt/record
process/change-status -> running + start/receipt-id
```

Receipt 已 durable 与 Process 绑定 `:start/provenance` 之间存在独立 Journal crash window。若 JVM 在 Receipt
写入后、`:running` command 前退出，外部资源和 succeeded Receipt 都存在，但 Process 仍为 `starting` 且
没有 `external-ref`/provenance。

[`Supervisor recovery-plan`](../src/ca/jhuo/cordure/supervisor.clj#L143) 只计划具有 `external-ref` 且非终态的
Process；此时 Intent 已 succeeded，不属于 pending Intent，因此两条恢复索引都会跳过该前缀。

#### 确定性反例

在 Receipt durable 后模拟进程崩溃，关闭并从 Journal 重启，再执行 `supervisor/recover-runtime!`：

```clojure
{:receipt-status :succeeded
 :external-still-present true
 :process-status :starting
 :process-provenance nil
 :planned-processes []
 :manual []
 :errors []
 :valid true}
```

系统既没有完成 Process ownership，也没有释放外部资源或产生 Manual obligation；`valid-state?` 仍接受该
状态。这不是最终一致等待，而是没有任何 durable continuation 的静止泄漏。

#### 影响

- 重新打开 S10-1 的完整 Process provenance 主张；
- 破坏 E1/E3/E6/E8：effect 已发生但没有 owner、恢复任务或有限人工终态；
- soak/chaos 未覆盖 Receipt-recorded 与 Process-linked 之间的精确 crash prefix。

#### 修复与验收条件

1. effect 前建立 durable Process-start workflow，并预绑定 Process ID、Intent ID、预期 Receipt subject；
2. trusted Receipt admission 与 Process provenance/status attachment 必须由一个 Kernel decision/event batch
   原子完成；
3. 若 effect 已发生但 Receipt 尚未写入，restart 必须按同一 Intent reconciliation，而不是另建 effect；
4. Supervisor 必须覆盖所有非终态 Process-start phases，不能以已有 `external-ref` 作为唯一索引条件；
5. 每个 crash prefix 最终只能收敛到：唯一 running owner、已确认 cleanup，或 durable Manual；
6. 增加 register、starting、intent-created、dispatched、effect-returned、receipt-recorded、owner-linked 每个
   边界的 fresh-JVM Gate，并断言无无人拥有的外部资源。

### S11-4 — P1：strict EDN scalar 白名单大于 FileJournal 可往返值域

#### 根因

[`scalar-edn-classes`](../src/ca/jhuo/cordure/canonical.clj#L97) 接受 `java.lang.Float` 和
`java.lang.Double`，其中包括 Float 精度值和 NaN。MemoryJournal 只依赖 strict EDN admission；
[`stable-payload-bytes`](../src/ca/jhuo/cordure/journal.clj#L78) 还要求：

```clojure
(= original (edn/read-string (canonical-edn original)))
```

这个等式对当前白名单中的部分值不成立：

```clojure
{:value 0.1
 :class java.lang.Float
 :encoded "0.1"
 :decoded-class java.lang.Double
 :equal false
 :strict true}

{:value ##NaN
 :class java.lang.Double
 :encoded "##NaN"
 :decoded-class java.lang.Double
 :equal false
 :strict true}
```

Float 被 EDN reader 重建为 Double，且数值不等；NaN 按定义不等于自身。exact class whitelist 只防止宿主
子类执行，不能替代 encoder/reader closure。

#### 确定性 backend differential

向使用 MemoryJournal 与 FileJournal 的两个完整 Coordinator 提交同一含 Float 的 durable command：

```clojure
{:memory {:status :recorded}
 :file {:error :journal/encoding-roundtrip}
 :memory-offset 5
 :file-offset 3
 :memory-valid true}
```

Memory backend 已接受并推进 State，File backend 在 frame encoding 时拒绝。同一 Kernel command 因后端不同
获得不同 admission 语义。

#### 影响

- 重新打开 S10-4；Cons/LazySeq 与 Unicode 的原始修复仍有效，但“统一 durable representation”整体不成立；
- 破坏 E2/E7：同一输入不能跨 Journal backend 得到相同 Refold 与静止态；
- 影响 checkpoint、compaction、restart 以及所有以 canonical bytes 为 trust root 的证明链。

#### 修复与验收条件

1. 将 durable domain 定义为固定 encoder/reader 下的 round-trip fixed-point set，而不只是 class set；
2. 直接、保守的修复可拒绝 Float 和所有非 finite Double；若选择 normalization，则必须在 content hash、State lookup、
   Journal admission 前统一完成，并以 normalized value 作为唯一 Kernel 输入；
3. 枚举并测试全部允许 scalar class 的边界值，包括 Float、Double、NaN、±Infinity、-0.0、BigDecimal、
   BigInt、Ratio、Character、Symbol 和 Keyword；
4. Memory/File Journal、checkpoint、compaction、restart 对每个值必须同受理或同拒绝，且拒绝时零状态推进；
5. 用生成式 differential 测试约束“strict admitted iff stable encoder round-trips”，不能只保留几个样例。

### S11-5 — P1：Adapter 异常携带非 durable evidence 时会重复 release effect

#### 根因

[`execute-release!`](../src/ca/jhuo/cordure/dispatcher.clj#L437) 已正确处理 Adapter **返回**非 strict EDN
result 的路径：在边界返回后立即验证，并通过 `durable-dispatch-failure!` 写入 Manual。

但 Adapter **抛出** `ExceptionInfo` 时，异常分支把未经验证的
`(:error/type (ex-data error))` 原样放进 failed Receipt：

[`dispatcher.clj:466-483`](../src/ca/jhuo/cordure/dispatcher.clj#L466)

```clojure
{:message (.getMessage error)
 :error/type (or (:error/type (ex-data error))
                 :lease/release-failed)}
```

若该值是宿主对象，`release-receipt` 的 content hash/Journal admission 会再次失败。这个失败发生在 catch body
内部，不会被同一个 `try` 的后续 catch 接住，因此既没有 Receipt，也没有 Manual。

同时，`dispatch-intent!` 先按 `:intent/kind :lease/release` 进入 `execute-release!`，再考虑普通 dispatched
reconcile 路径；所以 retained dispatched Intent 会再次调用 `recover!`。

#### 确定性反例

自定义 Adapter 每次先执行并计数物理 release，再抛出：

```clojure
(ex-info "adapter failed" {:error/type (Object.)})
```

连续经公开 dispatcher 调度同一 Intent 两次：

```clojure
{:adapter-calls 2
 :lease-state :releasing
 :intent-status :dispatched
 :receipt-count 0
 :valid true}
```

第一次调用没有 durable terminal evidence；第二次调用重复物理 effect。`valid-state?` 只看到一个合法的
dispatched workflow，无法判断外部 effect 已执行两次。

#### 影响

- 重新打开 S10-5 的整体 terminal contract；正常非法 returned result 的原始 Gate 仍保持关闭；
- 破坏 E3/E6/E8：异常通道可以无限重试且不进入 Manual/blocked；
- 原始 `ex-data` 还可能在 content hash、打印、比较阶段执行宿主代码；
- inspection 的异常 Receipt 也存在直接复制 `:error/type` 的相邻风险，修复不应只覆盖 release。

#### 修复与验收条件

1. 所有 Adapter boundary 的异常必须先投影为 Kernel-owned closed evidence schema；
2. 不持久化 raw `ex-data`。`:error/type` 只接受明确 keyword allowlist，否则归一化为固定
   `:adapter/exception`；message 也应经过长度/表示约束；
3. terminal failure event 必须只由常量和已验证 scalar 构造，保证其 canonicalization 不会再次失败；
4. execute、reconcile、recover/release、inspect 与 Supervisor exception path 使用同一 sanitizer；
5. 对 Object、metadata、Cons/LazySeq、Float/NaN 及异常 getter 行为增加 hostile evidence Gate；
6. 每个 Gate 必须断言 Adapter 调用恰好一次，随后 durable Receipt 或 Manual/blocked，restart 后不重复 effect。

### S11-6 — P1：独立 Journal oracle 遗漏 `:intent/manual` 的 Lease 副作用

#### 根因

Kernel 的 [`evolve :intent/manual`](../src/ca/jhuo/cordure/kernel.clj#L3749) 除了把 Intent 标记为
`:manual-reconciliation`，还会在该 Intent 为 `:lease/release` 时把对应 Lease 置为 `:orphaned`。

独立 Journal fold 的 [`:intent/manual`](../src/ca/jhuo/cordure/equivalence.clj#L259) 只更新 Intent status/manual
evidence，没有更新 Lease。两者对同一 Event 的可观察语义已经不同。

#### 确定性反例

运行 S10-5 已修复的“Adapter 返回非法 Object result”真实轨迹，并分别读取 Kernel State 与独立 Journal fold：

```clojure
{:adapter-calls 1
 :kernel-lease-state :orphaned
 :journal-lease-state :releasing
 :equivalent false
 :kernel-valid true}
```

也就是说，业务修复确实阻止了重复 effect，但当前独立 oracle 会把这条真实生产轨迹判为不等价；现有
定向测试没有把该完整 observable differential 纳入 Gate。

#### 影响

- 重新打开 S10-5 的 equivalence 证据面；
- 破坏 E2/E7 的当前 L4 论证：独立 Refold 不是 Kernel event semantics 的完整独立实现；
- oracle 漏项会让 mutation test 的方向依赖被修改一侧，不能可靠证明可观察面已闭合。

#### 修复与验收条件

1. 独立 fold 对 `:intent/manual` 实现 lease/release 的 `:orphaned` 副作用，但不得直接调用 Kernel evolve；
2. 审计本轮新增 Event 的全部多实体副作用，而不只补这一个 case；
3. S10-5 真实 Adapter 轨迹必须直接断言 Kernel、Journal fold 与真实外部 observation 三侧等价；
4. 分别 mutation Kernel、独立 fold、Journal event 和外部 observation，确保任一侧偏差都会使 Gate 失败；
5. 把该 differential 纳入完整 CI，而不是保留为临时 REPL 验证。

## 4. 已确认有效的第十轮修复

### 4.1 S10-1 的原始 wrong Token 与 active Production 轨迹已关闭

`stop-process!` 会从 Process provenance 重载 Token，并在调用者提供不同 Token 时于 effect 前拒绝。Candidate
abort 也会在 active Production 上零 Adapter 调用拒绝。这两个原始 Gate 均通过。

本轮重新打开的是更强性质：**正确 Token 所依据的 Receipt 是否只属于一个 Process**，以及 Process start
是否覆盖所有 crash prefix；这不否定原始 substitution/role 修复。

### 4.2 S10-2 的正常 inspection authority/Intent/Receipt 路径已关闭

正常无崩溃调用会从 Kernel entity 重载 Receipt-backed subject，持久化 inspection Intent/dispatch，并记录
terminal Receipt；raw adapter/domain/external-ref overload 继续拒绝。

本轮重新打开的是 inspection Intent 的 restart executor 与 admission-before-lookup，而不是恢复 raw inspect API。

### 4.3 S10-3 继续关闭

late-command wrong Token 在 plan append 前按 Intent identity 拒绝；定向测试证明 Journal offset、Command link 与
Recovery map 均不变。本轮未找到相反证据，S10-3 保持关闭。

### 4.4 S10-4 的 Cons/LazySeq 与 Unicode 原始轨迹已关闭

`Cons` 已从 durable list class set 排除，拒绝时不遍历 LazySeq 尾部；canonicalizer v2 保留原始 String code
points，分解 Unicode 在 Memory/File/restart 中语义一致。

本轮新反例位于 scalar round-trip domain，说明原始样例关闭，但统一表示的全称命题尚未成立。

### 4.5 S10-5 的非法 returned result 单次调用路径已关闭

Adapter 正常返回包含 Object 的 release result 后，effect 只调用一次，Intent durable Manualize，Lease 进入
`:orphaned`。本轮新反例来自 Adapter-thrown ExceptionInfo，以及该成功修复轨迹未被独立 fold 正确重建。

## 5. S10 Gate 复核矩阵

| Gate | 第十轮原始修复证据 | 第十一次相邻反例 | 当前判定 |
|---|---|---|---|
| S10-1 Process/Transition provenance | wrong Token 与 active Production effect 前拒绝 | Receipt 可绑定多个 Process；Receipt 与 owner link 存在 crash window | **整体重新打开** |
| S10-2 inspection authority | happy path 有 Receipt-backed entity、durable Intent/Receipt | restart 经通用 dispatcher 执行业务 effect；host ID 在 gate 前 lookup；alias Process 借用 authority | **整体重新打开** |
| S10-3 late-command atomic admission | wrong Token 零事件拒绝 | 本轮未发现相反证据 | **保持关闭** |
| S10-4 durable representation | Cons 零求值拒绝；Unicode v2 跨后端一致 | Float/NaN 不是 encoder round-trip fixed point | **整体重新打开** |
| S10-5 invalid release terminality | 非法 returned result 一次调用后 Manualize | hostile ExceptionInfo evidence 重复 effect；独立 fold 漏 Lease orphaned | **整体重新打开** |

“整体重新打开”不撤销原始测试的正面证据；它表示原始测试覆盖的样例不足以支持该 Gate 的全称架构声明。

## 6. 对论文同等效果主张的影响

### 6.1 当前不能成立的结论

1. **E1 状态保持完整成立**：Receipt alias 与 owner-less Process start prefix 都能通过 `valid-state?`；
2. **E2 重建精确性达到 L4**：Memory/File admission 分裂，独立 fold 又遗漏真实 Event 副作用；
3. **E3 终态恢复完整成立**：错误 owner 可删除真实资源，start crash prefix 可永久遗留无人接管资源；
4. **E6 明确终止完整成立**：hostile exception evidence 会使 release 重复执行而无 durable terminal state；
5. **E7 静止态规范形完整成立**：backend 和 independent fold 对同一 durable 输入得出不同状态；
6. **E8 边界恢复完整成立**：inspection restart 可执行错误 operation，release exception path 可重复 effect；
7. **R9/L5 是唯一剩余工作**：当前仍有与目标环境无关的本地确定性 P0/P1 Gate。

### 6.2 仍然有效的局部证据

- 第十轮六个定向回归全部通过，证明其明确样例没有回归；
- 197 tests / 1770 assertions 的完整 CI、JAR 与 lint 证明已覆盖主工作流在当前测试分布下稳定；
- soak 100 与 chaos 100 均 valid/quiescent，最终无遗留 obligation/borrower/manual/process；
- active Production Candidate abort、late wrong Token、Cons LazySeq、Unicode 与普通 invalid returned result 的
  原始路径可继续记为本地关闭；
- 本轮反例是相邻状态空间扩展，不要求否定第十轮实现中的所有改进。

这些证据支持“实现原型持续收敛”，不支持“已经达到论文同等效果”或“只剩外部验收”。

## 7. 建议修复顺序

### 第一阶段：关闭 authority alias 与 inspection 错误 effect（P0）

1. 引入跨 owner 的 trusted effect Receipt consume-once/ownership registry；
2. 在 start effect 前把 Process ID 纳入 Intent/Receipt subject；
3. 将 inspection 定义为独立 special workflow，并实现专用 crash replay；
4. 将 inspection entity kind/ID 的 strict gate 移到所有 State lookup 前；
5. 先加入 Process alias 删除和 inspection crash replay 两个红色 Gate，再修改实现。

### 第二阶段：关闭 Process start crash window 与异常无限重试（P1）

1. 将 Receipt admission 与 Process provenance attachment 合并为原子 Kernel batch；
2. 为 Process start 的所有 crash prefix建立显式 durable continuation；
3. 建立 Adapter exception sanitizer，并统一覆盖 execute/reconcile/recover/inspect；
4. 验证 hostile exception 下只调用一次 effect，restart 后保持 Manual/blocked。

### 第三阶段：闭合 durable value domain 与独立 oracle（P1）

1. 以 encoder round-trip fixed point 定义 durable scalar domain；
2. 对所有允许 scalar 做 Memory/File/checkpoint/restart differential；
3. 补齐 `:intent/manual` 与其他多实体 Event 的独立 fold；
4. 将真实外部 observation 的三侧 mutation Gate 纳入 CI。

## 8. 独立验证结果

### 8.1 第十轮定向回归

独立运行以下六个第十轮测试：

```text
candidate-abort-rejects-active-production-generation-before-effect
process-stop-rejects-authentic-token-for-different-resource
process-inspection-requires-receipt-provenance-and-durable-intent
late-command-rejects-wrong-intent-token-before-plan-append
durable-representation-is-identical-across-memory-file-and-restart
invalid-release-result-manualizes-without-repeating-effect
```

结果：

```text
Ran 6 tests containing 38 assertions.
0 failures, 0 errors.
```

### 8.2 完整 CI、JAR 与静态检查

```text
clojure -T:build ci
Ran 197 tests containing 1770 assertions.
0 failures, 0 errors.

JAR: target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar

clj-kondo --lint src test reference-paper-model/src
0 errors, 0 warnings

git diff --check
passed
```

### 8.3 Soak 100

```text
valid-state? true
quiescent? true
journal/offset 1304
final live generations/roots/blobs: 1/1/1
final obligations/pending/manual/borrowers/processes: 0/0/0/0/0
report: validation-report:sha256:c69f53e6f04d0279dacaa293005b77f93771faef1d704ad47cc452218e60edc5
```

### 8.4 Chaos 100

参数：`seed = 20260818`。

```text
valid-state? true
quiescent? true
journal/offset 1762
final live generations/roots/blobs: 1/1/1
final obligations/pending/manual/borrowers/processes: 0/0/0/0/0
candidate failures/cutovers/rollbacks/timeouts/restarts/worker crashes/provider failures:
14/86/17/29/9/7/5
report: validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43
```

这些绿色结果是有效正面证据；它们同时表明现有 generator 没有生成 Receipt alias、inspection Intent 的
create/dispatch crash prefix、Process Receipt/link crash prefix、Float/NaN backend differential、hostile
ExceptionInfo evidence 或 `:intent/manual` Lease oracle differential。

## 9. 下一轮统一退出条件

下一轮至少需要同时满足：

1. 一个独占 effect Receipt 在所有 owner 类型间只能消费一次；重复绑定在 effect/inspection 前拒绝；
2. Process start Intent/Receipt 明确包含 Process ID，Receipt admission 与 provenance attachment 原子完成；
3. Process start 的每个 fresh-JVM crash prefix 都收敛到唯一 owner、确认 cleanup 或 durable Manual；
4. inspection 是 Kernel-owned special workflow，pending/dispatched restart 永不调用业务 `execute!`/`reconcile!`；
5. inspection entity kind/ID 在任何 map lookup/hash/compare 前 exact gate，host method 调用计数为零；
6. durable scalar admission 与 canonical encoder round-trip domain 完全相同，Memory/File/checkpoint/restart
   对 Float、NaN 等边界值同受理或同拒绝；
7. 所有 Adapter exception evidence 均由 closed sanitizer 产生，hostile ex-data 后 Adapter 只调用一次并
   durable Manualize/blocked；
8. 独立 Journal fold 完整重建 `:intent/manual` 的 Lease 副作用，真实 S10-5 轨迹三侧等价；
9. `valid-state?` 能检测 Receipt alias、owner-less succeeded Process start、inspection replay role mismatch 和
   oracle observable divergence；
10. 本文六个反例 Gate、现有定向回归、完整 CI、JAR、lint、`git diff --check`、soak 与 chaos 全绿，证明
    义务、refinement、假设账本和实施状态同步后，才进入 R9 目标环境验收与未参与实现者 L5 复核。

建议新增至少以下确定性回归：

```text
process-start-receipt-is-consumed-once-across-processes
effect-receipt-cannot-alias-across-process-and-lease
process-start-receipt-link-is-crash-atomic
inspection-pending-restart-never-dispatches-business-effect
inspection-dispatched-restart-uses-only-inspection-replay
inspection-rejects-hostile-entity-id-before-lookup
float-and-nan-have-identical-memory-file-admission
adapter-exception-evidence-manualizes-without-repeating-release
lease-release-manual-event-folds-identically-in-independent-oracle
```

任何一项缺失，都只能标记为“原始局部反例已修复”或“实施者本地条件化关闭”，不能声明 S10-1～S10-5
整体关闭，也不能声明已经达到论文同等效果。

## 10. 最终判定

第十轮修复并非无效：Process wrong Token、active Production abort、正常 Receipt-backed inspection、late-command
atomic admission、Cons/Unicode 以及普通 invalid returned result 的定向路径均有真实实现和绿色回归证据；
197/1770 CI、JAR、lint、soak 和 chaos 也全部通过。

但当前仍有两个 P0：同一 trusted Process start Receipt 可以被多个 owner 复用并删除真实 owner 的资源；
durable inspection Intent 在 restart 时会被通用 dispatcher 当作业务 effect 执行，且 hostile entity ID 会在
gate 前进入 Kernel lookup。另有四个 P1：Process start Receipt/link crash window 无 continuation、Float/NaN
导致 backend admission 分裂、hostile Adapter exception evidence 会重复物理 release，以及独立 Journal fold
遗漏 Lease Manualization 副作用。

所以，截至本代码基线：

> **第十一次复核未通过。S10-3 保持关闭；S10-1、S10-2、S10-4、S10-5 只保留原始窄义轨迹的关闭结论，
> 整体 Gate 重新打开。项目仍是面向论文同等效果的实现原型，不能声明已达到论文同等效果，也不能把
> R9/L5 视为唯一剩余工作。**

本文仅新增复核报告，没有修改源代码、测试或既有实施/证明文档；当前工作树中的其他修改仍属于实施者，
并保持未提交状态。

## 11. 实施者修复记录（2026-08-18）

S11-1～S11-6 已按本文退出门实施，以下仅为实施者本地条件化关闭，不构成独立 L5：

- Process start Intent effect 前预绑定 Process owner；成功 Receipt、统一 consume-once claim 与 Process
  provenance/running attachment 在单一 Journal batch 完成。全局 tombstone 跨 Process/Lease，invariant 提供
  owner↔Receipt 双向闭包；
- Managed Process start fresh-JVM matrix 覆盖 register 至 owner-linked 前缀，结果只可能为唯一 owner、
  确认外部对象不存在，或 durable Manual/orphaned；
- inspection 由 trusted private ingress 创建 Kernel-owned special Intent，operation 固定为 `:entity/inspect`；
  pending/dispatched replay 只调用 `inspect!`。entity kind/ID 在任何 Kernel lookup 前 exact strict gate；
- Float 和非 finite Double 从 durable scalar domain 排除；Memory/File/restart 同受理或同拒绝，并有生成式
  canonical reader fixed-point Gate；
- Adapter/Recovery/Supervisor exception 使用 constant-only closed evidence，不读取 raw ex-data/message getter。
  hostile release ExceptionInfo 产生 terminal failed Receipt，同 Intent 重放不重复 effect；
- independent Journal fold 已补齐 release `:intent/manual` 对 Lease 的 `:orphaned` 副作用；真实非法 result
  轨迹同时断言 Kernel、independent fold 和 physical call count。

最终本地复验：206 tests、1893 assertions，0 failures / 0 errors，JAR 构建成功；clj-kondo 0 error/
0 warning；`git diff --check` 通过。soak 100 为 valid/quiescent，report
`validation-report:sha256:28c6bc4dd8ea387aefa56924532dfe757deec4dcdecbc1dbd6cd83fcaad89348`；
chaos 100（seed `20260818`）为 valid/quiescent，report
`validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43`；二者最终
obligation/pending/manual/borrower/process 均为 0。

S10-3 保持关闭；S10-1、S10-2、S10-4、S10-5 在覆盖本文相邻反例后恢复为“实施者本地条件化关闭”。R9、
跨进程 writer fencing、真实目标 Adapter/容器证据与未参与实现者 L5 仍 pending，发布声明继续限定为
“面向论文同等效果的实现原型”。
