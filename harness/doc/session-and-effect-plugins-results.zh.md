# 会话操作与可安装效果插件：实现与验证

日期：2026-10-26–27（UTC）。起点为 `58d5fd2`，范围遵循[阶段计划](session-and-effect-plugins-plan.zh.md)。
会话操作和效果插件均已实现，再对同一份源码执行全量回归与真实模型验收。
当前代码的完整回归已通过 193 项测试、1,942 个断言，零失败、零错误。真实模型验收
`glm-04` 已完成所有阶段：会话控制通过，但模型未完成插件编写与安装，工作流端到端
验收未通过。此前失败和中止的尝试分别归档，未计为通过。

| 检查 | 最终结果 |
| --- | --- |
| Cordure 与 Harness 完整回归 | 193 项测试、1,942 个断言全部通过；lint 零错误、零警告 |
| GLM 运行中 steering、follow-up、fork | 通过；另一个 JVM 也正确恢复 fork 历史 |
| GLM 自行编写并安装效果工具 | 未通过；零候选，最后一个构建响应以 `length` 结束 |
| 已安装工作流跨 JVM 复用 | 未通过；目标工具未安装 |
| 五组独立工作流输入 | 0/5；全部返回 `tool/unavailable` |
| 最终运行证据核对 | 115 份源码一致、117 个事件与重放一致、40 个命令全部结算 |

## 已实现的行为

会话控制通过持久事件追加输入。steering 在模型响应与完整工具批次之间领取；follow-up
成功衔接为新任务。输入 ID 支持幂等提交，取消暂停后续队列，重启后显式恢复。CLI chat
与嵌入 API 可以在同一宿主的请求执行期间接收控制。fork 从指定已关闭 turn 复制历史和
已提交摘要；不复制待处理输入或未完成命令，工作区和当前插件安装仍共享。

上下文插件保留当前任务的全部用户输入。明确的 provider 上下文溢出触发强制摘要，并
只重试一次普通请求。摘要按有界 UTF-8 片段推进，进度与原请求持久保存；最后一片成功
后才替换已提交摘要。无法缩减的输入明确失败，不无限重试。普通模型消息中的工具调用
与结果保持配对。

新增 `effect-tool` 包由隔离 worker 的 `plugin/step` 提出下一项操作。宿主检查声明、
授权及 schema，固定一个 bundle，按稳定 ID 保存决策、准备好的请求和执行结果。
文件与命令复用 Coding adapter；HTTP 使用显式 origin/method 授权、不跟随重定向、
只按环境变量引用注入凭据。每次调用最多 32 个效果，可通过任务限额降低。

恢复复用已结算步骤，文件写入按版本核对。命令或非幂等 HTTP 的结果 unknown 时停止
工作流并返回收据，不继续下一步。取消或 deadline 仍会先结算旧效果，再禁止新操作。
安装验证仅使用作者的模拟 trace，标记为 `protocol-and-author-traces`，不据此宣称独立
任务正确性。内部 read 不会把 AGENTS.md 标为模型已经看过。

## 验证安排与当前记录

定向测试已覆盖以下边界，均通过：

- 运行中追加、同批工具完成后的领取顺序、输入幂等、新任务预算、取消与重启队列、
  指定 turn fork、保留已准备请求、CLI 并发控制。
- 真实受控 HTTP 的上下文溢出分类、压缩后重试成功与再次失败、摘要片段缩小、
  Unicode 边界、部分摘要在新 JVM 中继续。
- 真实 worker 安装和执行文件工作流、作者 trace 验证不触发 I/O、授权与 schema 拒绝、
  取消后不写入、项目指令检查、与纯工具和检查器共存、升级及局部回退。
- 在决策、请求、文件发布及结果落库处强制退出 JVM；恢复不重复已完成步骤，已发布
  文件的修改时间不变。实际命令运行中退出后返回 unknown，不重复执行或启动下一步。
- HTTP origin/method 与 header 限制、凭据回显脱敏、响应截断、请求取消、独立 HTTP
  超时，以及 POST 完成后 JVM 丢失、恢复不重复发送。普通异常仍结算已知的子操作结果。

Cordure `clojure -T:build ci` 已通过 43 项测试、198 个断言，并完成 lint、namespace
加载、架构检查和 JAR 构建。Harness 首次完整回归于 22:25 UTC 开始，随后在复核中发现
按名称查询已安装效果工具的 authoring 时仍返回纯工具入口说明，主动中止该轮、修正并
补上断言。

