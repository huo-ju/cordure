# Cordure v0.3 第五次修复后代码复核报告

状态：**未通过；S2-2、S2-4A、S2-6 继续本地关闭；S2-1、S2-3、S2-4B 重新打开；S2-5 仅在部署权威边界被实际执行时条件化关闭；R9 与独立 L5 仍 pending，且已不是唯一阻塞项**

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
- [第四次修复后复核报告](code-review-follow-up-v0.3-round-4.zh.md)
- [修复任务 v0.3](code-review-remediation-tasks-v0.3.zh.md)

> 本文复核第四次报告 S4-1–S4-6 的后续本地修复。第四次报告及其“Round-4 follow-up
> 本地修复”记录保留为历史基线；当前独立复核判定以本文为准。本文没有修改被复核代码，
> 也不授予独立 L5。

## 1. 总体结论

第四轮确定性反例中有多项已经得到实质性修复：

- public Coordinator command ingress 已拒绝 `:receipt/record`，Receipt provenance 不再由普通 EDN
  标记直接声明；
- acquisition Receipt consume-once tombstone、release retry/Manual 收敛、Broker revision CAS、desired
  state CAS/ABA 防护等既有机制未发现回归；
- `progress/timed-out` 的既知分支已加入 Journal fold，异构 EDN ID 也统一使用 canonical comparator；
- Program/Build admission 现在确实要求 Journal 中存在不可变 Catalog preimage，并精确重算 Runtime
  Artifact；
- 定向回归、完整 CI、JAR、lint、soak 与 chaos 均可独立复现为绿色。

但是，本轮沿公开生产调用链继续审计后，仍得到四条决定性反例和一项 capability 生命周期缺陷：

1. `dispatcher/dispatcher` 是公开的 capability factory，并由顶层 facade 再次导出。任何应用调用者都能
   为任意 Adapter 创建被 Coordinator 认可的 Dispatcher，进而把伪造的物理 release 成功结果写成
   trusted Receipt；外部资源仍存在时，Kernel 仍会把 Lease 与 Generation 终结为 released；
2. independent Journal fold 在 `:generation/failed`、`:generation/revoked`、release finalized/blocked 等
   Generation authority terminalization 事件上仍不完整。合法、valid、quiescent 的公开轨迹会出现
   Kernel Intent 已 cancelled、oracle Intent 仍 pending；
3. `failed`/`retained`/`revoked` release 的“external finite admission”分类只由 Generation 状态推断，
   与真实生产调用来源不一致。`abort-candidate!` 内部先 fail Generation，再调用 release，却被误标为
   新的 external admission；物理清理路径同时没有传 Dispatcher，最终进入 `recovery-failed`；
4. trusted Catalog 的数据闭包已建立，但 `trusted-coordinator` 是公开、ambient 的 trust-minting root；
   同一应用调用者可以自行提供 Catalog、授权它，再注册并执行对应 Program/Build。重启配置还只会
   增量添加授权，不能撤回 Journal 中已有但本次配置已省略的 Catalog；
5. Coordinator 与 Dispatcher 两侧的强引用 `IdentityHashMap` 没有 close/revoke/epoch/weak-reference
   机制。每次创建 Dispatcher 都永久增长 authority registry，旧 Dispatcher 也永久保有 authority。

因此，当前不能接受“第四轮反例 Gate 已全部关闭、仅 R9/L5 pending”的判定。更准确的发布结论仍是：

> 面向论文同等效果的实现原型；尚未成为已验证的替代内核。

## 2. 复核方法与证据边界

本轮按以下边界判定：

- `ca.jhuo.cordure` facade 导出的函数、公开 namespace 的 `defn`、真实 Supervisor/Lifecycle/Dispatcher
  调用链，都属于受支持系统边界；
- private token 本身不可见，不等于 token 的 factory 不可被不可信调用者使用；authority 判断必须同时
  检查“谁能铸造”和“铸造后绑定了什么对象”；
- A9 禁止应用通过 private Var introspection/reflection 越权，但本轮 Dispatcher 反例只调用公开 factory
  和公开 `dispatch-intent!`，不依赖反射或 private Var；
- content ID 证明数据自洽，不证明提交者有权把该数据加入信任根；
- progress transition 的 internal/external 来源不能只由 transition 前的状态推断。同一状态下的 command
  可能来自已 admission workflow 的内部 continuation，也可能来自新的外部请求；
- independent oracle 必须独立解释每个会改变合同 observable 的合法 event，而不只覆盖上次报告点名的
  timeout event；
- CI、soak 与 chaos 是覆盖到的轨迹上的有效证据，但不能消除生成器没有触达的确定性公开 API 反例。

