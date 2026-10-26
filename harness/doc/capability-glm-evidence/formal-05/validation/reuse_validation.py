"""Reuse completed checks only after proving identical source and executable bytes."""
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess


def digest(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def read(path):
    return json.loads(Path(path).read_text())


def counts(path):
    matches = re.findall(r"Ran (\d+) tests containing (\d+) assertions\.\s*(\d+) failures, (\d+) errors\.",
                         Path(path).read_text())
    assert matches, str(path)
    return list(map(int, matches[-1]))


def verify_and_copy(control, repository, evidence, previous, fingerprint):
    validation = read(evidence / "validation.json")
    before = read(evidence / "source-before-validation.json")
    after = read(evidence / "source-after-validation.json")
    assert before == after
    assert validation["source_files"] == after["source-files"] == 99
    assert validation["source_sha256"] == after["source-sha256"]
    assert [validation[key] for key in ["tests", "assertions", "failures", "errors"]] == [102, 997, 0, 0]
    assert validation["exit"] == validation["preflight_exit"] == 0
    for entry in after["files"]:
        for root in [repository, evidence / "workspace"]:
            path = root / entry["path"]
            assert digest(path) == entry["sha256"], str(path)
            if "bytes" in entry:
                assert path.stat().st_size == entry["bytes"]
            if "executable" in entry:
                assert os.access(path, os.X_OK) == entry["executable"]
    original = read(evidence.parent / "grader-diagnostic-followup/initial-source-identity.json")
    old_by_path = {entry["path"]: entry for entry in original["files"]}
    core_entries = [entry for entry in after["files"] if entry["path"].startswith("cordure/")]
    assert core_entries and all(entry["sha256"] == old_by_path[entry["path"]]["sha256"] for entry in core_entries)
    build = repository / "cordure/build.clj"
    committed = subprocess.check_output(["git", "show", "HEAD:cordure/build.clj"], cwd=repository)
    assert build.read_bytes() == committed == (evidence / "workspace/cordure/build.clj").read_bytes()
    assert (repository / "README.md").read_bytes() == (evidence / "workspace/README.md").read_bytes()
    prior_fingerprint = read(previous / "launch-environment.json")["fingerprint"]
    assert prior_fingerprint["tools"] == fingerprint["tools"]
    assert prior_fingerprint["environment"] == fingerprint["environment"]
    assert counts(previous / "regression-core.log") == [43, 198, 0, 0]
    assert counts(evidence / "regression-harness.log") == [102, 997, 0, 0]
    assert read(previous / "regression-core-result.json")["exit"] == 0
    assert read(evidence / "regression-harness-result.json")["exit"] == 0
    assert read(evidence / "preflight-result.json")["exit"] == 0
    assert read(evidence / "lint-harness-result.json")["exit"] == 0
    assert "errors: 0, warnings: 0" in (evidence / "lint-harness.log").read_text()
    roots = [("argument-fix", evidence), ("grader-fix", evidence.parent / "grader-diagnostic-followup")]
    copied = []
    for name, origin in roots:
        for path in sorted(origin.iterdir()):
            if not path.is_file():
                continue
            destination = control / "verified-checks" / name / path.name
            destination.parent.mkdir(parents=True, exist_ok=True)
            assert not destination.exists()
            shutil.copy2(path, destination)
            copied.append({"path": str(destination.relative_to(control)), "origin": str(path), "sha256": digest(path)})
    for name in ["regression-core.log", "regression-core-result.json", "validation.json", "launch-environment.json"]:
        origin = previous / name
        destination = control / "verified-checks" / "unchanged-core" / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(origin, destination)
        copied.append({"path": str(destination.relative_to(control)), "origin": str(origin), "sha256": digest(origin)})
    return {"at": datetime.now(timezone.utc).isoformat(),
            "source_sha256": after["source-sha256"], "source_files": 99,
            "core": {"tests": 43, "assertions": 198, "failures": 0, "errors": 0, "exit_code": 0},
            "harness": {"tests": 102, "assertions": 997, "failures": 0, "errors": 0, "exit_code": 0},
            "total_tests": 145, "total_assertions": 1195,
            "lint": {"errors": 0, "warnings": 0, "exit_code": 0},
            "validation_kind": "reuse-of-completed-checks-on-identical-source",
            "harness_validation_repository": str(evidence / "workspace"),
            "execution_repository": str(repository),
            "core_source_and_build_unchanged": True, "executable_bytes_unchanged": True,
            "tests_rerun_by_this_gate": False, "evidence": copied}
