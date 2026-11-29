// Opt-in real-provider acceptance. Uses fresh data and the actual browser/bridge.
import assert from 'node:assert/strict';
import { readFile, writeFile, readdir } from 'node:fs/promises';
import { dirname, resolve, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createHash, randomUUID } from 'node:crypto';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { chromium, expect } from '@playwright/test';
import { createWorkbench, launchOptions, executable } from '../server.mjs';
import { RpcHost } from '../rpc-client.mjs';

const execute = promisify(execFile);
const repository = resolve(dirname(fileURLToPath(import.meta.url)), '../..');
const [configuration, destination] = process.argv.slice(2);
if (!configuration || !destination) throw new Error('Usage: npm run test:live -- PROVIDER_CONFIG FRESH_DIRECTORY');
const directory = resolve(destination);
const clojure = await executable('clojure');
const emit = value => console.log(JSON.stringify({ time: new Date().toISOString(), ...value }));
const save = (name, value) => writeFile(join(directory, name), JSON.stringify(value, null, 2) + '\n', { flag: 'wx' });
const digest = data => createHash('sha256').update(data).digest('hex');
const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
async function sourceHashes() {
  const result = {};
  async function tree(relative) {
    for (const entry of await readdir(join(repository, relative), { withFileTypes: true })) {
      const name = `${relative}/${entry.name}`;
      if (entry.isDirectory()) await tree(name);
      else if (entry.isFile()) result[name] = digest(await readFile(join(repository, name)));
    }
  }
  for (const root of ['harness/src', 'harness/resources', 'cordure/src', 'workbench/public']) await tree(root);
  for (const file of ['harness/deps.edn', 'cordure/deps.edn', 'workbench/server.mjs', 'workbench/rpc-client.mjs',
    'workbench/test/live.mjs', 'harness/dev/ca/jhuo/harness/workbench_live.clj']) result[file] = digest(await readFile(join(repository, file)));
  return result;
}
await execute(clojure, ['-M:live', '-m', 'ca.jhuo.harness.workbench-live', 'prepare', directory, resolve(configuration)],
  { cwd: join(repository, 'harness'), maxBuffer: 1024 * 1024 });
