# Cordure v0.3 第四次修复后代码复核报告

状态：**未通过；S2-2、S2-4A、S2-6 本地关闭；S2-1 仅在扩大 TCB 的假设下条件化关闭，S2-3、S2-4B、S2-5 重新打开；R9 仍 pending 且不是唯一阻塞项**

复核日期：2026-08-17

代码基线：`1a3d988` 加当前未提交工作树

适用合同：`:cordure/equivalence-v0.3`

相关材料：

- [架构设计 v0.2](code-as-data-architecture-v0.2.zh.md)
- [论文同等效果计划 v0.3](code-as-data-equivalent-effects-plan-v0.3.zh.md)
- [证明义务 v0.3](proof-obligations-v0.3.zh.md)
- [Refinement 论证 v0.3](refinement-argument-v0.3.zh.md)
- [假设账本 v0.3](assumption-ledger-v0.3.zh.md)
- [实施状态 v0.3](implementation-status-v0.3.zh.md)
- [第一次修复后复核报告](code-review-follow-up-v0.3.zh.md)
- [第二次修复后复核报告](code-review-follow-up-v0.3-round-2.zh.md)
- [第三次修复后复核报告](code-review-follow-up-v0.3-round-3.zh.md)
- [修复任务 v0.3](code-review-remediation-tasks-v0.3.zh.md)

> 本文复核第三次报告 S3-1–S3-7 的后续本地修复。第三次报告及其“实施者后续修复记录”保留为
> 历史基线；当前独立复核判定以本文为准。本文没有修改被复核代码，也不授予独立 L5。

## 1. 总体结论

本轮不能接受“S2-1、S2-2、S2-3、S2-4B、S2-5、S2-6 的反例 Gate 已重新关闭，S2-4A
继续关闭，仅 R9 pending”的完整判定。

本次确认已经生效的改进包括：

- 公开 `submit-command!` 已禁止 `:receipt/record`；
- acquisition Receipt 已有独立、单调的 consume-once tombstone，且 release、restart、checkpoint 和
  compaction 不恢复其消费能力；
- 默认 Generation release retry 可通过 production hard gate，attempt/fuel 语义一致，耗尽后保持
  durable Manual；
- Manual retry 已纳入全局 ranking；单 Lease 与多 Lease retry 的真实 production transition 都严格
  下降；
- Build 已持久化完整 Catalog preimage，并从该 preimage 精确重算 Runtime Artifact；公开
  attestation 标记已删除；
- Broker revision head/history 已独立于 route presence 持久化，删除也产生 tombstone；
- Journal effect fold 已使用 canonical EDN comparator，physical release、Manual resolution 和三侧
  mutation 的既有回归明显增强；
- 用户报告的 CI、JAR、lint、soak 和 chaos 结果均可独立复现。

但是，当前仍有五条可重复、合法或受支持边界上的反例：

1. `record-boundary-receipt!` 是任意持有 Coordinator 的同 JVM 调用者都可调用的公开函数；调用者可让
   它为伪造 Receipt 添加 trusted provenance，造成外部物理资源仍存在而 Kernel 宣告已释放；
2. Build admission 只证明“Runtime Artifact 与调用者提供的 Catalog preimage 自洽”，没有证明该
   Catalog 是受信任 Catalog；任意自洽的新 Catalog/Program/Build 闭包仍可从公开入口注册并执行；
3. `:generation/release` 只在原状态为 `:draining` 时检查全局 ranking，但 Kernel 也允许从
   `:failed`、`:retained`、`:revoked` 发起 release；真实 accepted transition 可使 ranking 严格增加；
4. 独立 Journal fold 没有处理合法的 `:progress/timed-out` effect event，导致 valid、quiescent
   timeout 轨迹与 Kernel effect observable 不相等；
5. `kernel-observable` 仍使用 Clojure 默认 `sorted-map`/`sorted-set`，合法异构 EDN ID 会使
   `k-equivalent?` 对 `state` 与其自身比较时抛 `ClassCastException`。

因此，当前仍只能发布为：

> 面向论文同等效果的实现原型；尚未成为已验证的替代内核。

## 2. 复核方法与证据边界

