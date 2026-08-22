# v0.3 同等效果实施状态

本表按语义 Gate 而非测试数量记录进度。证据详情见
`proof-obligations-v0.3.zh.md`，合同与前置条件分别见
`equivalence-contract-v0.3.zh.md` 和 `assumption-ledger-v0.3.zh.md`。

| Milestone | 状态 | 已交付 | 未满足退出门 |
|---|---|---|---|
| M0 合同/假设 | 已完成 | 三层等价、四类 Adapter 合同、反例、假设账本、I1–I24 分类、证据降级 | 独立复核属于 M7 |
| M1 共同 Oracle | 本地工作完成，L2；局部系统 L3 | Paper Observable + 真实 Coordinator/Kernel refinement harness、逐步 witness、desired CAS/replay、canonical EDN comparator；显式 `effect-event-schema` inventory；独立 fold 重建 active drain pointer/root、Generation terminal authority 和 Lease/obligation 后果 | 更大状态空间仍可扩展；独立复核 pending |
| M2 状态/身份 | 本地工作完成，L4 argument（显式 A1/A9 边界） | pre-append barrier、Manifest closure；同一进程同一 Journal 对象共享 writer lock/active epoch，State offset 驱动 CAS；submit、close、restart 与 Adapter effect 串行化；公开 Dispatcher 无 authority，所有 effect 入口在 Adapter 前校验 capability+epoch；物理 acquisition consume-once | 跨进程/不同 Journal 实例的 leader lease、bootstrap secret 生成/注入/轮换仍是部署 TCB；独立复核 pending |
| M3 Candidate | 已实现，未最终验收 | content-verified Build + Catalog Runtime Worker、旧 evaluator 禁用、domain-bound Adapter、opaque secret、trusted-host-only plaintext API | 生产容器、凭证、文件和网络的 L3 对抗证据 |
| M4 恢复 workflow | 本地 workflow 完成；局部 L3 | atomic Generation release/commit/compensation、特殊 release Intent finite exit、effect 前 missing Adapter durable Manual、Kernel 派生默认 retry/confirm/abandon resolution、attempt/fuel restart 保持、四分支 reconciliation、11 点 release crash matrix、连续三次 crash、Workspace/File DB/Process 与其他 fresh-JVM 矩阵 | 真实外部 DB/Network 由部署 gate 阻塞；独立复核 pending |
| M5 空间语义 | 本地工作完成，L4 argument | manifest 激活重验、双向 owner closure、Broker revision CAS；Catalog bootstrap 固定 authority commitment 与 exact-set root；restart 先纯数据认证 secret/root/完整 preimage，匹配后才允许 resolver/compiler/Var 宿主解释 | secret/进程边界与真实 Provider `≃A` 由部署 gate 阻塞 |
| M6 Progress/规范形 | 本地工作完成，L4 argument | Kernel-owned finite grammar；release provenance 由 Kernel 校验；internal child 严格下降；Candidate abort 在一个 batch 持久化 Transition 与完整 Recovery preimage并由 invariant 保证引用闭合；Supervisor 恢复完成或把 legacy missing Recovery durable Manualize | 公平性/存储可用仍为环境假设；独立复核 pending |
| M7 长期/独立验收 | 本地可实施项完成 | 三案例真实 artifact/排空/rollback、cutover soak、本机 1000 轮扩展 chaos、live-resource 上界、CLI 性能/外部 evidence gate | 1000+ 轮目标环境、生产容器/Adapter 证据和 L5 reviewer；本机预检不替代目标环境验收 |

## 修复任务 v0.3 本地基线（2026-08-16）

Follow-up review 的 F1–F7 已在本地代码关闭：特殊 Intent 权限、release durable Manual、retained
重新激活、生产 ranking、fresh-process desired state、Catalog/runtime identity、pure decide 和 Broker
content CAS/Fence 均已有公开 command/invariant/effect-time 修复及回归。`code-review-follow-up-v0.3.zh.md`
保留原反例并记录逐项关闭证据。

- follow-up 完整 CI：136 tests、1328 assertions，0 failure / 0 error，JAR 构建成功；
- `clj-kondo --lint src test reference-paper-model/src`：0 error / 0 warning；
- follow-up soak 100：`valid-state? true`、`quiescent? true`，最终 obligation/borrower/manual/pending
  Intent 均为 0；report
  `validation-report:sha256:9d40582a4fdfc2ad1a6818c3a28cdf4c6db7427427919330c8c59e011744bbcd`。
- follow-up chaos 100（seed `20260816`）：`valid-state? true`、`quiescent? true`，最终 live
  集合同样归零到单一 active Generation；report
  `validation-report:sha256:e1d4db3ef456900ec5685a2855b1ed101ef5ccc2d1c4114b3e50888c3c182328`。

- `clojure -T:build ci`：126 tests、1244 assertions，0 failure / 0 error，并生成 JAR。
- `clojure -M -m ca.jhuo.cordure.validation soak 100`：`valid-state? true`、
  `quiescent? true`，最终 obligation/borrower/manual 均为 0。
- `clojure -M -m ca.jhuo.cordure.validation chaos 1000 20260816`：
  `valid-state? true`、`quiescent? true`，最终 obligation/borrower/manual/pending Intent
  均为 0，仅保留 1 个 active Generation；覆盖 143 次 candidate failure、857 次 cutover、
  171 次 rollback、285 次 logical timeout、91 次 Coordinator restart、66 次 worker crash、
  50 次 provider failure；report
  `validation-report:sha256:33e9632e45c1deb6f4df81869ecee754289ace9121e9da8465ebf0a87cd73732`。
  本机总耗时 `9982205.310379 ms`，约 `9982.205 ms/iteration`；它是本地预检观测，
  不是目标环境性能基线。
- 新增 Released Generation effect escape、atomic Generation release、Root raw handle、Catalog Runtime、
  durable Broker concurrency、spawning Progress、生产 Kernel refinement、Candidate/Secret API 回归。
- R9 的真实 deployment evidence 和未参与实现者 L5 签署仍为外部 pending；本地测试不会替代它们。

## Round-2 follow-up 历史判定（2026-08-17）

以下是第二轮完成时的证据快照；第三轮报告随后重新打开其中六项，不能再把本节当作当前判定。
第三轮修复后的当前状态见下一节。

`code-review-follow-up-v0.3-round-2.zh.md` 的 S2-1–S2-6 当时已转为代码约束和确定性回归：

- 普通 `lease/acquire` 不再接收物理权威字段；物理 Lease 只能消费 Dispatcher 记录的成功
  acquisition Receipt，并持久化 Intent/Generation/Activation/Fence/Catalog/runtime/external provenance；
  standalone release planning 移出公开 command 集合；
- production hard progress gate 可接收物理 Generation release；特殊 Intent 自带 finite exit，missing
  Adapter 在 effect 前原子写入 failed Lease、Manual Intent 和 Manual Generation release，owner/borrower 保留；
- draining parent 为所有可能物理 child 预留势能，Coordinator 在 append 前直接验证全局
  `ranking-tuple` 严格下降；
- Build admission 重算 Program/IR/Catalog/runtime/function/binding 闭包；Host verifier 位于 dedupe 和纯
  admission 之后，只接受本进程可信 build phase 的非 EDN attestation，且不加载 namespace；
- Broker 保留 routes-only content Root，另以 Root、Generation、Activation、Catalog、Fence、predecessor
  计算 route revision；CAS、route borrower 和 request borrower 均 pin revision；
