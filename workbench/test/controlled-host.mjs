import { EventEmitter } from 'node:events';
import { randomUUID } from 'node:crypto';

// Deterministic read responses for browser races. Execution and persistence are
// covered separately by the real Harness fixtures.
export class ControlledHost extends EventEmitter {
  constructor(identity = 'controlled-store') {
    super();
    this.identity = identity;
    this.generation = randomUUID();
    this.state = 'running';
    this.calls = [];
    this.gates = [];
    this.held = new Set();
    this.responders = new Map();
    this.sessions = Array.from({ length: 60 }, (_, index) => ({ 'session/id': `session-${String(index).padStart(3, '0')}`, title: `Session ${index}`, archived: false }));
    this.jobs = Array.from({ length: 120 }, (_, index) => ({ 'job/id': `job-${String(index).padStart(3, '0')}`, profile: `Job ${index}`, kind: 'command', status: 'completed', 'session/id': 'operator', attempt: 1 }));
  }
  info() { return { 'api-version': 1, 'store/id': this.identity, 'active-installation': { revision: 0 } }; }
  status() { return { state: this.state, generation: this.generation, info: this.info(), diagnostics: '' }; }
  async start() { this.state = 'running'; this.generation = randomUUID(); this.emit('status', this.status()); return this.status(); }
  async stop() { this.state = 'stopped'; for (const gate of this.held) gate.release(); this.emit('status', this.status()); return this.status(); }
  settled() {
    this.emit('notification', { generation: this.generation, method: 'harness.event', params: {
      'session/id': 'unrelated-session', event: { 'event/type': 'operation/settled', operation: { status: 'completed' } },
    } });
  }
  hold(method, match = () => true) {
    let enter, release;
    const entered = new Promise(resolve => { enter = resolve; });
    const wait = new Promise(resolve => { release = resolve; });
    const gate = { method, match, entered, enter, wait, release };
    this.gates.push(gate);
    this.held.add(gate);
    return gate;
  }
  async request(request) {
    this.calls.push(request);
    const p = request.params || {};
    let result;
    if (this.responders.has(request.method)) result = await this.responders.get(request.method)(p);
    else switch (request.method) {
      case 'system.info': result = this.info(); break;
      case 'session.list': {
        const compare = (a, b) => Buffer.compare(Buffer.from(a), Buffer.from(b));
        const all = this.sessions.filter(item => compare(item['session/id'], p.after || '') > 0 && (p['include-archived'] || !item.archived))
          .sort((a, b) => compare(a['session/id'], b['session/id']));
        const sessions = all.slice(0, p.limit || 50);
        result = { sessions, 'next-cursor': all.length > sessions.length ? sessions.at(-1)['session/id'] : null }; break;
      }
      case 'session.transcript': {
        const session = this.sessions.find(item => item['session/id'] === p.session);
        result = { 'session/id': p.session, 'event/seq': 1, total: 0, metadata: session || {}, entries: [], pending: [], state: { phase: 'idle', 'paused?': true } }; break;
      }
      case 'operation.list': result = []; break;
      case 'platform.info': result = { enabled: true, services: [], 'command-profiles': {}, 'agent-profiles': {} }; break;
      case 'job.list': {
        const start = p.after || 0, jobs = this.jobs.slice(start, start + (p.limit || 100));
        result = { jobs, 'next-cursor': start + jobs.length < this.jobs.length ? start + jobs.length : null }; break;
      }
      case 'job.get': result = this.jobs.find(job => job['job/id'] === p['job-id']); break;
      case 'job.output': result = { available: true, lines: [{ text: `${p['job-id']} ${p.stream || 'stdout'} attempt ${p.attempt || 1} offset ${p.offset || 1}` }], 'next-offset': p.offset === 201 ? null : 201 }; break;
      default: throw new Error(`Unimplemented controlled RPC: ${request.method}`);
    }
    const response = structuredClone({ jsonrpc: '2.0', id: request.id, result });
    const index = this.gates.findIndex(gate => gate.method === request.method && gate.match(p));
    if (index !== -1) {
      const [gate] = this.gates.splice(index, 1);
      gate.enter(request);
      await gate.wait;
      this.held.delete(gate);
      if (gate.error) return { jsonrpc: '2.0', id: request.id, error: gate.error };
    }
    return response;
  }
}
