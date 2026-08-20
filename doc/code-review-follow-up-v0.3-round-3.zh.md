# Cordure v0.3 第三次修复后代码复核报告

状态：**未通过；S2-1、S2-2、S2-3、S2-4B、S2-5、S2-6 重新打开，S2-4A 本地关闭；R9 仍 pending，但已不是唯一阻塞项**

复核日期：2026-08-17

代码基线：`1a3d988` 加当前未提交工作树

适用合同：`:cordure/equivalence-v0.3`

相关材料：

- [架构设计 v0.2](code-as-data-architecture-v0.2.zh.md)
- [论文同等效果计划 v0.3](code-as-data-equivalent-effects-plan-v0.3.zh.md)
- [证明义务 v0.3](proof-obligations-v0.3.zh.md)
- [Refinement 论证 v0.3](refinement-argument-v0.3.zh.md)
- [实施状态 v0.3](implementation-status-v0.3.zh.md)
- [第一次修复后复核报告](code-review-follow-up-v0.3.zh.md)
- [第二次修复后复核报告](code-review-follow-up-v0.3-round-2.zh.md)
- [修复任务 v0.3](code-review-remediation-tasks-v0.3.zh.md)

> 本文复核第二次报告 S2-1–S2-6 的后续本地修复。第二次报告保留其原始反例作为历史基线；
> 当前实现状态以本文为准。本文没有修改被复核代码，也不授予独立 L5。

## 1. 总体结论

本轮不能接受“S2-1–S2-6 均已本地关闭，仅 R9 pending”的判定。

本次确认已经生效的改进包括：

- 普通 `:lease/acquire` 已不能直接携带物理权威字段；物理 Lease 的正常创建路径会检查
  Dispatcher 记录的 acquisition Receipt；
- 首次 Generation release 的 missing Adapter 路径已有 durable Manual 处理；
- desired pointer 已持久化 sequence 和 previous-root CAS，`A → B → A` 的顺序重访路径已关闭；
- Program、IR、Build 与 Catalog Runtime Artifact 的结构闭包检查明显增强；
- Broker Route 已引入独立 authority revision，并在 route/request borrower 中 pin revision；
- `journal-effect-observable` 已不再直接复制 Kernel observable；
- 用户报告的 144 tests、1366 assertions、JAR、lint、soak 和 chaos 结果均可独立复现。

但是，公开入口和真实 production gate 上仍能稳定构造一个 P0 和六项 P1 反例：

1. 普通调用者可伪造 terminal Receipt，使物理资源未释放时 Kernel 却宣告 Lease 和 Generation
   已释放；普通 effect 也可被伪造 Receipt 短路；
2. 同一可信 acquisition Receipt 在旧 Lease 释放后可再次铸造新的 ready physical Lease；
3. 默认配置下，真实 `start-runtime!` hard gate 会拒绝 Manual release retry；
4. 即使补齐 finite-exit 字段使 retry 被接受，全局 ranking 仍严格增加；
5. 独立 Journal oracle 对合法异构 EDN ID 会抛异常，并且不能重建合法 physical release 的完整
   observable；
6. 进程内 Build attestation 是普通公开函数，不证明 Artifact 来自受信任 Catalog/构建服务；
7. Broker Route 被删除时 revision 历史随之丢失，`nil → R1 → nil` 可接受陈旧 writer。

因此，当前仍只能发布为：

> 面向论文同等效果的实现原型；尚未成为已验证的替代内核。

## 2. 复核方法与证据边界

本轮按以下规则判定：

- 公开 `submit-command!`、真实 `supervisor/start-runtime!`、Dispatcher 和 Journal replay 都属于
  受支持系统边界；
- content ID 只能证明给定内容未变化，不能证明内容由可信主体产生，也不能证明 capability
  只消费一次；
- 生产 hard gate 必须接受所有文档宣称受支持的状态机转换，不能只在宽松测试 Coordinator 下成立；
- progress 论证必须覆盖每个会创建新 obligation 的转换，包括 Manual retry；
- CAS 的版本身份必须跨“当前对象不存在”的状态保留，否则删除会形成 ABA；
- 独立 oracle 必须同时满足总定义、独立性和对合同 observable 的完备重建；
- 一个可重复的合法输入反例足以推翻对应的全称安全、进展或等价声明；
- CI、soak 和 chaos 是其采样轨迹上的有效证据，但不会消除没有被生成器采样到的确定性反例。

