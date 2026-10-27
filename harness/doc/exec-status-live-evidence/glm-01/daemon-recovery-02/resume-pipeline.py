#!/usr/bin/env python3
"""Adopt a surviving build, then finish its original frozen acceptance stages."""
from contextlib import closing
import datetime
import fcntl
import hashlib
import json
import os
from pathlib import Path
import shutil
import sqlite3
import subprocess
import sys
import time
import traceback


def now():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def write_new(path, value):
    with path.open('x') as out:
        json.dump(value, out, indent=2, ensure_ascii=False)
        out.write('\n')


def main(config):
    harness = Path(config['harness'])
    root = Path(config['root'])
    archive = Path(config['archive'])
    recovery = root / 'daemon-recovery-02'
    original_recovery = root / 'daemon-recovery-01'
    lock = (root / 'recovery-monitor.lock').open('a')
    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    assert not archive.exists(), 'Never overwrite an archive or partial export'
    baseline = json.loads((root / 'baseline-checks.json').read_text())
    assert baseline['passed']
    frozen = json.loads((harness / config['source_manifest']).read_text())
    original_rg = Path(config['original_rg'])
    assert original_rg.is_file() and os.access(original_rg, os.X_OK)
    launch_environment = os.environ.copy()
    launch_environment['PATH'] = str(original_rg.parent) + os.pathsep + launch_environment.get('PATH', '')
    prior_attempts = []
    prior_directory = recovery / 'previous-stage-attempts'
    prior_directory.mkdir()
    for receipt in sorted(root.glob('*-exit.json')):
        if receipt.name == 'prepare-exit.json':
            continue
        prior_attempts.append(json.loads(receipt.read_text()))
        shutil.copyfile(receipt, prior_directory / receipt.name)
        output = root / (receipt.name.removesuffix('-exit.json') + '-stdout.log')
        if output.exists():
            shutil.copyfile(output, prior_directory / output.name)

    def check_sources():
        for relative, expected in frozen['source_sha256'].items():
            assert digest(harness.parent / relative) == expected, relative

    def progress(value):
        value = {'at': now(), 'attempt': 'daemon-recovery-02', **value}
        temporary = root / 'recovery-status.json.tmp'
        temporary.write_text(json.dumps(value, indent=2) + '\n')
        temporary.replace(root / 'recovery-status.json')
        print(json.dumps(value), flush=True)

    check_sources()
    write_new(recovery / 'recovery-start.json', {
        'at': now(), 'action': 'adopt-surviving-build-without-rerunning-it',
        'config': config, 'frozen_source_files': len(frozen['source_sha256']),
        'original_rg': str(original_rg), 'original_rg_sha256': digest(original_rg),
        'prior_stage_attempts': prior_attempts,
        'stdout_gap': 'The original monitor ended before the detached collector attached; console output in that interval may be missing. Durable events and in-memory observations are verified independently.',
        'original_exit_code_available': False})
    start = time.monotonic()
    progress({'stage': 'build', 'status': 'waiting-for-surviving-jvm'})
    collector = json.loads((original_recovery / 'collector-start.json').read_text())
    completion = original_recovery / 'collector-completed.json'
    while not completion.exists():
        if not (Path('/proc') / str(collector['pid'])).exists():
            raise RuntimeError('Collector ended without a completion receipt; inspect before any resumption')
        time.sleep(1)
    completed = json.loads(completion.read_text())
    assert completed['original_process_exit_observed']
    assert (root / 'build.edn').is_file(), 'The surviving build did not settle; resume the existing task instead of starting a new one'
    assert (root / 'build-observations.edn').is_file()
    check_sources()
    statuses = [json.loads((root / 'prepare-exit.json').read_text())]

    def stage(label, arguments, allowed=(0,)):
        command = ['clojure', '-M:live', *arguments]
        started = now()
        tick = time.monotonic()
        progress({'stage': label, 'status': 'started'})
        with (recovery / (label + '-stdout.log')).open('x') as log:
            process = subprocess.Popen(command, cwd=harness, stdin=subprocess.DEVNULL,
                                       stdout=log, stderr=subprocess.STDOUT, start_new_session=True,
                                       env=launch_environment)
            write_new(recovery / (label + '-process.json'), {'pid': process.pid, 'command': command, 'started_at': started})
            code = process.wait()
        status = {'stage': label, 'command': command, 'started_at': started, 'ended_at': now(),
                  'elapsed_seconds': round(time.monotonic() - tick, 3), 'exit_code': code,
                  'stdout': 'daemon-recovery-02/' + label + '-stdout.log'}
        statuses.append(status)
        write_new(recovery / (label + '-exit.json'), status)
        progress({'stage': label, 'status': 'ended', 'exit_code': code})
        if code not in allowed:
            raise RuntimeError(f'{label} failed with exit {code}; preserve before repair')

    stage('verify-environment', [str(recovery / 'verify-environment.clj'), str(root),
                                 str(recovery / 'environment-verification.json')])
    verification = recovery / 'build-verification.json'
    stage('recover-build', [str(recovery / 'verify-build.clj'), str(root), str(verification)])
    verified = json.loads(verification.read_text())
    build_passed = verified['build']['accepted?'] is True
    statuses.insert(1, {
        'stage': 'build', 'exit_code': None, 'started_at': None, 'ended_at': completed['ended_at'],
        'elapsed_seconds': None, 'recovered_existing_process': True,
        'accepted': build_passed, 'completion_evidence': 'build.edn',
        'verification_evidence': 'daemon-recovery-02/build-verification.json',
        'exit_code_note': 'The original parent was interrupted. Completion is verified from the original process artifacts and durable facts; its exit code is unavailable.'})
    runner = ['-m', 'ca.jhuo.harness.session-effects-live']
    for label in ['sessions', 'reuse', 'grade']:
        stage(label, [*runner, label, str(root)], allowed=(0, 2))
    stage('export', [*runner, 'export', str(root), str(archive)])
    stage('audit', [str(root / 'audit-runner.clj'), str(root), str(archive)])
    stage('summary', [str(root / 'summary-runner.clj'), str(archive)])
    check_sources()
    accepted = build_passed and all(s['exit_code'] != 2 for s in statuses)
    write_new(recovery / 'recovery-outcome.json', {
        'at': now(), 'acceptance_passed': accepted, 'build_acceptance_passed': build_passed,
        'original_build_exit_code': None, 'source_files_unchanged': True,
        'durable_build_observations_match': verified['durable-observations-match?'],
        'recovery_elapsed_seconds': round(time.monotonic() - start, 3)})
    for name in ['orchestrator.py', 'audit-runner.clj', 'summary-runner.clj', 'baseline-checks.json']:
        shutil.copyfile(root / name, archive / name)
    for status in statuses:
        name = status['stage'] + '-stdout.log'
        shutil.copyfile(root / status.get('stdout', name), archive / name)
    shutil.copytree(original_recovery, archive / 'daemon-recovery-01')
    shutil.copytree(recovery, archive / 'daemon-recovery-02')
    write_new(archive / 'stage-exit-codes.json', {
        'run': root.name, 'stages': statuses, 'elapsed_seconds': None,
        'original_monitor_interrupted': True, 'acceptance_passed': accepted,
        'prior_stage_attempts': prior_attempts,
        'recovery_elapsed_seconds': round(time.monotonic() - start, 3)})
    source_db = root / 'store/harness.sqlite'
    archive_db = archive / 'store/harness.sqlite'
    archive_db.parent.mkdir()
    with closing(sqlite3.connect(source_db.as_uri() + '?mode=ro', uri=True)) as source:
        with closing(sqlite3.connect(archive_db)) as destination:
            source.backup(destination)
            assert destination.execute('PRAGMA integrity_check').fetchone()[0] == 'ok'
            destination.execute('PRAGMA journal_mode=DELETE')
    assert not list(archive_db.parent.glob('harness.sqlite-*'))
    entries = [{'path': str(path.relative_to(archive)), 'bytes': path.stat().st_size, 'sha256': digest(path)}
               for path in sorted(archive.rglob('*')) if path.is_file()]
    write_new(archive / 'archive-manifest.json', {
        'kind': config['evidence_kind'], 'sealed_at': now(),
        'original_monitor_interrupted': True, 'files': entries})
    for entry in entries:
        path = archive / entry['path']
        assert path.stat().st_size == entry['bytes'] and digest(path) == entry['sha256']
    progress({'stage': 'complete', 'status': 'sealed', 'acceptance_passed': accepted, 'files': len(entries)})
    return 0 if accepted else 2


if __name__ == '__main__':
    configuration = json.loads(Path(sys.argv[1]).read_text())
    try:
        sys.exit(main(configuration))
    except Exception:
        failure = {'at': now(), 'error': traceback.format_exc()}
        write_new(Path(configuration['root']) / 'recovery-failed.json', failure)
        print(failure['error'], file=sys.stderr, flush=True)
        sys.exit(1)