- desired pointer 以单调 sequence 和 previous-root CAS 记录 A→B→A，restart 重建全部 harness atom；
  canonical effect 由独立 Journal fold 构造，并可与真实 Workspace observation 比较，直接复制 Kernel
  observable 的旧入口会被拒绝。

本节只表示 round-2 已知本地反例关闭；R9 的目标环境证据和独立 L5 仍未完成。

- round-2 完整 CI：144 tests、1366 assertions，0 failure / 0 error，JAR 构建成功。
- round-2 soak 100：`valid-state? true`、`quiescent? true`，最终 obligation/borrower/manual/pending
  Intent 均为 0；report
  `validation-report:sha256:82b345f967ed6b29e598fdced54c1becb420a5c10709fab2bc24c3359fb4638d`。
- round-2 chaos 100（seed `20260817`）：`valid-state? true`、`quiescent? true`，最终 live 集合归零到
  一个 active Generation；覆盖 14 次 candidate failure、86 次 cutover、17 次 rollback、28 次
  logical timeout、9 次 Coordinator restart、7 次 worker crash、5 次 provider failure；report
  `validation-report:sha256:4356c3146f12688275495c502d3551ff4d3ab6ca950716b155cb3dc7299aba13`。

## Round-3 follow-up 历史修复（2026-08-17）

以下是第三轮修复完成时的证据快照；第四轮报告随后重新打开/条件化其中四项，不能把本节当作
当前判定。当前状态见下一节。

`code-review-follow-up-v0.3-round-3.zh.md` 的 S3-1–S3-7 当时被实施者判为已关闭：

- 公开 command 集合移除 `receipt/record`，所有 Receipt admission 强制 trusted Dispatcher
  provenance；普通与 physical release forged Receipt 均在 append 前原子拒绝；
- acquisition Receipt 的消费写入独立单调 tombstone，Lease release/revoke 不恢复能力，Journal replay、
  checkpoint 和 compaction 后仍拒绝重放；
- `retry/max` 统一为包含初次 attempt 的总上限，默认允许一次 retry；Kernel 从 workflow 派生
  finite-exit 字段，fuel exhausted 保持 durable Manual 且不创建 obligation；
- Manual retry reserve 纳入真实全局 ranking；一次、最后一次和多 Lease retry 均通过 production
  admission differential，restart 保留 attempt/fuel；
- Build 持久化完整 Catalog preimage，Runtime Artifact 必须从其精确重算；caller-settable 的进程内
  attestation 已删除，额外/伪造 symbol 在 append 前拒绝；
- Broker 保存独立于 route presence 的 revision head/history；publish、explicit delete 和 activation
  delete 都推进同一 tombstone chain，历史 `nil`/revision writer 冲突；
- independent effect fold 使用 canonical EDN 全序并按 event schema 重建 Root/Intent/Receipt/Lease/
  Manual/boundary observable；physical acquire/release、retry/confirm/abandon、owner cleanup、restart/
  compaction corpus 与 Kernel projection 相等，Journal/Kernel/真实外部 observation mutation 均被发现。

最终本地复验：

- `clojure -T:build ci`：148 tests、1411 assertions，0 failure / 0 error，JAR 构建成功；
- `clj-kondo --lint src test reference-paper-model/src`：0 error / 0 warning；
- `git diff --check`：通过；
- soak 100：valid、quiescent，最终 obligation/borrower/manual/pending Intent 均为 0；report
  `validation-report:sha256:cec3e00b856c0148cd1d92f18025d479f1a805f6a5b1510ba2569178f3ab0bc1`；
- chaos 100（seed `20260817`）：valid、quiescent，最终 live 集合归零到一个 active Generation；
  14 candidate failures、86 cutovers、17 rollbacks、28 logical timeouts、9 Coordinator restarts、
  7 worker crashes、5 provider failures；report
  `validation-report:sha256:4356c3146f12688275495c502d3551ff4d3ab6ca950716b155cb3dc7299aba13`。

本节是实现者本地修复证据，不授予独立 L5。R9 的目标环境 L3 和未参与实现者复核仍 pending。

## Round-4 follow-up 历史修复（2026-08-17）

以下是第四轮完成时的实施者快照；第五次独立复核随后重新打开 S2-1、S2-3、S2-4B，并把
S2-5 降为条件化关闭。本节不得再作为当前关闭判定；当前状态见下一节。

第四轮 S4-1–S4-6 的确定性反例已转为实现约束和 production/public 回归：

- Receipt authority：ambient public ingress 已删除。Dispatcher factory 获取按对象身份登记的 opaque
  capability；token 不进入 EDN、Dispatcher record 或 Journal。A9 明示同 JVM TCB 与 private
  Var/reflection 限制，普通 caller 的伪造 Receipt 在 append 前拒绝且 State/offset/外部对象不变。
- Catalog authority：`trusted-coordinator` 与 production `:trusted-catalogs` 在业务 admission 前验证
  Catalog content ID、runtime registry key/version，并写入 private bootstrap `catalog/trusted` event；
  Program 与 Build 必须引用 registry 中的精确不可变 preimage，registry 可由普通 restart 重放。
- Progress：draining release 和所有 retry 保持 internal strict descent；failed/retained/revoked 首次
  release 正式分类为 external finite admission，允许引入有界 root，随后由 Kernel-owned
  deadline/fuel/ranking 收敛。四类 production differential 检查实际 tuple 与分类。
- Oracle：独立 fold 实现所有 `progress/timed-out` kind；Generation-release timeout 同时 terminalize
  物理 child Intent 并 orphan Lease。Intent、Command、Outbox、Recovery、physical release 与
  Generation release 均经公开 Coordinator differential 与 Kernel projection 相等。
- Totality：`kernel-observable` 的 manual/effect/candidate/borrower 全部使用统一 canonical EDN comparator；
  number/keyword/string/vector/map ID corpus 验证自反、对称、传递与 Journal fold 总定义。

S2-2、S2-4A、S2-6 的既有关闭证据未退化；作为实施者本地判定，S2-1 在上述显式 JVM TCB 下
条件化关闭，S2-3、S2-4B、S2-5 的第四轮反例 Gate 已关闭。R9 与独立 L5 仍 pending，不能自行
把本节升级为独立复核结论。

最终本地复验：

- 定向第四轮回归：6 tests、47 assertions，0 failures / 0 errors；
- `clojure -T:build ci`：154 tests、1458 assertions，0 failures / 0 errors，JAR 构建成功；
- `clj-kondo --lint src test reference-paper-model/src`：0 errors / 0 warnings；
- `git diff --check`：通过；
- soak 100：valid、quiescent，最终 obligation/borrower/manual/pending Intent 均为 0；report
  `validation-report:sha256:f9ee66e7ed97cfbddae8c24d35019dcf081f905a77a074497a703318fba47d84`；
- chaos 100（seed `20260817`）：valid、quiescent，最终 live 集合归零到一个 active Generation；
  14 candidate failures、86 cutovers、17 rollbacks、28 logical timeouts、9 Coordinator restarts、
  7 worker crashes、5 provider failures；report
  `validation-report:sha256:36504cf57d7c5b8fe6a69102a0c75cd78db233ec18f8119f4cc410dcac56e8de`。

因此 v0.2 的“Phase 0–9 均有实现”只说明功能路径存在，不等于 v0.3 的 E1–E9 Gate
通过。当前发布声明仍限定为“面向论文同等效果的实现原型”；尤其不能自行授予 L5
独立复核，也不能把单个 Workspace 的 fresh-JVM 证据外推到全部 Adapter。

## Round-5 follow-up 历史修复（2026-08-17）