本轮继续采用 MU/最小更新原则：只按证据实际覆盖面更新信心。工程反例置信度高，但本文不是
形式证明或独立 L5。仓库要求的 `$consult-expert` 在当前会话没有可调用的对应 skill/tool，故没有把
专家签署计入证据。

## 3. Findings

### S3-1 — P0：公开 `:receipt/record` 可伪造物理 release 成功

#### 根因

[`coordinator.clj:117`](../src/ca/jhuo/cordure/coordinator.clj#L117) 的公开入口只拒绝调用者设置
`:receipt/trusted-boundary?`，没有禁止普通调用者提交 `:receipt/record`。

[`kernel.clj:1578`](../src/ca/jhuo/cordure/kernel.clj#L1578) 会记录该 Receipt 是否来自 trusted
boundary，但 Receipt admission 本身不要求该标志为真。只要调用者能为已有 pending、dispatched 或
Manual Intent 构造内容 ID 自洽的 Receipt，它就会被接收。对于 `:lease/release` Intent，Kernel 还会
在同一 decision 中生成 `:lease/release-result`，进而把 Lease 和 Generation release workflow
推进为成功终态。

换言之，当前的 trusted bit 只保护“由 Receipt 创建 physical Lease”的入口，没有保护 Receipt 对
已有物理权威对象的终态效果。

#### 可执行轨迹

通过公开 command 创建一条正常的 physical release Intent，但不让 Dispatcher 执行 Adapter；随后
直接提交调用者构造的 `:receipt/record`：

```clojure
{:external-still-present true
 :generation-status :released
 :lease-state :released
 :lease-external-ref nil
 :receipt-trusted false
 :valid true
 :quiescent true}
```

真实 mock 外部对象仍存在，但 Kernel 已宣告资源和 Generation 释放，清除了 `external-ref`，并且
最终 State 仍 valid、quiescent。这不是只影响审计字段的差异，而是物理世界与 durable authority
发生了相反结论。

同一入口也能为普通 Intent 伪造成功 Receipt：

```clojure
{:returned-status :succeeded
 :intent-status :succeeded
 :trusted? false
 :external-operations nil
 :valid true}
```

Dispatcher 随后看到已有 terminal Receipt，不再执行真实 effect。

#### 违反的要求

- E1：公开 command 不能保持物理 authority 的可信状态；
- E8：Kernel terminal state 与 Adapter 外部状态不满足声明的收敛关系；
- A9：物理效果结果并非只来自可信 Adapter/Dispatcher boundary；
- S2-1 的“可信 Receipt 派生阻断伪造授权”退出门未满足。

#### 必须修复

1. 从公开 `submit-command!` command 集合移除 `:receipt/record`，Receipt 只能经明确的 trusted
   Dispatcher ingress 提交；
2. 不要把调用者可构造的 EDN boolean 当作 capability；trusted ingress 必须由 API/对象边界保证；
3. Kernel admission 对所有会终结物理 Intent、Lease、Generation、Recovery 或 Outbox 的 Receipt
   强制检查 trusted provenance；
4. 非 trusted Receipt 必须在 Journal append 前拒绝，且不得改变 Intent、Lease、Generation 或
   Adapter 状态；
5. 对普通 effect 和 release effect 各加入一次 public forged Receipt 回归。

### S3-2 — P1：acquisition Receipt 仅对 live Lease 去重，可在释放后重放

[`kernel.clj:1757`](../src/ca/jhuo/cordure/kernel.clj#L1757) 的 Receipt/external identity 去重只检查
当前不是 `:released` 或 `:revoked` 的 physical Lease。对应 invariant 也使用相同的 live-only
条件。因此，Receipt 的“已消费”事实依附于 Lease 当前状态，而不是一个 durable、单调的消费记录。

实际轨迹为：

```text
可信 acquisition Receipt R 创建 Lease A
→ 正常释放 Lease A
→ 用同一 Receipt R 和新 lease/id 再次提交 :lease/acquire-from-receipt
→ Kernel 创建 ready Lease B
```

实际结果：

```clojure
{:old-state :released
 :replay-reply {:lease/id :receipt-once-b
                :state :ready
                :receipt/id "receipt:sha256:..."}
 :new-state :ready
 :new-external-ref "mock:receipt-once"
 :same-receipt true
 :valid true}
```

同一成功 acquisition 证明由此铸造了两次物理 authority；第二次创建时，外部对象可能已经不存在。

#### 必须修复

1. 建立独立于 Lease live state 的 durable Receipt consumption tombstone；
2. 同一 acquisition Receipt 在任何历史时刻最多创建一个 Lease，release/revoke 不恢复其消费能力；
3. replay、checkpoint 和 compaction 都必须保留该 tombstone；
4. invariant 检查全部历史/消费索引，而不是只检查 live Leases；
5. 加入 release、restart、checkpoint/compaction 后重放同一 Receipt 的回归。

### S3-3 — P1：默认 Manual retry 被真实 production hard gate 拒绝

[`kernel.clj:1037`](../src/ca/jhuo/cordure/kernel.clj#L1037) 创建的 Generation release workflow
默认 `:attempt 1`、`:retry/max 1`。Manual retry 在
[`kernel.clj:1146`](../src/ca/jhuo/cordure/kernel.clj#L1146) 从调用者提供的 raw
`requested-intent` 构造新 Intent，没有为缺失字段派生默认 `:on-unknown`；evolve 又在
[`kernel.clj:2750`](../src/ca/jhuo/cordure/kernel.clj#L2750) 把 workflow attempt 增加到 2。

[`progress.clj:139`](../src/ca/jhuo/cordure/progress.clj#L139) 同时要求 pending Intent 具有 finite
exit，并要求 `attempt <= retry/max`。因此，默认首次失败后，文档声明支持的 `:retry` command 在真实
`start-runtime!` Coordinator 上无法 append：

```clojure
{:error/type :progress/missing-finite-exit
 :errors [{:progress/error :missing-finite-exit
           :kind :intent
           :id :retry-intent-2}
          {:progress/error :invalid-retry-state
           :kind :generation-release
           :id :retry-generation}]
 :workflow-before {:status :manual-reconciliation
                   :attempt 1
                   :retry/max 1}
 :unchanged true
 :progress-errors []}
```

状态不变证明 hard gate 的原子拒绝有效，但同时证明生产系统中的默认 retry 功能不可用。现有 retry
测试使用普通 Coordinator，没有覆盖 production hard gate。

#### 必须修复

1. 明确 `retry/max` 表示“总 attempt 上限”还是“初次 attempt 后的 retry 数”，并统一所有比较；
2. Kernel 从 workflow policy 派生 retry Intent 的 finite-exit 字段，不能依赖 Manual 调用者补齐；
3. 在尝试耗尽时保持 durable Manual 并给出明确错误，不创建新的 pending obligation；
4. 用真实 `supervisor/start-runtime!` 覆盖默认 retry、最后一次 retry 和 fuel exhausted；
5. restart 后的 attempt/fuel 必须与 restart 前相同。

### S3-4 — P1：被接受的 retry 使全局 ranking 严格增加

[`progress.clj:100`](../src/ca/jhuo/cordure/progress.clj#L100) 的
`assert-spawn-descent!` 只检查 `:generation/release`，不检查同样会重新生成 Intent、release
obligation 和 work/remaining 的 `:generation/release-resolve :retry`。

若把 retry budget 提高到 3，并在请求中显式提供 `:on-unknown :manual-reconciliation`，production
hard gate 会接受 retry，但真实全局 tuple 为：

```clojure
{:reply {:generation/id :rank-retry-generation
         :status :release-planned
         :retry-count 1}
 :before [0 0 1 0 0]
 :after [3 3 1 1 0]
 :compare 1
 :progress-errors []}
```

`after > before`，与 [Refinement 论证第 5 节](refinement-argument-v0.3.zh.md#5-e6--theorem-66-替换有限-progress)
中“retry：`W` 不变，`R` 降低”的论证相反。`progress-errors` 为空只说明 snapshot 字段合法，不证明
transition 的良基度量下降。

#### 必须修复

1. 为 retry 预留可消费的父势能，或重新定义并实现能覆盖 Manual→retry 的良基 measure；
2. 所有会 spawn/re-spawn obligation 的 production command 都执行 before/after 全局 descent 检查；
3. 不得只检查 `progress-errors` 或局部 `workflow-ranking`；
4. 增加一次、最后一次、多 Lease retry 和 restart 后 retry 的真实 transition differential；
5. 在反例关闭前撤回 E6、L11、M6 的 L4 argument 声明。

### S3-5 — P1：独立 Journal oracle 对合法轨迹既非总定义，也不完备

此 finding 不否定 desired pointer 修复。`A → B → A` 的 sequence/previous-root CAS 与 fresh-harness
重建路径本轮可维持本地关闭；问题位于 S2-4 的 effect oracle 半项。

#### A. 合法异构 EDN ID 导致 oracle 崩溃

[`equivalence.clj:84`](../src/ca/jhuo/cordure/equivalence.clj#L84) 用默认 comparator 构造
`sorted-map`。真实合法轨迹可以同时包含 vector acquisition Intent ID 和 string content-hash release
Intent ID；Clojure 默认比较器不能比较这两类 key，实际抛出：

```text
ClassCastException: clojure.lang.PersistentVector cannot be cast to java.lang.String
at ca.jhuo.cordure.equivalence/journal-effect-observable (equivalence.clj:84)
```

因此 canonical oracle 对合同允许的 EDN ID 域不是总函数。

#### B. physical release 的独立 fold 不等于 Kernel observable

即使把相关 ID 全部改为 string 以绕开 comparator，正常成功的 physical Lease release 仍得到：

```clojure
{:quiescent true
 :p-equivalent false
 :actual {:state :released
          :external-ref nil
          :release/attempt 1
          :release-intent/id "intent:sha256:..."
          :release-receipt/id "receipt:sha256:..."}
 :expected {:state :released
            :external-ref "mock:oracle-acquire"}}
```

[`equivalence.clj:16`](../src/ca/jhuo/cordure/equivalence.clj#L16) 的独立 fold 只处理少数 event；对
`:lease/release-result` 只改变 `:state`，没有重建 `external-ref` 清除、release attempt、Intent/Receipt
关联、owner 变化以及完整 Manual 类别。与此同时，`kernel-effect-observable` 投影完整 record。

所以当前 oracle 虽然结构上独立，却没有实现同一 observable 语义：它会对正确轨迹产生 false
negative，也可能忽略未 fold 字段上的错误。

#### 必须修复

1. 为任意 canonical EDN ID 使用明确的全序 comparator，或不要为 equality 强制构造 sorted map；
2. 从事件规范逐 event 实现完整、独立的 observable fold；
3. 独立 fold 与 Kernel projection 必须共享合同 schema，但不能共享被测状态或 evolve 实现；
4. 先证明所有合法成功轨迹相等，再固定 oracle 对 Kernel/Journal/外部状态做 mutation；
5. 加入 heterogeneous IDs、physical acquire/release、Manual retry/confirm/abandon、owner 清理和
   restart/compaction corpus；
6. S2-4 应拆分标记为 desired ordering 已关闭、effect oracle 未关闭。

### S3-6 — P1：Build attestation 是可调用标记，不是可信构建 capability

[`catalog_runtime.clj:8`](../src/ca/jhuo/cordure/catalog_runtime.clj#L8) 使用进程内 private atom 保存
Build ID，但 [`attest-trusted-build!`](../src/ca/jhuo/cordure/catalog_runtime.clj#L12) 本身是普通公开
函数。它只调用 `assert-build-runtime!` 检查 Runtime Artifact 与 Build 的自洽关系，然后把 Build ID
放入 atom。

[`kernel.clj:620`](../src/ca/jhuo/cordure/kernel.clj#L620) 已增强 Program/IR/Build 闭包检查，但 Kernel
没有保存可用来重建 Catalog Runtime Artifact 的完整受信任 Catalog，也没有构建服务 Receipt、签名、
allowlist 或不可伪造 capability。因此，“同一个 Catalog ID”仍不能证明 Artifact 的 symbol registry
确实来自那个 Catalog。

可构造一个与 Program 使用相同 `:catalog/id`、但增加以下映射的 Runtime Artifact：

```clojure
injected/run -> ca.jhuo.cordure-test/catalog-runtime-increment
```

重算 Artifact/Build content IDs，并直接调用 `attest-trusted-build!` 后，Program/Build admission 的结果为：

```clojure
{:accepted true
 :injected-symbols (injected/run)
 :catalog-id true
 :valid true}
```

post-admission verifier 已不再加载 namespace，这是有效改进；但它仍会解析已加载 namespace 中由伪造
Artifact 选择的 Var。进程内 atom 证明“某函数曾被调用”，不证明调用者或输入属于可信构建链。

若项目明确把所有能调用该内部 namespace 的同 JVM 代码都纳入 TCB，本 finding 可以降级；但当前
assumption ledger 没有这一假设，也没有 namespace/API enforcement 支撑它。

#### 必须修复

1. 持久化/注册受信任 Catalog preimage，并从它重算允许的 Runtime Artifact；或消费由隔离构建服务
   签发、可验证且绑定完整 closure root 的 Receipt；
2. attestation API 不得向普通宿主调用者暴露，且不能只以 Build content ID 作为授权键；
3. verifier 必须证明 Program、IR、Build、Catalog preimage、Runtime Artifact 和 function registry
   来自同一可信闭包；
4. 未使用的额外 runtime symbol 也必须拒绝，不能因不在 IR 主路径上而绕过；
5. 加入 same-catalog-id forged artifact、extra symbol、已加载危险 Var 和 restart 后 attestation 回归。

### S3-7 — P1：Broker revision 随 route 删除，形成 tombstone ABA

[`kernel.clj:2042`](../src/ca/jhuo/cordure/kernel.clj#L2042) 只从当前 route 读取
`previous-revision-id`。当 ready Generation 预发布 route 后，
[`kernel.clj:2562`](../src/ca/jhuo/cordure/kernel.clj#L2562) 的 activation 为更新 Fence 会删除属于该
Generation 的旧 route，并释放 route borrower；最后一个 revision 也随 route record 一起消失。

因此可以执行：

```text
writer S 读取 broker 当前 expected revision = nil
→ ready Generation 第一次发布 route，revision = R1
→ Generation activation 删除旧 fence route，当前 revision 又变成 nil
→ writer S 使用陈旧 expected nil 发布新内容
→ CAS 接受，并把省略的 derived fence 绑定到当前 fence
```

实际输出：

```clojure
{:first-revision "broker-route-revision:sha256:..."
 :route-after-activate nil
 :stale-accepted "broker-route-revision:sha256:..."
 :final-weight 999
 :valid true}
```

这不是 content Root 冲突，而是 authority revision 的 `nil → R1 → nil` ABA。现有测试覆盖
Gen1 active 到 Gen2 active 且 route 一直存在的路径，没有覆盖 ready route 在 activation 时被删除的
分支。

#### 必须修复

1. 为每个 broker 保存独立于 route presence 的单调 revision head/tombstone；
2. publish 和 delete/activation 都必须推进同一 revision chain；
3. route 删除后新的 writer 必须以 tombstone revision 为 expected 值，旧 `nil` 必须冲突；
4. checkpoint、compaction 和 replay 必须保留 revision head；
5. 加入 ready publish → activate/delete → stale nil writer、explicit delete 和 republish 回归。

### S3-8 — P1：状态与证明文档超出当前证据

当前 [实施状态](implementation-status-v0.3.zh.md) 第 10–15 行把 M1、M2、M4、M5、M6 标为本地
完成或 L4 argument，第 49–68 行又明确声明 S2-1–S2-6 已关闭。上述反例使这些声明不能维持。

[证明义务](proof-obligations-v0.3.zh.md) 中 E1、E5、E6、E7 及 L11、L12 的 L4 argument 依赖的
关键事实分别被 Receipt、Build、retry/ranking、oracle 和 Broker ABA 反例推翻。
[Refinement 论证](refinement-argument-v0.3.zh.md) 第 115–143 行的 progress argument、第 184–191 行的
oracle argument，以及第 205–208 行的 L4 结论，也必须在修复后重新建立。

文档可以保留绿色验证和已实现机制，但应把相应 Gate 标为“存在反例/重新打开”，避免把测试数量或
机制存在误写为命题已经成立。

## 4. S2-1–S2-6 重新判定

| 第二轮 Finding | 本轮判定 | 第三轮证据 |
|---|---|---|
| S2-1 物理 Lease / Receipt provenance | **重新打开 / P0 + P1** | public forged Receipt 可伪造终态；acquisition Receipt 可在 release 后重放 |
| S2-2 release finite progress / Manual | **重新打开 / P1** | 默认 Manual retry 被 production hard gate 原子拒绝 |
| S2-3 全局 ranking | **重新打开 / P1** | 被接受的 retry 使 tuple `[0 0 1 0 0] → [3 3 1 1 0]` |
| S2-4 desired + independent oracle | **部分关闭** | desired sequence/CAS 关闭；oracle 对合法 ID crash 且不能重建 physical release |
| S2-5 Build/Catalog trusted closure | **重新打开 / P1** | 公开 attestation 可把同 Catalog ID 的伪造 Runtime Artifact 加入 trusted atom |
| S2-6 Broker revision CAS | **重新打开 / P1** | route 删除丢失 revision head，陈旧 `expected nil` 被接受 |

R9 的目标环境验收和独立 L5 仍然 pending，但它们已不是当前唯一阻塞项。本地实现必须先关闭上述
确定性反例，之后 R9 才有稳定的验收对象。

## 5. 证明义务和里程碑定级

| 项目 | 当前应采用的判定 | 原因 |
|---|---|---|
| E1 | **未满足，存在公开可执行反例** | untrusted Receipt 可制造错误物理终态 |
| E5 | **L4 声明撤回** | Build trust chain 与 Broker revision 历史均未闭合 |
| E6 | **L4 声明撤回** | 默认 retry 不可用；可用 retry 又增加 ranking |
| E7 | **L4 声明撤回** | canonical Journal oracle 对合法轨迹不总定义且不等价 |
| E8 | **本地关闭声明撤回** | 外部资源存在时 Kernel 可被伪造为 released/quiescent |
| L11 | **重新打开** | progress measure 没有覆盖 retry transition |
| L12 | **重新打开** | independent effect observable 尚未成为可执行 canonical form oracle |
| M1/M2/M4/M5/M6 | **降级为进行中** | 分别受 oracle、Receipt、retry、Broker/Build、ranking 反例阻塞 |
| R9 | **Pending / EXT** | 独立 L5 与目标环境验收未执行，且不能替代本地 Gate |

“存在反例”不是较低等级的正面证明。修复前不应把对应义务写为 L1/L2 已完成；L1/L2 在这里只描述
反例或 bounded falsification 证据的类型。

## 6. 建议修复顺序

```text
S3-1 trusted Receipt ingress（P0）
  → S3-2 acquisition Receipt durable consume-once
  → S3-3 production Manual retry semantics
  → S3-4 retry 的全局良基 ranking
  → S3-6 Build/Catalog 可信构建闭包
  → S3-7 Broker revision tombstone
  → S3-5 oracle 总定义与完整独立 fold
  → 状态/证明文档重新定级
  → R9 目标环境与独立 L5
```

优先级首先按是否能制造错误的物理终态，其次按生产恢复可用性，再按证明 soundness 和
linearizability。Build trust 若处于可运行不受信任同 JVM 代码的部署模型，应与 S3-1 同级处理。

## 7. 统一退出门

修复完成至少应同时满足：

1. public forged ordinary/release Receipt 在 append 前拒绝，外部对象和全部 Kernel authority 不变；
2. trusted Dispatcher Receipt 的成功、失败、unknown 和 duplicate 路径仍可正常收敛；
3. acquisition Receipt 在 release/revoke、restart、checkpoint 和 compaction 后仍不可二次消费；
4. 默认 Manual retry 通过真实 `start-runtime!` hard gate，fuel exhausted 明确保留 Manual；
5. 每个 retry/re-spawn transition 的真实全局 ranking 严格下降；
6. oracle 对 canonical EDN 全部合法 ID 总定义，并与成功 physical release 的 Kernel observable 相等；
7. oracle mutation 固定 expected 后分别改变 Journal、Kernel 和真实外部 observation，均能发现差异；
8. 未经受信任 Catalog/构建服务授权的 Artifact 不能获得 attestation，即使 content IDs 全部自洽；
9. broker route 缺席时仍保留 revision tombstone，任何历史旧 revision（包括旧 `nil`）都冲突；
10. 每个回归走公开 command 或真实 production composition，不能只调用 helper；
11. 完整 CI、lint、diff check、soak 和 chaos 继续通过；
12. 修复后同步回退或重建 implementation status、proof obligations 与 refinement argument。

建议至少新增以下确定性回归：

- `public-receipt-cannot-terminalize-ordinary-intent`
- `public-receipt-cannot-fake-physical-release`
- `acquisition-receipt-is-consumed-after-lease-release`
- `acquisition-receipt-consumption-survives-restart-and-compaction`
- `production-default-manual-release-retry-is-admitted`
- `generation-release-retry-strictly-decreases-global-ranking`
- `journal-effect-observable-supports-heterogeneous-edn-ids`
- `journal-oracle-matches-successful-physical-release`
- `caller-cannot-attest-forged-catalog-runtime-artifact`
- `broker-route-deletion-preserves-revision-tombstone`

## 8. 本次实际验证

| 检查 | 本轮独立结果 |
|---|---|
| `clojure -T:build ci` | 144 tests、1366 assertions；0 failures / 0 errors；JAR 构建成功 |
| 构建产物 | `target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar` |
| `clj-kondo --lint src test reference-paper-model/src` | 0 errors / 0 warnings |
| `git diff --check` | 通过 |
| `clojure -M -m ca.jhuo.cordure.validation soak 100` | valid、quiescent；无遗留 obligation/borrower/manual/pending Intent |
| soak report | `validation-report:sha256:82b345f967ed6b29e598fdced54c1becb420a5c10709fab2bc24c3359fb4638d` |
| `clojure -M -m ca.jhuo.cordure.validation chaos 100 20260817` | valid、quiescent；14 candidate failures、86 cutovers、17 rollbacks、28 logical timeouts、9 coordinator restarts、7 worker crashes、5 provider failures |
| chaos report | `validation-report:sha256:4356c3146f12688275495c502d3551ff4d3ab6ca950716b155cb3dc7299aba13` |
| public forged physical release Receipt | 稳定复现；外部对象仍存在，Kernel 为 released/valid/quiescent |
| acquisition Receipt replay | 稳定复现；释放后同一 Receipt 创建第二个 ready physical Lease |
| production default Manual retry | 稳定复现；hard gate 报 finite-exit 与 retry-state 错误，状态不变 |
| production retry ranking | 稳定复现；command 被接受但全局 tuple 严格增加 |
| independent Journal oracle | 稳定复现异构 ID crash；统一 ID 后正确 physical release 仍不等价 |
| forged Build attestation | 稳定复现；注入 Runtime symbol 的 Build 被接收且 State valid |
| Broker deletion ABA | 稳定复现；route 删除后陈旧 `expected nil` writer 被接受 |

绿色结果是真实且有价值的回归证据。它们说明已有测试和随机生成器覆盖的轨迹没有失败；它们没有
生成 public forged Receipt、已释放 Receipt replay、production Manual retry、异构 ID oracle 或
ready-route deletion ABA，因此不能用来覆盖上述反例。

## 9. 最终判定

本轮实现关闭了第二次报告中的多条直接路径，特别是 physical Lease 的正常 Receipt 派生、desired
顺序持久化、Build 结构闭包和 route revision pinning。然而，可信边界、一次性消费、retry progress、
oracle 完备性、构建授权和 revision tombstone 仍有可执行缺口。

正式结论为：

> **S2-4A 可本地关闭；S2-1、S2-2、S2-3、S2-4B、S2-5、S2-6 必须重新打开。当前不能宣称
> S2-1–S2-6 全部关闭、仅 R9 pending，也不能宣称已达到论文同等效果或可作为论文内核的已验证替代。**

## 10. 实施者后续修复记录（2026-08-17）

本节记录报告完成后的工作树变化，不修改第 1–9 节在其复核基线上的结论，也不构成独立 L5。
S3-1–S3-7 的确定性反例现已转为实现约束和公开/production 回归：

- S3-1：公开 command 集合移除 `receipt/record`；Kernel 对全部 Receipt 强制 trusted Dispatcher
  ingress。普通 Intent 与 physical release forged Receipt 均在 append 前拒绝，State、offset 和
  外部对象不变。
- S3-2：新增 `consumed-acquisition-receipts` durable tombstone。消费事实不依附 Lease live state，
  release、restart、checkpoint/compaction 后重放同一 Receipt 均拒绝。
- S3-3：`:retry/max` 统一为包含初次 attempt 的总上限，默认 2；Kernel 派生 retry Intent 的
  deadline/timeout/on-unknown/attempt/fuel。耗尽时保留 Manual 且不 append。
- S3-4：drain 预留初次 release 和全部可信 retry round 的 child potential；Manual 状态的
  retry reserve 纳入全局 tuple，所有 `generation/release` 和 `release-resolve :retry` 在 append 前
  比较真实 before/after，production 默认及多 Lease retry 严格下降。
- S3-5：independent Journal fold 改用 canonical EDN 全序，按 event schema 重建完整 effect
  observable。异构 ID、physical acquire/release、retry/confirm/abandon、owner cleanup、restart/
  compaction corpus 相等；Journal、Kernel、真实外部 observation mutation 均可检出。
- S3-6：Build 持久化完整 Catalog preimage，Runtime Artifact 必须由其精确重算；公开
  `attest-trusted-build!` 和进程内 trusted atom 已删除，同 Catalog ID 的额外/伪造 symbol 在 append
  前拒绝，host verifier 仍不加载 namespace。
- S3-7：Broker 新增独立 `broker-revision-heads/history`。publish、explicit delete 和 ready-route
  activation delete 都写入同一 predecessor chain；route 缺席仍保留 tombstone，旧 `nil` 和任意旧
  revision writer 均冲突，restart 后可用最新 tombstone 重发。

新增/加强的确定性回归包括：

- `public-receipt-cannot-terminalize-ordinary-or-physical-release-intent`
- `acquisition-receipt-consumption-survives-release-restart-and-compaction`
- `production-default-manual-release-retry-is-admitted-and-decreases-ranking`
- `build-admission-recomputes-runtime-artifact-from-catalog-preimage`
- `broker-route-deletion-preserves-revision-tombstone`
- physical/Manual Journal oracle equality与三侧 mutation corpus

后续本地验证：`clojure -T:build ci` 为 148 tests、1411 assertions，0 failures / 0 errors且 JAR
构建成功；lint 0/0；diff check 通过；
soak 100 与 chaos 100（seed `20260817`）均 valid、quiescent 且无遗留 obligation/borrower/manual/
pending Intent。soak report 为
`validation-report:sha256:cec3e00b856c0148cd1d92f18025d479f1a805f6a5b1510ba2569178f3ab0bc1`，
chaos report 为
`validation-report:sha256:4356c3146f12688275495c502d3551ff4d3ab6ca950716b155cb3dc7299aba13`。

因此，作为实施者本地判定，S2-4A 维持关闭，S2-1、S2-2、S2-3、S2-4B、S2-5、S2-6 的第三轮
反例 Gate 已重新关闭。R9 的目标环境 L3 和未参与实现者 L5 仍 pending；下一次独立复核可重新打开
任何未被本节证据覆盖的命题。
