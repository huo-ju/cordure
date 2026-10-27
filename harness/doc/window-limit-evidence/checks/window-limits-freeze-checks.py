#!/usr/bin/env python3
"""Verify all completed checks and seal the unchanged-candidate comparison."""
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


def write_new(path, value):
    with path.open('x') as out:
        json.dump(value, out, indent=2, ensure_ascii=False)
        out.write('\n')


manifest = json.loads((harness / 'target/window-limits-tests-groups.json').read_text())
exits = json.loads((harness / 'target/window-limits-tests-exits.json').read_text())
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
    matches = re.findall(r'Ran (\d+) tests containing (\d+) assertions\.\s+(\d+) failures, (\d+) errors\.', log)
    assert len(matches) == 1, group['group']
    tests, assertions, failures, errors = map(int, matches[0])
    assert failures == errors == 0
    groups.append({'group': group['group'], 'tests': tests, 'assertions': assertions,
                   'failures': failures, 'errors': errors, 'exit_code': exits[group['group']]})
expected = [re.search(r'\(ns\s+([\w.-]+)', p.read_text())[1]
            for directory in ['test', 'integration']
            for p in (harness / directory).rglob('*_test.clj')]
assert len(observed) == len(set(observed)) == manifest['namespaces']
assert sorted(observed) == sorted(expected)
previous_dir = harness / 'doc/services-platform-evidence/checks'
previous = json.loads((previous_dir / 'services-platform-tests-final.json').read_text())
core_files = {p: value for p, value in manifest['source_sha256'].items() if p.startswith('cordure/')}
assert core_files and all(previous['source_sha256'][p] == value for p, value in core_files.items())
core_log = previous_dir / 'services-platform-cordure-ci.log'
assert 'Ran 43 tests containing 198 assertions.\n0 failures, 0 errors.' in core_log.read_text()
assert 'errors: 0, warnings: 0' in (harness / 'target/window-limits-lint.log').read_text()
for phase, failures, code in [('before', 37, 1), ('after', 0, 0)]:
    log = (harness / f'target/window-limits-{phase}.log').read_text()
    assert f'Ran 3 tests containing 66 assertions.\n{failures} failures, 0 errors.' in log
    assert json.loads((harness / f'target/window-limits-{phase}.json').read_text())['exit_code'] == code
    replay = json.loads((harness / f'target/window-limits-replay-{phase}/summary.json').read_text())
    assert replay['accepted?'] and len(replay['results']) == 2
    assert json.loads((harness / f'target/window-limits-replay-{phase}-exit.json').read_text())['exit_code'] == 0
    for result in replay['results']:
        assert result['accepted?'] and result['original-bytes-unchanged?']
        assert result['actual-effects'] == result['installation-revision'] == 0
        assert result['window-limit-rejected?'] == (phase == 'after')
        assert result['decision'] == ('accept' if phase == 'before' and result['case'] == 'write-corrected' else 'reject')
requalification = json.loads((harness / 'target/window-limits-positive/rejection.json').read_text())
assert requalification['acceptance-passed?'] is False
assert requalification['outcome'] == 'rejected-before-installation'
assert requalification['original-bytes-unchanged?']
assert requalification['actual-effects'] == requalification['installation-revision'] == 0
assert json.loads((harness / 'target/window-limits-positive-install-grade-exit.json').read_text())['exit_code'] == 1
summary = {'verified_at': datetime.datetime.now(datetime.timezone.utc).isoformat(), 'passed': True,
           'harness': {'tests': sum(g['tests'] for g in groups), 'assertions': sum(g['assertions'] for g in groups),
                       'failures': 0, 'errors': 0, 'namespaces': len(observed), 'groups': groups},
           'cordure': {'tests': 43, 'assertions': 198, 'failures': 0, 'errors': 0,
                       'reused_from': 'services-platform-evidence/checks',
                       'unchanged_files': core_files, 'log_sha256': digest(core_log)},
           'lint': {'errors': 0, 'warnings': 0}, 'frozen_files': len(manifest['source_sha256']),
           'regression': {'before': {'tests': 3, 'assertions': 66, 'failures': 37, 'errors': 0},
                          'after': {'tests': 3, 'assertions': 66, 'failures': 0, 'errors': 0}},
           'original_model_replay': {'candidates': 2, 'comparisons': 4, 'actual_effects': 0,
                                     'all_original_bytes_unchanged': True,
                                     'old_host_accepted_write_corrected_candidate': True,
                                     'new_host_rejected_both_for_window_limit': True},
           'supplementary_old_candidate_requalification': {
               'acceptance_passed': False, 'outcome': requalification['outcome'],
               'reason': 'An old author trace still declares exec.status=completed.',
               'actual_effects': 0, 'independent_cases_run': 0,
               'source_sha256': requalification['source-sha256']}}
evidence = harness / 'doc/window-limit-evidence'
checks = evidence / 'checks'
checks.mkdir(parents=True, exist_ok=False)
for group in manifest['groups']:
    for key in ['log', 'script']:
        source = harness / group[key]
        shutil.copyfile(source, checks / source.name)
for name in ['window-limits-tests-groups.json', 'window-limits-tests-exits.json', 'window-limits-lint.log',
             'window-limits-before.log', 'window-limits-before.json', 'window-limits-after.log', 'window-limits-after.json',
             'window-limits-final.patch', 'window-limits-freeze-checks.py']:
    shutil.copyfile(harness / 'target' / name, checks / name)
shutil.copyfile(core_log, checks / core_log.name)
for phase in ['before', 'after']:
    root = harness / f'target/window-limits-replay-{phase}'
    archive = evidence / 'replays' / phase
    archive.mkdir(parents=True)
    for name in ['summary.edn', 'summary.json']:
        shutil.copyfile(root / name, archive / name)
    for case in ['initial', 'write-corrected']:
        (archive / case).mkdir()
        shutil.copytree(root / case / 'input', archive / case / 'input')
        for name in ['evaluation.edn', 'events.edn']:
            shutil.copyfile(root / case / name, archive / case / name)
    for name in ['window-limits-replay.clj', f'window-limits-replay-{phase}.log', f'window-limits-replay-{phase}-exit.json']:
        shutil.copyfile(harness / 'target' / name, archive / name)
rejected_archive = evidence / 'old-candidate-requalification'
rejected_archive.mkdir()
rejected_root = harness / 'target/window-limits-positive'
shutil.copytree(rejected_root / 'input', rejected_archive / 'input')
for name in ['candidate.edn', 'events.edn', 'rejection.edn', 'rejection.json']:
    shutil.copyfile(rejected_root / name, rejected_archive / name)
for name in ['window-limits-positive.clj', 'window-limits-positive-rejection.clj',
             'window-limits-positive-install-grade.log', 'window-limits-positive-install-grade-exit.json']:
    shutil.copyfile(harness / 'target' / name, rejected_archive / name)
for path in [checks / 'summary.json', harness / 'target/window-limits-checks.json']:
    write_new(path, summary)
entries = [{'path': str(path.relative_to(evidence)), 'bytes': path.stat().st_size, 'sha256': digest(path)}
           for path in sorted(evidence.rglob('*')) if path.is_file()]
write_new(evidence / 'archive-manifest.json', {'kind': 'window-limit-contract-regression-and-replays', 'files': entries})
for entry in entries:
    path = evidence / entry['path']
    assert path.stat().st_size == entry['bytes'] and digest(path) == entry['sha256']
print(json.dumps({k: v for k, v in summary.items() if k != 'cordure'}, indent=2))
