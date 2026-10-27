import datetime
import json
from pathlib import Path
import time
import urllib.request

root = Path("target/session-effects-provider-probe-03")
root.mkdir()
def write(name, value):
    (root / name).write_text(json.dumps(value, indent=2, ensure_ascii=False) + "\n")

def example(number, labels):
    source, target = f"input-{number}.txt", f"output-{number}.txt"
    content = "".join(label + "\n" for label in labels)
    return {
        "input": {"source": source, "target": target},
        "effects": [
            {"arguments": {"path": source}, "result": {"path": source, "version": "v1", "lines": [{"number": i + 1, "text": x} for i, x in enumerate(labels)], "truncated": False}, "tool": "read"},
            {"arguments": {"path": target}, "result": {"path": target, "version": "absent", "lines": [], "truncated": False}, "tool": "read"},
            {"arguments": {"path": target, "content": content, "expected_version": "absent"}, "result": {"path": target, "status": "applied", "version": "v2"}, "tool": "write"},
            {"arguments": {"argv": ["/usr/bin/wc", "-l", target]}, "result": {"status": "exited", "exit_code": 0, "output_complete": True, "stdout": {"text": f"{len(labels)} {target}\n", "truncated": False}}, "tool": "exec"},
        ],
        "output": {"labels": labels, "count": len(labels), "target": target, "verified_lines": len(labels)},
    }

expected = {"action": "save_package", "manifest": {
    "format": 1, "plugin-id": "transport/probe", "tool-name": "transport_probe", "kind": "effect-tool",
    "entry": "plugin/step", "description": "Synthetic transport data only; never executed.",
    "input-schema": {"type": "object"}, "output-schema": {"type": "object"},
    "effects": ["read", "write", "exec"], "examples": [example(1, ["alpha", "beta"]), example(2, [])],
}, "source": "(ns transport-probe)"}
request = json.loads(Path("target/session-effects-provider-probe-02/request.json").read_text())
request["messages"][1]["content"] = json.dumps(expected, ensure_ascii=False)
write("expected.json", expected)
write("request.json", request)
(root / "started-at.txt").write_text(datetime.datetime.now(datetime.timezone.utc).isoformat() + "\n")
start = time.monotonic()
req = urllib.request.Request("http://200.110.0.21:8888/v1/chat/completions",
                             data=json.dumps(request).encode(), headers={"Content-Type": "application/json"}, method="POST")
calls, usage, finish_reasons = {}, None, []
with urllib.request.urlopen(req) as response, (root / "response.sse").open("wb") as raw:
    write("response-headers.json", {"status": response.status, "headers": dict(response.headers)})
    for line in response:
        raw.write(line)
        raw.flush()
        text = line.decode("utf-8").strip()
        if not text.startswith("data:"):
            continue
        data = text[5:].strip()
        if data == "[DONE]":
            break
        event = json.loads(data)
        if event.get("usage") is not None:
            usage = event["usage"]
        for choice in event.get("choices", []):
            if choice.get("finish_reason") is not None:
                finish_reasons.append(choice["finish_reason"])
            for call in choice.get("delta", {}).get("tool_calls", []):
                entry = calls.setdefault(str(call.get("index", 0)), {"name": "", "arguments_text": ""})
                function = call.get("function", {})
                entry["name"] += function.get("name", "")
                entry["arguments_text"] += function.get("arguments", "")
for call in calls.values():
    try:
        call["arguments"] = json.loads(call["arguments_text"])
    except json.JSONDecodeError:
        call["arguments"] = None
matches = len(calls) == 1 and calls.get("0", {}).get("name") == "plugin_manager" and calls["0"]["arguments"] == expected
result = {"calls": calls, "matches_expected": matches, "usage": usage,
          "finish_reasons": finish_reasons, "elapsed_seconds": time.monotonic() - start,
          "finished_at": datetime.datetime.now(datetime.timezone.utc).isoformat()}
write("result.json", result)
write("status.json", {"kind": "independent-provider-transport-probe", "function-executed": False,
                       "application-store-modified": False, "examples": 2, "effects-per-example": 4,
                       "matches_expected": matches})
print(json.dumps({"matches_expected": matches, "usage": usage, "elapsed_seconds": result["elapsed_seconds"]}))
