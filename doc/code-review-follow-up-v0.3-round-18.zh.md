# Cordure v0.3 第十八次修复后代码复核报告

状态：**未通过。第十七次报告要求的十四条命名反例全部通过，完整 CI、JAR、lint、
soak 100 和 chaos 100 也继续通过；但是相邻状态空间存在四个 P0 确定性反例、一个
P1 设计缺口和一个 P2 证据错误。S17-1、S17-2、S17-3、S17-8 的整体性质被重新打开；
S17-4 只能保留为“当前内建 Adapter 的窄义条件化关闭”。R9 目标环境验收和未参与
实现者 L5 仍 pending，但已不是当前唯一阻塞项。**

复核日期：2026-08-19

代码基线：`1a3d988` 加当前未提交工作树

适用合同：`:cordure/equivalence-v0.3`

相关材料：

- [架构设计 v0.2](code-as-data-architecture-v0.2.zh.md)
- [论文同等效果计划 v0.3](code-as-data-equivalent-effects-plan-v0.3.zh.md)
- [证明义务 v0.3](proof-obligations-v0.3.zh.md)
- [Refinement 论证 v0.3](refinement-argument-v0.3.zh.md)
- [假设账本 v0.3](assumption-ledger-v0.3.zh.md)
- [实施状态 v0.3](implementation-status-v0.3.zh.md)
- [部署验收 v0.3](deployment-acceptance-v0.3.zh.md)
- [第十七次修复后复核报告](code-review-follow-up-v0.3-round-17.zh.md)
- [修复任务 v0.3](code-review-remediation-tasks-v0.3.zh.md)

> 本文复核第十七次报告第 12 节“实施回填”及其对应代码。第十七次报告和实施记录
> 保留为历史证据；当前独立复核判定以本文为准。本文只新增复核报告，不修改源码、
> 测试或既有证明/状态文档，也不构成未参与实现者 L5 签署。

## 1. 总体结论

第十七轮实施确实关闭了报告中列出的十四条原始反例：

- failed/revoked Process 会继续保留 cleanup obligation，正常构造的 stopped Process 会要求
  completed Recovery 或 absent inspection；
- closed Run 的 authoritative Receipt/token 已能被 Supervisor 枚举为 late cleanup；
- active Command 已持久化 result target 和 delivery ID，单个 ReducerRuntime 内重复 delivery
  会使用稳定 idempotency key；
- Process Receipt admission 会检查当前内建 Adapter 所对应的 handler/version；
- linked Recovery 的 completed/Manual 会终结报告覆盖的父 Process；
- Process 注册已拒绝 `:task-ids`、`:in-flight` 和 task history；
- request event 已持久化 command witness，当前格式 replay 会重跑 `kernel/decide` 并比较
  events、reply 和 State；
- 当前格式 migration 后会执行共享 admission；
- 第十七次报告要求的十四条命名测试均通过。

因此，本文保留“第十七次报告列出的十四条原始窄义反例已经修复”这一局部结论。

但是，把检查面扩展到公开 Process 注册字段、跨对象 inspection evidence、Reducer effect
与 Kernel marker 的原子关系、completed-but-undelivered Command 的进展语义、Generation
revocation 后的 cleanup authority，以及升级前 FileJournal 后，仍可构造以下确定性反例：

1. 调用者可在 Process 注册时注入另一个 Process 的 absent inspection Receipt；真实外部对象
   仍存活的 Process 随后可以进入 stopped，并被判定为 valid、quiescent；
2. 调用者可经公开 Coordinator 直接写入 `:command/result-delivered`，在 Reducer 从未收到
   result 的情况下伪造“已交付”；同一结果也可分别作用于两个独立 ReducerRuntime；
3. `:command/completed` 会在 result delivery/late cleanup 前释放 borrower，progress 因而可在
   外部 token 尚存时报告静止；Generation revoked 与 running Run 的组合还会使 Supervisor
   漏报，随后 cleanup 又被旧 Fence 拒绝；
4. 升级前合法、hash-valid、schema-1 的 FileJournal 会在 migration 运行前被当前 reader
   静默截断为零字节；
5. Process handler/version 仍由 Kernel 根据 `:mock` 与否硬编码，没有由 trusted Catalog/
   Runtime Artifact 的 adapter contract 决定；
6. 第十七轮十四条命名 Gate 的实际断言数为 74，报告和状态文档记录为 90。

前四项分别允许物理资源失去 cleanup、业务效果被伪造或重复、系统提前宣告静止，以及
升级时丢失完整 Journal，属于发布阻断级 P0。第五项阻止 Catalog-owned grammar 和可扩展
Adapter contract 的证明闭包，属于 P1。第六项不改变运行时语义，但使证据账本不可复核，
属于 P2。

截至当前基线，项目级结论仍应限定为：

> 面向论文同等效果的实现原型；尚未成为已验证的替代内核。

## 2. 复核方法与证据边界

