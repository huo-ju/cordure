# Cordure v0.3 一般性 refinement argument

状态：Implemented argument（待独立复核）  
合同：`:cordure/equivalence-v0.3`  
假设：`:cordure/assumptions-v0.3`

本文给出 E1、E2（内建 Fold）、E4、E5、E6、E7 的一般性论证。它不是对论文 calculus
证明的继承，也不是机器检查证明；证据等级中的 L4 指“可逐 case 审计的一般性论证”。真实
Adapter、部署隔离和永久介质故障仍受 E3/E8/E9 及 A4/A7/A11/A12 限制。

## 1. 证明对象和投影

令 `S` 为 canonical EDN Kernel State，`WF(S)` 当且仅当：

```text
(empty? (kernel/invariant-errors S))
```

Kernel State 不持久化派生索引；`without-legacy-derived-indexes` 在 evolve/replay 边界清除旧 checkpoint
遗留的 `borrow-index`、`lease-owner-index`、`pending-intent-ids` 与 `root-pin-counts` 字段。
`kernel.resource/borrow-graph`、`pending-intent-ids` 与 `root-pin-counts` 都是从当前权威 State 按需计算的
只读投影。令 `K(S)` 为 `kernel-observable` 的 canonical 投影。令 `P(S,A)` 为 `K(S)`、从头 Fold/Build
结果和各 Adapter `≃A` 观察量的组合投影。

命令提交的唯一线性化顺序是 Journal batch 顺序。同一进程、同一 Journal 对象的 Coordinator
共享 Journal writer/effect lock 和唯一 active epoch；这是 A1 的本地强制范围，不外推为跨进程租约。
Coordinator 对一个 request 执行：

```text
active writer epoch + State/Journal offset equality → bootstrap/exact Catalog root or request-key dedupe
→ trusted Receipt authority gate → decide → event identity
→ validate-next-state → ranking/progress gate → admitted Build host verification → durable append → publish state
```

在 durable append 前发生的异常不改变 Journal；append 后崩溃由 replay 得到同一 event prefix。

## 2. E1 / Theorem 59 替换：Admission Preservation

### 引理 P1：被返回的公开命令保持 `WF`

`validate-next-state` 对 `decide` 产生的完整 event batch 按顺序调用实际的 `evolve`，随后对结果
运行完整 `invariant-errors`。只有错误集合为空才允许 append。因此对任意 command `c` 和
`WF(S)`：

```text
submit(S,c) = S'  ⇒  WF(S')
```

该结论不依赖命令参数空间有限，也不从随机测试归纳；它来自 admission barrier 对实际下一状态
的全量检查。全 command 合法清单保证没有公开分支绕过 barrier；逐 command 非 EDN 用例保证
异常路径不 append。

Receipt 与 Catalog 的 authority 不由 command EDN 自证。公开三参数 Dispatcher factory 只产生无
authority 对象；每个 effect-capable public API（当前为 `dispatch-intent!`、`reconcile-intent!`）在读取
host Adapter/policy registry 或调用 `reconcile!`、`execute!`、`recover!` 前执行同一 capability 与 active
epoch 检查。整个 Adapter 调用和 Receipt admission 持有 Journal effect lock；close/restart 取得同一把锁，
所以 close 返回后不存在在途旧 effect。trusted form 要求部署 bootstrap secret，其 commitment 必须等于
Journal 固定 authority；capability 按 Dispatcher 对象身份绑定固定 Adapter map 与 Coordinator epoch，
不进入 record/State/Journal。若应用取得部署 secret 或绕过 private Var/JVM TCB，则 A9 不成立。

Catalog bootstrap 同时持久化 authority commitment 和按全部 Catalog preimage 重算的 exact-set root。
restart 先 replay，然后只以 canonical 纯数据比较提交 secret commitment、exact root 和全部 preimage；
任一 mismatch 都在 namespace resolver、compiler、Var deref 或其他宿主解释之前拒绝。只有匹配后才解析
已由持久化 exact set 授权的 runtime symbols。Program/Build 只能引用该集合中的精确 preimage。本版本
选择永久不可变 root；授权变更需要新 Journal 或显式版本化迁移，不把配置删除误当成撤销。

### 引理 P2：命令分支不会绕过身份和归属来源

以下 case partition 覆盖 `kernel/command-types` 的全部成员：

