from concurrent.futures import ThreadPoolExecutor
import datetime
import json
import os
from pathlib import Path
import shutil
import signal
import sqlite3
import subprocess
import time

master = Path(__file__).resolve().parent
roots = [Path('/home/huoju/Work/clojure')/tree/'harness/target'/run for tree,run in [
    ('cordure-authoring-rpc','platform-authoring/glm-03'),
    ('cordure-exec-contract','exec-status-live/glm-01'),
    ('cordure-window-contract','window-limits-live/glm-01')]]
original_rg = Path('/home/huoju/.codex/packages/app-server-daemon/releases/0.164.0-x86_64-unknown-linux-musl/codex-path/rg')
assert original_rg.is_file() and os.access(original_rg, os.X_OK)

def now():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()

def write(path, value):
    with path.open('x') as out:
        json.dump(value, out, indent=2)
        out.write('\n')

def preflight(root):
    previous = root/'daemon-recovery-01'
    recovery = root/'daemon-recovery-02'
    recovery.mkdir()
    for source,name in [('acceptance-recovery-run-v2.py','resume-pipeline.py'),
                        ('acceptance-recovery-build.clj','verify-build.clj'),
                        ('acceptance-recovery-environment.clj','verify-environment.clj')]:
        shutil.copyfile(master/source, recovery/name)
    config = json.loads((previous/'pipeline-config.json').read_text())
    config.update(original_rg=str(original_rg), evidence_kind='acceptance-with-monitor-and-launch-environment-recovery')
    write(recovery/'pipeline-config.json', config)
    command=['clojure','-M:live',str(recovery/'verify-environment.clj'),str(root),
             str(recovery/'preflight-environment-verification.json')]
    environment=os.environ.copy()
    environment['PATH']=str(original_rg.parent)+os.pathsep+environment.get('PATH','')
    started=now()
    with (recovery/'preflight-environment-stdout.log').open('x') as out:
        result=subprocess.run(command,cwd=config['harness'],env=environment,stdin=subprocess.DEVNULL,
                              stdout=out,stderr=subprocess.STDOUT)
    write(recovery/'preflight-environment-exit.json',{'command':command,'started_at':started,
          'ended_at':now(),'exit_code':result.returncode})
    return {'root':str(root),'exit_code':result.returncode}

with ThreadPoolExecutor(max_workers=3) as pool:
    results=list(pool.map(preflight, roots))
for result in results:
    print(result,flush=True)
assert all(result['exit_code']==0 for result in results)

for root in roots:
    previous=root/'daemon-recovery-01'
    recovery=root/'daemon-recovery-02'
    assert not any((root/name).exists() for name in ['sessions.edn','reuse.edn','grade.edn'])
    with sqlite3.connect((root/'store/harness.sqlite').as_uri()+'?mode=ro',uri=True) as db:
        assert db.execute('SELECT DISTINCT session_id FROM events').fetchall()==[('build',)]
    monitor=json.loads((previous/'recovery-monitor-start.json').read_text())
    pid=monitor['pid']
    proc=Path('/proc')/str(pid)
    status=json.loads((root/'recovery-status.json').read_text())
    stopped=False
    if proc.exists():
        expected=[s.encode() for s in monitor['command']]
        assert (proc/'cmdline').read_bytes().split(b'\0')[:-1]==expected
        assert status['stage']=='build' and status['status']=='waiting-for-surviving-jvm'
        assert not (proc/'task'/str(pid)/'children').read_text().strip()
        os.kill(pid, signal.SIGTERM)
        for _ in range(50):
            if not proc.exists():
                break
            time.sleep(0.1)
        assert not proc.exists()
        stopped=True
    write(previous/'monitor-replaced.json', {'at':now(),'pid':pid,'waiting_monitor_stopped':stopped,
          'original_model_process_untouched':True,'previous_status':status,
          'reason':'Restore the rg path persisted before the terminal daemon update.'})
    old_failure=root/'recovery-failed.json'
    if old_failure.exists():
        assert not (previous/'recovery-failed.json').exists()
        old_failure.rename(previous/'recovery-failed.json')
    command=['python3',str(recovery/'resume-pipeline.py'),str(recovery/'pipeline-config.json')]
    with (recovery/'recovery-monitor.log').open('x') as log:
        process=subprocess.Popen(command,cwd=json.loads((recovery/'pipeline-config.json').read_text())['harness'],
                                 stdin=subprocess.DEVNULL,stdout=log,stderr=subprocess.STDOUT,start_new_session=True)
    record={'pid':process.pid,'command':command,'started_at':now()}
    write(recovery/'recovery-monitor-start.json',record)
    print(record,flush=True)