以下是第五轮完成时的实施者快照；第六次复核随后以 S6-1–S6-6 重新打开这些全称判定。本节保留
当时绿色证据，但不得作为当前关闭结论；当前状态见下一节。

第五轮 S5-1–S5-6 已转为代码约束和确定性回归：

- public `dispatcher` 三参数 factory 只构造无 authority 对象，`dispatch-intent!` 在 Adapter 调用前
  检查 capability；trusted form 要求未持久化的部署 bootstrap secret，并把固定 Adapter registry
  绑定到 Coordinator epoch；close 和同 Journal restart 会撤销旧 capability 并清理两侧 registry；
- Catalog bootstrap 在 Journal 中持久化 secret commitment 和 Catalog exact-set root。restart 必须
  提交同一 authority 与完全相同的 preimage 集合，删减、增加、替换或错误 secret 均在 append 前拒绝；
- independent fold 有显式 effect-event inventory，并独立实现 Generation fail/revoke/release
  finalized/release blocked 的 Grant、Intent、Manual、Lease、obligation 和 borrower 后果；
- release provenance 是 Kernel 校验的数据：external admission、drain parent 和 transition-abort parent
  是互斥来源。内部入口为 private，public caller 不能用状态或 provenance map 冒充 continuation；
- `abort-candidate!` 接收 trusted Dispatcher，Recovery 与 physical release 共用固定 Adapter registry；
  Transition 持久化 Candidate/Recovery parent 和预留势能，Supervisor replay 后幂等继续到 aborted 或
  durable Manual；
- 恶意 Adapter factory、authority close/epoch/有界 registry、Catalog exact-root mismatch、Generation
  terminalization mutation、physical abort 与 replay continuation 均有 production/public 回归。

上述是实施者本地关闭判定，不授予独立 L5。R9 目标环境证据与未参与实现者 L5 仍 pending。

- 第五轮完整 CI：159 tests、1501 assertions，0 failures / 0 errors，JAR 构建成功；
- `clj-kondo --lint src test reference-paper-model/src`：0 errors / 0 warnings；
- `git diff --check`：通过；
- soak 100：valid、quiescent，最终 obligation/manual/pending Intent/borrower/process 均为 0，live
  Generation/Root/Blob 为 1/1/1；report
  `validation-report:sha256:807b724345952c8a7a0008496d5f760e8a1841cab6d856e9e6dd4b3714a5ea27`；
- chaos 100（seed `20260817`）：valid、quiescent，最终集合相同归零；14 candidate failure、86
  cutover、17 rollback、28 logical timeout、9 Coordinator restart、7 worker crash、5 provider
  failure；report
  `validation-report:sha256:256937a2fb1b7396d77a2abc916137644b5a5c2ecbf2007a73cc9afdcb3fe2b2`。

## Round-6 follow-up 本地修复（2026-08-17）

第六轮 S6-1–S6-6 的确定性反例已转为下列实现约束：

- Coordinator 不再各自持有互不相关的写锁。同一 Journal 对象提供共享 writer/effect lock，registry
  只授权一个 active epoch；submit、close 和 trusted restart 在该临界区线性化。batch expected offset
  来自用于 `decide` 的 State；State 落后 Journal head 时 fail closed。append-before-State-publish 后的
  restart 从 durable head 恢复，旧对象不能再写；
- `dispatch-intent!` 与 `reconcile-intent!` 都在读取 host registry 或调用 Adapter 前执行同一
  capability+active-epoch gate，并在整个外部调用/Receipt admission 期间持有 writer/effect lock。
  close 等待已进入的 effect，返回后 closed/stale 对象 Adapter 零新增调用；
- independent Journal fold 在 drain 当前 active Generation 时同步清除 active pointer，因此
  root-bearing `stage → ready → activate → drain → retain` 的静止 Kernel/Journal observable 相等；移除
  drain 分支会保留陈旧 root，mutation Gate 确定失败；
- Candidate abort admission 的一个 command batch 同时写入完整不可变 Recovery preimage 与
  Transition `:aborting` 引用；`:transition/abort-recovery-closure` invariant 保证引用闭合。Supervisor
  对旧 schema 的 referenced-but-missing Recovery 不再静默跳过，而是 durable Manualize；
- trusted restart 先 replay，再只用 canonical 纯数据比较 bootstrap commitment、Catalog exact root 和
  完整 preimage set；全部匹配后才允许 namespace resolver/compiler/Var 等宿主解释。错误 secret/root
  的非空 runtime-symbol 攻击测试断言 resolver 零调用；
- A1/A9/A13、E1/E5–E8、L3/L11/L12 与 refinement 已同步，明确本地 fencing 只覆盖同进程同一
  Journal 对象；跨进程 leader lease、真实 Adapter/容器证据、R9 和未参与实现者 L5 不在本轮本地
  关闭结论内。

本节是实施者本地关闭判定，不授予独立 L5。完整验证结果记录在第六轮复核报告的实施者修复记录；
当前发布级别继续保持“面向论文同等效果的实现原型”。

## Round-7 follow-up 本地修复（2026-08-17）

第七轮 S7-1–S7-7 的确定性反例已全部转为代码约束：

- writer authority 绑定 exact Coordinator 对象身份；record copy、raw restart 和 copied close 均不能取得、
  撤销或转移已受信 Journal 的 writer authority；
- checkpoint 必须具有 Journal 中的 `:checkpoint/anchored` commitment，并同时匹配完整 State、root、offset、
  schema、hash 与 Journal trust anchor；未压缩 prefix 可用时还会独立全量 replay 比较；
- Recovery、abort、stop、late cleanup 和 Supervisor 全部经 trusted Dispatcher；reservation、Adapter effect、
  result publication 与 close/restart 共用 Journal writer/effect fence；
- Recovery attempt 在 Adapter 前 durable reserve，稳定 dispatch idempotency key 随 restart 复用；fuel 用尽后
  Adapter 零调用。不可恢复的 token/handler/registry 错误直接 Manualize Recovery 本身；
- 非空 Recovery graph 的规范化 token preimage 持久化并绑定 Generation、Activation、Lease、Catalog、
  Runtime Artifact、Fence、handler 与 token reference；restart 不再依赖调用栈 token；
- `:drain` timeout 的 cancel/manual/revoke 在 Kernel、Activation、active pointer、authority terminalization 与
  独立 Journal fold 上有总定义；
- Catalog bootstrap 先比较 Journal authority，再用不遍历 LazySeq 的 strict persistent-EDN shape gate，最后才
  允许 sort/hash/resolver/compiler/Var；错误 authority 与非严格输入均保持 LazySeq body 零求值。

新增第七轮定向回归为 7 tests、77 assertions，全部通过。完整套件为 175 tests、1645 assertions，
0 failures、0 errors；`clojure -T:build ci` 成功生成 JAR，clj-kondo 为 0 error/0 warning，
`git diff --check` 通过。soak 100 为 valid/quiescent，最终 obligation/borrower/manual/pending Intent 均为
0，report `validation-report:sha256:f38724036fe29b7d6edd731292d4da0acd3b65b4d8530515291af8e90aa862da`；
chaos 100（seed `20260817`）同样 valid/quiescent 且最终集合归零，report
`validation-report:sha256:256937a2fb1b7396d77a2abc916137644b5a5c2ecbf2007a73cc9afdcb3fe2b2`。
该结论仍是实施者本地关闭，不授予未参与实现者 L5；跨进程 writer lease、真实目标 Adapter/容器证据和
R9 目标环境验收继续 pending。

## Round-8 follow-up 本地修复（2026-08-18）

