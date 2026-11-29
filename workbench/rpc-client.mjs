import { spawn } from 'node:child_process';
import { EventEmitter } from 'node:events';
import { randomUUID } from 'node:crypto';

export const MAX_FRAME_BYTES = 16 * 1024 * 1024;

export class HostError extends Error {
  constructor(code, message) { super(message); this.code = code; }
}

// One owner for one stdio host. HTTP clients never own this process or its pipe.
export class RpcHost extends EventEmitter {
  constructor({ command, cwd, mode = 'execute', env = process.env, startupTimeout = 120_000, requestTimeout = 30_000 }) {
    super();
    this.command = command;
    this.cwd = cwd;
    this.mode = mode;
    this.env = env;
    this.startupTimeout = startupTimeout;
    this.requestTimeout = requestTimeout;
    this.pending = new Map();
    this.state = 'stopped';
    this.generation = null;
    this.info = null;
    this.diagnostics = '';
  }

  status() {
    return { state: this.state, mode: this.mode, generation: this.generation, info: this.info,
      error: this.failure ?? null, diagnostics: this.diagnostics };
  }

  changed() { this.emit('status', this.status()); }

  async start() {
    if (this.state === 'running') return this.status();
    if (this.state === 'starting') return this.starting;
    if (this.stopping) await this.stopping;
    if (this.process && this.process.exitCode === null && this.process.signalCode === null) {
      throw new HostError('host/busy', 'The previous host is still shutting down.');
    }
    this.state = 'starting';
    this.failure = null;
    this.info = null;
    this.diagnostics = '';
    this.generation = randomUUID();
    const generation = this.generation;
    const child = spawn(this.command[0], this.command.slice(1), {
      cwd: this.cwd, env: this.env, shell: false, stdio: ['pipe', 'pipe', 'pipe'],
    });
    this.process = child;
    this.exited = new Promise(resolve => child.once('close', resolve));
    let readyResolve, readyReject;
    this.starting = new Promise((resolve, reject) => { readyResolve = resolve; readyReject = reject; });
    const timeout = setTimeout(() => {
      fail(new HostError('host/startup-timeout', 'The host did not become ready. Check its diagnostics.'));
      child.kill('SIGTERM');
    }, this.startupTimeout);
    let buffer = Buffer.alloc(0);
    let finished = false;
    const fail = error => {
      if (finished) return;
      finished = true;
      clearTimeout(timeout);
      this.failure = { code: error.code ?? 'host/disconnected', message: error.message };
      this.state = 'failed';
      for (const pending of this.pending.values()) { clearTimeout(pending.timer); pending.reject(error); }
      this.pending.clear();
      readyReject(error);
      this.changed();
    };
    const message = value => {
      if (!value || value.jsonrpc !== '2.0' || typeof value !== 'object' || Array.isArray(value)) {
        throw new HostError('host/protocol', 'The host returned an invalid JSON-RPC message.');
      }
      if (value.method === 'harness.ready') {
        if (this.state !== 'starting' || value.params?.['api-version'] !== 1) {
          throw new HostError('host/protocol', 'The host API version or ready message is incompatible.');
        }
        clearTimeout(timeout);
        this.info = value.params;
        this.state = 'running';
        readyResolve(this.status());
        this.changed();
      } else if (typeof value.method === 'string') {
        this.emit('notification', { generation, ...value });
      } else if (Object.hasOwn(value, 'id')) {
        const pending = this.pending.get(value.id);
        if (pending) {
          this.pending.delete(value.id);
          clearTimeout(pending.timer);
          if (pending.method === 'system.info' && value.result) this.info = value.result;
          pending.resolve({ ...value, id: pending.clientId });
        }
      } else {
        throw new HostError('host/protocol', 'The host response has no request identity.');
      }
    };
    child.stdout.on('data', chunk => {
      if (finished) return;
      try {
        buffer = buffer.length ? Buffer.concat([buffer, chunk]) : chunk;
        let end;
        while ((end = buffer.indexOf(10)) !== -1) {
          if (end > MAX_FRAME_BYTES) throw new HostError('host/frame-limit', 'The host output exceeded the frame limit.');
          const line = buffer.subarray(0, end);
          buffer = buffer.subarray(end + 1);
          message(JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(line)));
        }
        if (buffer.length > MAX_FRAME_BYTES) throw new HostError('host/frame-limit', 'The host output exceeded the frame limit.');
      } catch (error) {
        fail(error instanceof HostError ? error : new HostError('host/protocol', 'The host output is not valid UTF-8 JSON.'));
        child.stdin.end();
      }
    });
    child.stderr.setEncoding('utf8');
    child.stderr.on('data', text => { this.diagnostics = (this.diagnostics + text).slice(-8192); });
    child.stdin.on('error', error => fail(new HostError('host/disconnected', error.message)));
    child.once('error', error => fail(new HostError('host/startup', error.message)));
    child.once('close', (code, signal) => {
      if (this.generation !== generation) return;
      if (this.state === 'stopping' && code === 0) {
        finished = true;
        clearTimeout(timeout);
        this.state = 'stopped';
        readyReject(new HostError('host/stopped', 'The host was stopped.'));
        for (const pending of this.pending.values()) {
          clearTimeout(pending.timer);
          pending.reject(new HostError('host/stopped', 'The host was stopped. Query receipts after restarting.'));
        }
        this.pending.clear();
        this.changed();
      } else {
        fail(new HostError('host/exited', `The host exited (${signal ?? code}). Restart it explicitly, then inspect unfinished operations.`));
      }
    });
    this.changed();
    return this.starting;
  }

  request(request) {
    if (this.state !== 'running') return Promise.reject(new HostError('host/unavailable', 'The host is not running.'));
    if (this.pending.size >= 128 || this.process.stdin.writableLength > MAX_FRAME_BYTES) {
      return Promise.reject(new HostError('host/capacity', 'Too many outstanding requests.'));
    }
    const id = `${this.generation}/${randomUUID()}`;
    const frame = Buffer.from(JSON.stringify({ ...request, id }) + '\n');
    if (frame.length > MAX_FRAME_BYTES) return Promise.reject(new HostError('request/too-large', 'The request exceeds 16 MiB.'));
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new HostError('host/request-timeout', 'No response was received. Check the operation receipt before retrying.'));
      }, this.requestTimeout);
      this.pending.set(id, { resolve, reject, timer, clientId: request.id, method: request.method });
      this.process.stdin.write(frame, error => {
        if (error) {
          const pending = this.pending.get(id);
          if (pending) { this.pending.delete(id); clearTimeout(timer); reject(new HostError('host/disconnected', error.message)); }
        }
      });
    });
  }

  async stop() {
    if (this.stopping) return this.stopping;
    this.stopping = (async () => {
      if (this.state === 'starting') { try { await this.starting; } catch {} }
      if (this.state === 'running') {
        const shutdown = this.request({ jsonrpc: '2.0', id: 'shutdown', method: 'system.shutdown', params: {} });
        this.state = 'stopping';
        this.changed();
        try { await shutdown; } catch { this.process.stdin.end(); }
      } else if (this.process && this.process.exitCode === null && this.process.signalCode === null) {
        this.process.stdin.end();
      }
      // Let the host settle accepted work and release the store. No forced kill
      // or automatic restart can silently repeat an external effect.
      if (this.exited) await this.exited;
    })();
    try { await this.stopping; } finally { this.stopping = null; }
    return this.status();
  }
}
