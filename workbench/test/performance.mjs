// Repeatable local frontend measurement; the deterministic host deliberately
// excludes model latency and backend capacity from the reported browser costs.
import { chromium } from '@playwright/test';
import { readFile, writeFile, mkdir } from 'node:fs/promises';
import { dirname, resolve } from 'node:path';
import { createHash } from 'node:crypto';
import { createWorkbench } from '../server.mjs';
import { ControlledHost } from './controlled-host.mjs';

const destination = resolve(process.argv[2] || '../harness/target/workbench-performance.json');
const pause = ms => new Promise(resolve => setTimeout(resolve, ms));
const raf = page => page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
const delta = (before, after) => Object.fromEntries(['TaskDuration', 'ScriptDuration', 'LayoutDuration', 'RecalcStyleDuration']
  .map(key => [key.replace('Duration', 'Ms'), +((after[key] - before[key]) * 1000).toFixed(2)]));
const browser = await chromium.launch({ executablePath: process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE || '/usr/bin/chromium', headless: true });
const browserVersion = browser.version();
const samples = [];
try {
  for (let sample = 0; sample < 3; sample++) {
    const host = new ControlledHost();
    host.sessions = Array.from({ length: 200 }, (_, index) => ({ 'session/id': `session-${String(index).padStart(3, '0')}`, title: `Session ${index}`, archived: false }));
    const messages = Array.from({ length: 800 }, (_, index) => ({ index, role: index % 5 === 0 ? 'tool' : index % 2 ? 'assistant' : 'user',
      tool: index % 5 === 0 ? 'read' : undefined, text: `消息 ${index}\n${'这是已有的会话内容，刷新时应保留阅读位置。'.repeat(8)}`, 'truncated?': false }));
    let sequence = 800;
    host.responders.set('session.transcript', p => {
      const end = p.before ?? messages.length, start = Math.max(0, end - p.limit);
      return { 'event/seq': sequence, total: messages.length, metadata: {}, state: { phase: 'idle' }, pending: [], entries: messages.slice(start, end) };
    });
    const app = await createWorkbench({ host });
    const context = await browser.newContext({ viewport: { width: 1440, height: 1000 }, reducedMotion: 'reduce' });
    try {
      const page = await context.newPage();
      const connections = [], errors = [];
      page.on('request', request => { if (request.url().endsWith('/api/events')) connections.push(Date.now()); });
      page.on('pageerror', error => errors.push(error.message));
      const cdp = await context.newCDPSession(page);
      await cdp.send('Performance.enable');
      await cdp.send('Emulation.setCPUThrottlingRate', { rate: 4 });
      const metrics = async () => Object.fromEntries((await cdp.send('Performance.getMetrics')).metrics.map(item => [item.name, item.value]));
      await page.goto(app.url);
      await page.locator('#sessions .session-item').first().click();
      await page.waitForFunction(() => document.querySelectorAll('#messages .message').length === 40);
      for (let count = 80; count <= 800; count += 40) {
        await page.locator('#older-messages').evaluate(button => button.click());
        await page.waitForFunction(count => document.querySelectorAll('#messages .message').length === count, count);
      }
      for (let count = 100; count <= 200; count += 50) {
        await page.locator('#more-sessions').click();
        await page.waitForFunction(count => document.querySelectorAll('#sessions .session-item').length === count, count);
      }
      await pause(150); await raf(page);
      await page.evaluate(() => {
        window.perfCounts = { messagesAdded: 0, messagesRemoved: 0, sessionsAdded: 0, sessionsRemoved: 0, streamUpdates: 0, longTasks: [] };
        for (const [id, prefix] of [['messages', 'messages'], ['sessions', 'sessions']]) {
          new MutationObserver(records => { for (const record of records) {
            window.perfCounts[`${prefix}Added`] += record.addedNodes.length;
            window.perfCounts[`${prefix}Removed`] += record.removedNodes.length;
          } }).observe(document.getElementById(id), { childList: true });
        }
        new MutationObserver(records => { window.perfCounts.streamUpdates += records.length; }).observe(document.getElementById('live-text'), { childList: true, characterData: true, subtree: true });
        new PerformanceObserver(list => { window.perfCounts.longTasks.push(...list.getEntries().map(entry => +entry.duration.toFixed(2))); }).observe({ type: 'longtask' });
        window.detailBefore = document.querySelector('#messages details');
        window.detailBefore.open = true;
      });
      const beforeRefresh = await metrics(), callStart = host.calls.length, refreshLatencies = [];
      for (let index = 0; index < 6; index++) {
        const title = `Updated ${sample}-${index}`;
        host.sessions[0].title = title; sequence++;
        const complete = page.waitForResponse(response => response.url().endsWith('/api/rpc') && response.request().postDataJSON()?.method === 'operation.list');
        const start = performance.now();
        // A burst of four durable notifications should coalesce to one refresh.
        for (let event = 0; event < 4; event++) host.settled();
        await (await complete).finished();
        await page.getByRole('button', { name: title, exact: true }).waitFor();
        await raf(page);
        refreshLatencies.push(+(performance.now() - start).toFixed(2));
      }
      const afterRefresh = await metrics();
      const refresh = { ...delta(beforeRefresh, afterRefresh), latenciesMs: refreshLatencies,
        rpcRequests: host.calls.length - callStart, sessionPages: host.calls.slice(callStart).filter(call => call.method === 'session.list').length,
        ...await page.evaluate(() => ({ ...window.perfCounts,
          retainedOpenTool: window.detailBefore === document.querySelector('#messages details') && window.detailBefore.open })) };
      console.log(JSON.stringify({ sample: sample + 1, refresh }));
      await page.evaluate(() => { window.perfCounts.streamUpdates = 0; window.perfCounts.longTasks = []; });
      const beforeStream = await metrics(), streamStart = performance.now(), text = '流式内容🙂\n';
      for (let group = 0; group < 30; group++) {
        for (let event = 0; event < 20; event++) host.emit('notification', { generation: host.generation, method: 'harness.event', params: {
          'session/id': 'session-000', event: { 'event/type': 'model/delta', 'request/id': 'measure-stream', delta: { content: text } },
        } });
        await pause(15);
      }
      let streamError;
      try { await page.waitForFunction(text => document.getElementById('live-text').textContent === text, text.repeat(600), { timeout: 10000 }); }
      catch (error) { streamError = error.message; }
      await raf(page);
      const afterStream = await metrics();
      const stream = { ...delta(beforeStream, afterStream), elapsedMs: +(performance.now() - streamStart).toFixed(2),
        error: streamError, connections: connections.length, pageErrors: errors,
        ...await page.evaluate(() => ({ updates: window.perfCounts.streamUpdates, longTasks: window.perfCounts.longTasks,
          receivedCharacters: document.getElementById('live-text').textContent.length, connection: document.getElementById('connection-label').textContent,
          notice: document.getElementById('notice').textContent })) };
      samples.push({ sample: sample + 1, refresh, stream, dom: await cdp.send('Memory.getDOMCounters') });
      console.log(JSON.stringify(samples.at(-1)));
      if (streamError) break;
    } finally { await context.close(); await app.close(); }
  }
} finally { await browser.close(); }
const sources = {};
for (const name of ['public/app.mjs', 'public/style.css', 'public/index.html', 'public/drafts.mjs', 'public/content-viewer.mjs', 'server.mjs', 'rpc-client.mjs', 'test/performance.mjs', 'test/controlled-host.mjs']) {
  sources[name] = createHash('sha256').update(await readFile(new URL(`../${name}`, import.meta.url))).digest('hex');
}
await mkdir(dirname(destination), { recursive: true });
await writeFile(destination, JSON.stringify({ timestamp: new Date().toISOString(), environment: { browser: `Chromium ${browserVersion}`, node: process.version, cpuThrottle: 4, viewport: '1440x1000', host: 'deterministic local fixture', sessions: 200, messages: 800, refreshBursts: 6, eventsPerBurst: 4, streamDeltas: 600 }, sources, samples }, null, 2));
console.log(`Saved ${destination}`);
