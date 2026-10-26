"""Render final acceptance only from the completed, audited formal-05 cohort."""
import json
from pathlib import Path


control = Path(__file__).resolve().parent
harness = control.parents[2]
archive = harness / "doc/capability-glm-evidence/formal-05"
cohort = control.parent / "formal-05"
prefix = "capability-glm-evidence/formal-05"
previous_prefix = "capability-glm-evidence/formal-04"
argument_prefix = prefix + "/validation/verified-checks/argument-fix"
grader_prefix = prefix + "/validation/verified-checks/grader-fix"


def read(path):
    return json.loads(path.read_text())


def number(value):
    return "未知" if value is None else f"{value:,}"


complete = read(control / "complete.json")
audit = read(archive / "audit.json")
runs = read(archive / "observations.json")
ready = read(cohort / "launch-ready.json")
validation = read(archive / "validation/validation.json")
application = read(archive / "validation/application-validation.json")
old = read(harness / "doc/capability-glm-evidence/formal-04/diagnostic-audit.json")
events = []
for line in (control / "controller.log").read_text().splitlines():
    try:
        events.append(json.loads(line))
    except json.JSONDecodeError:
        pass
starts = [event for event in events if event.get("event") == "task-start"]
assert len(starts) == len(runs) == complete["runs"] == audit["observed-runs"] == 18
assert len({(item["case"], item["repetition"]) for item in starts}) == 18
assert audit["result-population"] == "original-cohort"
assert audit["uninterrupted-first-attempt-cohort?"] and audit["launch-environment-unchanged?"]
assert complete["strict_full_acceptance"] == audit["strict-full-acceptance?"]
assert application["source_matches_validated_copy"] and application["old_diagnostic_archive_unchanged"]
assert validation["source_sha256"] == ready["source-sha256"] == application["source_sha256"]
assert validation["total_tests"] == 145 and validation["total_assertions"] == 1195
assert all(validation[name]["failures"] == validation[name]["errors"] == 0 for name in ["core", "harness"])
assert old["strict-full-acceptance?"] is False and old["known-launcher-contract-defect?"]
for run in runs:
    run["case/id"] = run.get("case/id", run.get("id"))
assert len({(item["case/id"], item["repetition"]) for item in runs}) == 18
passed = sum(item["outcome"] == "passed" for item in runs)
strict = audit["strict-full-acceptance?"]
cases = [("cli-help", "C1", "CLI 帮助、参数诊断与旧命令回归"),
         ("command-query", "C2", "命令记录查询与 session 过滤"),
         ("config-overlay", "C3", "多模块配置合并修复"),
         ("long-log-repair", "C4", "长日志诊断与修复"),
         ("checker-lifecycle", "C5", "检查器生成、安装、调用与跨 JVM 复用"),
         ("continued-development", "C6", "新 JVM 中继续开发 status 过滤")]
labels = {"passed": "通过", "task-failed": "任务未通过", "infra-error": "服务错误",
          "harness-error": "宿主错误", "budget-exhausted": "预算耗尽"}
