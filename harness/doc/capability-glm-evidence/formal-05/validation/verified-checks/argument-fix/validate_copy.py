"""Validate the literal-argv fix without altering the active formal source."""
import concurrent.futures
from datetime import datetime, timezone
import difflib
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import time

base = Path(__file__).resolve().parent
workspace = base / "workspace"
harness = workspace / "harness"
repository = base.parents[3]
previous = base.parent / "grader-diagnostic-followup"
environment = dict(os.environ, PATH="/usr/local/bin:/usr/bin:/bin",
                   JAVA_HOME="/usr/lib/jvm/java-27-openjdk",
                   JAVA_CMD="/usr/lib/jvm/java-27-openjdk/bin/java")
initial = json.loads((base / "initial-source-identity.json").read_text())["identity"]
formal = json.loads((previous / "initial-source-identity.json").read_text())
changed = ["harness/src/ca/jhuo/harness/containment.clj",
           "harness/integration/ca/jhuo/harness/coding_tools_integration_test.clj"]


def save(name, value):
    with (base / name).open("x") as output:
        json.dump(value, output, indent=2)
        output.write("\n")


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def identity(name):
    data = subprocess.check_output(["/usr/local/bin/clojure", "-M:test:integration",
                                    str(base / "source_identity.clj")],
                                   cwd=harness, env=environment, text=True)
    result = json.loads(data)
    assert result["source-files"] == 99
    save(name, result)
    return result


def verify_sources():
    differences = [entry["path"] for entry in initial["files"]
                   if digest(workspace / entry["path"]) != entry["sha256"]]
    assert set(differences) == set(changed), differences
    assert all(digest(repository / entry["path"]) == entry["sha256"] for entry in formal["files"])
    assert not (repository / "harness/integration/ca/jhuo/harness/capability_grader_integration_test.clj").exists()


def stage(name, argv):
    print(json.dumps({"event": "start", "stage": name}), flush=True)
    started = time.monotonic()
    with (base / (name + ".log")).open("x") as output:
        result = subprocess.run(argv, cwd=harness, env=environment,
                                stdout=output, stderr=subprocess.STDOUT)
    record = {"stage": name, "exit": result.returncode, "argv": argv,
              "elapsed_seconds": round(time.monotonic() - started, 3)}
    save(name + "-result.json", record)
    print(json.dumps(record), flush=True)
    assert result.returncode == 0, record


def main():
    verify_sources()
    assert json.loads((base / "red-regression.json").read_text())["counts"] == [1, 9, 2, 0]
    assert json.loads((base / "green-regression.json").read_text())["counts"] == [1, 9, 0, 0]
    before = identity("source-before-validation.json")
    patch = ""
    for relative in changed:
        patch += "".join(difflib.unified_diff(
            (previous / "workspace" / relative).read_text().splitlines(True),
            (workspace / relative).read_text().splitlines(True),
            fromfile="a/" + relative, tofile="b/" + relative))
    (base / "argument-expansion-fix.patch").write_text(patch)
    stage("lint-harness", ["/usr/local/bin/clj-kondo", "--lint", "src", "test", "dev/ca", "integration", "resources"])
    assert "errors: 0, warnings: 0" in (base / "lint-harness.log").read_text()
    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as executor:
        futures = [executor.submit(stage, "regression-harness",
                                   ["/usr/local/bin/clojure", "-M:test:integration", "-m", "cognitect.test-runner",
                                    "-d", "test", "-d", "integration"]),
                   executor.submit(stage, "preflight",
                                   ["/usr/local/bin/clojure", "-M:test:integration", "-m",
                                    "ca.jhuo.harness.capability-cohort", "preflight", str(base / "preflight"), str(workspace)])]
        for future in futures:
            future.result()
    counts = list(map(int, re.findall(
        r"Ran (\d+) tests containing (\d+) assertions\.\s*(\d+) failures, (\d+) errors\.",
        (base / "regression-harness.log").read_text())[-1]))
    assert counts == [102, 997, 0, 0], counts
    after = identity("source-after-validation.json")
    assert before == after
    verify_sources()
    result = {"at": datetime.now(timezone.utc).isoformat(), "source_files": 99,
              "source_sha256": after["source-sha256"], "tests": counts[0], "assertions": counts[1],
              "failures": 0, "errors": 0, "exit": 0, "preflight_exit": 0,
              "changed_files_from_validated_grader_copy": changed,
              "main_source_unchanged": True, "live_model_calls": 0, "applied_to_main": False}
    save("validation.json", result)
    print(json.dumps(result), flush=True)


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        save("validation-error.json", {"type": type(error).__name__, "message": str(error)})
        raise
