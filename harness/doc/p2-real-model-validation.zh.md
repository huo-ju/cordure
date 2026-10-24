# P2.5—P2.6 实施与真实模型验收

- 日期：2026-10-23—24（America/Toronto；事件时间使用 UTC）。
- 范围：继续 [P2.0—P2.4](p2-implementation-status.zh.md)，完成真实 provider、源码生成与修复、升级、重启复用、CLI 和故障恢复验证。
- 状态：**P2.5—P2.6 完成；在本文明确的配置和场景下，第二轮 3/3 完整闭环通过，离线验收全部通过。** 第一轮为 2/3，之前三次试运行也全部保留，不合并成无失败的历史。
- Cordure 内核、五个公开入口及依赖方向未改；UI 等仍留给后续插件。

## 1. 本轮实现

DeepSeek adapter 支持显式 thinking/reasoning-effort 配置，记录实际请求 envelope、规范化回复、provider response id、model、usage 和成功响应耗时。截断响应仍记录已知 usage；超时未取得 usage 时标为未知，不按零计算。凭据只在请求边缘读取，配置和事实保留环境变量名。

authoring 查询补充了公开语义、Clojure 入口调用示例、每个管理 action 的必需参数，以及升级时读取原包的流程。wire JSON 的 reachability 为字符串，worker 入口保持 `:direct`/`:transitive` keyword。示例只说明调用合同，没有预写检查器算法。

worker 返回受长度限制的非可信诊断：load/invoke 阶段、最多 3 层异常原因，每层类名最多 200 字符、消息最多 768 字符，并保留可取得的行列位置。宿主验证诊断结构；诊断不能授权安装，也不包含保留测试的预期答案。候选额度耗尽现在直接结束为 `incomplete / candidate-budget`，不再让模型继续请求生成。

CLI 增加 `list` 和 `rollback`。`list` 只读数据库，不要求旧 host/worker 可重建；显式管理操作由 `app/operate!` 经相同 Agent 事实、工具、发布事务和 continuation 协议执行，不伪造模型回复，也不调用 provider。

成功输出中缺省 `errors` 与空 `errors` 数组按公开合同等价。此修正在首次真实生成之前完成，并将 policy 从 `pure-checker-v1` 升为 `pure-checker-v2`；逻辑断言及图 oracle 未因生成结果而放宽。

## 2. 验收方法与固定配置

每组从独立空 store 开始。任务 A 强制先保存公开的不完整模板并验证，随后由模型自行提交修正源码；这是一条受控失败路径，不代表自然首次生成失败率。任务 B 在同一 `checker/dependencies` plugin-id 下扩展传递依赖，同时保留直接检查。任务 C 在 build JVM 完全退出后启动另一 JVM，禁止保存、验证、安装或回退包。

宿主独立核对实际检查工具的结果。模型说“完成”不等于验收通过。A 的直接检查完整评估包含 17 项，B 的直接及传递检查包含 23 项；每项在独立 worker 执行。原有直接包还作为传递能力收益见证。候选无法读取 evaluator 的答案，生成源码从未由人手修改。

每轮三个全新 store，分别冻结配置；同一轮的三组间不改生产源码、runner、提示词、oracle 或预算。第二轮配置如下：

