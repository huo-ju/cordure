import http from 'node:http';
import { readFile, realpath, access } from 'node:fs/promises';
import { constants } from 'node:fs';
import { dirname, resolve, delimiter } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { randomBytes, timingSafeEqual } from 'node:crypto';
import { RpcHost, HostError, MAX_FRAME_BYTES } from './rpc-client.mjs';

const directory = dirname(fileURLToPath(import.meta.url));
const assets = new Map([
  ['/', ['index.html', 'text/html; charset=utf-8']],
  ['/app.mjs', ['app.mjs', 'text/javascript; charset=utf-8']],
  ['/drafts.mjs', ['drafts.mjs', 'text/javascript; charset=utf-8']],
  ['/content-viewer.mjs', ['content-viewer.mjs', 'text/javascript; charset=utf-8']],
  ['/style.css', ['style.css', 'text/css; charset=utf-8']],
]);
const readMethods = new Set([
  'system.info', 'runtime.inspect', 'platform.info',
  'session.list', 'session.get', 'session.events', 'session.transcript', 'session.message', 'session.pending', 'session.export',
  'operation.get', 'operation.list', 'job.get', 'job.list', 'job.output', 'job.artifact', 'job.output-content', 'job.artifact-content',
]);

function headers(response) {
  response.setHeader('Cache-Control', 'no-store');
  response.setHeader('X-Content-Type-Options', 'nosniff');
  response.setHeader('Referrer-Policy', 'no-referrer');
  response.setHeader('Content-Security-Policy', "default-src 'self'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'self' data:; frame-ancestors 'none'; base-uri 'none'; form-action 'self'");
}

function json(response, status, value) {
  if (response.destroyed || response.writableEnded) return;
  response.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8' });
  response.end(JSON.stringify(value));
}

async function body(request) {
  const parts = [];
  let size = 0;
  for await (const chunk of request) {
    size += chunk.length;
    if (size > MAX_FRAME_BYTES) throw new HostError('request/too-large', 'The request exceeds 16 MiB.');
    parts.push(chunk);
  }
  try { return JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(Buffer.concat(parts))); }
  catch { throw new HostError('request/json', 'Send a valid UTF-8 JSON object.'); }
}

export async function executable(name) {
  const candidates = name.includes('/') ? [resolve(name)] : (process.env.PATH ?? '').split(delimiter).map(part => resolve(part, name));
  for (const candidate of candidates) {
    try { await access(candidate, constants.X_OK); return await realpath(candidate); } catch {}
  }
  throw new HostError('launch/executable', `Executable not found: ${name}`);
}

export async function launchOptions(config, clojure = 'clojure', mode = 'execute') {
  if (!['execute', 'records'].includes(mode)) throw new HostError('launch/mode', 'Mode must be execute or records.');
  const configuration = await realpath(resolve(config));
  await access(configuration, constants.R_OK);
  const command = await executable(clojure);
  return { command: [command, '-M:run', '-m', 'ca.jhuo.harness.rpc', configuration, ...(mode === 'records' ? ['records'] : [])], cwd: resolve(directory, '../harness'), mode };
}

