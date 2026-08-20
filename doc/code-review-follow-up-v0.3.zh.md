# Cordure v0.3 修复后代码复核报告

状态：**基线复核未通过；F1–F7 已在后续实现中本地关闭，R9 仍 pending**
复核日期：2026-08-16
代码基线：`1a3d988`（`Initial Cordure implementation with v0.3 remediation`）
适用合同：`:cordure/equivalence-v0.3`

上游材料：

- [架构设计 v0.2](code-as-data-architecture-v0.2.zh.md)
- [论文同等效果计划 v0.3](code-as-data-equivalent-effects-plan-v0.3.zh.md)
- [论文原文](paper.pdf)
- [证明义务 v0.3](proof-obligations-v0.3.zh.md)
- [Refinement 论证 v0.3](refinement-argument-v0.3.zh.md)
- [上一轮修复任务](code-review-remediation-tasks-v0.3.zh.md)
- [实施状态 v0.3](implementation-status-v0.3.zh.md)

> 本文记录上一轮修复完成后的再次代码复核。它不要求函数式新内核逐条继承论文的全部
> 形式化定理，而是按照项目已经约定的“同等效果”目标，检查论文证明过程所依赖的安全、
> 恢复、进展和可观察等价条件是否真实落入生产路径。

## 1. 结论

当前实现尚不能被判定为达到论文同等效果，也不能代替论文内核设计。

本轮确认正常路径、持久化路径和本地验证工具均有明显完善；完整 CI、静态检查和 100 次
soak 也全部通过。但是，复核同时构造出了两个 P0 级可执行反例，以及五类会使关键证明
义务失效的 P1 缺口：

1. 调用者可以伪造特殊 Intent，并借 `:lease/release` 路径执行未经工作流授权的恢复效果；
2. Generation release 在依赖 Lease 失败后无法收敛到 durable Manual，Supervisor 重试也不能
   推进；
3. 生产 Kernel 接受调用者控制的 work budget，合法 transition 会使声称的良基 ranking 增大；
4. Refinement harness 的 desired state 只存在于进程内 atom，真正新进程恢复会丢失目标；
5. Catalog、Broker Route 的内容身份可被调用者声明值替代，可信路径没有闭合；
6. Kernel `decide` 会通过 `requiring-resolve` 接触宿主运行时，不满足纯决定函数边界；
7. retained Generation 携带旧 Production Grant 时不能合法 re-activate。

因此，上一轮修复文档中的“R0–R8 本地代码关闭”状态声明已经失效。本文在这些反例关闭前
优先于该历史状态；项目对外定位应恢复为：

> 面向论文同等效果的实现原型；尚未成为已验证的替代内核。

## 2. 复核方法与证据边界

本轮采用以下判定原则：

- 以架构约束、E1–E9、I1–I24 和生产公开 command 为准，不以 helper 的预期用法替代边界校验；
- 绿色测试是必要证据，但一个可执行反例足以推翻对应的全称安全或进展声明；
- crash/restart 必须使用新建的进程内对象，不能依赖旧 harness 中仍存活的 atom；
- content-addressed identity 必须由接收方从内容重新计算，不能信任调用者提交的 ID；
- 抽象 explorer 的性质只有在建立到生产 Kernel transition 的 refinement 后，才能升级生产证据；
- 未执行目标环境验收和独立 L5 review 的部分继续标为 pending。

本轮尝试查找仓库要求的 `$consult-expert` 能力，但当前会话没有提供该 skill/tool，因此本文
不是独立 L5 审查结论。

## 3. 发现详情

### F1 — P0：特殊 Intent 的权限由调用者可伪造字段决定

#### 证据

相关路径：

