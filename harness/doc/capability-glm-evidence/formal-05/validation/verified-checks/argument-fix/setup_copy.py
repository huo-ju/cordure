"""Create a nonsecret source copy without changing the running cohort."""
import hashlib
import json
from pathlib import Path
import shutil


base = Path(__file__).resolve().parent
repository = base.parents[3]
previous = base.parent / "grader-diagnostic-followup"
source = previous / "workspace"
workspace = base / "workspace"
assert not workspace.exists()
identity = json.loads((previous / "source-after-validation.json").read_text())
assert identity == json.loads((previous / "source-before-validation.json").read_text())
original = json.loads((previous / "initial-source-identity.json").read_text())
digest = lambda path: hashlib.sha256(path.read_bytes()).hexdigest()
assert all(digest(repository / entry["path"]) == entry["sha256"] for entry in original["files"])
for entry in identity["files"]:
    relative = entry["path"]
    assert digest(source / relative) == entry["sha256"]
    destination = workspace / relative
    destination.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source / relative, destination)
for relative in ["README.md", "harness/README.md", "cordure/README.md", "cordure/build.clj"]:
    shutil.copy2(source / relative, workspace / relative)
for name in ["source_identity.clj"]:
    shutil.copy2(previous / name, base / name)
for suffix in ["py", "json"]:
    shutil.copy2(base.parent / ("argument-expansion-probe." + suffix), base / ("launcher-probe." + suffix))
with (base / "initial-source-identity.json").open("x") as output:
    json.dump({"base": "validated-grader-followup-copy", "identity": identity,
               "formal_main_source_unchanged": True}, output, indent=2)
    output.write("\n")
print(json.dumps({"workspace": str(workspace), "source_files": identity["source-files"],
                  "source_sha256": identity["source-sha256"], "main_source_unchanged": True}))