export async function createWorkbench({ host, port = 0, token = randomBytes(32).toString('base64url'), maxClients = 32 }) {
  const clients = new Set();
  const secret = Buffer.from(`Bearer ${token}`);
  let origin;
  let closing = false;
  const records = () => host.status().mode === 'records' || host.status().info?.mode === 'records';
  function authorized(request) {
    const provided = Buffer.from(request.headers.authorization ?? '');
    return provided.length === secret.length && timingSafeEqual(provided, secret);
  }
  function requireStore(request) {
    const status = host.status();
    if (status.state !== 'running') throw new HostError('host/unavailable', 'The host is not running.');
    const current = status.info?.['store/id'];
    if (!current) throw new HostError('request/store-unavailable', 'The host has not supplied a data-directory identity.');
    if (!request.headers['x-cordure-store']) throw new HostError('request/store-required', 'This request requires the current data-directory identity.');
    if (request.headers['x-cordure-store'] !== current) {
      throw new HostError('request/store-mismatch', 'This request belongs to another data directory. Reconnect to its original workbench before retrying.');
    }
  }
  function sendEvent(response, event, value) {
    if (response.destroyed) { clients.delete(response); return; }
    // A slow tab loses only its observation connection. The stdio pipe is always
    // drained; durable events and operation receipts can be fetched on reconnect.
    if (response.writableLength > 1024 * 1024 || !response.write(`event: ${event}\ndata: ${JSON.stringify(value)}\n\n`)) {
      clients.delete(response);
      response.destroy();
    }
  }
  const broadcast = (event, value) => { for (const response of clients) sendEvent(response, event, value); };
  const onNotification = value => broadcast('rpc', value);
  const onStatus = value => broadcast('host', value);
  host.on('notification', onNotification);
  host.on('status', onStatus);

  const server = http.createServer(async (request, response) => {
    headers(response);
    try {
      if (request.headers.host !== new URL(origin).host || (request.headers.origin && request.headers.origin !== origin)) {
        return json(response, 403, { error: { code: 'request/origin', message: 'This workbench accepts same-origin local requests only.' } });
      }
      const url = new URL(request.url, origin);
      if (request.method === 'GET' && assets.has(url.pathname)) {
        const [file, type] = assets.get(url.pathname);
        const data = await readFile(resolve(directory, 'public', file));
        response.writeHead(200, { 'Content-Type': type });
        return response.end(data);
      }
      if (!url.pathname.startsWith('/api/')) return json(response, 404, { error: { message: 'Not found.' } });
      if (!authorized(request)) return json(response, 401, { error: { code: 'request/auth', message: 'Open the connection link printed by the workbench.' } });
      if (closing) return json(response, 503, { error: { code: 'host/closing', message: 'The workbench is closing.' } });
      if (request.method === 'GET' && url.pathname === '/api/host') return json(response, 200, host.status());
      if (request.method === 'GET' && url.pathname === '/api/events') {
        if (clients.size >= maxClients) return json(response, 503, { error: { code: 'client/capacity', message: 'Too many connected pages.' } });
        response.writeHead(200, { 'Content-Type': 'text/event-stream; charset=utf-8', Connection: 'keep-alive' });
        response.flushHeaders();
        clients.add(response);
        response.on('error', () => clients.delete(response));
        response.on('close', () => clients.delete(response));
        sendEvent(response, 'host', host.status());
        return;
      }
      if (request.method !== 'POST' || request.headers['content-type']?.split(';')[0].trim() !== 'application/json') {
        return json(response, 415, { error: { code: 'request/type', message: 'Use POST with application/json.' } });
      }
      const value = await body(request);
      if (url.pathname === '/api/rpc') {
        if (!value || Array.isArray(value) || value.jsonrpc !== '2.0' || typeof value.method !== 'string'
            || !Object.hasOwn(value, 'id') || !(value.id === null || ['string', 'number'].includes(typeof value.id))
            || (value.params !== undefined && (!value.params || typeof value.params !== 'object' || Array.isArray(value.params)))) {
          return json(response, 400, { error: { code: 'request/rpc', message: 'A single JSON-RPC request with named parameters and an id is required.' } });
        }
        if (value.method === 'system.shutdown') return json(response, 400, { error: { message: 'Use the host stop action.' } });
        if (records() && (!readMethods.has(value.method) || ['runtime.inspect', 'platform.info'].includes(value.method)
            || (value.method === 'session.export' && Object.hasOwn(value.params || {}, 'path')))) {
          return json(response, 403, { error: { code: 'request/records-mode', message: 'This workbench is read-only. Execution and changes require a separately started execute host.' } });
        }
        if (!readMethods.has(value.method) || (value.method === 'session.export' && Object.hasOwn(value.params || {}, 'path'))) requireStore(request);
        if (['session.run', 'session.resume', 'tool.invoke'].includes(value.method) && !value.params?.['operation-id']) {
          return json(response, 400, { error: { message: 'Execution requests require a stable operation-id.' } });
        }
        if (value.method === 'session.enqueue' && !value.params?.['input-id']) {
          return json(response, 400, { error: { message: 'Queued input requires a stable input-id.' } });
        }
        return json(response, 200, await host.request(value));
      }
      if (url.pathname === '/api/host/start') return json(response, 200, await host.start());
      if (url.pathname === '/api/host/stop') {
        if (records()) {
          if (!host.status().generation || request.headers['x-cordure-host'] !== host.status().generation) {
            return json(response, 409, { error: { code: 'request/host-mismatch', message: 'Reconnect to the current read-only host before closing it.' } });
          }
        } else requireStore(request);
        return json(response, 200, await host.stop());
      }
      return json(response, 404, { error: { message: 'Not found.' } });
    } catch (error) {
      const status = error.code === 'request/too-large' ? 413 : error.code?.startsWith('request/store-') ? 409 : error.code?.startsWith('request/') ? 400 : 503;
      json(response, status, { error: { code: error.code ?? 'workbench/error', message: error.message } });
    }
  });
  server.requestTimeout = 30_000;
  server.headersTimeout = 15_000;
  await new Promise((resolve, reject) => { server.once('error', reject); server.listen(port, '127.0.0.1', resolve); });
  origin = `http://127.0.0.1:${server.address().port}`;
  const heartbeat = setInterval(() => broadcast('heartbeat', { time: Date.now() }), 15_000);
  heartbeat.unref();
  return {
    origin, token, url: `${origin}/#connect=${token}`, host, server,
    async close() {
      if (closing) return;
      closing = true;
      clearInterval(heartbeat);
      host.off('notification', onNotification);
      host.off('status', onStatus);
      for (const response of clients) response.destroy();
      clients.clear();
      const closed = new Promise(resolve => server.close(resolve));
      await host.stop();
      server.closeAllConnections();
      await closed;
    },
  };
}