本轮继续采用 MU/最小更新原则：S2-2、S2-4A、S2-6 的既有证据没有被当前反例击中，因此继续保留；
只重新打开直接被新反例推翻的全称声明。工程结论置信度约为 0.98（doxa），但本文不是形式证明或
独立 L5。仓库指令要求在满足触发条件时调用 `$consult-expert`，但当前会话没有可调用的对应
skill/tool，因此没有把专家意见或签署计入证据。

## 3. Findings

### S5-1 — P0：公开 Dispatcher factory 是 ambient trusted capability mint

#### 根因

[`coordinator.clj:14`](../src/ca/jhuo/cordure/coordinator.clj#L14) 用 private
`IdentityHashMap` 保存 capability 到 Coordinator 的身份映射，
[`issue-dispatcher-capability!`](../src/ca/jhuo/cordure/coordinator.clj#L21) 与
[`record-boundary-receipt!`](../src/ca/jhuo/cordure/coordinator.clj#L198) 也都改为 private。这比第四轮的
公开 trusted ingress 明显更好。

问题在 capability 的铸造边界：

- [`dispatcher.clj:14`](../src/ca/jhuo/cordure/dispatcher.clj#L14) 在 namespace 初始化时解析 private
  issuer 和 Receipt ingress；
- [`dispatcher.clj:30`](../src/ca/jhuo/cordure/dispatcher.clj#L30) 的公开 `dispatcher` factory 对任意
  Coordinator、任意 adapters/policies 调用 issuer，并登记一个有效 capability；
- [`cordure.clj:63`](../src/ca/jhuo/cordure.clj#L63) 又把该 factory 作为公共入口导出；
- [`dispatch-intent!`](../src/ca/jhuo/cordure/dispatcher.clj#L187) 是公开的；对 physical release，它会在
  [`dispatcher.clj:212`](../src/ca/jhuo/cordure/dispatcher.clj#L212) 调用调用者提供的 Adapter，再用刚铸造
  的 capability 把结果记录为 trusted Receipt。

所以当前 authority 实际表达的是：

> 任何调用公开 `dispatcher` factory 的同 JVM 代码，都可以把自己提供的 Adapter 变成 trusted
> boundary。

这不是“应用读 private Var”的攻击，也不需要反射；因此 A9 对 private Var introspection/reflection 的
限制不能排除它。

#### 可执行轨迹

从一个经 trusted acquisition Receipt 创建的真实 physical Lease 开始，应用只调用公开 factory，传入
恶意 `BoundaryAdapter`：其 `recover!` 返回成功，但故意不删除外部 atom 中的资源。随后调用公开
`dispatch-intent!` 完成 Generation release，得到：

```clojure
{:factory-public? true
 :receipt-status :succeeded
 :trusted-receipt? true
 :external-still-present true
 :lease-state :released
 :lease-external-ref nil
 :generation-status :released
 :valid true}
```

Kernel State 仍通过 invariant，但 `≃A` 已被破坏：真实外部资源存在，而系统权威状态宣告回收完成。
现有回归主要检查 public Coordinator ingress 不存在、capability 不在 Dispatcher record 字段中；它甚至
会创建公开 Dispatcher，却没有把恶意 Adapter 接入完整 physical release 路径。这不足以证明 factory
的调用者有权获得 capability。

#### 影响

- S2-1 重新打开，优先级 P0；
- E1、E8 与 A9 的无条件结论重新打开；
- M2“Dispatcher 身份 capability 已闭合”的声明必须降级；
- 只把 token 藏在 private map 中不能替代对 Dispatcher composition root 的控制。

#### 必须修复

1. 普通应用 API 不得直接铸造 trusted Dispatcher。由 Supervisor/部署 composition root 持有不可转移
   bootstrap authority，或将 effect executor 放入受隔离进程；
2. Adapter registry 必须在受信任启动阶段固定，应用在启动后不能把任意 Adapter 注入 trusted boundary；
3. 如果保留公开对象构造函数，它只能构造无 trusted Receipt 权限的测试/非生产 Dispatcher；生产
   capability 必须由不同、受控入口授予；
4. 加入真实恶意 factory 回归，至少覆盖：Adapter 谎报成功、外部对象不变、Journal offset/Kernel State
   不得宣告 released；
5. 不能用“capability 不在 record 字段中”作为 exit gate；Gate 必须证明不可信调用者无法得到可用
   capability。

### S5-2 — P1：independent Journal effect oracle 仍缺 Generation authority terminalization

#### 根因

[`fold-effect-event`](../src/ca/jhuo/cordure/equivalence.clj#L30) 已加入 timeout 分支和 canonical EDN
comparator，这是有效修复。但它在
[`equivalence.clj:44`](../src/ca/jhuo/cordure/equivalence.clj#L44) 处理 `:generation/failed` 时只更新
Generation status/failure；`:generation/revoked`、`:generation/release-finalized` 和
`:generation/release-blocked` 也没有完整解释所有 authority side effects。

真实 Kernel 的行为更强：

- [`terminalize-generation-authority`](../src/ca/jhuo/cordure/kernel.clj#L333) 会撤销该 Generation 的
  active Grants；
- 同一函数会把 pending Intent 取消并释放其 borrower，把 dispatched Intent 转为
  `:manual-reconciliation`；
- [`kernel.clj:2703`](../src/ca/jhuo/cordure/kernel.clj#L2703) 的 `:generation/failed`、
  [`kernel.clj:2844`](../src/ca/jhuo/cordure/kernel.clj#L2844) 的 release finalized、
  [`kernel.clj:2876`](../src/ca/jhuo/cordure/kernel.clj#L2876) 的 release blocked，以及 Generation revoke
  都会应用这类 terminalization。

oracle 只重建 Generation 自身，漏掉了合同 observable 中的 Intent/Manual/authority 后果。

#### 可执行轨迹

合法公开轨迹如下：stage 一个 ready Candidate，登记属于它的 Grant，创建一个普通 pending Candidate
Intent，然后提交 `:generation/fail`。轨迹最终 valid、quiescent，但两侧不同：

```clojure
{:valid true
 :quiescent true
 :actual-intent-status :cancelled
 :expected-intent-status :pending
 :equal false}
```

以 physical release finalize 终结 Generation 的另一条轨迹也得到相同差异：Kernel 为 cancelled，
independent fold 仍为 pending。

#### 影响

- S2-4B 重新打开，优先级 P1；
- E7、L12 与 M1 中“event schema 完整”的全称声明不成立；
- timeout-specific Gate 与异构 comparator Gate 仍可保持关闭，但不能外推到完整 effect schema。

#### 必须修复

1. 建立一份显式 effect-event schema inventory，逐个列出会改变 effect observable 的 event 及字段；
2. independent fold 必须自行实现 Generation authority terminalization，不能调用 Kernel helper 或读取
   Kernel State；
3. 至少覆盖 fail、revoke、release finalized、release blocked，以及这些事件对 Grant、pending Intent、
   dispatched Intent、borrower 和 Manual projection 的影响；
4. 对每个 terminal event 加入两类无关子对象：pending Intent 与 dispatched Intent，验证 oracle 与 Kernel
   projection 相等；
5. mutation Gate 应分别删除 Grant revoke、pending cancel、dispatched Manual、borrower release 中任一
   side effect，并确认三侧比较能检测差异。

### S5-3 — P1：external admission 分类与真实内部调用来源矛盾，Candidate abort 物理清理缺 Dispatcher

#### 根因

[`generation-release-classification`](../src/ca/jhuo/cordure/progress.clj#L136) 只查看 release 前的
Generation status：`:draining` 被视为 internal continuation，`:failed`、`:retained`、`:revoked` 一律
被视为 external finite admission。

但真实生产调用链中，`:failed` release 不一定来自新外部 admission：

- [`abort-candidate!`](../src/ca/jhuo/cordure/lifecycle.clj#L414) 是已经 admission 的 transition abort/recovery
  workflow；
- 它在 [`lifecycle.clj:480`](../src/ca/jhuo/cordure/lifecycle.clj#L480) 内部提交
  `:generation/fail`；
- 随后在 [`lifecycle.clj:484`](../src/ca/jhuo/cordure/lifecycle.clj#L484) 内部调用
  `release-generation!`，却因为 Generation 此时为 failed 而被分类为新的 external admission；
- 该调用使用没有 Dispatcher 的三参数 overload，而
  [`release-generation!`](../src/ca/jhuo/cordure/lifecycle.clj#L228) 对 physical obligation 在
  [`lifecycle.clj:278`](../src/ca/jhuo/cordure/lifecycle.clj#L278) 明确要求 Dispatcher，最终抛出
  `:generation/release-dispatcher-required`。

也就是说，来源语义被状态机表象覆盖了：内部 continuation 先把状态改成 failed，下一步便被误认成
外部 root admission。当前 `assert-spawn-descent!` 也因此不验证该内部 spawn 的 strict descent。

#### 真实 production hard-gate 轨迹

在实际 `lifecycle/abort-candidate!` 调用中记录 release differential：

```clojure
{:called-from lifecycle/abort-candidate!
 :release-trace
 {:source-status :failed
  :classification :external-finite-admission
  :before [1 1 0 0 0]
  :after [8 4 1 2 0]
  :compare 1
  :reply {:generation/id :abort-internal-generation
          :status :release-planned
          :release/obligations 1}}
 :outer-error :generation/release-dispatcher-required
 :transition-status :recovery-failed
 :valid true}
```

现有 failed/retained/revoked differential 测试直接向 Kernel/Coordinator 提交 command，然后断言允许
ranking 增加；它证明“某条被测试标记为 external 的命令可被接收”，没有证明生产调用来源确实是
external，也没有覆盖 `abort-candidate!` 的完整组合。

#### 影响

- S2-3 重新打开，优先级 P1；
- E6、L11、M6 中 internal/external transition classification 的闭合声明不成立；
- S2-2 原有 retry、fuel、missing Adapter 的局部 Gate 未被本反例推翻，可继续关闭；但 Candidate abort
  是新的功能与进展缺陷；
- 当前 valid State 不代表 abort workflow 已正常终结：transition 被 durable 地留在
  `:recovery-failed`。

#### 必须修复

1. transition provenance 不能从 Generation status 猜测。command 必须携带由 Kernel 校验的 parent
   workflow/borrower identity，或分别定义 external admission 与 internal continuation 两种不可混用的
   command；
2. Candidate abort 在初次 admission 时预留有限势能，后续 fail/release child 必须消费该 parent 势能并
   严格下降；若确实需要新的 external admission，必须由独立的外部 authority 显式发起，而不是由
   lifecycle 内部调用伪装；
3. `abort-candidate!` 的 physical cleanup 必须接收并传递 trusted Dispatcher，且 crash/restart 后能继续
   同一 workflow；
4. 对 draining/failed/retained/revoked 的测试除 state classification 外，必须覆盖真实调用 provenance；
5. 增加完整 `abort-candidate!` production differential，要求 transition 最终 aborted 或 durable Manual，
   不得因 composition 缺失 Dispatcher 落入非预期 recovery-failed。

### S5-4 — P1（部署模型条件化）：Catalog 数据闭包成立，但 bootstrap authority 仍是公开 ambient root

#### 已确认的修复

[`kernel.clj:812`](../src/ca/jhuo/cordure/kernel.clj#L812) 的 Catalog trust registry 按 content ID
持久化不可变 preimage；Program admission 在
[`kernel.clj:824`](../src/ca/jhuo/cordure/kernel.clj#L824) 要求对应 trust entry，Build admission 在
[`kernel.clj:838`](../src/ca/jhuo/cordure/kernel.clj#L838) 要求与已登记 preimage 精确相等并重算闭包。
[`start-runtime!`](../src/ca/jhuo/cordure/supervisor.clj#L381) 也要求 `:trusted-catalogs`。因此，
“未登记的自洽 Catalog 直接从普通 Program/Build command 混入”这一第四轮数据面反例已经关闭。

#### 剩余 authority 问题

[`trusted-coordinator`](../src/ca/jhuo/cordure/coordinator.clj#L165) 本身是 public `defn`，并在
[`cordure.clj:25`](../src/ca/jhuo/cordure.clj#L25) 由顶层 facade 导出。它接收调用者提供的任意 Catalog
集合，然后通过 private core 写入 `:catalog/trust`。

因此，在“应用能调用公开 API”的宿主模型下，同一主体可以：

1. 构造一个自洽 Catalog；
2. 调用公开 `trusted-coordinator` 把它加入 trust registry；
3. 用返回的 Coordinator 注册对应 Program/Build；
4. 解析并执行 Catalog 指向的已加载 Var。

可执行结果为：

```clojure
{:bootstrap-public? true
 :attacker-added-trust? true
 :program-accepted true
 :build-accepted true
 :runtime-result 42
 :valid true}
```

如果部署合同真的保证只有 deployment authority 能调用该 bootstrap API，且应用永远拿不到创建 runtime
的权力，这条轨迹是受信任管理员行为，不是攻击。在这种部署模型下，S2-5 可以条件化关闭。但当前代码
本身不认证调用者，public facade 也没有把“部署者”和“提交应用”区分开，所以该条件不能由代码单独
推出。

#### 重启授权集合不是 exact reconciliation

registry replay 是单调追加的。若 Journal 已含 Catalog A 与 B，而重启时 `:trusted-catalogs` 只配置 A，
有效 registry 仍为 A+B：

```clojure
{:configured-on-restart #{A}
 :effective-after-replay #{A B}
 :omitted-catalog-still-trusted? true}
```

本轮轨迹中的具体 ID 为：

```text
A = catalog:sha256:67292ef688536c044360933415a1d6c81ef4a4172e63dce45ad87f609885c489
B = catalog:sha256:db3f8b4c83f8398f6361656e22a2f438510d5271cbd13a8cd4a8bacd1b85fa9e
```

若信任被设计为永久单调，这可以是合法语义，但必须在 A13 和部署合同中明确；启动时也应检查配置是
历史 registry 的允许超集/精确 root，而不是让运维误以为从配置删除 B 就会撤销它。若需要撤销，则必须
引入 epoch/revocation/tombstone 并定义已存在 Build/Generation 的处理方式。

#### 影响与判定

- S2-5 仅在“bootstrap caller 是被实际隔离的部署权威”前提下条件化关闭；在 public-host-caller
  threat model 下保持打开，优先级 P1；
- E5 与 M5 的 Catalog authority 部分同样条件化；Broker revision 部分未发现回归；
- “Catalog 内容闭包已关闭”与“谁有权扩展信任根”必须分成两个证明义务。

#### 必须修复或明确合同

1. 用独立 admin/bootstrap capability、签名 Catalog root、部署侧 process boundary 或等效机制认证信任
   根更新；普通应用 API 不得自授 trust；
2. production startup 接收 expected registry root/epoch，并拒绝 Journal 中存在配置未授权的额外 trust
   entry；或者正式定义永久单调授权并强制配置满足该语义；
3. 若支持撤销，加入 Catalog tombstone/epoch，明确旧 Build、running Generation 与 restart replay 的
   兼容策略；
4. 增加“不可信应用不能 bootstrap 自己的 Catalog”和“restart registry root mismatch 拒绝启动”回归。

### S5-5 — P2：Dispatcher capability registry 无撤销且强引用泄漏

#### 根因

两个全局 registry 都是强引用 `IdentityHashMap`：

- [`coordinator.clj:14`](../src/ca/jhuo/cordure/coordinator.clj#L14)：capability → Coordinator；
- [`dispatcher.clj:12`](../src/ca/jhuo/cordure/dispatcher.clj#L12)：Dispatcher → capability。

代码没有 `close-dispatcher!`、capability revoke、runtime epoch、weak identity reference 或成对清理。旧
Dispatcher 即使不再被业务代码持有，也会被 map 强引用；只要对象仍可达，其 authority 永不过期。

白盒诊断在创建 100 个 Dispatcher 并请求 GC 后得到：

```clojure
{:before [0 0]
 :after [100 100]
 :growth [100 100]}
```

这不是主安全反例的必要条件，但会让正常 restart/recovery、测试 runtime 和长期服务持续积累强引用，
同时使旧 runtime/Dispatcher 成为长期有效的 capability holder。

#### 必须修复

1. 定义 Dispatcher 生命周期，关闭时原子撤销 capability 并清理两侧 registry；
2. capability 应绑定 runtime epoch/Coordinator lifecycle，restart 后旧 Dispatcher 必须被拒绝；
3. 若语义允许，使用 weak identity association 避免 registry 自身阻止 GC；
4. 加入 revoke 后 dispatch 拒绝、stale Dispatcher 跨 restart 拒绝、重复 close 幂等和大量
   create/close 后 registry 有界回归。

### S5-6 — P1：证明与实施文档对当前边界存在过度声明

当前文档仍把第四轮实施者判定写成当前闭合证据，包括：

- [实施状态 M1/M2/M6](implementation-status-v0.3.zh.md#L10) 对完整 oracle schema、Dispatcher authority
  与 internal/external transition classification 的声明；
- [Round-4 follow-up 本地修复](implementation-status-v0.3.zh.md#L119) 对 S2-1、S2-3、S2-4B、S2-5
  的关闭记录；
- [E1、E5、E6、E7](proof-obligations-v0.3.zh.md#L15) 及
  [L11、L12](proof-obligations-v0.3.zh.md#L39) 的当前等级和已知反例栏；
- [Refinement 论证](refinement-argument-v0.3.zh.md) 中 authority、progress 与 independent oracle 的全称
  表述。

历史实施记录可以保留，但必须明确标为“随后被第五次复核重新打开/条件化”，并在当前状态表中反映：

- public capability factory 仍可把任意 Adapter 提升为 trusted boundary；
- Generation terminalization schema 仍不完整；
- internal/external release 来源尚未由 provenance 表达；
- Catalog 的 data closure 已成立，但 bootstrap authority 与 restart trust-set semantics 仍条件化。

在代码 Gate 重新关闭前，不应继续使用“仅 R9 与 L5 pending”或“第四轮确定性反例全部关闭”的当前态
表述。

## 4. S2 Gate 重新判定

| Gate | 第五次复核状态 | 依据 |
|---|---|---|
| S2-1 trusted Receipt / physical authority | **重新打开，P0** | 公开 Dispatcher factory 可为任意 Adapter 铸造有效 capability，恶意 Adapter 可伪造成功 release |
| S2-2 release finite progress / Manual | **继续本地关闭** | attempt/fuel、retry、confirm/abandon、missing Adapter durable Manual 的既有 Gate 未被本轮反例推翻；Candidate abort composition 另归 S2-3 |
| S2-3 ranking / production progress | **重新打开，P1** | `abort-candidate!` 内部 continuation 被状态分类误标为 external admission，ranking 增加且 physical path 缺 Dispatcher |
| S2-4A desired CAS / ABA | **继续本地关闭** | ordered sequence、previous-root CAS 与 fresh replay 未发现回归 |
| S2-4B independent equivalence oracle | **重新打开，P1** | Generation fail/revoke/release terminalization 未重建 Intent/Grant/borrower/Manual side effects |
| S2-5 Build/Catalog admission | **条件化关闭；public-host 模型下打开，P1** | data/preimage closure 成立；公开 bootstrap root 可由同一调用者扩展，restart 配置不能撤回历史 trust |
| S2-6 Broker authority revision | **继续本地关闭** | revision head/history、publish/delete/activation tombstone 与 CAS 未发现回归 |
| R9 目标环境与独立 L5 | **pending** | 仍需未参与实现者和目标部署证据，但不是当前唯一阻塞项 |

## 5. 证明义务与里程碑影响

| 项目 | 第五次复核判定 | 原因 |
|---|---|---|
| E1 状态保持 | **重新打开/条件化** | State invariant 允许由公开 factory 提升的恶意 Adapter 产生 trusted forged success |
| E5 解析一致性 | **条件化** | Catalog 数据闭包成立；信任根更新主体与 restart exact-set 语义尚未由代码执行 |
| E6 明确终止 | **重新打开** | 内部 Candidate abort release 被误分类为 external admission，且 physical composition 进入 recovery-failed |
| E7 静止规范形 | **重新打开** | independent fold 对 Generation authority terminalization 不完整 |
| E8 边界恢复 | **重新打开/条件化** | 恶意 public-factory Adapter 可谎报 release 成功而不改变真实外部状态 |
| L11 Progress measure | **重新打开** | transition provenance 未持久表达，状态不足以区分 external root admission 与 internal child spawn |
| L12 Quiescent canonical form | **重新打开** | valid、quiescent generation-fail/release 轨迹的 Kernel 与 Journal effect observable 不等 |
| M1 | **降级** | timeout/comparator 局部修复成立，但完整 event schema 声明不成立 |
| M2 | **降级** | token identity 检查存在，但公开 issuer wrapper 使 authority boundary 未闭合 |
| M4 | **保留局部完成** | retry/Manual/consume-once 证据未被当前反例击中 |
| M5 | **Broker 部分保留；Catalog 部分条件化** | Broker CAS 未回归；Catalog trust root caller/epoch 语义待闭合 |
| M6 | **降级** | Kernel-owned grammar 局部成立，但真实 internal/external release provenance 不闭合 |
| R9 / L5 | **pending** | 不能覆盖当前代码反例，也不能由实施者本地声明代替 |

## 6. 建议修复顺序

### P0：先关闭 authority escalation

1. 移除普通应用铸造 trusted Dispatcher 的能力；
2. 由受控 Supervisor/deployment composition root 固定 Adapter registry 并签发 runtime-scoped capability；
3. 增加 malicious Adapter 的公开调用链 Gate；
4. 在该 Gate 关闭前，不应继续处理为“只差外部验收”的发布候选。

### P1：补齐 oracle、progress provenance 与 bootstrap authority

1. 用完整 event inventory 补齐 independent fold 的 Generation terminalization；
2. 让 release command 明示且校验 parent workflow/provenance，修复 `abort-candidate!` Dispatcher 组合；
3. 隔离/认证 Catalog trust root，并确定永久单调或 epoch/revocation 语义；
4. 同步 E1、E5、E6、E7、E8、L11、L12 与 M1/M2/M5/M6 的状态。

### P2：补 capability 生命周期

1. 增加 close/revoke/runtime epoch；
2. 清理两侧 registry，确保旧 Dispatcher 失效且 registry 有界；
3. 再进行 fresh-JVM、restart、soak 与 chaos 长时验证。

### 最后执行 R9

只有上述本地确定性 Gate 关闭后，目标环境 evidence 与未参与实现者 L5 才能回答剩余环境假设和证明质量
问题；它们不能替代对公开 API 反例的修复。

## 7. 建议新增的确定性回归

建议至少加入以下同等语义测试：

```text
application-cannot-mint-trusted-dispatcher-with-arbitrary-adapter
dispatcher-factory-is-not-public-authority
forged-public-dispatcher-release-cannot-terminalize-physical-lease
generation-fail-journal-fold-terminalizes-pending-intents
generation-revoke-and-release-finalize-oracle-match-kernel
generation-terminalization-folds-dispatched-intent-to-manual
abort-candidate-physical-release-is-an-internal-ranked-continuation
abort-candidate-passes-trusted-dispatcher-and-recovers-after-restart
application-cannot-bootstrap-its-own-trusted-catalog
restart-rejects-catalog-registry-outside-authorized-root
dispatcher-capability-revokes-and-does-not-leak
stale-dispatcher-is-rejected-after-runtime-restart
```

这些测试应通过公开/生产入口建立前置状态，并同时断言：

- command 是否在 append 前拒绝；
- Journal offset、Kernel root 与外部对象是否保持一致；
- independent Journal fold、Kernel projection 与真实外部 observation 是否三侧相等；
- internal spawn 是否严格下降，external admission 是否具有不可伪造的来源与有限 root；
- crash/restart 后 capability、workflow provenance、Catalog root 与 Manual 状态是否保持预期语义。

## 8. 本轮独立验证结果

### 定向第四轮回归

执行第四轮新增的六条回归：

```text
6 tests, 47 assertions, 0 failures, 0 errors
```

这确认 timeout/comparator、Catalog data admission 和既有 capability 形状测试均为绿色；它不覆盖本轮新增
的 public factory、Generation terminalization、真实 abort provenance 与 bootstrap caller 反例。

### 完整 CI 与静态检查

```text
clojure -T:build ci
154 tests, 1458 assertions, 0 failures, 0 errors
JAR: target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar

clj-kondo --lint src test reference-paper-model/src
0 errors, 0 warnings

git diff --check
passed
```

### Soak 100

```text
valid-state? true
quiescent? true
final obligations/manual/pending intents/borrowers/processes: 0
final live generations/roots/blobs: 1/1/1
elapsed: 43285.126267 ms
report: validation-report:sha256:f9ee66e7ed97cfbddae8c24d35019dcf081f905a77a074497a703318fba47d84
```

### Chaos 100

命令 seed：`20260817`。

```text
valid-state? true
quiescent? true
final obligations/manual/pending intents/borrowers/processes: 0
final live generations/roots/blobs: 1/1/1
candidate failures: 14
cutovers: 86
rollbacks: 17
logical timeouts: 28
coordinator restarts: 9
worker crashes: 7
provider failures: 5
elapsed: 76483.05217 ms
report: validation-report:sha256:36504cf57d7c5b8fe6a69102a0c75cd78db233ec18f8119f4cc410dcac56e8de
```

上述绿色结果是真实的局部证据。当前生成器没有覆盖“应用通过公开 factory 自授 Dispatcher authority”、
“Generation fail 时带无关 pending/dispatched Intent”、“abort-candidate physical cleanup”与“重启配置删除
Catalog trust”等轨迹，因此不能用统计通过抵消这些确定性反例。

## 9. 统一退出条件

第五轮修复只有同时满足以下条件才可关闭：

1. 不可信应用只使用公开 API 时，无法铸造 trusted Dispatcher、注入 trusted Adapter 或提交伪造
   boundary success；
2. trusted capability 具有显式生命周期，close/restart 后旧 capability 失效，registry 不因正常运行无界
   增长；
3. independent Journal fold 覆盖所有 observable-changing Generation terminal event，且不复用 Kernel
   evolve/helper；
4. actual production caller provenance 能区分 external root admission 与 internal continuation；
5. Candidate abort 的 physical cleanup 持有受信任 Dispatcher，并在正常、failure、crash/restart 后有限
   收敛；
6. Catalog trust 更新只能由被执行的 deployment authority 发起，restart 对历史 trust 的保留、拒绝或
   撤销语义明确且可验证；
7. 新增反例 Gate、完整 CI、lint、diff check、soak 与 chaos 全部通过；
8. 证明义务、refinement、假设账本和实施状态不再把条件化命题写成无条件完成；
9. 最后再完成 R9 目标环境验证和未参与实现者 L5 复核。

## 10. 最终判定

第四轮修复解决了 Receipt ingress 的直接公开函数、timeout fold、异构 ID comparator 和 Catalog data
closure 等已知问题，且本轮完整工程验证保持绿色。这些成果应当保留。

但 trusted boundary 的 public factory 仍构成 P0 authority escalation；independent oracle 对 Generation
terminalization 不完整；progress classification 没有表达真实调用 provenance，Candidate abort 的物理
清理组合也不完整；Catalog bootstrap authority 与 restart trust-set 语义仍依赖未执行的宿主边界假设。

因此，截至本代码基线：

> **第五次复核未通过。项目仍是面向论文同等效果的实现原型，不能声明已经达到论文同等效果，也不能
> 把 R9/L5 视为唯一剩余工作。**

本文仅新增复核报告，没有修改源代码、测试或既有实施/证明文档；所有修改仍处于未提交工作树。

## 11. Round-5 follow-up 实施者修复记录（2026-08-17）

本节是报告之后的实施记录，不改变上文独立复核的历史结论，也不授予 L5。S5-1–S5-6 已按统一
退出条件转成以下代码和回归约束：

- **S5-1**：公开三参数 `dispatcher` 只生成无权对象，`dispatch-intent!` 在读取 Intent 或调用
  Adapter 前先检查 capability。trusted 四参数入口需要部署 bootstrap secret；facade 不再导出
  `trusted-coordinator`。恶意 Adapter 谎报 release 成功的回归确认 Adapter 零调用、外部对象不变，
  Journal offset 和 Kernel State 不变；
- **S5-2**：新增公开可审计的 `effect-event-schema` inventory。独立 Journal fold 自行解释
  Generation fail/revoke/release finalized/release blocked 的 Grant revoke、pending Intent cancel、
  dispatched Intent Manual、Intent borrower release、Lease owner/obligation 后果，未调用 Kernel
  helper/evolve；terminalization mutation corpus 能检测四类缺失；
- **S5-3**：Generation release 持久化显式 provenance。公开入口只能建立带 admission ID 的
  external root；drain 与 transition-abort continuation 走 private ingress，Kernel 校验 parent
  Generation/Transition identity 和剩余势能。Candidate abort 接收 trusted Dispatcher，Transition
  预留并消费 release 势能，Supervisor 在 replay 后幂等继续 completed Recovery；正常与 crash/restart
  physical cleanup 都终结为 aborted/released；
- **S5-4**：Catalog 初次 bootstrap 需要部署 secret，只持久化其 commitment，并同时固定不可变
  exact-set root。restart 必须提交相同 authority 和完全相同 Catalog preimage 集合；遗漏、增加、替换
  或错误 secret 均拒绝。v0.3 明确定义为永久不可变集合，变更需新 Journal 或显式版本迁移；
- **S5-5**：Dispatcher capability 绑定 Coordinator epoch；`close-dispatcher!` 和
  `close-coordinator!` 幂等清理双向 identity registry。同 Journal restart 自动关闭旧 Coordinator，
  stale Dispatcher 被拒绝；100 次 create/close 后 registry 回到原基线。Supervisor 临时 Dispatcher
  由 `finally` 保证异常路径也撤销；
- **S5-6**：E1、E5–E8、L11–L12、M1/M2/M5/M6、A9/A13 和 refinement 论证已同步到上述真实边界，
  并明确 bootstrap secret/JVM TCB、真实目标 Adapter 与独立复核仍是条件。

本地统一退出门复验：

```text
clojure -T:build ci
159 tests, 1501 assertions, 0 failures, 0 errors
JAR: target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar

clj-kondo --lint src test reference-paper-model/src
0 errors, 0 warnings

git diff --check
passed

soak 100
valid-state? true; quiescent? true
final obligations/manual/pending intents/borrowers/processes: 0
final live generations/roots/blobs: 1/1/1
report: validation-report:sha256:807b724345952c8a7a0008496d5f760e8a1841cab6d856e9e6dd4b3714a5ea27

chaos 100, seed 20260817
valid-state? true; quiescent? true
final obligations/manual/pending intents/borrowers/processes: 0
final live generations/roots/blobs: 1/1/1
candidate failures/cutovers/rollbacks/timeouts/restarts/worker crashes/provider failures:
14/86/17/28/9/7/5
report: validation-report:sha256:256937a2fb1b7396d77a2abc916137644b5a5c2ecbf2007a73cc9afdcb3fe2b2
```

实施者据此将 S5-1–S5-6 的本地确定性 Gate 判为关闭；这一判定仍以 A9 的部署 secret 与 JVM TCB
实际成立为条件。**R9 目标环境证据和未参与实现者 L5 仍 pending**，所以当前发布级别继续保持
“面向论文同等效果的实现原型”，不得称为“已验证替代内核”。
