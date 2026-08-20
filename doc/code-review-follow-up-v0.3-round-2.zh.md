# Cordure v0.3 第二次修复后代码复核报告

状态：**未通过；F1–F6 重新打开，F7 本地关闭，R9 仍为外部 pending**

复核日期：2026-08-16

代码基线：`1a3d988` 加当前未提交工作树

适用合同：`:cordure/equivalence-v0.3`

相关材料：

- [架构设计 v0.2](code-as-data-architecture-v0.2.zh.md)
- [论文同等效果计划 v0.3](code-as-data-equivalent-effects-plan-v0.3.zh.md)
- [证明义务 v0.3](proof-obligations-v0.3.zh.md)
- [Refinement 论证 v0.3](refinement-argument-v0.3.zh.md)
- [第一次修复后复核报告](code-review-follow-up-v0.3.zh.md)
- [修复任务 v0.3](code-review-remediation-tasks-v0.3.zh.md)
- [实施状态 v0.3](implementation-status-v0.3.zh.md)

> 本文复核第一次报告中 F1–F7 的后续本地修复。第一次报告第 1–7 节仍是
> `1a3d988` 的历史事实；其第 8 节及其他状态文档中的“F1–F7 已关闭”声明，
> 在本文发现关闭前不得作为当前结论。

> **实施注记（2026-08-17）**：本文记录的 S2-1–S2-6 反例现已分别加入确定性回归并在
> 本地实现中阻断；实现摘要见 `implementation-status-v0.3.zh.md` 的“Round-2 follow-up
> 本地关闭”。本文的原始复核判定保留为历史基线，不被改写为独立 L5 复核；R9 仍 pending。

## 1. 总体结论

本轮不能接受“F1–F7 已全部本地关闭、仅 R9 pending”的判定。

已经确认有效的改进包括：

- 通用 `:intent/create` 已拒绝调用者声明特殊 Intent kind；
- recovery 返回明确失败时，Generation release 能转入 durable Manual，并支持
  retry、confirm 和 abandon 数据结构；
- retained Generation re-activate 会撤销旧 Fence Grants；
- Catalog 和 Broker Route 的声明 ID 会在若干入口重新计算；
- `kernel/decide` 本身不再执行 `requiring-resolve`；
- 完整 CI、静态检查和现有 soak/chaos 路径保持绿色。

但是，复核通过公开命令或生产组合路径构造出了两个 P0 和四类 P1 反例：

1. 调用者可先伪造物理 Lease，再由 Kernel 为它生成特权 release Intent，最终删除受害外部操作；
2. 生产 hard progress gate 会拒绝物理 Generation release；Adapter 缺失时已计划的 workflow
   也不能 durable 收敛；
3. 带物理 Lease 的 release plan 使生产全局 ranking 不降；
4. desired state 在 `A → B → A` 后因 request-key 去重而恢复成 B，且 effect oracle 仍使用
   被测 Kernel 输出构造期望值；
5. Program A 与 Catalog B 的 Build 可合法组合，Host verifier 仍在 admission/dedupe 前解析
   调用者选择的 namespace；
6. Broker CAS 没有把 authority 纳入版本身份，存在相同内容 Root 引发的 ABA/lost update。

因此，目前仍只能发布为：

> 面向论文同等效果的实现原型；尚未成为已验证的替代内核。

## 2. 复核方法与证据边界

本轮把用户提供的完成说明和绿色测试视为待验证证据，而不是关闭结论。判定规则为：

- 公开 `submit-command!`、生产 `start-runtime!` 和 Dispatcher effect 路径均属于复核范围；
- helper 的正确用法不能替代 Kernel 对直接 command 的 admission；
- content ID 证明内容未变化，不证明内容来自可信主体；
- 一个稳定可执行反例足以推翻对应的全称安全、恢复或进展声明；
- crash/restart 证据必须丢弃旧 harness 的进程内 atom；
- oracle 的期望值必须独立于被测实现输出，不能先复制实际值再进行相等比较；
- 本地 CI、soak 和 chaos 是覆盖证据，不能消除未被其采样到的确定性反例。

本轮遵循 MU/最小更新原则：绿色测试提高对已覆盖轨迹的信心，但只按其实际覆盖范围更新；
公开入口上的反例优先于由测试数量推导的关闭声明。

