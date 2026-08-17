# v0.3 同等效果实施状态

本表按语义 Gate 而非测试数量记录进度。证据详情见
`proof-obligations-v0.3.zh.md`，合同与前置条件分别见
`equivalence-contract-v0.3.zh.md` 和 `assumption-ledger-v0.3.zh.md`。

| Milestone | 状态 | 已交付 | 未满足退出门 |
|---|---|---|---|
| M0 合同/假设 | 已完成 | 三层等价、四类 Adapter 合同、反例、假设账本、I1–I24 分类、证据降级 | 独立复核属于 M7 |
| M1 共同 Oracle | 本地工作完成，L2；局部系统 L3 | Paper Observable + 真实 Coordinator/Kernel refinement harness、逐步 witness、provider add/remove/fail/change、旧 Run pinning、file-Journal restart、fresh-JVM effect reconcile + canonical-build | 更大状态空间和本轮 bug mutation corpus 仍可扩展；独立复核 pending |
| M2 状态/身份 | 本地工作完成，L4 argument | pre-append barrier、Manifest closure、全 command 合法清单、逐 type 非法原子拒绝、随机 shrinkable 状态机、内容重验、compaction tombstone | 独立复核 pending |
| M3 Candidate | 已实现，未最终验收 | content-verified Build + Catalog Runtime Worker、旧 evaluator 禁用、domain-bound Adapter、opaque secret、trusted-host-only plaintext API | 生产容器、凭证、文件和网络的 L3 对抗证据 |
| M4 恢复 workflow | 本地 workflow 完成；局部 L3 | atomic Generation release/commit/compensation、四分支 reconciliation、11 点 release crash matrix、连续三次 crash、Workspace/File DB/Process 与其他 fresh-JVM 矩阵 | 真实外部 DB/Network 由部署 gate 阻塞；独立复核 pending |
| M5 空间语义 | 本地工作完成，L4 argument | manifest 激活重验、双向 owner closure、durable route operation、冲突后重算、旧 request route pinning | 真实 Provider `≃A` 由部署 gate 阻塞 |
| M6 Progress/规范形 | 本地工作完成，L4 argument | finite spawning budget、handler/retry/DAG gate、logical-time driver、物理 unknown borrower 保留、spawning explorer、canonical-build、生产 refinement | 公平性/存储可用仍为环境假设；独立复核 pending |
| M7 长期/独立验收 | 本地可实施项完成 | 三案例真实 artifact/排空/rollback、cutover soak、本机 1000 轮扩展 chaos、live-resource 上界、CLI 性能/外部 evidence gate | 1000+ 轮目标环境、生产容器/Adapter 证据和 L5 reviewer；本机预检不替代目标环境验收 |

## 修复任务 v0.3 本地基线（2026-08-16）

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

因此 v0.2 的“Phase 0–9 均有实现”只说明功能路径存在，不等于 v0.3 的 E1–E9 Gate
通过。当前发布声明仍限定为“面向论文同等效果的实现原型”；尤其不能自行授予 L5
独立复核，也不能把单个 Workspace 的 fresh-JVM 证据外推到全部 Adapter。
