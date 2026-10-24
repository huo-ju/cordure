# Harness P2 开发计划：生成检查插件、验证、激活、续做与重启恢复

- 状态：P2.0—P2.6 已完成；最新固定配置下的三组真实闭环及离线故障矩阵通过，全部历史失败也保留。配置、边界及证据见[真实模型验收记录](p2-real-model-validation.zh.md)，前阶段结果见[实施记录](p2-implementation-status.zh.md)。
- 制定日期：2026-09-05。
- 修订日期：2026-10-23，依据[最新上游种子能力对比](upstream-seed-capabilities-comparison.zh.md)。
- 实施基线：workspace HEAD `13e1692`；开始时 tracked 工作树干净，已有未跟踪的本地凭据文件不纳入源码、artifact 或日志。
- 实施范围：P2.0—P2.6 的合同、执行、持久包、worker、评估、管理、真实模型生成及全链验收；真实验收是否通过单独报告，UI 等以后通过插件补充。
- 内核基线：[Cordure v0.4](../../cordure/README.md)；下游基线：Harness P1；[当前 Harness README](../README.md)。
- 外部评审：已查找 `consult-expert`，当前技能文件不可用，未取得外部专家意见。实施时若该技能恢复，按其触发规则复核隔离、发布和恢复合同；本计划不虚构评审结果。

## 1. 完成目标

用户交给 Agent 一个代码检查任务。Agent 发现当前没有合适工具，自行生成一个 Clojure 检查插件，获得独立验证结果，激活合格版本，自动继续并完成原任务。重启 Harness 后，该插件仍可调用；失败候选不改变已安装版本，也不破坏其他正在运行的会话。

第二个任务要求扩展已生成插件的能力。Agent 在同一个 plugin-id 下生成新 package，通过旧能力回归和新能力验收后更新。这个二次更新证明能力可以积累，避免把一次临时工具生成当作持续改进已经完成。

P2 全部阶段的完成目标是以下链路真实贯通。P2.0—P2.4 的 scripted model 和预写候选验证基础设施；真实模型结果另见验收记录：

```text
任务与能力查询 → 生成不可变候选 → 隔离执行与独立评估
                                  ├─ 失败 → 诊断 → 有预算的修正
                                  └─ 通过 → 持久发布 → 自动 continuation turn
                                                            ↓
                                                    调用新工具完成原任务
                                                            ↓
                                                    重启复用 → 后续升级
```

## 2. 冻结首个验收场景

### 2.1 工具与两次任务

工具名固定为 `check_namespace_dependencies`。目标为专门的 Clojure fixture 项目，不修改当前 Cordure/Harness 实现。

1. **任务 A：直接依赖检查。** 检查指定源文件中 `demo.domain.*` 是否直接依赖 `demo.infra.*`，返回全部违规边、源文件和依赖路径。初始工具目录没有此检查器，Agent 必须生成并通过工具调用得到结果。
2. **任务 B：传递依赖检查。** 扩展相同插件，识别 `domain → helper → infra`；保留直接检查能力，正确处理环并保证终止。同一违规端点有多条路径时，输出最短路径，再以 namespace 字典序消除歧义。
3. **新进程任务 C：复用。** 完全停止原宿主进程，再从同一持久目录启动；新会话直接调用已安装检查器，不能重新让模型生成，也不能靠旧 JVM 的函数或 atom。

任务 A 的首版公开 schema 只接受 `:reachability :direct`；任务 B 增加 `:transitive`，并继续接受 `:direct`。先冻结这个能力合同，再比较旧版与候选，避免根据生成结果临时挑选有利的升级用例。

检查器实现入口是普通 Clojure 函数，语义为不可变输入到不可变结果。由宿主收集允许读取的文件并传入内容，插件不自行枚举工作区：

```clojure
;; worker 中的 Clojure 入口；wire JSON 使用字符串 reachability。
(check {:files [{:path "src/demo/domain/order.clj"
                :content "(ns demo.domain.order (:require [demo.infra.db :as db]))"}]
        :rule {:from-prefix "demo.domain."
               :to-prefix "demo.infra."
               :reachability :direct}})
;; => {:violations [{:file "src/demo/domain/order.clj"
;;                   :namespace "demo.domain.order"
;;                   :dependency "demo.infra.db"
;;                   :via ["demo.domain.order" "demo.infra.db"]}]}
```

