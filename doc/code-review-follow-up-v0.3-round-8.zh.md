# Cordure v0.3 第八次修复后代码复核报告

状态：**未通过；第七轮七个定向 Gate 的原始轨迹均已修复并通过回归，但扩展公开调用面后仍存在五个 P0、四个 P1 确定性反例。S7-2、S7-3、S7-5、S7-7 重新打开，S7-4 仅保持窄义关闭；R9 与未参与实现者 L5 仍 pending，但不是当前唯一阻塞项**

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
- [第七次修复后复核报告](code-review-follow-up-v0.3-round-7.zh.md)
- [修复任务 v0.3](code-review-remediation-tasks-v0.3.zh.md)

> 本文复核第七次报告末尾“实施者修复记录”及其对应代码。第七次报告和实施记录保留为历史证据；
> 当前独立复核判定以本文为准。本文只新增复核报告，没有修改源代码、测试或既有证明/状态文档，
> 也不构成未参与实现者 L5 签署。

## 1. 总体结论

第七轮修复包含多项真实且可独立复现的改进：

- Journal writer authority 已绑定 exact Coordinator identity，复制 record 或公开 raw restart 不能接管
  已受信 Journal；
- checkpoint envelope 已校验 Journal anchor、State root、offset、hash、schema 标签和 trust root，并在
  prefix 尚存时执行独立 replay；
- Recovery、abort、stop、late cleanup 与 Supervisor 的主要 effect 调用链已改用 trusted Dispatcher；
- Recovery fuel 已在 Adapter 调用之前持久化 reservation，并发 worker 共享同一个 reservation；
- Recovery token、handler、Catalog、Runtime 与 Fence preimage 已随 Recovery record 持久化；
- `:drain` timeout 的 cancel、manual、revoke 分支已经在 Kernel 与独立 oracle 中补齐；
- Catalog 的 authority 和 strict-shape gate 已移到遍历、排序、hash、resolver/compiler/Var 之前，
  `LazySeq` 反例保持零求值。

第七轮列出的七个定向测试独立运行全部通过；完整 CI、JAR、lint、soak 和 chaos 也全部通过。因此，
本文保留“第七轮原始反例已经修复”这一局部结论。

但是，把复核范围扩展到同一生产 namespace 的相邻公开入口、跨 Generation Recovery provenance、
checkpoint anchor 的创建权限、checkpoint schema 兼容性、Adapter 返回后的持久化失败、abort fail-once
续跑、Supervisor inspection，以及非 LazySeq 宿主数值对象后，仍能构造九条确定性反例：

1. 持有合法 Dispatcher 的调用者可直接调用公开 `recover-token!`，在没有 Recovery record、reservation
   或 Journal 追加的情况下执行外部效果；
2. 普通公开 command 可提交 `:recovery/plan`，随后由 Supervisor 的 trusted Dispatcher 代为执行，
   构成 deferred confused deputy；
3. Candidate abort 可借用 Production token、Lease 和外部引用，删除 active Production 资源，而 Kernel
   仍认为该 Production Lease 为 ready 且由 active Generation 持有；
4. 公开 `:checkpoint/anchor` 可写入伪造 deployment trust 字段，使命令成功后的受信 Journal 在下一次
   trusted restart 时拒绝启动；
5. checkpoint schema 只要求正整数，任意未来版本（例如 999）会在没有迁移的情况下被创建并接受；
6. Adapter 返回不可持久化结果时，effect 已发生但 result append 失败；reservation 永远保持 attempt 1，
   后续每次调用都会重复 effect；
7. Candidate abort 首次 Recovery 失败后，raw token 与已规范化 durable token 比较不等，retry 无法重新
   进入 `:aborting`；Supervisor 完成 Recovery 后也不会完成或 durable Manualize 该 Transition；
8. Supervisor 对 Lease/process 的 `inspect!` 仍直接调用 raw Adapter，不受 Dispatcher capability 和
   writer/effect fence 约束；
9. `number?` 把任意 `java.lang.Number` 子类视为 strict EDN。宿主 Number 可在 canonicalization 时执行
   代码，并可使 FileJournal 已确认写入的 frame 在重启时被判坏并截断。

其中前四项和第九项直接破坏 durable-before-effect、Candidate noninterference、Journal trust 或 durable
commit，是发布阻断级安全问题。其余四项破坏有限进展、版本恢复或 close/restart 的 effect fencing。
这些反例均在本地公开调用链上确定性复现，不依赖目标云环境、真实 Provider 或私有 Var/反射。

截至当前基线，更准确的项目级结论仍是：

> 面向论文同等效果的实现原型；尚未成为已验证的替代内核。

## 2. 复核方法与证据边界

本轮沿用 MU/最小更新原则，只重新打开被新证据直接击中的结论：

