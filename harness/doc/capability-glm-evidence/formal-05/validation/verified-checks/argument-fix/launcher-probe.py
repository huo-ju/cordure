"""Probe systemd argument handling with synthetic values, outside the live cohort."""
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import subprocess
import uuid


environment = {"PATH": "/usr/bin:/bin"}
for name in ["XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS"]:
    if name in os.environ:
        environment[name] = os.environ[name]
script = ('CORDURE_ACCEPTANCE_PROBE=child-value; '
          'printf "%s\\n" "${CORDURE_ACCEPTANCE_PROBE}" "${#CORDURE_ACCEPTANCE_PROBE}"')
observations = []
for mode, options in [("default", []), ("literal-arguments", ["--expand-environment=no"])]:
    argv = ["/usr/bin/systemd-run", "--user", "--quiet", "--wait", "--pipe", "--collect",
            "--service-type=exec", "--unit=cordure-argv-probe-" + uuid.uuid4().hex,
            "--setenv=CORDURE_ACCEPTANCE_PROBE=host-sentinel", *options,
            "--", "/bin/sh", "-c", script]
    result = subprocess.run(argv, env=environment, capture_output=True, text=True, timeout=20)
    observations.append({"mode": mode, "argv": argv, "exit": result.returncode,
                         "stdout": result.stdout, "stderr": result.stderr,
                         "expected_stdout": "child-value\n11\n"})
assert all(item["exit"] == 0 for item in observations), observations
assert observations[0]["stdout"] != observations[0]["expected_stdout"], observations
assert observations[1]["stdout"] == observations[1]["expected_stdout"], observations
evidence = {"at": datetime.now(timezone.utc).isoformat(), "observations": observations,
            "live_cohort_changed": False, "model_calls": 0,
            "reference": "https://www.freedesktop.org/software/systemd/man/latest/systemd-run.html#--expand-environment=BOOL"}
output = Path(__file__).with_suffix(".json")
with output.open("x") as destination:
    json.dump(evidence, destination, indent=2)
    destination.write("\n")
print(json.dumps(evidence))
