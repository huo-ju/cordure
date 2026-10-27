#!/usr/bin/env python3
from contextlib import closing
import datetime
import hashlib
import json
from pathlib import Path
import shutil
import sqlite3
import subprocess
import sys
import time
import traceback

def now():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()

def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def write(path, data):
    with path.open('x') as out:
        json.dump(data, out, indent=2, ensure_ascii=False)
        out.write('\n')

def run():
    original, root, archive = [Path(s).resolve() for s in sys.argv[1:]]
    harness = Path.cwd()
    assert not root.exists() and not archive.exists()
    root.mkdir(parents=True)
    baseline = json.loads((harness/'target/window-limits-tests-groups.json').read_text())
    source_hashes = baseline['source_sha256']
    for relative, expected in source_hashes.items():
        source = harness.parent/relative
        assert sha(source) == expected, relative
        destination = root/'host-source'/relative
        destination.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, destination)
    for source, name in [('target/final-host-requalification.clj','runner.clj'),
                         ('target/final-host-candidate-provenance.clj','provenance.clj'),
                         ('target/window-limits-tests-groups.json','baseline-checks.json')]:
        shutil.copyfile(harness/source, root/name)
    shutil.copyfile(__file__, root/'orchestrator.py')
    write(root/'origin.json', {'started_at':now(), 'original':str(original),
          'original_sha256':{name:sha(original/name) for name in ['package.edn','plugin.clj']},
          'host_commit':subprocess.check_output(['git','rev-parse','HEAD'],text=True).strip(),
          'frozen_source_files':len(source_hashes), 'new_glm_calls':0})
    stages=[]
    def stage(label, arguments):
        command=['clojure','-M:test:integration:live',*arguments]
        started=now()
        tick=time.monotonic()
        print(json.dumps({'stage':label,'status':'started','at':started}),flush=True)
        with (root/(label+'-stdout.log')).open('x') as out:
            process=subprocess.Popen(command,stdin=subprocess.DEVNULL,stdout=out,stderr=subprocess.STDOUT)
            code=process.wait()
        status={'stage':label,'command':command,'started_at':started,'ended_at':now(),
                'elapsed_seconds':round(time.monotonic()-tick,3),'exit_code':code}
        write(root/(label+'-exit.json'),status)
        stages.append(status)
        print(json.dumps(status),flush=True)
        return code==0
    passed=stage('provenance',[str(root/'provenance.clj'),str(original),str(root/'provenance.edn')])
    for mode in ['install-grade','reuse']:
        if passed:
            passed=stage(mode,[str(root/'runner.clj'),str(original),str(root),mode])
    for relative, expected in source_hashes.items():
        assert sha(harness.parent/relative)==expected, relative
    write(root/'outcome.json',{'finished_at':now(),'passed':passed,'stages':stages,
          'new_glm_calls':0,'source_files_unchanged':True})
    archive.parent.mkdir(parents=True,exist_ok=True)
    shutil.copytree(root,archive,ignore=shutil.ignore_patterns('harness.sqlite','harness.sqlite-wal','harness.sqlite-shm','host.lock'))
    database=root/'store/harness.sqlite'
    if database.exists():
        with closing(sqlite3.connect(database.as_uri()+'?mode=ro',uri=True)) as source:
            with closing(sqlite3.connect(archive/'store/harness.sqlite')) as destination:
                source.backup(destination)
                assert destination.execute('PRAGMA integrity_check').fetchone()[0]=='ok'
                destination.execute('PRAGMA journal_mode=DELETE')
    entries=[{'path':str(p.relative_to(archive)),'bytes':p.stat().st_size,'sha256':sha(p)}
             for p in sorted(archive.rglob('*')) if p.is_file()]
    write(archive/'archive-manifest.json',{'kind':'unchanged-real-candidate-final-host-requalification',
          'sealed_at':now(),'files':entries})
    for entry in entries:
        p=archive/entry['path']
        assert p.stat().st_size==entry['bytes'] and sha(p)==entry['sha256']
    print(json.dumps({'status':'sealed','passed':passed,'files':len(entries),'archive':str(archive)}),flush=True)

try:
    run()
except Exception:
    root=Path(sys.argv[2]).resolve()
    if root.exists():
        write(root/'orchestrator-failed.json',{'at':now(),'error':traceback.format_exc()})
    raise