22:35 UTC 开始的完整回归执行了 145 项测试、1,655 个断言，出现 2 个失败、0 个错误。
两处失败均来自旧的 Generation 调用次数检查：队列同步在没有新事实时重新计算计划，
使原来 10 次调用变成 14 次。修复为空同步复用已计算决策，保留原来的断言；相关 P1 与
会话测试通过 24 项测试、137 个断言。随后把全部 36 个测试 namespace 分成四组并行
重跑，已核对与源码发现结果及上一轮测试清单完全相同，没有遗漏或重复。
这一版本于 23:48 UTC 全部通过：Harness 145 项测试、1,655 个断言；连同 Cordure，共
188 项测试、1,853 个断言，零失败、零错误。完整 lint 和两份 fixture lint 均为零错误、
零警告。[检查汇总与各组记录](session-effects-evidence/checks/summary.json)保留了完整命令、
通过日志、先前中止日志和失败日志。

真实模型入口为 `ca.jhuo.harness.session-effects-live`，离线命令正负控制已通过。
正式运行保存源码与运行器摘要、所有候选和模型事件，并验证：模型编写安装文件/命令
工作流、运行中的 steering 与 follow-up、fork、另一 JVM 复用和五项独立输入。
第一份源码快照仅完成 preflight，因上述完整回归问题弃用，未发起模型请求。

## 真实模型首轮与摘要修复

首轮真实运行使用 GLM-5.3-Flash-EXL3，在 `glm-02` 中从空 store 开始。
模型完成 runtime/authoring 查询与 read 行为探测，但尚未保存候选。一次探测响应用了
30,680 个 completion tokens；较长的 provider 推理字段随后进入分片摘要。
2026-10-27 00:38 UTC，一次摘要返回 4,355 字节，超过原定 4,096 字节上限，任务明确失败。
输入文件保持不变，没有生成插件或执行插件效果。该轮不计为成功。

这次尝试共 11 个请求，用量全部可见：prompt 86,758、completion 72,737、合计
159,495 tokens。[原始记录与用量](session-effects-evidence/glm-02/audit.edn)及
[归档核对结果](session-effects-evidence/glm-02/verification.edn)完整保留。
核对通过了 115 份源码、45 个持久事件的逐条重放和一次通知、21 个命令全部结算，
另保留 20,683 个流式增量。零候选不代表工具任务已验证成功。

修复后，摘要输入省略 provider 的 `reasoning-content` 和 `reasoning` 字段，保留可见
对话、调用和工具结果；原始事实及近期普通请求仍完整保留。超长的最终摘要只对同一片段
重试一次，给出更明确的缩短要求，原硬上限不变。再次超长、空回复或工具调用仍明确失败，
已提交摘要、片段进度、失败响应和用量均保留。

新增回归验证正常请求保留推理字段、摘要输入排除这些字段、重试不推进片段、成功后继续、
再次失败停止及重放一致。相关 42 项测试、327 个断言通过，完整 lint 零错误、零警告。
2026-10-27 00:56 UTC 起，对修复后的同一源码再次执行四组完整回归，01:19 UTC 全部通过：
Harness 147 项测试、1,694 个断言；连同未改动的 Cordure，共 190 项测试、1,892 个断言，
零失败、零错误。36 个测试 namespace 完整覆盖且不重复，115 份源码摘要与运行前清单
全部一致。[摘要修复后的检查汇总](session-effects-evidence/checks-final/summary.json)和同目录日志
保存了实际结果；此前的检查和失败尝试继续保留。

新快照 `glm-03` 于 01:05 UTC 启动真实模型验收，与上述完整回归使用完全相同的 115 份
源码；两者并行执行期间没有修改源码。首个自动摘要分两片完成，输出分别为 2,491 和
3,435 字节，均低于 4,096 字节上限；01:33 UTC 提交摘要并恢复原任务。该段没有触发
长度修复重试。该轮随后因反复暴露的作者协议诊断问题而中止，详见下文。

该轮前两次保存尝试都因作者 trace 缺少每步的 `tool` 字段而被拒绝。模型收到错误后继续
查询合同和构造最小探测；这些提交仍保留在事件中。另一个后续摘要返回 4,422 字节，
宿主在同一片段和原 4,096 字节上限下执行一次长度修复，01:58 UTC 重试通过并恢复任务。