本轮按 MU（Minimum Update）原则审查：把实施者声明、命名测试、源码强制条件、Journal
持久化事实和外部 observation 分开处理。通过的定向测试是有效正证据，但只有能够区分
“当前命名路径成立”和“同一性质在相邻状态空间成立”的反例，才用于整体 Gate 判定。

本轮特别区分以下命题：

- “orphan path 会完整检查 absent Receipt”不等于 Process 注册不能预置另一个对象的
  `:orphan/inspection-receipt-id`，也不等于 stopped path 会重新验证完整 subject；
- “Command target 和 delivery ID 由 Kernel 固定”不等于 delivery marker 能证明 Reducer
  effect 已发生，也不等于 target 唯一绑定某个持久 AppEventLog/Root authority；
- “closed Run 的 late cleanup 可被 Supervisor 发现”不等于 completed-but-undelivered Command
  始终保留 borrower/pending，也不等于 Generation revoked、Run running 的组合会被发现；
- “migration 后重跑 `kernel/decide`”不等于 FileJournal reader 会在 migration 前无损保留旧
  schema；
- “当前 Process token 的 handler/version 被检查”不等于该映射来自 trusted Catalog contract；
- CI、soak 和 chaos 通过只约束生成器实际覆盖的轨迹，不能反驳明确构造的相邻前缀。

本轮权衡三个假设：

- H1：S17-1～S17-8 的整体性质已经闭合；
- H2：十四条命名 Gate 已关闭，但相邻合法入口、跨对象 evidence、效果提交边界和旧格式
  replay 仍有未建模缺口；
- H3：新反例全部需要破坏 Dispatcher secret、Journal checksum 或同 JVM TCB，因而只能归入
  R9/部署假设。

源码与确定性执行结果支持 H2。H3 不能解释本轮反例：Process 和 marker 反例使用公开命令；
Receipt 来自 trusted Dispatcher；late token 来自 Kernel authoritative Receipt；旧 Journal
具有正确 UTF-8、checksum、batch hash、offset、event ID 和当时合法的 schema-1 envelope，
并非损坏文件。

四个 P0 反例存在性的判断置信度约为 0.99（doxa，computed carefully）。这里不声称已经
穷尽全部状态空间，也不把本地模拟 Adapter 的正向结果外推为目标环境证据。

仓库指令要求满足条件时使用 `$consult-expert`，但当前执行环境没有提供该 skill/tool；
因此本文没有外部专家背书，不能替代 R9 或未参与实现者 L5。

## 3. 发现项

### S18-1（P0）：Process 可复用另一 subject 的 absent inspection Receipt

#### 结论

`:process/register` 只拒绝列出的若干 Kernel-owned 字段，没有使用 exact allowlist，也没有拒绝
`:orphan/inspection-receipt-id`。随后 `merge` 会保留该调用者字段。

Process 从 failed/revoked 进入 stopped 时，如果没有 completed Recovery，只检查所引用 Receipt
的结果是否为 `:absent`；这里没有重新检查 Receipt 是否 trusted/succeeded、Intent 是否为
`:entity/inspect`、Process ID、source Receipt、external-ref、operation ID 和 current authority。
最终 State invariant 也只执行相同的浅层 absent/trusted 检查。

因此，A 的可信 absent inspection Receipt 可以被预置到 B；即使 B 的真实外部对象仍存在，
B 仍能进入 stopped、释放 borrower，并通过 State validation 和 quiescence。

#### 代码证据

- `src/ca/jhuo/cordure/kernel.clj:1485-1508` 的注册 blacklist 不包含
  `:orphan/inspection-receipt-id`，`merge` 保留调用者字段；
- `src/ca/jhuo/cordure/kernel.clj:1510-1537` 有完整的同 subject inspection predicate，但只在
  显式进入 orphaned 时调用；
- `src/ca/jhuo/cordure/kernel.clj:1593-1603` 的 stopped guard 只读取 Receipt 中的
  `:inspection/status`；
- `src/ca/jhuo/cordure/kernel.clj:5122-5136` 的 terminal evidence invariant 同样没有重验
  完整 subject。

#### 确定性反例

1. 通过 trusted Dispatcher 启动 Process A；
2. 从模拟外部系统移除 A，并执行可信 inspection，得到 A 的 absent Receipt；
3. 注册并启动 Process B，在注册 payload 中预置 A 的
   `:orphan/inspection-receipt-id`；
4. 保持 B 的真实 external object 存活，依次把 B 改为 failed 和 stopped。

结果：

```clojure
{:process/id :s18-b-process
 :status :stopped
 :inspection/receipt-id "receipt:sha256:..." ; 属于 A
 :external-ref "s18-b"                       ; B 仍真实存在
 :borrower :released
 :pending []
 :quiescent true
 :valid true}
```

#### 必须修复

1. `:process/register` 改用 exact public grammar；所有 provenance、inspection、Recovery、task、
   workflow 和状态字段必须由 Kernel 覆盖或在 append 前拒绝；
2. 抽取一个唯一的 `completed Recovery / exact absent inspection` predicate，由状态转移、
   State invariant、独立 fold 和 Supervisor 共同使用；