| 分组 | command | 局部构造规则 | 下一状态全局检查 |
|---|---|---|---|
| 内容身份 | `audit/record`、`program/register`、`build/register` | canonical EDN、desired sequence/previous-root CAS、部署 bootstrap 的 immutable trusted Catalog registry、Program/IR/完整 Catalog preimage/runtime/function/binding 闭包；Runtime Artifact 从已授权 preimage 精确重算，无 caller-settable attestation | authorization root、content closure、desired pointer、event tombstone |
| Transition | `transition/plan`、`transition/change-status` | 唯一 ID、有限允许边；abort admission 在同一 event batch 写入完整不可变 Recovery preimage、Candidate parent 与预留势能 | `abort-recovery-closure` invariant、transition 终态/Progress gate、restart continuation/legacy missing durable Manual |
| Generation | `generation/stage/fail/ready/activate/retain/drain/release/release-resolve/release-finalize/revoke` | Build 派生 manifest；release 持久携带 external/drain/transition-abort provenance，Kernel 校验 parent；特殊 Intent finite exit；物理 child 势能预留 | active 唯一、manifest/owner/release/authority closure、internal ranking 严格下降 |
| Run/Command/Stream | `run/*`、`command/*`、`stream/*` | 从父级复制 generation/activation/binding/fence/lease/root | borrower attribution、snapshot closure |
| Capability/effect | `grant/register`、`intent/create/dispatch/manual`、`receipt/record` | Generation×domain 矩阵；特殊 Intent 只能由专用 workflow 原子创建；workflow/Token/runtime/Fence effect-time recheck | grant/intent/receipt/workflow closure、pending index |
| Lease | `lease/acquire/acquire-from-receipt/readiness-record/release/health` | Receipt 不属于公开 command，只经 capability-checked private Dispatcher ingress；普通 acquire 只建逻辑对象；物理对象 consume-once acquisition Receipt 并派生全部 authority 字段；standalone plan-release 仅由 private Lifecycle composition 调用 | durable acquisition consumption/provenance/历史唯一性、双向 owner、dependents、borrow/recovery guard |
| Recovery/Process | `recovery/*`、`process/*` | 显式 DAG step、有限状态边、in-flight guard | recovery/process borrower closure |
| Broker | `broker/publish-route/delete-route/request-begin/request-complete` | 接收方重算 content Root，并由 Root/Generation/Activation/Catalog/Fence/predecessor 重算 authority revision；publish、explicit delete、activation delete 均推进独立 revision head/history | route 缺席时保留 tombstone；route/request borrower 同时 pin Root+revision；历史 nil/revision writer 冲突 |
| Outbox | `outbox/stage/begin-commit/record-result/discard/compensate/begin-compensation/compensation-result` | Run 归属、atomic Intent、成功 Receipt 强归属 | commit/compensation borrower 和 Receipt closure |
| 活性 | `progress/timeout` | 显式 logical `now`、deadline、有限预算/重试/Manual | 物理 unknown borrower 保留和终态一致性 |

P1 提供一般性的保持结论；此表说明各分支还在进入全局检查前拒绝错误来源，避免仅依赖事后诊断。

## 3. E2 / Theorem 61 替换：Owner deletion 与完整 Refold

令 Contribution 集合为由不可变 `contribution/id` 键控的有限映射 `C`，Owner `o` 的成员为
`Co`。`remove-owner` 计算 `C' = C \ Co`，重建权威 `by-id/by-owner/by-target`，并只更新受影响
target 的 cache 和 Root。

对内建 Fold 分情况：

- `unique-map`：每个 identity 的成员以 `contribution/id` canonical 顺序存储。删除成员后选择的
  first/last 与在 `C'` 上排序后完整 Fold 相同；`:reject` 合同下合法输入最多一个成员。
- `route-trie`：合法输入中 path 唯一。删除一条 path 只删除该叶及空祖先，与把 `C'` 按 ID
  顺序重新插入所得 trie 相同。
- `ordered-vector`：增删后均对当前 entries 重新执行同一个 deterministic topological sort，
  tie-break 为 `pr-str(id)`，因此输出相同。

Root 由相同 type/schema/content 内容寻址，所以内容相同推出 Root ID 相同。未受影响 target 的输入
集合不变，Root 保持不变。由 target 分割可得所有 target 成立。

自定义 Fold 只有在其 `:delta/add`、`:delta/remove`、`:delta/value` 满足与 `fold-target` 的同态法则
时继承该结论；否则只允许 fallback full rebuild，不能引用本 L4 结论。

## 4. E4/E5：Ordering、Borrow protection 与 Resolution stability

### 引理 O1：Provider ready 先于可见

Provider Lease 必须先有内容寻址 readiness Receipt。`generation/ready` 和
`broker/publish-route` 都重新检查该 Receipt、Lease 状态和 Manifest 子集；因此不存在一个被接受的
publish，其 Provider 尚未 ready。

### 引理 O2：被引用资源不能提前释放

每个 Run、Command、Stream、Process、Recovery、Outbox commit/compensation、Broker route 和
in-flight request 都对应 live borrower。`kernel.resource/borrow-graph` 在需要检查时从权威 borrower 一次性
计算反向边；`releasable?` 直接从当前 State 要求：非 active、无 borrower、无 lease dependent、无
recovery。Release command
在同一 Coordinator 临界区重查此谓词。因此任意已提交 Journal 顺序中，release 只能位于最后一个
相关 borrower release 之后。

### 引理 O3：一次 Run 的解析闭包不变

`run/begin` 在一个 batch 内复制 Generation 的 activation、binding、fence、lease/root manifest；
子 Run 继承父 Run；Command/Stream 再从 Run 复制。后续 cutover 只写 Generation 状态和 active
pointer，不写既有 Run/Command/Stream。Intent 从 active Grant 派生同一组归属字段。Revoke 同时
撤销 Grant 并提高 fence，Adapter 在 effect 前重验当前 fence。因此旧 Run 可进入清理终态，但不能
创建或执行新的有效旧 fence effect。

O1–O3 对有限 DAG 按拓扑高度归纳：高度 0 Provider 由 O1 成立；高度 `h+1` Consumer 的所有
依赖已由较低高度 ready，且它产生的 borrower 由 O2 保护；生命周期内由 O3 保持解析。

## 5. E6 / Theorem 66 替换：有限 Progress