P2 只覆盖明确的 `.clj` 源码子集：顶层 `ns`、symbol/vector 形式的 `:require` 和 alias；只检查声明依赖，不推测动态 `require` 或函数实际调用。注释、字符串中的伪声明不算依赖；不执行被检查源码。不支持的 reader form、文件类型、缺失/重复 namespace 要返回结构化错误，不能当作检查通过。reader 行为按 [Clojure 官方说明](https://clojure.org/reference/reader) 制定解析用例。

### 2.2 三组独立证据

- **协议与故障测试：** scripted model 控制事件顺序和故障位置，作为无网络 CI 的权威可重复测试。
- **工具正确性：** 宿主拥有的 fixture、预期结果和随机图 oracle；候选不提供权威评分，不可修改测试集。模型补充的测试只作为辅助证据。
- **真实模型闭环：** 至少 3 个独立、全新 store 的任务 A→任务 B→新进程任务 C，记录全部尝试，禁止挑选成功样本。每组预算内完成，且无人手改生成源码；否则 P2 集成验收未通过。

真实模型可阅读公开需求、示例和失败分类；保留的验收用例与预期答案不挂载给生成插件，也不完整返回给模型。每次 worker 调用只取得自己的输入，权威断言在外部 evaluator 中完成。

## 3. 范围与架构决定

### 3.1 本阶段交付

- 多 step、串行工具的 Headless Agent，接入一个配置指定的真实模型；支持超时、取消、错误和预算。
- 可序列化插件 manifest、不可变 package、隔离的 Clojure worker、独立 evaluator。
- 只读运行时查询，以及持久 package 保存、验证、安装、诊断、回退的模型管理工具。
- 持久会话事件、command 状态、评估记录、安装版本和 continuation 状态。
- 以 turn 为边界发布新版本；并存会话旧 turn 继续使用旧 bundle。
- CLI 演示、离线回归、真实模型验收、进程重启及关键故障注入。

### 3.2 为完成场景作出的取舍

1. **Cordure 五个公开入口保持现有合同。** 新能力放在 `ca.jhuo.harness.*`，仅通过公开 façade 依赖内核。
2. **保留 turn 级 bundle 固定。** 激活成功后自动结束当前内部 turn 并开始 continuation turn；用户任务和 session 不变，也无需用户再次发送“继续”。
3. **P2 生成插件只贡献纯检查工具。** manifest 经可信转换生成 P1 fragment；不接受模型向宿主注入 handler、fold、adapter 函数，也不允许生成插件替换 evaluator、发布器和恢复入口。它们的稳定接口为后续更广泛插件化提供基础。
4. **每次检查使用独立 worker 进程。** 候选代码不进入宿主 namespace；每次调用只载入一个 package。P2 不实现常驻插件 worker 池、JVM ClassLoader 热卸载和自动 artifact GC。
5. **先串行，再并行。** 模型一次返回多个 tool call 时，记录完整批次并依次执行；全部调用形成结果后才能继续请求模型。P2 不实现并行工具、子 Agent、Web UI 和完整 Cordis 生命周期等价。
6. **单宿主进程、多个会话、单发布协调器。** 持久 store 由独占进程锁保护，不支持两个宿主同时写同一 store。并发会话在进程内可运行，发布按 revision 条件提交。
7. **持久存储选 SQLite 加不可变 artifact 文件。** SQLite 事务联合提交事件、command 状态和版本指针；artifact 先完整落盘，再允许数据库引用。依赖版本在实施时固定于 `deps.edn` 和构建记录。参见 [SQLite 事务保证](https://www.sqlite.org/transactional.html) 与 [SQLite JDBC](https://github.com/xerial/sqlite-jdbc)。
8. **运行时查询与包管理分开。** `runtime_inspect` 只返回声明；`plugin_manager` 保存和管理持久包，不提供进程内动态 define/run/stop。首版 `save_package` 接收 manifest 和源码，保存为不可变文件；它是最小 artifact 写能力，不在宿主加载候选。无需先建设任意文件编辑器、包注册中心或通用 shell。
9. **种子由已有组合合同构成。** 默认 Agent 入口、provider、编写资料和管理工具通过 fragment 安装；宿主只执行外部协议。自描述、模板和允许依赖在 P2.0 冻结，P2.4 可供模型查询。第二类生成插件的验收留到 P2 之后。

### 3.3 隔离与部署前提

首个受支持执行环境为 Linux。使用 systemd user service/cgroup v2 限额和 bubblewrap 创建隔离 worker，只挂载固定 JRE/Clojure 运行时、worker bootstrap、候选 package 和临时目录，移除网络与宿主凭据；使用独立进程树及资源限额。输入通过受限协议传入，原工作区、store、评估答案和 Docker socket 不可见。

最初方案阶段只验证过最小 namespace 操作。实施时已在 Java 27、Clojure 1.12.5、bubblewrap 0.13.1、systemd 262 上运行真实 worker，并探测 cgroup 的 memory/swap/PID/CPU 限额；实际内存耗尽、线程超限、加载超时、输出上限、取消及子进程清理见实施记录。[bubblewrap 官方说明](https://github.com/containers/bubblewrap#sandbox-security) 明确把实际保护范围交给调用方的配置。

每个部署环境都必须满足 worker 文件、网络、凭据和子进程边界，以及内存/PID/CPU 限额前提；不能用 Java `-Xmx` 代替进程总内存限制。若目标环境无法提供合同要求，真实生成代码执行保持禁用并报告原因；开发可以继续使用 fake worker 验证无关部分，不自动退回宿主 `eval`。这里的隔离是场景所需执行能力，不是纯度证明。

## 4. 数据与接口合同

### 4.1 三种值严格区分

| 值 | 内容与生命周期 |
|---|---|
| `PluginPackage` | 不可变 manifest + 源文件；稳定 plugin-id、唯一 package-id、源码摘要、entry、schema、worker 协议和运行时标识；可持久化 |
| `Installation` | 单调 revision、bundle-id、host-build-id、有序 plugin/package 引用、配置、parent revision、接受的 evaluation-id；可持久化 |
| `HarnessBundle` | 由安装声明及可信 resolver 准备出的 Generation、Root、注册表和 adapter 函数；只存在于进程内 |

package-id 由宿主分配；源文件 SHA-256 对保存的精确字节计算。manifest 不携带由模型自证的“已验证”字段。P2 首先允许一个 `plugin.clj` 和一个固定 entry，依赖限于固定 worker classpath 的四个 JAR 和 JRE，编写指南列出推荐的标准 namespace；候选不能在运行时下载依赖。这是运行时及资源边界，不是 namespace 级沙箱。

adapter 为可信宿主函数，捕获 package-id、摘要和 worker-runtime-id，调用对应 artifact。它不通过“插件最新版”重新解析版本。旧 bundle 调用旧 artifact，新 bundle 调用新 artifact；重启时重新构造 adapter，不反序列化函数。

首次版本清单格式为 `v1`。同一 host-build-id 和 worker-runtime-id 的恢复为 P2 必须支持的合同；不支持的未来格式、缺失 artifact 和不兼容 runtime 必须在调用前明确失败。历史记录保留，不能偷偷用当前代码替代。跨宿主升级迁移留到后续有实际版本时实现。

### 4.2 纯状态机与记录重放

保留 P1 `advance` 的使用习惯，增加一个不依赖最新插件的事实投影层：

```clojure
(apply-event state recorded-event)       ;; => next-state；纯，不调用插件
(decide runtime-view state)              ;; => command data；纯
(advance runtime-view state event)       ;; => {:state ... :commands ...}
(assess evaluation-policy observations) ;; => {:decision :accept/:reject ...}
```

`advance` 经捕获 bundle 的 Cordure entry 执行。持久恢复使用 `apply-event`，不能调用当前插件的 hooks 或重新发模型/工具请求。需要重演历史决策时显式重建历史 bundle，此路径与恢复会话事实分开。

ID、时钟、随机数、模型结果和 worker 观察由边缘层提供并记录。command-id 从已记录的 session/turn/event 序号和 command 序号稳定派生；重算同一决定不得产生新 command。提示词和工具 schema 改写后的实际模型请求需要记录可还原的 envelope 或不可变内容引用，凭据只记录引用名。

P2.0 冻结的事件词汇至少覆盖 turn start/end、用户输入、model/tool 的 requested/result、model failed、runtime activated、continuation scheduled/claimed/completed 和任务 cancel。工具失败作为含 error 的 tool result 记录。command 与 requested 事实在执行 I/O 前联合提交；结果事实与 command settlement 联合提交。所有外部回复按 request-id、attempt 和期望状态检查，不能仅凭“当前正在等模型”接纳一个迟到回复。

### 4.3 模型可见管理工具

以下协议按持久插件包流程修订；是否实现以阶段记录为准：

| 工具 | 返回或副作用 |
|---|---|
| `runtime_inspect` | 当前安装 revision、bundle、工具输入输出合同、包版本和准许的扩展类型；不暴露凭据或宿主对象 |
| `plugin_manager` / `save_package` | 校验 manifest、保存源码文件并分配 package-id；不执行源码、不激活；修改必须追加同 plugin-id 的新 package |
| `plugin_manager` / `validate_package` | 在隔离环境加载并运行 package，执行独立正确性与现有工具回归，返回 evaluation-id、结论与有限诊断 |
| `plugin_manager` / `install_package` | 引用 package-id、evaluation-id 和 expected-revision 请求发布；只有当前策略下的有效评估可被接受；明确返回保存与生效状态 |
| `plugin_manager` / `inspect_package` | 查询 package 声明、源码、摘要及评估/诊断；生效版本由 runtime_inspect 查询 |
| `plugin_manager` / `rollback` | 为仍满足当前策略的已知版本创建新的安装 revision；不改写历史，不撤销已执行的外部效果 |

`runtime_inspect` 分别标识当前 turn 捕获的 bundle 和发布器最新的 active revision；后者作为一次外部观察记录，不能用它悄悄替换 turn 内的工具视图。

host 当前已有其他 plugin 的相同 tool key 时继续拒绝冲突；同 owner 的替换须显式指向该 plugin-id。检查器声明的 schema、结果和工具错误必须在模型适配边界校验，不能直接拼接未经校验的描述作为执行指令。

`validate_package` 为该串行方案中的有界等待操作，返回最终评估结果，不设计需要 Agent 忙轮询的后台 job。它必须响应 deadline 和 cancel，并由独立于模型的宿主执行。

## 5. 会话、发布与恢复

### 5.1 一次用户任务可跨内部 turn

```text
Task A / Session S
  Turn T1 / Bundle B0：inspect → save_package → validate_package → install_package
       激活结果记为正常 tool result，提交 turn/end(reason=runtime-updated)
  Turn T2 / Bundle B1：系统注入已记录的 continuation → 调用新工具 → final
```

task-id 和用户目标不变，turn-id 与 bundle-id 改变。continuation 保存原任务引用、激活结果、目标版本、限额和原 deadline；已完成步骤和消耗计数由同一 task 的事实投影恢复。它是一条持久输入，拥有唯一 identity，不能通过重启重复启动。

continuation 的 claim 与目标 turn 的创建在同一事务内完成；claim 后崩溃恢复同一个 turn，不能另开一个。它显式使用激活收据指定的 B1；如果另一会话已发布 B2，宿主从历史 Installation 重建 B1 供此次 continuation 使用，不倒退全局 active。普通新用户 turn 才按捕获时的 active 选择版本。目标版本不可恢复或不再满足执行策略时明确中断，不能静默换成最新版。

如果同一模型回复包含 activate 后面的其他 tool call，先记录完整调用批次；激活一旦提交，剩余未执行调用记为结构化 skipped result，再关闭旧 turn。新工具只能由新版 turn 的新模型请求选择，不能在旧 bundle 中执行。新的 turn 沿用整项任务预算，不能通过 continuation 重置限制。

### 5.2 持久化表的最小职责

| 记录 | 必须保存的信息 |
|---|---|
| Session events | session 内单调 seq、event-id、task/turn/request 关联、bundle-id、schema version、事实内容或 blob 引用 |
| Commands | command-id、捕获版本、input 摘要/引用、attempt、running/settled/interrupted 状态与结果引用（requested 即进入 running） |
| Packages / evaluations | immutable artifact 清单、候选引用、评估 policy/suite/host/runtime 版本、observations、结论 |
| Installations | revision、parent、完整安装声明、evaluation-id、发布/回退原因 |
| Continuations | task、上一个 turn、目标安装版本、限额/deadline、pending/claimed/completed 状态 |

事件添加与相应状态更新由 SQLite 事务完成；不在事务中等待 LLM、worker 或文件构建。使用 WAL + `synchronous=FULL`，实际可靠性仍依赖受支持的本地文件系统和存储设备。P2 不声明任意文件系统或断电环境的全局事务保证。

### 5.3 发布协议

1. 将候选源码和 manifest 保存为不可变 artifact，完成摘要检查、文件同步、最终目录发布及父目录同步；数据库不得引用尚未完成的 artifact。崩溃留下的无引用 artifact 可保留，P2 不自动清理。
2. evaluator 对精确的 candidate package、候选完整安装组合、parent revision、配置、host/worker runtime 及 suite/policy 生成评估记录；任何一项变化，都不能复用旧接受结论。
3. 可信 resolver 构造 P1 fragment 和候选 HarnessBundle，完成 Cordure 编译、Refold 与引用预检；这个过程不在宿主执行候选 Clojure 代码。
4. 进入发布协调器。与新的 turn 捕获使用同一短临界区，检查 expected-revision。在一个事务内提交新 Installation、发布事实、activate command 结果和 continuation 意图。竞争失败返回 `:activation/stale-base`，不覆盖别人的安装。
5. 事务成功后，在释放临界区前更新进程内 active bundle。已捕获旧 bundle 的 turn 继续运行；新 turn 只取得完整新版。提交后若内存更新发生异常，暂停新 turn 并从数据库重建，不声称回滚了已提交事务。

数据库是重启后的安装事实来源；atom 只是进程内执行视图。`runtime/publish!` 的现有 `reset!` 示例可以保留给 P1，但 P2 受控路径必须由新协调器负责，模型工具不得绕过评估直接调用它。

回退也产生新的单调 revision，引用之前保留的 package，并检查当前兼容性和回归门槛。候选编译、测试、加载失败发生在发布之前，不触碰旧安装；已发布版本的健康退化则通过明确的回退操作恢复后续 turn。

升级必须通过旧能力加新目标的完整 suite；回退使用目标版本的已声明能力 suite 加当前执行/兼容底线。回退可能失去后来新增的能力，相关待续任务必须重新检查能力要求，缺失时中断或进入有预算的改进流程，不能把功能降级记为任务成功。

### 5.4 恢复与副作用合同

| 中断位置 | 恢复动作 |
|---|---|
| save_package 保存中 | 无完整 artifact 不可引用；同 command-id 查询既有结果或完成保存，不创建重复版本 |
| validate worker 中 | 标记 attempt interrupted；同 artifact/输入在剩余预算内可重跑，不继承未完成的通过结论 |
| 发布事务前 | 旧 Installation 仍有效；候选可从已有阶段继续 |
| 发布事务后、atom 更新前 | 新进程从已提交 Installation 重建；不得重复增加 revision |
| 激活后、旧 turn 关闭前 | 用已记录 activate 结果补齐该批 skipped results 和 turn/end，再消费唯一 continuation |
| continuation 已创建但未启动 | 根据持久状态继续，只有一个新的 turn 获得该 continuation |
| 纯检查工具执行中 | 固定 artifact 和文件快照后可以重跑；生成新的 attempt，结果按 command-id 去重 |
| 模型请求执行中 | 记为 interrupted/结果未知；允许的重发使用新 attempt 并计入预算，可能再次计费，不声称复现原模型输出 |

P2 生成检查工具没有工作区写权限，因而无需设计通用文件修改补偿。将来引入写工具时，必须另行定义 unknown outcome、幂等或补偿；event replay 本身不提供外部效果恰好一次。

## 6. Worker 与评估合同

### 6.1 Worker

- 输入输出是有上限、带 request-id 的单请求数据协议；使用单个 JSON 对象 framing，由可信 bootstrap 转为 Clojure 数据。候选日志走独立且有上限的通道；不能把任意 stdout 当作可信协议。
- worker 返回的全部内容均是不可信结果。即使候选伪造格式正确的响应，也只能作为待验证的检查输出；evaluation 结论、计时、资源状态、版本 revision 和发布资格由宿主确定。
- artifact 只读加载。候选顶层加载、宏展开和入口执行都在相同隔离边界内，并都受 deadline 限制；仅检查语法或拦截普通函数调用不够。
- 父进程负责 deadline/cancel、终止 service/cgroup 和读取最终状态，临时目录随 namespace 退出释放。宿主意外死亡后 worker service 仍受 RuntimeMaxSec 限制，不承诺立即消失。超限、协议损坏、`System/exit`、异常和非零退出都是结构化失败，不改变宿主安装。
- 宿主读文件时只接受 fixture/workspace allowlist 下的普通文件，拒绝路径逃逸和 symlink 绕出；形成包含摘要的不可变文件快照后传给 worker。测试每个 case 使用新 worker，避免跨 case 状态污染。
- 首个版本不缓存 worker。测试和使用时执行相同的 package、bootstrap 与隔离策略。生成代码的纯度是工具合同；运行限制、重复性检查和性质测试不构成一般纯度或恶意行为证明。

### 6.2 评估门槛

| Gate | 接受条件 |
|---|---|
| 声明与闭合 | schema、entry、引用、依赖、tool key 冲突和完整候选 bundle 均通过 |
| 输入与输出 | 支持的源码子集正确解析；每项输出都符合结果 schema，非法输入有明确错误 |
| 工具正确性 | 全部公开和保留用例通过；随机依赖图由独立 reachability oracle 比较 |
| 保留旧能力 | 已安装工具和目标插件旧合同的 suite 全部通过；不允许以新增能力为由丢弃旧断言 |
| 新能力收益 | 初装时从缺失能力变为完成任务 A；升级时旧版在新增传递用例失败、新版通过，同时保留旧直接检查结果 |
| 执行边界 | 网络/宿主路径不可达，timeout、输出上限和进程退出可控；不支持所需限制则拒绝启用真实 worker |
| 发布资格 | 评估绑定精确 package、完整组合、base revision 与当前 policy/suite，不能把 A 包结果用于 B 包 |

不把模型自评“更好”用作 gate。性能只设明确上限，并报告在相同运行环境下的测量；P2 不宣称统计意义的任务成功率提升或无限自我改进。

固定初始限额（见 contracts/limits，候选无权放宽）：单任务最多 3 个候选 package、30 次模型请求；每请求最多 8 个串行 tool call；任务总时限 10 分钟；worker 单次加载加执行 15 秒、进程总内存 512 MiB、输出 1 MiB、输入 4 MiB。worker cgroup 上限为 96 tasks、100% CPU，禁用 swap，临时目录 64 MiB；模型单请求 60 秒、请求/响应 4/8 MiB，源码 256 KiB；超出预算返回明确的未完成结果。延迟限额包含 JVM 启动成本，若基线环境无法满足，应记录测量后调整配置再冻结，不能静默重试到成功。

## 7. 分阶段实施

所有阶段都是 Harness 下游工作，不恢复已删除的旧 Cordure 平台。模块按实际依赖拆分；下表保留完整 P2 目标，完成状态和证据见实施记录。

| 阶段 | 主要工作与涉及模块 | 完成证据 |
|---|---|---|
| **P2.0 合同与 fixture** | 记录基线；冻结两次任务、结果 schema、随机图 oracle、预算、自描述与编写模板；验证隔离和资源限额前提；为 runtime/provider/存储依赖选择固定版本 | fixture 预期结果由独立逻辑确定；坏候选矩阵明确；worker 可行性记录；无内核 API 变更 |
| **P2.1 通用执行循环** | 扩展 `agent`/`driver`；新增事实投影、关联 ID、批次串行工具、cancel/deadline/预算；一个真实模型 adapter，先支持完整响应 | scripted model 完成至少 3 次连续工具步骤和一批多调用；错误、重复/迟到结果、取消均有结果；模型请求实际 envelope 可记录 |
| **P2.2 持久状态与 package** | 增加 store、artifact manifest、Installation、command 去重和恢复投影；每会话串行事件处理、store 独占锁 | 新 JVM 恢复会话和安装声明；函数不入库；缺失、损坏、未来版本拒绝；未执行任何生成代码也能验证持久协议 |
| **P2.3 Worker 与 evaluator** | 增加可信 worker adapter、bootstrap、隔离进程、独立 evaluator 和 assessment；用预先编写的好/坏 package 调通 | 宿主不加载候选代码；真实 worker 通过隔离、资源、语法、逻辑和回归矩阵；评估与 artifact/组合绑定 |
| **P2.4 管理工具与发布** | 增加 `runtime_inspect`、`plugin_manager`、查询声明和模板；受控发布协调器、revision 检查、旧版保留、回退和 continuation | scripted model 保存持久包/修正/安装后自动续做；两个会话旧 turn/new turn 版本不串；陈旧评估和并发发布拒绝覆盖 |
| **P2.5 真实模型自改进** | 增加明确的插件 authoring 指令、有限诊断反馈及 evolution 决策；串接真实 provider、worker 和 store | 无人编辑候选，模型完成任务 A、修正失败候选、完成任务 B；失败/预算耗尽能收束而非无限循环 |
| **P2.6 全链验收与交付** | 故障注入、全新进程恢复、重复升级、CLI、自描述帮助和运行文档；更新实施状态 | 下节矩阵全部通过；3 组真实闭环完整报告；离线 CI 无网络通过；证据能追溯精确版本与所有尝试 |

P2.1–P2.4 每阶段保留一个小型可运行演示，不能把全部集成推迟到 P2.6。P2.3 开始真实候选执行之前必须完成 P2.0 的环境 Gate。

实际职责位置：

```text
harness/src/ca/jhuo/harness/
  agent.clj / driver.clj          事实投影、纯决策与外部执行
  runtime.clj / composition.clj   保留 P1 组合与 bundle 预检
  contracts.clj / schema.clj      manifest、工具合同、预算与校验
  protocol.clj                   command/request/attempt 与结果事实
  packages.clj / files.clj        不可变 artifact、摘要、文件快照
  store.clj                      SQLite 事实、command 与事务
  assessment.clj / evaluator.clj  独立 oracle、纯结论、worker 评估
  worker.clj / process.clj        systemd/bubblewrap 及有界进程执行
  manager.clj                    管理工具、发布、回退与 continuation
  deepseek.clj / seed.clj         provider 与普通种子插件
  app.clj / cli.clj               打开、恢复、会话协调与命令行
harness/resources/ca/jhuo/harness/worker-bootstrap.clj
                                 仅在 worker JVM 加载的可信 bootstrap
```

composition 的 `assemble` 与 `prepare-harness` 继续使用现有内部 fragment 合同；新增 package resolver 是 artifact 到 fragment 的可信适配。模型 provider、worker executor、store 在测试中通过显式依赖替换，不使用全局可变 registry。

## 8. 最终验收矩阵

| 编号 | 场景 | 必须观察到的结果 |
|---|---|---|
| A1 | 初始目录无检查器 | 模型查询能力，提交源码；宿主没有预装完整检查算法 |
| A2 | 首次生成与验证 | 模型生成源码能在隔离 worker 执行并通过独立 task A 断言 |
| A3 | 同任务即时使用 | 激活后自动 T1→T2；调用记录证明结果由已发布 package 产生，用户无需“继续” |
| A4 | 修正失败候选 | 测试强制提供语法错误、逻辑错误、无限循环、超量输出和宿主访问尝试；被拒绝且旧会话继续可用；真实模型组另包含受控失败反馈后的修正路径 |
| A5 | 第二次能力扩展 | 同 plugin-id、不同 package-id；任务 B 新用例通过，任务 A 旧用例全通过；旧源码未覆盖 |
| A6 | 版本并存 | 会话 X 在发布前捕获旧 bundle 并停在测试 barrier，Y 发布新版本后释放 X；X 仍用旧 artifact，新 turn 用新 artifact |
| A7 | 重启复用 | 关闭原 JVM、释放全部内存，在新 JVM 中恢复；不调用 save_package、不请求模型重写插件即可执行 task C |
| A8 | 数据/版本损坏 | 摘要不符、源码缺失、host/worker 不兼容、未知 schema 明确失败；历史事实仍可诊断，不能伪装可用 |
| A9 | 发布崩溃 | 在第 5 节各切点终止进程；只出现完整旧版或完整新版，无半成品安装、重复 revision 或重复 continuation |
| A10 | 发布竞争和过期评估 | 两个候选基于同 revision，仅一个成功；另一候选得到 stale-base 并重新准备/评估，不覆盖已接受版本 |
| A11 | 重放及 command 去重 | replay 不调用 model、hooks 或 worker；重复结果与迟到结果不重复追加消息、不启动额外请求 |
| A12 | 取消与预算 | 用户取消、模型失败、worker timeout、候选次数耗尽均终结或显式中断任务；无遗留 worker、无隐式重置预算 |
| A13 | 回退 | 回退产生新 revision，后续 turn 使用已知 package；旧事实与副作用记录保留 |
| A14 | 跨边界保护 | 候选不能读宿主凭据/数据库/测试答案、改 evaluator、写工作区、越界联网或留下不可回收进程树 |

测试验证可观测合同，不按现有代码重写同一实现充当 oracle。原 P1 的组合、冲突、owner removal 和版本固定测试继续保留；“最多一次工具”这类被 P2 明确扩展的行为改为新的预算与批次合同，不以旧断言约束新能力。

## 9. 交付物与证据

实施完成时应具备：

- 一个 CLI 入口，使用显式 store/fixture 路径、模型配置和预算启动场景；支持列出候选/评估/安装、重启恢复及回退。凭据从边缘配置取得，不写进 artifact 或日志。
- `test/fixtures/self_improvement/` 中的公开需求与独立测试；故障候选固定在测试资源，不混入默认已安装插件。
- `dev/` 下离线 scripted 演示与真实 provider 演示，两个演示共享同一执行、发布和恢复路径。
- `doc/` 下实施状态和验收报告：host/worker/provider 标识、源码摘要、suite/policy 版本、全部候选和失败、模型调用次数、实际耗时与结果。
- 离线测试、lint、Cordure 原有边界检查，以及新 JVM 故障/恢复集成测试通过。真实模型验证单独标识，不让普通 CI 依赖网络和凭据。

P2.0—P2.4 的历史结果见[实施记录](p2-implementation-status.zh.md)。CLI 已提供 run/resume/inspect/list/rollback；完整故障矩阵及每组真实模型闭环的实际结果见[真实模型验收记录](p2-real-model-validation.zh.md)。真实验收显式使用 120 秒单请求、32768 token，任务仍限 3 个候选、30 次请求和 600 秒；早期配置及失败全部保留在记录中，库默认单请求 60 秒不变。

## 10. 与 DeepSeek Harness 的对应及后续边界

上游参照更新为 `22ddee3792402c3e70ec5f86a63c3e3e895a2f60`。旧版动态 define/run/stop 不再作为模型插件创建流程：

- [架构与 Profile/bundle 组织](https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/docs/architecture.md)。
- [只读运行时接口查询](https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/extensions/tool-cordis/README.md)。
- [持久插件包管理](https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/boot/plugin-manager/README.md)。
- [插件编写、模板和安装后验证流程](https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/preset/agent-preset/skills/cordis-plugin-development/SKILL.md)。
- [动态 runner 剩余 API 及进程内存边界](https://github.com/deepseek-ai/deepseek-harness/blob/22ddee3792402c3e70ec5f86a63c3e3e895a2f60/packages/extensions/cordis-host-runner/README.md)。

P2 借鉴模型操作版本化插件的流程，增加本场景要求的独立评估、持久接受记录和新进程恢复。上述新增设计是 Cordure Harness 的方案，不表述为上游已提供的自动持续改进保证。

P2 完成后，再由实际使用推动 profile/配置覆盖、通用 target 与 hook 扩展、每 Agent 作用域、常驻资源排空、并行工具、上下文压缩和子 Agent。特别是模型修改 Agent loop、evaluator 或发布器自身，需要新的兼容性、评估与恢复合同；不以本阶段的纯检查插件成功替代那些验收。