- capability 证明“调用者被授权进入边界”，不自动证明“被执行的 effect 已有 durable provenance”；
- 每个物理 effect 必须能够从 Kernel State 中唯一追溯到已持久化的 Intent/Recovery、reservation、
  Generation、domain、Lease 和 token，不能由调用参数临时拼接；
- trusted Dispatcher 不能只保护正常调用者。它公开的每个 effect 方法自身也必须拒绝缺少 durable
  admission/reservation 的请求；
- Candidate noninterference 按真实外部资源检查。Kernel 内部 `valid-state?` 为真不能抵消 Production
  资源已被 Candidate 删除的事实；
- checkpoint 内容可以证明 envelope 内部自洽，不能授权调用者创建 Journal trust anchor；schema 标签
  也不能代替显式兼容性检查或 migration；
- finite progress 覆盖“effect 返回后、结果持久化失败”这一前缀。稳定 idempotency key 只能限制重复
  效果的语义，不等于系统最终会完成或进入 durable Manual；
- strict EDN 必须按允许的精确宿主表示类型定义，不能用 `number?`、`sequential?` 等开放接口近似；
- frame checksum 必须覆盖最终写入的同一组 payload bytes，不能对可再次求值的对象独立编码两次；
- `valid-state?`、`quiescent?`、CI、soak 和 chaos 只证明已生成轨迹上的性质，不能反驳生成器没有覆盖
  的确定性反例。

本报告的工程判定置信度约为 0.99（doxa）；它证明这些反例在当前实现中存在，不声称穷尽所有反例，
也不是形式证明。仓库指令要求命中条件时调用 `$consult-expert`；当前环境没有可用的对应 skill/tool，
因此本轮没有把外部专家意见计入证据，R9/L5 继续保持 pending。

## 3. Findings

### S8-1 — P0：公开 `recover-token!` 可在没有 durable Recovery 的情况下执行效果

#### 根因

