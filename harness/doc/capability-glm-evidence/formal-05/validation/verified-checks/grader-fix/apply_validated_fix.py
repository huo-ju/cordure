"""Apply the separately validated grader fix only after the formal cohort is sealed."""
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess


base = Path(__file__).resolve().parent
workspace = base / "workspace"
repository = base.parents[3]
harness = repository / "harness"
control = base.parent / "formal-04-control"
formal_archive = harness / "doc/capability-glm-evidence/formal-04"
archive = harness / "doc/capability-glm-evidence/grader-diagnostic-followup"
environment = dict(os.environ, PATH="/usr/local/bin:/usr/bin:/bin",
                   JAVA_HOME="/usr/lib/jvm/java-27-openjdk",
                   JAVA_CMD="/usr/lib/jvm/java-27-openjdk/bin/java")
changed = "harness/dev/ca/jhuo/harness/capability_grader.clj"
added = "harness/integration/ca/jhuo/harness/capability_grader_integration_test.clj"


def read(path):
    return json.loads(path.read_text())


def save(name, value):
    with (base / name).open("x") as output:
        json.dump(value, output, indent=2)
        output.write("\n")


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def clojure(script, *arguments, cwd=harness):
    return subprocess.check_output(
        ["/usr/local/bin/clojure", "-M:test:integration", str(script), *map(str, arguments)],
        cwd=cwd, env=environment, text=True)


def identity(root):
    return json.loads(clojure(base / "source_identity.clj", cwd=root / "harness"))


def main():
    complete = read(control / "complete.json")
    assert complete["runs"] == 18
    assert read(control / "archive-verification-result.json")["exit"] == 0
    service = dict(line.split("=", 1) for line in subprocess.check_output(
        ["systemctl", "--user", "show", "cordure-glm-formal04.service",
         "-p", "ActiveState", "-p", "SubState", "-p", "ExecMainStatus"], text=True).splitlines())
    assert service == {"ActiveState": "inactive", "SubState": "dead", "ExecMainStatus": "0"}, service
    assert not archive.exists()
    assert not (base / "application-validation.json").exists()
    original = read(base / "initial-source-identity.json")
    validated = read(base / "source-after-validation.json")
    validation = read(base / "validation.json")
    assert validated == read(base / "source-before-validation.json")
    assert validation["tests"] == 101 and validation["assertions"] == 988
    assert validation["failures"] == validation["errors"] == validation["exit"] == 0
    assert validated["source-sha256"] == validation["source_sha256"]
    assert identity(workspace) == validated
    before = identity(repository)
    assert before["source-files"] == original["source_files"] == 98
    assert {x["path"]: x["sha256"] for x in before["files"]} == {
        x["path"]: x["sha256"] for x in original["files"]}
    assert before["source-sha256"] == read(control / "validation.json")["source_sha256"]
    assert not (repository / added).exists()
    verification_before = json.loads(clojure(control / "verify_archive.clj", formal_archive))
    formal_digest = digest(formal_archive / "artifacts.edn")
    save("source-before-application.json", before)
    for relative in [changed, added]:
        destination = repository / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(workspace / relative, destination)
    after = identity(repository)
    assert after == validated
    save("source-after-application.json", after)
    verification_after = json.loads(clojure(control / "verify_archive.clj", formal_archive))
    assert verification_before == verification_after
    assert digest(formal_archive / "artifacts.edn") == formal_digest
    result = {"at": datetime.now(timezone.utc).isoformat(), "applied_to_main": True,
              "source_matches_validated_copy": True,
              "source_files": after["source-files"], "source_sha256": after["source-sha256"],
              "changed_files": [changed], "added_files": [added],
              "formal_complete": complete, "formal_service": service,
              "formal_archive_unchanged": True, "formal_archive_verification": verification_after,
              "live_model_calls": 0, "new_candidate_processes": 0}
    save("application-validation.json", result)
    finalized = json.loads(clojure(base / "finalize_followup.clj", base, archive, formal_archive))
    save("archive-verification.json", finalized)
    print(json.dumps({"application": result, "archive": finalized}), flush=True)


if __name__ == "__main__":
    main()