只讨论输入停止后的内部推进，并采用 A3、A5–A8。每个 workflow admission 从 Kernel-owned grammar
导出有限 `work-budget` 与 handler/version；调用者控制字段在 append 前被拒绝。`:retry/max` 定义为
包含初次 attempt 的总上限，当前可信 grammar 上限为 3、默认值为 2。Generation drain 对每个可能
物理 Lease 同时预留初次 release 的 workflow、Intent、releasing Lease 势能，以及所有允许 retry
轮次的 child reserve 和一个严格下降单位。`generation/release` 与
`generation/release-resolve :retry` 的真实下一状态都在 Journal append 前用
`progress/ranking-tuple` 与父状态直接比较。实现采用以下字典序自然数 tuple：

```text
μ = [W, N, B, R, G]
W = pending obligation 势能 + 4 × unfinished physical Lease × retry/remaining
N = pending obligation 数
B = live borrower 数
R = pending record 的剩余 retry 数
G = 未完成 Recovery graph step 数
```

首先按 command 中持久的 `release/provenance` 区分外部 admission 与内部推进，而不从 Generation
status 猜测来源。`:external` 必须带独立 admission ID，且只接收 failed/retained/revoked root；
`:generation-drain` 必须指向同一 draining parent；`:transition-abort` 必须指向 status=aborting、绑定
同一 Candidate 且仍有预留势能的 Transition。public Coordinator 只允许 external，两个 internal
入口均为 private Lifecycle/Supervisor composition。Candidate abort 在进入 aborting 时按 Lease 数预留
势能，并在同一个 durable batch 中先写完整 Recovery preimage、再写引用它的 Transition；全局 invariant
拒绝新产生的 dangling reference。Recovery 完成后 fail/release child 消耗该 parent；Supervisor 可从
Journal 恢复同一 continuation，对历史/corrupt referenced-but-missing Recovery 则写入 durable Manual，
不会静默 stutter。

内部非 stuttering 转换分为：

1. drain 展开 release children：预留比全部初次/retry child 至少多 1，`W` 降低；
2. 成功/Cancel/Revoke/Manual：删除或降低 obligation 势能，`W` 降低；
3. Manual retry：每个 unfinished physical Lease 消耗 4 单位 reserve，最多重新生成 3 单位 active
   child 势能，因此 `W` 至少降低 Lease 数；
4. logical timeout：进入明确 terminal/Manual 分支，不依赖 wall-clock 数值进入良基 tuple。

hard gate 同时检查 grammar budget、已登记 handler/version、attempt/retry、deadline/timeout 与有限 DAG；
`start-runtime!` 建立的 Coordinator 对后续所有 admission 持续启用该 gate。Supervisor 的
logical-time driver 持续把 `timeout-commands` 送入 Coordinator。外部系统永久不答复时，物理结果
未知的 Process/Intent/Outbox/Recovery 不释放保护资源，而是持久进入 Manual/Orphaned；无法 query
时不推测成功。spawning explorer 对 child creation、retry、deadline、Manual 和 crash/restart stutter
做有界穷举，并能拒绝无限 spawn/retry/缺 handler 反例。

独立 effect oracle 另有显式 event inventory。`:generation/draining` 在目标等于 active pointer 时同时清除
pointer，使 root-bearing drain/retain 静止轨迹不再暴露陈旧 entrypoint root；对应 mutation 删除该后果时
会使 Kernel/Journal observable 分叉。Generation fail、revoke、release-finalized、
release-blocked 都通过 oracle 自有的 terminalization 转录撤销 Grant、取消 pending Intent/释放其
borrower，并把 dispatched Intent 置为 Manual；release obligation 与 Lease side effect 也逐字段解释。
该实现不调用 Kernel helper，删除任一 Grant/Intent/Manual/borrower 后果的 mutation 都会与真实 Kernel
projection 分叉。

## 6. E7 / Theorem 73 替换：Success confluence

定义两个完成事件独立，当且仅当它们：

- 修改不同权威实体键；
- 不共享 expected-root、fence、owner、borrow 或状态前置条件；
- Adapter contract 声明业务幂等键彼此独立；
- 不属于 conflict Fold 的同一 identity/path。

对独立事件 `a,b`，`evolve` 的权威写是不同 map path 的 `assoc`、不同元素的 set add/remove，或
不同实体的终态更新；这些操作两两交换。派生查询不写入 State，并在观察时从同一权威实体重算；event
tombstone 是集合并，所以：

```text
K(evolve(evolve(S,a),b)) = K(evolve(evolve(S,b),a))
```

对有限独立完成序列，任意 permutation 可由相邻交换得到，反复应用上式得到相同 `≃K`。Fold 的
唯一输出由第 3 节给出；Adapter 独立性由各 `≃A` 合同给出，故静止态满足相同 `≃P`。

不独立的操作不要求交换：Coordinator 的 Journal 顺序选择唯一结果，CAS/fence/state guard 让另一
顺序要么形成另一个明确串行结果，要么在 append 前拒绝。Failure confluence 明确不在结论中；失败
只要求隔离和 terminal/Manual。

## 7. Paper Observable 到生产 Kernel 的 refinement harness