3. stopped path 必须验证与 orphan path 相同的 Process ID、external-ref、source Receipt、Intent、
   operation、authority 和 current Fence；
4. 增加跨 Process、跨 owner、跨 Generation、跨 Fence 的 absent Receipt 复用反例。

### S18-2（P0）：公开 delivery marker 可伪造 Reducer effect，且不能全局 consume-once

#### 结论

`coordinator/submit-command!` 对多种 trusted/internal command 做了入口封锁，但没有封锁
`:command/result-delivered`。Kernel 对该命令只验证 Command 已 completed、delivery ID 与
Receipt provenance 匹配，然后持久化 marker；它没有任何来自 Reducer/AppEventLog 的可信
Receipt、Root commitment 或效果完成证明。

应用层的实际顺序是“先调用 Reducer，再写 Kernel marker”。因此：

- 调用者可以绕过 Reducer，直接公开提交合法 marker；
- Reducer effect 成功而 marker append 崩溃时，恢复边界没有 Kernel-owned reservation；
- idempotency 只在传入的单个 AppEventLog 内生效；两个独立 ReducerRuntime 使用各自日志时，
  同一个 delivery 可以在两侧各执行一次；
- result target 只绑定 run、command、domain、writer schema/fence，没有绑定 durable
  AppEventLog、Reducer registration、Root store 或其 authority identity。

#### 代码证据

- `src/ca/jhuo/cordure/coordinator.clj:447-504` 没有把
  `:command/result-delivered` 收入 trusted ingress；
- `src/ca/jhuo/cordure/kernel.clj:2764-2790` 只验证 marker 的 target/Receipt 字段；
- `src/ca/jhuo/cordure/application.clj:59-63` 的 target preimage 没有 application runtime/log/root
  identity；
- `src/ca/jhuo/cordure/application.clj:192-211` 先执行 Reducer，再提交 marker；
- `src/ca/jhuo/cordure/reducer.clj:257-305` 的重复检测只搜索当前 runtime 的 AppEventLog；
- `src/ca/jhuo/cordure/equivalence.clj` 的独立 oracle 重建 Kernel marker，但没有独立观察真实
  Reducer AppEventLog/Root 是否已发生对应 transition。

#### 确定性反例 A：伪造完成

在 active Command 已 completed、尚未 delivery 时，直接公开提交：

```clojure
{:command/type :command/result-delivered
 :command/id command-id
 :delivery/id pinned-delivery-id
 :receipt/id authoritative-receipt-id}
```

再完成 Run。结果为：

```clojure
{:application/deliveries []
 :kernel/delivery {:delivery/id "delivery:sha256:..."
                   :receipt/id "receipt:sha256:..."}
 :pending []
 :quiescent true
 :valid true}
```

业务状态没有收到结果，但 Kernel 已把它视为已交付。

#### 确定性反例 B：跨 Runtime 重复效果

把相同 domain、Reducer、plan 和 writer fence 注册到两个具有独立 AppEventLog/Root store 的
ReducerRuntime，分别调用一次 `deliver-command-result!`：

```clojure
{:runtime-a/duplicate? nil
 :runtime-b/duplicate? nil
 :runtime-a/root [:s17-active-command]
 :runtime-b/root [:s17-active-command]}
```

两套业务状态都执行了同一 result。Kernel marker 不能提供跨 runtime 的 consume-once authority。

#### 必须修复

1. 将 delivery 变成 Kernel-owned、trusted ingress 的
   `reserve -> external/reducer effect -> terminal Receipt` 协议；
2. public API 必须在 append 前拒绝 delivery marker，只有持有 Dispatcher/Application capability
   的入口可以提交 terminal evidence；
3. delivery target 必须绑定 durable AppEventLog/Root authority identity、domain registration、
   writer schema/fence 和 Receipt subject；
4. Adapter/Reducer 调用前消费或持久化全局 reservation，不能只依赖某个 runtime 的本地日志；
5. 独立 oracle 必须核对 Journal、Kernel marker 和真实 AppEventLog/Root 三侧；
6. 增加伪造 marker、effect/marker 全崩溃前缀和双 Runtime 重复投递 Gate。

### S18-3（P0）：completed-but-undelivered Command 不属于进展义务，revoked Generation 可阻断 cleanup

#### 结论

`:command/completed` fold 会立即把 Command borrower 改为 released，而
`progress/pending-obligations` 只统计 pending/dispatched Command。这与架构文档 18.3 节规定的
顺序相反：设计要求 Reducer 接收 result 后才删除 Command borrower。

所以，Command 已获得可能携带外部资源的 authoritative Receipt/token、但尚未交付或 cleanup
时，系统可以同时得到 `pending=[]`、`quiescent=true` 和 `valid=true`。

还有一个相邻 authority/liveness 断点：

- `application/deliver-command-result!` 在 Generation revoked 时把结果视为 late，即使 Run 仍
  running；
