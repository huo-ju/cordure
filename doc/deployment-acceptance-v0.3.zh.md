# v0.3 目标环境验收与外部阻塞项

状态：验收器已实现；目标环境证据未提供。独立复核按用户要求保持 pending。

## 可执行入口

本地或 CI 可直接运行确定性验证：

```bash
clojure -M -m ca.jhuo.cordure.validation soak 100
clojure -M -m ca.jhuo.cordure.validation chaos 1000 20260816
clojure -M -m ca.jhuo.cordure.validation evidence deployment-evidence.edn
```

可复制 `doc/deployment-evidence-template-v0.3.edn` 开始填写；模板故意全部为 pending/false，
未经目标环境填充时验收必定失败。

前两个命令失败时返回非零进程状态；报告 ID 不含 wall-clock。第三个命令不会根据“看起来像生产”
推断事实，而要求目标部署提交完整证据；缺少任一 Adapter、OS probe、长跑或性能阈值都会列出
所有 `:evidence/error` 并失败。

## Evidence EDN 最小结构

```clojure
{:coordinator/mode :single
 :journal {:fsync? true :failure-model "documented target failure model"}
 :root-store {:durable? true :failure-model "documented target failure model"}
 :catalog/id "catalog:sha256:..."
 :canonicalizer/version 3
 :acceptance/thresholds {:minimum-chaos-iterations 1000}
 :adapters
 {:workspace {:contract/id :target/workspace-v1
              :reconciliation/branches
              #{:applied :not-executed :unknown-queryable :unknown-unqueryable}
              :fresh-jvm-crash-matrix/passed? true}
  :process {;; 同上
            }
  :database {;; 同上
             }
  :network-emission {;; 同上
                     }}
 :candidate-boundary
 {:launcher/enforced #{:cpu :filesystem :network :process-count}
  :probes
  {:infinite-loop {:status :passed :evidence "..."}
   :memory-limit {:status :passed :evidence "..."}
   :fork-process {:status :passed :evidence "..."}
   :host-interop {:status :passed :evidence "..."}
   :path-traversal {:status :passed :evidence "..."}
   :network-egress {:status :passed :evidence "..."}
   :forged-grant {:status :passed :evidence "..."}
   :secret-non-disclosure {:status :passed :evidence "..."}}}
 :long-chaos {:iterations 1000 :valid-state? true :quiescent? true
              :unexplained-leaks 0 :pending-obligations 0}
 :performance {:limit-ms-per-iteration 100
               :observed-ms-per-iteration 80}}
```

实际文件不得只填写布尔值而丢弃原始日志。`:evidence` 应链接或嵌入：镜像 digest、内核/容器配置、
CPU/内存/GC、存储类型、kill 点、外部系统 query、业务幂等键、Receipt、Manual case 和清理结果。
本仓库的 schema gate 只检查证据完整性；证据真实性由目标 CI、制品签名和独立 reviewer 负责。

## 当前明确阻塞

下列事实需要用户指定并授权真实目标环境，不能由本地 JVM/mocks 合法替代：

1. 容器或 OS launcher 对 CPU、filesystem、network、process-count 的实际强制，以及 DNS、
   loopback、metadata service、fork 和 symlink 对抗结果；
2. 生产凭证注入方式和 Candidate 完全不持有 secret 明文的部署证明；
3. 真实数据库和 Network/Emission 系统在每个 crash window 的 idempotency/query/unknown 行为；
4. 目标 Journal/Root Store 的 fsync、原子 rename、介质恢复故障模型；
5. 目标硬件上至少 1000 轮（部署可提高阈值）的长时 chaos 和经批准性能阈值；
6. L5 独立复核签署。

因此这些证据到位前，E3/E8/E9 不能整体升为 L3，项目仍只能使用“面向论文同等效果的实现
原型”表述。验收器的存在不等于验收已经通过。

## 第十一次本地预检补充（2026-08-18）