`reference-paper-model` 保留 Paper 一侧；Cordure 一侧的公开 constructor/stepper 已改由
`ca.jhuo.cordure.refinement` 驱动。每个 shared orchestration event 被翻译成零个或多个真实
`program/register`、`build/register`、Generation、Run command，且只经 Coordinator 产生 event。每次
shared desired 变化先把 `{sequence, previous-root, next-root, components}` 写入 Journal；Kernel
验证 sequence 单调和 previous-root CAS，并显式维护 desired pointer。因此内容 Root 重访的
`A→B→A` 仍产生第三个有序更新。全新 harness 和同一 harness 的 restart 都不复用旧 atom，而是
从 replay 后的 pointer 重建 desired、sequence 和 next-generation，再接受后续配置事件。

生产投影从 active Generation 追到已登记 Program 与 immutable binding snapshot；旧 Run 的
snapshot 从真实 Run record 读取。Crash/restart 通过 Journal factory 新建 Journal/Coordinator。
系统测试还覆盖：fresh JVM 在外部 Workspace effect 成功而 Receipt 未持久时退出，新 JVM
reconcile 同一 operation，随后与 `canonical-build` 比较真实 quiescent Kernel State。

`p-equivalent?` 不再接受两个任意 map；第一参数必须通过 Kernel closure/quiescence 检查，再由
`kernel-spec-observe` 自行投影。共同投影现包含 active Root、Intent、Receipt、Lease、Manual 以及
Receipt 所持久化的 boundary observation。Canonical 侧不再接受调用者提供的
`kernel-effect-observable` 副本，而以独立 Journal event fold 构造 expected effect；可选的 Paper/Adapter
expected observation 与真实 Workspace Head observation 分别进入等价两侧，外部 Head divergence
会使判断失败。独立 fold 与 `kernel-observable` 的 manual/effect/candidate/borrower 投影使用同一
canonical EDN 全序，number/keyword/string/vector/map ID 的自反、对称、传递 corpus 均总定义。
effect event inventory 将 Generation、Command、Intent/Receipt、Lease、Recovery、Outbox 与
`progress/timed-out` 列为 observable-changing；Catalog trust、request tombstone、audit、Run/Stream/
Process/Broker 等不进入当前 effect projection 的 event 明确分类为 projection-neutral。timeout interpreter
逐 kind 覆盖 Run、Command、Stream、Intent、Outbox、Recovery、physical release、Generation release、
Transition、Process 和 Broker request；未知 timeout kind 抛错而非静默 no-op。公开 Coordinator corpus
覆盖 Intent、Command、Outbox、Recovery、physical release、Generation release，并先验证 fold 等于
Kernel projection 再执行 mutation。physical acquire/release、retry/confirm/abandon、owner cleanup、
restart/compaction corpus 继续相等。
mutation corpus 固定 expected 后分别改变 Journal、Kernel 和真实外部 observation，均要求等价失败。
Paper/provider 的 bounded trace 仍是 L2 falsification；上述
fresh-JVM/Adapter/canonical trace 是局部系统证据，不外推到所有 Adapter 或全部 shared alphabet。

## 8. Replay、checkpoint、compaction 和 duplicate 是 stutter

- replay 是对同一有序 event suffix 的确定性 `reduce evolve`；
- checkpoint 只替换起始 state/offset 的物理位置，但只有当 Journal 内的 `:checkpoint/anchored` event
  同时承诺其 hash、State root、offset、schema 和部署 trust root 时才可作为 replay 起点；未压缩 prefix
  存在时还会独立 replay 并比较完整 State，因此 checkpoint 不能自证或替换 Journal authority；
- compaction 仅在 checkpoint 已持久后删除已包含的物理 prefix，并保留 request/event、acquisition
  Receipt consumption 和 Broker revision head/history tombstone 于 checkpoint state；
- duplicate request 返回 tombstone reply，不追加 event；
- dispatched effect 的重复恢复由 Adapter idempotency/query 四分支决定，不会生成第二个业务
  terminal Receipt。

Recovery 的非空 graph 还要求每个节点具有 durable token preimage。Kernel 规范化并绑定其
Generation/Activation/Lease/Catalog/Runtime Artifact/Fence/handler，Adapter 调用前先 append
`:recovery/step-reserved` 并消耗 attempt fuel。crash 后复用同一 reservation/idempotency key；结构性
preimage 错误或 fuel 终止会把 Recovery 本身转入 durable Manual，因而不会遗留自动 progress obligation。

`:drain` timeout 的 cancel/manual/revoke 分别投影为 retained/manual/revoked Generation，并同步
Activation、active pointer 与 Generation authority terminalization；独立 Journal fold 使用单独转录验证
该合同，而不是调用 Kernel helper。

所以这些步骤在 `K`/`P` 投影上是 stutter；其断电原子性另由 fresh-JVM matrix 提供系统证据。

## 9. 结论和不适用范围

在 A1–A10、A12–A15 成立且仅使用内建 Fold（或满足同态法则的自定义 Fold）时，本文完成 E1、
E2、E4、E5、E6、E7 的 L4 refinement argument。它不把以下内容提升到 L4/L3：

- 真实数据库、消息系统或网络的 `≃A` 是否符合声明；
- 多进程 Leader fencing、永久磁盘损坏和不公平调度；
- Candidate 容器、凭证、文件、syscall、DNS/网络隔离；
- 不支持 idempotency/query 的不可逆 Emission 自动恢复。

这些项目必须由部署验收证据或 Manual 弱合同关闭；独立复核仍为 pending，本文不得自行授予 L5。

