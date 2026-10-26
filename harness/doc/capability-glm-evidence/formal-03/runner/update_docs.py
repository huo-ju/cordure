"""Update user-facing evaluation references only after the final report exists."""
import json
from pathlib import Path

stage = Path(__file__).resolve().parent
repository = stage.parents[2]
archive = repository / "harness/doc/capability-glm-evidence/formal-03"
audit = json.loads((archive / "audit.json").read_text())
assert audit["observed-runs"] == 18
assert audit["strict-full-acceptance?"] is False
assert (repository / "harness/doc/coding-agent-capability-glm-results.zh.md").exists()
passes = audit["outcomes"].get("passed", 0)
threshold_zh = "达到" if audit["functional-threshold-met?"] else "未达到"
threshold_en = "met" if audit["functional-threshold-met?"] else "not met"


def change(relative, replacements):
    path = repository / relative
    text = path.read_text()
    for old, new in replacements:
        assert text.count(old) == 1, (relative, old)
        text = text.replace(old, new)
    path.write_text(text)


change("README.md", [(
    "See the [Harness setup and evaluation commands](harness/README.md) for configuration\n"
    "and the command isolation limits that still apply.\n",
    "See the [Harness setup and evaluation commands](harness/README.md) for configuration\n"
    "and the command isolation limits that still apply. The\n"
    "[GLM evaluation](harness/doc/coding-agent-capability-glm-results.zh.md) completed\n"
    f"18 task results, with {passes}/18 passing; the per-case functional threshold is {threshold_en}.\n"
    "C4 includes restarts after an external interruption, and C5 uses supplementary runs\n"
    "after a launcher environment correction. The original errors are retained, so strict\n"
    "full-cohort acceptance remains unmet. The revised baseline passed 141 tests with\n"
    "1,155 assertions; the subsequent clarification of per-command `/tmp` lifetime also\n"
    "passed the full Harness suite.\n"
)])

change("harness/README.md", [(
    "实现边界见 [P4 实施记录](doc/p4-implementation-status.zh.md)。真实模型 Coding 已完成一轮完整评估，\n"
    "整体通过门槛尚未达到；通用纯工具包仍是后续阶段。",
    "实现边界见 [P4 实施记录](doc/p4-implementation-status.zh.md)。真实模型 Coding 已完成 DeepSeek\n"
    f"和本地 GLM 两组评估；GLM 恢复后完成结果{threshold_zh}功能门槛，但严格整批验收尚未通过。\n"
    "通用纯工具包仍是后续阶段。"
), (
    "[完整能力测试报告](doc/coding-agent-capability-full-results.zh.md)。\n",
    "[完整能力测试报告](doc/coding-agent-capability-full-results.zh.md)。\n\n"
    f"本地 GLM 无预算运行完成 18 份任务结果，通过 {passes}/18，六类各至少 2/3 的功能门槛{threshold_zh}。\n"
    "其中 C4 有外部中断重跑，C5 采用修正启动环境后的补测；原始错误保留，严格整批验收未通过。\n"
    "修正后的冻结基线合计通过 141 个测试、1,155 条断言；随后补充 `/tmp` 生命周期说明，\n"
    "Harness 全量再次通过 98 个测试、957 条断言。见[GLM 结果与审计](doc/coding-agent-capability-glm-results.zh.md)。\n"
), (
    "不继承模型密钥，不挂载 store。需提前准备依赖；Clojure CLI 等工具需要缓存时，按\n",
    "不继承模型密钥，不挂载 store。每次 `exec` 使用新的 `/tmp`，临时文件不跨调用保留；\n"
    "创建与使用 `/tmp` 测试数据应放在同一次调用中，工作区文件会保留。\n"
    "需提前准备依赖；Clojure CLI 等工具需要缓存时，按\n"
), (
    "已有 cohort 不能重复启动，也不能在源码变化后继续使用。旧[试运行结果](doc/coding-agent-capability-pilot-results.zh.md)\n"
    "和新的[18 次完整结果](doc/coding-agent-capability-full-results.zh.md)分别保留。",
    "已有 cohort 不能重复启动，也不能在源码变化后继续使用。[试运行结果](doc/coding-agent-capability-pilot-results.zh.md)、\n"
    "[DeepSeek 18 次结果](doc/coding-agent-capability-full-results.zh.md)和\n"
    "[GLM 无预算结果](doc/coding-agent-capability-glm-results.zh.md)分别保留。"
)])

