#!/usr/bin/env python3
"""Seal completed regression and unchanged-model replay evidence before live use."""
import datetime
import hashlib
import json
from pathlib import Path
import re
import shutil

harness = Path(__file__).resolve().parents[1]
repository = harness.parent


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def write_new(path, data):
    with path.open('x') as out:
        json.dump(data, out, indent=2, ensure_ascii=False)
        out.write('\n')


manifest = json.loads((harness / 'target/exec-status-tests-groups.json').read_text())
exits = json.loads((harness / 'target/exec-status-tests-exits.json').read_text())
assert exits == {'a': 0, 'b': 0, 'c': 0, 'd': 0}, exits
for relative, expected in manifest['source_sha256'].items():
    assert digest(repository / relative) == expected, relative
observed = []
groups = []
for group in manifest['groups']:
    log = (harness / group['log']).read_text()
    namespaces = re.findall(r'^Testing ([\w.-]+)$', log, re.M)
    assert sorted(namespaces) == sorted(group['namespaces']), group['group']
    observed.extend(namespaces)
    result = re.findall(r'Ran (\d+) tests containing (\d+) assertions\.\s+(\d+) failures, (\d+) errors\.', log)
    assert len(result) == 1, group['group']
    tests, assertions, failures, errors = map(int, result[0])
    assert failures == errors == 0
    groups.append({'group': group['group'], 'tests': tests, 'assertions': assertions,
                   'failures': failures, 'errors': errors, 'exit_code': exits[group['group']]})
expected_namespaces = [re.search(r'\(ns\s+([\w.-]+)', p.read_text())[1]
                       for directory in ['test', 'integration']
                       for p in (harness / directory).rglob('*_test.clj')]
assert len(observed) == len(set(observed)) == manifest['namespaces']
assert sorted(observed) == sorted(expected_namespaces)
previous_dir = harness / 'doc/services-platform-evidence/checks'
previous = json.loads((previous_dir / 'services-platform-tests-final.json').read_text())
core_files = {p: value for p, value in manifest['source_sha256'].items() if p.startswith('cordure/')}
assert core_files and all(previous['source_sha256'][p] == value for p, value in core_files.items())
core_log = previous_dir / 'services-platform-cordure-ci.log'
assert 'Ran 43 tests containing 198 assertions.\n0 failures, 0 errors.' in core_log.read_text()
assert 'errors: 0, warnings: 0' in (harness / 'target/exec-status-lint.log').read_text()
assert 'Ran 1 tests containing 11 assertions.\n3 failures, 0 errors.' in (harness / 'target/exec-status-before.log').read_text()
assert 'Ran 1 tests containing 11 assertions.\n0 failures, 0 errors.' in (harness / 'target/exec-status-after.log').read_text()
replay_path = harness / 'doc/exec-status-evidence/replays/verified-status-expectations/summary.json'
replay = json.loads(replay_path.read_text())
assert replay['accepted?'] and len(replay['results']) == 3
for result in replay['results']:
    assert result['accepted?'] and result['decision'] == 'reject'
    assert result['original-bytes-unchanged?']
    assert result['actual-effects'] == result['installation-revision'] == 0
summary = {'verified_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
           'passed': True,
           'harness': {'tests': sum(g['tests'] for g in groups),
                       'assertions': sum(g['assertions'] for g in groups), 'failures': 0, 'errors': 0,
                       'namespaces': len(observed), 'groups': groups},
           'cordure': {'tests': 43, 'assertions': 198, 'failures': 0, 'errors': 0,
                       'reused_from': 'services-platform-evidence/checks',
                       'unchanged_files': core_files, 'log_sha256': digest(core_log)},
           'lint': {'errors': 0, 'warnings': 0},
           'frozen_files': len(manifest['source_sha256']),
           'regression': {'before': {'tests': 1, 'assertions': 11, 'failures': 3, 'errors': 0},
                          'after': {'tests': 1, 'assertions': 11, 'failures': 0, 'errors': 0}},
           'original_model_replay': {'passed': 3, 'total': 3, 'actual_effects': 0,
                                     'all_original_bytes_unchanged': True,
                                     'all_rejected_for_invalid_exec_status': True}}
archive = harness / 'doc/exec-status-evidence/checks'
archive.mkdir(parents=True, exist_ok=False)
for group in manifest['groups']:
    for key in ['log', 'script']:
        source = harness / group[key]
        shutil.copyfile(source, archive / source.name)
for filename in ['exec-status-tests-groups.json', 'exec-status-tests-exits.json',
                 'exec-status-lint.log', 'exec-status-before.log', 'exec-status-after.log',
                 'exec-status-final.patch', 'exec-status-freeze-checks.py']:
    shutil.copyfile(harness / 'target' / filename, archive / filename)
shutil.copyfile(core_log, archive / core_log.name)
for path in [archive / 'summary.json', harness / 'target/exec-status-checks.json']:
    write_new(path, summary)
evidence = archive.parent
entries = [{'path': str(p.relative_to(evidence)), 'bytes': p.stat().st_size, 'sha256': digest(p)}
           for p in sorted(evidence.rglob('*')) if p.is_file()]
write_new(evidence / 'archive-manifest.json',
          {'kind': 'exec-status-contract-regression-and-replays', 'files': entries})
for entry in entries:
    path = evidence / entry['path']
    assert path.stat().st_size == entry['bytes'] and digest(path) == entry['sha256']
print(json.dumps({k: v for k, v in summary.items() if k != 'cordure'}, indent=2))