目标 evidence 的 `:canonicalizer/version` 在该轮仍必须为 `2`，并同时证明 durable scalar policy 拒绝 Float、NaN
和 ±Infinity；只声明版本号不足以证明 backend admission 一致。Process Adapter 的 fresh-JVM evidence 必须
包含 Receipt owner consume-once、Receipt/link 原子批次以及 register/starting/intent-created/dispatched/
effect-returned/receipt-recorded/owner-linked 全前缀。Adapter exception evidence 不得携带 raw ex-data，且必须
证明 terminal 后同 Intent 不重复 effect。inspection evidence 必须单独证明 restart 只调用只读 `inspect!`。

本地确定性 Gate 已覆盖这些结构，但真实目标 Journal、Process/Provider 和容器仍需按本文件提交原始证据；
R9 状态不变。

## 第十二次本地预检补充（2026-08-18）

目标 Process evidence 还必须证明 marker 含可认证 PID、start instant 与 operation identity；fresh-JVM
`ProcessHandle` observation 能区分 present、verified absent、PID-reuse conflict 和 unknown；只有 verified
absent 才可 orphan。测试 harness 的宿主 kill 只是卫生清理，不能作为协议收敛证据。

每个目标 Adapter 必须提交 execute/reconcile/recover/inspect 的版本化 closed result grammar 与 malformed
matrix，证明 `nil`/false/空 map/unknown status/wrong attribution 不会成为假成功或重复 physical effect。
目标 Journal backend 必须证明 Symbol/Keyword fixed-point admission 与 Memory baseline 相同。Recovery evidence
需分别覆盖 semantic publication failure 与真实 append outage。

这些本地实现与测试只是 R9 前置条件；marker trust/checksum、目标 OS PID 行为、跨进程 fencing、真实
Adapter 和容器证据仍 pending。

## 第十三次本地预检补充（2026-08-18）

当前目标 evidence 必须精确声明 `:canonicalizer/version 3`；验收器不再接受仅“存在”的版本字段，也拒绝
version 2。v3 把 canonical EDN、严格 UTF-8 encode/decode 和 EDN reader equality 合并为一个 byte fixed
point。包含孤立 surrogate 的旧值不能迁移为合法 v3 值；旧 v2 artifact/evidence 必须由部署方显式重建，
不得静默复用旧 content ID。

目标 Process 证据还必须覆盖完整 owner/Intent/operation/fence provenance 的 external identity、live identity
唯一性及 namespaced Process ID 的 stop Recovery 无碰撞。四类 Adapter 的结果必须是 exact、tagged、versioned、
subject-bound union；Recovery 的 `failed`、`conflict`、`unknown` 都是非成功终态。Recovery crash matrix 需区分
pre-append、append-uncertain 与 post-commit notification failure，并证明已提交成功不会被 Manualize。

这些仍只是 R9 的前置 schema；真实 marker trust、目标 OS PID 行为、跨进程 fencing、真实 Adapter/存储、
容器隔离、1000+ 轮目标 chaos 与独立 L5 均保持 pending。

## 第十四次本地预检补充（2026-08-18）

目标 Adapter malformed/partial-effect matrix 还必须覆盖 `:not-applied` 与 `:possibly-applied`：前者证明不会
产生外部对象，后者证明 external-ref、Recovery token、Process owner/provenance 与 restart continuation
原子闭合。inspection evidence 必须保存完整 status，并覆盖 present nil/false、wrong external-ref、wrong
PID/start identity、Lease false payload；只有显式 `:absent` 可触发 orphan。

Process marker evidence 必须证明 canonical marker v2 与完整 current subject 比较，覆盖同 intent/op/
idempotency 但不同 owner、Generation、Activation 或 Fence 的合法旧 marker。late-command evidence 必须覆盖
namespaced keyword、string、number、vector/map command ID，并证明每个 cleaned reply 对应自己的 durable
completed Recovery。

