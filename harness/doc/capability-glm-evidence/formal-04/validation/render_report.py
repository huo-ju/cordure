"""Render the completed fresh cohort without combining recovered earlier results."""
import json
from pathlib import Path

control = Path(__file__).resolve().parent
assert not (control / "argument-expansion-assessment.json").exists(), (
    "The discovered production argv defect requires a new acceptance batch and report; "
    "this earlier report template must not be used to claim final acceptance.")
harness = control.parents[2]
archive = harness / "doc/capability-glm-evidence/formal-04"
cohort = control.parent / "formal-04"
audit = json.loads((archive / "audit.json").read_text())
runs = json.loads((archive / "observations.json").read_text())
ready = json.loads((cohort / "launch-ready.json").read_text())
validation = json.loads((archive / "validation/validation.json").read_text())
complete = json.loads((control / "complete.json").read_text())
assert len(runs) == audit["observed-runs"] == complete["runs"] == 18
assert audit["result-population"] == "original-cohort"
assert audit["uninterrupted-first-attempt-cohort?"]
assert audit["launch-environment-unchanged?"]
assert validation["source_sha256"] == ready["source-sha256"]
assert all(validation[name]["failures"] == validation[name]["errors"] == 0 for name in ["core", "harness"])
for run in runs:
    run["case/id"] = run.get("case/id", run.get("id"))
assert len({(run["case/id"], run["repetition"]) for run in runs}) == 18
passes = sum(run["outcome"] == "passed" for run in runs)
strict = audit["strict-full-acceptance?"]
review_path = archive / "validation/cli-diagnostic-review.json"
diagnostic_review = json.loads(review_path.read_text()) if review_path.exists() else None
if diagnostic_review:
    reviewed_run = next(run for run in runs if run["case/id"] == "cli-help" and run["repetition"] == 3)
    assert reviewed_run["outcome"] == diagnostic_review["raw-outcome"] == "task-failed"
    assert diagnostic_review["contract-review-outcome"] == "passed"
    assert diagnostic_review["other-checks-passed?"]
    assert not diagnostic_review["model-rerun"] and not diagnostic_review["grader-rerun"]
prefix = "capability-glm-evidence/formal-04"
cases = [("cli-help", "C1", "CLI 帮助、参数诊断与旧命令回归"),
         ("command-query", "C2", "命令记录查询与 session 过滤"),
         ("config-overlay", "C3", "多模块配置合并修复"),
         ("long-log-repair", "C4", "长日志诊断与修复"),
         ("checker-lifecycle", "C5", "检查器生成、安装、调用与跨 JVM 复用"),
         ("continued-development", "C6", "新 JVM 中继续开发 status 过滤")]
labels = {"passed": "通过", "task-failed": "任务未通过", "infra-error": "服务错误", "harness-error": "宿主错误", "budget-exhausted": "预算耗尽"}
number = lambda value: "未知" if value is None else f"{value:,}"
lines = ["# GLM 启动环境修正后的完整验收", "",
         f"批次：`formal-04`。任务开始时间：2026-10-25 06:31:59 UTC；完成记录时间：{complete['at']}。", "",
         f"18 次独立运行全部完成，冻结验收器的原始评分通过 **{passes}/18**。"
         f"六类各至少 2/3 的功能门槛{'达到' if audit['functional-threshold-met?'] else '未达到'}；"
         f"严格整批验收{'通过' if strict else '未通过'}。", "",
         "本批次从 18 个新工作区和 store 开始，准备时即登记全部任务。执行期间没有重启任务、补测替换或借用旧批次结果。模型为用户指定的 `GLM-5.3-Flash-EXL3`，地址为 `http://200.110.0.21:8888/v1`。", "",
         "## 启动问题的根因与修正", "",
         "上一轮准备阶段和 systemd 启动阶段的 `PATH` 不同，运行器的任务配置又没有显式保存 `rg`。宿主每次打开显式配置时重新解析工具，得到不同的绝对路径，与已安装配置不一致，因此正确拒绝重开。两份程序的版本号相同，不能替代配置和文件身份一致。上一轮固定补测进程的 `PATH` 使任务能够继续，但运行器仍依赖启动环境中的默认选择。", "",
         "本次在运行器中修正：`preflight` 保存 `rg` 的真实路径及 SHA-256；`prepare` 将该路径写入全部任务配置，并把工具身份写入协议；任务及各阶段开始前核对工具文件和配置。宿主原有的安装兼容性检查保留。", "",
         "跨环境测试先在一份 `PATH` 下预装真实检查器，再在优先指向另一份 `rg` 的环境中重开。取消路径固定能复现 `:installation/incompatible`；使用固定路径后，真实 systemd 服务能够重开、搜索文件，并保持安装、包和事件不变。该测试没有模型调用。另一个测试确认同一路径的程序被替换后，摘要检查会拒绝运行。专项共 **7 tests / 46 assertions** 通过。", "",
         f"见[分析和控制结果]({prefix}/validation/environment-assessment.json)、[专项日志]({prefix}/validation/targeted-environment.log)、[修正补丁]({prefix}/validation/environment-fix.patch)及[修改文件摘要]({prefix}/validation/environment-fix-source.json)。", "",
         "## 新批次的准备与验证", "",
         "独立 systemd 服务完成全量检查、预检、准备和任务执行，服务总时限为 `infinity`。启动器固定 `PATH` 和 Java 程序，核对九个执行文件及启动脚本的摘要。全部 18 个 store 在正式调用模型前，均已由实际启动环境成功打开并验证工具配置；C5 仅预装命名空间检查器，其余任务没有预装生成包，模型调用数为零。", "",
         "六类任务的正反例预检全部通过。正式任务、模型请求、候选次数和模型响应时长均不设预算，客户端不发送 `max_tokens`；命令与 worker 隔离及输入输出大小约束继续生效。并行任务数为 3。", "",
         "| 检查 | 测试 | 断言 | 结果 |", "| --- | ---: | ---: | --- |"]
