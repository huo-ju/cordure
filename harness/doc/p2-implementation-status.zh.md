# Harness P2.0—P2.4 实施记录

本文保留前阶段交付时的结果与版本；后续真实 API 运行、预算调整、源码溯源及完整
故障矩阵见 [P2.5—P2.6 验收记录](p2-real-model-validation.zh.md)。

- 日期：2026-10-23。
- 基线：workspace `13e1692`；实现位于 `harness/`，Cordure 源码和五个公开入口未变。
- 设计依据：[种子能力对比](upstream-seed-capabilities-comparison.zh.md)及[修订后的 P2 计划](self-improving-harness-development-plan-p2.zh.md)。
- 本轮交付：P2.0—P2.4 的基础设施和离线闭环。P2.5—P2.6 的真实模型自生成及三组无人编辑候选的验收仍未完成。

## 1. 已实现的范围

| 阶段 | 实现 | 验证方式 |
|---|---|---|
| P2.0 合同与 fixture | format 1 manifest、检查器输入输出、预算、编写模板；直接/传递依赖合同；独立图 oracle；固定依赖 | schema 拒绝非法值和未支持的约束；解析、环、最短路径/字典序用例与固定种子随机图；实际 cgroup 探测 |
| P2.1 执行循环 | 多步模型请求、串行工具批次、请求/attempt 关联、错误反馈、取消/超时/预算；DeepSeek 非流式 HTTP adapter | 至少三次连续工具步骤、批次中非法参数、迟到/重复结果；实际本地 HTTP 服务验证 wire body、工具及 reasoning 往返、认证/限流错误、截断、取消和超时 |
| P2.2 持久包与事实 | SQLite WAL/FULL、独占锁、不可变源码包、摘要、事件、command settlement、安装声明和 continuation | reopen、缺失/损坏包、未知存储版本、事务回滚、输入快照重试；新 JVM 重建安装并复用工具 |
| P2.3 worker 与评估 | systemd cgroup + bubblewrap；加载及调用隔离；宿主 oracle、完整性检查、回归和升级收益见证 | 真实 worker 的语法错误、逻辑错误、只读包、协议伪造、超时、输出超限、网络/宿主路径/假凭据不可见、内存和线程耗尽、子进程清理 |
| P2.4 管理与发布 | 只读 runtime_inspect、workspace_read、持久包五项管理操作；条件发布、旧版本保留、回退和自动 continuation | scripted model 拒绝坏包后修正、安装、续做、升级；并发发布 CAS、过期评估、旧 turn 固定、B1 续做不被 B2 替换、提交后故障及新 JVM 恢复 |

默认 Agent、provider、编写提示和管理工具都是普通 fragment。生成包经可信转换只贡献
`check_namespace_dependencies` 的 worker 代理，不向宿主注入 Clojure handler。
evaluator、发布器和恢复入口是本阶段的可信实现；UI 等后续能力通过插件扩展。

## 2. 关键合同

`runtime_inspect` 只返回声明，分别说明本 turn 捕获的版本与最新 active 版本。
`plugin_manager` 的流程是 `save_package → validate_package → install_package`；
保存源码不会执行或安装，评估接受也不会自动发布。另有 `inspect_package` 和
`rollback`，后者重验旧包并创建新 revision，目前不提供移除检查器的 revision 0 回退。

每个 package 固定精确源码字节、manifest、worker-runtime-id。评估绑定 package、
候选完整 Installation、base revision、配置、host/worker、policy 和 suite；升级
不得丢失旧 capability。宿主生成期望结果，候选只看到单个 case 输入。直接/传递
完整评估分别包含 17/23 个 gate（包括组合、能力保留与重复性），随机图 oracle
采用穷举简单路径，预写候选使用 BFS。旧直接检查器对新增传递用例不能给出要求的结果。

每个 turn 固定完整 bundle。发布事务联合提交 Installation、成功 tool result、
发布事实和唯一 continuation 意图，再更新 active atom。并发竞争只允许一个
expected-revision 成功。提交后内存更新异常会禁用新的 capture，重启以已提交数据库
为准。旧 turn 的剩余调用形成 skipped 结果后结束；continuation 目标版本、task-id、
限额和 deadline 不变，已消耗的计数由事实恢复。

模型实际请求 envelope 和工具文件快照在 I/O 前记录；纯 replay 只调用 apply-event。
启动只把运行中的 command 标为 interrupted，不自行重发；显式 resume 使用新 attempt，
工具仍使用记录的内容快照。模型的未知结果可能被重发并再次计费，不提供外部效果
恰好一次保证。原始凭据不进入配置、模型请求事实或 candidate 挂载。

## 3. 运行环境和限额

| 项目 | 本次验证值 |
|---|---|
| OS | Linux 7.2.10-arch1-1，systemd 262，cgroup v2 user service |
| JVM / Clojure | OpenJDK 27 build 27；Clojure 1.12.5；CLI 1.12.5.1664 |
| 固定新增依赖 | data.json 2.5.2；sqlite-jdbc 3.51.2.0 |
| 隔离工具 | bubblewrap 0.13.1，unshare-all、禁用嵌套 user namespace、清空环境和 capabilities |
| 实测 cgroup 文件 | memory.max=536870912；memory.swap.max=0；pids.max=96；cpu.max=100000 100000 |
| worker | 总内存 512 MiB、96 tasks、100% CPU；加载加调用 15 秒；输入 4 MiB、stdout+stderr 共 1 MiB；只读包，临时目录 64 MiB |
| 任务 | 最多 3 个候选、30 次模型请求、每批 8 个工具调用、总计 600 秒 |
| 模型与源码 | 单次模型请求 60 秒；请求/响应 4/8 MiB；源码 256 KiB |

