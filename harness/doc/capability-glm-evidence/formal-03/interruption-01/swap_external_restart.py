import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys

root = Path(sys.argv[1]).resolve()
archive = Path(sys.argv[2]).resolve()
record = json.loads((root / 'interruption-01/interruption.json').read_text())
staging = root / 'replacement-staging-01'

def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

def completed_unchanged():
    for row in record['completed-retained']:
        run = root / row.get('case/id', row.get('id')) / str(row['repetition'])
        for name, key in [('summary.edn', 'summary-sha256'), ('events.edn', 'events-sha256'),
                          ('workspace-after.edn', 'workspace-after-sha256')]:
            assert digest(run / name) == row[key], (run, name)

completed_unchanged()
for repetition in (1, 2, 3):
    relative = Path('long-log-repair') / str(repetition)
    old = root / relative
    new = staging / relative
    preserved = root / 'interruption-01/raw' / relative
    assert old.is_dir() and new.is_dir() and not preserved.exists()
    assert (old / 'run-start.edn').is_file() and not (old / 'summary.edn').exists()
    assert not (new / 'run-start.edn').exists() and not (new / 'store').exists()
    for name in ('host-config.edn', 'workspace-before.edn'):
        assert digest(old / name) == digest(new / name)
    check = subprocess.run(['git', '-C', str(new / 'workspace'), 'status', '--porcelain'],
                           check=True, capture_output=True, text=True)
    assert not check.stdout.strip(), check.stdout

for repetition in (1, 2, 3):
    relative = Path('long-log-repair') / str(repetition)
    old = root / relative
    new = staging / relative
    preserved = root / 'interruption-01/raw' / relative
    files = {str(path.relative_to(old)): digest(path) for path in sorted(old.rglob('*')) if path.is_file()}
    manifest = json.dumps({'files': files, 'original_path': str(old)}, indent=2) + '\n'
    (old / 'preservation-manifest.json').write_text(manifest)
    preserved.parent.mkdir(parents=True, exist_ok=True)
    old.rename(preserved)
    for name, checksum in files.items():
        assert digest(preserved / name) == checksum, name
    new.rename(old)
    (archive / relative / 'preservation-manifest.json').write_text(manifest)
    print(json.dumps({'repetition': repetition, 'preserved_files': len(files),
                      'fresh_baseline_installed': True}), flush=True)

completed_unchanged()
result = {'completed_runs_retained': 9, 'interrupted_runs_preserved': 3,
          'fresh_replacements': 3, 'other_unstarted_runs': 6,
          'completed_result_hashes_unchanged': True}
for destination in (root / 'interruption-01', archive):
    (destination / 'relocation.json').write_text(json.dumps(result, indent=2) + '\n')
shutil.copy2(__file__, archive / 'swap_external_restart.py')
print(json.dumps(result))