第八轮 S8-1–S8-9 已转为生产约束和确定性回归，本节取代上一节关于 S7-2/3/4/5/7 的宽泛关闭措辞：

- Recovery Adapter ingress 不再接收调用者 token；只接收 recovery/token/attempt identity，并在 exact
  writer lock 内从 Kernel State 重载 token 与 active durable reservation。公开 direct call 在无 record、
  无 reservation、错 token 或错 attempt 时 Adapter 零调用；
- 普通 `submit-command!` 拒绝 direct `:recovery/plan` 和 nested abort admission。trusted Dispatcher 是唯一
  plan/reserve/result/complete/manual/abort admission，且每个非空 token 必须唯一闭合到 trusted
  Receipt/Intent，Generation、Activation、domain、Fence、外部引用与可选 Lease provenance 均由该来源派生；
- Generation stage 的 Fence 由 Kernel 当前 State 派生，调用者不能选择旧 Fence；已被其他 Generation
  持有的 physical Lease 不能被 Candidate stage。DomainBound Adapter 对 recover/inspect 同样执行 domain gate；
- checkpoint anchor 已从公开 ingress 移除，trust/root/offset/schema 由 Kernel 当前 State 精确核对；当前
  checkpoint schema 固定为 1，创建和 restart 均在使用嵌入 State 前拒绝 future/unsupported schema；
- durable data gate 使用闭合的精确 JVM 表示类型集合，拒绝任意 `java.lang.Number` 子类、record、自定义
  collection 与自定义 Comparator，且在拒绝前不调用其打印、比较或数值方法；
- FileJournal 对一次生成的确切 UTF-8 payload bytes 计算 frame checksum，reload 先认证 bytes 再 EDN parse，
  不再对可变宿主对象作第二次独立编码；
- Adapter 返回非法结果时，原始 host value 不进入 checkpoint/Journal；Recovery 写入结构化 durable Manual、
  清除 reservation，后续调用保持 Adapter 零新增。result publication error 也尝试同一 sanitized terminal path；
- Candidate abort retry 引用 persisted normalized Recovery，不再比较 raw token；Supervisor 在 Recovery pass
  后再次推进 `:recovery-failed` Transition，完成时继续 abort，否则 durable Manualize；
- Supervisor Lease/process inspection 全部通过 trusted Dispatcher 的 capability、domain 和 writer/effect lock；
  close 返回前等待已进入的 inspect，返回后不存在旧 runtime 的飞行 Adapter call。

相应 invariant 增加 Recovery/Generation manifest 和 Receipt/Intent token provenance closure；定向测试同时断言
Adapter 调用次数、Journal offset、State、Manual/reservation、fresh reload、`valid-state?` 与 quiescence。
这些是实施者本地关闭证据，不授予未参与实现者 L5；R9、跨进程 writer lease、真实目标 Adapter/容器与
部署隔离证据继续 pending，发布声明仍为“面向论文同等效果的实现原型”。

最终验证：`clojure -T:build ci` 为 186 tests、1706 assertions、0 failures / 0 errors，并成功生成
`target/ca.jhuo/cordure-0.1.0-SNAPSHOT.jar`；clj-kondo 为 0 error/0 warning，`git diff --check` 通过。
soak 100 为 valid/quiescent，最终 obligation/pending/manual/borrower/process 均为 0，report
`validation-report:sha256:f38724036fe29b7d6edd731292d4da0acd3b65b4d8530515291af8e90aa862da`；
chaos 100（seed `20260817`）同样 valid/quiescent、最终集合归零，report
`validation-report:sha256:256937a2fb1b7396d77a2abc916137644b5a5c2ecbf2007a73cc9afdcb3fe2b2`。

## Round-9 follow-up 本地修复（2026-08-18）

第九轮 S9-1～S9-7 已在本地实现并建立确定性回归：Recovery control/effect 改为内部 session authority，
result/complete 必须闭合到实际 reservation；所有 Recovery 持久绑定 Transition、Process 或 late Command
parent，并在 plan/reserve/effect 重验 current Fence 与 parent lifecycle；durable EDN 拒绝 metadata，Journal、
checkpoint、compaction 共用 stable byte encoder；Lease domain 随 acquisition/release provenance 持久化；
inspection 只接受 Kernel entity identity；command/request-key/events/reply 的 exact EDN gate 前移到 lookup、
decide、hash、append 之前；production startup 在任何 Catalog seq 前认证 authority。

最终验证为 191 tests、1732 assertions、0 failures / 0 errors，JAR 构建成功，clj-kondo 0 error/0 warning，
`git diff --check` 通过。soak 100 report 为
`validation-report:sha256:f38724036fe29b7d6edd731292d4da0acd3b65b4d8530515291af8e90aa862da`；
chaos 100（seed `20260818`）report 为
`validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43`；二者均
valid/quiescent 且最终 obligation/pending/manual/borrower/process 为 0。

这是实施者本地条件化关闭，不改变 R9/L5 pending，也不替代跨进程 writer lease、真实 Adapter/容器和
部署隔离证据。发布级别继续保持“面向论文同等效果的实现原型”。

## Round-10 follow-up 本地修复（2026-08-18）

第十轮 S10-1～S10-5 已在本地实现：Process start Receipt 原子建立完整 effect-subject provenance，stop
只使用 State 中唯一 Token；active Production 不能进入 Candidate abort；Process raw external-ref ingress
关闭；inspection 具有 Receipt-backed entity authority、durable Intent 和 terminal Receipt；late-command 在
plan append 前验证 Token/Command Intent；Cons 被 durable value set 排除且零求值拒绝；String 保留原始
code points，canonicalizer 升至 v2；非法 release result 一次 effect 后 durable Manualize，不自动重试。

最终验证为 197 tests、1770 assertions、0 failures / 0 errors，JAR 成功，clj-kondo 0 error/0 warning，
`git diff --check` 通过。soak 100 report 为
`validation-report:sha256:c69f53e6f04d0279dacaa293005b77f93771faef1d704ad47cc452218e60edc5`；
chaos 100（seed `20260818`）report 为
`validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43`；二者均
valid/quiescent 且最终 obligation/pending/manual/borrower/process 为 0。

这是实施者本地条件化关闭，不改变 R9/L5、跨进程 fencing 与真实部署证据 pending；发布级别继续保持
“面向论文同等效果的实现原型”。

## Round-11 follow-up 本地修复（2026-08-18）

第十一次报告 S11-1～S11-6 已转为生产约束和长期回归：

- Process start Intent 在 effect 前持久预绑定 `process/id`；成功 Receipt 的 trusted admission、全局
  consume-once claim、Process provenance 与 `running` 状态在一个 Journal batch 原子完成。统一
  `effect-receipt-owners` tombstone 跨 Process/physical Lease 生效，并由双向 invariant、replay、checkpoint
  与 compaction State 保留；
- Process start 的 planned、starting、pending、dispatched、effect-returned、Receipt-recorded 和 owner-linked
  前缀均有 durable continuation。fresh-JVM matrix 证明每个前缀收敛为唯一 owner、确认外部对象不存在，
  或 Intent Manual + Process orphaned；
- inspection 改为 private Dispatcher ingress 创建的 Kernel-owned `:entity/inspect` special workflow，业务
  operation 只作为 source provenance。pending/dispatched restart 只执行 `inspect!`，不会调用业务
  `execute!`/`reconcile!`；entity kind/ID 在任何 State lookup/hash/compare 前经过 exact strict gate；