每个 worker 使用全新 JVM，只挂载固定 JRE、Clojure/spec/core.spec/data.json 四个
JAR、bootstrap、当前包及实际必需的 native libraries/security 文件。测试和生产
Harness classpath 不挂载进去。源文件内容经精确 allowlist 读取，拒绝绝对路径、`..`
及 symlink。候选无法读取工作区、SQLite、测试答案或宿主 socket。

内存耗尽测试实际启动两个分配大块内存的子 JVM，确认整个调用在时限内失败；线程
耗尽也被拒绝。当前 JVM 的原生线程警告可能写入 stdout，宿主按协议错误拒绝该结果。
成功返回但仍有子进程、取消、进程等待线程中断及取消回调抛错均有清理测试。
宿主意外死亡时 service 由 RuntimeMaxSec 最终终止，不保证瞬间消失。

实现参考 [systemd 资源控制](https://www.freedesktop.org/software/systemd/man/latest/systemd.resource-control.html)、
[bubblewrap 的执行边界](https://github.com/containers/bubblewrap#sandbox-security)和
[DeepSeek Chat Completion API](https://api-docs.deepseek.com/api/create-chat-completion/)。
上述版本是本机实测环境，不代表所有 Linux/JVM 组合已验证。

## 4. 测试与 CLI 证据

最终完整测试与 CLI 运行结果如下；真实 provider 仅使用本地 HTTP server 验证，
没有发出 DeepSeek API 请求。测试依赖预先准备后，离线验收不需要凭据。

| 验证 | 最终结果 |
|---|---|
| Harness 普通及真实 worker 集成测试 | **45 tests / 232 assertions，0 failures / 0 errors**；含 1 组 100 次性质测试 |
| Harness clj-kondo | 0 errors / 0 warnings |
| Cordure CI | **43 tests / 198 assertions，0 failures / 0 errors**；3 组各 100 次性质测试，以及全部构建 gate 通过 |
| 独立 CLI build | A/B 均 completed，各跨 2 个内部 turn；4 个包（2 次拒绝、2 次接受），最终 revision 2 |
| 新 JVM CLI reuse | completed，返回直接及传递两条违规；包数量 4→4，revision 保持 2 |
| 生产 CLI inspect | 无凭据、无模型请求即可查询 revision 0 和三个管理/读取工具 |

```shell
# harness/
clojure -M:test:integration -m cognitect.test-runner -d test -d integration
clj-kondo --lint src test dev integration

# cordure/
clojure -T:build ci
```

本轮还检查了 Cordure JAR：共 18 个条目，没有 Harness 文件。内核 CI 包括原有
43 tests / 198 assertions、3 组各 100 次性质测试、lint、namespace load、架构 gate
及 JAR 构建，全部通过。

独立 CLI 演示从新 store 执行 build，然后退出 JVM，以另一进程执行 reuse：

```shell
# harness/；重新运行时选择另一个全新目录
clojure -M:demo -m ca.jhuo.harness.p2-demo /tmp/cordure-p2-final-20261023-r6mrOy build
clojure -M:demo -m ca.jhuo.harness.p2-demo /tmp/cordure-p2-final-20261023-r6mrOy reuse
```

本次 build/reuse 的进程墙钟时间分别为 131.09 秒和 8.720 秒，包含启动与探测成本；
build 同时运行了集成测试，不用这些单次观测宣称性能提升。
完整包 ID、源码摘要、host/worker ID、评估 observations、安装历史及各会话计数保存在
[本次离线验证数据](p2-offline-validation.edn)，对应上面的临时 store。

完整测试使用的候选是预写测试资源；scripted model 的坏候选及修正也是预定的。
它们证明相同生产执行/发布路径可用，不证明真实模型会自行编写正确算法。

本轮实际发现并修复了一个跨进程身份问题：按 namespace 目录查找资源时，classpath
中的 dev/test 目录可能先于 src。现在由明确的生产源码文件定位根目录；新增新 JVM
回归确认额外资源目录不改变 host-build-id，而生产源码内容变更会改变它。

## 5. 当前限制与后续验收

- 只支持同 host-build-id/worker-runtime-id 的源代码发行版恢复；跨构建迁移、JAR 发行版和 artifact GC 未实现。
- SQLite 持久性依赖本地文件系统和存储。已测事务异常及提交后内存更新故障；没有完成 P2.6 所有切点的真实进程 kill、断电或损坏介质矩阵。
- 生成插件只有纯检查工具这一类。固定 classpath 和隔离资源不构成 namespace 级沙箱，也不证明任意候选纯度或没有恶意行为。
- CLI 当前为 run/resume/inspect；包检查和回退通过管理工具完成。无 streaming、并行工具、子 Agent、worker 池或 UI。
- DeepSeek adapter 已完成真实 HTTP 协议测试，远端服务兼容性和模型生成效果仍待 P2.5 验证；未读取本地凭据文件。
- `consult-expert` 技能不可用，未取得外部专家复核。该缺口已告知，没有用测试结果替代外部评审。

下一步仍是计划中的 P2.5—P2.6：用明确配置的真实模型，在至少三个新 store 中分别
执行 A→B→新 JVM C，保留全部候选、失败、调用数和预算结果，且无人编辑生成源码。