| 项目 | 正式配置 |
|---|---|
| Provider | `deepseek-flash`，`thinking=enabled`，`reasoning_effort=low`，非流式 |
| 请求预算 | 单次 120 秒，`max_tokens=32768`（包含 reasoning token） |
| 任务预算 | 3 个候选、30 次模型请求、每批 8 次工具调用、总计 600 秒；续做不重置 |
| Worker | 15 秒、512 MiB 总内存、96 tasks、100% CPU；其余限额见[前阶段记录](p2-implementation-status.zh.md#3-运行环境和限额) |
| Policy / suite | `pure-checker-v2` / `namespace-dependencies-v1` |
| Host | `host-588097c0808e155ffef91b1c8841a6169832ebe3219b7ad73bf9519ff2f958d4` |
| Worker identity | `worker-173c5352170cd2f44d5c542dc9a5448ec7168d541ac5ea26d1ce6669f5f16975` |
| Runner SHA-256 | `406f1e0de9498d8dba537f100efe594bb080f08ea2ddc74e880595f6fabcd004` |

库默认单次模型时限仍是 60 秒。第一轮正式配置使用 120 秒、16384 token，runner SHA 为 `be42ecb52e51b7ead77ed18deb737385a847cf405f75d8dc514ee54a99f3afc1`；第三组仍出现 token 截断，因此该轮未通过。第二轮保留 120 秒及任务总预算，将 token 上限改为 32768，并明确要求任务 A 只实现直接检查，将传递遍历留给 B。生产源码、worker、policy 和 oracle 均未改变。

此前试运行还观察到 60 秒超时，以及一个修复请求用完 8192 个 reasoning token 后以 `finish_reason=length` 结束。配置字段依据 [DeepSeek Chat Completion API](https://api-docs.deepseek.com/api/create-chat-completion/)，实际 provider/model 与 usage 以每次响应记录为准。

## 3. 全部真实尝试

没有删除或筛掉失败尝试。前三组用于发现实现、编写合同和预算问题，随后分别执行两轮正式验收。表中每阶段为“候选数 / 模型请求数 / 任务耗时秒”；耗时包含模型、评估和自动续做，不含进程启动与 host 初始化。

| 尝试 | 配置 | A | B | C | 结果 |
|---|---|---|---|---|---|
| [pilot-01](p2-live-evidence/pilot-01/summary.edn) | flash，thinking disabled，8192 / 60s | 3 / 13 / 60.904 | 未进入 | 未进入 | 未安装。候选有入口异常和逻辑错误；模型最终答复为 completed，但宿主独立验收为 false |
| [pilot-02](p2-live-evidence/pilot-02/summary.edn) | v4-pro，thinking low，8192 / 60s | 1 / 5 / 75.404 | 未进入 | 未进入 | 生成修正源码时 model/timeout；该请求 usage 未知 |
| [pilot-03](p2-live-evidence/pilot-03/summary.edn) | flash，thinking low，8192 / 60s | 2 / 8 / 100.169，通过 | 2 / 8 / 206.429 | 未进入 | 升级候选两次未通过传递用例；第三次生成响应被 token 上限截断 |
| [run-01](p2-live-evidence/run-01/summary.edn) | 第一轮，16384 / 120s | 2 / 8 / 105.667 | 1 / 7 / 87.079 | 0 / 4 / 14.456 | A→B→新 JVM C 全部通过；3 个包，revision 2 |
| [run-02](p2-live-evidence/run-02/summary.edn) | 第一轮，16384 / 120s | 3 / 10 / 159.985 | 1 / 7 / 88.902 | 0 / 4 / 10.351 | 全部通过；A 还自主修正一次输出 schema 错误；4 个包，revision 2 |
| [run-03](p2-live-evidence/run-03/summary.edn) | 第一轮，16384 / 120s | 2 / 7 / 200.658 | 未进入 | 未进入 | 候选入口异常，修复响应达到 token 上限；未形成可保存的完整工具调用 |
| [cohort-02-run-01](p2-live-evidence/cohort-02-run-01/summary.edn) | 第二轮，32768 / 120s | 3 / 10 / 115.370 | 1 / 7 / 84.338 | 0 / 3 / 7.641 | 全部通过；4 个包，revision 2 |
| [cohort-02-run-02](p2-live-evidence/cohort-02-run-02/summary.edn) | 第二轮，32768 / 120s | 2 / 8 / 89.943 | 1 / 7 / 89.935 | 0 / 3 / 7.459 | 全部通过；3 个包，revision 2 |
| [cohort-02-run-03](p2-live-evidence/cohort-02-run-03/summary.edn) | 第二轮，32768 / 120s | 3 / 10 / 116.554 | 1 / 7 / 92.358 | 0 / 3 / 6.948 | 全部通过；A 自主修复带行号的语法错误；4 个包，revision 2 |

每个目录都保存 `summary.edn`、所有候选的精确 `.clj` 字节、当时的 `runner.clj` 和 `audit.edn`。源码溯源检查核对包摘要、保存 command 的 source/manifest，以及同一 call-id 对应的模型提交，防止把预写或人工修正源码当成模型生成。

| 尝试 | 记录请求数 | 已知 total tokens | usage 未知请求 |
|---|---:|---:|---:|
| [pilot-01 audit](p2-live-evidence/pilot-01/audit.edn) | 13 | 114345 | 0 |
| [pilot-02 audit](p2-live-evidence/pilot-02/audit.edn) | 5 | 13234 | 1 |
| [pilot-03 audit](p2-live-evidence/pilot-03/audit.edn) | 16 | 171853 | 0 |
| [run-01 audit](p2-live-evidence/run-01/audit.edn) | 19 | 150891 | 0 |
| [run-02 audit](p2-live-evidence/run-02/audit.edn) | 21 | 227568 | 0 |
| [run-03 audit](p2-live-evidence/run-03/audit.edn) | 7 | 95267 | 0 |
| [cohort-02-run-01 audit](p2-live-evidence/cohort-02-run-01/audit.edn) | 20 | 166395 | 0 |
| [cohort-02-run-02 audit](p2-live-evidence/cohort-02-run-02/audit.edn) | 18 | 138608 | 0 |
| [cohort-02-run-03 audit](p2-live-evidence/cohort-02-run-03/audit.edn) | 20 | 197822 | 0 |

[完整尝试账本](p2-live-evidence/ledger.edn)汇总 **9 次尝试、5 次完整 A→B→C、28 个候选、139 次记录的模型请求**；已知 total tokens 为 **1275983**，另有 **1 次 usage 未知**。28 个候选均通过精确源码溯源检查。账本同时检查第二轮三组的 host、worker、runner、provider、policy/suite 和限额完全相同，以及成功组的 revision 0→1→2、C 不生成包和任务预算。

token 合计包含重复上下文和 cache-hit token，不能直接当成计费金额。超时请求可能仍在 provider 端消耗资源。试运行数据库和正式数据库保留在 `harness/target/p2-live/`；pilot-01 原目录另有 `pilot-01-archive` 副本。该目录被 git 忽略，公开验收摘要与全部候选位于本文件相邻的 `p2-live-evidence/`。

## 4. 离线与故障验证

最终分组回归覆盖 **52 个不同测试 / 500 条断言，0 failures / 0 errors**。先完成普通及 worker/管理/进程/身份集成测试 51/302；随后管理组增加“竞争失败后重新评估”和“回退后实际调用旧包”的 6 条断言，单独复测 5/100 全部通过；加上崩溃矩阵 1/192，按最终测试定义去重计数为 52/500。另有一组 100 次性质测试。普通测试和 worker/fault 集成测试均不访问真实 provider。

已有 Cordure `43 tests / 198 assertions`、三组各 100 次性质测试及构建 gate 证据见前阶段记录；本轮 Cordure 源码未修改。最终 Harness clj-kondo 为 0 errors / 0 warnings。

真实进程崩溃测试使用子 JVM 的 `Runtime.halt(67)`，绕过 finally、连接关闭和 shutdown hooks。每个切点都用另一个 JVM 恢复，而非在原进程里重新创建 atom。**14 个切点、192 条断言全部通过**：

| 切点 | 恢复要求 |
|---|---|
| 模型请求已有持久意图、外部结果未知 | 新 attempt，计入原预算，不声称复现原回复 |
| 包源码写入后、manifest 尚未写入 | 不暴露半包，重试形成一个有效包 |
| 包目录已发布、数据库尚未引用 | 重试认领同一不可变包，不重复候选计数 |
| 评估 worker 实际执行中 | 旧 worker 在 service 时限内终止，重启重新评估 |
| evaluation 已保存、工具结果未保存 | 无伪造的接受或安装，可恢复完成验证 |
| publication prepare 后 | 保留旧 revision |
| publication commit 前 | 保留旧 revision |
| publication 事务内部插入安装后 | SQLite 回滚，不留下半套事实 |
| publication commit 后、内存更新前 | 恢复完整新版及唯一 continuation |
| activation 已提交、旧 turn/end 前 | 正确结束旧 turn 并续做 |
| continuation pending | 领取一次，不重复产生 revision |
| continuation claim 事务内部 | claim 回滚为 pending，恢复后联合记录目标 turn/input |
| continuation 已 claimed、模型请求已记录 | 目标版本固定、原任务预算延续 |
| 已安装纯工具 worker 执行中 | 新 attempt 重做纯调用，进程树有界回收 |

测试用准备好的 store 在慢速矩阵中复制，专门将该测试任务 deadline 设为 1 小时；真实模型验收仍为每任务 600 秒。worker 的 15 秒时限和 cgroup 限制没有放宽。

最终矩阵对应证据如下；离线各项及第二轮三组真实模型闭环均已通过：

| 项 | 证据 |
|---|---|
| A1—A3 初始无工具、生成、安装续做 | `:live` classpath 无预写 checker；A 的保存、评估、激活和新 turn 工具结果 |
| A4 拒绝与修复 | 真实模型受控失败；集成测试覆盖语法、逻辑、死循环、超量输出、宿主访问，拒绝后原工具仍可用 |
| A5 能力扩展 | 同 plugin-id 的新 package；直接回归及传递用例全部验证，旧源码保留 |
| A6 版本并存 | X 在工具调用 barrier 等待；Y 发布后 X 仍实际调用旧 package，新 turn 调用新 package；另测 B1 continuation 不被 B2 替换 |
| A7 新进程复用 | 独立 `reuse` JVM，C 候选数 0、包数量与 revision 不变 |
| A8 损坏与不兼容 | 源码缺失/摘要错误、未知 format、host/worker 不兼容；CLI list 保留诊断入口 |
| A9 发布与恢复 | 上述 14 个真实 JVM 崩溃切点 |
| A10 竞争与过期评估 | 两个独立包在同 revision 分别评估，在 publication barrier 竞争；仅一个 CAS 成功，另一方 stale-base；失败方基于新 revision 重新评估，验证本身不覆盖已接受安装 |
| A11 重放与去重 | replay 不调用 hook/model/worker；重复或迟到结果被拒绝；中断恢复保留输入快照 |
| A12 取消与预算 | 模型错误/超时/截断、worker 超时/取消、候选与请求额度终止；原任务计数跨 continuation 延续 |
| A13 回退 | 生产 CLI 和 operator 路径重验旧包，产生单调的新 revision，无模型调用；随后新 Agent turn 实际调用目标旧 package |
| A14 隔离 | 实际文件/网络/凭据不可见、只读包、协议伪造拒绝、内存/任务上限和子进程回收 |

生产 CLI 在 run-01 的副本上运行 `list` 四个 section、`inspect` 和 `rollback`，六条命令均退出 0。移除凭据环境变量后，回退仍完成：0 次模型请求、2 个 turn、17/17 重新验证通过、revision 2→3；正式 run-01 保持 revision 2。[CLI 的 14 项检查](p2-cli-validation.edn)全部通过。

## 5. 复现入口和边界

以下在 `harness/` 执行，真实命令需要预先设置 `DEEPSEEK_API_KEY`，每次使用新的目录名：

```shell
clojure -M:live -m ca.jhuo.harness.p2-live build target/p2-live/example deepseek-flash
clojure -M:live -m ca.jhuo.harness.p2-live reuse target/p2-live/example deepseek-flash
clojure -M:live -m ca.jhuo.harness.p2-live export target/p2-live/example unused target/p2-live/example-evidence
clojure -M:live -m ca.jhuo.harness.p2-audit target/p2-live/example target/p2-live/example-evidence/audit.edn

clojure -M:test:integration -m cognitect.test-runner -d test -d integration
clj-kondo --lint src test dev integration resources
```

生成场景固定为纯命名空间依赖检查器。有限 fixture、随机图和三组运行不能证明任意插件正确、统计成功率提升或无限自我改进。远端模型 ID 是服务标识，不是可校验的权重摘要。生成插件仍不能修改 Agent loop、evaluator 或发布器。

恢复要求兼容 host/worker/config；任意历史构建迁移、断电损坏、JAR 发行、worker 池、常驻资源排空、并行工具与子 Agent 尚不在本阶段范围。故障恢复可能重发未知模型请求并再次计费；宿主死亡后的 worker 由 service deadline 最终回收。

本环境没有找到 `consult-expert` 技能或工具，因此没有外部专家审查记录；这里的结论来自实现检查、实际 API/worker 运行和保留的验收证据。
