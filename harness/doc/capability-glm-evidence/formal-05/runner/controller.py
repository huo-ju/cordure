"""One detached, fixed-environment cohort; no model or task time budget and no retries."""
import concurrent.futures
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
import urllib.request
import reuse_validation

CONTROL = Path(__file__).resolve().parent
HARNESS = CONTROL.parents[2]
REPOSITORY = HARNESS.parent
BASE = CONTROL.parent
PREFLIGHT = BASE / "preflight-05"
EVIDENCE = BASE / "argument-expansion-followup"
PREVIOUS = BASE / "formal-04-control"
COHORT = BASE / "formal-05"
ARCHIVE = HARNESS / "doc/capability-glm-evidence/formal-05"
ENVIRONMENT = os.environ.copy()
ENVIRONMENT.update(PATH="/usr/local/bin:/usr/bin:/bin",
                   JAVA_HOME="/usr/lib/jvm/java-27-openjdk",
                   JAVA_CMD="/usr/lib/jvm/java-27-openjdk/bin/java")
CLOJURE = "/usr/local/bin/clojure"
CASES = ["cli-help", "command-query", "config-overlay", "long-log-repair",
         "checker-lifecycle", "continued-development"]
PLANNED = [(case, repetition) for case in CASES for repetition in range(1, 4)]
RUN_ORDER = [(case, repetition) for repetition in range(1, 4) for case in
             ["checker-lifecycle", "continued-development", "cli-help", "command-query", "config-overlay", "long-log-repair"]]
assert len(RUN_ORDER) == len(PLANNED) == 18 and set(RUN_ORDER) == set(PLANNED)


def now():
    return datetime.now(timezone.utc).isoformat()