- Supervisor 的 `:late-cleanups` 只枚举 Run 已非 running 的 Command，不检查 Generation revoked；
- 等 Run 后续关闭，Recovery admission 又要求 token Fence 等于 Generation current Fence；
  revocation 已递增 Fence，原 authoritative cleanup token 因而被判定
  `:recovery/token-fence-stale`；
- Supervisor 捕获异常后只在本次 report 中追加 `:manual`，没有 durable Recovery/Command
  Manual、borrower 或 pending obligation。

#### 代码与设计证据

- `src/ca/jhuo/cordure/kernel.clj:4277-4282` 在 command completed 时立即释放 borrower；
- `src/ca/jhuo/cordure/progress.clj:11-18` 不统计 completed-but-undelivered Command；
- `src/ca/jhuo/cordure/supervisor.clj:121-144` 只在 Run 非 running 时枚举 late cleanup；
- `src/ca/jhuo/cordure/application.clj:175-179` 在 Generation revoked 时走 late path；
- `src/ca/jhuo/cordure/kernel.clj:1220-1262` 要求 cleanup token 使用 current Generation Fence；
- `doc/code-as-data-architecture-v0.2.zh.md:1859-1870` 明确要求先让 Reducer 接收 result，再删除
  Command borrower。

#### 确定性反例 A：提前静止

```clojure
{:external #{:s16-late-token}
 :late-cleanups [{:run/id :s16-late-run
                  :command/id :s16-late-command}]
 :borrower :released
 :pending []
 :quiescent true
 :recovery/id nil}
```

Supervisor 可以枚举该对象，不代表 progress/ranking 已把它作为 durable obligation。

#### 确定性反例 B：revoked Generation 的 authority dead end

在 Run 仍 running 时 revoke Generation：

```clojure
{:supervisor/late-cleanups []
 :direct-delivery/error :recovery/token-fence-stale}
```

随后关闭 Run 并调用 Supervisor：

```clojure
{:external #{:s18-token}
 :recovery/id nil
 :pending []
 :quiescent true
 :valid true
 :supervisor/report-manual [{:kind :late-command-cleanup ...}]}
```

report 中的瞬时错误没有形成 durable Manual，也不能驱动重启后的有限收敛。

#### 必须修复

1. Command borrower 必须保留到 result delivered、late cleanup completed 或 durable Manual；
2. completed-but-undelivered/uncleaned Command 必须进入统一 progress、ranking、timeout、Supervisor
   和 quiescence；
3. Supervisor 的 late 判定应与 application 共用 predicate，至少覆盖
   `Run closed OR Generation revoked`；
4. 区分“效果使用 authority”和“效果清理 authority”：Generation revoke 应撤销前者，但不能
   使已发生效果的 exact cleanup capability 永久失效；
5. cleanup 失败必须在返回前 durable Manualize，不能只写瞬时 report。

### S18-4（P0）：旧版合法 FileJournal 在 migration 前被破坏性截断

#### 结论

第十七轮为 `:request/committed` 增加了 mandatory `:command` witness，但 event schema 仍接受
0/1，Coordinator 当前写入仍使用 schema 1，checkpoint schema 也仍为 1。也就是说，持久格式
发生了不向后兼容的 grammar 变化，却没有新的版本 identity。

FileJournal 构造时，`load-file-state` 先用当前 `admit-stored-batch` 解析磁盘历史。任何 decode 或
admission 异常都被视为尾部损坏，并立即执行 `.setLength(valid-bytes)`。Coordinator 的 event
migration 只会在 FileJournal 已成功打开并返回 batches 后运行，因此无法看到已被截断的旧批次。

这把“完整、认证但需要升级的历史”与“物理 torn/corrupt tail”混为一类，造成启动即丢数据。

#### 代码证据

- `src/ca/jhuo/cordure/journal.clj:56-57` 要求 request event exact keys 包含 `:command`；
- `src/ca/jhuo/cordure/journal.clj:67-80` 仍接受 event schema 0/1；
- `src/ca/jhuo/cordure/coordinator.clj:408` 当前 request event 仍写 schema 1；
- `src/ca/jhuo/cordure/kernel.clj:33-36` checkpoint schema 仍为 1；
- `src/ca/jhuo/cordure/journal.clj:253-270` 对所有解析/admission 失败执行文件截断；
- `src/ca/jhuo/cordure/journal.clj:300-301` 的 FileJournal constructor 没有 migration 参数或
  legacy parser。

#### 确定性反例

构造一个第十六轮格式的 request batch：

- canonical UTF-8；
- checksum、batch ID、event ID 和 offset 均正确；
- request event 使用 schema 1；
- request envelope 包含 `event/type`、`event/id`、`event/schema`、`request-key` 和 `reply`，
  但没有当时不存在的 `command` witness。

将其写入临时 FileJournal 后，仅执行 `(journal/file-journal path)`：

```clojure
{:file/bytes-before 942
 :file/bytes-after 0
 :journal/offset 0
 :batches 0}
```

反例不需要错误 checksum、非法 EDN、未知 event type 或部分写入。

