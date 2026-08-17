# 论文定理到 Cordure v0.3 的替换映射

状态：Active。来源：`paper.pdf` 第 4.4 节。本文只登记替换命题和证据，不把 bounded test
称为原论文证明的直接继承。

## Theorem 59 — Preservation

论文命题：任一步 lifecycle rule 都保持 registry well-formedness 的四条性质。

Cordure 替换命题：对公开 command，`decide` 产生的事件经 `evolve` 后保持 I1–I24；非法
command 在 durable append 前失败。

- 替换对象：fiber registry → Kernel State；rule → command/event batch。
- 强制点：`kernel/validate-next-state`、`invariant-errors`、Coordinator append barrier。
- 增强假设：A1 单写者、A2 内容身份、A9 Adapter 中介。
- 证据：全 command inventory、合法/非法公开入口状态机、非法 offset/state 不变。
- 状态：L4 argument。全 command 合法 case、原子非法拒绝及一般性 admission 论证见
  `refinement-argument-v0.3.zh.md`；尚待独立复核。

## Theorem 61 — Recovery exactness

论文命题：在 pairwise independent steps 下，应用 fiber accumulator 精确删除该 fiber 的效果，
保留其它步骤，忽略控制字段。

Cordure 替换命题分成两层：

1. 纯状态 Contribution 的 owner removal 等于从 surviving contributions full refold；
2. 边界效果按各 `≃A` 合同经 idempotency/query/compensation/Manual 收敛。

- 强制点：`fold/remove-owner`、canonical Root、Recovery Token、Outbox/Dispatcher。
- 更改的假设：纯 Fold 需要确定性/冲突合同；物理效果不假设普遍可逆，改用 A7/A8/A12。
- 证据：incremental/full-refold property、Workspace/File DB/Process fresh-JVM matrix。
- 状态：内建 Fold 为 L4 argument；局部 Adapter L3。不可撤销 Emission 只承诺 ledger/Manual，
  不声称原式精确逆。

## Theorem 63 — Ordering

论文命题：consumer 只在依赖已提供时开始；consumer episode 位于 provider 的 active/unloading
区间内；provider withdrawal 等待已解析到它的 consumers。

Cordure 替换命题：Provider readiness Receipt 先于 Generation publish；Run 固定 binding；
provider Lease/Generation 只有在所有 borrower（含 broker in-flight request）释放后才能 release。

- 强制点：content-addressed readiness Receipt、Generation/Broker gates、Borrow Graph、release guard。
- 更改的假设：单步 committed view → immutable Generation binding snapshot；A5 公平调度。
- 状态：L4 argument，局部真实重启 L3；部署 Adapter 事实仍需外部验收。

## Theorem 64 — Resolution coherence

论文命题：一次 transition 的所有 iterations 观察同一 resolution；resolution 改变时要么正常
完成并固定它，要么 divert/raise 并精确 recovery。

Cordure 替换命题：Run/Command/Stream/Intent 在创建时原子复制 Generation、Activation、binding、
Root、Lease 和 fence；旧 Run 不因 cutover 改变；旧 fence 不能产生新的有效边界效果。

- 强制点：Manifest closure invariants、Grant/Intent authority derivation、Adapter fence check。
- 更改的语义：论文 transition iteration → Cordure Run 及其子 borrower。
- 状态：L4 argument。Provider add/remove/fail/change 共同模型和随机 DAG 用于反例搜索。

## Theorem 66 — Progress

论文前提：precedence acyclic、每个 effect 长度有界、名称集合有限；结论包括 no deadlock 和
每个 fiber 的步数有界。

Cordure 替换命题：有限 DAG 中，每个 workflow admission 预留不可增加的有限 work budget；
child spawn 严格消费父预算，每个非终态 obligation 有有限 retry 或 logical deadline，到期进入
Cancel/Revoke/Manual；非 stuttering 内部转换降低 work/retry/deadline 字典序 ranking。

- 强制点：production hard gate、`:progress/timeout`、Supervisor logical-time driver、spawning explorer。
- 明示假设：A3、A5、A6、A7、A8；永久 scheduler stutter 排除在活性结论外。
- 证据：有界模型覆盖 spawn/retry/deadline/Manual/crash stutter，0 dead-end/ranking violation，
  并拒绝无限 spawn、无限 retry 和缺 handler 反例；soak 最终 quiescent。
- 状态：L4 argument；有限模型仍只作为反例搜索，环境公平性保留为明示假设。

## Theorem 73 — Confluence

论文前提：成功静止态、无 failed fiber、pairwise independence、total provision；结论是 canonical
form 和同 orchestration steps 的唯一静止规范形。论文明确排除 failure confluence。

Cordure 替换命题同样分开：

- success confluence：`canonical-build(final-program, durable-inputs, catalog)` 与任意合法独立
  completion schedule 的静止态满足 `≃P`；
- failure containment：失败仅要求作用域隔离、无残留 borrower、明确终态和审计，不要求两个
  失败 schedule 的业务结果相同。

- 强制点：canonical-build、Journal 冲突顺序、独立 completion permutation、fold differential。
- 更改的假设：pairwise independence 必须由 Fold/Adapter contract 明示，不能从不同 ID 推断。
- 状态：L4 argument。75 组跨 Command/Receipt permutation 和共同模型是补充反例搜索。

## 结论边界

原论文的证明不能直接覆盖 crash consistency、外部系统、内容身份、single-writer fencing 或
Candidate 隔离；这些分别由 A1/A2/A4/A7–A13 和 E3/E8/E9 承担。反过来，Cordure 的测试数量
也不能替代论文在其抽象 calculus 内的一般性证明。