def digest(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def emit(event, **values):
    print(json.dumps({"at": now(), "event": event, **values}), flush=True)


def save(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("x") as stream:
        json.dump(value, stream, indent=2)
        stream.write("\n")


def fingerprint():
    commands = ["clojure", "java", "rg", "python3", "clj-kondo", "bwrap", "systemd-run", "systemctl", "git"]
    tools = []
    for name in commands:
        path = shutil.which(name, path=ENVIRONMENT["PATH"])
        if not path:
            raise RuntimeError(f"Required executable is missing: {name}")
        resolved = str(Path(path).resolve(strict=True))
        tools.append({"command": name, "path": path, "resolved_path": resolved, "sha256": digest(resolved)})
    return {"cwd": str(HARNESS), "environment": {key: ENVIRONMENT[key] for key in ["PATH", "JAVA_HOME", "JAVA_CMD"]},
            "tools": tools, "scripts": {name: digest(CONTROL / name) for name in
                                          ["controller.py", "baseline.clj", "launch_ready.clj", "audit.clj", "verify_archive.clj",
                                           "reuse_preflight.clj", "reuse_validation.py"]},
            "profile_sha256": digest(HARNESS / "config/local-glm.edn")}


def verify_environment(expected):
    actual = fingerprint()
    if actual != expected:
        raise RuntimeError("Frozen launcher environment or executable bytes changed")
    return actual


def run_stage(name, argv, cwd=HARNESS):
    emit("stage-start", stage=name)
    started = time.monotonic()
    with (CONTROL / f"{name}.log").open("x") as output:
        completed = subprocess.run(argv, cwd=cwd, env=ENVIRONMENT, stdout=output, stderr=subprocess.STDOUT)
    result = {"stage": name, "exit": completed.returncode,
              "elapsed_seconds": round(time.monotonic() - started, 3), "argv": [str(value) for value in argv]}
    save(CONTROL / f"{name}-result.json", result)
    emit("stage-finish", **result)
    if completed.returncode:
        raise RuntimeError(f"Stage failed: {name}")
    return result


def clj_script(name, *arguments):
    return [CLOJURE, "-M:test:integration", str(CONTROL / name), *map(str, arguments)]


def cohort_command(mode, *arguments):
    return [CLOJURE, "-M:test:integration", "-m", "ca.jhuo.harness.capability-cohort", mode, *map(str, arguments)]


def test_counts(name, minimum):
    text = (CONTROL / f"{name}.log").read_text()
    found = re.findall(r"Ran (\d+) tests containing (\d+) assertions\.\s*(\d+) failures, (\d+) errors\.", text)
    if not found:
        raise RuntimeError(f"No test summary: {name}")
    tests, assertions, failures, errors = map(int, found[-1])
    if tests < minimum or failures or errors:
        raise RuntimeError(f"Invalid test result: {name}: {found[-1]}")
    return {"tests": tests, "assertions": assertions, "failures": failures, "errors": errors, "exit_code": 0}


def run_job(item, expected):
    case, repetition = item
    verify_environment(expected)
    directory = COHORT / case / str(repetition)
    if (directory / "run-start.edn").exists():
        raise RuntimeError(f"Refusing to repeat a task: {case}/{repetition}")
    emit("task-start", case=case, repetition=repetition)
    started = time.monotonic()
    with (directory / "launcher.log").open("x") as output:
        result = subprocess.run(cohort_command("run", COHORT, case, repetition), cwd=HARNESS,
                                env=ENVIRONMENT, stdout=output, stderr=subprocess.STDOUT)
    record = {"case": case, "repetition": repetition, "exit": result.returncode,
              "elapsed_seconds": round(time.monotonic() - started, 3),
              "has_summary": (directory / "summary.edn").is_file()}
    save(directory / "launcher-result.json", record)
    emit("task-finish", **record)
    return record


def archive_control_files():
    for path in sorted(CONTROL.rglob("*")):
        relative = path.relative_to(CONTROL)
        if (not path.is_file() or "__pycache__" in relative.parts or
                relative.as_posix() in {"controller.log", "complete.json"}):
            continue
        target = ARCHIVE / "validation" / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        if target.exists():
            raise RuntimeError(f"Archive path already exists: {target}")
        shutil.copy2(path, target)
    shutil.copy2(COHORT / "launcher-results.json", ARCHIVE / "validation/launcher-results.json")
    shutil.copy2(CONTROL / "controller.log", ARCHIVE / "validation/controller-through-tasks.log")


def main():
    if COHORT.exists() or PREFLIGHT.exists() or ARCHIVE.exists():
        raise RuntimeError("Fresh preflight, cohort, and archive directories are required")
    old_state = subprocess.check_output(
        ["systemctl", "--user", "show", "cordure-glm-formal04.service", "-p", "ActiveState", "--value"],
        text=True).strip()
    if old_state not in {"inactive", "failed"}:
        raise RuntimeError("The previous cohort must be stopped and preserved before starting this one")
    old_archive = HARNESS / "doc/capability-glm-evidence/formal-04"
    if not (old_archive / "artifacts.edn").is_file():
        raise RuntimeError("The previous diagnostic cohort has not been sealed")
    expected = fingerprint()
    save(CONTROL / "launch-environment.json", {"at": now(), "fingerprint": expected})
    run_stage("baseline-freeze", clj_script("baseline.clj", "freeze", CONTROL, REPOSITORY))
    validation = reuse_validation.verify_and_copy(CONTROL, REPOSITORY, EVIDENCE, PREVIOUS, expected)
    baseline = json.loads((CONTROL / "baseline-freeze.log").read_text())
    if (baseline["source-sha256"] != validation["source_sha256"] or
            baseline["source-files"] != validation["source_files"]):
        raise RuntimeError("Execution source does not match the validated source")
    save(CONTROL / "validation.json", validation)
    run_stage("preflight-reuse", clj_script("reuse_preflight.clj", EVIDENCE / "preflight", PREFLIGHT,
                                          EVIDENCE / "workspace", REPOSITORY))
    for name in ["preflight-reuse.edn", "preflight-reuse.json"]:
        shutil.copy2(PREFLIGHT / name, CONTROL / name)
    run_stage("baseline-after-validation", clj_script("baseline.clj", "verify", CONTROL, REPOSITORY))
    with urllib.request.urlopen("http://200.110.0.21:8888/v1/models", timeout=30) as response:
        models = json.load(response)
    if "GLM-5.3-Flash-EXL3" not in [entry.get("id") for entry in models.get("data", [])]:
        raise RuntimeError("Requested model is unavailable")
    save(CONTROL / "models-before-launch.json", models)
    verify_environment(expected)
    run_stage("prepare", cohort_command("prepare", COHORT, PREFLIGHT, HARNESS / "config/local-glm.edn"))
    run_stage("launch-ready", clj_script("launch_ready.clj", COHORT, CONTROL))
    save(CONTROL / "launch-order.json", {"parallel_jobs": 3, "runs": RUN_ORDER,
                                        "reason": "exercise-cross-JVM-cases-early", "all_planned_runs_included_once": True})
    results = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=3) as executor:
        futures = {executor.submit(run_job, item, expected): item for item in RUN_ORDER}
        for future in concurrent.futures.as_completed(futures):
            case, repetition = futures[future]
            try:
                results.append(future.result())
            except Exception as error:
                record = {"case": case, "repetition": repetition, "launcher_error": type(error).__name__, "message": str(error)}
                save(COHORT / case / str(repetition) / "launcher-error.json", record)
                results.append(record)
                emit("task-launcher-error", **record)
    save(COHORT / "launcher-results.json", sorted(results, key=lambda item: (CASES.index(item["case"]), item["repetition"])))
    if len(results) != 18 or any(item.get("exit") != 0 or not item.get("has_summary") for item in results):
        raise RuntimeError("Not all 18 tasks produced a normal terminal result; original records are preserved")
    final_environment = verify_environment(expected)
    save(CONTROL / "environment-final.json", {"at": now(), "fingerprint": final_environment, "matches_initial": True})
    run_stage("baseline-after-tasks", clj_script("baseline.clj", "verify", CONTROL, REPOSITORY))
    archive_control_files()
    run_stage("audit", clj_script("audit.clj", COHORT, ARCHIVE, CONTROL))
    run_stage("archive-verification", clj_script("verify_archive.clj", ARCHIVE))
    audit = json.loads((ARCHIVE / "audit.json").read_text())
    completed = {"at": now(), "runs": audit["observed-runs"], "outcomes": audit["outcomes"],
                 "functional_threshold_met": audit["functional-threshold-met?"],
                 "strict_full_acceptance": audit["strict-full-acceptance?"], "archive": str(ARCHIVE)}
    save(CONTROL / "complete.json", completed)
    emit("complete", **completed)


if __name__ == "__main__":
    try:
        main()
    except Exception as error:
        save(CONTROL / "controller-error.json", {"at": now(), "type": type(error).__name__, "message": str(error)})
        emit("controller-error", type=type(error).__name__, message=str(error))
        raise