## 10. 第八轮 boundary refinement 加固

Recovery 的 concrete effect step 现在由 durable identity 而非调用者 token 参数定义：

```text
reserve(R,T,A) durable
∧ State[R].reservation[T] = {attempt A, status reserved}
∧ State[R].token[T] -> unique trusted Receipt -> Intent
---------------------------------------------------------
Dispatcher.recover(R,T,A) may invoke Adapter
```

Dispatcher 在同一 writer/effect fence 内重新装载并核对上述前提；任何缺项都映射为零 effect 的拒绝。
token 的 Generation、Activation、domain、Fence、external resource 与可选 Lease 由 Receipt/Intent/manifest
派生，因而 Candidate 不能借用 Production token 产生可观察步。Adapter result 若不在闭合 EDN 表示中，
concrete trace 追加 sanitized Manual terminal event，而不是重新执行同一 reservation。

checkpoint refinement 也增加了 trusted admission 与独立 schema compatibility 前提；frame checksum 定义为
实际 payload bytes 的 SHA-256，而不是对宿主对象的第二次 canonicalization。Supervisor inspection 归入与
execute/reconcile/recover 相同的 fenced Adapter alphabet。由此，第八轮 direct effect、deferred deputy、
cross-Generation、trust poisoning、future schema、invalid result、stuck abort、raw inspect 与 host Number
九类 concrete counterexample 均不再可生成。

本节仍不证明跨进程 writer lease、永久介质失败或目标环境 Candidate 物理隔离；这些边界继续由 R9/L5 阻塞。

## 11. 第九轮 Recovery parent 与 exact-boundary refinement

Recovery concrete step 的充分条件进一步收紧为：存在唯一 durable parent，parent lifecycle 允许该 Recovery，
其 Generation/Activation/Lease/domain 与当前 Fence 一致，且 invocation-local session、active reservation、
attempt 与 graph predecessor 同时匹配。`step-result` 消费 reservation 并留下 completion witness；只有所有 graph
节点的 result/completion witness 精确闭合时才可 complete。因此 parentless token、旧 Fence token、伪造 nil
attempt result 和零 effect completion 都没有 concrete trace，亦不能构成 valid State。

对 release/inspection，concrete 参数不再由调用者提供：Lease/Process entity identity 在 writer fence 内投影为
adapter、domain、external-ref 和 Fence。对 durability，metadata 被排除，所有 acknowledged frame/checkpoint
先映射到固定 printer bindings 下的一份 stable bytes，再对同一 bytes 校验 checksum 与 exact EDN round-trip。
对 startup/command，authority 与 exact representation gate 严格先于 Catalog seq、Journal lookup、decide 和 hash。

这些规则给出 S9-1～S9-7 的本地 refinement 修复；跨进程 leader、永久介质失败、真实外部系统 refinement、
目标环境隔离和未参与实现者 L5 仍不在本节结论内。

## 12. 第十轮 effect-subject 与 durable-value refinement

Process concrete subject 现在由 trusted start Receipt 唯一定义：其 Intent/Receipt/Token、adapter、domain、
external resource、Generation、Activation 与 Fence 必须同时相等。Process stop 只投影这份 State provenance；
调用者提供的其他真实 Token 不能产生 concrete effect。Transition abort 还要求 Generation 处于 unpublished
Candidate lifecycle，因而 active Production 没有 abort trace。

Inspection 不再是 projection 外的裸读：Receipt-backed entity 先生成 durable inspection Intent，再调用 Adapter，
并以成功/失败 Receipt 终结。late cleanup 在 admission 前完成 Token/Command subject equality。所有 Adapter
result 共用 strict durable gate；非法 release result 投影为 Manual/release-blocked，而不是可重复 effect。

durable value relation 排除 Cons 及其潜在 LazySeq tail，并保留 String 原始 code points。canonicalizer v2 下
Memory/File Journal、checkpoint、compaction 与 restart 对同一输入具有相同 admission、bytes equality 和 replay
语义。上述 refinement 仍以 A1～A15 和本地 Adapter 模型为条件，不覆盖 R9/L5 及真实部署隔离。

## 13. 第十一次 owner、inspection 与异常通道 refinement

独占 effect 的 concrete owner relation 现在包含永久 Receipt tombstone：

```text
Intent.effect-owner = Process(P)
∧ Receipt(R).intent = Intent
∧ owner[R] = Process(P)
∧ append-batch(Receipt(R), owner[R], Process(P).running/provenance)
-----------------------------------------------------------------
R 不能再 refinement 为 Process(Q) 或 Lease(L) 的 effect subject
```

三个 event 位于同一 Journal batch，任一可见 crash prefix 都看不到“Receipt succeeded 但 owner 未绑定”的
中间 State。Receipt 前的 dispatched prefix 仍由相同 Intent reconciliation；不可判断时 refinement 到
Manual/orphaned，而不是另建 effect。

Inspection concrete alphabet 独立为 `plan-inspection → dispatch → inspect! → Receipt/Manual`。operation 固定为
`:entity/inspect`，source operation 仅留在 provenance；普通 `execute!`/`reconcile!` trace 不是合法 refinement。
durable scalar relation 排除 Float 与非 finite Double；异常 relation 把任意 Throwable 投影为固定
`:adapter/exception` evidence。独立 oracle 同步转录 release Manual 的 Lease `:orphaned` 副作用。上述仍不
外推到 R9 目标环境或未参与实现者 L5。