- durable scalar 域排除 Float 与所有非 finite Double，Memory/File Journal 在 State 推进前同拒绝；
- Adapter 异常统一投影为 constant-only closed evidence，不读取 raw `ex-data`/hostile getter。release 异常
  产生 terminal failed Receipt，同 Intent 重放不重复 effect；
- independent Journal fold 已实现 release `:intent/manual` 对 Lease 的 `:orphaned` 副作用，并以真实调用计数
  同时验证 Kernel、Journal fold 与外部 observation。

最终验证：`clojure -T:build ci` 为 206 tests、1893 assertions、0 failures / 0 errors，并生成 JAR；
clj-kondo 为 0 error/0 warning，`git diff --check` 通过。soak 100 为 valid/quiescent，report
`validation-report:sha256:28c6bc4dd8ea387aefa56924532dfe757deec4dcdecbc1dbd6cd83fcaad89348`；
chaos 100（seed `20260818`）为 valid/quiescent，report
`validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43`；二者最终
obligation/pending/manual/borrower/process 均为 0。

## Round-13 follow-up 本地修复（2026-08-18）

第十三轮 S13-1～S13-7 已转为生产约束与长期反例 Gate：

- `:process/start` 缺少 Kernel owner 时在 append/Adapter 前拒绝；live Process external identity 对完整
  Intent/owner/Generation/Activation/domain/fence provenance 做 content addressing，并在 in-memory 与
  fresh-JVM stop/inspect 上共同校验 PID、start instant 和 owner；
- stop Recovery ID 由完整 Process/start Receipt/token provenance 生成。Process 与 Recovery parent/token
  建立双向 invariant，已有 ID 不匹配时在首次 stop admission 拒绝；
- execute/reconcile/recover/inspect 统一为 result protocol v2 的 exact、tagged、versioned、subject-bound
  disjoint union；Recovery `failed`/`conflict`/`unknown` 绝不写 step success 或 complete；
- canonicalizer 升为 v3，durable admission、content hashing 与 Memory/File Journal append 共同依赖严格
  UTF-8 byte fixed point；孤立 surrogate 在 offset/state 推进前同拒绝；
- independent effect oracle 补齐 Process task begun/completed/cancelled 事件与 terminal result/reason；
- Recovery result 以稳定 request key 查询 State/Journal commit 事实。post-commit hook 异常不再把已提交
  success 改写为 Manual；append-uncertain 留给 replay，同 runtime 不重复 effect。

十二条第十三轮命名反例均通过，跨 Memory/File backend differential 已包含在 UTF-8 Gate。最终完整 CI 为
227 tests、2022 assertions、0 failures / 0 errors；JAR 构建及 `unzip -t`、clj-kondo 0 error/0 warning、
`git diff --check` 均通过。soak 100 为 valid/quiescent，report
`validation-report:sha256:1ffb7a25a973c63319cf28fa5c51b2c49190356fdb9f89cd835062b53d9be8ec`；
chaos 100（seed `20260818`）为 valid/quiescent，report
`validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43`；二者最终
obligation/pending/manual/borrower/process 均为 0。

S13-1～S13-7 恢复为实施者本地条件化关闭；这不授予未参与实现者 L5，也不完成 R9。跨进程 writer
fencing、真实目标 Adapter/Journal/Process/容器证据、1000+ 轮目标 chaos 与 marker trust/OS 差异继续
pending；项目仍只能表述为“面向论文同等效果的实现原型”。

S10-3 继续保持关闭；S10-1、S10-2、S10-4、S10-5 恢复为“实施者本地条件化关闭”。这不授予 L5，
也不改变 R9、跨进程 fencing、真实 Adapter/容器和目标环境证据 pending；发布级别仍为实现原型。

## Round-14 follow-up 本地修复（2026-08-18）

第十四轮 S14-1～S14-7 已转为生产约束和十四条长期反例 Gate：

- execute failure 现在是互斥的 `:not-applied`/`:possibly-applied` 代数；前者禁止任何外部效果字段，
  后者必须携带完整 subject-bound external-ref、result 和 Recovery token，并原子建立 Process、owner、
  provenance 与可恢复 continuation；
- inspection 保留完整 tagged result。`:present` 使用 exact、external-ref-bound envelope，Process observation
  还必须精确闭合 PID、liveness 和完整 Process identity；Supervisor 只按 status 分支；
- Process marker 使用 canonical v2 格式并绑定完整 Intent subject、Receipt subject、external identity、
  owner、Generation、Activation 与 Fence；合法旧 marker 与当前 subject 不同会 conflict，不能 adoption；
- late-command Recovery 对完整 command ID、Run、Generation/Activation、Intent/Receipt、token graph 与
  provenance 内容寻址；Command 与 Recovery 具有双向指针，`cleaned?` 只读取本命 Recovery 的 durable
  completed 事实；
- FileJournal frame 与 checkpoint 从原始 bytes 做严格 UTF-8 decode、strict EDN admission 和 canonical byte
  equality；有效 checksum/hash 不再授权非规范 bytes 重放；
- Process task terminal history 由 Kernel 专用事件维护，公开 audit 不能写保留 task type；独立 fold 要求
  terminal 之前存在 active begun；
- Recovery 边界覆盖 hostile `Throwable`。可捕获的 `Error` 消费 reservation 并 durable Manualize；真正导致
  JVM fail-stop 的错误仍按同一 durable reservation/idempotency crash 语义在重启后处理。

十四条第十四轮命名反例全部通过；最终完整回归为 241 tests、2086 assertions、0 failures / 0 errors，
`clojure -T:build ci` 成功生成 JAR，`unzip -t` 无 archive error，clj-kondo 为 0 error/0 warning，
`git diff --check` 通过。soak 100 为 valid/quiescent，report
`validation-report:sha256:8f1faa498509a9750819ab88f27e69b05f972aec464955a15a3479b026490340`；
chaos 100（seed `20260818`）为 valid/quiescent，report
`validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43`；二者最终
obligation/pending/manual/borrower/process 均为 0。

S14-1～S14-7 仅恢复为实施者本地条件化关闭。报告原有 FAILED 判定保留为复核历史；R9、真实目标
Adapter/Journal/Process/容器、跨进程 writer fencing、1000+ 轮目标 chaos 与未参与实现者 L5 继续 pending，
项目仍只能表述为“面向论文同等效果的实现原型”。

## Round-12 follow-up 本地修复（2026-08-18）

第十二轮 S12-1～S12-7 已转为代码约束与长期反例 Gate：

- Process start Intent 创建批次同时写入 `Process -> start Intent` reservation；同 owner 的第二个 live
  Intent 在 append/effect 前拒绝。dispatch/reconcile 时重新检查 Process 状态、reservation、Generation、
  Activation 与 Fence；Receipt claim 与 start provenance 继续原子提交；
- dispatch、reconcile、restart 与 Supervisor 共用 effect-entry gate。inspection 只允许 pending/dispatched
  且 subject 非终态、authority current；公开 reconcile 只能进入 inspection executor；
- execute/reconcile/recover/inspect 分别具有闭合返回 grammar。Receipt attribution、content ID、status 和
  Kernel pure admission 在结果发布前完成；语义非法结果 durable Manual/block，Journal crash/outage 保留
  同 idempotency reconciliation；
- ProcessAdapter 用 marker 中的 PID、start instant 与 operation identity 经 `ProcessHandle` fresh-JVM
  观察，区分 present/absent/conflict/unknown；
- Symbol/Keyword 只有在 canonical encode/read 后与原值相等才属于 durable scalar；
- independent Journal fold 独立重建 Process reservation/status/provenance、`effect-receipt-owners` 与
  `consumed-acquisition-receipts`，最终 observable 明确比较这些 ownership；
