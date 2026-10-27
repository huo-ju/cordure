#!/usr/bin/env python3
"""Verify all successful namespace groups, source identities and retained failures."""
import datetime
import hashlib
import json
from pathlib import Path
import re
import shutil

harness = Path(__file__).resolve().parents[1]
repository = harness.parent
manifest = json.loads((harness / 'target/services-platform-tests-final.json').read_text())
baseline = json.loads((harness / 'target/services-platform-tests-groups.json').read_text())
exits = json.loads((harness / 'target/services-platform-tests-exits.json').read_text())
assert exits['successful'] == {'a': 0, 'b': 0, 'c': 0, 'd': 0}, exits
assert exits['core'] == 0
for relative, expected in manifest['source_sha256'].items():
    assert hashlib.sha256((repository / relative).read_bytes()).hexdigest() == expected, relative
changed = {p for p, digest in baseline['source_sha256'].items() if manifest['source_sha256'][p] != digest}
assert changed <= {'harness/integration/ca/jhuo/harness/identity_integration_test.clj',
                   'harness/integration/ca/jhuo/harness/platform_integration_test.clj',
                   'harness/src/ca/jhuo/harness/jobs.clj'}, changed
assert set(baseline['source_sha256']) == set(manifest['source_sha256'])
assert all(manifest['source_sha256'][p] == digest for p, digest in baseline['source_sha256'].items()
           if p.startswith('cordure/'))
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
                   'failures': failures, 'errors': errors, 'exit_code': 0})
expected_namespaces = []
for directory in ['test', 'integration']:
    for path in (harness / directory).rglob('*_test.clj'):
        expected_namespaces.append(re.search(r'\(ns\s+([\w.-]+)', path.read_text())[1])
assert len(observed) == len(set(observed)) == manifest['namespaces']
assert sorted(observed) == sorted(expected_namespaces)
core_log = harness / 'target/services-platform-cordure-ci.log'
assert 'Ran 43 tests containing 198 assertions.\n0 failures, 0 errors.' in core_log.read_text()
lint_log = harness / 'target/services-platform-lint-final.log'
assert 'errors: 0, warnings: 0' in lint_log.read_text()
summary = {'verified_at': datetime.datetime.now(datetime.timezone.utc).isoformat(), 'passed': True,
           'harness': {'tests': sum(g['tests'] for g in groups),
                       'assertions': sum(g['assertions'] for g in groups), 'failures': 0, 'errors': 0,
                       'namespaces': len(observed), 'groups': groups},
           'cordure': {'tests': 43, 'assertions': 198, 'failures': 0, 'errors': 0,
                       'ci_exit_code': 0, 'log_sha256': hashlib.sha256(core_log.read_bytes()).hexdigest()},
           'lint': {'errors': 0, 'warnings': 0}, 'frozen_files': len(manifest['source_sha256']),
           'rerun_reason': 'All Harness groups rerun after job log-limit and resume-settlement fixes; identity fixture includes dependencies.',
           'changed_between_groups': sorted(changed), 'retained_initial_exits': exits['initial']}
archive = harness / 'doc/services-platform-evidence/checks'
archive.mkdir(parents=True, exist_ok=False)
paths = {harness / g[k] for m in [baseline, manifest] for g in m['groups'] for k in ['log', 'script']}
paths.update((harness / 'target').glob('platform-*.log'))
paths.update(harness / 'target' / name for name in [
    'services-platform-tests-groups.json', 'services-platform-tests-final.json',
    'services-platform-tests-exits.json', 'services-platform-lint.log',
    'services-platform-lint-final.log', 'services-platform-cordure-ci.log',
    'services-platform-freeze-checks.py', 'services-platform-final-fixes.patch', 'jobs-boundary-probe.clj'])
for source in sorted(paths):
    shutil.copyfile(source, archive / source.name)
for path in [archive / 'summary.json', harness / 'target/services-platform-checks.json']:
    with path.open('x') as output:
        json.dump(summary, output, indent=2)
        output.write('\n')
entries = [{'path': p.name, 'bytes': p.stat().st_size, 'sha256': hashlib.sha256(p.read_bytes()).hexdigest()}
           for p in sorted(archive.iterdir()) if p.is_file()]
with (archive / 'archive-manifest.json').open('x') as output:
    json.dump({'kind': 'services-platform-checks-manifest', 'files': entries}, output, indent=2)
    output.write('\n')
print(json.dumps(summary, indent=2))