- [`kernel.clj:50`](../src/ca/jhuo/cordure/kernel.clj#L50) 定义特殊 Intent kinds；
- [`kernel.clj:56`](../src/ca/jhuo/cordure/kernel.clj#L56) 对特殊 Intent 放宽 Generation admission；
- [`kernel.clj:908`](../src/ca/jhuo/cordure/kernel.clj#L908) 的通用 `:intent/create` 接受调用者提供的
  `:intent/kind`；
- [`kernel.clj:971`](../src/ca/jhuo/cordure/kernel.clj#L971) 的 `:intent/dispatch` 在
  `:lease/release` 分支没有执行普通 Grant 授权检查；
- [`dispatcher.clj:50`](../src/ca/jhuo/cordure/dispatcher.clj#L50) 和
  [`dispatcher.clj:124`](../src/ca/jhuo/cordure/dispatcher.clj#L124) 会据此直接调用 recovery handler。

通过公开 command 在 draining Generation 中创建伪造的 `:lease/release` Intent，并在 payload 中
放入指向受害 idempotency key 的 Recovery Token，实际结果为：

```clojure
{:generation :draining
 :forged-status :pending
 :before (victim-key)}

{:receipt {:status :succeeded
           :result {:status :recovered
                    :recovery/id :attacker}}
 :after nil
 :lease-state :release-succeeded}
```

这条轨迹不要求存在对应 generation-release workflow，却删除了此前的外部操作，并将共享 Lease
标为 `:release-succeeded`。因此，`:intent/kind` 事实上成为调用者可声明的权限标签。

#### 违反的目标

- E1：公开 command 不能越过授权边界产生 Production effect；
- E5：恢复必须由持久化且可验证的 Recovery Token 与所有权关系驱动；
- I6、I15、I17：Intent、Lease、borrower、workflow 和 Generation 的闭包不成立；
- R0 的“特殊 intent 使用独立 admission 规则”没有在统一公开入口上实现。

#### 必须修复

1. 通用 `:intent/create` 必须拒绝所有特殊 kinds；
2. acquire/release/compensation/recovery Intent 只能由专用 workflow command 在同一原子事件批次中生成；
3. create 和 dispatch 都必须核验 workflow ID、parent borrower、Lease、Recovery Token、Catalog、
   handler/version、Fence 与 operation；
4. 不得仅凭 `:intent/kind` 选择特权 dispatcher 分支；
5. 为全部特殊 kinds、Candidate/Production domains 和生命周期状态添加直接公开 command 的负向测试。

### F2 — P0：Generation release 失败后不能收敛到 durable Manual

#### 证据

[`lifecycle.clj:215`](../src/ca/jhuo/cordure/lifecycle.clj#L215) 会按物理 Lease 顺序创建并 dispatch
release Intent；[`kernel.clj:971`](../src/ca/jhuo/cordure/kernel.clj#L971) 又要求 predecessor 已完成。
当 dependent Lease 的 recovery 首先失败后，恢复逻辑跳过该 failed Intent，再尝试 pending 的 base
Lease，于是稳定地触发 release-order 错误。

两层依赖 Lease、dependent recovery 被强制失败时的结果为：

```clojure
{:first-result {:error/type :generation/release-order
                :lease/id :fail-base
                :unfinished #{:fail-dependent}}
 :after-first {:generation :release-planned
               :workflow :in-progress
               :leases {:fail-base :releasing
                        :fail-dependent :release-failed}}
 :supervisor-error :generation/release-order
 :final {:generation :release-planned
         :workflow :in-progress}}
```

Supervisor 只能报告错误，不能将 workflow 转换为可持久恢复的 Manual 状态，也不能推进剩余 DAG。

另一个相关反例是：带 active Production Grant 的 Generation 执行 manual finalize 时，
[`kernel.clj:1909`](../src/ca/jhuo/cordure/kernel.clj#L1909) 只在 `:released` 分支终结 authority；
manual 分支保留 active Grant，随后被 invariant 拒绝：

```clojure
{:planned :release-planned
 :result {:error/type :kernel/invariant-violation
          :command/type :generation/release-finalize
          :errors [{:invariant :grant/manifest-closure
                    :grant/id :manual-grant}]}
 :unchanged? true}
```

#### 违反的目标

- E3、E4：失败与重启不能恢复到一致、可推进的 release 状态；
- E6：workflow 存在不可自动推进、也不可 durable Manual 接管的非终止状态；
- I5、I15、I16：release DAG、authority 和 terminal state 的关系没有闭合；
- R1 的“失败收敛到 released 或 manual-reconciliation”退出门未满足。

#### 必须修复

1. 某节点 recovery 最终失败时，原子标记其依赖后继为 blocked/skipped，并将 workflow 转换为
   `:manual-reconciliation`，或持久化一个有上界的 retry obligation；
2. 未解决的物理资源必须继续保留 owner/borrower，不能提前释放所有权；
3. manual finalize 必须同步 revoke/terminalize 不再合法的 Grants；
4. 增加 durable Manual resolution command，明确 retry、confirm-external-state 和 abandon 的权限及后果；
5. 对 DAG 每一层失败、active Grant、进程重启和重复 Supervisor 扫描做回归测试。

### F3 — P1：生产 Progress ranking 不是良基下降量

#### 证据

[`kernel.clj:784`](../src/ca/jhuo/cordure/kernel.clj#L784)、
[`kernel.clj:839`](../src/ca/jhuo/cordure/kernel.clj#L839) 和
[`kernel.clj:932`](../src/ca/jhuo/cordure/kernel.clj#L932) 接受调用者提供的 `:work-budget`。
创建 Intent 时父记录的 remaining 最多减少 2，但新子项至少贡献 1。合法 command 可以得到：

```clojure
{:ranking-before [2 2 2 0 0]
 :ranking-after  [3 3 3 0 0]
 :compare 1
 :workflow-before [1 0 0]
 :workflow-after  [1 1 0]
 :progress-errors []}
```

[`progress.clj:120`](../src/ca/jhuo/cordure/progress.clj#L120) 只检查 budget 为正、remaining 不超过
budget 以及 handler key 非空，没有证明子 obligation 的总势能严格小于被消费的父势能。抽象 explorer
中的 child-budget 约束也没有 refinement 到该生产 transition。

#### 必须修复

- budget 由可信 workflow grammar 内部导出，不接受调用者任意指定；
- 每个 spawn transition 必须验证 `sum(child potentials) < consumed parent potential`；
- handler 必须在 pinned runtime registry 中真实存在，而不只是 key 非空；
- 对生产 transition 做 differential ranking assertion，并加入最小 budget、分支 DAG 和恶意 budget 测试。

### F4 — P1：Refinement 在真正新进程中丢失 desired state

#### 证据

[`refinement.clj:84`](../src/ca/jhuo/cordure/refinement.clj#L84) 附近的 harness 将 desired state 放在
进程内 atom 中；其 restart 操作只替换 Coordinator，仍复用该 atom。关闭旧 harness、从文件 Journal
创建全新 harness，再提交 provider change 后，观察结果为：

```clojure
{:before-restart #{:api :db1}
 :after-new-harness #{:db2}
 :paper-model #{:api :db2}}
```

此外，[`equivalence.clj:90`](../src/ca/jhuo/cordure/equivalence.clj#L90) 的 `spec-observe` 与
`kernel-spec-observe` 读取的 `:spec/state`、`:spec/desired-boundary` 没有生产写入路径；Intent、Receipt、
Lease、Manual 和外部 Workspace 状态也未进入 `p-equivalent?` 的共同可观察面。因此，现有 equivalence
测试可能在真实 boundary 已分歧时仍通过。

#### 必须修复

1. 从 active registered Program、Kernel Journal 或显式持久化的 desired root 重建目标组件；
2. fresh-process 测试必须销毁旧 Coordinator、harness atom、Supervisor 和 Adapter，再提交后续配置事件；
3. 扩展 canonical observable，纳入真实 Root、boundary observation、Intent/Receipt、Lease 和 Manual；
4. 建立 mutation corpus，确保每类已知错误都会使 `p-equivalent?` 失败。

### F5 — P1：Catalog 身份可伪造，且纯 Kernel 依赖宿主解析

#### 证据

[`program.clj:157`](../src/ca/jhuo/cordure/program.clj#L157) 与
[`catalog_runtime.clj:8`](../src/ca/jhuo/cordure/catalog_runtime.clj#L8) 优先接受已有
`:catalog/id`，没有无条件从去除 ID 后的内容重算并比对。两个内容不同的 Catalog 可使用相同声明 ID：

```clojure
{:same-catalog-id? true
 :claimed-id "catalog:sha256:forged"
 :actual-a "catalog:sha256:b193..."
 :actual-b "catalog:sha256:b9ff..."
 :different-runtime-artifacts? true}
```

[`recovery.clj:14`](../src/ca/jhuo/cordure/recovery.clj#L14) 仍接受只有 Catalog ID 字符串的 registry
兼容路径，不能把恢复绑定到唯一 runtime artifact。更重要的是，
[`catalog_runtime.clj:79`](../src/ca/jhuo/cordure/catalog_runtime.clj#L79) 会执行 `requiring-resolve`；
该检查从 Kernel build/register 的 `decide` 路径可达，使所谓纯决定函数能够加载宿主 namespace 并执行
加载期代码。

#### 必须修复

- Catalog ID 始终从规范化内容重算，声明 ID 不匹配时在 append 前拒绝；
- Recovery Token 和 registry 同时 pin Catalog ID 与 runtime artifact ID；
- 生产路径移除 bare Catalog-ID registry overload；
- 将 namespace/handler 解析移出 `decide`，纯 Kernel 只消费内容寻址、已验证的描述或 verification receipt。

### F6 — P1：Broker Route root 不是内容身份，也没有完整 Fence 约束

#### 证据

[`kernel.clj:1365`](../src/ca/jhuo/cordure/kernel.clj#L1365) 的 `:broker/publish-route` 只比较
expected/root ID，没有从 `routes` 重新计算 root；helper 会生成正确 hash，但公开 command 可绕过 helper。
同一个伪造 ID 能连续代表不同内容：

```clojure
{:accepted-root "root:sha256:constant"
 :actual-content-root "root:sha256:436bace9..."
 :routes {:b {:lease/id :route-b}}}
```

request admission 主要检查状态/readiness，没有把 route 解析结果完整 pin 到 Generation/Activation Fence。
因此当前 CAS 比较的是调用者声明字符串，而不是内容 CAS。

#### 必须修复

- public command 必须规范化 routes、重算 root ID 并拒绝 mismatch；
- route record 必须 pin type/schema/content identity、Generation、Activation 与 Fence；
- invariant 必须重新计算 route root 并检查所有引用闭包；
- 增加 direct-command、同 ID 不同内容、并发 expected-root 和 stale-fence 测试。

### F7 — P1：retained Generation 携带旧 Grant 时无法 re-activate

#### 证据

[`kernel.clj:522`](../src/ca/jhuo/cordure/kernel.clj#L522) 的 activation 会增加 Fence；
[`kernel.clj:1817`](../src/ca/jhuo/cordure/kernel.clj#L1817) 只撤销 Candidate Grants。retained
Generation 中的旧 active Production Grant 保留旧 Fence，随后被 grant/manifest invariant 拒绝：

```clojure
{:old-status :retained
 :old-grant {:status :active :fence 1}
 :reactivate {:error/type :kernel/invariant-violation
              :invariant :grant/manifest-closure}
 :state-unchanged? true}
```

这使设计中用于 rollback 的 retained Generation 在曾经接收 Production authority 后不可恢复。

#### 必须修复

- drain/retain 时在无子效果后终结旧 Grants；或
- re-activate 时原子撤销/版本化旧 Grants，并要求新 Fence 下重新授权；
- 增加带旧 Grant、Receipt、pending/terminal Intent 的 rollback 回归矩阵。

## 4. R0–R9 重新判定

| Gate | 本轮判定 | 依据 |
|---|---|---|
| R0 | **重新打开 / P0** | 特殊 Intent 可伪造并执行越权 recovery effect |
| R1 | **重新打开 / P0** | release failure 无法收敛到 durable Manual；manual finalize 与 Grant 冲突 |
| R2 | **部分完成，重新打开 / P1** | Broker root/Fence 与 lifecycle 关系不变量未闭合 |
| R3 | 本轮未发现新 blocker | raw host handle 的既有本地证据保留；不等于 L5 已通过 |
| R4 | **重新打开 / P1** | Catalog ID 可伪造，runtime artifact 未完整 pin，`decide` 不纯 |
| R5 | **重新打开 / P1** | Broker CAS 不具备真实 content identity 与完整 Fence |
| R6 | **重新打开 / P1** | 生产 ranking 可增加，抽象 explorer 未 refinement 到生产路径 |
| R7 | **重新打开 / P1** | fresh-process desired state 丢失，可观察等价面不充分 |
| R8 | 本轮未发现新 blocker | 兼容 API 的既有本地证据保留；依赖 R4 的可信路径修复 |
| R9 | **Pending / EXT** | 目标环境 L3 和独立 L5 均未完成 |

相应地，当前材料中的 M4、M6 以及 E1、E3、E5、E6、E7 不能继续标为已关闭或已证明；应改为
“存在已知反例”，直到修复、回归和证明文档同步完成。

## 5. 建议修复顺序与统一退出门

建议按以下顺序处理，先阻断可产生外部效果的越权路径，再修复进展和证明基础：

```text
F1 特殊 Intent 权限闭合
  → F2 Release/Manual 状态机闭合
  → F7 Retain/Re-activate authority 闭合
  → F3 生产 ranking 与调度预算
  → F4 fresh-process refinement 与 observable
  → F5 Catalog identity / pure decide
  → F6 Broker content CAS / Fence
  → 文档重新定级、R9 目标环境与独立复核
```

所有发现统一采用以下退出门：

1. 先提交能在基线 `1a3d988` 上稳定失败的最小回归；
2. 修复落在公开 command、统一 invariant 和 effect 前复核点，不能只保护 helper；
3. 非法输入在 Journal append 与外部 effect 前拒绝，state、offset、Root 和 Adapter 均不改变；
4. crash 测试真正新建所有进程内对象，并覆盖 crash-before/after 每个持久化边界；
5. 每个安全声明至少包含 direct-command、stale token/fence、重放和并发交错测试；
6. 修复后同步更新证明义务、Refinement 论证、实施状态和上一轮任务状态；
7. 只有生产 transition 的可执行证据与抽象模型建立明确映射后，才能升级 L4；
8. R9 必须使用真实 Journal、RootStore、Catalog artifact、四类 Adapter、OS 隔离探针、1000 次
   chaos、性能基线及独立 L5 review，不能由本地单元测试替代。

## 6. 本次实际验证

| 检查 | 结果 |
|---|---|
| `clojure -T:build ci` | 126 tests、1244 assertions；0 failure / 0 error；JAR 构建成功 |
| `clj-kondo --lint src test reference-paper-model/src` | 0 error / 0 warning |
| `clojure -M -m ca.jhuo.cordure.validation soak 100` | 通过；最终 obligations、borrowers、manual 均为 0 |
| soak report ID | `validation-report:sha256:e33839db83f0cfaff814b5b0b008ff67538b30cf0719a6a1c0218d49931c03a2` |
| `validation evidence doc/deployment-evidence-template-v0.3.edn` | 按预期 exit 2；目标环境证据尚缺 |
| chaos 1000 | 本轮未重跑；仓库记录耗时约 2.8 小时，且不能消除上述确定性反例 |
| 独立 L5 | 未执行；当前会话无 `$consult-expert` 能力 |

绿色 CI 与 soak 说明已有测试覆盖的正常轨迹稳定，但不改变本报告的失败结论。F1–F7 都是确定性、
可构造的语义反例；在它们被关闭前，增加随机运行次数不能提供论文同等效果的证据。

## 7. 最终判定

函数式重构方向本身可继续推进，且当前代码已经具备足够清晰的 Kernel/Journal/Root/Adapter
分层，可以承载后续修复。但就本次基线而言，权限标签仍可伪造、失败恢复不能收敛、生产进展量
并非良基下降、内容身份与真实重启 refinement 也未闭合。

因此，对基线 `1a3d988` 的正式结论是：**修复验收未通过，不能宣称达到论文同等效果，不能作为
论文内核设计的已验证替代品。** 后续状态以第 8 节为准。

## 8. 后续修复实施记录（2026-08-16）

本节记录对上述基线反例的后续实现结果，不改写第 1–7 节所描述的历史复核事实。

| 发现 | 本地状态 | 生产路径修复 | 回归证据 |
|---|---|---|---|
| F1 | 已关闭 | 通用 `intent/create` 拒绝全部特殊 kind；create、dispatch 与 Dispatcher effect 前均核验 workflow、borrower、Lease、Token、Catalog、Fence 和 operation | 公开伪造特殊 Intent、独立 Lease token 派生、特殊 workflow 负向测试 |
| F2 | 已关闭 | release 失败原子转入 durable Manual；保留未解决 owner/borrower；新增 retry、confirm-external-state、abandon resolution；manual finalize 同步终结 authority | 两层 DAG 失败、重复 Supervisor、durable retry、active Grant 回归 |
| F3 | 已关闭 | work budget 与 workflow handler/version 由 Kernel grammar 导出；caller control 字段 pre-append 拒绝；Command/Outbox/Intent spawn 消耗父势能 | 恶意百万 budget、生产 ranking differential、分支/最小预算测试 |
| F4 | 已关闭 | desired components 以内容寻址记录写入 Journal，新 harness 仅从 Journal 重建；`p-equivalent?` 纳入 Root、Intent、Receipt、Lease、Manual 和 Receipt boundary observation | 全新 harness 后继续 provider change；六类 observable mutation corpus |
| F5 | 已关闭 | Catalog ID 无条件从内容重算；Recovery registry 必须使用 runtime artifact，Token 同时 pin Catalog/runtime ID；宿主 namespace 解析移出 `kernel/decide` | forged Catalog、bare registry、missing namespace 的 pure-decide/host-boundary differential |
| F6 | 已关闭 | public Broker command 规范化 routes 并重算 `:broker/routes` Root；派生 Lease 集并 pin type/schema/Generation/Activation/Catalog/Fence；invariant 重算全部关系 | forged root、同 ID 不同内容、stale fence/type、CAS concurrency |
| F7 | 已关闭 | retained Generation re-activate 时原子撤销旧 fence Grants，并移除同 Generation 的 stale Broker route authority | retained + old Production Grant 重新激活回归 |

本地关闭不等于独立 L5 或目标环境 L3。R9 仍要求真实 Journal/RootStore/Catalog artifact、四类
Adapter、OS 隔离探针、目标环境 chaos/性能证据和未参与实现者的独立复核。在 R9 完成前，发布
定位仍是“面向论文同等效果的实现原型”。

后续本地验证：`clojure -T:build ci` 为 136 tests、1328 assertions、0 failure / 0 error 并成功
构建 JAR；`clj-kondo` 为 0 error / 0 warning；soak 100 的 `valid-state?`、`quiescent?` 均为 true，
最终 obligation、borrower、manual、pending Intent 均为 0（report
`validation-report:sha256:9d40582a4fdfc2ad1a6818c3a28cdf4c6db7427427919330c8c59e011744bbcd`）。
chaos 100（seed `20260816`）也以 `valid-state? true`、`quiescent? true` 和零遗留 obligation/
borrower/manual/pending Intent 结束（report
`validation-report:sha256:e1d4db3ef456900ec5685a2855b1ed101ef5ccc2d1c4114b3e50888c3c182328`）。
