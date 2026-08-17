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

派生索引 `borrow-index`、`lease-owner-index`、`pending-intent-ids`、`root-pin-counts` 不属于
权威输入；`rebuild-indexes` 是它们的唯一规范函数。令 `K(S)` 为 `kernel-observable` 的 canonical
投影。令 `P(S,A)` 为 `K(S)`、从头 Fold/Build 结果和各 Adapter `≃A` 观察量的组合投影。

命令提交的唯一线性化顺序是 Journal batch 顺序。Coordinator 对一个 request 执行：

```text
decide → event identity → validate-next-state → progress gate → durable append → publish state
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

### 引理 P2：命令分支不会绕过身份和归属来源

以下 case partition 覆盖 `kernel/command-types` 的全部成员：

| 分组 | command | 局部构造规则 | 下一状态全局检查 |
|---|---|---|---|
| 内容身份 | `audit/record`、`program/register`、`build/register` | canonical EDN、内容 ID 重算、immutable ID | content closure、event tombstone |
| Transition | `transition/plan`、`transition/change-status` | 唯一 ID、有限允许边 | transition 终态/Progress gate |
| Generation | `generation/stage/fail/ready/activate/retain/drain/release/release-finalize/revoke` | Build 派生 manifest、激活时完整重验、原子 release workflow | active 唯一、manifest/owner/release closure |
| Run/Command/Stream | `run/*`、`command/*`、`stream/*` | 从父级复制 generation/activation/binding/fence/lease/root | borrower attribution、snapshot closure |
| Capability/effect | `grant/register`、`intent/create/dispatch/manual`、`receipt/record` | Generation×domain×intent-kind 矩阵、own/parent borrower、effect-time recheck | grant/intent/receipt closure、pending index |
| Lease | `lease/acquire/acquire-from-receipt/readiness-record/plan-release/release/health` | owner 仅由 Generation workflow 改变；Receipt/readiness/pinned token 校验 | 双向 owner、dependents、borrow/recovery guard |
| Recovery/Process | `recovery/*`、`process/*` | 显式 DAG step、有限状态边、in-flight guard | recovery/process borrower closure |
| Broker | `broker/publish-route/request-begin/request-complete` | route CAS、冲突后从最新 Root 重算、manifest/readiness 重验 | route borrower、request borrower、root pin |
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
in-flight request 都对应 live borrower。`rebuild-indexes` 从权威 borrower 计算反向边；
`releasable?` 同时要求：非 active、无 borrower、无 lease dependent、无 recovery。Release command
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

只讨论输入停止后的内部推进，并采用 A3、A5–A8。每个 workflow admission 持久化有限
`work-budget`；创建子 obligation 必须消费父预算。对 obligation multiset 定义字典序自然数度量：

```text
μ = [W, R, D]
W = 所有未完成 workflow/child 的剩余预留工作势能之和
R = 所有有限 retry 剩余次数之和
D = 到下一个 logical deadline 的非负距离之和
```

非 stuttering 转换分为：

1. 父 workflow 展开 children：children 总预算严格小于父预算，`W` 降低；
2. 成功/Cancel/Revoke/Manual：删除或降低 obligation 势能，`W` 降低；
3. retry：`W` 不变，`R` 降低；
4. logical tick 到下一 deadline：`W,R` 不变，`D` 降低。

hard gate 同时检查 budget、handler、attempt/retry、deadline/timeout 与有限 DAG。Supervisor 的
logical-time driver 持续把 `timeout-commands` 送入 Coordinator。外部系统永久不答复时，物理结果
未知的 Process/Intent/Outbox/Recovery 不释放保护资源，而是持久进入 Manual/Orphaned；无法 query
时不推测成功。spawning explorer 对 child creation、retry、deadline、Manual 和 crash/restart stutter
做有界穷举，并能拒绝无限 spawn/retry/缺 handler 反例。

## 6. E7 / Theorem 73 替换：Success confluence

定义两个完成事件独立，当且仅当它们：

- 修改不同权威实体键；
- 不共享 expected-root、fence、owner、borrow 或状态前置条件；
- Adapter contract 声明业务幂等键彼此独立；
- 不属于 conflict Fold 的同一 identity/path。

对独立事件 `a,b`，`evolve` 的权威写是不同 map path 的 `assoc`、不同元素的 set add/remove，或
不同实体的终态更新；这些操作两两交换。每步之后的 `rebuild-indexes` 是权威实体的纯函数，event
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
`program/register`、`build/register`、Generation、Run command，且只经 Coordinator 产生 event。

生产投影从 active Generation 追到已登记 Program 与 immutable binding snapshot；旧 Run 的
snapshot 从真实 Run record 读取。Crash/restart 通过 Journal factory 新建 Journal/Coordinator。
系统测试还覆盖：fresh JVM 在外部 Workspace effect 成功而 Receipt 未持久时退出，新 JVM
reconcile 同一 operation，随后与 `canonical-build` 比较真实 quiescent Kernel State。

`p-equivalent?` 不再接受两个任意 map；第一参数必须通过 Kernel closure/quiescence 检查，再由
`kernel-spec-observe` 自行投影。Paper/provider 的 bounded trace 仍是 L2 falsification；上述
fresh-JVM/Adapter/canonical trace 是局部系统证据，不外推到所有 Adapter 或全部 shared alphabet。

## 8. Replay、checkpoint、compaction 和 duplicate 是 stutter

- replay 是对同一有序 event suffix 的确定性 `reduce evolve`；
- checkpoint 只替换起始 state/offset 的物理位置；
- compaction 仅在 checkpoint 已持久后删除已包含的物理 prefix，并保留 request/event tombstone
  于 checkpoint state；
- duplicate request 返回 tombstone reply，不追加 event；
- dispatched effect 的重复恢复由 Adapter idempotency/query 四分支决定，不会生成第二个业务
  terminal Receipt。

所以这些步骤在 `K`/`P` 投影上是 stutter；其断电原子性另由 fresh-JVM matrix 提供系统证据。

## 9. 结论和不适用范围

在 A1–A10、A12–A15 成立且仅使用内建 Fold（或满足同态法则的自定义 Fold）时，本文完成 E1、
E2、E4、E5、E6、E7 的 L4 refinement argument。它不把以下内容提升到 L4/L3：

- 真实数据库、消息系统或网络的 `≃A` 是否符合声明；
- 多进程 Leader fencing、永久磁盘损坏和不公平调度；
- Candidate 容器、凭证、文件、syscall、DNS/网络隔离；
- 不支持 idempotency/query 的不可逆 Emission 自动恢复。

这些项目必须由部署验收证据或 Manual 弱合同关闭；独立复核仍为 pending，本文不得自行授予 L5。