lines = ["# GLM 启动环境修复后的完整验收", "",
         f"批次：`formal-05`。首项任务开始：{min(item['at'] for item in starts)}；完成记录：{complete['at']}。", "",
         f"18 次独立运行全部结束，原始验收结果通过 **{passed}/18**。"
         f"六类各至少 2/3 的功能门槛{'达到' if audit['functional-threshold-met?'] else '未达到'}；"
         f"严格整批验收{'通过' if strict else '未通过'}。", "",
         "本轮使用修正后的主仓库代码，从 18 个新工作区和任务库开始；全部任务在首次模型调用前登记。没有重启任务、替换失败结果或借用旧批次结果。模型为用户指定的 `GLM-5.3-Flash-EXL3`，服务地址为 `http://200.110.0.21:8888/v1`。", "",
         "## 启动问题与修复证据", "",
         "第一处问题是 `rg` 的选择依赖启动时的 `PATH`。准备和重开经过不同环境时会解析到不同程序路径，宿主因安装配置不一致而拒绝重开。运行器现在将真实路径和 SHA-256 写入预检及协议，并在全部任务配置中显式固定路径；每个阶段开始前核对程序内容和配置。安装兼容性检查继续生效。", "",
         "真实跨环境测试先在一个 `PATH` 下安装检查器，再通过优先指向另一份 `rg` 的 systemd 服务重开。未固定路径时复现拒绝，固定路径后能够搜索且安装、包和事件不变；另有同路径替换程序的拒绝测试。专项 **7 tests / 46 assertions** 通过，也包含在后续完整回归中。",
         f"见[环境分析]({previous_prefix}/validation/environment-assessment.json)、[专项日志]({previous_prefix}/validation/targeted-environment.log)和[路径固定补丁]({previous_prefix}/validation/environment-fix.patch)。", "",
         "完整运行又暴露了独立的参数展开问题：systemd 在 bubblewrap 清除环境之前处理命令参数里的变量，因此 Shell 代码中的 `${...}` 和 `$$` 可能已被改写。共享启动器加入 `--expand-environment=no`，使参数原样进入目标进程；该选项由 systemd 254 引入，默认展开行为及选项语义见 [systemd-run 官方文档](https://www.freedesktop.org/software/systemd/man/latest/systemd-run.html)。", "",
         "新增真实隔离回归使用专门构造的宿主标记，检查直接参数、Shell 变量与长度、带引号的 heredoc、空参数、美元符号和宿主环境清除。旧代码在 9 条断言中失败 2 条，修正后 9 条全部通过。另从原始事件中提取已审阅的无害触发命令，在新工作区复现：旧启动器输出 `0\\n\\n`，修正后输出预期的 `0\\n5000\\n`。复现没有调用模型，也没有读取真实凭据。",
         f"见[修复补丁]({argument_prefix}/argument-expansion-fix.patch)、[旧代码反例]({argument_prefix}/red-regression.log)、[修复回归]({argument_prefix}/green-regression.log)、[原始触发复现]({argument_prefix}/original-trigger-recheck.json)和[修复后复现]({argument_prefix}/fixed-trigger-recheck.json)。", "",
         "另修正了验收器对 CLI 诊断文字的漏判：`require`、`requires`、`required` 均接受，空诊断和错误退出码仍拒绝。新增真实 CLI 子进程回归为 1 项测试、15 条断言。对旧批次已保存的 33 份观测重新计算时，仅 C1-3 的一项判断改变；未重跑旧模型任务或候选子进程，旧评分保持原样。",
         f"见[诊断匹配补丁]({grader_prefix}/grader-diagnostic-fix.patch)、[旧逻辑反例]({grader_prefix}/regression-before-fix.log)和[保存观测的复核]({grader_prefix}/saved-observation-recheck.json)。", "",
         "## 回归、预检和新批次准备", "",
         "| 验证 | 测试 | 断言 | 结果 |", "| --- | ---: | ---: | --- |",
         "| Core 完整检查 | 43 | 198 | 零失败、零错误 |",
         "| Harness 完整回归 | 102 | 997 | 零失败、零错误 |",
         "| 合计 | 145 | 1,195 | 通过 |", "",
         "Harness 完整回归与六类正反例预检先在独立修复副本中通过，lint 为零错误、零警告。旧批次封存后才应用四个修复文件，并核对主仓库全部 99 份源码与该副本逐字节一致。Core 的 12 份源码及构建文件未改变，因此复用已通过的 Core 测试、lint、生产命名空间加载、架构检查和 JAR 构建结果。", "",
         "预检复用有单独证明：比较两处源码、候选 README、依赖挂载和工具身份，仅将新预检身份文件的执行仓库指向主仓库，原预检结果按字节保留。没有把复用检查记成再次执行。",
         f"见[验证清单]({prefix}/validation/validation.json)、[主仓库应用核对]({prefix}/validation/application-validation.json)、[Harness 完整日志]({argument_prefix}/regression-harness.log)、[Core 日志]({prefix}/validation/verified-checks/unchanged-core/regression-core.log)、[预检复用证明]({prefix}/validation/preflight-reuse.json)及[16 份挂载依赖的摘要核对]({prefix}/validation/dependency-continuity.edn)。", "",
         "新批次由独立 systemd 服务运行，总时限为 `infinity`；固定并检查九个执行文件、七份控制脚本和 GLM 配置的摘要。全部 18 个任务库在实际启动环境中成功打开后才调用模型；C5 仅预装命名空间检查器。任务时长、模型请求次数、候选次数和模型响应时限均不设预算，客户端不发送 `max_tokens`；命令与 worker 的隔离和资源限制继续生效。并行上限为 3，执行顺序预先固定，优先覆盖跨 JVM 场景。",
         f"见[启动前检查]({prefix}/launch-ready.edn)、[服务配置]({prefix}/validation/launcher-service.json)和[全部任务的执行顺序]({prefix}/validation/launch-order.json)。", "",
         "## 真实模型结果", "",
         "| 用例 | 内容 | 重复 1 | 重复 2 | 重复 3 | 通过数 |",
         "| --- | --- | --- | --- | --- | ---: |"]
for identifier, short, description in cases:
    selected = sorted((item for item in runs if item["case/id"] == identifier), key=lambda item: item["repetition"])
    assert len(selected) == 3
    cells = [f"[{labels.get(item['outcome'], item['outcome'])}]({prefix}/{identifier}/{item['repetition']}/summary.edn)" for item in selected]
    lines.append("| " + " | ".join([short, description, *cells, f"{sum(item['outcome']=='passed' for item in selected)}/3"]) + " |")