- Recovery result publication semantic failure 使用固定 `:recovery/result-publication-failed`，清空
  reservation 并 durable Manualize。

上述结论仍是实施者本地条件化关闭。S10-3 保持关闭；S10-1、S10-2、S10-4、S10-5 与更广 ownership
oracle 在覆盖本轮反例后恢复为本地 Gate 关闭。R9、跨进程 writer fencing、真实目标 Adapter/容器、marker
trust/OS 差异和未参与实现者 L5 继续 pending；项目仍只能表述为“面向论文同等效果的实现原型”。

最终本地复验：`clojure -T:build ci` 为 215 tests、1992 assertions、0 failures / 0 errors，并成功构建
JAR；clj-kondo 为 0 error/0 warning，JAR `unzip -t` 与 `git diff --check` 通过。soak 100 为
valid/quiescent，report `validation-report:sha256:28c6bc4dd8ea387aefa56924532dfe757deec4dcdecbc1dbd6cd83fcaad89348`；
chaos 100（seed `20260818`）为 valid/quiescent，report
`validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43`；二者最终
obligation/pending/manual/borrower/process 均为 0。

## Round-15 follow-up 本地修复（2026-08-19）

第十五轮 S15-1～S15-6 已落实为统一的生产约束和十四条长期反例 Gate：

- 普通 Intent 不再允许 `:possibly-applied`；只有已在 effect 前预留唯一 Process owner 的 start Intent
  可以发布部分效果 Receipt；
- Process Receipt 的 external-ref、result PID/identity、完整 Intent subject、owner 与 Recovery token payload
  必须精确指向同一物理对象；stop/recover 只消费该对象 authority；
- 部分成功的 Process 进入非终态 `:cleanup-required`，保留 borrower、pending obligation 和 live-resource
  计数；Supervisor 必须完成 Recovery，或形成 durable Process/Recovery Manual；
- late-command Recovery ID 只由持久化的 immutable authoritative preimage 计算，normalized 执行 token 不再
  反向改变 identity；重启前后的重复投递均命中同一 Recovery；
- Process task ID 必须是非 nil strict EDN，重复 begin 在 append 前拒绝；有 in-flight task 的 stop 在写入
  draining 前失败，Kernel 与独立 fold 的因果语法一致；
- Memory append、File append、restart、checkpoint 与 compaction 共用 batch admission，统一检查 exact schema、
  canonical batch/hash、offset/event-count、首锚点、request-key 和 event-id 唯一性。

第十五轮十四条命名反例全部通过。最终 `clojure -T:build ci` 为 255 tests、2157 assertions、
0 failures / 0 errors，并成功构建 JAR；`unzip -t` 无 archive error，clj-kondo 为 0 error/0 warning，
`git diff --check` 通过。soak 100 为 valid/quiescent，offset 1304，report
`validation-report:sha256:8f1faa498509a9750819ab88f27e69b05f972aec464955a15a3479b026490340`；
chaos 100（seed `20260818`）为 valid/quiescent，offset 1762，report
`validation-report:sha256:dd5f998dc85417e54dfe2948d4499cea111b779499874165b0880933f2039d43`；
二者最终 obligation/pending/manual/borrower/process 均为 0。

S15-1～S15-6 仅恢复为实施者本地条件化关闭；第十五轮报告原有 FAILED 判定保留为复核历史。
R9、真实目标 Adapter/Journal/Process/容器、跨进程 writer fencing、1000+ 轮目标 chaos 与未参与实现者
L5 继续 pending，项目仍只能表述为“面向论文同等效果的实现原型”。

## Round-16 follow-up 本地修复（2026-08-19）

第十六轮 S16-1～S16-6 已落实为六组共同机制和十二条长期回归 Gate：

- 公开 `:process/change-status` 不能再写入 `:orphaned`。只有持有 Dispatcher capability 的 inspection
  workflow 才能提交该转换；Kernel 在同一批次重新校验 trusted terminal Receipt、显式 `:absent`、Process
  ID、source Receipt、external-ref、完整 start subject 与 current authority，然后记录 inspection Receipt
  指针并释放 borrower；
- late-result 入口只接纳 exact transport envelope。Command、Run 与唯一 trusted terminal Receipt 均从
  Kernel State 解析；调用方 Receipt 副本如存在必须 exact equal。删除、替换或修改 token/Receipt 会在
  Journal append 和 Adapter effect 前拒绝，仅提交 command ID 也会使用权威 token 建立同一 durable Recovery；
- Process Recovery token 在 Receipt admission 时校验 exact outer keys、release type、adapter、handler/version、
  Catalog/runtime、Fence 和 payload subject。Supervisor 对 adapter unavailable、Recovery pre-plan 失败与
  Recovery Manual 都形成 durable Process Manual；
- `cleanup-required` 同时属于 progress projection 与 Kernel timeout pending grammar。物理 Process 超时进入
  `:manual-reconciliation` 并释放 borrower，不再用无 absent evidence 的 orphan 伪装终结；
- Process task ID 采用永久 consume-once tombstone。terminal 后不能再次 begin，迟到 terminal 也不能命中
  新生命周期；Kernel、independent fold 与 `valid-state?` 共同校验 used/active/history closure；
- Journal admission 要求 batch 的 request-key/reply 与唯一、末尾、exact-schema 的
  `:request/committed` event 相等，并在 append/replay 前关闭已知 event type 与可迁移 schema envelope。
  Memory/File、restart、checkpoint 和 compaction 复用相同语义 validator。

第十六轮十二条命名反例全部通过。最终 `clojure -T:build ci` 为 267 tests、2230 assertions、
0 failures / 0 errors，并成功构建 JAR；`unzip -t` 无 archive error，clj-kondo 为 0 error/0 warning，
`git diff --check` 通过。soak 100 为 valid/quiescent，offset 1304，report
`validation-report:sha256:8f1faa498509a9750819ab88f27e69b05f972aec464955a15a3479b026490340`；
chaos 100（seed `20260818`）为 valid/quiescent，offset 1776，report
`validation-report:sha256:e20f556cce03cc6ccd51d453cd95d8a4676039ef92995c015e844f4d46faa565`；
二者最终 obligation/pending/manual/borrower/process 均为 0。

S16-1～S16-6 因此仅恢复为实施者本地条件化关闭；第十六轮报告原有 FAILED 判定保留为复核历史。
R9、真实目标 Adapter/Journal/Process/容器、跨进程 writer fencing、1000+ 轮目标 chaos 与未参与实现者
L5 继续 pending。当前环境没有 `$consult-expert` skill/tool，因此没有把本轮实施者记录冒充独立专家签署。

## Round-17 follow-up 本地修复（2026-08-19）

第十七轮 S17-1～S17-8 已落实为八组生产约束和十四条长期回归 Gate：

- external Process 的 `failed`/`revoked` 仍是 cleanup obligation；`stopped` 只接受同一 start subject 的
  completed Recovery（包括 Transition 共享 Recovery）或 current trusted absent inspection；
- closed Run 的 completed Command/Receipt/token 可由 Supervisor 重建唯一 late Recovery；缺 Dispatcher 的
  late-result 在零 append/effect 前拒绝，不再用 audit 代替 continuation；
- Command issue 持久化 Kernel 重算的 result domain、writer schema/fence 与 delivery ID；active delivery 使用
  稳定 reducer idempotency key，并以 `:command/result-delivered` 形成 restart-stable consume-once marker；