#### 必须修复

1. 对 request envelope、event grammar 和 checkpoint State 的不兼容变化提升独立持久格式版本；
2. reader 必须区分 physical corruption/torn tail 与 hash-valid unsupported schema；
3. hash-valid 但不兼容的历史不得在 open 时截断；应无损失败并要求旧 binary/offline upgrader，
   或先通过显式 legacy parser/migrator；
4. migration 必须发生在 destructive repair 之前，且 upgrade 采用临时文件、fsync、原子替换；
5. 如果旧 request 无法重建 command witness，必须 fail closed 且保留原文件，不能假造 witness；
6. 增加从每个历史 schema 到当前 schema 的真实文件 fixture 和字节不变性测试。

### S18-5（P1）：Process handler/version 不是 Catalog-owned contract

#### 结论

Process Receipt admission 把 handler 固定为：adapter 为 `:mock` 时使用 `:mock/release`，否则一律
使用 `:process/terminate`；handler version 固定为 1。虽然 Catalog Runtime Artifact 持久化了
`:adapter-contracts` 和 `:recovery-handlers`，但该映射没有参与这一 admission。

当前测试 Catalog 的 `:adapter-contracts` 甚至为空，非 mock Process 仍能因 Kernel 内建分支而
接受 `:process/terminate`。因此 S17-4 只证明两个硬编码 built-in 分支的错误 handler 会被拒绝，
没有证明“Program/IR/Catalog/Runtime Artifact 决定运行时 handler/version grammar”。自定义
Adapter 或 version 2 也无法在不修改 Kernel 的情况下安全升级。

#### 代码证据

- `src/ca/jhuo/cordure/kernel.clj:970-986` 根据 `:mock` 与否硬编码 handler，version 固定为 1；
- `src/ca/jhuo/cordure/catalog_runtime.clj:46-53` 只把 `:adapter-contracts` 保存到 artifact；
- `test/ca/jhuo/cordure_test.clj:45-50` 的测试 Catalog 使用空 `:adapter-contracts`；
- 全仓 operational path 中没有从 trusted Catalog adapter contract 解析 Process
  `(adapter, operation, recovery/type) -> (handler, version)` 的实现。

#### 必须修复

1. 定义 exact、versioned adapter contract schema；
2. Build admission 证明 Program/IR 引用的 adapter operation 和 recovery handler/version 在
   trusted Catalog exact-set 中存在；
3. Receipt admission 从已认证 Runtime Artifact 解析 handler/version，不再由 Kernel 名称分支猜测；
4. 缺失、歧义、版本不支持或 Runtime/Catalog 不一致时在 effect 前拒绝；
5. 加入自定义 Process Adapter、version upgrade、restart 和错误 Catalog root 的 differential。

### S18-6（P2）：第十七轮命名 Gate 的断言数记录错误

#### 结论

显式选择第十七轮十四个命名测试执行，实际结果为：

```text
Ran 14 tests containing 74 assertions.
0 failures, 0 errors.
```

但是：

- `doc/code-review-follow-up-v0.3-round-17.zh.md:743` 记录为 14 tests / 90 assertions；
- `doc/implementation-status-v0.3.zh.md:530` 同样记录为 14 tests / 90 assertions。

完整 CI 的 281 tests / 2305 assertions 可以独立复现，只有定向 Gate 的断言数不一致。该问题
不否定十四个测试通过，但要求证据文档纠正并保存生成命令，避免手工统计漂移。

#### 必须修复

1. 将两处 90 更正为可复现的 74，或给出能稳定产生 90 的 exact 命令与测试集合；
2. 在验证脚本中由测试 runner 自动生成 test/assertion/failure/error 数量；
3. 文档引用生成的 evidence artifact/report ID，不再手工复制计数。

## 4. S17 Gate 重判

| 第十七轮 Gate | 原命名反例 | 本轮整体判定 | 重判依据 |
|---|---|---|---|
| S17-1：Process terminal 必须由 Recovery/absent evidence 闭合 | 通过 | **重新打开** | 注册可预置另一个 subject 的 absent Receipt；stopped guard/invariant 只做浅层检查 |
| S17-2：late result 有 durable cleanup continuation | 通过 | **重新打开** | completed-but-undelivered 不再是 borrower/pending；Generation revoked + Run running 被漏报且 cleanup Fence stale |
| S17-3：active delivery target 固定且 consume-once | 窄义通过 | **重新打开** | marker 可从公开入口伪造；consume-once 只在单个 AppEventLog 内成立，未绑定 application authority |
| S17-4：Process handler/version 与 Adapter contract 一致 | 内建路径通过 | **仅窄义关闭** | exact 检查存在，但映射为 Kernel 硬编码，不来自 trusted Catalog/Runtime contract |
| S17-5：linked Recovery terminalizes Process | 通过 | **保持关闭（命名性质）** | 本轮未找到该 exact 关系的新反例；不外推到 S18-3 的 Command cleanup |
| S17-6：Process task 因果闭包 | 通过 | **命名性质保持关闭** | task 字段已拒绝；但 Process register 整体仍非 exact，形成 S18-1 的另一 privileged-field 注入 |
| S17-7：Journal command witness 与 causal replay | 通过 | **当前格式保持关闭** | 当前 schema 的重算路径通过；不覆盖旧格式在进入 migration 前的 reader 行为 |
| S17-8：migration/backend admission 一致 | 当前格式通过 | **重新打开** | schema 未提升；旧合法 FileJournal 会在 migration 前被 destructive truncate |
| R9：目标环境验收 | 未执行 | **pending** | 本地 P0 修复后仍需真实 Adapter/Journal/Process、跨进程 fencing 和长期 chaos |
| 未参与实现者 L5 | 未执行 | **pending** | 当前环境无 `$consult-expert`；本文不构成计划要求的外部/L5 签署 |

