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
environment = dict(os.environ, PATH="/usr/local/bin:/usr/bin:/bin",
                   JAVA_HOME="/usr/lib/jvm/java-27-openjdk",
                   JAVA_CMD="/usr/lib/jvm/java-27-openjdk/bin/java")
changed = "harness/dev/ca/jhuo/harness/capability_grader.clj"
added = "harness/integration/ca/jhuo/harness/capability_grader_integration_test.clj"
original = json.loads((base / "initial-source-identity.json").read_text())


def save(name, value):
    with (base / name).open("x") as output:
        json.dump(value, output, indent=2)
        output.write("\n")


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def verify_original():
    differences = []
    for entry in original["files"]:
        relative = entry["path"]
        assert digest(repository / relative) == entry["sha256"], relative
        if digest(workspace / relative) != entry["sha256"]:
            differences.append(relative)
    assert differences == [changed], differences
    assert not (repository / added).exists()
    assert (workspace / added).is_file()


def identity(name):
    data = subprocess.check_output(["/usr/local/bin/clojure", "-M:test:integration",
                                    str(base / "source_identity.clj")],
                                   cwd=harness, env=environment, text=True)
    value = json.loads(data)
    assert value["source-files"] == 99
    save(name, value)
    return value


def main():
    verify_original()
    before = identity("source-before-validation.json")
    patch = ""
    for relative in [changed, added]:
        old = (repository / relative).read_text().splitlines(True) if (repository / relative).exists() else []
        new = (workspace / relative).read_text().splitlines(True)
        patch += "".join(difflib.unified_diff(old, new, fromfile="a/" + relative, tofile="b/" + relative))
    (base / "grader-diagnostic-fix.patch").write_text(patch)
    started = time.monotonic()
    command = ["/usr/local/bin/clojure", "-M:test:integration", "-m", "cognitect.test-runner",
               "-d", "test", "-d", "integration"]
    with (base / "regression-harness.log").open("x") as output:
        completed = subprocess.run(command, cwd=harness, env=environment,
                                   stdout=output, stderr=subprocess.STDOUT)
    found = re.findall(r"Ran (\d+) tests containing (\d+) assertions\.\s*(\d+) failures, (\d+) errors\.",
                       (base / "regression-harness.log").read_text())
    counts = list(map(int, found[-1])) if found else None
    save("regression-harness-result.json", {"exit": completed.returncode, "counts": counts,
                                           "elapsed_seconds": round(time.monotonic() - started, 3)})
    assert completed.returncode == 0 and counts == [101, 988, 0, 0], (completed.returncode, counts)
    after = identity("source-after-validation.json")
    assert before == after
    verify_original()
    result = {"at": datetime.now(timezone.utc).isoformat(), "source_files": 99,
              "source_sha256": before["source-sha256"], "tests": 101, "assertions": 988,
              "failures": 0, "errors": 0, "exit": 0,
              "changed_files": [changed], "added_files": [added],
              "main_source_unchanged": True, "live_model_calls": 0, "applied_to_main": False}
    save("validation.json", result)
    print(json.dumps(result), flush=True)


try:
    main()
except Exception as error:
    save("validation-error.json", {"type": type(error).__name__, "message": str(error)})
    raise
