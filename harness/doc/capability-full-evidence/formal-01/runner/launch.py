"""Execute the predeclared 18 independent jobs once; credentials stay in env."""
import concurrent.futures
import json
import os
from pathlib import Path
import subprocess
import sys
import time

root = Path(sys.argv[1]).resolve()
repository = Path(__file__).resolve().parents[3]
raw = (repository / "deepseek.env").read_text().strip()
if raw.startswith("DEEPSEEK_API_KEY="):
    raw = raw.split("=", 1)[1].strip().strip("\"'")
if not raw or "\n" in raw or "\r" in raw:
    raise RuntimeError("Expected one credential value or DEEPSEEK_API_KEY assignment")
environment = os.environ.copy()
environment["DEEPSEEK_API_KEY"] = raw
del raw

cases = ["cli-help", "command-query", "config-overlay", "long-log-repair",
         "checker-lifecycle", "continued-development"]
planned = [(case, repetition) for case in cases for repetition in range(1, 4)]
for case, repetition in planned:
    job = root / case / str(repetition)
    if not (job / "workspace-before.edn").is_file() or (job / "run-start.edn").exists():
        raise RuntimeError(f"Job is missing or has already started: {case}/{repetition}")

def run_job(job):
    case, repetition = job
    directory = root / case / str(repetition)
    started = time.time()
    print(json.dumps({"event": "start", "case": case, "repetition": repetition}), flush=True)
    with (directory / "launcher.log").open("x") as output:
        result = subprocess.run(
            ["clojure", "-M:test:integration", "-m", "ca.jhuo.harness.capability-cohort",
             "run", str(root), case, str(repetition)],
            cwd=repository / "harness", env=environment,
            stdout=output, stderr=subprocess.STDOUT, timeout=2400,
        )
    status = {"case": case, "repetition": repetition, "exit": result.returncode,
              "elapsed_seconds": round(time.time() - started, 3),
              "has_summary": (directory / "summary.edn").is_file()}
    (directory / "launcher-result.json").write_text(json.dumps(status, indent=2) + "\n")
    print(json.dumps({"event": "finish", **status}), flush=True)
    return status

with concurrent.futures.ThreadPoolExecutor(max_workers=3) as executor:
    futures = {executor.submit(run_job, job): job for job in planned}
    results = []
    for future in concurrent.futures.as_completed(futures):
        case, repetition = futures[future]
        try:
            results.append(future.result())
        except Exception as error:
            failure = {"case": case, "repetition": repetition, "launcher_error": type(error).__name__}
            (root / case / str(repetition) / "launcher-error.json").write_text(json.dumps(failure) + "\n")
            results.append(failure)
            print(json.dumps({"event": "launcher-error", **failure}), flush=True)
(root / "launcher-results.json").write_text(json.dumps(results, indent=2) + "\n")
print(json.dumps({"event": "all-finished", "count": len(results)}), flush=True)
