# 工具窗口上限合同

真实 GLM 编写插件时生成了 `read {:limit 50000}`。工作区实际默认只接受最多
2,000 行，但此前公布的输入 schema 只有正整数约束。作者 trace 因此可能通过验证，
安装后的同一调用才收到 `workspace/window`。`glob`、`grep` 和 `exec_output`
也存在同类声明遗漏。

本次修正让工作区工具的 schema 读取当前配置中的上限，并在说明中列出上限和默认值；
`exec_output` 声明实际已有的固定上限。执行层的限制与默认值保持不变。

| 工具 | 上限来源 | 默认配置：上限／省略 limit 时 |
|---|---|---|
| `read` | `:max-read-lines`／`:read-lines` | 2,000／200 行 |
| `glob`、`grep` | `:max-search-results`／`:search-results` | 1,000／100 项 |
| `exec_output` | 执行输出读取器的固定窗口 | 2,000／200 行 |

超限调用现在在工具输入检查或作者 trace 验证阶段返回带 `limit` 字段路径的
`schema/invalid`。配置了不同上限的宿主会公布各自的实际值。

## 验证

三个新增回归用例覆盖默认及自定义工作区上限、上限处的成功调用、省略参数时的窗口、
命令输出读取，以及作者验证不执行真实读取。有效的作者 trace 仍能安装并完成真实调用。
补丁前为 3 个测试、66 条断言、37 处失败；补丁后全部通过。Lint 为零错误、零警告。

最终完整 Harness 回归覆盖 43 个命名空间、184 个测试、2,222 条断言，零失败、零错误。
Cordure 核心源码与既有通过基线逐文件一致，沿用其 43 个测试、198 条断言的记录；合计
227 个测试、2,420 条断言。命令、退出码、源码哈希和原始输出见
[检查档案](window-limit-evidence/checks/summary.json)。

两份真实模型候选保持源码和 manifest 原字节，在新 store 中完成补丁前后对照复验：

| 候选 | 旧合同 | 修正后合同 |
|---|---|---|
| 首份候选 | 缺少 write 的 `expected_version`，拒绝；未发现读取上限问题 | 第一个 read 的 `limit` 超限，拒绝 |
| 模型修正 write 后的候选 | 作者验证通过 6/6 | 第一个 read 的 `limit` 超限，拒绝 |

四次复验均未执行真实效果，安装 revision 保持 0。第二份候选的旧合同验证结果直接复现
了作者示例能够掩盖执行限制的问题；模型源码与 manifest 没有经过人工修改。
详细对照见[旧合同](window-limit-evidence/replays/before/summary.json)与
[修正后合同](window-limit-evidence/replays/after/summary.json)。

另外尝试将原始 glm-01 已成功执行的最终候选原样装入新宿主，再运行独立输入和新 JVM
复用。安装前的验证发现其第一条示例仍声明 `exec.status=completed`，被前一项状态合同
修正拒绝；独立输入与复用均未执行。该尝试记录为未通过，保留候选、命令、失败输出与
评估事实。它的原始执行成功记录仍然有效，但不能计作新合同下的重新安装成功。
见[未通过的迁移复验](window-limit-evidence/old-candidate-requalification/rejection.json)。

所有真实模型运行均保留各自冻结的源码、任务和 store；运行期间不混入补丁。
本次回归和复验证据已按[逐文件清单](window-limit-evidence/archive-manifest.json)封存。

作者验证仍只验证协议及给出的示例。窗口声明不会使示例成为任务正确性证明，实际任务
结果与独立输入检查继续单独验收。
