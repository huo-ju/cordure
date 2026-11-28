import { test } from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { once } from 'node:events';
import { fileURLToPath } from 'node:url';
import { RpcHost } from '../rpc-client.mjs';
import { createWorkbench } from '../server.mjs';

function fixture() {
  return new RpcHost({ command: [process.execPath, fileURLToPath(new URL('./rpc-fixture.mjs', import.meta.url))], startupTimeout: 5000, requestTimeout: 5000 });
}
function request(id, method, params = {}) { return { jsonrpc: '2.0', id, method, params }; }
async function post(app, value, extra = {}) {
  const response = await fetch(`${app.origin}/api/rpc`, { method: 'POST', headers: {
    Authorization: `Bearer ${app.token}`, 'Content-Type': 'application/json', ...extra }, body: JSON.stringify(value) });
  return { status: response.status, value: await response.json() };
}

test('one host multiplexes colliding browser request ids and out-of-order responses', async t => {
  const host = fixture();
  t.after(() => host.stop());
  await host.start();
  const observed = [];
  host.on('notification', event => observed.push(event));
  const [slow, fast] = await Promise.all([
    host.request(request('same-id', 'fixture.slow', { value: 'first\n汉字' })),
    host.request(request('same-id', 'fixture.ping', { value: 'second' })),
  ]);
  assert.equal(slow.id, 'same-id');
  assert.equal(fast.id, 'same-id');
  assert.equal(slow.result.value, 'first\n汉字');
  assert.equal(fast.result.value, 'second');
  assert.equal(slow.result.pid, fast.result.pid);
  assert.equal(observed[0].generation, host.generation);
});

test('a dead host rejects pending requests and starts again only on explicit request', async t => {
  const host = fixture();
  t.after(() => host.stop());
  await host.start();
  const generation = host.generation;
  const waiting = assert.rejects(host.request(request('wait', 'fixture.wait')), { code: 'host/exited' });
  await assert.rejects(host.request(request('exit', 'fixture.exit')), { code: 'host/exited' });
  await waiting;
  assert.equal(host.state, 'failed');
  assert.equal(host.generation, generation);
  await assert.rejects(host.request(request('retry', 'fixture.ping')), { code: 'host/unavailable' });
  await host.start();
  assert.notEqual(host.generation, generation);
  assert.ok((await host.request(request(null, 'fixture.ping'))).result.pid);
});

test('HTTP boundary requires a local origin, connection key and retry identity', async t => {
  const host = fixture();
  const app = await createWorkbench({ host });
  t.after(() => app.close());
  await host.start();
  assert.equal((await fetch(`${app.origin}/api/host`)).status, 401);
  assert.equal((await post(app, request(1, 'fixture.ping'), { Origin: 'https://foreign.example' })).status, 403);
  const rebinding = http.get(`${app.origin}/api/host`, { headers: { Host: 'foreign.example' } });
  const [rebindingResponse] = await once(rebinding, 'response');
  rebindingResponse.resume();
  assert.equal(rebindingResponse.statusCode, 403);
  assert.equal((await post(app, request(1, 'session.run', { session: 's', content: 'work' }))).status, 400);
  assert.equal((await post(app, request(1, 'session.enqueue', { session: 's', content: 'work' }))).status, 400);
  const result = await post(app, request(1, 'fixture.ping', { value: 'valid' }));
  assert.equal(result.status, 200);
  assert.equal(result.value.result.value, 'valid');
  assert.equal(result.value.id, 1);
  assert.equal((await fetch(`${app.origin}/../../package.json`)).status, 404);
});

test('closed and slow event consumers do not close the host pipe or affect another client', async t => {
  const host = fixture();
  const app = await createWorkbench({ host });
  t.after(() => app.close());
  await host.start();
  const generation = host.generation;
  const controller = new AbortController();
  const first = await fetch(`${app.origin}/api/events`, { headers: { Authorization: `Bearer ${app.token}` }, signal: controller.signal });
  assert.equal(first.status, 200);
  await first.body.getReader().read();
  controller.abort();
  const slowRequest = http.get(`${app.origin}/api/events`, { headers: { Authorization: `Bearer ${app.token}` } });
  const [slow] = await once(slowRequest, 'response');
  slow.on('error', () => {});
  t.after(() => slowRequest.destroy());
  slow.pause();
  const result = await post(app, request('stream', 'fixture.stream'));
  assert.equal(result.status, 200);
  assert.equal(host.state, 'running');
  assert.equal(host.generation, generation);
  const other = await post(app, request('other', 'fixture.ping', { value: 'still connected' }));
  assert.equal(other.value.result.pid, result.value.result.pid);
  assert.equal(other.value.result.value, 'still connected');
});
