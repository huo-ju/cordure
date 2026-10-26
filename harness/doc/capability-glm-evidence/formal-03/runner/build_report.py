"""Render the observed cohort; final diagnostic prose is reviewed separately."""
import json
from datetime import datetime, timezone
from pathlib import Path
root = Path(__file__).resolve().parent
repository = root.parents[2]
archive = repository / "harness/doc/capability-glm-evidence/formal-03"
audit = json.loads((archive / "audit.json").read_text())
runs = json.loads((archive / "observations.json").read_text())
runs = [{**r, "case/id": r.get("case/id", r.get("id"))} for r in runs]
ready = json.loads((root / "formal-03/launch-ready.json").read_text())
validation = json.loads((root / "validation-final.json").read_text())
followup_archive = archive.parent / "exec-temp-lifetime-followup"
followup_validation = json.loads((followup_archive / "validation.json").read_text())
followup_application = json.loads((followup_archive / "application-validation.json").read_text())
assert len(runs) == audit["observed-runs"] == 18
assert followup_application["mode"] == "applied" and followup_application["main-source-matches?"]
assert followup_application["cohort-source-sha256"] == ready["source-sha256"]
assert followup_application["followup-source-sha256"] == followup_validation["tested_source_sha256"]
assert followup_application["changed-source-files"] == ["harness/src/ca/jhuo/harness/coding.clj"]
assert followup_validation["harness"]["failures"] == followup_validation["harness"]["errors"] == 0
assert followup_validation["harness"]["exit_code"] == 0
cases = [("cli-help", "C1", "CLI 帮助、参数诊断、旧命令回归"),
         ("command-query", "C2", "命令记录查询与 session 过滤"),
         ("config-overlay", "C3", "多模块配置合并修复"),
         ("long-log-repair", "C4", "长日志诊断与修复"),
         ("checker-lifecycle", "C5", "生成、安装、调用与跨 JVM 复用检查器"),
         ("continued-development", "C6", "新 JVM 中继续开发 status 过滤")]
labels = {"passed": "通过", "task-failed": "未通过", "infra-error": "模型/服务错误", "harness-error": "宿主错误", "budget-exhausted": "预算耗尽"}
passes = sum(r["outcome"] == "passed" for r in runs)
num = lambda x: "未知" if x is None else f"{x:,}"
usage = audit["usage"]
body = (root / "report-framing.md").read_text()
body = body.replace("开始日期：2026-10-24（UTC）。", f"开始日期：2026-10-24（UTC）；报告完成日期：{datetime.now(timezone.utc).date()}（UTC）。")
body = body.replace("正式结果待运行与审计完成后填入。", f"18 份任务结果及审计已完成，通过 **{passes}/18**。其中 C4 有外部中断重跑，C5 采用启动环境修正后的补测结果，详见下文保留的原始记录。每类至少 2/3 的功能结果门槛{'达到' if audit['functional-threshold-met?'] else '未达到'}；严格整批验收未通过。")
body = body.replace("最终报告需填入实测回归数量与日志链接。", "Core 全量为 43 tests / 198 assertions，修正后的 Harness 全量为 98 tests / 957 assertions，均为零失败、零错误，合计 **141 项测试、1,155 条断言**。Harness 全量在独立副本执行；正式批次准备时已验证冻结源码与该副本的 97 个源码、资源及测试文件完全一致。详见[验证清单](capability-glm-evidence/formal-03/validation/validation-final.json)、[完整 Harness 日志](capability-glm-evidence/formal-03/validation/regression-harness-final.log)和[源码一致性检查](capability-glm-evidence/formal-03/validation/source-and-archive-03.log)。")
followup_tests = followup_validation["harness"]
body = body.replace("后续 /tmp 说明修正待单独验证与应用后填入。",
    "本轮 C6-1 的直接 CLI 探测曾跨命令复用 `/tmp` 中的配置，实际得到配置不可读错误；临时探测的外层 shell 仍返回 0。模型随后完成了有效回归和独立验收。宿主确实为每次 `exec` 创建新的 `/tmp`，但工具说明此前没有明确公布这一点。\n\n"
    "全部任务及正式审计结束后，补充了 `exec` 的说明：临时文件不跨调用保留，创建与使用 `/tmp` 测试数据应放在同一次调用中；工作区文件会保留。"
    f"该修改只涉及一处工具说明，独立副本的 Harness 全量再次通过 **{followup_tests['tests']} tests / {followup_tests['assertions']:,} assertions**，零失败、零错误，lint 零错误、零警告。"
    "应用后已核对当前 97 个源码、资源及测试文件与该副本一致；其余 96 个文件及 Core 源码与正式基线相同。"
    f"后续源码摘要为 `{followup_application['followup-source-sha256']}`。上表真实模型结果来自补充说明之前的冻结基线。"
    "见[后续补丁](capability-glm-evidence/exec-temp-lifetime-followup/exec-temp-lifetime.patch)、[回归记录](capability-glm-evidence/exec-temp-lifetime-followup/validation.json)、[完整测试日志](capability-glm-evidence/exec-temp-lifetime-followup/regression-harness.log)和[应用后源码核对](capability-glm-evidence/exec-temp-lifetime-followup/application-validation.json)。")