重判不否定第十七次实施的局部证据。十四条指定测试确实通过；被否定的是从这些有限路径
外推到跨 subject、跨 Runtime、revoked authority 和跨版本 Journal 的整体关闭结论。

## 5. 建议新增的确定性反例 Gate

以下测试应成为长期回归；名称可按项目规范微调，但语义不能弱化：

1. `process-register-rejects-orphan-inspection-receipt-id`
2. `stopped-process-rejects-absent-receipt-for-another-subject`
3. `stopped-process-revalidates-current-inspection-authority`
4. `public-command-result-delivered-cannot-forge-reducer-effect`
5. `command-delivery-is-single-across-independent-reducer-runtimes`
6. `delivery-reservation-survives-effect-before-marker-crash`
7. `completed-undelivered-command-remains-borrower-and-progress-obligation`
8. `supervisor-finds-late-cleanup-for-running-run-in-revoked-generation`
9. `revoked-generation-late-result-durably-cleans-or-manualizes`
10. `pre-witness-file-journal-upgrade-migrates-or-fails-nondestructively`
11. `hash-valid-incompatible-journal-is-never-truncated-on-open`
12. `process-handler-version-is-derived-from-trusted-catalog-contract`
13. `custom-process-adapter-contract-survives-restart`
14. `round17-gate-evidence-count-is-runner-generated`

每条安全/恢复 Gate 至少同时断言：

- 非法输入在 append/effect 前零事件拒绝，或先形成明确 durable Manual/obligation；
- fresh-JVM restart 后结论不变；
- Kernel State 与独立 Journal fold 一致；
- 涉及 Reducer/外部效果时，同时检查真实 AppEventLog/Root 或 Adapter observation；
- 涉及文件升级时，失败前后原始字节保持不变，成功时使用原子替换；
- 修复关闭整个因果前缀，而不只是令最终 `valid-state?` 接受某个快照。

## 6. 验证结果

### 6.1 第十七轮十四条命名 Gate

以下十四个测试被显式选择并全部通过：

```text
Ran 14 tests containing 74 assertions.
0 failures, 0 errors.
```

这证明第十七次报告列出的原始路径已修复；不覆盖第 3 节的相邻反例。

### 6.2 完整构建与静态检查

```text
Ran 281 tests containing 2305 assertions.
0 failures, 0 errors.
clojure -T:build ci: PASS
JAR built successfully
unzip -t target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar: no errors
clj-kondo --lint src test reference-paper-model/src: 0 errors, 0 warnings
git diff --check: PASS
```

### 6.3 soak 100

```text
iterations: 100
valid: true
quiescent: true
journal offset: 1304
live obligations/pending/manual/outbox/borrowers/processes: 0
report: validation-report:sha256:537ca869fb772d9b0d378264413eeb3518230545b8755d6ed862b0fdec930cba
elapsed: approximately 67609 ms
```

### 6.4 chaos 100

```text
iterations: 100
seed: 20260818
valid: true
quiescent: true
manual: 0
journal offset: 1776
candidate failures: 14
cutovers: 86
rollbacks: 17
logical timeouts: 29
coordinator restarts: 9
worker crashes: 7
provider failures: 5
live obligations/pending/manual/borrowers/processes: 0
report: validation-report:sha256:e20f556cce03cc6ccd51d453cd95d8a4676039ef92995c015e844f4d46faa565
elapsed: approximately 207595 ms
```

完整 CI 和随机验证是重要正证据：正常生成轨迹保持稳定，第十七轮修复没有造成显见回归。
但四个 P0 反例位于现有生成器没有覆盖的字段注入、跨 Runtime、authority 状态组合和历史文件
升级路径；随机运行通过不能覆盖或否定它们。

## 7. 对“论文同等效果”和替代内核结论的影响

本项目不需要直接继承论文全部形式化定理，但既定目标要求借用论文的证明过程，为新的
函数式内核建立同等效果。当前发现击中该替代论证的四个核心连接点：

1. **资源/authority subject 唯一性未闭合。** S18-1 允许 A 的 inspection authority 终结 B；
   S18-5 又使 handler authority 脱离 Catalog contract。