本轮按以下规则判定：

- 公开 Coordinator API、真实 `supervisor/start-runtime!`、Dispatcher、Journal replay 和文档声明支持的
  command 都属于受支持系统边界；
- “trusted” 名称或调用者不可设置的 EDN boolean 不构成不可伪造 capability；可信性必须来自受控
  API/对象/进程边界，或者被明确写入并执行部署 TCB 假设；
- content ID 和 preimage 重算证明内容一致性，不证明内容由可信主体授权；
- “所有 release/retry 严格下降”是全称命题；只覆盖 draining release 和 retry 的 guard 不能证明
  failed/retained/revoked release；
- 独立 oracle 必须对合同允许的输入域总定义，并覆盖每个会改变 observable 的 event；
- 一个合法且可重复的反例足以推翻对应的全称安全、进展或等价声明；
- CI、soak 和 chaos 是其采样轨迹上的有效证据，但不会消除生成器没有覆盖的确定性反例。

本轮继续采用 MU/最小更新原则：已通过的机制保留其局部正面证据，只撤回被反例直接击中的全称
结论。工程反例置信度约为 0.97（doxa），但本文不是形式证明或独立 L5。仓库要求的
`$consult-expert` 在当前会话没有可调用的对应 skill/tool，因此没有把专家复核或签署计入证据。

## 3. Findings

### S4-1 — P0（威胁模型条件化）：trusted Receipt ingress 仍是无鉴权的公开函数

#### 根因