为排查嵌套字段传递，另做了两次独立接口探测，分别使用指定函数调用和自动工具选择。
第二次使用 `plugin_manager` 名称及 `manifest/examples/effects` 数组结构；两次原始流
都完整保留 `tool` 字段，返回值与固定输入一致。返回的调用仅作为数据检查，没有执行
宿主工具或修改验收 store。两次用量分别为 473 和 520 tokens，合计 prompt 518、
completion 475、总计 993 tokens。[第一次记录](session-effects-evidence/provider-probe-01/result.json)
及[第二次记录](session-effects-evidence/provider-probe-02/result.json)保存原始请求、SSE
和结果，均不计作插件任务通过。

第三次探测使用两组、每组四步的较长 effect trace，八个 `tool` 字段均保留；宿主的实际
SSE 解码器重放结果与独立 JSON 解析相同。但回复省略了 manifest 的 `description`，
所以整份原样复制检查失败，不能记为所有字段均保留。用量为 prompt 929、completion
739、总计 1,668 tokens。[第三次原始记录与差异](session-effects-evidence/provider-probe-03/analysis.json)
同时保留两个检查结论；三次接口探测合计 2,661 tokens，均未执行返回的函数调用。

本轮也暴露了作者协议错误的可诊断性不足：JSON schema 错误会返回具体字段路径，
但某些 manifest 语义检查仅向模型返回 `package/manifest` 和空 details。例如作者 trace
缺少 `tool`，或样例包含约定之外的字段，都会得到同一种通用错误。模型因此进行了多轮
探测与重新查询。这不计为验证通过，原始合同和已持久化的失败提交均保留。

2026-10-27 03:14 UTC，操作方中止 `glm-03`，以修复这一可复现的诊断缺口。该轮保存了
3 个探测包，进行了 2 次作者验证；没有保存目标工作流包，安装 revision 仍为 0，没有执行
任何嵌套效果。45 个模型请求中，44 个可见用量为 prompt 419,464、completion 188,939、
合计 608,403 tokens；最后一个中止请求的用量未知，不能按零计入。

[该轮状态](session-effects-evidence/glm-03/status.json)和
[归档核对](session-effects-evidence/glm-03/verification.edn)保留了 115 份运行源码、180 个
持久事件、88 个命令及数据库快照。事件与重放一致，输入文件未改动；一个命令仍未结算。
本轮退出前未写出内存中的流式观察记录，因此不声明本轮通知逐条核对或原始调用增量核对
已通过。

本轮归档文件使用[最终校验索引](session-effects-evidence/glm-03/archive-manifest-final.json)。
初次索引包含连接关闭后自动删除的 SQLite 临时 WAL/SHM 文件；原索引和修正说明均保留。
其余原始文件的大小与摘要全部未变，关闭后的数据库完整性检查也通过。

归档还发现旧审计脚本把 manifest 内部的字符串键与模型解码后的关键字直接比较，导致
三个包均被误判为来源不一致。单独按 JSON 值核对 manifest，并逐字核对源码后，三个包
全部与模型提交一致；原审计错误也保留在归档中。

诊断修复为 manifest 语义错误补上 `details.problems`，覆盖具体样例、trace 步骤、字段
及预期值，一次最多 20 项；拒绝规则和授权不变。审计改用 JSON 值比较 manifest，源码
仍逐字比较。新增正反控制验证合法保存包可通过、修改源码或嵌套 manifest 值仍被拒绝。
相关 9 项测试、119 个断言通过，完整 lint 零错误、零警告。修复后的四组完整回归于
03:29 UTC 启动，03:50 UTC 全部通过：Harness 150 项测试、1,744 个断言；连同未改动的
Cordure，共 193 项测试、1,942 个断言，零失败、零错误。36 个 namespace 完整覆盖且不
重复，115 份源码与运行前摘要相同。[本版完整检查记录](session-effects-evidence/checks-diagnostics/summary.json)
保留所有分组命令、日志、源码摘要及 lint 日志。

## 最终真实模型验收

`glm-04` 于 03:31 UTC 启动，04:48 UTC 完成全部阶段，与上述完整回归的 115 份源码
摘要完全一致。任务、五组独立输入和验收判定保持原样，未手写或替换模型候选。

构建阶段未通过。03:56 UTC，模型直接调用 `exec` 探测 Clojure/Java 工具链，违反该
任务禁止直接调用 write、edit、exec 的约束。随后一个普通请求持续约 45 分钟，provider
在 04:44 UTC 以 `finish_reason=length` 结束，返回 completion 65,536、prompt 6,643，
合计 72,179 tokens。宿主记录 `model/incomplete` 并结束任务。请求未设置 `max_tokens`，
原定四项请求数、候选数和时间预算仍均为 nil。

