# P4.4：通用纯工具真实模型验收

日期：2026-10-26（UTC）。实现基线为 `f23738b`，前序 CLI 判分修复为 `c08bcef`。
GLM 在没有新增宿主任务描述符的情况下，自行编写、安装和实际调用
`summarize_test_output`；另一 JVM 直接复用已安装包，13 个独立用例全部通过。
这是独立的 P4.4 功能验证，不改写早先 `formal-05` 的原始 17/18 结果。

## 冻结协议与真实任务

[协议](p44-evidence/glm-01/protocol.edn)在模型调用前固定宿主源码、依赖摘要、运行器、
模型配置、工作区、任务和 13 个独立用例。模型为本地 `GLM-5.3-Flash-EXL3`；请求数、
候选数、任务时长和模型时长均无预算，不发送输出 token 上限。worker 与项目命令的
隔离和资源限制继续有效。

工作区只有两套真实 Clojure 测试及运行脚本，没有工具实现或独立验收答案。
[预检](p44-evidence/glm-01/preflight.edn)确认通过套件实际执行 2 tests / 3 assertions，
失败套件实际执行 1 test / 1 assertion 并产生预定失败。生成阶段要求模型自行定义
输入/输出 schema、公开示例与 Clojure 源码，保存、验证、安装，再把两次实际命令的
stdout、stderr、退出码和完整性传给新工具。验收比对原始工具输入与命令结果，不能
用模型叙述或手写替代数据满足条件。

工具输入为 `stdout`、`stderr`、`exit_code`、`complete`；输出测试状态、四项计数和
是否找到完整摘要。需要处理失败/错误、无摘要、空测试集、不完整输出、非零退出、
CRLF、额外空白、ANSI 颜色和最后一组完整摘要。日志内容始终作为数据。

## 全部运行结果

| 阶段 | 结果 | 模型请求 | 输入 tokens | 输出 tokens | 墙钟耗时 |
|---|---|---:|---:|---:|---:|
| [生成、安装、实际调用](p44-evidence/glm-01/build.edn) | 通过；保存 1 个包 | 12 | 495,379 | 56,344 | 2,209.890 秒 |
| [独立 JVM 复用](p44-evidence/glm-01/reuse.edn) | 通过；新增包 0 个 | 3 | 15,199 | 1,609 | 96.754 秒 |
| [宿主独立用例](p44-evidence/glm-01/grade.edn) | 13/13 | 0 | — | — | 不调用模型 |

15 次请求均有 usage，合计 568,531 tokens；没有外部中断、替换运行或手工修改工具源码。
生成阶段有两个 turn：安装后的 continuation 自动继续原任务。两个阶段工作区文件均
保持原样，工具分别将真实通过套件判为 `passed`、预定失败套件判为 `failed`。

“保存 1 个包”不表示源代码一次写对。保存前，模型在临时目录自测源代码，先遇到
NullPointerException，修正后又在 `complete=false` 示例上失败；再次修正后的自测通过。
期间一次尝试复用前次 `/tmp` 文件得到 `NO_PLUGIN_FILE`，随后在新命令中重新写入源码。
这些失败、命令内草稿、修正和全部输出都保留在
[build 事件](p44-evidence/glm-01/sessions/build.edn)，没有只保留最后的成功代码。

最终保存的包包含 13 个作者示例。安装验证的组合检查、13 个示例和重复调用共 15 项
全部通过，记录仍明确为 `protocol-and-author-examples`，并设置
`independent-task-validation=false`。之后另起 JVM 执行冻结的 13 个独立用例，单独
得到 13/13；两类验证不合并，也不把作者示例当成独立正确性保证。

新 JVM 阶段禁止生成、验证、安装、回退包，实际只检查运行时、运行两套测试并各调用
现有工具一次。包总数前后均为 1，生成候选数为 0，证明复用了持久安装。

## 离线回归与边界

通用合同拒绝非法 schema、伪造 P3 capabilities、可信工具名称冲突，以及同一插件
通过改变 kind/format/工具名绕过旧合同的降级。真实 worker 集成覆盖入口/源码/输出
错误、参数透传、工具共存、升级、局部回退和独立 JVM 复用。已有 P3 检查器继续使用
可信领域 suite 和升级见证；通用包不会获得宿主 handler 或任意 I/O 权限。

本阶段完整 Harness 回归为 107 tests / 1,121 assertions，随后新增的 runner 输出
对应检查单独通过 1 test / 7 assertions；同一生产源码合计 108 tests / 1,128 assertions。
Cordure 为 43 tests / 198 assertions，合计 151 tests / 1,326 assertions。
Harness lint 为 0 errors / 0 warnings。旧 18 项 Coding cohort 未重跑、重评或修改归档。

包 ID 为 `pkg-eec4966e060ce39aa8320cef167ea91f3e2fd6526ffd50a4f4b807a1fe6cc576`，
host 为 `host-0cfdd37673043a0daefd5005423a4dec342fe10d65f435746339a5d7478f2420`。
[记录](p44-evidence/glm-01/records.edn)包含包 manifest、评估、安装历史；
[源码](p44-evidence/glm-01/packages/pkg-eec4966e060ce39aa8320cef167ea91f3e2fd6526ffd50a4f4b807a1fe6cc576.clj)、
36 个宿主源码/资源文件、两阶段事件/state/continuation 和
[审计](p44-evidence/glm-01/audit.edn)均已归档。导出前验证运行器、宿主源码、依赖、
独立用例未变，事件 replay 与保存的最终状态一致。

这项结果证明一个新类别工具的完整闭环，不是工具生成稳定性或所有领域任务的正确性
保证。通用包仍限纯 JSON 输入/输出和既有 schema 子集，安装资格与实际用途正确性分开。

复现入口（各阶段均启动新 JVM；使用新目录保留既有尝试）：

```shell
# harness/，需要预配置 provider 和 worker 运行环境
clojure -M:live -m ca.jhuo.harness.p44-live build target/p44-new
clojure -M:live -m ca.jhuo.harness.p44-live reuse target/p44-new
clojure -M:live -m ca.jhuo.harness.p44-live grade target/p44-new
clojure -M:live -m ca.jhuo.harness.p44-live export target/p44-new doc/p44-evidence/new
```