[`coordinator.clj:117`](../src/ca/jhuo/cordure/coordinator.clj#L117) 的公开 `submit-command!` 已正确拒绝
`:receipt/record`，这是本轮确认的真实修复。

但 [`coordinator.clj:138`](../src/ca/jhuo/cordure/coordinator.clj#L138) 同时暴露了公开
`record-boundary-receipt!`。该函数接受任意 `coordinator`、`receipt` 和 `request-key`，随后直接调用
内部提交路径并设置 `:receipt/trusted-boundary? true`。API 没有 Dispatcher capability、调用者身份、
不可伪造 token 或进程隔离检查。

[`kernel.clj:1673`](../src/ca/jhuo/cordure/kernel.clj#L1673) 只检查这个 boolean，并在成功 Receipt 上
生成 `:lease/release-result`。因此，普通调用者虽然不能从 public command map 自己设置 trusted bit，
却可以调用另一个公开函数让系统代为设置。

#### 可执行轨迹

先经公开命令创建正常 physical release Intent，但不让 Dispatcher 执行 Adapter；再直接调用
`record-boundary-receipt!` 提交内容 ID 自洽的伪造成功 Receipt：

```clojure
{:direct-call-accepted true
 :receipt-trusted true
 :external-still-present true
 :generation-status :released
 :lease-state :released
 :valid true}
```

真实 mock 外部对象仍存在，Kernel 却把 Lease 与 Generation 终结为 released，State 仍通过 invariant。
这说明 provenance 位被设置成功，但调用该 boundary 的主体没有被认证。

#### 条件化判定

若部署合同明确规定“所有能取得 Coordinator 引用并调用 `record-boundary-receipt!` 的同 JVM 代码都在
TCB 内”，且模块打包/对象分发/进程边界确实执行这一规定，本 finding 可降级并把 S2-1 条件化关闭。

当前 [A9](assumption-ledger-v0.3.zh.md#L19) 只声明 terminal Receipt 经可信 Dispatcher ingress，未把
任意同 JVM 调用者纳入 TCB，也没有记录 Coordinator 引用或该函数的分发约束。按照前几轮对公开
Build attestation 所采用的同一标准，S2-1 仍未无条件关闭。

同类入口 [`record-release-dispatch-failure!`](../src/ca/jhuo/cordure/coordinator.clj#L149) 与
[`plan-maintenance-lease-release!`](../src/ca/jhuo/cordure/coordinator.clj#L157) 也应一起审计，避免以
“内部”docstring 代替 authority enforcement。

#### 必须修复或收紧合同

1. 由 Dispatcher factory 创建不可伪造 capability，并把 trusted ingress 放在只持有该 capability 的
   对象/协议上；或把 Receipt ingress 隔离到不可被应用代码直接调用的进程边界；
2. public namespace 不应导出能自行添加 trusted provenance 的普通函数；
3. 若选择扩大 TCB，须在假设账本、部署拓扑和 API 分发约束中明确记录，并加入非 Dispatcher caller
   无法获得/调用该 capability 的系统测试；
4. forged release Receipt 必须在进入 Journal 前拒绝，Kernel、offset 与真实外部对象均保持不变。

### S4-2 — P1：Catalog preimage 已闭合，但 Catalog 的可信根仍不存在

#### 根因

[`catalog_runtime.clj:108`](../src/ca/jhuo/cordure/catalog_runtime.clj#L108) 会重算 Catalog ID 和 Runtime
Artifact；[`kernel.clj:664`](../src/ca/jhuo/cordure/kernel.clj#L664) 会检查 Program、IR、Build、Catalog
preimage、Runtime Artifact、function artifact 和 binding closure。这些都是有效的一致性检查。

但是，公开 [`:program/register`](../src/ca/jhuo/cordure/kernel.clj#L809) 和
[`:build/register`](../src/ca/jhuo/cordure/kernel.clj#L819) 接受调用者新建的任意 Program/Catalog
identity。系统没有：

- 受信任 Catalog registry 或 allowlist；
- 绑定完整 closure root 的签名；
- 隔离 build service 签发并可验证的 Receipt；
- 已登记 Catalog ID 到权威 preimage 的不可变映射。

[`verify-build-runtime!`](../src/ca/jhuo/cordure/catalog_runtime.clj#L139) 只解析已经加载到宿主中的 Var，
并检查 descriptor version；它不会判断“这个 Catalog 是否由受信任构建主体授权”。

#### 可执行轨迹

构造一个新的自洽 Catalog，将：

```text
injected/run -> ca.jhuo.cordure-test/catalog-runtime-increment
```

加入 Runtime registry，再重算 Program、IR、Runtime Artifact 与 Build 的全部 content IDs，经公开
Coordinator 注册。结果为：

```clojure
{:program-accepted true
 :build-accepted true
 :catalog-id
 "catalog:sha256:f6dff0a416e70c9f7d0ec8ed1e35a4b9d19f8c56a4f5f80c069d066a58c975f5"
 :runtime-symbols (injected/run)
 :host-result 42
 :valid true}
```

这不是 preimage mismatch：所有内容都精确自洽。反例证明当前代码实现的是：

> Artifact 来自调用者提供的 Catalog。

而 [A13](assumption-ledger-v0.3.zh.md#L23) 和当前证明使用的是更强命题：

> Artifact 来自受信任 Catalog。

内容寻址只能证明前者，不能自动推出后者。

#### 必须修复

1. 建立受信任 Catalog registry，Build 只能引用 registry 中按 content ID 登记的不可变 preimage；或
   验证由隔离 build service 签发且绑定 Program/IR/Catalog/Runtime Artifact 全闭包的签名/Receipt；
2. Catalog trust admission 必须先于 Build/Worker 执行，且不能由提交同一 Build 的调用者自行授权；
3. host verifier 应按已授权 Catalog 的 runtime registry 解析，不应以“所有已加载且 version 相同的
   Var”为可信集合；
4. 加入 self-consistent but untrusted Catalog、额外 runtime symbol、危险已加载 Var 和 restart 后
   registry persistence 回归。

### S4-3 — P1：全局 ranking guard 没有覆盖所有被接受的 Generation release

#### 根因

[`progress.clj:114`](../src/ca/jhuo/cordure/progress.clj#L114) 的 `assert-spawn-descent!` 只在以下两类
transition 比较 before/after tuple：

- `:generation/release` 且原 Generation 状态为 `:draining`；
- `:generation/release-resolve` 且 action 为 `:retry`。

但 [`kernel.clj:996`](../src/ca/jhuo/cordure/kernel.clj#L996) 明确允许从 `:draining`、`:retained`、
`:failed` 或 `:revoked` 发起 `:generation/release`。后三种路径会创建新的 release workflow、Intent 和
Lease obligation，却绕过全局 descent guard。

#### 可执行轨迹

在真实 production hard gate 下，为一个 `:failed` Generation 关联 physical Lease，再提交首次
`:generation/release`：

```clojure
{:reply {:generation/id :failed-rank-g
         :status :release-planned
         :release/obligations 1}
 :before [0 0 0 0 0]
 :after [7 3 1 2 0]
 :compare 1
 :progress-errors []
 :valid true}
```

command 被接受，且 `after > before`。因此当前
[Refinement progress 论证](refinement-argument-v0.3.zh.md#L117)、
[E6](proof-obligations-v0.3.zh.md#L20)、[L11](proof-obligations-v0.3.zh.md#L39) 和
[M6](implementation-status-v0.3.zh.md#L15) 中“所有 generation release/retry 在 append 前严格下降”的
表述不成立。

#### 语义选择

可以有两种一致的修复方向：

1. 若 failed/retained/revoked release 属于输入停止后的 Supervisor 内部推进，则必须在此前状态中预留
   势能，并对这些路径执行同一 before/after strict descent；
2. 若它们被定义为新的、外部提交且有界的 workflow admission，则可允许首次引入有限 work，但必须
   从 E6/L11 的“每个 release 严格下降”命题中排除，并为 admission 后的内部推进给出单独有限性论证。

在代码和文档选择同一个模型之前，S2-3 保持打开。

#### 必须修复

1. 扩展 guard 覆盖每个被接受且会 spawn obligation 的 release path，或正式缩小 theorem 的 transition
   分类和声明；
2. 为 draining、failed、retained、revoked 各加入 production transition differential；
3. 测试应断言 command admission 与真实 tuple 关系，不能只断言 `progress-errors` 为空；
4. 调整 E6、L11、M6 和 refinement argument，使文档与实际 transition classification 一致。

### S4-4 — P1：Journal effect oracle 未解释 `:progress/timed-out`

#### 根因

[`equivalence.clj:30`](../src/ca/jhuo/cordure/equivalence.clj#L30) 的独立 `fold-effect-event` 对多个
effect event 建立了独立解释，但没有 `:progress/timed-out` 分支；未知 event 直接返回原 state。

相对地，[`kernel.clj:3453`](../src/ca/jhuo/cordure/kernel.clj#L3453) 对
`:progress/timed-out` 实现了完整状态转换，会按 kind 改变 Command、Intent、Lease、Outbox、Recovery、
Generation release 等对象的 terminal/Manual 状态，写入 timeout evidence，并可能改变 borrower 或
owner 相关 observable。

#### 可执行轨迹

经公开 Coordinator 创建带 `deadline 10`、`timeout-policy :manual-reconciliation` 的普通 Intent，随后
提交合法 `:progress/timeout`。最终状态 valid 且 quiescent，但两侧 effect observable 不相等：

```clojure
{:valid true
 :quiescent true
 :equal false
 :actual-intent {:status :manual-reconciliation
                 :timeout {:now 10
                           :deadline 10
                           :reason :deadline-exceeded}}
 :expected-intent {:status :pending}
 :actual-manual #{[:timeout :intent]}
 :expected-manual #{}}
```

现有 timeout inventory 主要覆盖 Run；Run 不在 `kernel-effect-observable` 的 effect schema 中，因此该
测试不会暴露 Intent timeout 的缺失 fold。

#### 必须修复

1. 为 `:progress/timed-out` 的每个 effect-observable kind 实现独立 fold 语义；
2. 建立“所有 Kernel event → 是否改变 effect observable → 对应 oracle interpreter/test”的事件清单；
3. 对 Intent、Command、physical release、Outbox、Recovery 和 Generation release timeout 分别加入
   public Coordinator differential；
4. 每个合法成功/Manual/timeout corpus 必须先证明 Journal fold 等于 Kernel projection，再做 mutation；
5. 文档在全 event schema 覆盖前不得声明“完整重建 effect schema”。

### S4-5 — P1：`≃K` 对合法异构 EDN ID 仍非总定义

#### 根因

Journal effect fold 已在 [`equivalence.clj:16`](../src/ca/jhuo/cordure/equivalence.clj#L16) 引入
`edn-compare`、`ordered-map` 和 `ordered-set`，修复了第三次报告中的局部 comparator 问题。

但 [`kernel-observable`](../src/ca/jhuo/cordure/equivalence.clj#L363) 仍在 manual、effect key 和 candidate
投影中使用默认 `sorted-map`/`sorted-set`。Clojure 默认 comparator 不能为任意异构 EDN key 建立全序。

#### 可执行轨迹

构造一个合法状态，其中 acquisition Intent ID 是 vector，release Intent ID 是 content-hash string；
二者都被现有 admission 接受。随后仅比较状态与自身：

```clojure
{:intent-id-types ["class clojure.lang.PersistentVector"
                   "class java.lang.String"]
 :result {:error java.lang.ClassCastException
          :message
          "class clojure.lang.PersistentVector cannot be cast to class java.lang.String ..."}}
```

因此 `(k-equivalent? state state)` 会抛异常，连自反性都无法在合法输入域上表达。这直接反驳
[Refinement 论证](refinement-argument-v0.3.zh.md#L193) 和
[M1](implementation-status-v0.3.zh.md#L10) 的“对异构 EDN ID 总定义”声明。

#### 必须修复

1. `kernel-observable` 的所有有序 map/set 使用同一 canonical EDN comparator；
2. 审计 `manual`、`effects`、`candidate`、borrower 和任何间接调用的排序投影；
3. 加入数字、keyword、string、vector、map 等异构 ID 的自反、对称和传递性 corpus；
4. 对 `k-equivalent?`、`p-equivalent?`、Journal oracle 与 canonical-build 分别验证总定义，不能把一个
   helper 的修复外推到所有投影。

### S4-6 — P1：状态和证明文档超出当前证据

当前文档把本轮新增机制直接提升成了全称结论：

- [实施状态 M1/M2/M6](implementation-status-v0.3.zh.md#L10) 声明 oracle 对异构 ID 总定义、Receipt 仅由
  可信 Dispatcher ingress、所有 release/retry 严格下降；
- [Round-3 本地修复记录](implementation-status-v0.3.zh.md#L82) 声明 S3-1–S3-7 的反例已全部关闭；
- [证明义务 E1/E5/E6/E7](proof-obligations-v0.3.zh.md#L15) 和
  [L11/L12](proof-obligations-v0.3.zh.md#L39) 依赖的关键事实分别被 ingress、Catalog trust root、release
  ranking、timeout fold 和 comparator 反例推翻或条件化；
- [Refinement 论证第 5、7、9 节](refinement-argument-v0.3.zh.md#L115) 仍写成所有相关路径均已覆盖。

可以保留 148 tests、soak/chaos、consume-once、retry、Catalog exact recomputation 和 Broker tombstone
等真实证据，但必须把它们表述为对应机制/轨迹的证据，不能继续当作尚有确定性反例的全称命题证明。

## 4. S2-1–S2-6 重新判定

| 第二轮 Finding | 本轮判定 | 第四轮证据 |
|---|---|---|
| S2-1 物理 Lease / Receipt provenance | **条件化打开 / P0** | consume-once 已关闭；public `record-boundary-receipt!` 仍可为任意同 JVM caller 添加 trusted provenance。只有明确扩大并执行 TCB 时才可条件化关闭 |
| S2-2 release finite progress / Manual | **本地关闭** | 默认 production retry 可用；attempt/fuel 一致；耗尽保持 Manual；missing Adapter 可持久收敛 |
| S2-3 全局 ranking | **重新打开 / P1** | retry 与 draining release 下降；failed/retained/revoked 首次 release 绕过 guard，failed 反例 tuple 严格增加 |
| S2-4A desired sequence/CAS | **继续本地关闭** | 本轮未发现新的 sequence、previous-root 或 ABA 反例 |
| S2-4B independent effect oracle | **重新打开 / P1** | fold 漏掉 `:progress/timed-out`；`kernel-observable` 对合法异构 ID crash |
| S2-5 Build/Catalog trusted closure | **重新打开 / P1** | Catalog/Artifact 自洽闭包已实现；受信任 Catalog registry/signature/Receipt 仍缺失 |
| S2-6 Broker revision CAS | **本地关闭** | 独立 revision head/history 与 publish/delete/activation tombstone chain 关闭已知 ABA，restart 后仍拒绝旧 writer |

R9 的目标环境验收和未参与实现者 L5 仍然 pending，但它们不是当前唯一阻塞项。本地实现或合同必须
先处理上述确定性反例，R9 才有稳定的验收对象。

## 5. 证明义务和里程碑定级

| 项目 | 当前应采用的判定 | 原因 |
|---|---|---|
| E1 | **条件化，不能维持无条件 L4** | trusted ingress 的主体鉴权依赖未记录/未执行的同 JVM TCB 假设 |
| E5 | **L4 声明撤回** | Catalog exact preimage 不是 Catalog authorization；受信任解析根尚未闭合 |
| E6 | **L4 全称声明撤回或缩小** | failed/retained/revoked release 未执行 strict descent；需区分 external admission 与 internal progress |
| E7 | **L4 声明撤回** | timeout event fold 不完备，`≃K` 对合法 ID 非总定义 |
| E8 | **依赖 E1 的部分条件化** | 未认证 boundary caller 可制造与真实外部状态相反的 release terminal state |
| L11 | **重新打开/需缩小命题** | guard 没有覆盖所有文档宣称的 generation release transition |
| L12 | **重新打开** | canonical effect fold 与 Kernel projection 在合法 timeout/heterogeneous-ID corpus 上失败 |
| M1 | **降级为进行中** | independent oracle 架构已建立，但 schema completeness 与 totality 未成立 |
| M2 | **条件化** | consume-once 和 closure 有效；Receipt ingress 与 Catalog trust root 未闭合 |
| M4 | **维持局部完成** | 本轮没有推翻默认 retry、fuel exhaustion、Manual 收敛的已有局部证据 |
| M5 | **Broker 部分维持，Catalog 部分打开** | Broker tombstone 关闭已知 ABA；Catalog authority 仍无可信根 |
| M6 | **降级为进行中** | retry 局部下降已证；“所有 release/retry”全称命题不成立 |
| R9 | **Pending / EXT** | 目标环境 L3 与独立 L5 未执行，且不能替代本地 Gate |

“存在反例”不是较低等级的正面证明。修复前不能把对应命题记为 L1/L2 完成；L1/L2 在这里仅描述
反例或 bounded falsification 的证据类型。

## 6. 建议修复顺序

```text
S4-1 trusted Dispatcher capability / 明确且可执行的 TCB（P0，条件化）
  → S4-2 Catalog trust root（P1）
  → S4-3 release transition 分类与全局 ranking（P1）
  → S4-4 timeout event 的独立 oracle fold（P1）
  → S4-5 全部等价投影的 canonical EDN totality（P1）
  → 状态、证明义务与 refinement 文档重新定级
  → R9 目标环境与独立 L5
```

可信 ingress 与 Catalog authority 都属于“谁有权声明事实”的根问题，优先于对事实内容是否自洽的
检查。Progress 和 oracle 之后分别恢复 E6 与 E7 的一般性论证。

## 7. 统一退出门

修复完成至少应同时满足：

1. 非 Dispatcher caller 不能取得或调用 trusted Receipt capability；伪造 release Receipt 在 Journal
   append 前拒绝，Kernel、offset 和外部对象均不变；
2. 若采用同 JVM TCB，假设账本和部署证据必须明确哪些 namespace/object/caller 在 TCB、Coordinator
   引用如何受控，以及违反时如何拒绝；
3. trusted Dispatcher 的成功、失败、unknown、duplicate 与 crash/restart Receipt 路径仍正常收敛；
4. acquisition Receipt consume-once tombstone 和 Broker revision tombstone 的既有回归继续通过；
5. self-consistent 但未经授权的 Catalog/Program/Build closure 在执行前拒绝；可信 Catalog 的 immutable
   registry/signature/Receipt 跨 restart 可验证；
6. draining、failed、retained、revoked 的每个 release path 要么严格降低已定义 ranking，要么被明确
   分类为新的外部有限 admission，并有 admission 后 progress 证明；
7. `fold-effect-event` 覆盖所有会改变 effect observable 的 event，尤其所有
   `:progress/timed-out` kind；
8. timeout 的 Journal oracle 与 Kernel projection 对 Intent、Command、Lease、Outbox、Recovery、
   Generation release 都相等；
9. `k-equivalent? state state` 对合同允许的所有 canonical EDN ID 不抛异常且返回 true；
10. Journal、Kernel、真实外部 observation 三侧 mutation 继续分别被发现；
11. 每个回归走公开 API 或真实 production composition，不能只调用 helper；
12. 完整 CI、lint、diff check、soak 和 chaos 继续通过；
13. 修复后同步实施状态、证明义务、refinement argument 与假设账本，且不自行授予 L5。

建议至少新增以下确定性回归：

- `non-dispatcher-cannot-record-trusted-boundary-receipt`
- `trusted-receipt-capability-is-not-ambient-public-authority`
- `unregistered-self-consistent-catalog-is-rejected`
- `failed-generation-release-has-valid-progress-classification`
- `retained-and-revoked-release-have-valid-progress-classification`
- `journal-oracle-folds-intent-timeout`
- `journal-oracle-folds-release-and-outbox-timeout`
- `kernel-equivalence-is-total-over-heterogeneous-edn-ids`

## 8. 本次实际验证

| 检查 | 本轮独立结果 |
|---|---|
| 相关新增回归定向运行 | 6 tests、48 assertions；0 failures / 0 errors |
| `clojure -T:build ci` | 148 tests、1411 assertions；0 failures / 0 errors；JAR 构建成功 |
| 构建产物 | `target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar` |
| `clj-kondo --lint src test reference-paper-model/src` | 0 errors / 0 warnings |
| `git diff --check` | 通过 |
| `clojure -M -m ca.jhuo.cordure.validation soak 100` | valid、quiescent；最终 obligation/borrower/manual/pending Intent 均为 0；耗时约 42.89 秒 |
| soak report | `validation-report:sha256:cec3e00b856c0148cd1d92f18025d479f1a805f6a5b1510ba2569178f3ab0bc1` |
| `clojure -M -m ca.jhuo.cordure.validation chaos 100 20260817` | valid、quiescent；最终 live 资源归零到一个 active Generation；14 candidate failures、86 cutovers、17 rollbacks、28 logical timeouts、9 Coordinator restarts、7 worker crashes、5 provider failures；耗时约 78.04 秒 |
| chaos report | `validation-report:sha256:4356c3146f12688275495c502d3551ff4d3ab6ca950716b155cb3dc7299aba13` |
| trusted Receipt direct-call trace | 稳定复现；Receipt 被标为 trusted，外部对象仍存在，Kernel 为 released/valid |
| untrusted Catalog closure trace | 稳定复现；自洽新 Catalog/Program/Build 被接收，已加载 runtime Var 可执行并返回 42 |
| failed Generation release ranking | 稳定复现；accepted transition `[0 0 0 0 0] → [7 3 1 2 0]`，严格增加 |
| Intent timeout oracle | 稳定复现；State valid/quiescent，但 Journal expected 为 pending、Kernel actual 为 Manual |
| heterogeneous ID `≃K` | 稳定复现；`k-equivalent?` 自比较抛 `ClassCastException` |
| 多 Lease Manual retry | 通过；tuple `[8 0 1 0 0] → [6 5 1 0 0]`，严格下降，旧未尝试 Intent 正确 cancelled |

绿色结果是真实且有价值的回归证据。它们确认 consume-once、默认 retry、Manual exhaustion、Broker
tombstone 和当前随机生成器覆盖的路径没有退化；它们没有认证 trusted API 的调用主体，没有给 Catalog
建立授权根，也没有覆盖 failed release、Intent timeout fold 或 `kernel-observable` 的异构 key 排序，
因此不能覆盖上述确定性反例。

## 9. 最终判定

第三轮修复成功关闭了多项具体缺陷：acquisition Receipt 的永久消费、默认 retry/fuel、Manual retry
ranking、Catalog preimage 精确重算、Broker delete tombstone，以及 Journal oracle 的多条 physical/Manual
路径。这些改进应保留并继续回归。

但“可信”仍有两处只做到内容自洽、未做到主体授权；progress guard 的实现范围小于文档的全称命题；
effect oracle 又在合法 timeout 和异构 ID 上分别暴露完备性与总定义缺口。

正式结论为：

> **S2-2、S2-4A、S2-6 可本地关闭；S2-1 只有在明确扩大并执行同 JVM TCB 时才能条件化关闭；
> S2-3、S2-4B、S2-5 必须重新打开。当前不能宣称第三轮全部本地 Gate 已关闭、仅 R9 pending，
> 也不能宣称已达到论文同等效果或可作为论文内核的已验证替代。**

本文只新增复核报告，没有修改源代码、测试或既有状态/证明文档；当前工作树仍未提交。

## 10. 实施者后续修复记录（2026-08-17）

本节记录报告完成后的工作树变化，不修改第 1–9 节在其复核基线上的结论，也不构成独立 L5。

- S4-1：Coordinator 的 Receipt、dispatch-failure 与 maintenance ingress 已移出 namespace public API。
  Dispatcher factory 从 private issuer 取得按对象身份登记的 opaque capability；capability 不在 EDN、
  Dispatcher record 或 Journal 中暴露。A9 现明确列出同 JVM TCB namespace 以及 private Var/reflection
  限制；非 Dispatcher public caller 的伪造 Receipt 在 append 前拒绝，State、offset、外部对象不变。
- S4-2：新增 Journal-persisted immutable trusted Catalog registry。`trusted-coordinator`/production
  `:trusted-catalogs` 在业务 admission 前验证 Catalog content ID 和 exact runtime registry；Program/Build
  必须引用 registry 中的精确 Catalog preimage。self-consistent injected Catalog 与 public
  `catalog/trust` 均在 append 前拒绝，普通 restart 重放授权根。
- S4-3：采用报告允许的第二种语义。draining release 与 retry 是 internal continuation，继续严格降低
  全局 ranking；failed/retained/revoked 首次 release 是 external finite admission，可以增加有界 root，
  之后由 Kernel-owned deadline、attempt/fuel 和 ranking 收敛。四种源状态均有 production differential。
- S4-4：独立 `fold-effect-event` 已实现全部 `progress/timed-out` kind。Generation-release timeout
  同时把 physical child Intent/Lease 收敛为 Manual/orphaned；pending Outbox Manual timeout 的 borrower
  invariant 与“尚未开始外部 commit”语义一致。Intent、Command、Outbox、Recovery、physical release、
  Generation release 均经公开 Coordinator 轨迹验证 Journal fold = Kernel projection。
- S4-5：`kernel-observable` 的 manual、effect key、candidate 与 borrower 有序投影全部改用 canonical
  EDN comparator；number、keyword、string、vector、map ID corpus 覆盖自反、对称、传递和 Journal
  oracle totality。
- S4-6：实施状态、证明义务、refinement argument 与假设账本已同步。E6/L11 明确区分 external
  admission 和 internal progress，不再声称所有首次 release 都严格下降；A9/A13 分别记录 capability
  TCB 与 Catalog 授权根。

作为实施者本地判定，S2-2、S2-4A、S2-6 继续关闭；S2-1 在明示且需部署执行的同 JVM TCB 下条件化
关闭；S2-3、S2-4B、S2-5 的第四轮确定性反例 Gate 已关闭。R9 的目标环境验收与未参与实现者 L5
仍保持 pending，本文不自行授予 L5。

后续本地验证：定向回归 6 tests / 47 assertions；完整 CI 154 tests / 1458 assertions，均为
0 failures / 0 errors，JAR 构建成功；lint 0 errors / 0 warnings；diff check 通过。soak 100 与
chaos 100（seed `20260817`）均 valid、quiescent 且最终无 obligation/borrower/manual/pending Intent。
soak report 为
`validation-report:sha256:f9ee66e7ed97cfbddae8c24d35019dcf081f905a77a074497a703318fba47d84`，
chaos report 为
`validation-report:sha256:36504cf57d7c5b8fe6a69102a0c75cd78db233ec18f8119f4cc410dcac56e8de`。