2. **业务效果与 durable evidence 未形成原子 refinement。** S18-2 允许“没有效果但有 marker”，
   也允许“同一 Kernel identity 在多个 Runtime 各执行一次”。
3. **continuation、borrower 和有限进展未闭合。** S18-3 在 cleanup 前释放 borrower，并存在
   Generation revoke 后无可用 cleanup authority、无 durable Manual 的静止前缀。
4. **Journal 不能稳定充当语义 authority。** S18-4 允许新 binary 在 migration 运行前删除完整
   旧历史；restart/checkpoint/migration refinement 因而无法成立。

这些问题不是因为“尚未复刻论文全部定理”。它们是当前实现自身合同下的确定性安全、效果
一致性、liveness 和持久化反例。四个 P0 中任意一个都足以阻止发布和“可以代替论文本身内核
设计”的声明。

## 8. 建议修复顺序

### P0-A：先阻止 Journal 启动时数据丢失

- 提升持久格式版本，加入 legacy reader/offline upgrader；
- 将 schema incompatibility 与 physical corruption 分流；
- 对 hash-valid unsupported history 只做无损失败，禁止 truncate；
- 加入真实 Round 16 文件 fixture、原子升级和 crash-prefix differential。

### P0-B：收回 Process terminal evidence authority

- Process register 改为 exact allowlist；
- 用同一个 full-subject predicate 驱动 stopped/orphaned、invariant、fold 和 Supervisor；
- 覆盖跨 Process/owner/Generation/Fence/Receipt 复用。

### P0-C：把 result delivery 建成 durable effect protocol

- delivery reserve 和 terminal Receipt 由 trusted Application/Dispatcher ingress 创建；
- target 绑定 AppEventLog/Root authority；
- effect 前持久化 consume-once reservation；
- 独立 oracle 比较 Journal、Kernel 和真实 application state。

### P0-D：统一 completed Command 的 progress 与 cleanup authority

- delivery/cleanup 前不释放 borrower；
- completed-undelivered 进入 ranking、timeout、Supervisor 和 quiescence；
- revoke use authority 时保留 exact cleanup authority；
- 任意失败在返回前 durable Manualize。

### P1：从 trusted Catalog 派生 Adapter contract

- 建立 versioned adapter/operation/recovery handler schema；
- Build admission 与 Receipt admission 共同证明 contract；
- 删除 Kernel 中 `:mock`/非 `:mock` 的 handler 名称分支。

### 证据和文档

- 先运行第 5 节十四条新 Gate及全部历史 Gate；
- 再运行完整 CI、JAR、lint、soak、chaos 和 backend/restart/upgrade differential；
- 修正 14/90 的证据错误，并由 runner 自动生成计数；
- 代码证据通过后再同步证明义务、Refinement、假设账本、实施状态和部署验收；
- 本地 Gate 关闭后，R9 和未参与实现者 L5 仍需分别完成。

## 9. 推理审计

本轮没有把以下额外假设偷渡进结论：

- 不要求攻击者取得 Dispatcher secret、复制 private capability 或夺取 Coordinator writer；
- 不要求伪造 trusted Receipt；S18-1 和 S18-3 使用真实 trusted provenance；
- 不要求损坏 UTF-8、checksum、batch hash、offset 或 event ID；S18-4 使用认证完整的旧格式；
- 不把两个 ReducerRuntime 共享同一个本地 AppEventLog；S18-2 正是在验证 Kernel 是否提供全局
  durable identity，而不是依赖调用者恰好复用同一个内存对象；
- 不把 R9/L5 尚未执行本身当作 FAILED 的代码反例；
- 不把随机测试未覆盖某分支等同于该分支必然错误；四个 P0 均有独立确定性重现；
- 不因 Kernel validation 与独立 Journal fold 同时接受某状态就称其正确；两者可能共享同一个
  缺失的 subject/effect 前提。

对“四个 P0 在当前基线存在”的置信度约为 0.99。对“除此之外不存在其他缺陷”不作主张。

## 10. 退出条件

第十八轮至少满足以下条件后，才可重新评估本地条件化关闭：

1. Process public register 使用 exact grammar，不能注入 inspection/Recovery/provenance/task/
   workflow 等 Kernel-owned 字段；
2. stopped/orphaned 的 Recovery 或 absent evidence 使用同一个 full-subject/current-authority
   predicate，跨 subject Receipt 在 append 前拒绝；
3. `:command/result-delivered` 不再是公开可伪造 marker；delivery 使用 durable reservation、
   trusted effect Receipt 和 terminal state；
4. 同一 delivery 在不同 ReducerRuntime/AppEventLog 中也只能由一个 durable authority 执行；
5. completed-but-undelivered/uncleaned Command 保留 borrower、pending、ranking 和 timeout；
6. Run closed 或 Generation revoked 都会触发同一 late cleanup，revoke 不会破坏 exact cleanup
   capability；失败会 durable Manualize；