## 第十二轮 refinement 加强（2026-08-18）

本轮把四个此前过宽的 refinement 前提收紧为可执行关系：

1. Process effect 不只要求 `Receipt -> owner`，还要求 effect 前存在唯一 `Process -> start Intent`
   reservation；成功提交后 reservation、Receipt claim 与 Process provenance 构成双向闭包；
2. inspection 每个入口先做相同的 status/current authority/subject gate，且 observation 只能由 `inspect!`
   的版本化 result grammar 产生；generic business reconcile 不再是合法 refinement；
3. `strict-edn(result)` 只证明表示闭包。Adapter refinement 另要求 method-specific status、attribution、
   content ID 与 subject grammar；语义非法值 refinement 到 durable Manual；
4. `≃P` 独立侧显式观察 Process 与 Receipt/Lease ownership；ProcessAdapter 真实侧使用持久 PID + start
   instant observation，形成 Kernel State、Journal fold 与外部 observation 三侧 differential。

Recovery publication 语义错误 refinement 到固定 Manual terminal；Journal crash/outage refinement 到同
reservation/idempotency key 的 reconcile。Symbol/Keyword admission 只在 printer/reader fixed point 上定义。
这是实施者本地 argument，不是论文定理无条件继承；R9 与未参与实现者 L5 仍 pending。

## 14. 第十三轮 subject、bytes 与 commit-fact refinement

Process concrete subject 现在由完整 start Intent、owner、authority provenance 与实际 PID/start instant 共同
确定，而不再由可复用的 `operation/id` 代表。owner-less start 没有抽象 owner，因而在 concrete effect 前
拒绝；stop Recovery 的 content ID、Process 指针、parent 与 token 必须双向一致，所以 namespaced ID 或已有
不匹配 Recovery 不能 refinement 为成功 stop。

Adapter concrete return relation 使用 result protocol v2：execute、reconciliation、recovery、inspection 各自
有 exact key set、显式 tag/version 和 requested subject。多 tag、extra/missing field、wrong subject 不属于
relation；Recovery 的负 status refinement 到 durable Manual，而不是成功完成。canonicalizer v3 又把 durable
value relation 收紧为 `value = EDN-read(UTF8-decode(UTF8-encode(canonical-EDN(value))))`，因此 hashing 与
Memory/File persistence 不再对孤立 surrogate 分叉。

`≃P` 的独立侧新增 active/terminal Process task history。Recovery publication trace 则以 request key 的
Journal/State commit fact 分类：未提交可 terminalize，Journal-only commit 等待 replay，State commit 后的
notification failure 是 stutter，不可产生 Manual。以上仍以本地单 writer、受信 Catalog 与 Adapter 合同为
前提；R9 目标环境和未参与实现者 L5 不在该 refinement 结论内。

## 15. 第十四轮部分效果、重放 bytes 与因果 history refinement

execute concrete return relation 进一步区分无效果失败与可能已发生效果的失败。前者没有 external object
投影；后者只有在同一原子提交中建立 `Receipt -> owner -> Process provenance -> Recovery token` closure
时才可进入 relation。Process marker/reconciliation 的内外 subject 必须同时等于当前完整 Intent subject，
所以合法但陈旧的 marker 只能 refinement 为 conflict/Manual，不能 refinement 为当前 Process success。

inspection concrete step 保留 `present/absent/conflict/unknown` tag；payload 不再承担重新推断 tag 的职责。
Process present 只有在 external-ref、PID、alive 与 start identity 全部匹配 source Receipt 时才是合法观察。
late-command cleanup 则以完整 command/Run/authority/token preimage 的内容 ID 连接唯一 Recovery，只有对应
Recovery 的 durable completed fact 才映射为 `cleaned? true`。

durable replay relation现在直接定义在原始 bytes 上：`bytes = canonical-bytes(EDN(strict-UTF8(bytes)))`。
因此同步重算 checksum/hash 的非法 UTF-8 或非规范文本没有 concrete replay step。`≃P` 的 task history 来自
Kernel 专用状态，而非公开 audit；独立 fold 对 begun/terminal 做因果验证。Recovery 边界内可捕获 hostile
`Throwable` refinement 为 durable Manual terminal；进程级 fatal failure 仍 refinement 到既有 crash/restart
与 Adapter idempotency/reconcile 模型，而非无条件 exactly-once。上述结论仍受 R9 与 L5 边界限制。

## 16. 第十五轮对象同一性、live cleanup 与 batch admission refinement

Process concrete effect relation 现在要求 owner reservation 先于 effect，并把 Receipt external-ref、result 中的
PID/完整 identity、Intent subject、Process owner 和 Recovery payload 投影为同一个 external subject。普通
Intent 的 `:possibly-applied` 不属于该关系；Process partial success 则 refinement 到 live
`:cleanup-required` obligation，而不是 terminal orphan。该 obligation 只有在 Recovery 完成、可验证 absence
或 durable Manual 后才能释放 borrower 并从 quiescence ranking 中消失。

late-command cleanup 把 immutable authoritative preimage 与执行 token 分开：Recovery ID 等于前者的 content
ID，后者的 normalization 只影响执行状态，不改变 identity。相同 command result 在进程内和 Journal restart
后均 refinement 为同一 Recovery 的 stutter。Process task trace 只接纳 non-nil ID 的单一 active begin，terminal
之前必须存在该 active task；stop 的 in-flight rejection 没有 concrete draining prefix，因此独立 fold 与 Kernel
对失败 trace 给出同一结果。

