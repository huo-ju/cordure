# P3 实施与验证记录

日期：2026-10-24。P2 固定基线为 `85131c1`；P3.0—P3.3 已完成：任务合同、多工具共存、独立升级、局部回退、真实仓库任务及新 JVM 复用均已通过验证。

## 实现结果

| 项目 | 行为 |
| --- | --- |
| 受信任务合同 | `seed.task/dependencies` 与 `seed.task/edn-config` 通过普通 contribution 提供合同，由 bundle 中的 handler 实现 schema、用例、比较和升级见证 |
| 包边界 | manifest 的 tool-name 必须选择现有合同；能力满足必需项及允许项；同一 plugin-id 不得切换任务；模型不能注册评估器或 host handler |
| 通用 worker | 按合同验证输入输出，按声明的数据路径转换 keyword；bootstrap 不含图算法、EDN 语义或任务名 |
| 升级 | 只替换当前安装中同一 plugin-id 的包，保留其他包；必须保持旧能力，并记录旧版本不能满足的新能力见证 |
| 局部回退 | 从指定历史 revision 选取目标 plugin-id 的包，按当前合同重验，再放入当前安装；其他包保持当前版本 |
| 任务能力要求 | 支持工具名到能力列表的 map，检查完整候选安装；保留 P2 对单个变更包使用平面列表的写法 |
| 持久化与续接 | 继续使用原有发布事务、CAS、不可变 bundle、唯一 continuation 及明确恢复协议 |

Cordure 内核没有改动，五个公开 API 和单向依赖关系保持原样。

合同版本：`namespace-dependencies-v2`、`edn-config-v1`；评估策略为 `pure-checker-v3`。命名空间合同新增 `ns` 文档字符串及属性映射用例。EDN 检查严格区分缺失与 nil，拒绝多值、无效语法、重复键及全部 tagged literal，先验证必需键，再增加类型检查。

## 离线验证

以下结果来自同一份生产源码。测试拆成独立命令执行，避免把一个慢速故障矩阵藏在普通单元测试中；每项都已完成。

| 验证 | 测试数 | 断言数 | 结果 |
| --- | ---: | ---: | --- |
| 单元测试，包括原 P1/P2 与新任务合同 | 40 | 187 | 通过，含 100 次属性样本 |
| 真实 worker 隔离、协议、资源与异常诊断 | 7 | 22 | 通过 |
| 管理、构建身份及进程清理回归 | 7 | 112 | 通过 |
| 14 个真实进程崩溃切点 | 1 | 192 | 通过 |
| 双工具生命周期与新 JVM 复用 | 1 | 77 | 通过 |
| **Harness 合计** | **56** | **590** | **0 失败、0 错误** |
| Cordure `clojure -T:build ci` | 43 | 198 | 测试、三组属性检查、lint、加载/架构检查和 JAR 构建通过 |

双工具测试实际运行了：直接依赖工具安装 → EDN 必需键工具安装 → EDN 类型升级 → 依赖传递升级 → 仅 EDN 回退 → 全新 JVM 调用两种工具。回退目标 revision 早于依赖升级，仍保留当前传递检查包，证明确实是局部回退。缺少 plugin-id 的多插件回退、会丢失本次任务所需能力的回退、同一 owner 改成另一任务均被拒绝。

测试初次发现预写 EDN 候选使用 Clojure 默认向量比较，导致不同深度的键路径排序错误。修正测试候选为逐段字典序后重跑；合同及期望答案未改变。候选资源以 `.source` 存放，避免多个独立 `plugin` namespace 被静态分析器合并。实际保存的包仍为 `plugin.clj`；候选仅在 worker 中执行。

全局 lint 与两份 EDN 候选的独立 lint 均为 0 错误、0 警告。资源重命名后另外确认 test classpath 可读取它们、live classpath 无任何预写候选。

## 真实仓库任务与验收方法

模型为显式 `deepseek-flash`，thinking enabled、reasoning effort low、输出上限 32768 token、单请求 120 秒。每个自然任务仍有 3 个候选、30 次模型请求、总计 600 秒的固定预算，升级后的 continuation 不重置预算。

任务只读以下六个真实文件；没有写入合成源码来制造仓库结果：

- `cordure/deps.edn`、`harness/deps.edn`
- `harness/src/ca/jhuo/harness/seed.clj`
- `harness/src/ca/jhuo/harness/runtime.clj`
- `harness/src/ca/jhuo/harness/tasks.clj`
- `harness/src/ca/jhuo/harness/composition.clj`

依次提出四个需求：检查两份配置的必需键；查询 seed 到 schema 的直接依赖；增加配置值类型要求；查询同一组源码中的传递依赖。模型收到自然任务和常规 seed 指令，自行查询合同并选择创建、升级或复用。没有要求先提交坏模板，也没有把预写算法发给模型。

两份实际配置均有顶层 `paths`、`deps` 和 `aliases`，相应类型为 vector、map、map。在这四个源码文件组成的图中，seed 不直接 require schema；最短传递路径为 `seed → runtime → schema`，比等长的 `seed → tasks → schema` 字典序更小。`schema` 未在本次文件集合中提供，按合同作为终止节点处理。该结论限于明确给出的文件集合。