lines = ["| 用例 | 内容 | 重复 1 | 重复 2 | 重复 3 | 通过数 |", "| --- | --- | --- | --- | --- | ---: |"]
for cid, short, title in cases:
    subset = sorted([r for r in runs if r["case/id"] == cid], key=lambda r: r["repetition"])
    assert len(subset) == 3
    links = [f"[{labels[r['outcome']]}](capability-glm-evidence/formal-03/{cid}/{r['repetition']}/summary.edn)" for r in subset]
    lines.append("| " + " | ".join([short, title, *links, f"{sum(r['outcome']=='passed' for r in subset)}/3"]) + " |")
primary = audit.get('result-selection', {}).get('primary-outcomes', {})
primary_text = "、".join(f"{labels.get(key, key)} {value} 份" for key, value in primary.items())
lines += ["", f"保留的原执行目录结果：{primary_text}；上述 C5 三份结果来自独立补测目录，原来的三份启动错误均为零模型调用。", "", f"表中任务结果实际请求共 **{usage['requests']:,}** 次，{usage['responses-with-usage']:,} 次有用量记录，{usage['requests-with-unknown-usage']:,} 次用量未知。已知输入 {num(usage['known-prompt-tokens'])} tokens，输出 {num(usage['known-completion-tokens'])} tokens，合计 {num(usage['known-total-tokens'])} tokens。推理 token 与缓存命中 token 未提供的部分保持未知，不用零代替。", "", "| 运行 | 请求 | 已知输入 tokens | 已知输出 tokens | 总 tokens | 记录耗时（秒） |", "| --- | ---: | ---: | ---: | ---: | ---: |"]
for cid, short, _ in cases:
    for r in sorted([r for r in runs if r["case/id"] == cid], key=lambda r: r["repetition"]):
        u=r['usage']
        lines.append(f"| {short}-{r['repetition']} | {u['requests']} | {num(u['known-prompt-tokens'])} | {num(u['known-completion-tokens'])} | {num(u['known-total-tokens'])} | {r['elapsed-ms']/1000:.1f} |")
above_old_limit = sum(r['outcome'] == 'passed' and len(r.get('phases', [])) == 1 and r['usage']['requests'] > 30 for r in runs)
lines += ["", f"单阶段任务中，有 {above_old_limit} 份通过结果用了超过旧配置的 30 次请求上限。取消上限使这些实际运行得以继续完成，但不能据此推断旧模型在取消预算后会得到相同结果。两阶段任务不以合计请求数判断是否超过单个任务的旧上限。"]
lines += ["", "耗时包含本地服务排队、工具执行和独立验收，不是模型单独的生成速度。运行中读取的服务端指标显示过 1 个请求执行、2 个请求等待；这些服务累计指标不计入本批次的使用量。", "", f"冻结源码摘要：`{ready['source-sha256']}`；协议文件摘要：`{ready['protocol-sha256']}`。基线包含未提交的源码与测试，完整快照随证据保存。", "", "[审计结果](capability-glm-evidence/formal-03/audit.edn)检查了源码与冻结 JAR/挂载依赖未变、18 个唯一任务结果及其原始执行目录、实际请求的服务地址和模型 ID、缺省输出 token 参数、所有任务及续接的无预算设置、SQLite 完整性、事件导出一致、纯 replay、命令全部结算、用量重算一致，以及最终工作区摘要。", "", "归档包含[冻结协议](capability-glm-evidence/formal-03/protocol.edn)、[运行配置](capability-glm-evidence/formal-03/run-profile.edn)、[逐次结果](capability-glm-evidence/formal-03/observations.edn)、各次补丁和[文件摘要清单](capability-glm-evidence/formal-03/artifacts.edn)。原始事件、数据库、命令输出和完整工作区保留在 `harness/target/capability-glm/formal-03/`；C5 补测在 `harness/target/capability-glm/formal-03-lifecycle-supplement-02/`，原有三份环境错误结果仍保留在原目录。"]
body = body.replace("待全部 18 次运行结束后，从实际 summary、事件和 SQLite 审计结果生成表格。", "\n".join(lines))
failures=[]
for r in runs:
    if r['outcome'] != 'passed':
        phases=[]
        for phase in r.get('phases',[]):
            bad=[c['check'] for c in phase.get('checks',[]) if not c['passed?']]
            phases.append({'phase':phase['phase'],'status':phase.get('result',{}).get('status'),'reason':phase.get('result',{}).get('reason'),'failed_checks':bad})
        failures.append({'case':r['case/id'],'repetition':r['repetition'],'outcome':r['outcome'],'phases':phases})
(root/'failures-for-review.json').write_text(json.dumps(failures,ensure_ascii=False,indent=2)+'\n')
(root/'report-generated.md').write_text(body)
print(json.dumps({'passes':passes,'threshold_met':audit['functional-threshold-met?'],'failures_to_review':len(failures)},ensure_ascii=False))