for name, title in [("core", "Core 全量"), ("harness", "Harness 全量")]:
    result = validation[name]
    lines.append(f"| {title} | {result['tests']} | {result['assertions']:,} | 零失败、零错误 |")
lines += [f"| 合计 | {validation['total_tests']} | {validation['total_assertions']:,} | 通过 |", "",
          "Core 的 lint、生产命名空间加载、架构检查与 JAR 构建也通过；Harness lint 为零错误、零警告。",
          f"记录见[验证清单]({prefix}/validation/validation.json)、[Core 日志]({prefix}/validation/regression-core.log)、[Harness 日志]({prefix}/validation/regression-harness.log)和[启动前检查]({prefix}/launch-ready.edn)。", "",
          "## 真实模型结果", "", "| 用例 | 内容 | 重复 1 | 重复 2 | 重复 3 | 通过数 |", "| --- | --- | --- | --- | --- | ---: |"]
for identifier, short, description in cases:
    subset = sorted((run for run in runs if run["case/id"] == identifier), key=lambda run: run["repetition"])
    assert len(subset) == 3
    cells = [f"[{'原始未通过（诊断漏判）' if diagnostic_review and identifier == 'cli-help' and run['repetition'] == 3 else labels.get(run['outcome'], run['outcome'])}]({prefix}/{identifier}/{run['repetition']}/summary.edn)" for run in subset]
    lines.append("| " + " | ".join([short, description, *cells, f"{sum(run['outcome']=='passed' for run in subset)}/3"]) + " |")
if diagnostic_review:
    lines += ["", "C1-3 的唯一未通过项是验收器漏判。缺少参数时，实际子进程退出 1，输出为 `cli: run requires a SESSION id and TEXT.`，下一行列出 `cli run CONFIG SESSION TEXT`；这满足原任务要求的可读诊断。冻结验收器仅匹配 `required` 等词，没有匹配 `requires`。该运行其余验收项全部通过。",
              f"上表和审计保留原始评分；仅对这项已保存证据做合同复核后，通过数为 **{passes + 1}/18**。C1 的原始 2/3 已达到预设门槛，严格整批结论不依赖这次复核。运行期间没有修改正式批次使用的源码、候选项目或评分，也没有重跑该任务的模型或验收子进程。见[复核证据]({prefix}/validation/cli-diagnostic-review.json)和[原始独立验收]({prefix}/cli-help/3/phase-1-acceptance.edn)。"]
usage = audit["usage"]
lines += ["", "C5 和 C6 的第二阶段由新的 JVM 执行。独立验收检查功能、原行为回归、路径约束和过程证据；模型声称完成或单个命令退出 0 不能替代这些检查。", "",
          f"共 **{usage['requests']:,}** 次模型请求，{usage['responses-with-usage']:,} 次有用量记录，{usage['requests-with-unknown-usage']:,} 次用量未知。已知输入 {number(usage['known-prompt-tokens'])}、输出 {number(usage['known-completion-tokens'])}，合计 {number(usage['known-total-tokens'])} tokens。服务未分别报告的推理和缓存命中 token 保持未知。", "",
          "| 运行 | 请求 | 已知输入 tokens | 已知输出 tokens | 总 tokens | 耗时（秒） |", "| --- | ---: | ---: | ---: | ---: | ---: |"]
for identifier, short, _ in cases:
    for run in sorted((run for run in runs if run["case/id"] == identifier), key=lambda run: run["repetition"]):
        item = run["usage"]
        lines.append(f"| {short}-{run['repetition']} | {item['requests']} | {number(item['known-prompt-tokens'])} | {number(item['known-completion-tokens'])} | {number(item['known-total-tokens'])} | {run['elapsed-ms']/1000:.1f} |")
lines += ["", "耗时包括服务排队、生成、工具执行与独立验收，不代表模型单独的生成速度。", ""]
latency_path = archive / "validation/latency-observations.json"
if latency_path.exists():
    latency = json.loads(latency_path.read_text())
    lines += [f"例如，C5-2 的一条回复输出 {latency['usage']['completion_tokens']:,} tokens，"
              f"端到端耗时 {latency['elapsed-ms']/1000:,.1f} 秒。"
              f"这项时长包含排队与生成；该条回复的用量和事件摘要见[时长观测记录]({prefix}/validation/latency-observations.json)。", ""]