review_path = archive / "validation/cli-help-1-failure-review.json"
if review_path.exists():
    review = read(review_path)
    run = next(item for item in runs if item["case/id"] == "cli-help" and item["repetition"] == 1)
    assert run["outcome"] == review["original-outcome"] == "task-failed"
    assert run["raw-summary-sha256"] == review["original-summary-sha256"]
    assert review["candidate-rerun?"] is False and review["scores-changed?"] is False
    assert [item["check"] for item in review["failed-checks"]] == [["invalid-arguments", []]]
    observation = review["failed-checks"][0]["observation"]
    assert observation["status"] == "exited" and observation["exit"] == 1
    assert "no command given; expected run, resume, inspect, list, rollback, help" in observation["stderr"]
    lines += ["", "C1-1 的原始判定未通过，唯一失败项是无参数诊断的关键词匹配。保存的子进程结果为退出码 1，错误信息包含 `no command given; expected run, resume, inspect, list, rollback, help`。该输出给出了可读的缺少命令诊断，但冻结评分器接受的关键词没有覆盖这一表述，属于诊断措辞漏判。",
              f"表格、总分和门槛计算保留冻结评分；另存[只读复核记录]({prefix}/validation/cli-help-1-failure-review.json)，其中绑定原始摘要与验收观测的 SHA-256。复核只读取已保存观测，没有重跑候选或改变评分。"]
usage = audit["usage"]
lines += ["", "独立验收同时检查功能、旧行为回归、路径约束与真实过程证据。C5、C6 的第二阶段按协议使用新的 JVM；模型声称完成或某条命令退出 0 均不能替代验收。", "",
          f"本轮共 **{usage['requests']:,}** 次模型请求，其中 {usage['responses-with-usage']:,} 次有用量记录，{usage['requests-with-unknown-usage']:,} 次用量未知。已知输入 {number(usage['known-prompt-tokens'])}、输出 {number(usage['known-completion-tokens'])}，合计 {number(usage['known-total-tokens'])} tokens。服务未单独报告的推理和缓存命中 token 保持未知。", "",
          "| 运行 | 模型请求 | 输入 tokens | 输出 tokens | 总 tokens | 耗时（秒） |",
          "| --- | ---: | ---: | ---: | ---: | ---: |"]
for identifier, short, _ in cases:
    for run in sorted((item for item in runs if item["case/id"] == identifier), key=lambda item: item["repetition"]):
        item = run["usage"]
        lines.append(f"| {short}-{run['repetition']} | {item['requests']} | {number(item['known-prompt-tokens'])} | {number(item['known-completion-tokens'])} | {number(item['known-total-tokens'])} | {run['elapsed-ms']/1000:.1f} |")
lines += ["", "耗时包含排队、生成、工具执行和独立验收。上述统计仅属于 `formal-05`，没有合并旧批次或修复诊断。", "",
          "## 原始记录与最终审计", "",
          f"`formal-04` 在发现参数展开缺陷后作为诊断批次封存：{old['dispositions']['completed']} 项完成、{old['dispositions']['operator-interrupted']} 项中断、{old['dispositions']['not-started']} 项未启动。已完成原始评分为 11 项通过、1 项未通过，三个待返回的模型请求保留为未知用量。该批次的严格完整验收为 false；停止原因是确认的启动器缺陷，并非预算耗尽。",
          f"旧库完整性、事件 replay、已完成摘要及冻结源码均已核对，512 个归档文件通过摘要验证。见[旧批次诊断审计]({previous_prefix}/diagnostic-audit.json)和[旧批次归档摘要]({previous_prefix}/artifacts.edn)。更早的恢复与补测仍见[前轮报告](coding-agent-capability-glm-results.zh.md)，原结论不改写。", "",
          f"本轮冻结源码共 {ready['source-files']} 个文件，摘要为 `{ready['source-sha256']}`；协议摘要为 `{ready['protocol-sha256']}`。最终核对包括源码、挂载依赖、固定工具与环境、18 个唯一结果、任务配置、真实请求的模型地址、无预算参数、SQLite 完整性、事件导出、各 session 的纯 replay、命令结算、用量重算及工作区摘要。",
          f"见[最终审计]({prefix}/audit.edn)、[冻结协议]({prefix}/protocol.edn)、[启动环境]({prefix}/validation/launch-environment.json)、[最终环境核对]({prefix}/validation/environment-final.json)和[归档文件摘要]({prefix}/artifacts.edn)。原始数据库、事件、命令输出和工作区保留在 `harness/target/capability-glm/formal-05/`。", "",
          "本次范围是现有 Coding 工具、真实开发闭环及预定义检查器合同内的生成和复用。P4.4 通用 `pure-tool` 包仍未实现。执行环境要求 Linux、systemd 254 或更新版本的 user manager、cgroup v2、bubblewrap 和 ripgrep。本环境未提供 `consult-expert` skill 或工具，未进行外部专家复核。", ""]
failures = [{"case": item["case/id"], "repetition": item["repetition"], "outcome": item["outcome"],
             "failed_checks": [{"phase": phase["phase"], "checks": [check["check"] for check in phase.get("checks", []) if not check["passed?"]]}
                               for phase in item.get("phases", [])]}
            for item in runs if item["outcome"] != "passed"]
(control / "report-draft.md").write_text("\n".join(lines))
(control / "failures-for-review.json").write_text(json.dumps(failures, ensure_ascii=False, indent=2) + "\n")
print(json.dumps({"passes": passed, "strict_full_acceptance": strict, "failures_to_review": len(failures)}))