- Process start Receipt 把 adapter 与 exact built-in cleanup handler/version 绑定；linked Recovery 的 completed、
  explicit Manual 和 retry-exhausted Manual 都与父 Process 在同一 event batch 终结；
- Process register 拒绝 caller-supplied task sets/history，evolve 无条件从空集合开始；terminal task 必须存在唯一、
  更早的 durable begun；
- 每个 event ID 由 request-key、batch index 和无 ID/schema body 重算；末尾 committed event 保存 canonical command
  witness。Coordinator 在 Memory/File/restart/checkpoint/compaction 的 post-migration 入口逐 batch 重新执行
  `kernel/decide`、比较完整 event/reply，并运行 `validate-next-state`，因果不可达历史不能成为 Kernel authority。

第十七轮十四条命名 Gate 为 14 tests、74 assertions、0 failures / 0 errors；原 90 为手工抄录错误。最终 `clojure -T:build ci` 为
281 tests、2305 assertions、0 failures / 0 errors，并成功构建 JAR；`unzip -t`、`git diff --check` 通过，
clj-kondo 为 0 error/0 warning。soak 100 为 valid/quiescent、offset 1304，report
`validation-report:sha256:537ca869fb772d9b0d378264413eeb3518230545b8755d6ed862b0fdec930cba`；chaos 100
（seed `20260818`）为 valid/quiescent、manual 0、offset 1776，report
`validation-report:sha256:e20f556cce03cc6ccd51d453cd95d8a4676039ef92995c015e844f4d46faa565`；二者最终
obligation/pending/manual/borrower/process 均为 0。

S17-1～S17-8 只恢复为实施者本地条件化关闭，原报告 FAILED 判定保留为复核历史。R9、真实目标
Adapter/Journal/Process/容器、跨进程 writer fencing、1000+ 轮目标 chaos 与未参与实现者 L5 继续 pending；
当前环境仍没有 `$consult-expert` skill/tool。

## Round-18 follow-up 本地修复（2026-08-19）

第十八轮 S18-1～S18-6 已落实为同一组 authority、效果与持久化闭包：

- Process public register 使用 exact allowlist；orphan/stopped/invariant 共用 full-subject、source Receipt、
  external-ref、Intent/operation、Generation/Activation/Fence current-authority predicate；
- Command result delivery 改为 trusted Application capability 驱动的 durable
  `reserve -> Reducer/AppEventLog effect -> application effect Receipt -> terminal`。target 绑定 application
  authority、AppEventLog、domain registration、Intent、schema/fence；公开 marker 在 append 前拒绝；
- completed-but-undelivered Command 保留 borrower 并进入 progress/ranking/timeout/quiescence。Run closed 或
  Generation revoked 共用 late predicate；cleanup 使用 effect 发生时固定的 cleanup Fence，completed/Manual
  才释放 Command borrower；
- Journal batch 引入独立 `:journal/format-version 2`，checkpoint State schema 提升为 2。hash-valid legacy/future
  format 在 File open 时以 `:journal/format-unsupported` 无损失败，只有物理 torn/corrupt tail 才可截断；

## Round-19 checkpoint 兼容矩阵（2026-08-20）

当前 checkpoint State schema 为 3。该版本删除所有持久化派生索引
（`:lease-owner-index`、`:pending-intent-ids`、`:root-pin-counts`、`:borrow-index`），
因此是有意的持久化兼容性断点，而非透明重构：

| 输入 | schema 3 runtime 行为 | Journal 修改 |
|---|---|---|
| schema 3 checkpoint + schema 3 anchor | 验证并恢复 | 无 |
| schema 2 checkpoint envelope | `:checkpoint/schema-unsupported` | 无 |
| Journal 中 schema 2 checkpoint anchor command witness | replay 外层返回 `:journal/unproducible-batch`，根因为 `:checkpoint/anchor-mismatch` | 无 |
| future/unknown checkpoint schema | `:checkpoint/schema-unsupported` | 无 |

schema 2 不做原地升级；部署升级前应保留旧 runtime 完成恢复/导出，再由 schema 3 runtime
建立新 Journal/checkpoint 世代。checkpoint 创建 API 不再接受调用者提供 schema，始终由 Kernel 当前版本派生。
- Catalog Runtime Artifact 对 adapter contract 使用 exact、versioned grammar，并在 Process effect 前解析
  `(adapter, operation, recovery/type) -> (handler, version)`；Receipt admission 从已认证 Build Artifact 再次验证；
- 新增 content-addressed gate evidence runner。第十八轮十四条 Gate 的生成证据保存在
  `doc/evidence/round-18-gates.edn`，为 14 tests、43 assertions、0 failures / 0 errors，report
  `gate-evidence:sha256:c627d25e3d4279de849d751a44dc9a6f6c16d823925640f084988ff6a4c1fda5`。

最终 `clojure -T:build ci` 为 295 tests、2345 assertions、0 failures / 0 errors，并成功构建 JAR；
`unzip -t`、`git diff --check` 通过，clj-kondo 为 0 error/0 warning。checkpoint schema=2 的
Memory/File/restart/compaction 与四个 fresh-JVM crash prefix 亦包含在该全量结果中。
soak 100 为 valid/quiescent、offset 1304，最终 obligation/pending/manual/outbox/borrower/process 均为 0，
report `validation-report:sha256:537ca869fb772d9b0d378264413eeb3518230545b8755d6ed862b0fdec930cba`；
chaos 100（seed `20260818`）为 valid/quiescent、manual 0、offset 1776，最终上述集合归零，report
`validation-report:sha256:e20f556cce03cc6ccd51d453cd95d8a4676039ef92995c015e844f4d46faa565`。

本地代码 Gate 已关闭 S18-1～S18-6 的报告反例；原第十八轮 FAILED 判定仍作为复核历史保留。R9 目标环境、
真实 Adapter/Journal/Process/容器、跨进程 fencing、长期目标 chaos 与未参与实现者 L5 继续 pending；当前环境
没有可调用的 `$consult-expert` skill/tool，未把实施者自检冒充独立签署。

## Kernel 简化第一批（2026-08-20）

按 `kernel-simplification-plan-v0.3.zh.md` 完成了 KS0–KS2、KS3-A/B 与 KS4 的本地实现：

- `kernel.shared` 统一 leaf constructors、workflow grammar/control 与 borrower 构造；Outbox 不再接收
  service-locator dependency map；
- Recovery 的 admission、reserve/effect authority、command admission、evolve 与领域 invariant 收口到
  `kernel.recovery`，四个边界共用 phase-aware `parent-errors`；
- Generation release 的 obligation completion、command admission 与 evolve 收口到
  `kernel.generation-release`，Generation lifecycle 与 resource liveness 分别由小型叶子模块承载；
- Process start Receipt、Recovery token 与 cleanup exact subject 收口到 `kernel.process-inspection`；
- Progress kind/table inventory 只在 `progress-spec` 维护，timeout admission 与 pending discovery 共用；
- 顶层公开 `defn` 从 36 降到 15，`kernel.clj` 从 5508 行降到 3871 行，Kernel 代码族从
  6120 行降到 5794 行。State、command、event、错误类型、checkpoint schema 3 与 Journal format 2 未改变。

完整 `clojure -T:build ci` 为 301 tests、2371 assertions、0 failures / 0 errors，并成功构建 JAR；
`unzip -t`、`git diff --check` 通过，clj-kondo 为 0 error/0 warning。KS3-C 仍需把 Process/Inspection
command、evolve 和领域 invariant 全部迁入垂直模块，KS5 仍需把顶层 invariant 收成聚合层；本批未重跑
soak/chaos 或生成新的 content-addressed G2/G3 evidence，因此只记为实施者本地 partial closure。
当前环境没有 `$consult-expert` skill/tool，本记录不构成独立 L5、目标环境 L3 或发布批准。