目标 Journal/checkpoint/compaction/restart 必须提交原始 byte differential：malformed UTF-8、replacement、
非规范空白/排序即使 checksum/hash 被同步重算也必须拒绝。Recovery matrix 还要覆盖 Exception、
AssertionError、result-validation Error 与 JVM fail-stop；前者形成 durable Manual，后者按 restart/reconcile
证据证明相同 idempotency subject 不产生未归属效果。Task oracle evidence 必须证明 public audit 不能伪造
Kernel history，且缺 begun/重复 terminal 的独立 fold trace 被拒绝。

本地 Gate 只证明实现路径已具备这些约束；真实存储 bytes、ProcessHandle/PID 行为、fatal runtime、跨进程
writer fencing、目标 Adapter/容器、1000+ 轮目标 chaos 和未参与实现者 L5 仍属于 R9 pending。

## 第十五次本地预检补充（2026-08-19）

目标 Process evidence 还必须覆盖普通 Adapter partial-effect rejection，以及 Process partial success 的完整
external-ref/result identity/token payload equality。制造部分效果后，crash/restart 必须显示 Process 保持
`cleanup-required` live、borrower 未释放、quiescence 为 false，并最终由同一对象 Recovery 完成或 durable
Manual；不得用 orphan terminal 掩盖 live OS resource。

late-command evidence 必须保存并重算 immutable `:recovery/identity-preimage`，证明 runtime token normalization
不会改变 Recovery ID，且相同 result 在 restart 前后不产生第二个 Recovery/effect。Task evidence 必须覆盖
nil/duplicate begin 的 pre-append rejection 和 in-flight stop 的零 Journal 前缀。

每个目标 Journal backend 必须用与 append 相同的 batch admission 复验 restart/checkpoint/compaction：exact
schema、canonical batch ID/hash、`to = from + count(events)`、首批 0/checkpoint anchor、跨 frame request-key 与
event-id 唯一性均为必检项。同步重算 hash 的 impossible batch 仍须拒绝或安全截断。

本地 255/2157 CI、JAR、lint、soak 100、chaos 100 和 Memory/File differential 已通过，但只证明仓库实现与
本地 backend。真实存储 crash/atomicity、Process/OS、跨进程 writer fencing、目标 Adapter/容器、1000+ 轮
目标 chaos 与未参与实现者 L5 仍属于 R9 pending。

## 第十六次本地预检补充（2026-08-19）

目标 Process evidence 还必须证明公开 status API 无法 orphan live/cleanup-required 对象；只有绑定完整
Process identity、source start Receipt、external-ref 与 current authority 的 trusted absent inspection 才能
同批 orphan 并释放 borrower。目标 inspection Adapter 必须分别覆盖 present/absent/conflict/unknown、stale
Receipt、stale Fence 和 PID/start identity 不匹配。

late-result evidence 必须以只有 command ID 的 transport envelope 重启投递，证明 token 从 Kernel
authoritative Receipt 恢复；删除、替换、修改 Receipt/token 的副本必须零 effect/append 拒绝。Process token
evidence 要覆盖 outer extra/missing key、wrong type/catalog/runtime/fence/handler 与 payload wrong subject，并
证明任何已接纳 token 不会在 Recovery pre-plan 因同一 authority 再失败。cleanup-required 的 missing Adapter、
pre-plan failure 和 logical timeout 必须在有限步骤内得到 completed Recovery 或 durable Manual。

目标 task oracle 必须证明 terminal execution ID 永久 consume-once，fresh-JVM 后重用与迟到 terminal 均不能
产生事件。每个目标 Journal backend 必须额外验证唯一末尾 `:request/committed` event 与 batch
request-key/reply 相等，并拒绝 missing/unknown/future event type/schema；restart、checkpoint、compaction 与
Memory append 必须给出相同 semantic admission。

本地 267/2230 CI、JAR/unzip、lint、soak 100、chaos 100 和 backend differential 已通过，但只证明仓库实现与
本地 backend。真实存储 crash/atomicity、Process/OS、跨进程 writer fencing、目标 Adapter/容器、1000+ 轮
目标 chaos 与未参与实现者 L5 仍属于 R9 pending。