7. Journal 不兼容格式有独立版本，hash-valid unsupported history 永不在 open 时被截断；
8. Round 16/17 真实文件 fixture 可无损拒绝或原子迁移到当前格式，所有 crash prefix 可恢复；
9. Process handler/version 从 trusted Catalog Runtime Artifact exact contract 派生，并支持自定义
   Adapter/version restart differential；
10. 第 5 节十四条 Gate、全部历史 Gate、完整 CI、JAR、lint、soak、chaos 和
    Memory/File/restart/checkpoint/compaction/upgrade differential 全部通过；
11. 独立 Journal fold、Kernel State、真实外部 observation 和 AppEventLog/Root 任一侧 mutation
    都会被检测；
12. 测试数量和 assertion 数由可复现命令或 evidence artifact 自动生成；
13. 证明义务、Refinement、假设账本和实施状态只在代码与反例证据一致后同步；
14. 最后分别完成 R9 目标环境验收和未参与实现者 L5。

## 11. 最终判定

本轮判定为 **FAILED**。

更精确地说：

- 第十七次报告要求的十四条原始定向回归全部通过，对应局部修复真实存在；
- S17-1 被跨 subject absent inspection Receipt 注入重新打开；
- S17-2 被 completed-undelivered 提前静止和 revoked Generation cleanup dead end 重新打开；
- S17-3 被公开伪造 marker 和跨 ReducerRuntime 重复效果重新打开；
- S17-4 只能保留为当前两个硬编码 built-in handler 的窄义检查，Catalog contract 尚未闭合；
- S17-5 的命名性质保持关闭；
- S17-6 的 task 因果命名性质保持关闭，但 Process register 整体 grammar 仍未 exact；
- S17-7 对当前格式保持关闭；
- S17-8 被旧合法 Journal 的破坏性截断重新打开；
- 14 tests / 90 assertions 的文档记录应更正为本轮实际复现的 14 / 74；
- 四个 P0 阻止发布和“论文同等效果”声明，P1 阻止 code-as-data Adapter grammar 的闭包；
- R9 与 L5 仍 pending，但不是唯一剩余工作。

在第 10 节退出条件满足前，项目仍应表述为：

> 已具备大量本地安全性、恢复性、Journal canonicalization 和独立 refinement 证据的函数式
> 内核原型；尚不能替代论文本身的内核设计，也尚未达到论文同等效果。

## 12. 实施回填（2026-08-19）

本报告原始 **FAILED** 判定作为复核历史保留。其后已完成以下统一修复：

1. Process register exact grammar，以及 stopped/orphaned/invariant 共用的 full-subject/current-authority
   absent-inspection predicate；
2. trusted Application capability 驱动的 delivery reservation、Reducer/AppEventLog effect Receipt 与 terminal；
   target 绑定 application authority、log、domain registration、Intent 和 writer schema/fence；
3. completed-undelivered Command borrower/progress/timeout 闭包，Run closed 或 Generation revoked 的统一 late
   predicate，以及 revoke 后保留 pinned cleanup Fence；cleanup failure durable Manualize；
4. `journal/format-version 2` 与 checkpoint schema 2；hash-valid legacy/future file open 无损失败，torn tail
   repair 与 semantic incompatibility 分流；
5. exact/versioned Catalog adapter contract，在 Process effect 前解析，并由 Receipt admission 从 authenticated
   Runtime Artifact 再验证；
6. content-addressed test evidence runner，并将第十七轮 14/90 的手工记录纠正为可复现的 14/74。

第 5 节十四条第十八轮 Gate 已实现并通过：14 tests、43 assertions、0 failures / 0 errors；生成证据为
`doc/evidence/round-18-gates.edn`，ID
`gate-evidence:sha256:c627d25e3d4279de849d751a44dc9a6f6c16d823925640f084988ff6a4c1fda5`。
最终验证：

```text
clojure -T:build ci: 295 tests, 2345 assertions, 0 failures, 0 errors; JAR built
unzip -t: PASS
clj-kondo: 0 errors, 0 warnings
git diff --check: PASS
soak 100: valid=true, quiescent=true, offset=1304, elapsed=107078.730524 ms
chaos 100 seed 20260818: valid=true, quiescent=true, manual=0, offset=1776,
  elapsed=217792.093861 ms
```

soak 的最终 obligation/pending/manual/outbox/borrower/process 全为 0，report
`validation-report:sha256:537ca869fb772d9b0d378264413eeb3518230545b8755d6ed862b0fdec930cba`；
chaos 的上述集合也全部归零，并覆盖 14 次 candidate failure、86 次 cutover、17 次 rollback、
29 次 logical timeout、9 次 Coordinator restart、7 次 worker crash 和 5 次 provider failure，report
`validation-report:sha256:e20f556cce03cc6ccd51d453cd95d8a4676039ef92995c015e844f4d46faa565`。

因此 S18-1～S18-6 的本地反例 Gate 恢复为实施者条件化关闭。R9 目标环境和未参与实现者 L5 仍分别 pending；
当前环境没有可调用的 `$consult-expert` skill/tool，本回填不构成独立签署或发布批准。