## Kernel 简化完成（2026-08-20）

KS3-C、KS5 与 KS7 已继续完成。Process/Inspection 的 command、evolve、exact subject 与领域 invariant
现在由 `kernel.process-inspection` 垂直拥有；Generation release invariant 由
`kernel.generation-release` 拥有。顶层公开 `invariant-errors` 仅聚合 global/cross-domain、Recovery、
Generation release、Process/Inspection 与 Outbox 五个来源。

自洽实现快照为 commit `200c461fb821a0a56a904974ff42fa4a64eb410f`；SHA 回填保存在后续独立账本
commit，避免实现 commit 自引用。

最终账本为：`kernel.clj` `5508 -> 3157`；完整 Kernel 代码族明确计入 `progress_spec.clj` 与
`kernel/event_types.clj`，为 `6120 -> 5800`；主文件公开 `defn` `36 -> 14`，`ns-publics`
`33 -> 24` 并由精确 allowlist 固定。37 个 State slot、Command/Event 覆盖 `66 / 72`、72 个 invariant
关键字保持，checkpoint State schema 3 与 Journal format 2 未改变。KS6 不执行，因为 KS5 预算已经满足，
而删除持久化字段只会增加新的兼容性断点。

补充修复后，`progress-spec/kind-sources` 是包含 `broker-request` 的唯一 inventory；批量 progress discovery
共享一次 cleanup authority ephemeral view。Generation release completion 由唯一
`release-obligation-completion` 投影服务 decision 与 invariant。Kernel evolve 与 Journal ingress 共用 72 项
Event alphabet，并逐项验证 evolve 路由。

最终验证：304 tests、2451 assertions、0 failures / 0 errors；JAR 构建及 `unzip -t`、全仓 clj-kondo
0 error/0 warning、`git diff --check` 全部通过。Round 18 G2 为 14 tests、43 assertions，report
`gate-evidence:sha256:c627d25e3d4279de849d751a44dc9a6f6c16d823925640f084988ff6a4c1fda5`。
新增 allowlist/Event/Progress Gate 为 3 tests、80 assertions，证据
`doc/evidence/kernel-simplification-gates.edn`，report
`gate-evidence:sha256:8bfc6e98ade6ee1cc4df47a89ca94d14375888a9ec228c4707adf214e2dfc377`。
soak 100 为 valid/quiescent 且最终资源归零，report
`validation-report:sha256:c8ef55f1884b9d625676f4bbc2665d93556c3d5decdc668337784960ef0adc4c`；
chaos 100（seed `20260820`）为 valid/quiescent、manual 0 且最终资源归零，report
`validation-report:sha256:d1a5c6f871fecfcb31615d09c36455faf26ba4ee093068a0f90dfc6a28a218f0`。

## Kernel 简化第二轮（2026-08-21）

KS8–KS12 的本地实施已完成。Broker authority 位于 `kernel.broker`；Run/Command/Stream lifecycle、result
delivery closure 与领域 invariant 位于 `kernel.run-command`；Progress liveness/timeout 位于
`kernel.progress-timeout`，而 `progress-spec` 独占 12-kind inventory、record lookup 与批量 authority view。
顶层 Kernel 保留 State/facade、closed-world command/event dispatch、generic owner 与 cross-domain invariant 聚合。

最终显式 family（含 `progress_spec.clj`）为 5678 行、5610 非空代码行、314868 bytes；主 `kernel.clj`
2032 行，最大顶层函数 391 行。相对第二轮基线分别为 `-122/-120/-7125`，主文件 `-1125`。API 与合同保持
`24 ns-publics / 14 public defn / 37 State slots / 66 commands / 72 events / 72 invariants / schema 3 / format 2`。

最终 CI 为 305 tests、2488 assertions、0 failures/errors；Round-2、Round 18、补充与 KS12 定向 Gate 分别为
`19/109`、`14/43`、`3/80`、`8/248`。soak 100 与 chaos 100 seeds `20260820`、`20260821` 均
valid/quiescent，manual 和最终 obligation/pending/outbox/borrower/process 归零。最终证据位于
`doc/evidence/kernel-simplification-round-2-final.edn`。

这只关闭本地实施条件。目标环境 L3、真实 Adapter/介质/容器、跨进程 fencing、长期目标 chaos 与未参与实现者
L5 仍 pending；当前环境没有可调用的 `$consult-expert` skill/tool。

## Kernel 简化第三轮（2026-08-21）

KS13–KS16 已按 schema 3 内的事实去重计划完成；KS17 因未获 State schema 4 显式批准而记为
`not-executed`。command runner 直接解析顶层 `case` form，得到 application/trusted/routed `50/16/66`；Event
owner Gate 解析主与 leaf `case` form，保持 72 项 exact owner。顶层 runtime alphabet、Journal ingress 与 Gate
仍共用同一 durable Event 集合。

本轮删除了被 exact closure 严格蕴含的局部检查、只作布尔消费的错误向量、重复状态写入和 leaf 级不可达
unknown-event default；Process Receipt/inspection、Broker readiness、Generation Release、Outbox 与 Recovery
各自复用单一规范投影。`:generation/manifest-consistency` 被 exact activation closure 蕴含，invariant 计数
`72 -> 71`；对应 mutation Gate 证明原反例仍被更强投影拒绝。公开错误类型、validity、State root、schema 与
Journal format 均未改变。

最终账本（review correction 后）为 `kernel.clj 2032 -> 1980`，Kernel family `5678 -> 5548`，非空代码行
`5610 -> 5485`，bytes `314868 -> 307378`，words `21352 -> 20896`，最大顶层函数 `391 -> 387`。API 与其余合同保持
`24 ns-publics / 14 public defn / 37 State slots / 66 commands / 72 events / schema 3 / format 2`。

最终 CI 为 312 tests、2518 assertions、0 failures/errors；JAR 及完整性检查、clj-kondo `0/0`、diff-check
通过。review mutation matrix 为 9 cases / 6 tests / 23 assertions，route/API/progress Gate 为 `3/82`；Round-2 与 Round 18 Gate
分别 fresh rerun 为 `19/109`、`14/43`。soak 100 与 chaos 100 seeds `20260820`、`20260821` 均
valid/quiescent，Manual 与最终 obligation/pending/outbox/borrower/process 归零。最终账本见
`doc/evidence/kernel-simplification-round-3-final.edn`。

这只关闭第三轮本地强制阶段。目标环境 L3、真实 Adapter/Journal/Process/容器、跨进程 fencing、长期目标
chaos 与未参与实现者 L5 仍 pending；当前环境没有可调用的 `$consult-expert` skill/tool。

Review correction `adeaf1fa0ac86b82afb2218ac6316a4cf60e6df7` 恢复 Process table-key closure、schema-3
provenance/inspection 扩展兼容、discriminator-independent acquisition Receipt closure、重复 root-role 计数和
malformed token 的原公开错误顺序。原 characterization 已诚实标记为 source owner inventory；实际 mutation
matrix 单独 content-addressed，并绑定具体 test var。

以上是 schema 3 内的 behavior-preserving refactor 和实施者本地条件化关闭。R9、目标环境 L3、真实
介质/Adapter/容器、跨进程 fencing 与未参与实现者 L5 继续 pending；当前环境无 `$consult-expert`
skill/tool，不能把本记录视为独立签署或发布批准。