change("harness/doc/p4-implementation-status.zh.md", [(
    "所以 P4.3 的每类至少 2/3 门槛仍未满足。原始结果和事后修正分别归档，未重跑模型替换失败。\n",
    "所以该轮 P4.3 的每类至少 2/3 门槛未满足。原始结果和事后修正分别归档，未重跑模型替换失败。\n\n"
    "随后接入用户指定的本地 `GLM-5.3-Flash-EXL3`，取消请求、候选、任务、模型响应与运行器总时长预算，\n"
    "不发送输出 token 上限；修正 HTTP/1.1 兼容性、工具参数反馈、文件搜索及缺失用量统计，\n"
    "并加强保留 API 合同和修改后回归的开发指令。修正后的冻结基线通过 Core 43 tests / 198 assertions\n"
    "和 Harness 98 tests / 957 assertions，合计 141 tests / 1,155 assertions；lint 零错误、零警告。\n\n"
    f"[GLM 评估](coding-agent-capability-glm-results.zh.md)的 18 份完成结果通过 {passes}/18，\n"
    f"每类至少 2/3 的功能门槛{threshold_zh}。C4 有外部中断重跑，C5 采用修正启动环境后的补测；\n"
    "原始记录和错误仍保留，因此严格整批验收未通过。评估结束后，另行补充每次 `exec` 的 `/tmp`\n"
    "不跨调用保留的工具说明；完整 Harness 回归再次通过 98 tests / 957 assertions，\n"
    "应用后的源码与测试副本一致。这项后续说明修正不计入上述真实模型结果的冻结基线。\n"
)])

change("harness/doc/coding-agent-capability-test-plan.zh.md", [(
    "状态：六案三次的正式运行及审计已完成，整体通过门槛未达到；原评分 8/18，证据复核 9/18。\n\n"
    "正式结果见[完整测试报告](coding-agent-capability-full-results.zh.md)；原有[试运行记录](coding-agent-capability-pilot-results.zh.md)单独保留。",
    "状态：DeepSeek 六案三次已完成，原评分 8/18，证据复核 9/18，未达到功能门槛。\n"
    f"本地 GLM 无预算评估的 18 份完成结果通过 {passes}/18，{threshold_zh}每类至少 2/3 的功能门槛；\n"
    "因包含外部中断重跑和启动环境修正后的补测，严格整批验收未通过。\n\n"
    "结果分别见[DeepSeek 完整测试报告](coding-agent-capability-full-results.zh.md)和\n"
    "[GLM 结果与审计](coding-agent-capability-glm-results.zh.md)；原有[试运行记录](coding-agent-capability-pilot-results.zh.md)单独保留。"
), (
    "本轮正式冻结基线的 Core 与 Harness 去重覆盖合计为 130 tests / 1,071 assertions。",
    "首轮 DeepSeek 正式冻结基线的 Core 与 Harness 去重覆盖合计为 130 tests / 1,071 assertions；后续 GLM 修正基线为 141 tests / 1,155 assertions。"
), (
    "单模型请求上限 120 秒，项目命令默认 120 秒，并受剩余任务时限约束。",
    "首轮 DeepSeek 的单模型请求上限为 120 秒，项目命令默认 120 秒，并受剩余任务时限约束。"
)])
print(json.dumps({"updated_documents": 4, "passes": passes, "functional_threshold_met": audit["functional-threshold-met?"]}))