## 第十七次本地预检补充（2026-08-19）

目标 Process evidence 必须覆盖 `running -> failed/revoked` 后仍可发现 cleanup obligation，并证明 stopped 的
completed Recovery token 与 start subject exact-equal；共享 Transition Recovery 也必须逐 Process 提供 subject
证据。目标 Supervisor 应在 fresh process 中只凭 Journal 枚举 closed Run 的未清理 command Receipt，并在缺
Dispatcher/Adapter 时零效果拒绝或 durable Manual，而不是 audit-only 成功。

目标 active delivery evidence 必须检查 wrong domain/schema/fence 在 Reducer write 前拒绝，并用 stable delivery
ID 验证进程内、restart 后及 marker publication crash 的重复投递均为 stutter。Process handler evidence 必须按
目标 adapter/operation 固定 handler/version；task evidence 必须从空注册状态证明每个 terminal 有唯一较早 begun。

每个目标 Journal backend 必须把原始 bytes 当作不受信输入：migration 后重算 occurrence event ID，复验唯一末尾
request envelope，并从 checkpoint 前态按 batch 重跑 canonical command。无法由 `kernel/decide` 产生、reply 与
tombstone 分叉或 next-state invariant 失败的前缀不得成为 runtime authority；Memory/File/restart/checkpoint/
compaction 必须给出同一判定。

本轮本地十四条 Gate 为 14/74（原 90 为手工抄录错误）；完整 CI 为 281/2305，JAR/unzip、lint 0/0 与 diff check 通过。soak 100 为
valid/quiescent、offset 1304，report `validation-report:sha256:537ca869fb772d9b0d378264413eeb3518230545b8755d6ed862b0fdec930cba`；
chaos 100（seed `20260818`）为 valid/quiescent、manual 0、offset 1776，report
`validation-report:sha256:e20f556cce03cc6ccd51d453cd95d8a4676039ef92995c015e844f4d46faa565`。真实介质
crash/atomicity、Process/OS、跨进程 writer fencing、目标 Adapter/容器、1000+ 轮目标 chaos 和未参与实现者
L5 仍属于 R9 pending。

## 第十八次本地预检补充（2026-08-19）

目标验收必须复现 trusted delivery 的 reservation/effect/terminal 全部崩溃前缀，并让第二个独立
ReducerRuntime/AppEventLog 在 effect 前因 authority/registration 不匹配而拒绝。必须同时核对 Journal、Kernel
delivery、AppEventLog input/state-advanced 与 previous/next Root commitment。

目标 Process 验收必须覆盖 register privileged-field 注入、跨 Process/owner/Generation/Fence absent Receipt、
revoked Generation + running Run 的 late cleanup，以及 cleanup 失败后的 durable Manual。自定义 Adapter/version
必须从部署使用的 trusted Catalog contract 解析，缺失 contract 要在 OS effect 前失败。

每个目标 Journal backend 必须用真实旧格式 fixture 验证 open 失败前后 bytes 相同；unsupported semantic format
禁止 truncate，物理坏尾 repair 与 offline atomic upgrade 分开测试。第十八轮本地 evidence 为 14/43，report
`gate-evidence:sha256:c627d25e3d4279de849d751a44dc9a6f6c16d823925640f084988ff6a4c1fda5`。
完整 CI 为 295/2345，JAR/unzip、lint 0/0 与 diff check 通过。soak 100 为 valid/quiescent、offset 1304，
最终 obligation/pending/manual/outbox/borrower/process 均为 0，report
`validation-report:sha256:537ca869fb772d9b0d378264413eeb3518230545b8755d6ed862b0fdec930cba`；
chaos 100（seed `20260818`）为 valid/quiescent、manual 0、offset 1776，最终上述集合归零，report
`validation-report:sha256:e20f556cce03cc6ccd51d453cd95d8a4676039ef92995c015e844f4d46faa565`。
这些本地结果不替代 R9 目标环境与未参与实现者 L5。
