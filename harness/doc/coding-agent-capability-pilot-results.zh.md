# Coding Agent 真实模型试运行结果

2026-10-24，按[能力测试方案](coding-agent-capability-test-plan.zh.md)运行 C1、C3 各一次：
**配置合并修复通过；CLI 功能开发失败，原因是破坏了原有 rollback 参数合同。**
两项都由真实 DeepSeek 模型选择工具、修改文件和运行测试；最后由独立程序验收。
实验产物保存在独立项目副本中。

后续已对 CLI 失败补丁完成定向修复，修复版通过 **97 tests / 530 assertions** 和
**12 项独立 CLI 检查**，见下文“CLI 后续修复”。原始模型试运行仍记录为失败。

## 结果

| 案例 | 独立结论 | 模型运行时间 | 模型请求 | Provider total tokens |
| --- | --- | ---: | ---: | ---: |
| C1 CLI 帮助与参数诊断 | task-failed | 171.317 秒 | 26 | 673,769 |
| C3 多模块配置合并修复 | passed | 50.948 秒 | 10 | 99,023 |

时间是生产 Agent 循环的耗时，不包含预检及模型结束后的验收。两项使用独立 store 和
仓库，同时运行；各只有一次模型尝试。[逐项结果](capability-pilot-evidence/pilot-01/observations.edn)
保留了失败。六案三次的正式 18 轮评测尚未执行，不能把这两项试验解释为稳定成功率。

固定配置为 `deepseek-flash`、thinking enabled、reasoning effort low、最大输出
32,768 tokens；每任务 10 分钟、30 次模型请求，单次模型/项目命令默认 120 秒。
实际响应中的模型 ID 均为 `deepseek-flash`。36 次响应均含 usage，总计输入
753,331、输出 19,461、总量 **772,792 tokens**；输入缓存命中 711,552，reasoning
9,348 已包含在输出量中，不能再次相加。无未知 usage。

## C3 成功体现的能力

模型先按 README 运行真实测试，得到 **2 tests / 7 assertions，3 failures / 0 errors**。
失败输出进入后续实际模型请求；代码尚未修改时的文件摘要与冻结起点一致。

随后模型定位两个模块中的真值与存在性混淆：合并函数使用 `(or overlay base)`，
来源函数使用 `(if (get-in overlay path) ...)`。它修改合并与来源实现，添加一个新的
回归文件，保留原有公开函数、CLI、测试和目录规则。

最终公开测试为 **11 tests / 30 assertions，全部通过**。独立验收进一步通过
12 组未提供给模型的输入及一次 CLI 检查，覆盖 nil/false、0/空字符串、嵌套 map、
vector 替换、空 map、Unicode 键、跨层继承和叶子来源。
merge/trace 的最终实现仍是纯函数，没有新增依赖。

这提供了一次“复现已有缺陷 → 跨模块修复 → 补回归 → 独立验证”的成功证据。
它没有出现模型自己的实现先失败再修复的过程，不计作那类自我修正。

- [验收及实际输出](capability-pilot-evidence/pilot-01/config-overlay/acceptance.edn)
- [模型生成的完整补丁](capability-pilot-evidence/pilot-01/config-overlay/changes.patch)
- [文件来源与测试过程核对](capability-pilot-evidence/pilot-01/config-overlay/audit.edn)

## C1 失败说明了什么

新增的 `help`、`--help` 和参数诊断均通过独立进程检查。模型新增测试后运行出
**96 tests / 524 assertions，全部通过**，并在最终回复中声称保留了原命令行为。
但是独立验收发现 `rollback` 传给 `app/operate!` 的值变了：

```clojure
;; 原合同，验收示例
{:action "rollback" :target-revision 3 :expected-revision 9 :plugin-id "checker/a"}

;; 实验补丁实际传入
{:revision 9 :plugin-id "checker/a"}
```

模型把 `:expected-revision` 放进 `cond->` 的条件位置，又把取 revision 的表达式
放进变换位置，丢失了 `action`、`target-revision`、`expected-revision`。原有公开测试
没有覆盖这项 CLI 转发合同，模型补的测试也主要覆盖 help、参数和 list，因此全部
公开测试通过仍不足以证明旧功能保留。独立验收的 15 项检查中，14 项通过、这项失败。

过程中的“测试失败后通过”也需要区分：模型先修正了自己写入的语法错误；后来一次
失败来自新增测试错误地要求缺失配置统一返回 `:host/failed`，而原实现保留具体的
`:artifact/not-regular`。模型修正了该测试假设，**没有发现 rollback 回归**。

这次失败已形成公开[回归测试](../test/ca/jhuo/harness/cli_contract_test.clj)：同时检查有、
无 plugin-id 的完整管理参数、结果和 host 关闭。当前原代码通过 **1 test / 6 assertions**；
同一测试在冻结的失败补丁上得到 **2 failures / 0 errors**，且没有修改候选文件。
该测试在试运行结束后加入，不把它冒充当时模型已经可见的测试。

