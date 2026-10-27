#!/usr/bin/env python3
"""Continue draining a surviving JVM; never start or repeat a model task."""
import datetime
import json
import os
from pathlib import Path
import select
import sys

root = Path(sys.argv[1]).resolve()
directory = root / 'daemon-recovery-01'
original = json.loads((directory / 'process.json').read_text())
pid = original['pid']
proc = Path('/proc') / str(pid)
assert str(root).encode() in (proc / 'cmdline').read_bytes().split(b'\0')
assert os.readlink(proc / 'fd/1') == original['stdout']
stream = os.open(proc / 'fd/1', os.O_RDONLY | os.O_NONBLOCK)
process = os.pidfd_open(pid)
poll = select.poll()
poll.register(stream, select.POLLIN | select.POLLHUP)
poll.register(process, select.POLLIN)
started = datetime.datetime.now(datetime.timezone.utc).isoformat()
count = 0
stream_open = True
with (directory / 'continued-build-stdout.log').open('xb') as out:
    while True:
        ready = poll.poll(1000)
        if stream_open:
            while True:
                try:
                    chunk = os.read(stream, 65536)
                except BlockingIOError:
                    break
                if not chunk:
                    poll.unregister(stream)
                    stream_open = False
                    break
                out.write(chunk)
                out.flush()
                count += len(chunk)
        if any(fd == process for fd, _ in ready):
            break
os.close(stream)
os.close(process)
with (directory / 'collector-completed.json').open('x') as out:
    json.dump({'original_pid': pid, 'started_at': started,
               'ended_at': datetime.datetime.now(datetime.timezone.utc).isoformat(),
               'original_process_exit_observed': True, 'original_exit_code': None,
               'reason_exit_code_unavailable': 'The original monitor was interrupted; this process is not the JVM parent.',
               'recovered_stdout_bytes': count}, out, indent=2)
    out.write('\n')