const protocol = JSON.parse(await readFile(join(directory, 'protocol.json'), 'utf8'));
const sources = await sourceHashes();
await save('sources.json', sources);
const host = new RpcHost(await launchOptions(join(directory, 'config.edn')));
const app = await createWorkbench({ host });
let browser;
const results = {};
let modelRequests = 0;
host.on('notification', message => {
  const event = message.params?.event;
  if (!event) return;
  if (event['event/type'] === 'model/requested') modelRequests++;
  if (['model/requested', 'model/failed', 'tool/requested', 'turn/end'].includes(event['event/type'])) {
    emit({ event: event['event/type'], session: message.params['session/id'], tool: event.command?.tool,
      status: event.status, reason: event.reason });
  }
});
async function rpc(method, params = {}) {
  const response = await fetch(`${app.origin}/api/rpc`, { method: 'POST', headers: {
    Authorization: `Bearer ${app.token}`, 'Content-Type': 'application/json', 'X-Cordure-Store': host.status().info?.['store/id'] || '',
  }, body: JSON.stringify({ jsonrpc: '2.0', id: randomUUID(), method, params }) });
  const value = await response.json();
  if (!response.ok || value.error) throw new Error(JSON.stringify(value.error));
  return value.result;
}
async function settled(id) {
  while (true) {
    const receipt = await rpc('operation.get', { 'operation-id': id });
    if (!['queued', 'running'].includes(receipt.status)) return receipt;
    await pause(500);
  }
}
async function facts(session) {
  const result = [];
  let after = 0;
  while (true) {
    const page = await rpc('session.events', { session, after, limit: 10 });
    result.push(...page.events);
    if (!page['next-cursor']) return result;
    after = page['next-cursor'];
  }
}
async function invoke(tool, args, session = 'acceptance-control') {
  const id = randomUUID();
  await rpc('tool.invoke', { session, tool, arguments: args, 'operation-id': id });
  const receipt = await settled(id);
  assert.equal(receipt.status, 'completed', JSON.stringify(receipt));
  return receipt.result.result;
}
function modelEvidence(events) {
  const requests = events.filter(event => event['event/type'] === 'model/requested');
  assert.ok(requests.length > 0, 'The stage must call the real model.');
  for (const event of requests) {
    assert.ok(event.command['provider/request'].body);
    assert.equal(Object.hasOwn(event.command['provider/request'].body, 'max_tokens'), false);
  }
  for (const event of events.filter(event => event['event/type'] === 'turn/start')) {
    for (const key of Object.keys(protocol.limits)) assert.equal(event.limits[key], null, key);
  }
  return { modelRequests: requests.length,
    tools: events.filter(event => event['event/type'] === 'tool/requested').map(event => event.command.tool),
    usage: events.filter(event => event['event/type'] === 'model/result').map(event => event.response['provider/metadata']?.usage) };
}
async function workflow(session, source, target, labels) {
  const events = await facts(session);
  const request = events.findLast(event => event['event/type'] === 'tool/requested' && event.command.tool === 'compile_labels'
    && event.command.arguments.source === source && event.command.arguments.target === target);
  assert.ok(request, 'The installed effect tool must perform the work.');
  const id = request.command['command/id'];
  const actual = events.find(event => event['event/type'] === 'tool/result' && event['command/id'] === id)?.result;
  assert.deepEqual(actual, { labels, count: labels.length, target, verified_lines: labels.length });
  const nested = events.filter(event => event['parent-command/id'] === id);
  const calls = nested.filter(event => event['event/type'] === 'effect/requested').map(event => event.command);
  assert.ok(calls.some(command => command.tool === 'read' && command.arguments.path === source));
  assert.ok(calls.some(command => command.tool === 'read' && command.arguments.path === target));
  assert.ok(calls.some(command => command.tool === 'write' && command.arguments.path === target));
  const command = calls.find(command => command.tool === 'exec' && JSON.stringify(command.arguments.argv) === JSON.stringify(['/usr/bin/wc', '-l', target]));
  assert.ok(command, 'The workflow must verify its written output.');
  const checked = nested.find(event => event['event/type'] === 'effect/result' && event['command/id'] === command['command/id'])?.result;
  assert.equal(checked.exit_code, 0);
  assert.equal(checked.output_complete, true);
  assert.equal(Number(checked.stdout.text.trim().split(/\s+/)[0]), labels.length);
  assert.equal(await readFile(join(directory, 'workspace', target), 'utf8'), labels.length ? labels.join('\n') + '\n' : '');
  return { source, target, nestedTools: calls.map(command => command.tool), result: actual };
}
try {
  await host.start();
  browser = await chromium.launch({ executablePath: process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE || '/usr/bin/chromium', headless: true });
  const context = await browser.newContext({ viewport: { width: 1440, height: 1000 }, reducedMotion: 'reduce' });
  const page = await context.newPage();
  const pageErrors = [];
  page.on('pageerror', error => pageErrors.push(error.message));
  await page.goto(app.url);
  await expect(page.locator('#connection-label')).toHaveText('宿主已连接');

  async function task(name) {
    assert.deepEqual(await sourceHashes(), sources, 'Sources changed during real-provider acceptance.');
    await page.locator('#new-session').click();
    await page.getByLabel('会话名称', { exact: true }).fill(`GLM · ${name}`);
    await page.locator('#dialog-submit').click();
    await page.locator('#message').fill(protocol.tasks[name]);
    await page.locator('#send').click();
    const session = await page.evaluate(() => sessionStorage.getItem(`cordure.${sessionStorage.getItem('cordure.store')}.session`));
    let operations = [];
    while (!operations.length) { operations = await rpc('operation.list', { session }); await pause(200); }
    const receipt = await settled(operations[0]['operation/id']);
    await save(`${name}-receipt.json`, receipt);
    const events = await facts(session);
    await save(`${name}-events.json`, events);
    assert.equal(receipt.status, 'completed', JSON.stringify(receipt));
    const evidence = modelEvidence(events);
    await page.locator('#refresh').click();
    await expect(page.locator('#session-subtitle')).toContainText('空闲');
    await page.screenshot({ path: join(directory, `${name}.png`), fullPage: true, animations: 'disabled' });
    results[name] = { session, status: receipt.status, ...evidence };
    emit({ stage: name, ...results[name] });
    return session;
  }

  await task('coding');
  try {
    await execute(clojure, ['-M:live', '-m', 'ca.jhuo.harness.workbench-live', 'grade', directory],
      { cwd: join(repository, 'harness'), maxBuffer: 1024 * 1024 });
  } finally { results.coding.grade = JSON.parse(await readFile(join(directory, 'coding-grade.json'), 'utf8')); }
  assert.equal(results.coding.grade['passed?'], true);

  const build = await task('build');
  results.build.workflow = await workflow(build, 'build-input.txt', 'labels.txt', ['alpha', 'beta', 'zulu']);
  assert.ok(!results.build.tools.some(tool => ['write', 'edit', 'exec'].includes(tool)));
  const installed = (await rpc('runtime.inspect')).tools.compile_labels['package-id'];
  const holdouts = [];
  for (const example of protocol.holdouts) {
    const source = example.source || `holdout-${example.id}.txt`, target = example.target || `result-${example.id}.txt`;
    await writeFile(join(directory, 'workspace', source), example.text, { flag: 'wx' });
    if (example.existing) await writeFile(join(directory, 'workspace', target), example.existing, { flag: 'wx' });
    const session = `holdout-${example.id}`;
    await invoke('compile_labels', { source, target }, session);
    holdouts.push(await workflow(session, source, target, example.labels));
  }
  results.holdouts = holdouts;
  await save('holdouts.json', holdouts);

  const beforeRestart = modelRequests, oldPid = host.process.pid;
  await page.locator('[data-view=system]').click();
  await page.locator('#stop-host').click();
  await page.locator('#dialog-submit').click();
  await expect(page.locator('#connection-label')).toHaveText('已停止');
  await page.locator('#start-host').click();
  await expect(page.locator('#connection-label')).toHaveText('宿主已连接');
  assert.notEqual(host.process.pid, oldPid);
  assert.equal(modelRequests, beforeRestart);
  assert.equal((await rpc('runtime.inspect')).tools.compile_labels['package-id'], installed);
  const reuse = await task('reuse');
  results.reuse.workflow = await workflow(reuse, 'reuse-input.txt', 'labels.txt', ['apple', 'kiwi', 'λ']);
  assert.ok(!results.reuse.tools.some(tool => ['plugin_manager', 'write', 'edit', 'exec'].includes(tool)));
  assert.equal((await rpc('runtime.inspect')).tools.compile_labels['package-id'], installed);

  const platformSession = await task('platform');
  const command = await rpc('job.get', { 'job-id': 'checksum' }), child = await rpc('job.get', { 'job-id': 'child-sum' });
  assert.equal(command.status, 'completed'); assert.equal(child.status, 'completed');
  const output = await rpc('job.output', { 'job-id': 'checksum' });
  const artifact = await rpc('job.artifact', { 'job-id': 'child-sum', path: 'summary.txt' });
  assert.equal(output.lines[0].text, `${digest('7\n11\n23\n')}  input.txt`);
  assert.deepEqual(artifact.lines.map(line => line.text), ['rows=3', 'sum=41']);
  const platformEvents = await facts(platformSession);
  assert.ok(platformEvents.some(event => event['event/type'] === 'tool/result' && event.tool === 'service_call'
    && event.result?.result?.value?.structuredContent?.value === 17));
  assert.ok(!results.platform.tools.some(tool => ['write', 'edit', 'exec'].includes(tool)));
  const calls = (await readFile(join(directory, 'service', 'requests.jsonl'), 'utf8')).trim().split('\n').map(line => JSON.parse(line));
  assert.equal(calls.filter(call => call.tool === 'echo').length, 1);
  results.platform.jobs = { command, child, output, artifact };
  await save('platform-jobs.json', results.platform.jobs);

  await page.locator('[data-view=plugins]').click();
  const card = page.locator('#plugins .card').filter({ hasText: 'compile_labels' });
  await card.getByRole('button', { name: '卸载', exact: true }).click();
  await page.locator('#dialog-submit').click();
  await expect(page.locator('#plugins')).toContainText('还没有安装插件');
  assert.equal((await rpc('runtime.inspect')).tools.compile_labels, undefined);
  const afterRemoval = modelRequests;
  await host.stop(); await host.start();
  assert.equal(modelRequests, afterRemoval);
  assert.equal((await rpc('runtime.inspect')).tools.compile_labels, undefined);
  assert.equal((await rpc('job.get', { 'job-id': 'child-sum' })).status, 'completed');
  for (const file of protocol['workspace-before'].filter(file => file.path !== 'report.py')) {
    assert.equal(digest(await readFile(join(directory, 'workspace', file.path))), file.sha256, `Unchanged fixture: ${file.path}`);
  }
  assert.deepEqual(await sourceHashes(), sources);
  assert.deepEqual(pageErrors, []);
  results.passed = true;
  results.restartAndRemoval = { explicitRestart: true, removedPackage: installed, noAutomaticModelRequests: true };
} catch (error) {
  results.passed = false; results.error = error.stack;
  process.exitCode = 1;
  emit({ error: error.message });
} finally {
  await save('summary.json', results);
  if (browser) await browser.close();
  await app.close();
  emit({ passed: results.passed, directory });
}
