# Cordure 纯函数实验内核 v0.4 实施状态（含 RuntimeBundle）

- 状态：FK0–FK7、RuntimeBundle 后续扩展、自动 Gate 与主代理独立复核均已完成
- 实施基线：`9da3c72`（`Harden current runtime contracts`）
- 实施日期：2026-08-30
- RuntimeBundle 扩展日期：2026-08-31
- 发布授权：无
- 规范：[开发计划 v0.4](functional-kernel-development-plan-v0.4.zh.md)

## 结果

v0.4 已用一个普通值函数内核替换 v0.3 运行平台：

```text
Program --compile-program--> Generation --run + handler registry--> Result

Contributions --refold + fold registry--> Root

Snapshot = {:generation ... :contributions ... :root ...}

Program + registries + Contributions --prepare-runtime--> RuntimeBundle
RuntimeBundle --run-runtime--> Result
```

`compile-program` 负责 Program shape、Provider 索引与解析、binding totality、
全图 cycle 检查、dependency graph 和逐 entry execution plan。`run` 在调用前
验证整个 Generation 的 closure，并按已编译 plan 传递求值、按 component 在
单次 Run 内共享结果。`refold` 负责 owner 展开、稳定身份排序、target 分组、
fold registry 解析和 Root 组装，包括空 target。`prepare-runtime` 把编译、全部
component handler 非执行预检和完整 Refold 合成一个不可变 RuntimeBundle；
`run-runtime` 只使用该 bundle 固定的 Generation 与 handler registry，并再次
重验手工 bundle 的 Generation、引用 registry、Refold 关系与 shape 合同；Root
value 是否等于 fold 输出只信任 `prepare-runtime`。

公开 namespace `ca.jhuo.cordure` 导出 `compile-program`、`run`、`refold`、
`prepare-runtime` 和 `run-runtime`。
最终保留 `ca.jhuo.cordure.functional.*` 名字，用它标识无 I/O、无 ambient state
的 core 边界；它不是可选 runtime。Program 演进直接使用 `assoc-in`/`update-in`，
因此旧 `impact-analysis`/`apply-patch` 没有带来足以抵偿额外 API 的直接用例，
未予保留。

## FK 阶段

- FK0：冻结计划第 4 节合同与四条端到端场景；确认基线 20,210 行生产源码、
  16,802 行测试、359 tests / 3,018 assertions 和 lint 0/0。
- FK1：完成三层 Program → Generation → Run 与单次 Run 共享依赖。
- FK2：完成推断/显式 binding、错误矩阵、多 entry、全图 closure 和随机 DAG
  性质测试。
- FK3：用两个不可变 Generation 和普通 `assoc-in` 完成版本固定与 Program 演进。
- FK4：完成 multi-owner/multi-target 全量 Refold、空 target、冲突和 owner removal
  性质。
- FK5：切换 public API、README、整合示例、snapshot，并加入动态 test/lint/
  namespace-load/architecture/JAR Gate。
- FK6：删除旧 orchestration、外部资源与安全平台、Module/证明/证据平台、旧
  tests/scripts/reference model 和 SCI；论文 PDF 保留。
- FK7：重跑全部直接、失败和生成式测试，审计文档、依赖、namespace、JAR 与
  diff；未参与实施的主代理已完成最终独立架构/code review。

## 性质证据

| 性质 | 当前直接证据 |
|---|---|
| C1 编译确定性 | 同一 Program 重复编译相等 |
| C2 binding 完整 | 缺失、歧义、显式不存在/不 total 错误矩阵 |
| C3 Generation 闭合 | 所有 components、bindings、graph、entries、plans 的全局 closure 负例 |
| C4 图可求值 | 随机 DAG 的独立 reachability oracle 与 Provider-before-Consumer |
| R1 遵循 binding | 传递依赖注入和显式 Provider 选择 |
| R2 Run 局部共享 | 同 Provider 多 consumer/多 local dependency，跨 Run 不缓存 |
| R3 Generation 固定 | old/new Generation 同时存在并分别观察 v1/v2 |
| R4 RuntimeBundle 固定 | 同 key 的 old/new handler/fold 实际函数分别产生各自 Result/Root；手工 bundle 的 Generation、引用 registry、Refold 关系、shape 与 Root target keys 会重验 |
| F1 Refold 确定 | 不同 map 构造顺序得到相同有序 Root |
| F2 Owner removal | 生成式删除 owner 后对剩余输入直接重建 |
| F3 多 target 隔离 | capture fold 只收到自身 target records |
| S1 Snapshot 往返 | 当前可信 EDN 生成式往返，并可继续 run/refold |
| B1 边界显式 | 动态源码 architecture Gate 与 namespace-load Gate |

Handler 和 fold 自身抛出的异常按对象 identity 原样传播；registry 缺失或不可
调用以及内核数据关系错误使用结构化 `ex-info`。Compiler 错误数据不保留任意
原始输入或宿主对象。

## 最终动态指标（RuntimeBundle 扩展后）

- 生产源码：854 行，6 个 namespace；
- 测试源码：996 行，5 个 namespace；
- 权威测试：43 tests、198 assertions，另执行 3 组各 100 次的生成式性质；
- 顶层 façade 公开入口：5 个 var；
- 运行依赖：1 个（Clojure）；测试依赖 2 个；build 依赖 2 个；SCI 为 0；
- 文档与论文均位于 Cordure 项目自己的 `doc/`；workspace 拆分后的 Markdown
  总量不作为内核 Gate，避免把 downstream sibling 文档计入内核指标；
- 旧 tests、scripts、evidence、reference model：活动树中均为 0。

最终 Gate：

- `clojure -T:build test`：43 tests、198 assertions、0 failure、0 error；
- `clj-kondo --lint src test`：0 error、0 warning；动态 production namespace load、architecture（含限定符绕过自测）和 `git diff --check`：通过；
- `clojure -T:build ci`、`cordure-0.4.0-SNAPSHOT.jar`、`unzip -t` 与 `/tmp` JAR-only load（5 个 `ns-publics`）：通过；
- Markdown 本地链接检查及教程 8 个外链 HTTP 200：通过；生产/测试/文档 LOC、namespace、API 与测试指标动态复算匹配；
- 主代理独立 adversarial script：全组件验证先于 handler/fold 执行、same-key handler/fold 旧新版、手工 forged Root 受信边界、低层 Var 和 5 个 `ns-publics` 均通过；
- FK0–FK7 与 RuntimeBundle 扩展的主代理独立架构/code review：完成。
- 无未解决 review finding。

## 已知限制

- handler/fold registry 是 trusted computing base；内核不证明用户函数纯度、
  确定性、终止或资源界限。
- RuntimeBundle 含函数而不是 EDN snapshot；直接 Var 被拒绝，但普通闭包仍可读取
  ambient state。`run-runtime` 不重新执行 fold，不能证明手写 Root 等于 fold 输出；
  应优先只用 `prepare-runtime` 构造。
- 依赖仅支持 required single-selection；没有 optional/many、异步求值或资源
  lifecycle。
- snapshot 只在调用者把 Contributions 任意 `:value` 与 Root fold 输出也限制为 EDN
  时承诺可信当前 v0.4 值往返；内核不验证该限制，也没有文件 I/O、原子写入、
  校验、migration、来源验证或敌对输入防护。
- 没有 Journal、Checkpoint、crash recovery、retry/cancel、外部效果补偿、安全
  隔离或部署状态机。
- 自动 Gate 与主代理独立 review 均已完成且通过；环境未提供 `$consult-expert`
  能力。主代理 review 不等于生产发布授权，也不冒充外部专家签字。