该阶段共 8 个模型请求，其中 3 个摘要请求均成功；没有保存包或进行作者验证，安装
revision 为 0，输入文件保持不变，没有执行嵌套效果。上述直接调用和不完整响应均保留
在[构建结果](session-effects-evidence/glm-04/build.edn)及
[用量与失败记录](session-effects-evidence/glm-04/audit.edn)中。

会话控制于 04:45 UTC 通过。首个请求开始后提交 steering 与 follow-up，当前任务最终
回复 `STEER-742`，后续新任务回复 `FOLLOWUP-965`；两者任务 ID 不同，待处理队列为空。
从第一个关闭的 turn fork 后，模型正确回复 `STEER-742`。
[会话验收记录](session-effects-evidence/glm-04/sessions.edn)保留提交时机、领取事件和 fork
历史。另一个 JVM 中再次查询同一分支，仍正确回复该 token。

工作流复用未通过：新 JVM 查询后确认 `compile_labels` 未安装并报告失败，没有保存、
验证或安装新包；该阶段还直接执行了 `ls -la .`，严格验收同样记录为失败项。
[复用记录](session-effects-evidence/glm-04/reuse.edn)包含实际回复与 fork 恢复结果。
五组独立输入仍全部执行，结果为 0/5，均返回 `tool/unavailable`，没有任何嵌套效果。
这反映目标工具缺失，尚不能据此评价一个已安装候选的标签处理正确性。
[独立输入结果](session-effects-evidence/glm-04/grade.edn)保留逐项错误和输出状态。

最终核对通过 115 份运行源码、117 个持久事件及重放、40 个已结算命令。带观察器的模型
阶段持久通知逐一一致，保存了 31,780 个流式增量；构建阶段 7 个完整工具调用的名称、ID
和参数从原始增量重组后，与持久结果完全相同。零候选意味着没有待核对来源的插件包，
不能将空的来源比较计为插件任务通过。
[证据核对](session-effects-evidence/glm-04/verification.edn)、
[调用与阶段汇总](session-effects-evidence/glm-04/acceptance-summary.edn)和
[161 份归档文件的校验索引](session-effects-evidence/glm-04/archive-manifest.json)保存完整结果。

`glm-04` 共 18 个模型请求，用量全部可见：prompt 106,595、completion 107,675、
合计 214,270 tokens。三轮正式尝试及三次接口探测的已知用量共 prompt 614,264、
completion 370,565、合计 984,829 tokens，另有 `glm-03` 最后一个中止请求的未知用量。
效果插件的自动化安装、执行和恢复测试已通过；真实模型自行编写插件的端到端验收仍未通过。

## 复现入口

Harness 的完整回归从 `harness/` 目录执行：

```shell
clojure -M:test:integration -m cognitect.test-runner -d test -d integration
```

Cordure 的完整 CI 从 `cordure/` 目录执行 `clojure -T:build ci`。
真实模型验收需要配置兼容 provider，并使用新的运行目录；以下各命令均启动独立 JVM，
仍从 `harness/` 目录执行：

```shell
clojure -M:live -m ca.jhuo.harness.session-effects-live prepare target/session-effects-new .. config/local-glm.edn
clojure -M:live -m ca.jhuo.harness.session-effects-live build target/session-effects-new
clojure -M:live -m ca.jhuo.harness.session-effects-live sessions target/session-effects-new
clojure -M:live -m ca.jhuo.harness.session-effects-live reuse target/session-effects-new
clojure -M:live -m ca.jhuo.harness.session-effects-live grade target/session-effects-new
clojure -M:live -m ca.jhuo.harness.session-effects-live export target/session-effects-new target/session-effects-export
```

prepare 固定源码、运行器、任务、检查输入和命令正负控制；后续阶段会拒绝源码变化。
模型负责从空 store 编写和安装插件，独立检查器核对真实文件、嵌套操作与命令结果。
重启复用阶段禁止改动安装包。失败尝试保留原目录，后续尝试使用新目录。

## 适用边界

上下文溢出的边界用受控 HTTP 响应验证；不将它计为真实 provider 自然达到上下文上限。
安装时的作者 trace 与独立任务验收分开记录。fork 不隔离工作区，插件回退不撤销外部效果。
同一 store 仍由单宿主独占，尚无跨进程控制 RPC、Web 界面或跨构建会话迁移。

当前环境没有可用的 consult-expert skill 或工具，本轮未进行该项外部专家复核。