这些预期另用隔离 worker 中的预写验证候选交叉核对过。真实模型运行使用不含候选 fixture 的 `:live` classpath。验收根据实际工具参数、返回值、另一工具的包 ID 是否保持不变判定；模型的最终文字不作为通过依据。重启阶段在新 JVM 调用两个工具，并拒绝创建、验证、安装和回退请求。

当前运行身份：

```text
host-f15d88c4238866886c2da46294d232772afd471bd83089cfd43a53b19d0a36a4
worker-9a901b05b8b6a1ce70539b010da37ef548fd50f2ce752e3eb7fa3b551e6d8dd6
runner sha256 f4fa61b6848770a9e9afcd95c33a197688b355e7f83102e8b00e8520786e586f
```

| 运行 | 任务 | 结果 | 候选 | 模型请求 | 耗时 |
| --- | --- | --- | ---: | ---: | ---: |
| run-01 | EDN 必需键 | 创建并安装；首次候选拒绝后自主修正，任务通过 | 2 | 10 | 128.836 秒 |
| run-01 | 直接依赖 | 创建并安装，任务通过；EDN 包保持不变 | 1 | 7 | 112.346 秒 |
| run-01 | EDN 值类型 | 升级原插件，任务通过；依赖包保持不变 | 1 | 7 | 90.739 秒 |
| run-01 | 传递依赖 | 升级原插件，任务通过；EDN 包保持不变 | 1 | 8 | 110.965 秒 |
| run-01 | 新 JVM 双工具复用 | 直接复用两个工具，安装维持 revision 4 | 0 | 4 | 19.716 秒 |

本次完整运行的五项任务全部通过，观察到两次创建、两次升级和一次双工具复用。总任务耗时 462.602 秒，保存 5 个候选包，其中首次 EDN 候选被拒绝，其余 4 个候选通过并安装。没有丢弃失败候选或在同一配置下筛选多次运行。

[完整摘要](p3-live-evidence/run-01/summary.edn)、[源码来源与 usage 核验](p3-live-evidence/run-01/audit.edn)和[固定 runner](p3-live-evidence/run-01/runner.clj)与全部 5 份原始候选源码一同保存。全部候选与持久记录中的模型提交逐字相同；runner 和六个仓库输入文件的摘要也已固定。

36 次请求全部有 usage：prompt 405,748、completion 38,910、合计 444,658 token；reasoning 23,914 已包含在 completion 中，不重复相加。记录的 cache hit 为 286,976 token，未知 usage 为 0。此处报告 provider 返回的用量，没有推算费用。这是一组连续自然任务的结果，不构成成功率的统计估计。

## CLI 局部回退

在已关闭的真实运行 store 的独立副本上，清除 API key 环境变量后执行生产 CLI：inspect → 省略 plugin-id 的回退 → 指定 plugin-id 的回退 → resume → inspect。20 项检查全部通过，详见[CLI 证据](p3-cli-validation.edn)。

省略 plugin-id 的多插件回退退出 1；指定 EDN 插件后退出 0，从 revision 4 发布为 5。EDN 恢复到早期必需键版本，依赖工具保持最新传递版本，旧包重新通过 16 项评估。操作产生 2 个 turn、0 次模型请求，resume 不再次发布。原始验收 store 保持 revision 4，未被回退测试修改。

## 运行命令

在 `harness/` 下，普通验证无需 provider 凭据：

```shell
clojure -M:test -m cognitect.test-runner
clojure -M:test:integration -m cognitect.test-runner -d test -d integration
clj-kondo --lint src test dev integration resources
clj-kondo --lint - --lang clj < test/fixtures/edn-required.source
clj-kondo --lint - --lang clj < test/fixtures/edn-types.source
```

真实运行需环境变量所引用的 API 凭据和新 store；这三条命令分别完成任务、重启复用和全部证据导出：

```shell
clojure -M:live -m ca.jhuo.harness.p3-live build target/p3-live/example .. deepseek-flash
clojure -M:live -m ca.jhuo.harness.p3-live reuse target/p3-live/example .. deepseek-flash
clojure -M:live -m ca.jhuo.harness.p3-live export target/p3-live/example unused target/p3-live/example-evidence
```

## 适用边界

P3 验证两类明确的纯文件检查任务，不证明任意工具或任意生成程序正确。合同与评估器仍由可信源码提供；模型不能通过自己编写 schema 或评估器取得接受资格。命名空间读取仍是声明的语法子集，不是整个 Clojure 工程的完整静态分析。

旧 P2 store 继续受精确 host/worker identity 保护；P3 改变了合同与 bootstrap，因此没有自动把历史数据库迁移到新构建。P2 的完整可复现版本留在基线提交及历史证据中。JAR 发行、跨构建迁移、插件删除、UI 和其他外部副作用工具不属于本轮。

按项目要求尝试查找 `consult-expert`，当前环境没有该 skill 或工具，未进行外部专家审阅。上述验证是实际执行证据，不替代专家审查或程序正确性证明。
