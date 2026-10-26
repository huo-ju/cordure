"""Apply exactly the validated four-file change after the old cohort is sealed."""
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess


CONTROL = Path(__file__).resolve().parent
BASE = CONTROL.parent
EVIDENCE = BASE / "argument-expansion-followup"
REPOSITORY = CONTROL.parents[3]
HARNESS = REPOSITORY / "harness"
OLD_CONTROL = BASE / "formal-04-control"
OLD_ARCHIVE = HARNESS / "doc/capability-glm-evidence/formal-04"
ENVIRONMENT = dict(os.environ, PATH="/usr/local/bin:/usr/bin:/bin",
                   JAVA_HOME="/usr/lib/jvm/java-27-openjdk", JAVA_CMD="/usr/lib/jvm/java-27-openjdk/bin/java")
CHANGED = ["harness/dev/ca/jhuo/harness/capability_grader.clj",
           "harness/src/ca/jhuo/harness/containment.clj",
           "harness/integration/ca/jhuo/harness/coding_tools_integration_test.clj"]
ADDED = ["harness/integration/ca/jhuo/harness/capability_grader_integration_test.clj"]


def read(path):
    return json.loads(path.read_text())


def save(name, value):
    with (CONTROL / name).open("x") as output:
        json.dump(value, output, indent=2)
        output.write("\n")


def identity(root):
    return json.loads(subprocess.check_output(
        ["/usr/local/bin/clojure", "-M:test:integration", str(EVIDENCE / "source_identity.clj")],
        cwd=root / "harness", env=ENVIRONMENT, text=True))


def verify_archive():
    return json.loads(subprocess.check_output(
        ["/usr/local/bin/clojure", "-M:test:integration", str(CONTROL / "verify_archive.clj"), str(OLD_ARCHIVE)],
        cwd=HARNESS, env=ENVIRONMENT, text=True))


def main():
    state = subprocess.check_output(["systemctl", "--user", "show", "cordure-glm-formal04.service",
                                     "-p", "ActiveState", "--value"], text=True).strip()
    assert state in {"inactive", "failed"}
    assert read(OLD_CONTROL / "diagnostic-complete.json")["strict_full_acceptance"] is False
    validation = read(EVIDENCE / "validation.json")
    validated = read(EVIDENCE / "source-after-validation.json")
    assert validated == read(EVIDENCE / "source-before-validation.json") == identity(EVIDENCE / "workspace")
    assert validation["source_sha256"] == validated["source-sha256"]
    assert [validation[key] for key in ["tests", "assertions", "failures", "errors", "exit", "preflight_exit"]] == [102, 997, 0, 0, 0, 0]
    original = read(BASE / "grader-diagnostic-followup/initial-source-identity.json")
    before = identity(REPOSITORY)
    assert before["source-files"] == original["source_files"] == 98
    assert {item["path"]: item["sha256"] for item in before["files"]} == {item["path"]: item["sha256"] for item in original["files"]}
    old_files = {item["path"]: item["sha256"] for item in before["files"]}
    new_files = {item["path"]: item["sha256"] for item in validated["files"]}
    assert set(new_files) - set(old_files) == set(ADDED)
    assert {path for path in old_files if old_files[path] != new_files[path]} == set(CHANGED)
    assert not set(old_files) - set(new_files)
    preserved = verify_archive()
    save("source-before-application.json", before)
    for relative in CHANGED + ADDED:
        destination = REPOSITORY / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(EVIDENCE / "workspace" / relative, destination)
    after = identity(REPOSITORY)
    assert after == validated
    save("source-after-application.json", after)
    assert verify_archive() == preserved
    result = {"at": datetime.now(timezone.utc).isoformat(), "applied_to_main": True,
              "source_matches_validated_copy": True, "source_files": after["source-files"],
              "source_sha256": after["source-sha256"], "changed_files": CHANGED, "added_files": ADDED,
              "old_diagnostic_archive_unchanged": True, "old_archive_verification": preserved,
              "live_model_calls": 0, "new_candidate_processes": 0}
    save("application-validation.json", result)
    print(json.dumps(result), flush=True)


if __name__ == "__main__":
    main()