async function main(args) {
  const options = { port: 8765, clojure: 'clojure', mode: 'execute' };
  for (let index = 0; index < args.length; index++) {
    const argument = args[index];
    if (argument === '--check') options.check = true;
    else if (['--config', '--port', '--clojure', '--mode'].includes(argument) && args[index + 1]) options[argument.slice(2)] = args[++index];
    else throw new Error('Usage: node workbench/server.mjs --config CONFIG [--mode execute|records] [--port PORT] [--clojure PATH] [--check]');
  }
  if (!options.config) throw new Error('Provide --config with a Harness EDN configuration file.');
  options.port = Number(options.port);
  if (!Number.isInteger(options.port) || options.port < 0 || options.port > 65535) throw new Error('Port must be an integer from 0 to 65535.');
  const launch = await launchOptions(options.config, options.clojure, options.mode);
  if (options.check) {
    console.log(JSON.stringify({ status: 'launch-ready', node: process.version, ...launch,
      note: 'The config file and launcher are readable. Harness validates configuration and isolation when the host starts; this check does not open a store.' }, null, 2));
    return;
  }
  const host = new RpcHost(launch);
  const workbench = await createWorkbench({ host, port: options.port });
  console.log(`Cordure Workbench (${options.mode})\n${workbench.url}\nThe connection key stays on this machine. Ctrl+C stops and settles the host.`);
  let stopping = false;
  const close = async () => {
    if (stopping) return;
    stopping = true;
    console.log('Stopping the host; waiting for accepted work to settle…');
    await workbench.close();
  };
  process.on('SIGINT', close);
  process.on('SIGTERM', close);
  try { await host.start(); }
  catch (error) { console.error(`${error.code}: ${error.message}\n${host.diagnostics}`); }
}

if (process.argv[1] && import.meta.url === pathToFileURL(resolve(process.argv[1])).href) {
  main(process.argv.slice(2)).catch(error => { console.error(error.message); process.exitCode = 1; });
}
