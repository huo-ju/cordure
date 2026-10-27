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

## 新候选的原字节迁移复验

21:40 UTC，原始 glm-03 新生成并安装的 `pkg-d10ffc41…` 在包含两项合同修正的最终宿主上
完成迁移复验。该候选的作者示例使用 `exited`，读取调用省略 limit，采用宿主默认窗口。
源码和 manifest 保持原字节，并与原 store 中的模型响应和保存命令逐条核对一致。

新 store 中作者验证通过 3/3，安装 revision 为 1。原任务与重复值、空输入、覆盖已有文件、
带空格路径和 Unicode 五项独立输入全部通过，合计 6/6；随后另启 JVM，复用同一个包
通过 1/1，包数量仍为 1，安装 revision 未变。检查包含实际读写、命令验证、返回值与输出
文件一致性及源文件未修改，见[安装与输入检查](window-limit-requalification-evidence/glm-03-installed-02-corrected-launch/install-grade.json)
和[新 JVM 复用](window-limit-requalification-evidence/glm-03-installed-02-corrected-launch/reuse.json)。

该项复验直接通过宿主操作调用已生成的候选，新增模型请求为 0。原始三轮 GLM 运行与最终
版本上的新 store 生成验收继续单独结算。140 份宿主源码逐一匹配已通过的回归基线；
SQLite 备份完整性检查通过，命令全部结算。成功档案含 208 份文件及其哈希清单。

首次复验启动遗漏集成测试 classpath，加载 fixture 前便退出，没有执行候选。该失败也已
封存为独立档案，随后只修正启动命令，在新目录完成上述复验。两份档案的逐文件核验结果见
[归档检查](window-limit-requalification-evidence/verification.json)。

## 最终合同上的新 store GLM 验收

2026-10-27 22:43 UTC，包含 exec 状态与窗口上限两项修正的冻结宿主完成新 store 验收。
GLM 自行生成源码、manifest 和作者 trace，再保存、验证、安装并实际执行。原任务、
会话追加、steer、fork、新 JVM 中的工具复用和分支记忆均通过；五项独立输入通过 5/5。
最终作者验证为 4/4，与独立任务检查分别记录。

本轮共 44 次模型请求，其中 14 次摘要，已知用量 465,290 tokens，全部请求均有用量记录。
7 次保存尝试中保留了 3 次保存错误和 4 个候选。前两次作者验证分别因 read 结果缺少字段、
`instructions` 类型不符被拒绝；模型查询精确合同后修正候选。一段摘要因 4,100 字节
超过 4,096 字节合同被拒绝，后续重写通过，其失败用量也计入总数。源码、manifest 和任务
输入均没有人工改写。复用前后仍为同一组 4 个包，安装 revision 保持 1。

见[完整验收摘要](window-limits-live-evidence/glm-01/acceptance-summary.edn)和
[来源及事件审计](window-limits-live-evidence/glm-01/verification.edn)。原始模型响应、流式
调用、候选与评估、工作区结果、命令收据和 SQLite 备份均已保留；105 条命令全部结算。
138 份运行快照及补存的两份依赖声明与完整回归基线一致，本地 main 的同一组 140 份文件
也逐项匹配。

构建在终端重启后由原 JVM 继续完成，149 条持久事件与观测逐条一致。原构建退出码记为
未知，控制台输出的可能缺口保留说明；后续子进程恢复原 rg 路径，配置、宿主和 worker
身份核对通过。[阶段记录](window-limits-live-evidence/glm-01/stage-exit-codes.json)与
[252 份文件的哈希清单](window-limits-live-evidence/glm-01/archive-manifest.json)记录了恢复
和封存过程，SQLite 完整性检查通过。