Journal concrete trace 的 batch relation由 append/replay 共用：stored offset 必须等于 event count 推导值，首批
必须从 0 或合法 checkpoint anchor 开始，batch ID/hash、exact schema、request-key 和 event-id uniqueness 均可
重算。File restart 或 compaction 不能引入 Memory append API 无法产生的历史。以上恢复 S15-1～S15-6 的本地
refinement argument，但仍以前述单 writer、受信 Catalog 和 Adapter 合同为条件；R9、跨进程 fencing、目标
OS/存储以及未参与实现者 L5 不在结论内。

## 17. 第十六轮 inspection authority、时间身份与 Journal 语义 refinement

Process concrete orphan step 不再对应公开 status assignment，而对应一个 Kernel-owned inspection step：
trusted inspection Intent/Receipt、显式 absent observation、source start Receipt、external-ref 与完整 Process
subject 必须同时属于 current authority。该 evidence 与 status/borrower mutation 同批，所以 live
`cleanup-required` Process 不存在“先释放 obligation、以后再验证 absence”的 concrete trace。

late-command concrete input 被分成无 authority 的 transport envelope 与 Kernel-owned authoritative Receipt。
Receipt 副本的删除或修改没有 refinement step；只给 command identity 时，cleanup token 仍从 durable Receipt
解析，并映射到同一 content-addressed Recovery。Process token 又在 Receipt admission 时关闭 outer authority
和 payload subject，因此合法 Receipt 后不会在 Recovery pre-plan 因同一结构/current Fence 再失败。
`cleanup-required` timeout 与 Supervisor failure 都 refinement 到 completed Recovery 或 explicit Manual，而不
映射为无 evidence orphan。

Process task trace 采用 consume-once execution identity：begun 将 ID 永久加入 used set，terminal 只删除
active membership 而不删除 tombstone。因此旧 terminal 无法改变一个不存在的第二生命周期。Journal concrete
trace 则要求 batch request envelope 与唯一末尾 committed event 语义相等，且 event type/schema 属于 closed
admission domain；Memory/File/restart/checkpoint/compaction 对合法与不可能历史给出相同关系。

这些约束恢复 S16-1～S16-6 的本地 refinement argument，但仍以受信 Catalog、单 writer 与 Adapter 合同为
前提。R9、跨进程 fencing、目标 OS/存储以及未参与实现者 L5 不在结论内。

## 18. 第十七轮 terminal evidence、delivery 与 command-proved replay refinement

Process concrete terminal relation 现在按对象 subject 而不是状态名判定。`failed`/`revoked` 保留 live borrower
与 cleanup ranking；`stopped` 只有在 completed Recovery 的 durable token 精确指向 start provenance，或 trusted
inspection 给出 current absent 时才有 concrete step。Transition 可共享 cleanup Recovery，但必须含该 Process
的 exact token；仅同 Generation 或仅 completed 状态不构成证据。linked Recovery 的 completed/Manual 与 Process
终态同批，因此不存在 Recovery 已终结而 Process 永久 stopping 的抽象空洞。

Command result concrete relation 在 issue 时固定 domain、writer schema/fence 和 content-addressed delivery ID。
Reducer delivery 使用该 ID 与 authoritative Receipt 派生的稳定 key，Kernel marker 永久记录 consume-once；错误
domain 没有 write step，进程内或 restart 后重复 delivery 映射为 stutter。closed Run 的 token Receipt 则映射到
Supervisor 可枚举的唯一 late Recovery；缺少 Dispatcher authority 没有 audit-only concrete step。

Journal refinement 采用 command-proved batch relation：每个 request committed event 持久化 command preimage，
event occurrence ID 绑定 request-key/index/body；migration 后从先前抽象 State 重新运行 `kernel/decide`，完整比较
events/reply 并验证 next State。File bytes 可以先作为不受信存储存在，但只有通过该 shared admission 的前缀才
映射为 Kernel history；不可产生的 known event、reply-divergent migration 和伪造因果前缀没有 refinement step。
以上仍以单 writer、受信 Catalog/Adapter 合同为条件，R9、目标 OS/存储及未参与实现者 L5 不在结论内。

## 19. 第十八轮 trusted delivery、cleanup authority 与 format refinement

Command result 的 concrete trace 现在先产生 Kernel reservation，再在被 target 固定的 application authority、
AppEventLog 与 domain registration 上写 input/state-advanced，最后以包含 previous/next Root commitment 的
effect Receipt terminalize。无 effect 的公开 marker 和第二个独立 ReducerRuntime 都没有 refinement step；
effect 后 terminal 前崩溃则由 reservation 与 AppEventLog idempotency 恢复为同一 transition。

completed Command 在 delivery/cleanup/Manual 前仍映射为 live obligation。Generation revoke 把业务使用路径
变为 late，但 Recovery 沿 effect 时固定的 Fence 保留 cleanup capability；terminal Recovery/Manual 与 Command
borrower release 在 fold 中同闭包。Process terminal 则由 stopped/orphan/invariant 共用的 exact evidence relation
决定，注册者无法预置 inspection provenance。

