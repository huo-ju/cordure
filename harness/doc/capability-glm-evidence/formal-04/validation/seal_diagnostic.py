"""Stop the superseded cohort after validated repair and preserve every original result."""
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import shutil
import sqlite3
import subprocess
import controller


CONTROL = Path(__file__).resolve().parent
BASE = CONTROL.parent
ROOT = BASE / "formal-04"
EVIDENCE = BASE / "argument-expansion-followup"
ARCHIVE = controller.ARCHIVE
UNIT = "cordure-glm-formal04.service"


def read(path):
    return json.loads(path.read_text())


def service():
    output = subprocess.check_output(["systemctl", "--user", "show", UNIT,
                                      "-p", "ActiveState", "-p", "SubState", "-p", "MainPID",
                                      "-p", "InvocationID", "-p", "ExecStart"], text=True)
    return dict(line.split("=", 1) for line in output.splitlines())


def database_snapshot():
    observations = []
    for case, repetition in controller.PLANNED:
        directory = ROOT / case / str(repetition)
        database = directory / "store/harness.sqlite"
        with sqlite3.connect(database.as_uri() + "?mode=ro", uri=True) as connection:
            integrity = [row[0] for row in connection.execute("PRAGMA integrity_check")]
            pending = [dict(id=row[0], session_id=row[1], status=row[2]) for row in connection.execute(
                "SELECT id,session_id,status FROM commands WHERE status!='settled' ORDER BY id")]
            count = connection.execute("SELECT COUNT(*) FROM events").fetchone()[0]
        assert integrity == ["ok"], (case, repetition, integrity)
        # Stop while all running jobs are waiting for the model, so no candidate tool is interrupted.
        assert all(item["id"].endswith("/request") for item in pending), (case, repetition, pending)
        completed = (directory / "summary.edn").is_file()
        started = (directory / "run-start.edn").is_file()
        if completed:
            assert not pending
        observations.append({"case": case, "repetition": repetition, "started": started,
                             "completed": completed, "events": count, "pending": pending,
                             "integrity_ok": True,
                             "summary_sha256": controller.digest(directory / "summary.edn") if completed else None})
    return observations


def main():
    validation = read(EVIDENCE / "validation.json")
    assert [validation[key] for key in ["tests", "assertions", "failures", "errors", "exit", "preflight_exit"]] == [102, 997, 0, 0, 0, 0]
    assert read(EVIDENCE / "source-before-validation.json") == read(EVIDENCE / "source-after-validation.json")
    assert not ARCHIVE.exists()
    assert not (CONTROL / "complete.json").exists()
    expected = read(CONTROL / "launch-environment.json")["fingerprint"]
    controller.verify_environment(expected)
    previous = service()
    assert previous["ActiveState"] == "active"
    assert previous["InvocationID"] == "f85a6c86d18b416f980eeda7a2d19112"
    assert str(CONTROL / "controller.py") in previous["ExecStart"]
    before = database_snapshot()
    intent = {"at": controller.now(), "reason": "confirmed-launcher-argument-expansion-defect",
              "action": "stop-superseded-diagnostic-cohort-and-start-fresh-fixed-cohort",
              "stopped_for_budget": False, "next_cohort": "formal-05",
              "fix_validation": validation, "service_before": previous, "runs_before": before}
    controller.save(CONTROL / "diagnostic-stop-intent.json", intent)
    subprocess.run(["systemctl", "--user", "stop", UNIT], check=True)
    after_service = service()
    assert after_service["ActiveState"] in {"inactive", "failed"}
    assert after_service["MainPID"] == "0"
    after = database_snapshot()
    by_identity = {(item["case"], item["repetition"]): item for item in after}
    for item in before:
        if item["completed"]:
            assert item["summary_sha256"] == by_identity[(item["case"], item["repetition"])]["summary_sha256"]
    controller.verify_environment(expected)
    controller.run_stage("baseline-at-diagnostic-stop", controller.clj_script(
        "baseline.clj", "verify", CONTROL, controller.REPOSITORY))
    record = {**intent, "stopped_at": controller.now(), "service_after": after_service,
              "completed_results_unchanged": True, "all_pending_are_model_requests": True,
              "source_and_launch_environment_unchanged": True}
    controller.save(ROOT / "diagnostic-interruption.json", record)
    controller.save(ROOT / "interruption-integrity.json", {"at": controller.now(), "runs": after})
    controller.save(CONTROL / "diagnostic-environment-final.json", {"at": controller.now(), "fingerprint": expected, "matches_initial": True})
    for path in sorted(CONTROL.iterdir()):
        if path.is_file():
            destination = ARCHIVE / "validation" / path.name
            destination.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(path, destination)
    controller.run_stage("diagnostic-audit", controller.clj_script("seal_diagnostic.clj", ROOT, ARCHIVE, CONTROL))
    controller.run_stage("diagnostic-archive-verification", controller.clj_script("verify_archive.clj", ARCHIVE))
    result = read(ARCHIVE / "diagnostic-audit.json")
    assert result["strict-full-acceptance?"] is False
    controller.save(CONTROL / "diagnostic-complete.json",
                    {"at": controller.now(), "archive": str(ARCHIVE), "strict_full_acceptance": False,
                     "archive_manifest_sha256": controller.digest(ARCHIVE / "artifacts.edn"), "result": result})
    print(json.dumps({"sealed": True, "archive": str(ARCHIVE), "result": result}), flush=True)


if __name__ == "__main__":
    main()