[`dispatcher/recover-token!`](../src/ca/jhuo/cordure/dispatcher.clj#L108) 会在 writer lock 内验证 Dispatcher
capability，然后直接按调用者提供的 token 查找 Adapter 并调用 `adapter/recover!`。它不要求：

- token 来自 `State :recovery-tokens` 或某个 durable Recovery record；
- 对应 Recovery step 已完成 `:recovery/reserve-step`；
- reservation 的 recovery ID、token ID、attempt 与调用参数相同；
- token 所属 Generation、domain、Lease 和资源引用已经由 Kernel 闭合。

所以 capability 只认证了 Dispatcher 身份，没有认证被执行 effect 的 durable provenance。该函数是公开
`defn`，不是仅供 `recovery/execute-recovery!` 使用的不可达内部原语。

#### 确定性反例

用合法 trusted Dispatcher 调用 `recover-token!`，传入未被任何 Recovery plan 持久化的 token：

```clojure
{:adapter-calls 1
 :journal-before 7
 :journal-after 7
 :recoveries nil
 :result {:status :recovered}
 :valid-state? true
 :quiescent? true}
```

外部 effect 已发生，Journal 和 Kernel State 没有任何对应记录，现有 invariant 也没有发现该差异。

#### 影响与退出条件

该反例重新打开 durable-before-effect、Recovery authority 和独立 effect equivalence。修复不能只把
函数改名为 private；effect executor 应接收 recovery ID/token ID/reservation ID，从 State 重新装载
token 和 active reservation，并在同一 fence 下验证后才调用 Adapter。缺少或不匹配时 Adapter 必须
保持零调用。

### S8-2 — P0：公开 `:recovery/plan` 可把 Supervisor 变成 deferred confused deputy

#### 根因

[`kernel/command-types`](../src/ca/jhuo/cordure/kernel.clj#L18) 把 `:recovery/plan` 列为 application-facing
command；[`coordinator/submit-command!`](../src/ca/jhuo/cordure/coordinator.clj#L376) 只禁止 reserve、result、
complete 和 manual，没有禁止 plan。计划中的 token 只要求 strict EDN、Adapter/handler 字段和与请求中
authority 字段不冲突；它不要求 token 来自 trusted Receipt、Intent 或 Kernel token registry。

[`recovery/execute-recovery!`](../src/ca/jhuo/cordure/recovery.clj#L124) 在 record 不存在时也通过普通公开
`submit-command!` 创建 plan。Supervisor 随后会扫描 pending Recovery，并使用自己创建的 trusted
Dispatcher 执行。因此普通调用者可以先写入数据，延迟借用 Supervisor 的 effect authority。

此外，[`transition/change-status`](../src/ca/jhuo/cordure/kernel.clj#L1077) 在进入 `:aborting` 时会内部调用
`decide :recovery/plan`。如果只禁止直接 command 而不保护 nested abort admission，同一问题仍然存在。

#### 确定性反例

```clojure
{:public-plan-reply {:recovery/id :s8-deferred-effect :status :pending}
 :calls-before-supervisor 0
 :calls-after-supervisor 1
 :recovery-status :completed
 :supervisor-errors []
 :valid-state? true
 :quiescent? true}
```

#### 影响与退出条件

Recovery admission 必须与 execution 一样要求不可伪造的内部 lifecycle/dispatcher authority。直接 plan
和 nested abort plan 都应由可信入口创建；Kernel 应从已持久化 provenance 派生 token，而不是把调用者
提供的可执行 token 变成未来 trusted effect 的依据。

### S8-3 — P0：Candidate Recovery 可删除 active Production 资源

#### 根因

该反例由四个局部缺口组合而成：

1. [`generation/stage`](../src/ca/jhuo/cordure/kernel.clj#L1142) 的 authoritative 字段不含 fence，并通过
   `(update :fence #(or % (:fence state)))` 接受调用者提供的任意旧 fence；
2. [`decide-recovery-plan`](../src/ca/jhuo/cordure/kernel.clj#L787) 从请求读取 `:activation/id` 和
   `:lease-ids`，没有证明它们属于该 Recovery Generation；
3. token 只在“如果字段存在则必须与 authoritative 相同”的意义上检查。缺失字段由 Kernel 合并，
   但 token 的资源引用、Receipt/Intent 来源和 domain ownership 没有闭合；
4. [`DomainBoundAdapter`](../src/ca/jhuo/cordure/adapter.clj#L45) 只对 `execute!`/`reconcile!` 检查 domain，
   `recover!` 和 `inspect!` 直接委托。

当前 `valid-state?` 只验证 borrower 引用的 Lease 存在，没有验证 borrower Lease 集合是其 Generation
manifest 的子集，也没有外部资源与 Kernel Lease 的交叉 invariant。

#### 确定性反例

先通过 production Adapter 建立并激活 Production Generation，再 stage Candidate，使其携带 Production
旧 fence，并用 Production recovery token/lease 执行 Candidate abort：

```clojure
{:before-production-present true
 :after-production-present false
 :active-generation :s8-production3
 :production-lease-state :ready
 :production-owns-lease? true
 :candidate-status :released
 :candidate-fence 1
 :global-fence 2
 :pending []
 :valid-state? true
 :quiescent? true}
```

Candidate 已改变 Production observable，不是对 Production trace 的 stutter；Kernel 与外部世界同时
给出互相矛盾的资源事实。

#### 影响与退出条件

这是 Candidate noninterference 和 `≃A` 的直接反例。必须由 Kernel 派生 Generation fence；Recovery token
需携带并验证 trusted Receipt/Intent、Generation、domain、Lease、resource identity provenance；Candidate
abort 只能从 Candidate 自己的 durable State 派生 token。`recover!` 也必须执行 domain gate，且生产与
候选资源凭证/registry 应保持物理隔离。

### S8-4 — P0：公开 checkpoint anchor 可污染 Journal deployment trust

#### 根因

[`checkpoint/anchor`](../src/ca/jhuo/cordure/kernel.clj#L1011) 只验证 checkpoint ID、offset、State root、
正 schema 和字符串 hash。它没有把 `:bootstrap/authority-id` 与 `:catalog-trust-root/id` 从当前 State 派生，
也没有拒绝调用者提供不一致值。公开 `submit-command!` 没有禁止该 command。

[`validate-checkpoint!`](../src/ca/jhuo/cordure/coordinator.clj#L169) 在 restart 时会把 checkpoint anchor 的
trust 字段与整个 Journal 的 trust anchor 比较。于是运行时接受的伪 anchor 会在下一次 restart 才触发
冲突，形成 durable restart denial-of-service。

#### 确定性反例

普通调用者读取当前 State root/offset，提交匹配这两项但包含伪 trust root 的 anchor：

```clojure
{:reply {:checkpoint/id :s8-conflict
         :checkpoint/hash "attacker-hash"
         :status :anchored}
 :state-valid? true
 :restart-error :catalog/journal-trust-conflict
 :message "Journal contains conflicting deployment trust anchors"}
```

不需要 raw Journal 写入、私有 API 或伪造 checkpoint envelope；公开 command 本身即可永久污染 Journal。

#### 影响与退出条件

公开 ingress 必须拒绝 `:checkpoint/anchor`，`create-checkpoint!` 应通过私有可信入口提交。Kernel 必须从
当前 State 派生并精确验证 authority/root/schema/hash 字段，而不能接受调用者声明。测试需覆盖 direct
anchor、重复 anchor、wrong trust、cross-Journal 和并发 close/restart。

### S8-5 — P1：checkpoint schema 是未验证的调用者标签

#### 根因

[`create-checkpoint!`](../src/ca/jhuo/cordure/coordinator.clj#L548) 接受任意 `schema-version` 参数并写入
envelope/anchor；`validate-checkpoint!` 只要求它是正整数并与 anchor 相同，传入的
`current-event-version` 没有用于判断 checkpoint schema 是否可读，也没有执行 checkpoint State migration。

#### 确定性反例

```clojure
{:checkpoint-schema 999
 :restart-current-event-version 1
 :accepted? true
 :error/type nil
 :valid-state? true}
```

#### 影响与退出条件

这不会立即构造资源越权，但使 schema/version 失去协议含义。应定义独立的当前 checkpoint schema，
创建时只允许当前版本；restart 必须在使用 State 之前拒绝未来版本，并对旧版本执行显式、可测试的
migration。若 schema 与 event version 有意独立，文档和 API 也必须明确两者关系。

### S8-6 — P1：不可持久化 Recovery result 使同一 effect 无限重试

#### 根因

[`execute-recovery!`](../src/ca/jhuo/cordure/recovery.clj#L139) 已正确在 effect 前持久化 reservation，并把
Adapter 调用放在 try/catch 中。但 Adapter 成功返回后，`:recovery/step-result` 的提交位于该 try/catch
之外。若 result 包含 host handle 或其他不可持久化结构，Kernel append 前校验抛错；reservation 按注释
被保留，下一次执行复用相同 attempt 和 idempotency key，再次调用 Adapter。

#### 确定性反例

Adapter 每次增加计数并返回 `(Object.)`，连续执行五次：

```clojure
{:adapter-calls 5
 :errors [:kernel/raw-handle :kernel/raw-handle :kernel/raw-handle
          :kernel/raw-handle :kernel/raw-handle]
 :recovery-status :in-progress
 :step-attempts {:step 1}
 :reservation {:step {:attempt 1 :status :reserved}}
 :pending [{:kind :recovery :id :s8-invalid-result}]
 :valid-state? true
 :quiescent? false}
```

A12 的幂等假设可以限制重复 effect 的业务后果，但不能证明 finite exit；系统没有完成，也没有进入
durable Manual。

#### 影响与退出条件

Adapter result contract 应在 effect 边界明确并验证。effect 已返回但 result 不合法时，必须持久化一个
不包含原始 host value 的结构化 `result-invalid`/Manual 事件，消费或终结 reservation；不能无限盲重试。
若连 Manual append 失败，应有独立 deadline/reconcile 路径，而不是永远复用 attempt 1。

### S8-7 — P1：Candidate abort 的 fail-once 路径无法完成或 durable Manualize

#### 根因

[`abort-candidate!`](../src/ca/jhuo/cordure/lifecycle.clj#L565) 首次 admission 把 raw token 交给 Kernel；
`decide-recovery-plan` 随后补齐 authority、handler version 和 idempotency key。首次执行失败后，Transition
进入 `:recovery-failed`。再次调用 abort 时，Kernel 在
[`transition/recovery-preimage-mismatch`](../src/ca/jhuo/cordure/kernel.clj#L1112) 处直接比较 durable
normalized token 与调用者再次提供的 raw token，因此必然不等。

Supervisor 先处理 Transition，再处理 Recovery。对 `:recovery-failed`，第一遍只生成内存 manual report；
随后 Recovery 可以成功完成，但第二个 abort continuation pass 只选择 `:aborting` Transition，不会重新
检查刚完成 Recovery 的 `:recovery-failed` Transition。

#### 确定性反例

```clojure
{:after-first-recovery :failed
 :after-first-transition :recovery-failed
 :first-error :test/transient
 :retry-error :transition/recovery-preimage-mismatch
 :adapter-calls 2
 :supervisor-errors []
 :final-recovery :completed
 :final-transition :recovery-failed
 :final-generation :candidate
 :pending [{:kind :transition :id :s8-abort-t}]
 :valid-state? true
 :quiescent? false}
```

#### 影响与退出条件

Retry 应引用已有 durable Recovery，而不是重新比较 raw preimage；若必须比较，应先用同一 Kernel 规则
规范化。Supervisor 应在 Recovery pass 后再次处理 `:recovery-failed` Transition：Recovery completed 时
完成 abort，否则写入 durable Manual。任何返回的 `:manual` 报告都必须对应可 replay 的 State 事实。

### S8-8 — P1：Supervisor inspection 绕过 Dispatcher effect fence

#### 根因

[`supervisor/recover-runtime!`](../src/ca/jhuo/cordure/supervisor.clj#L365) 对 Lease 和 process 分别直接调用
`adapter/inspect!`，没有通过 Dispatcher capability，也没有持有 Coordinator writer/effect lock。它与
Dispatcher 注释所声明的“close 返回后不存在仍在执行的 Adapter call”不一致。

[`DomainBoundAdapter.inspect!`](../src/ca/jhuo/cordure/adapter.clj#L53) 同样不检查 domain。

#### 确定性并发反例

让 process inspection 阻塞，同时调用 `close-coordinator!`：

```clojure
{:close-result :closed
 :inspect-exited-at-close false
 :inspect-exited-final true
 :supervisor-result
 {:error/type :coordinator/stale-runtime
  :message "Coordinator no longer owns this Journal writer epoch"}}
```

close 已返回，旧 Supervisor 的 raw Adapter call 仍在飞行；它只在 inspection 返回、尝试写 State 时才
发现 runtime stale。

#### 影响与退出条件

Dispatcher 需要提供受 capability、exact writer identity、domain 和 writer lock 保护的 inspection 入口；
Supervisor 不应持有或直接调用 raw Adapter。回归必须证明 close 会等待已进入的 inspect 完成，并证明
closed/stale/wrong-domain 路径的 Adapter 调用次数为零。

### S8-9 — P0：开放的 `number?` 允许宿主对象执行，并能破坏 FileJournal commit

#### 根因

[`edn-value?`](../src/ca/jhuo/cordure/canonical.clj#L90) 和
[`strict-edn-value?`](../src/ca/jhuo/cordure/canonical.clj#L110) 都把任意 `number?` 值当作 EDN scalar。
在 JVM 上，自定义 `java.lang.Number` 子类也满足该谓词；其 `toString`、数值转换方法和相等性都可以
包含宿主代码或返回不稳定结果。

Catalog gate 因而会在 canonical hash 时调用恶意 Number。问题不限于 Catalog：全局 `assert-edn!` 也会
接受它，使对象进入 Journal batch。

[`journal/encode-frame`](../src/ca/jhuo/cordure/journal.clj#L78) 先对 batch 执行 `pr-str` 生成 payload，
随后又对原 batch 独立执行 `canonical/sha256`。两次操作没有绑定到同一组 immutable bytes。可变 Number
在两次求值间改变文本，就会生成 payload/checksum 不匹配的 frame。`load-file-state` 将第一条坏 frame
及其后缀直接截断。

#### 确定性反例 A：Catalog gate 执行 host Number

```clojure
{:number? true
 :strict-edn? true
 :host-effects 1
 :error/type :catalog/trust-root-reconciliation
 :original-runtime-active? true}
```

虽然 Catalog 最终因 trust root 被拒绝，宿主效果已在拒绝之前发生。

#### 确定性反例 B：已确认 Journal batch 在重启时消失

把每次 `toString` 返回不同数值文本的 Number 放入公开 audit record：

```clojure
{:edn-value? true
 :to-string-calls 6
 :reply {:status :recorded}
 :offset-before 3
 :live-offset 5
 :reloaded-offset 3
 :audit-live 1
 :audit-replay 0
 :restart-error nil
 :replay-valid? true}
```

调用者已经收到 `:recorded`，但新 FileJournal 静默截断该 batch，State 回到旧 offset。这是 durable append
与 replay exactness 的直接反例。

#### 影响与退出条件

EDN gate 必须使用精确类型白名单，而不是开放谓词或接口：只允许明确支持的 Clojure/JVM 标量和
persistent collection 实现，并拒绝任意 Number 子类、record、自定义 persistent collection、Comparator
容器及带宿主行为的 wrapper。Journal 还应先生成一次 canonical payload bytes，再对这组确切 bytes
计算 checksum 并写入，避免任何防御层之外的二次解释。

## 4. Gate 重新定级

| Gate | 第八轮判定 | 依据 |
|---|---|---|
| S7-1 exact Coordinator writer authority | 保持本地关闭 | exact identity、copy/raw restart 原反例与定向测试均通过；跨进程 writer lease 仍属于 R9 |
| S7-2 anchored checkpoint | **重新打开** | S8-4 公开 anchor 可污染 trust；S8-5 schema 未验证 |
| S7-3 trusted effect ingress | **重新打开** | S8-1 direct recover、S8-2 deferred plan、S8-8 raw inspect |
| S7-4 pre-effect reservation/finite retry | **窄义关闭，整体重新打开** | reservation-before-effect 原轨迹通过；S8-6 result publication 失败可无限重复 effect |
| S7-5 durable Recovery preimage | **重新打开** | S8-3 provenance/domain/ownership 未闭合；S8-7 normalized retry 无法续跑 |
| S7-6 drain timeout totality | 保持本地关闭 | cancel/manual/revoke 的 Kernel、oracle 和真实资源差分均通过 |
| S7-7 strict Catalog shape gate | **重新打开** | LazySeq 零求值保持成立，但 S8-9 host Number 仍可在 hash/Journaling 时执行 |

对更早 Gate 的最小更新如下：

- S2-1 因跨 Generation/跨 domain Recovery effect 重新打开；
- S2-3 因无界 result-publication retry 和 stuck abort 重新打开；
- S2-5 因宿主 Number 可进入 Catalog/Journal 数据面重新打开；
- S2-2、S2-4A、S2-4B、S2-6 未被本轮反例击中，保留此前局部关闭证据；
- R9 目标环境验收、跨进程 writer fencing、真实 Adapter/容器证据和未参与实现者 L5 继续 pending。

因此，`implementation-status-v0.3.zh.md`、`proof-obligations-v0.3.zh.md`、
`refinement-argument-v0.3.zh.md` 与 `assumption-ledger-v0.3.zh.md` 中把 S7-2/3/4/5/7 或相应义务标为
完全关闭的文字，需要在代码 Gate 修复后同步更正；不能继续表述为“本地仅剩 R9/L5”。

## 5. 对证明义务与论文同等效果声明的影响

| Finding | 直接影响 |
|---|---|
| S8-1 | durable-before-effect、E1/E8、Recovery admission soundness、可观察效果闭包 |
| S8-2 | authority non-forgeability、E1/E8、Supervisor refinement、TCB 边界 |
| S8-3 | E9 Candidate noninterference、Generation/Lease ownership、`≃A`、L13 |
| S8-4 | Journal trust、checkpoint recovery、E1/E5、restart availability |
| S8-5 | schema compatibility、E1/E2、checkpoint migration soundness |
| S8-6 | E6 finite progress、retry ranking、durable Manual convergence |
| S8-7 | abort crash closure、E6、Transition/Recovery refinement、quiescence |
| S8-8 | E8 boundary fencing、close/restart linearization、effect inventory |
| S8-9 | durable append、E1/E2/E5/E7、canonical determinism、replay exactness |

这些问题不是“尚未证明某项已正确”的纯证据缺口，其中 S8-1/2/3/4/9 已提供当前实现实际违反目标性质
的执行轨迹。因此，不能通过增加论证文字或把问题移入假设账本来关闭；必须先改变生产实现和测试面。

特别是：

- A9/JVM TCB 不能授权一个公开 trusted effect 方法跳过 durable reservation；
- A12/idempotency 不能把永久不终结的 Recovery 证明为 finite progress；
- A13/Candidate isolation 不能覆盖同一 Adapter `recover!` 完全不检查 domain 的实现；
- A15/canonical determinism 不能包含调用者可定义行为的任意 `java.lang.Number`；
- “checkpoint 自身 hash 正确”不能证明该 anchor 有权改变 Journal deployment trust。

## 6. 建议修复顺序

1. **先关闭全部 Recovery authority escape。** 禁止公开 direct plan 和 direct raw token effect；内部 effect
   executor 只接收 durable reservation identity，并从 State 装载 token。
2. **闭合 Recovery provenance 与 domain。** Kernel 派生 fence、Generation、activation、Lease 和 token
   ownership；`recover!`/`inspect!` 执行 domain gate；Candidate 不能引用 Production 资源。
3. **修复全局数据边界和 Journal frame。** 精确 EDN 类型白名单；一次生成 canonical payload bytes，
   checksum 只覆盖这些 bytes。
4. **收紧 checkpoint admission。** anchor 仅允许可信私有入口，所有 trust 字段由 State 派生；定义并
   强制 checkpoint schema compatibility/migration。
5. **补齐 Recovery effect-return 后的失败收敛。** 非法 result、append failure、deadline、reconcile 必须
   durable 完成或 durable Manual，不能重复同一 reservation 无界执行。
6. **修复 Candidate abort retry/Supervisor 顺序。** Retry 引用 persisted normalized Recovery；Recovery
   pass 后再次推进或 Manualize `:recovery-failed` Transition。
7. **统一 Supervisor inspection。** 所有 inspect 通过 Dispatcher capability、domain 和 writer/effect
   fence；close/restart 与 inspect 建立明确线性化点。
8. 上述确定性 Gate 关闭后，再同步证明义务、refinement、假设账本和实施状态，最后执行 R9/L5。

## 7. 必须新增的确定性回归

建议至少增加以下生产差分测试；测试名可调整，但语义不能弱化：

1. `public-recover-token-cannot-effect-without-durable-reservation`
2. `public-recovery-plan-cannot-use-supervisor-as-confused-deputy`
3. `nested-abort-recovery-plan-requires-trusted-lifecycle-authority`
4. `candidate-recovery-cannot-use-production-token-lease-or-resource`
5. `generation-stage-cannot-select-its-own-fence`
6. `domain-bound-recover-and-inspect-reject-cross-domain-input`
7. `public-checkpoint-anchor-cannot-change-journal-trust`
8. `future-checkpoint-schema-is-rejected-before-state-use`
9. `invalid-recovery-result-manualizes-without-repeating-effect`
10. `failed-candidate-abort-retry-uses-persisted-normalized-preimage`
11. `supervisor-completes-or-durably-manualizes-recovery-failed-transition`
12. `coordinator-close-waits-for-supervisor-inspection`
13. `host-number-is-not-edn-and-cannot-enter-catalog-or-journal`
14. `journal-checksum-covers-the-exact-written-payload-bytes`
15. `acknowledged-file-journal-batch-survives-fresh-reload`

每个 authority/effect 测试都应同时断言 Adapter 调用次数、Journal offset、Kernel State、fresh replay、
`valid-state?` 和 `quiescent?`；只断言抛出异常不足以证明 effect 没有先发生。

## 8. 独立验证结果

### 8.1 第七轮定向回归

独立运行以下七个测试：

```text
s7-exact-coordinator-identity-is-the-writer-authority
s7-checkpoints-must-match-a-journal-anchor-and-prefix
s7-recovery-effect-entry-requires-a-live-exact-dispatcher
s7-recovery-reserves-fuel-before-effects-and-terminalizes-preimage-errors
s7-recovery-token-preimages-survive-restart-without-runtime-token-input
s7-drain-timeout-policies-have-total-kernel-and-oracle-semantics
s7-catalog-shape-gate-never-realizes-lazy-input
```

结果：

```text
7 tests, 77 assertions
0 failures, 0 errors
```

这证明第七轮列出的原始轨迹已修复，不证明本报告新增的相邻入口和组合轨迹安全。

### 8.2 完整 CI、JAR 与静态检查

```text
clojure -T:build ci
175 tests, 1645 assertions
0 failures, 0 errors
JAR: target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar, 142K

clj-kondo --lint src test reference-paper-model/src
0 errors, 0 warnings

git diff --check
passed
```

### 8.3 Soak 100

```text
valid-state? true
quiescent? true
final live generations/roots/blobs: 1/1/1
final obligations/pending/manual/borrowers/processes: 0/0/0/0/0
elapsed: 45176.615647 ms
report: validation-report:sha256:f38724036fe29b7d6edd731292d4da0acd3b65b4d8530515291af8e90aa862da
```

### 8.4 Chaos 100

参数：`seed = 20260817`。

```text
valid-state? true
quiescent? true
final live generations/roots/blobs: 1/1/1
final obligations/pending/manual/borrowers/processes: 0/0/0/0/0
candidate failures/cutovers/rollbacks/timeouts/restarts/worker crashes/provider failures:
14/86/17/28/9/7/5
elapsed: 82513.507264 ms
report: validation-report:sha256:256937a2fb1b7396d77a2abc916137644b5a5c2ecbf2007a73cc9afdcb3fe2b2
```

这些绿色结果都是真实、有效的正面证据。它们说明已覆盖的主轨迹没有回归；新增反例同时说明当前
property generator、soak 和 chaos 没有生成 direct Recovery effect、deferred plan、跨 domain token、
恶意 Number、invalid Adapter result、checkpoint trust poisoning 和 concurrent inspection-close 等轨迹。

## 9. 下一轮统一退出条件

下一轮不能只以“新增测试绿色”或“完整 CI 绿色”关闭。至少需要同时满足：

1. 任何 Recovery Adapter 调用都必须对应 State 中唯一、active、已持久化的 Recovery reservation；公开
   `recover-token!`、无 reservation、错 attempt、错 token、错 runtime 均为 Adapter 零调用；
2. 直接 `:recovery/plan` 和 nested abort plan 都只能由可信 lifecycle ingress 创建，普通公开 command
   不能把 Supervisor 变成 effect deputy；
3. Generation fence、activation、Lease、domain、token、Receipt/Intent 和 external resource provenance
   全部由 Kernel 派生并闭合；Candidate 永远不能改变 Production external observable；
4. checkpoint anchor 只能通过可信入口创建，trust/hash/root/offset/schema 全部绑定当前 State 与 Journal；
   future schema 在 State 使用前拒绝，旧 schema 只有经显式 migration 才接受；
5. strict EDN 使用闭合精确类型集合，恶意 Number、自定义 collection/record/Comparator 容器在任何 hash、
   排序、打印或 Journal append 前被零求值拒绝；
6. FileJournal checksum 覆盖确切写入 bytes；任何返回成功的 batch 都能由 fresh Journal 精确恢复，坏尾
   处理不能静默删除已经 acknowledged 的有效 batch；
7. Adapter result 不可持久化、result append failure 和 fail-once abort 都能有限收敛到 completed 或
   durable Manual，不允许永久 reservation、pending Transition 或无界重复 effect；
8. Supervisor 的 execute/reconcile/recover/inspect 全部经过同一 Dispatcher authority/domain/effect fence；
   close 返回后没有仍在飞行的旧 runtime Adapter call；
9. `valid-state?` 增加必要的 Generation/Lease/token provenance invariant，独立 oracle 和真实外部
   observation 能检测跨域删除与 acknowledged-batch 丢失；
10. 定向反例、完整 CI、JAR、lint、`git diff --check`、soak、chaos 全绿后，再同步证明/状态文档并
    完成 R9 目标环境验证和未参与实现者 L5 复核。

任何一项缺失，都只能标记为“原始局部反例已修复”或“条件化关闭”，不能声明已经达到论文同等效果。

## 10. 最终判定

第七轮修复不是无效工作：exact Coordinator identity、honest checkpoint replay、trusted Dispatcher 主调用链、
effect 前 reservation、durable token preimage、drain timeout totality 和 LazySeq 零求值均已得到真实实现与
回归证据，175/1645 CI、JAR、lint、soak 和 chaos 也全部绿色。

但当前仍存在五个 P0：无 durable provenance 的 direct Recovery effect、公开 Recovery plan 的 deferred
confused deputy、Candidate 删除 Production 资源、公开 checkpoint anchor 污染 trust，以及 host Number
导致宿主执行和 acknowledged Journal batch 丢失。另有四个 P1：checkpoint schema 未验证、非法 Recovery
result 无界重试、Candidate abort fail-once 无法收敛、Supervisor inspection 绕过 effect fence。

所以，截至本代码基线：

> **第八次复核未通过。S7-2、S7-3、S7-5、S7-7 重新打开，S7-4 仅保留 reservation-before-effect 的
> 窄义关闭；项目仍是面向论文同等效果的实现原型，不能声明已达到论文同等效果，也不能把 R9/L5
> 视为唯一剩余工作。**

本文仅新增复核报告，没有修改源代码、测试或既有实施/证明文档；当前工作树中的其他修改仍属于
实施者且保持未提交状态。

## 11. 实施者修复记录（2026-08-18）

以下记录是本轮实施结果，不构成未参与实现者 L5 签署：

| Finding | 实施结果 |
|---|---|
| S8-1 | `recover-token!` 只接收 recovery/token/attempt identity，在 exact writer lock 内从 State 重载 token 与 active reservation；缺失/错配均 Adapter 零调用 |
| S8-2 | public ingress 拒绝 direct plan 和 nested abort；trusted Dispatcher 统一 Recovery admission/execution |
| S8-3 | Generation Fence 由 Kernel 派生；Recovery token 唯一闭合到 trusted Receipt/Intent 的 Generation、Activation、domain、Fence、resource 与 Lease；physical Lease 跨 owner stage、cross-domain recover/inspect 均拒绝 |
| S8-4 | public checkpoint anchor 拒绝；Kernel 精确派生/核对 trust、root、offset 与 schema |
| S8-5 | checkpoint schema 独立固定为当前版本 1，create/restart 在使用 State 前拒绝 future/unsupported schema |
| S8-6 | Adapter result 在 checkpoint/Journal 前经过 strict durable gate；非法值写 sanitized durable Manual 并清除 reservation，后续不重复 effect |
| S8-7 | abort retry 使用 persisted normalized Recovery；Supervisor Recovery pass 后再次推进或 durable Manualize `:recovery-failed` Transition |
| S8-8 | Supervisor Lease/process inspect 改经 Dispatcher capability、domain 与 writer/effect fence；close 等待已进入的 inspect |
| S8-9 | EDN gate 使用精确宿主类型集合；host Number/custom collection/comparator 零求值拒绝；FileJournal checksum 覆盖确切 payload bytes |

新增生产回归覆盖本报告第 7 节列出的 15 类语义，包括 direct/错 reservation、deferred deputy、cross
Generation/domain、caller fence、checkpoint trust/schema、invalid result、abort retry/Supervisor continuation、
inspect-close、host Number 和 fresh FileJournal acknowledged reload。Kernel invariant 同步增加 Recovery
manifest 与 token provenance closure。

证明义务、refinement、assumption ledger 和 implementation status 已同步；发布级别仍保持“面向论文同等
效果的实现原型”。R9 目标环境、跨进程 writer lease、真实 Adapter/容器证据与未参与实现者 L5 继续 pending。

最终本地验证结果：

- `clojure -T:build ci`：186 tests、1706 assertions、0 failures / 0 errors，JAR 构建成功；
- `clj-kondo --lint src test reference-paper-model/src`：0 errors / 0 warnings；
- `git diff --check`：通过；
- soak 100：valid/quiescent，最终 obligation/pending/manual/borrower/process 均为 0，report
  `validation-report:sha256:f38724036fe29b7d6edd731292d4da0acd3b65b4d8530515291af8e90aa862da`；
- chaos 100（seed `20260817`）：valid/quiescent，最终集合归零，report
  `validation-report:sha256:256937a2fb1b7396d77a2abc916137644b5a5c2ecbf2007a73cc9afdcb3fe2b2`。