lines += ["## 最终审计与范围", "",
          f"冻结源码包含 {ready['source-files']} 个文件，摘要为 `{ready['source-sha256']}`；协议摘要为 `{ready['protocol-sha256']}`。源码、挂载依赖、固定工具和启动环境均通过最终一致性检查。", "",
          "审计还核对了 18 个唯一结果、启动前后任务配置摘要、store 中的工具配置、全部真实请求的模型和服务地址、缺省输出 token 参数、任务与续接的无预算设置、SQLite 完整性、事件导出一致性、纯 replay、命令结算、用量重算及最终工作区摘要。", "",
          f"见[最终审计]({prefix}/audit.edn)、[冻结协议]({prefix}/protocol.edn)、[环境初始记录]({prefix}/validation/launch-environment.json)、[环境最终记录]({prefix}/validation/environment-final.json)及[归档文件摘要]({prefix}/artifacts.edn)。原始事件、数据库、命令输出和工作区保留在 `harness/target/capability-glm/formal-04/`。", "",
          "此前有中断和环境补测的 `formal-03` 仍按原结果保留，见[上一轮报告](coding-agent-capability-glm-results.zh.md)。本次没有追溯改写旧批次的验收结论。", ""]
followup_prefix = "capability-glm-evidence/grader-diagnostic-followup"
followup = harness / "doc" / followup_prefix
if (followup / "artifacts.edn").exists():
    fix = json.loads((followup / "validation.json").read_text())
    application = json.loads((followup / "application-validation.json").read_text())
    replay = json.loads((followup / "saved-observation-recheck.json").read_text())
    assert fix["failures"] == fix["errors"] == fix["exit"] == 0
    assert application["applied_to_main"] and application["source_matches_validated_copy"]
    assert application["formal_archive_unchanged"]
    assert application["source_sha256"] == fix["source_sha256"]
    assert replay["observed-invocations-replayed"] == 33
    assert replay["live-model-calls"] == replay["new-candidate-processes"] == 0
    assert sum(len(run["changes"]) for run in replay["runs"]) == 1
    current_tests = validation["core"]["tests"] + fix["tests"]
    current_assertions = validation["core"]["assertions"] + fix["assertions"]
    lines += ["## 验收器漏判的后续修正", "",
              "正式批次执行期间，在源码一致的隔离副本中将诊断匹配从 `required` 改为 `require[sd]?`，覆盖 `require`、`requires` 和 `required`。新增回归通过实际隔离 CLI 子进程验证三种文字；空诊断和错误退出码仍必须失败。原验收器在这项回归中出现预期的两处失败，修正后完整回归通过。", "",
              f"副本 Harness 全量 **{fix['tests']} tests / {fix['assertions']:,} assertions**，零失败、零错误；lint 为零错误、零警告。正式批次完成并封存后，才将这两个文件应用到主仓库，核对全部 {fix['source_files']} 个文件与已验证副本一致，摘要为 `{fix['source_sha256']}`。结合未改变的 Core 43 tests / 198 assertions，当前版本合计 **{current_tests} tests / {current_assertions:,} assertions**。上面的正式批次仍对应其原始 143 tests / 1,171 assertions 基线。", "",
              "另用修正后的判断逻辑读取已保存的 33 份 CLI 子进程观测，只有 C1-3 的这一项从失败变为通过，其余 32 项不变。该复核没有调用模型或启动候选子进程，原始任务结果与正式归档保持不变。", "",
              f"见[修正补丁]({followup_prefix}/grader-diagnostic-fix.patch)、[修正前反例]({followup_prefix}/regression-before-fix.log)、[完整回归]({followup_prefix}/regression-harness.log)、[验证清单]({followup_prefix}/validation.json)、[主仓库一致性]({followup_prefix}/application-validation.json)、[保存观测的复核]({followup_prefix}/saved-observation-recheck.json)及[独立归档摘要]({followup_prefix}/artifacts.edn)。", ""]
lines += ["本次验收覆盖现有 Coding 工具、真实开发闭环及预定义检查器合同内的生成与复用。P4.4 通用 `pure-tool` 包仍待实现。当前环境没有可用的 `consult-expert` skill 或工具，本次未做外部专家复核。", ""]
failures = [{"case": run["case/id"], "repetition": run["repetition"], "outcome": run["outcome"],
             "failed_checks": [{"phase": phase["phase"], "checks": [check["check"] for check in phase.get("checks", []) if not check["passed?"]]}
                               for phase in run.get("phases", [])]} for run in runs if run["outcome"] != "passed"]
(control / "report-draft.md").write_text("\n".join(lines))
(control / "failures-for-review.json").write_text(json.dumps(failures, ensure_ascii=False, indent=2) + "\n")
print(json.dumps({"passes": passes, "strict_full_acceptance": strict, "failures_to_review": len(failures)}))