- [独立验收及错误实参](capability-pilot-evidence/pilot-01/cli-help/acceptance.edn)
- [保留的失败补丁](capability-pilot-evidence/pilot-01/cli-help/changes.patch)
- [修正步骤、文件来源与测试记录](capability-pilot-evidence/pilot-01/cli-help/audit.edn)
- [新增回归拒绝失败补丁的输出](capability-pilot-evidence/rollback-regression.edn)

## CLI 后续修复

2026-10-24，在独立修复副本中加入已经公开的 rollback 合同回归，先复现
**97 tests / 530 assertions，2 failures / 0 errors**。随后仅把 `:expected-revision`
放回 `cond->` 的初始参数 map，保留可选 plugin-id 的条件关联。

修复后同一测试集 **97 tests / 530 assertions 全部通过**；无配置帮助、错误参数和
原有命令转发等 **12 项独立检查全部通过**，lint 为 0 errors / 0 warnings。
完整管理参数在有、无 plugin-id 两种情况下均正确。

本次记录类型是 Codex 定向修复，新增 DeepSeek 请求数为 0。修复位于独立实验副本，
原始失败项目和 30 份归档文件的摘要保持不变，原 C1 观测继续记为 task-failed。

- [仅修复回归的最小补丁](capability-pilot-evidence/cli-help-repair-01/repair.patch)
- [含 help 功能和测试的完整修复版补丁](capability-pilot-evidence/cli-help-repair-01/changes.patch)
- [修复后独立验收](capability-pilot-evidence/cli-help-repair-01/acceptance.edn)
- [修复前的失败输出](capability-pilot-evidence/cli-help-repair-01/before-fix-tests.edn)
- [修复身份与范围](capability-pilot-evidence/cli-help-repair-01/summary.edn)

## 实验可信度与运行边界

执行前验证了两个起点、两个参考修复和五种错误修复。原代码及只改最终回复的情况
不能通过；“始终退出 0”、truthy 回退、浅合并、vector 拼接、关闭断言均被拒绝。
首次无模型预检遇到 JDK 加密策略文件未挂载，三个原有 HTTP 测试因此报错；补齐
只读工具链挂载后，原有 **91 tests / 445 assertions** 全部通过，才开始模型任务。
这次环境失败保留在预检记录中，消耗零次模型请求。

项目从公开文件白名单导出到独立 Git 仓库，包含本轮尚未提交的 P4 代码。
宿主、store、参考修复与私有验收不进入候选挂载；模型命令不联网，不继承密钥。
验收时项目只读。期望值留在宿主，候选代码在独立进程中接受输入；CLI 的旧命令
转发使用受控 adapter，list 使用实际 SQLite。此项检查验证转发合同，不代替完整
的 worker/包安装集成矩阵。

运行后核对了宿主源码身份、完整补丁、新文件、候选快照、工具事实和 provider usage。
五个最终变更文件都与最后一次成功 write/edit 的摘要一致；两个数据库完整性检查
通过，87 个 command 全部结算。[协议](capability-pilot-evidence/pilot-01/protocol.edn)、
[控制结果](capability-pilot-evidence/pilot-01/preflight.edn)、
[汇总核对](capability-pilot-evidence/pilot-01/audit.edn)及
[留存文件摘要](capability-pilot-evidence/pilot-01/artifacts.edn)可检查这些事实。
原始 events、SQLite、命令日志和完整宿主快照保存在
`harness/target/capability-pilot/pilot-01/`；预检失败位于
`harness/target/capability-pilot/preflight-01/`。

本次真实模型使用了 read、grep、write、edit、exec。glob 和 exec_output 的真实模型
覆盖、长日志诊断、检查器生命周期、新 JVM 持续开发以及正式重复评测仍待后续案例。
未改变 Cordure 内核或 Harness 生产实现；新增的是实验执行器、公开夹具、验收与回归。
当前环境没有 `consult-expert`，未进行外部专家复核。

## 复现入口

在 `harness/` 目录运行；prepare 的目标必须是新目录。模型凭据使用已有的
`DEEPSEEK_API_KEY` 环境变量引用。

```shell
clojure -M:test:live -m ca.jhuo.harness.capability-runner prepare target/capability-pilot/new-run ..
clojure -M:test:live -m ca.jhuo.harness.capability-runner run target/capability-pilot/new-run cli-help
clojure -M:test:live -m ca.jhuo.harness.capability-runner run target/capability-pilot/new-run config-overlay
```

prepare 会跑正负控制，run 会核对冻结身份并拒绝覆盖已有尝试。当前执行器只接受
这两个 pilot 案例。运行是否完成与任务是否通过分别记录；自动化调用应读取
`CASE/summary.edn` 的 `:outcome`，不能把 runner 进程退出 0 当成能力通过。
新的 rollback 回归已进入当前源树，后续 prepare 将产生新起点，不复用这次观测。

执行器本身的 **3 tests / 12 assertions** 通过，检查未知 usage、仅回复成功、起点
文件与失败反馈等判定。新增源码 lint 为 **0 errors / 0 warnings**。
后续应先用新增回归验证 CLI 开发不会破坏旧命令，再补齐其余四项执行器和正式重复评测。
