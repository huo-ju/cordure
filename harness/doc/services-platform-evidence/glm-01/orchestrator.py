#!/usr/bin/env python3
"""Run and preserve one fresh, unbudgeted real-provider platform composition."""
import contextlib
import datetime
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import subprocess
import sys

harness = Path(__file__).resolve().parents[1]
repository = harness.parent
name = sys.argv[1]
assert re.fullmatch(r'glm-[0-9]{2}', name)
checks = json.loads((harness / 'target/services-platform-checks.json').read_text())
manifest = json.loads((harness / 'target/services-platform-tests-final.json').read_text())
assert checks['passed'] is True

def verify_sources():
    for path, digest in manifest['source_sha256'].items():
        assert hashlib.sha256((repository / path).read_bytes()).hexdigest() == digest, path

verify_sources()
pipeline = harness / 'target/services-platform-pipelines' / name
root = pipeline / 'run'
archive = harness / 'doc/services-platform-evidence' / name
assert not archive.exists()
pipeline.mkdir(parents=True, exist_ok=False)
shutil.copyfile(__file__, pipeline / 'orchestrator.py')
shutil.copyfile(harness / 'target/services-platform-export.clj', pipeline / 'exporter.clj')
shutil.copyfile(harness / 'target/services-platform-checks.json', pipeline / 'baseline-checks.json')
stages = {}

def stage(label, argv):
    started = datetime.datetime.now(datetime.timezone.utc).isoformat()
    print(json.dumps({'stage': label, 'status': 'started', 'at': started}), flush=True)
    with (pipeline / (label + '-stdout.log')).open('x') as out, (pipeline / (label + '-stderr.log')).open('x') as err:
        proc = subprocess.Popen(argv, cwd=harness, stdout=subprocess.PIPE, stderr=err, text=True)
        for line in proc.stdout:
            out.write(line)
            out.flush()
            print(line, end='', flush=True)
        code = proc.wait()
    stages[label] = {'started_at': started, 'finished_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
                     'exit_code': code, 'argv': list(map(str, argv))}
    print(json.dumps({'stage': label, 'exit_code': code}), flush=True)
    return code

base = ['clojure', '-M:live', '-m', 'ca.jhuo.harness.platform-services-live']
prepared = stage('prepare', base + ['prepare', str(root), str(repository), str(harness / 'config/local-glm.edn')])
if prepared == 0:
    stage('run', base + ['run', str(root)])
    stage('verify', base + ['verify', str(root)])
verify_sources()
archive.mkdir(parents=True, exist_ok=False)
symlinks = []
if root.exists():
    for source in sorted(root.rglob('*')):
        relative = source.relative_to(root)
        if 'runtimes' in relative.parts or 'source-checks' in relative.parts:
            continue
        if source.is_symlink():
            symlinks.append({'path': str(relative), 'target': os.readlink(source)})
            continue
        if not source.is_file() or source.name.endswith(('-wal', '-shm', '.lock')):
            continue
        destination = archive / relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        if source.name == 'harness.sqlite':
            with contextlib.closing(sqlite3.connect(source.as_uri() + '?mode=ro', uri=True)) as original:
                with contextlib.closing(sqlite3.connect(destination)) as copy:
                    original.backup(copy)
                    copy.execute('PRAGMA journal_mode=DELETE')
                    copy.commit()
        else:
            shutil.copyfile(source, destination)
    stage('export', ['clojure', '-M:live', str(pipeline / 'exporter.clj'), str(root), str(archive)])
for source in pipeline.iterdir():
    if source.is_file():
        shutil.copyfile(source, archive / source.name)
with (archive / 'stages.json').open('x') as output:
    json.dump(stages, output, indent=2)
    output.write('\n')
if symlinks:
    (archive / 'symlinks.json').write_text(json.dumps(symlinks, indent=2) + '\n')
assert not list(archive.rglob('*-wal')) and not list(archive.rglob('*-shm'))
entries = [{'path': str(p.relative_to(archive)), 'bytes': p.stat().st_size,
            'sha256': hashlib.sha256(p.read_bytes()).hexdigest()}
           for p in sorted(archive.rglob('*')) if p.is_file()]
with (archive / 'archive-manifest.json').open('x') as output:
    json.dump({'kind': 'services-platform-evidence-manifest',
               'sealed_at': datetime.datetime.now(datetime.timezone.utc).isoformat(), 'files': entries}, output, indent=2)
    output.write('\n')
accepted = all(value['exit_code'] == 0 for value in stages.values()) and set(stages) == {'prepare', 'run', 'verify', 'export'}
print(json.dumps({'status': 'sealed', 'accepted': accepted, 'files': len(entries), 'archive': str(archive)}), flush=True)
sys.exit(0 if accepted else 2)
