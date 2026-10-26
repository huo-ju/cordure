"""Run three environment-corrected C5 repeats while preserving total concurrency 3."""
import json
import os
from pathlib import Path
import subprocess
import sys
import time

primary, root = (Path(value).resolve() for value in sys.argv[1:3])
repository = Path(__file__).resolve().parents[3]
assert (root / 'supplement.edn').is_file()
cases = ['cli-help', 'command-query', 'config-overlay', 'long-log-repair',
         'checker-lifecycle', 'continued-development']
primary_jobs = [primary / case / str(repetition) for case in cases for repetition in (1, 2, 3)]
assert all((run / 'run-start.edn').is_file() for run in primary_jobs)
environment = os.environ.copy()
rg_directory = '/home/huoju/.codex/packages/app-server-daemon/releases/0.164.0-x86_64-unknown-linux-musl/codex-path'
environment['PATH'] = rg_directory + ':/usr/local/bin:/usr/bin:/bin'
pending = [1, 2, 3]
running = {}
results = []
for repetition in pending:
    run = root / 'checker-lifecycle' / str(repetition)
    assert (run / 'sentinel.edn').is_file() and not (run / 'run-start.edn').exists()

print(json.dumps({'event': 'waiting-for-capacity', 'total_concurrency': 3}), flush=True)
while pending or running:
    for repetition, job in list(running.items()):
        code = job['process'].poll()
        if code is not None:
            job['output'].close()
            run = root / 'checker-lifecycle' / str(repetition)
            status = {'case': 'checker-lifecycle', 'repetition': repetition, 'exit': code,
                      'elapsed_seconds': round(time.time() - job['started'], 3),
                      'has_summary': (run / 'summary.edn').is_file(),
                      'launcher': 'environment-correction-01'}
            (run / 'launcher-result.json').write_text(json.dumps(status, indent=2) + '\n')
            results.append(status)
            print(json.dumps({'event': 'finish', **status}), flush=True)
            del running[repetition]
    primary_running = sum(not (run / 'summary.edn').is_file() for run in primary_jobs)
    while pending and primary_running + len(running) < 3:
        repetition = pending.pop(0)
        run = root / 'checker-lifecycle' / str(repetition)
        output = (run / 'launcher.log').open('x')
        started = time.time()
        process = subprocess.Popen(
            ['/usr/local/bin/clojure', '-M:test:integration', '-m', 'ca.jhuo.harness.capability-cohort',
             'run', str(root), 'checker-lifecycle', str(repetition)],
            cwd=repository / 'harness', env=environment, stdout=output, stderr=subprocess.STDOUT)
        running[repetition] = {'process': process, 'output': output, 'started': started}
        print(json.dumps({'event': 'start', 'case': 'checker-lifecycle', 'repetition': repetition,
                          'primary_running': primary_running, 'supplement_running': len(running)}), flush=True)
    if pending or running:
        time.sleep(10)
(root / 'launcher-results.json').write_text(json.dumps(results, indent=2) + '\n')
print(json.dumps({'event': 'all-finished', 'count': len(results)}), flush=True)
