"""Run the real exec regression before and after the isolated source fix."""
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time

base = Path(__file__).resolve().parent
phase = sys.argv[1]
assert phase in {"red", "green"}
environment = dict(os.environ, PATH="/usr/local/bin:/usr/bin:/bin",
                   JAVA_HOME="/usr/lib/jvm/java-27-openjdk",
                   JAVA_CMD="/usr/lib/jvm/java-27-openjdk/bin/java")
argv = ["/usr/local/bin/clojure", "-M:test:integration", "-m", "cognitect.test-runner",
        "-d", "integration", "-n", "ca.jhuo.harness.coding-tools-integration-test",
        "-v", "ca.jhuo.harness.coding-tools-integration-test/exec-preserves-literal-arguments-before-the-isolated-process-starts"]
started = time.monotonic()
log = base / (phase + "-regression.log")
with log.open("x") as output:
    completed = subprocess.run(argv, cwd=base / "workspace/harness", env=environment,
                               stdout=output, stderr=subprocess.STDOUT)
found = re.findall(r"Ran (\d+) tests containing (\d+) assertions\.\s*(\d+) failures, (\d+) errors\.", log.read_text())
counts = list(map(int, found[-1])) if found else None
result = {"phase": phase, "exit": completed.returncode, "counts": counts,
          "elapsed_seconds": round(time.monotonic() - started, 3), "argv": argv}
with (base / (phase + "-regression.json")).open("x") as output:
    json.dump(result, output, indent=2)
    output.write("\n")
print(json.dumps(result), flush=True)
assert (completed.returncode, counts) == ((1, [1, 9, 2, 0]) if phase == "red" else (0, [1, 9, 0, 0]))
