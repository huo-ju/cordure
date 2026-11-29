import { test } from 'node:test';
import assert from 'node:assert/strict';
import http from 'node:http';
import { once } from 'node:events';
import { fileURLToPath } from 'node:url';
import { RpcHost } from '../rpc-client.mjs';
import { createWorkbench, launchOptions } from '../server.mjs';

function fixture() {
  return new RpcHost({ command: [process.execPath, fileURLToPath(new URL('./rpc-fixture.mjs', import.meta.url))], startupTimeout: 5000, requestTimeout: 5000 });
}
function request(id, method, params = {}) { return { jsonrpc: '2.0', id, method, params }; }
async function post(app, value, extra = {}, path = 'rpc') {
  const response = await fetch(`${app.origin}/api/${path}`, { method: 'POST', headers: {
    Authorization: `Bearer ${app.token}`, 'Content-Type': 'application/json', 'X-Cordure-Store': app.host.status().info?.['store/id'] || '', 'X-Cordure-Host': app.host.status().generation || '', ...extra }, body: JSON.stringify(value) });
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

test('records bridge rejects every write and uses a generation to close an anonymous legacy reader', async t => {
  const host = fixture(), app = await createWorkbench({ host });
  t.after(() => app.close());
  await host.start();
  host.mode = 'records'; host.info = { ...host.info, mode: 'records', 'store/id': null };
  const forwarded = [], original = host.request.bind(host);
  host.request = value => { forwarded.push(value.method); return original(value); };
  for (const method of ['session.run', 'session.resume', 'session.enqueue', 'session.cancel', 'session.update',
    'session.fork', 'session.import', 'tool.invoke', 'job.cancel', 'runtime.inspect', 'platform.info', 'future.write']) {
    const denied = await post(app, request(method, method, { 'operation-id': 'op', 'input-id': 'input' }));
    assert.equal(denied.status, 403, method);
    assert.equal(denied.value.error.code, 'request/records-mode');
  }
  assert.equal((await post(app, request(1, 'session.export', { session: 's', path: '/tmp/not-written' }))).status, 403);
  assert.deepEqual(forwarded, []);
  for (const method of ['session.list', 'session.transcript', 'session.message', 'session.export', 'operation.list', 'job.output-content', 'job.artifact-content']) {
    assert.equal((await post(app, request(method, method))).status, 200, method);
  }
  assert.equal((await post(app, {}, { 'X-Cordure-Host': '' }, 'host/stop')).status, 409);
  assert.equal((await post(app, {}, { 'X-Cordure-Host': 'previous-reader' }, 'host/stop')).status, 409);
  assert.equal(host.state, 'running');
  assert.equal((await post(app, {}, {}, 'host/stop')).status, 200);
  assert.equal(host.state, 'stopped');
});

test('records launch is explicit and cannot silently fall back to execution', async () => {
  const config = fileURLToPath(new URL('../config.example.edn', import.meta.url));
  const records = await launchOptions(config, process.execPath, 'records');
  assert.equal(records.mode, 'records'); assert.equal(records.command.at(-1), 'records');
  const execute = await launchOptions(config, process.execPath);
  assert.equal(execute.mode, 'execute'); assert.equal(execute.command.at(-1), config);
  await assert.rejects(launchOptions(config, process.execPath, 'other'), { code: 'launch/mode' });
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

test('HTTP writes and stop must match the running data directory before reaching the host', async t => {
  const host = fixture();
  const app = await createWorkbench({ host });
  t.after(() => app.close());
  await host.start();
  const forwarded = [], call = host.request.bind(host);
  host.request = value => { forwarded.push(value.method); return call(value); };
  const writes = ['session.run', 'session.resume', 'session.enqueue', 'session.cancel', 'session.update',
    'session.fork', 'session.import', 'tool.invoke', 'job.cancel', 'future.mutation'];
  for (const [identity, code] of [['', 'request/store-required'], ['another-store', 'request/store-mismatch']]) {
    for (const method of writes) {
      const result = await post(app, request(method, method, { 'operation-id': 'op', 'input-id': 'input' }), { 'X-Cordure-Store': identity });
      assert.equal(result.status, 409, method);
      assert.equal(result.value.error.code, code, method);
    }
    assert.equal((await post(app, request(1, 'session.export', { session: 's', path: '/tmp/export.json' }), { 'X-Cordure-Store': identity })).status, 409);
    assert.equal((await post(app, {}, { 'X-Cordure-Store': identity }, 'host/stop')).status, 409);
  }
  assert.deepEqual(forwarded, []);
  assert.equal(host.state, 'running');
  for (const method of ['system.info', 'session.list', 'session.export', 'operation.get', 'job.list', 'job.output']) {
    assert.equal((await post(app, request(method, method), { 'X-Cordure-Store': '' })).status, 200, method);
  }
  assert.equal((await post(app, request(1, 'session.update', { session: 's', title: 'same store' }))).status, 200);
  assert.equal(forwarded.at(-1), 'session.update');
  const status = host.status.bind(host);
  host.status = () => ({ ...status(), info: {} });
  assert.equal((await post(app, request(1, 'session.cancel'))).value.error.code, 'request/store-unavailable');
  host.status = status;
});
