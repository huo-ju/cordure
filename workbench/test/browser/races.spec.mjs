import { test, expect } from '@playwright/test';
import { createWorkbench } from '../../server.mjs';
import { ControlledHost } from '../controlled-host.mjs';
import { randomUUID } from 'node:crypto';

let host, app;
test.beforeEach(async () => { host = new ControlledHost(); app = await createWorkbench({ host }); });
test.afterEach(async () => { await app.close(); });

async function open(page) {
  await page.goto(app.url);
  await expect(page.locator('#send')).toBeEnabled();
  await expect(page.locator('#sessions .session-item')).toHaveCount(50);
}
const job = (page, index) => page.locator('#jobs .job-row').filter({ has: page.locator('strong', { hasText: new RegExp(`^Job ${index}$`) }) });
async function release(page, gate, method, match = () => true) {
  const response = page.waitForResponse(response => response.url().endsWith('/api/rpc')
    && response.request().postDataJSON()?.method === method && match(response.request().postDataJSON().params));
  gate.release();
  await (await response).finished();
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
}

test('loaded session and job pages survive events, automatic refresh and archive filter races in two tabs', async ({ page, context }) => {
  const second = await context.newPage();
  for (const tab of [page, second]) {
    await open(tab);
    await tab.locator('#more-sessions').click();
    await expect(tab.locator('#sessions .session-item')).toHaveCount(60);
  }
  await page.getByRole('button', { name: 'Session 59', exact: true }).click();
  await expect(page.locator('#session-title')).toHaveText('Session 59');
  host.sessions[0].title = 'Updated by another tab';
  host.settled();
  for (const tab of [page, second]) {
    await expect(tab.locator('#sessions')).toContainText('Updated by another tab');
    await expect(tab.locator('#sessions .session-item')).toHaveCount(60);
  }
  await expect(page.locator('#session-title')).toHaveText('Session 59');
  await page.locator('[data-view=jobs]').click();
  await expect(page.locator('#jobs .job-row')).toHaveCount(100);
  await page.locator('#more-jobs').click();
  await expect(page.locator('#jobs .job-row')).toHaveCount(120);
  await job(page, 119).click();
  await expect(page.locator('#job-title')).toHaveText('Job 119');
  host.jobs[119].status = 'running';
  await expect(job(page, 119).locator('.pill')).toHaveText('运行中', { timeout: 8000 });
  await expect(page.locator('#jobs .job-row')).toHaveCount(120);
  await expect(page.locator('#job-title')).toHaveText('Job 119');

  await page.locator('[data-view=chat]').click();
  host.sessions[59].archived = true;
  host.settled();
  await expect(page.locator('#sessions .session-item')).toHaveCount(59);
  const gate = host.hold('session.list', p => p['include-archived']);
  await page.locator('#show-archived').check();
  await gate.entered;
  await page.locator('#show-archived').uncheck();
  await expect(page.locator('#sessions .session-item')).toHaveCount(50);
  await release(page, gate, 'session.list', p => p['include-archived']);
  await expect(page.locator('#sessions .session-item')).toHaveCount(50);
  await page.locator('#more-sessions').click();
  await expect(page.locator('#sessions .session-item')).toHaveCount(59);
  await expect(page.locator('#sessions')).not.toContainText('Session 59');
});

test('delayed job details cannot replace a newer selection or reopen a closed detail', async ({ page }) => {
  await open(page);
  await page.locator('[data-view=jobs]').click();
  const first = host.hold('job.get', p => p['job-id'] === 'job-001');
  await job(page, 1).click();
  await first.entered;
  await job(page, 2).click();
  await expect(page.locator('#job-title')).toHaveText('Job 2');
  await expect(page.locator('#job-output')).toContainText('job-002');
  await release(page, first, 'job.get', p => p['job-id'] === 'job-001');
  await expect(page.locator('#job-title')).toHaveText('Job 2');
  await expect(page.locator('#job-output')).toContainText('job-002');
  const closing = host.hold('job.get', p => p['job-id'] === 'job-001');
  closing.error = { code: -32004, message: 'obsolete job error' };
  await job(page, 1).click();
  await closing.entered;
  await page.locator('#close-job').click();
  await release(page, closing, 'job.get', p => p['job-id'] === 'job-001');
  await expect(page.locator('#job-detail')).toBeHidden();
  await expect(page.locator('#notice')).not.toContainText('obsolete job error');
  host.settled();
  await expect(page.locator('#job-detail')).toBeHidden();
});

test('session range refresh follows database ordering across Unicode ids and a removed end anchor', async ({ page }) => {
  host.sessions = ['a', '\uE000', '\u{10000}'].flatMap(prefix => Array.from({ length: 50 }, (_, index) => ({
    'session/id': `${prefix}-${String(index).padStart(3, '0')}`, title: `${prefix} Session ${index}`, archived: false,
  })));
  await open(page);
  await page.locator('#more-sessions').click();
  await expect(page.locator('#sessions .session-item')).toHaveCount(100);
  await page.locator('#more-sessions').click();
  await expect(page.locator('#sessions .session-item')).toHaveCount(150);
  host.sessions[0].title = 'Unicode refresh complete';
  host.settled();
  await expect(page.locator('#sessions')).toContainText('Unicode refresh complete');
  await expect(page.locator('#sessions .session-item')).toHaveCount(150);
  host.sessions.pop();
  host.settled();
  await expect(page.locator('#sessions .session-item')).toHaveCount(149);
});

