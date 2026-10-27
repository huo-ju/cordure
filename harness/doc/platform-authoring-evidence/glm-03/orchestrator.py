#!/usr/bin/env python3
"""Run one fresh acceptance; exit 2 means a preserved acceptance failure."""
import datetime
from contextlib import closing
import hashlib
import json
from pathlib import Path
import shutil
import sqlite3
import subprocess
import sys
import time


def now():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def write_new(path, value):
    with path.open('x') as out:
        json.dump(value, out, indent=2, ensure_ascii=False)
        out.write('\n')


def main():
    harness = Path(__file__).resolve().parents[1]
    name = sys.argv[1]
    assert name in {'glm-01', 'glm-02', 'glm-03'}
    root = harness / 'target/platform-authoring' / name
    archive = harness / 'doc/platform-authoring-evidence' / name
    assert not root.exists(), 'Never overwrite an attempted run'
    assert not archive.exists(), 'Never overwrite evidence'
    baseline = json.loads((harness / 'target/platform-authoring-checks.json').read_text())
    assert baseline['passed'] is True
    frozen = json.loads((harness / 'target/platform-authoring-tests-groups.json').read_text())
    for relative, expected in frozen['source_sha256'].items():
        assert digest(harness.parent / relative) == expected, relative
    root.mkdir(parents=True)
    shutil.copyfile(__file__, root / 'orchestrator.py')
    shutil.copyfile(harness / 'doc/session-effects-evidence/glm-04/audit-runner.clj', root / 'audit-runner.clj')
    shutil.copyfile(harness / 'doc/session-effects-evidence/glm-04/summary-runner.clj', root / 'summary-runner.clj')
    write_new(root / 'baseline-checks.json', baseline)
    statuses = []
    start = time.monotonic()

    def stage(label, arguments, allowed=(0,)):
        command = ['clojure', '-M:live', *arguments]
        started = now()
        tick = time.monotonic()
        print(json.dumps({'stage': label, 'status': 'started', 'at': started, 'run': name}), flush=True)
        with (root / (label + '-stdout.log')).open('x') as log:
            process = subprocess.Popen(command, cwd=harness, stdout=subprocess.PIPE,
                                       stderr=subprocess.STDOUT, text=True, bufsize=1)
            for line in process.stdout:
                log.write(line)
                log.flush()
                print(line, end='', flush=True)
            code = process.wait()
        status = {'stage': label, 'command': command, 'started_at': started,
                  'ended_at': now(), 'elapsed_seconds': round(time.monotonic()-tick, 3), 'exit_code': code}
        statuses.append(status)
        write_new(root / (label + '-exit.json'), status)
        print(json.dumps({'stage': label, 'exit_code': code, 'run': name}), flush=True)
        if code not in allowed:
            raise RuntimeError(f'{label} failed with unexpected exit {code}; preserve this run before repair')

    runner = ['-m', 'ca.jhuo.harness.session-effects-live']
    stage('prepare', [*runner, 'prepare', str(root), str(harness.parent), 'config/local-glm.edn'])
    for label in ['build', 'sessions', 'reuse', 'grade']:
        stage(label, [*runner, label, str(root)], allowed=(0, 2))
    stage('export', [*runner, 'export', str(root), str(archive)])
    stage('audit', [str(root / 'audit-runner.clj'), str(root), str(archive)])
    stage('summary', [str(root / 'summary-runner.clj'), str(archive)])
    for filename in ['orchestrator.py', 'audit-runner.clj', 'summary-runner.clj', 'baseline-checks.json']:
        shutil.copyfile(root / filename, archive / filename)
    for status in statuses:
        filename = status['stage'] + '-stdout.log'
        shutil.copyfile(root / filename, archive / filename)
    write_new(archive / 'stage-exit-codes.json', {'run': name, 'stages': statuses,
                                               'elapsed_seconds': round(time.monotonic()-start, 3)})
    source_db = root / 'store/harness.sqlite'
    archived_db = archive / 'store/harness.sqlite'
    archived_db.parent.mkdir()
    with closing(sqlite3.connect(source_db.as_uri() + '?mode=ro', uri=True)) as source:
        with closing(sqlite3.connect(archived_db)) as destination:
            source.backup(destination)
            assert destination.execute('PRAGMA integrity_check').fetchone()[0] == 'ok'
            destination.execute('PRAGMA journal_mode=DELETE')
    assert not list(archived_db.parent.glob('harness.sqlite-*'))
    for relative, expected in frozen['source_sha256'].items():
        assert digest(harness.parent / relative) == expected, relative
    entries = [{'path': str(path.relative_to(archive)), 'bytes': path.stat().st_size, 'sha256': digest(path)}
               for path in sorted(archive.rglob('*')) if path.is_file()]
    write_new(archive / 'archive-manifest.json', {'kind': 'platform-authoring-evidence-manifest',
                                               'sealed_at': now(), 'files': entries})
    for entry in entries:
        path = archive / entry['path']
        assert path.stat().st_size == entry['bytes'] and digest(path) == entry['sha256']
    print(json.dumps({'run': name, 'status': 'sealed', 'files': len(entries), 'archive': str(archive)}), flush=True)
    return 2 if any(status['exit_code'] == 2 for status in statuses) else 0


if __name__ == '__main__':
    sys.exit(main())
