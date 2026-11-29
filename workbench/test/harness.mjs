import http from 'node:http';
import { mkdtemp, mkdir, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { RpcHost } from '../rpc-client.mjs';
import { createWorkbench, launchOptions } from '../server.mjs';

const root = dirname(dirname(dirname(fileURLToPath(import.meta.url))));
export const waitUntil = async (fn, timeout = 60_000) => {
  const end = Date.now() + timeout;
  while (Date.now() < end) { const result = await fn(); if (result) return result; await new Promise(resolve => setTimeout(resolve, 100)); }
  throw new Error('Timed out waiting for the expected state.');
};

export async function harnessFixture() {
  const directory = await mkdtemp(join(tmpdir(), 'cordure-workbench-'));
  const workspace = join(directory, 'workspace');
  await mkdir(workspace);
  const requests = [], held = new Set();
  let serviceCalls = 0;
  const provider = http.createServer(async (request, response) => {
    try {
      const chunks = [];
      for await (const chunk of request) chunks.push(chunk);
      const body = JSON.parse(Buffer.concat(chunks).toString());
      if (request.url === '/mcp') {
        if (!Object.hasOwn(body, 'id')) { response.writeHead(202).end(); return; }
        let result;
        if (body.method === 'initialize') result = { protocolVersion: '2025-11-25', capabilities: { tools: {} }, serverInfo: { name: 'workbench-test', version: '1' } };
        if (body.method === 'tools/list') result = { tools: [{ name: 'echo', description: 'Echo a supplied value.', inputSchema: { type: 'object', properties: { value: { type: 'string' } }, required: ['value'], additionalProperties: false }, outputSchema: { type: 'object', properties: { value: { type: 'string' } }, required: ['value'] } }] };
        if (body.method === 'tools/call') { serviceCalls++; result = { content: [{ type: 'text', text: body.params.arguments.value }], structuredContent: { value: body.params.arguments.value } }; }
        response.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify({ jsonrpc: '2.0', id: body.id, result }));
        return;
      }
      const user = body.messages.filter(message => message.role === 'user').at(-1)?.content || '';
      requests.push({ user, body });
      const id = `model-${requests.length}`;
      let finished = false;
      const send = chunk => response.write(`data: ${JSON.stringify({ id, model: 'fixture-model', ...chunk })}\n\n`);
      const complete = () => {
        if (response.destroyed || finished) return;
        finished = true;
        const content = `已完成：${user}`;
        if (body.stream) {
          send({ choices: [{ index: 0, delta: { content }, finish_reason: null }] });
          send({ choices: [{ index: 0, delta: {}, finish_reason: 'stop' }], usage: { prompt_tokens: 1, completion_tokens: 1, total_tokens: 2 } });
          response.end('data: [DONE]\n\n');
        } else {
          response.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify({ id, model: 'fixture-model', choices: [{ index: 0, message: { role: 'assistant', content }, finish_reason: 'stop' }], usage: { prompt_tokens: 1, completion_tokens: 1, total_tokens: 2 } }));
        }
      };
      if (body.stream) {
        response.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-store' });
        send({ choices: [{ index: 0, delta: { role: 'assistant', content: '处理中。' }, finish_reason: null }] });
      }
      if (user.includes('HOLD')) { held.add(complete); response.on('close', () => held.delete(complete)); }
      else setTimeout(complete, 75);
    } catch (error) { if (!response.destroyed) response.writeHead(500).end(error.message); }
  });
  await new Promise(resolve => provider.listen(0, '127.0.0.1', resolve));
  const base = `http://127.0.0.1:${provider.address().port}`;
  const config = join(directory, 'config.edn');
  await writeFile(config, `{:directory ${JSON.stringify(join(directory, 'store'))}
 :workspace ${JSON.stringify(workspace)} :coding {}
 :provider {:kind "openai-compatible" :model "fixture-model" :base-url "${base}" :allow-http? true :stream true}
 :limits {:max-model-requests nil :max-candidates nil :task-timeout-ms nil :model-timeout-ms nil}
 :platform {:services {:declarations [{:id "echo" :type "mcp" :spec {:transport "http" :url "${base}/mcp" :allow-http? true}}] :grants {"echo" {:tools ["echo"]}}}
            :jobs {:profiles {"quick" {:argv ["/usr/bin/printf" "background-ready\\n"]}}}
            :agents {:profiles {"helper" {:instructions "Reply to the supplied task." :input-paths [] :output-paths [] :coding? false :effects []}}}}}`);
  const host = new RpcHost(await launchOptions(config));
  const app = await createWorkbench({ host });
  const rpc = async (method, params = {}) => {
    const response = await fetch(`${app.origin}/api/rpc`, { method: 'POST', headers: { Authorization: `Bearer ${app.token}`, 'Content-Type': 'application/json', 'X-Cordure-Store': host.status().info?.['store/id'] || '' }, body: JSON.stringify({ jsonrpc: '2.0', id: crypto.randomUUID(), method, params }) });
    const value = await response.json();
    if (!response.ok || value.error) throw new Error(JSON.stringify(value.error));
    return value.result;
  };
  const settled = id => waitUntil(async () => { const receipt = await rpc('operation.get', { 'operation-id': id }); return ['queued', 'running'].includes(receipt.status) ? null : receipt; });
  const invoke = async (tool, args, session = 'workbench-control') => {
    const id = crypto.randomUUID();
    await rpc('tool.invoke', { session, tool, arguments: args, 'operation-id': id });
    const receipt = await settled(id);
    if (receipt.status !== 'completed') throw new Error(JSON.stringify(receipt));
    return receipt.result.result;
  };
  try { await host.start(); }
  catch (error) { await app.close(); provider.closeAllConnections(); provider.close(); throw new Error(`${error.message}\n${host.diagnostics}`); }
  return { ...app, root, directory, workspace, config, requests, rpc, settled, invoke,
    release() { for (const complete of held) complete(); held.clear(); },
    held, serviceCalls: () => serviceCalls,
    async close() { await app.close(); provider.closeAllConnections(); await new Promise(resolve => provider.close(resolve)); },
  };
}

export async function installFixtureTool(fixture) {
  const manifest = { format: 1, 'plugin-id': 'tool/workbench-sum', kind: 'pure-tool', 'tool-name': 'workbench_sum', description: '将一组整数相加，返回可复用的计算结果。', entry: 'plugin/invoke',
    'input-schema': { type: 'object', properties: { values: { type: 'array', items: { type: 'integer' } } }, required: ['values'], additionalProperties: false },
    'output-schema': { type: 'object', properties: { total: { type: 'integer' } }, required: ['total'], additionalProperties: false },
    examples: [{ input: { values: [2, 3] }, output: { total: 5 } }] };
  const saved = await fixture.invoke('plugin_manager', { action: 'save_package', manifest, source: '(ns plugin) (defn invoke [{:keys [values]}] {:total (reduce + 0 values)})' });
  const revision = (await fixture.rpc('system.info'))['active-installation'].revision;
  const checked = await fixture.invoke('plugin_manager', { action: 'validate_package', 'package-id': saved['package-id'], 'expected-revision': revision });
  if (checked.decision !== 'accept') throw new Error(JSON.stringify(checked));
  await fixture.invoke('plugin_manager', { action: 'install_package', 'package-id': saved['package-id'], 'evaluation-id': checked.id, 'expected-revision': revision });
  return saved['package-id'];
}