test('late log pages cannot overwrite the selected stream, page or job attempt', async ({ page }) => {
  await open(page);
  await page.locator('[data-view=jobs]').click();
  await job(page, 1).click();
  await expect(page.locator('#job-output')).toHaveText('job-001 stdout attempt 1 offset 1');
  const stderr = host.hold('job.output', p => p.stream === 'stderr');
  await page.locator('#job-stream').selectOption('stderr');
  await stderr.entered;
  await page.locator('#job-stream').selectOption('stdout');
  await expect(page.locator('#job-output')).toHaveText('job-001 stdout attempt 1 offset 1');
  await release(page, stderr, 'job.output', p => p.stream === 'stderr');
  await expect(page.locator('#job-output')).toHaveText('job-001 stdout attempt 1 offset 1');

  const earlier = host.hold('job.output', p => p.offset === 1);
  await page.locator('#refresh').click();
  await earlier.entered;
  await page.locator('#more-output').click();
  await expect(page.locator('#job-output')).toHaveText('job-001 stdout attempt 1 offset 201');
  await release(page, earlier, 'job.output', p => p.offset === 1);
  await expect(page.locator('#job-output')).toHaveText('job-001 stdout attempt 1 offset 201');

  const previousAttempt = host.hold('job.output', p => p.attempt === 1 && p.stream === 'stderr');
  await page.locator('#job-stream').selectOption('stderr');
  await previousAttempt.entered;
  host.jobs[1].attempt = 2;
  host.settled();
  await expect(page.locator('#job-output')).toHaveText('job-001 stderr attempt 2 offset 1');
  await release(page, previousAttempt, 'job.output', p => p.attempt === 1 && p.stream === 'stderr');
  await expect(page.locator('#job-output')).toHaveText('job-001 stderr attempt 2 offset 1');
});

test('a store change discards delayed detail responses and closes confirmations from the old store', async ({ page }) => {
  await open(page);
  await page.getByRole('button', { name: 'Session 1', exact: true }).click();
  await expect(page.locator('#session-title')).toHaveText('Session 1');
  await page.locator('[data-view=jobs]').click();
  const detail = host.hold('job.get', p => p['job-id'] === 'job-001');
  await job(page, 1).click();
  await detail.entered;
  await page.locator('#new-session').click();
  await expect(page.locator('#form-dialog')).toBeVisible();
  host.identity = 'replacement-store';
  host.generation = randomUUID();
  host.sessions = [{ 'session/id': 'replacement', title: 'Workspace B', archived: false }];
  host.jobs = [];
  host.emit('status', host.status());
  await expect(page.locator('#form-dialog')).toBeHidden();
  await expect(page.locator('#session-title')).toHaveText('新会话');
  await expect(page.locator('#job-detail')).toBeHidden();
  await release(page, detail, 'job.get');
  await expect(page.locator('#sessions')).toHaveText('Workspace B');
  await expect(page.locator('#job-detail')).toBeHidden();
  expect(await page.evaluate(() => sessionStorage.getItem('cordure.replacement-store.draft-session'))).toBeNull();
});

test('legacy unscoped requests can be inspected but never replayed', async ({ page }) => {
  const legacy = { method: 'session.enqueue', params: { session: 'old-session', content: 'belongs to an unknown old directory', 'input-id': 'old-input' } };
  await page.addInitScript(value => sessionStorage.setItem('cordure.pending-request', JSON.stringify(value)), legacy);
  await open(page);
  await expect(page.locator('#retry-pending')).toHaveText('查看旧请求');
  await page.locator('#retry-pending').click();
  await expect(page.locator('#dialog-fields')).toContainText('old-input');
  await expect(page.locator('#dialog-description')).toBeEmpty();
  await page.locator('#dialog-submit').click();
  expect(host.calls.some(call => call.method === 'session.enqueue')).toBe(false);
  expect(await page.evaluate(() => JSON.parse(sessionStorage.getItem('cordure.pending-request')))).toEqual(legacy);
});

test('a delayed info query cannot restore the running state after a stop notification', async ({ page }) => {
  await open(page);
  const info = host.hold('system.info');
  await page.locator('[data-view=system]').click();
  await info.entered;
  host.state = 'stopped';
  host.emit('status', host.status());
  await expect(page.locator('#connection-label')).toHaveText('已停止');
  await release(page, info, 'system.info');
  await expect(page.locator('#connection-label')).toHaveText('已停止');
  await expect(page.locator('#send')).toBeDisabled();
  await expect(page.locator('#stop-host')).toBeDisabled();
  await expect(page.locator('#start-host')).toBeEnabled();
});

test('refresh preserves an expanded tool result and dense stream updates retain every character', async ({ page }) => {
  let sequence = 1;
  host.responders.set('session.transcript', () => ({ 'event/seq': sequence, total: 1, state: { phase: 'idle' }, metadata: {}, pending: [],
    entries: [{ index: 0, role: 'tool', tool: 'read', text: 'persistent tool result' }] }));
  await open(page);
  await page.getByRole('button', { name: 'Session 0', exact: true }).click();
  await page.locator('#messages details summary').click();
  await page.evaluate(() => { window.openResult = document.querySelector('#messages details'); });
  const complete = page.waitForResponse(async response => response.url().endsWith('/api/rpc') && response.request().postDataJSON()?.method === 'session.transcript'
    && (await response.json()).result?.['event/seq'] === 2);
  sequence = 2; host.settled(); await (await complete).finished();
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  expect(await page.evaluate(() => window.openResult === document.querySelector('#messages details') && window.openResult.open)).toBe(true);
  const text = '文字🙂\n';
  for (let group = 0; group < 10; group++) {
    for (let index = 0; index < 20; index++) host.emit('notification', { generation: host.generation, method: 'harness.event', params: {
      'session/id': 'session-000', event: { 'event/type': 'model/delta', 'request/id': 'stream', delta: { content: text } },
    } });
    await new Promise(resolve => setTimeout(resolve, 10));
  }
  await expect(page.locator('#live-text')).toHaveText(text.repeat(200));
});