FileJournal refinement 先区分物理坏尾与语义版本：缺失/未知 `journal/format-version` 的 hash-valid frame 无损
失败，不执行 repair；当前格式才进入 command-proved replay。Process Recovery handler/version 由 authenticated
Catalog Runtime contract 决定并在 effect 前校验。上述为本地条件化论证，R9/L5 不在结论内。

## 20. Kernel 简化后的规范事实位置

本批是 schema 3 内的 behavior-preserving refactor，不改变 concrete/abstract relation。规范事实的位置调整为：

- Recovery parent/current authority：`ca.jhuo.cordure.kernel.recovery/parent-errors`；admission、reserve、
  Dispatcher effect 与 invariant 仍分别调用；
- Generation release completion：`ca.jhuo.cordure.kernel.generation-release` 内的 obligation completion
  projection；finalize、Manual resolution 与 invariant 仍保留独立边界；
- Process effect subject：`ca.jhuo.cordure.kernel.process-inspection` 的 Receipt subject、start provenance 与
  token authorization；同一模块也拥有 Process/Inspection command、evolve 与领域 invariant；
- Broker authority：`ca.jhuo.cordure.kernel.broker` 的 route authority/revision preimage、CAS、tombstone 与 request custody；
- Command delivery closure：`ca.jhuo.cordure.kernel.run-command` 的 result target/effect evidence/result obligation，
  同一模块拥有 Run/Command/Stream admission、evolution、timeout helper 与领域 invariant；
- Progress inventory：`ca.jhuo.cordure.progress-spec` 独占 kind/source、record lookup 与批量 authority view；
  `ca.jhuo.cordure.kernel.progress-timeout` 独占 pending kind dispatch、timeout admission/evolution，Command liveness
  调用 `run-command` 的 delivery projection，`broker-request` 不再旁路；
- Generation release invariant：`ca.jhuo.cordure.kernel.generation-release/invariant-errors`；
- Durable Event alphabet：`ca.jhuo.cordure.kernel.event-types/event-types`；Kernel evolve 与 Journal ingress
  共享该 72 项集合，逐项路由 Gate 验证 closed-world 一致性；
- 顶层 `ca.jhuo.cordure.kernel` 继续拥有 closed-world command/event dispatch、State root、公开 facade，并由
  `invariant-errors` 聚合 global/cross-domain、Broker、Run/Command/Stream、Recovery、Generation release、
  Process/Inspection 与 Outbox。

因此模块移动不会给持久化数据新增 handler selection 能力，也不会删除 admission/effect/invariant 中任一
refinement 边界。KS0–KS12 已在 checkpoint schema 3 / Journal format 2 内完成；按需 projection 继续替代持久化
派生索引。该结论仍不包含 R9、目标环境 L3 或未参与实现者 L5。

## 21. Kernel 第三轮事实去重 refinement

第三轮仍在 checkpoint schema 3 / Journal format 2 内进行，没有改变 concrete State、command、event 或
checkpoint relation。command/event 的 closed world 不再由手工复制集合证明，而由 runner 解析实际 dispatch
`case` form；runtime 仍先按共享 durable Event alphabet 拒绝未知类型。因此合法 trace 的 alphabet 不变，新增
dispatch 分支或 owner 漂移会使 exact Gate 失败。

Process Receipt/inspection、Broker readiness、Generation Release completion、Outbox terminal evidence 与
Recovery result closure 的多次手写等价关系被替换为各领域的规范投影。admission、effect-time revalidation 与
invariant 仍是三个调用边界：共享的是纯投影，不是检查时机。因而 refactor 只改变同一抽象谓词的表示，不允许
effect-time 使用 admission 时的 stale 结论，也不把 invariant 退化为构造器假设。

被删除的 `:generation/manifest-consistency` 是 exact activation closure 的真子条件：后者证明声明集合等于所有
归属于该 Generation 的 activation，已经同时证明存在性与反向归属。ordinary live Intent 的 weak grant closure
被包含在 live authority 的 exact grant attribution、operation membership、current generation/fence/domain 与
borrower authority 中；acquisition consumption 的重复 Receipt trust/entity/provenance 分量由 effect-owner closure
和 reverse acquisition provenance 共同证明。mutation Gate 对原反例保持拒绝，所以 invariant `72 -> 71` 不扩大
concrete-to-abstract relation。

KS17 没有执行：没有 State schema 4 的显式批准，且 schema 3 强阶段已经达到全部硬预算；因此不存在隐含字段
删除、checkpoint migration 或 Journal compatibility 新断点。第三轮仍只支持本地条件化 refinement argument；
R9、目标环境 L3、真实 OS/介质/Adapter/Process、跨进程 fencing 与未参与实现者 L5 不在结论内。

Review correction 明确区分 canonical constructor 与兼容性 relation：新写入仍由 constructor 产生最小 core，
旧 schema-3 State 的验证则要求 content ID 正确且 core projection 相等，不要求整张 map exact equal。Process table
key 是独立 authority coordinate，不能由 record 自身字段反向定义。Acquisition consumption 的 concrete relation
通过 Receipt owner projection 绑定 Lease direct/provenance receipt ID，即使 physical discriminator 被破坏也没有
抽象 step。root-pin-counts 继续表示 role occurrences，而不是 distinct Root owners；因此相同 Root 承担两个角色
仍投影为计数 2。上述 correction 恢复原 relation，没有引入 schema 或 Journal format 变化。