仓库要求的 `$consult-expert` 在当前会话中没有对应 skill/tool，因此本文不是独立 L5 复核。

## 3. Findings

### S2-1 — P0：伪造物理 Lease 仍可获得特权 Recovery 效果

#### 根因

[`kernel.clj:1457`](../src/ca/jhuo/cordure/kernel.clj#L1457) 的 `:lease/acquire` 接受调用者提供的：

- `:lease/type :physical`；
- `:external-ref`；
- `:recovery-token`；
- 空 `:owner-generations`。

该入口不要求 acquisition Receipt、Intent、Generation、Run、Transition 或可信 workflow
provenance。若 Catalog 只有一个 Runtime Artifact，Kernel 还会为调用者的 Token 自动补上
runtime ID。

随后，[`kernel.clj:1523`](../src/ca/jhuo/cordure/kernel.clj#L1523) 的
`:lease/plan-release` 会从该 Lease 生成真正的 `:lease/release` 特殊 Intent。
[`kernel.clj:239`](../src/ca/jhuo/cordure/kernel.clj#L239) 的 standalone release authority
只检查 Intent 是否引用同一个 Lease/Token、Lease 是否无 owner；由于 Lease 本身也是伪造的，
这些检查会全部通过。Dispatcher 最终在
[`dispatcher.clj:158`](../src/ca/jhuo/cordure/dispatcher.clj#L158) 调用 `recover!`。

#### 可执行轨迹

```text
外部 Adapter 已存在 victim-key 对应操作
→ submit :lease/acquire，创建指向 victim-key 的 shadow physical Lease
→ submit :lease/plan-release
→ Dispatcher dispatch Kernel 生成的特殊 Intent
→ Adapter recover! 删除 victim-key
```

实际输出：

```clojure
{:before true
 :receipt {:status :succeeded
           :result {:status :recovered
                    :recovery/id :attacker-release}}
 :after false
 :lease-state :released
 :valid true}
```

Kernel 最终状态仍通过全部 invariant。这说明修复只关闭了“伪造 Intent kind”，没有关闭
“伪造特殊 workflow 的上游权威对象”。

#### 违反的要求

- E1：未授权调用者可产生 Production recovery effect；
- E5：Recovery Token 没有可信 acquisition provenance；
- I6：物理 Lease 没有明确 Transition、Generation、Run 或 Receipt 归属；
- I7、I17：Recovery evidence 与实际 authority 未闭合；
- F1/R0 的 effect-time provenance 退出门未满足。

#### 必须修复

1. 普通 `:lease/acquire` 只允许无 `external-ref`、无 Recovery Token 的逻辑/虚拟 Lease，
   或完全改为 Kernel-internal command；
2. 物理 Lease 只能通过成功的 acquisition Receipt 原子创建；
3. `:lease/acquire-from-receipt` 必须验证 Intent operation、Generation、Activation、Fence、Catalog、
   runtime artifact、external identity 和 Recovery Token；
4. standalone maintenance release 必须引用可信 maintenance workflow/capability，而不只是一个
   owner 为空的 Lease；
5. invariant 必须要求每个 live/physical Lease 具有不可伪造的 provenance；
6. 将上述 shadow-Lease 轨迹加入回归，并在 `recover!` 调用计数上断言零效果。

### S2-2 — P0：生产 hard gate 拒绝物理 release，缺失 Adapter 也不收敛

该 finding 包含两个相关的组合路径问题。

#### A. 生产 admission 拒绝物理 Generation release

[`supervisor.clj:381`](../src/ca/jhuo/cordure/supervisor.clj#L381) 的生产启动路径会启用
[`coordinator.clj:47`](../src/ca/jhuo/cordure/coordinator.clj#L47) 的 hard progress contract。

Generation release 虽然把 deadline/on-unknown 写入 obligation 和 Lease，但
[`kernel.clj:786`](../src/ca/jhuo/cordure/kernel.clj#L786) 创建的特殊 Intent 本身没有继承这些
finite-exit 字段；[`lifecycle.clj:162`](../src/ca/jhuo/cordure/lifecycle.clj#L162) 的标准
`release-intent` helper 同样没有生成 deadline、timeout policy 或 on-unknown。

生产 Coordinator 的实际结果：

```clojure
{:error/type :progress/missing-finite-exit
 :errors [{:progress/error :missing-finite-exit
           :kind :intent
           :id :gate-intent}]
 :status :draining}
```

因此，普通测试 Coordinator 可以计划的物理 release，在真实 production admission 下无法 append。

#### B. 缺失 Adapter 时 workflow 永久停留在 in-progress

[`dispatcher.clj:14`](../src/ca/jhuo/cordure/dispatcher.clj#L14) 在查找不到 Adapter 时直接抛出
`:dispatcher/no-adapter`。该异常发生在 durable dispatch/failure/Manual event 之前。

首次 `release-generation!` 和后续 `resume-generation-release!` 的结果相同：

```clojure
{:first-error :dispatcher/no-adapter
 :second-error :dispatcher/no-adapter
 :workflow :in-progress
 :generation :release-planned
 :intent :pending
 :unchanged-on-resume true
 :progress-errors
 [{:progress/error :missing-finite-exit
   :kind :intent}]}
```

Adapter recovery 返回 `{:status :failed}` 的测试已被修复，但 Adapter lookup、effect-time authority
拒绝等“未进入 Adapter 的失败”仍不会转换为 durable Manual。

#### 违反的要求

- E3：生产路径不能完成物理终态恢复；
- E6：存在无 finite exit 的 pending Intent 和重复无进展 Supervisor 轨迹；
- A7：Adapter 不可用时没有 timeout/Manual 交接；
- F2/R1 的“每个失败分支收敛”退出门未满足。

#### 必须修复

1. Kernel 生成的每个特殊 Intent 都必须继承或派生 deadline、timeout policy、on-unknown；
2. 使用 `require-progress-contract` 的 Coordinator 添加完整物理 release 集成测试；
3. missing adapter、missing handler、special-authority rejection 和 registry mismatch 必须记录 durable
   failed/blocked/Manual event，而不是只抛异常；
4. Supervisor 重复扫描相同失败不得保持同一非终态；
5. 所有未解决资源继续保留 owner/borrower；
6. 对每个 effect 前失败点执行首次调用、restart、重复 resume 三段回归。

### S2-3 — P1：物理 release 的全局良基 ranking 仍不下降

[`progress.clj:75`](../src/ca/jhuo/cordure/progress.clj#L75) 声明 `ranking-tuple` 是生产全局
lexicographic potential。对一个物理 Lease，合法 transition 的实际值为：

```clojure
{:before [4 1 0 0 0]
 :after  [4 3 1 0 0]
 :compare 1
 :obligations [{:kind :intent}
               {:kind :release}
               {:kind :generation-release}]}
```

即第一项持平，第二、三项增加，整体 ranking 严格增大。

对 `N` 个物理 Lease：

```text
draining parent potential = 2 + 2N
plan 后第一项近似       = workflow(1 + N) + intents(N) + leases(N)
                        = 1 + 3N
```

`N = 1` 时势能持平且后续 tuple 项增加；`N > 1` 时第一项本身增加。

新增 `generation-multi-lease-release-consumes-reserved-potential` 测试使用的是没有物理子 Intent 的
logical Leases，并调用局部 `workflow-ranking`，没有覆盖上述生产组合。

#### 必须修复

1. draining parent 必须预留所有可生成 child potentials 加至少一个严格下降单位；
2. `generation/release` admission 直接验证 transition 前后全局 ranking 严格下降；
3. 将 physical/shared/virtual 的所有混合组合加入 differential tests；
4. 每个生产 spawn 测试同时运行 `progress-errors` 和 `ranking-tuple`，不能只验证 descriptor 字段；
5. 在建立真实生产 transition 到抽象 explorer 的映射前，L11/E6 不得标为 L4 argument。

### S2-4 — P1：desired Root 重访会丢失顺序，effect oracle 仍循环依赖被测状态

#### A. `A → B → A` 后恢复成 B

[`refinement.clj:139`](../src/ca/jhuo/cordure/refinement.clj#L139) 使用以下 request key：

```clojure
(str "refinement-desired:" root-id)
```

Coordinator 将 request key 作为永久幂等键。desired state 第二次回到同一个内容 Root A 时，提交被
识别为第一次 A 的重复请求，不会在 B 之后追加新的 audit record。
[`refinement.clj:88`](../src/ca/jhuo/cordure/refinement.clj#L88) 重启时读取最后一条记录，因而得到 B。

可执行轨迹：

```text
A = {api, database-v1}
→ B = {api, database-v2}
→ A = {api, database-v1}
→ 丢弃旧 harness，重新从 File Journal 创建 harness
→ 添加 cache-v1
```

实际结果：

```clojure
{:active-before #{:api :database-v1}
 :desired-audit-count 3
 :restored-desired #{:api :database-v2}
 :active-after-next-event #{:api :cache-v1 :database-v2}
 :expected #{:api :cache-v1 :database-v1}}
```

#### B. canonical effect observable 不是独立 oracle

[`equivalence.clj:60`](../src/ca/jhuo/cordure/equivalence.clj#L60) 允许调用者直接把
`:effect-observable` 放入 `durable-inputs`；生产测试使用：

```clojure
{:effect-observable
 (equivalence/kernel-effect-observable state)}
```

随后再把 canonical result 与同一个 `state` 的
[`kernel-effect-observable`](../src/ca/jhuo/cordure/equivalence.clj#L16)
比较。mutation corpus 证明 comparator 对字段敏感，但没有证明 expected effects 能从 Paper model、
独立 Journal fold 或真实 Adapter observation 推导出来。

这属于把待证明结论复制成约束：若 Kernel 对某个效果给出错误状态，该错误状态也会被复制进
canonical expected value，`p-equivalent?` 仍可能返回 true。

#### 必须修复

1. desired 更新使用单调 sequence/event ID，或使用 `{previous-root, next-root}` CAS；
2. 显式 Kernel desired-root pointer 必须能记录 `A → B → A`，即使内容 ID 被重访；
3. `:restart` 事件本身也要从重放后的 Journal 重建 desired/next-generation，而不复用旧 atom；
4. canonical effect observable 从独立 durable inputs fold/Paper oracle 计算；
5. mutation tests 应固定 oracle 后修改 Kernel State、Journal 或外部 observation；
6. 加入 `A → B → A → fresh process → next event` 和外部 Workspace divergence 测试。

### S2-5 — P1：Program/Build/Catalog identity 仍可跨版本组合

#### Program A + Catalog B 被接受

[`kernel.clj:626`](../src/ca/jhuo/cordure/kernel.clj#L626) 的 `:build/register` 验证：

- Build 自身 content ID；
- Build 与 Catalog Runtime Artifact 的 Catalog/compiler 一致；
- `:program/id` 在 Kernel 中存在。

它没有验证：

- `build.catalog/id == registered-program.catalog/id`；
- `build.ir.ir/program-id == build.program/id`；
- IR/binding/function artifacts 确实由对应 Program 产生。

实际构造 Program A 的 IR、再用不同 Catalog B 生成自洽 Build B，Kernel 接受注册和 Generation stage：

```clojure
{:program-catalog "catalog-A"
 :build-catalog "catalog-B"
 :mismatch? true
 :generation-catalog "catalog-B"
 :valid true}
```

内容寻址只证明这个错误组合没有被篡改，不能证明组合语义正确。

#### Host verifier 仍消费未 admission 的 namespace key

[`coordinator.clj:112`](../src/ca/jhuo/cordure/coordinator.clj#L112) 在进入 request-key dedupe 和
`kernel/decide` 前调用 `verify-build-runtime!`；后者在
[`catalog_runtime.clj:74`](../src/ca/jhuo/cordure/catalog_runtime.clj#L74) 对 artifact 中的
`:runtime/key` 执行 `requiring-resolve`。

因此：

- Kernel 本身已经纯化；
- 但任意自洽 content-hashed Build 仍可让 Coordinator 加载调用者选择的 classpath namespace；
- 即使 request key 已提交或 Build 随后因 Program/closure 不合法而被拒绝，Host resolve 已发生；
- 当前没有受信任构建服务签发的 verification receipt 或 registry allowlist。

#### 必须修复

1. Build admission 检查 Program、IR、Catalog、Runtime Artifact、compiler 和 function artifact 全闭包；
2. invariant 重算上述关系，不能只验证各对象自己的 content ID；
3. Host resolution 只消费受信任 Catalog registry/签名或构建服务 verification receipt；
4. dedupe/admission 之前不得加载未验证 namespace；
5. 增加 Program A + Catalog B、IR C + Program A、重复 request key + 恶意 Build 的负向测试。

### S2-6 — P1：Broker CAS 存在相同内容 Root 的 authority ABA

[`kernel.clj:586`](../src/ca/jhuo/cordure/kernel.clj#L586) 的 Broker Root ID 只包含：

```clojure
{:root/type :broker/routes
 :root/schema :broker/v1
 :root/content routes}
```

Generation、Activation、Catalog 和 Fence 被并排存入 route record，但没有进入 CAS identity。
[`kernel.clj:1782`](../src/ca/jhuo/cordure/kernel.clj#L1782) 又只比较 `expected-root/id`。

可执行 ABA：

```text
Gen1(active) 发布 routes X → Root X
Gen2(ready) 以相同 routes X 发布 → Root 仍为 X
持有旧 Gen1/Root X 的 stale writer 发布 routes Y
→ CAS 看到 current Root 仍为 X，因此接受
→ Gen2 route 被覆盖回 Gen1
```

实际输出：

```clojure
{:first-root "root:X"
 :second-root "root:X"
 :same-root? true
 :stale-update-accepted "root:Y"
 :final-generation :gen1
 :final-routes {:svc {:weight 2}}}
```

现有 invariant 能证明最终 route record 内部字段彼此一致，却不能识别这次 lost update，因为
历史 authority transition 没有进入版本身份。

#### 必须修复

1. 保留 routes-only content Root 时，另建包含 Root、Generation、Activation、Catalog、Fence 和
   predecessor 的 route revision ID；或把这些字段直接纳入 CAS identity；
2. `expected-*` 比较 route revision，而不只比较 routes content ID；
3. request borrower pin route revision 和 content Root；
4. 增加“同内容 authority switch 后 stale writer”的 ABA 测试；
5. 明确 ready Generation 的 route 能否接收 Production request；若只允许预发布，request admission
   必须要求 active。

### S2-7 — F7 本轮未发现新阻塞

[`kernel.clj`](../src/ca/jhuo/cordure/kernel.clj) 的 `:generation/activated` evolution 已在增加 Fence 前：

- 撤销该 Generation 的旧 active Grants；
- 删除同 Generation 的 stale Broker route borrower；
- 拒绝携带 unfinished Intent 的 re-activation。

完整 CI 中 retained + old Production Grant 回归通过。本轮没有构造出新的 F7 反例，因此 F7 可继续
标为“本地关闭”，但它不改变 F1–F6 和 R9 的状态。

## 4. F1–F7 与 R0–R9 重新判定

### F1–F7

| Finding | 判定 | 原因 |
|---|---|---|
| F1 | **重新打开 / P0** | shadow physical Lease 可生成合法特殊 Intent 并删除受害效果 |
| F2 | **重新打开 / P0** | production hard gate 拒绝物理 release；missing Adapter 无 durable 收敛 |
| F3 | **重新打开 / P1** | 物理 release plan 的全局 ranking 增加 |
| F4 | **重新打开 / P1** | `A → B → A` desired 顺序丢失；effect oracle 循环依赖 Kernel 输出 |
| F5 | **重新打开 / P1** | Program/Build/Catalog 可错配；Host verifier 未建立可信 admission |
| F6 | **重新打开 / P1** | Route content Root 未包含 authority revision，存在 ABA/lost update |
| F7 | 本地关闭 | re-activate 会撤销旧 Fence authority；本轮无新反例 |

### R0–R9

| Gate | 本轮判定 | 依据 |
|---|---|---|
| R0 | **重新打开 / P0** | F1 特权效果 provenance 仍可绕过 |
| R1 | **重新打开 / P0** | F2 生产 release admission 与非 Adapter 失败不闭合 |
| R2 | **重新打开 / P1** | Lease provenance、Build closure、Route revision 关系不变量缺失 |
| R3 | 本轮未发现新 blocker | raw host handle 的既有证据不变 |
| R4 | **重新打开 / P1** | F5 Catalog/Runtime/Build 的可信解释链未闭合 |
| R5 | **重新打开 / P1** | F6 Broker CAS 存在 authority ABA |
| R6 | **重新打开 / P1** | F3 生产 ranking 反例与 finite-exit admission 失败 |
| R7 | **重新打开 / P1** | F4 fresh-process desired 与独立 canonical oracle 未成立 |
| R8 | 本轮未发现新 blocker | 既有 Candidate/Secret 本地证据不变 |
| R9 | **Pending / EXT** | 目标环境 L3 与独立 L5 尚未完成 |

当前证明材料中的 E1、E3、E5、E6、E7 以及 L11、L12 不能维持“已关闭”或无已知反例的表述。
M4、M6 也应重新降级，直到本报告反例被回归测试稳定阻断。

## 5. 建议修复顺序

```text
S2-1 物理 Lease acquisition provenance
  → S2-2 production release finite exit / durable dispatch failure
  → S2-3 全局 ranking
  → S2-5 Program/Build/Catalog trusted closure
  → S2-6 Broker route revision CAS
  → S2-4 ordered desired pointer + independent effect oracle
  → 文档重新定级
  → R9 目标环境与独立 L5
```

优先级理由：S2-1 能产生越权外部效果；S2-2 会使生产资源无法释放；其余问题主要否定证明和
convergence/linearizability 声明，但当前反例中尚未观察到新的直接外部破坏。

## 6. 统一退出门

每项修复必须同时满足：

1. 先加入能在当前未提交工作树上失败的最小回归；
2. 回归必须走公开 command 或真实 `start-runtime!`，不能只调用 helper/pure function；
3. 非法请求在 Journal append 和外部 effect 前拒绝，且 state、offset、Root、Adapter 均不改变；
4. 物理效果对象必须具有 Receipt/Intent/Generation/Runtime Artifact 的可信 provenance；
5. 每个生产 pending obligation 在 hard progress gate 下具有 finite exit；
6. 每个内部 spawn transition 的全局 ranking 严格下降；
7. fresh-process 测试销毁旧 harness、Coordinator、Journal 对象、Supervisor、Adapter 和所有 atom；
8. canonical expected value 不得调用被测 Kernel observable 构造；
9. CAS 测试覆盖 ABA、相同内容不同 authority、stale fence 和并发重算；
10. 修复后同步更新 follow-up、证明义务、refinement 论证和实施状态，不能只增加测试数量。

建议至少新增以下回归：

- `shadow-physical-lease-cannot-authorize-release-effect`
- `physical-lease-requires-acquisition-receipt-provenance`
- `production-progress-gate-admits-physical-generation-release`
- `missing-adapter-converges-to-durable-manual`
- `physical-generation-release-strictly-decreases-global-ranking`
- `desired-root-aba-survives-fresh-process`
- `canonical-effect-oracle-does-not-copy-kernel-observable`
- `build-catalog-must-match-registered-program`
- `unadmitted-build-cannot-trigger-host-resolution`
- `broker-authority-aba-conflicts-on-stale-revision`

## 7. 本次实际验证

| 检查 | 本轮结果 |
|---|---|
| `clojure -T:build ci` | 136 tests、1328 assertions；0 failure / 0 error；JAR 构建成功 |
| `clj-kondo --lint src test reference-paper-model/src` | 0 error / 0 warning |
| `git diff --check` | 通过 |
| F1 shadow Lease effect 反例 | 稳定复现；受害 Adapter operation 被删除，Kernel State 仍 valid |
| production physical release gate | 稳定复现；`:progress/missing-finite-exit`，未 append plan |
| missing Adapter release | 稳定复现；首次和 resume 均抛错，状态不推进 |
| physical release global ranking | 稳定复现；`[4 1 0 0 0] → [4 3 1 0 0]` |
| desired Root ABA | 稳定复现；`A → B → A` 后 fresh harness 恢复 B |
| Program/Catalog cross-build | 稳定复现；mismatched Build/Generation 被接受且 State valid |
| Broker authority ABA | 稳定复现；相同 Root ID 使 stale Gen1 writer 覆盖 Gen2 route |

用户报告的 soak 100 和 chaos 100 本轮未独立重跑。即使接受其结果，它们也只支持所采样轨迹；
上述确定性反例已经足以否定 F1–F6 的全称关闭声明。

## 8. 最终判定

本轮修改显著改善了原始反例的直接路径，尤其是特殊 kind 拒绝、release failure result 的 Manual
状态机、retained re-activation 和基础 content ID 重算。但可信性缺口已经转移到上游 provenance、
生产 hard-gate 组合、版本 ABA 和 oracle 独立性。

正式结论为：

> **F1–F6 尚未本地关闭，F7 可维持本地关闭；当前不应提交“仅 R9 pending”的状态文档，也不能
> 宣称已经达到论文同等效果或能够作为论文内核的已验证替代。**
