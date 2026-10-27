#!/usr/bin/env python3
"""Seal the checked source baseline before any new real-provider request."""
import datetime
import hashlib
import json
from pathlib import Path
import re
import shutil

harness = Path(__file__).resolve().parents[1]
repository = harness.parent
manifest = json.loads((harness / 'target/platform-authoring-tests-groups.json').read_text())
exits = json.loads((harness / 'target/platform-authoring-tests-exits.json').read_text())
assert exits == {'a': 0, 'b': 0, 'c': 0, 'd': 0}, exits
for relative, expected in manifest['source_sha256'].items():
    assert hashlib.sha256((repository / relative).read_bytes()).hexdigest() == expected, relative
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
expected_namespaces = []
for directory in ['test', 'integration']:
    for path in (harness / directory).rglob('*_test.clj'):
        expected_namespaces.append(re.search(r'\(ns\s+([\w.-]+)', path.read_text())[1])
assert len(observed) == len(set(observed)) == manifest['namespaces']
assert sorted(observed) == sorted(expected_namespaces)
previous_dir = harness / 'doc/session-effects-evidence/checks-diagnostics'
previous = json.loads((previous_dir / 'session-effects-diagnostics-tests-groups.json').read_text())
core_files = {p: value for p, value in manifest['source_sha256'].items() if p.startswith('cordure/')}
assert core_files and all(previous['source_sha256'][p] == value for p, value in core_files.items())
core_log = previous_dir / 'session-effects-cordure-ci.log'
assert 'Ran 43 tests containing 198 assertions.\n0 failures, 0 errors.' in core_log.read_text()
lint_log = harness / 'target/platform-authoring-lint.log'
assert 'errors: 0, warnings: 0' in lint_log.read_text()
summary = {'verified_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
           'passed': True,
           'harness': {'tests': sum(g['tests'] for g in groups),
                       'assertions': sum(g['assertions'] for g in groups), 'failures': 0, 'errors': 0,
                       'namespaces': len(observed), 'groups': groups},
           'cordure': {'tests': 43, 'assertions': 198, 'failures': 0, 'errors': 0,
                       'reused_from': 'session-effects-evidence/checks-diagnostics',
                       'unchanged_files': core_files, 'log_sha256': hashlib.sha256(core_log.read_bytes()).hexdigest()},
           'lint': {'errors': 0, 'warnings': 0},
           'frozen_files': len(manifest['source_sha256'])}
archive = harness / 'doc/platform-authoring-evidence/checks'
archive.mkdir(parents=True, exist_ok=False)
for group in manifest['groups']:
    for key in ['log', 'script']:
        source = harness / group[key]
        shutil.copyfile(source, archive / source.name)
for filename in ['platform-authoring-tests-groups.json', 'platform-authoring-tests-exits.json',
                 'platform-authoring-lint.log', 'platform-authoring-targeted.log',
                 'platform-authoring-freeze-checks.py']:
    shutil.copyfile(harness / 'target' / filename, archive / filename)
shutil.copyfile(core_log, archive / core_log.name)
for path in [archive / 'summary.json', harness / 'target/platform-authoring-checks.json']:
    with path.open('x') as output:
        json.dump(summary, output, indent=2)
        output.write('\n')
entries = [{'path': p.name, 'bytes': p.stat().st_size, 'sha256': hashlib.sha256(p.read_bytes()).hexdigest()}
           for p in sorted(archive.iterdir()) if p.is_file()]
with (archive / 'archive-manifest.json').open('x') as output:
    json.dump({'kind': 'platform-authoring-checks-manifest', 'files': entries}, output, indent=2)
    output.write('\n')
print(json.dumps({k: v for k, v in summary.items() if k != 'cordure'}, indent=2))
