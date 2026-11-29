import { test, expect } from '@playwright/test';
import { readFile } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import { createWorkbench } from '../../server.mjs';
import { ControlledHost } from '../controlled-host.mjs';

const full = `  开头\r\n${'汉🙂\n'.repeat(7500)}<img src=x onerror=window.injected=true>\r\n最后一行\n`;
const artifact = `第一行\r\n${'这是封存的内容🙂'.repeat(11000)}\r\n${'继续下一行\n'.repeat(300)}`;
const sha = text => createHash('sha256').update(text).digest('hex');
function chunk(text, p) {
  const points = [...text], offset = p.offset || 0, end = Math.min(points.length, offset + (p.limit || 8192));
  return { text: points.slice(offset, end).join(''), offset, total: points.length, sha256: sha(text), 'next-offset': end < points.length ? end : null };
}
let host, app;
test.beforeEach(async () => {
  host = new ControlledHost();
  host.responders.set('session.transcript', p => ({
    'event/seq': 2, total: 2, metadata: { title: p.session }, state: { phase: 'idle' }, pending: [],
    entries: [{ index: 0, role: 'user', text: '另一条消息', 'truncated?': false },
      { index: 1, role: 'assistant', text: [...full].slice(0, 4096).join(''), 'truncated?': true }],
  }));
  host.responders.set('session.message', p => chunk(p.index === 1 ? full : '另一条消息', p));
  host.jobs = [{ 'job/id': 'child', profile: '生成报告', 'session/id': 'session-000', kind: 'agent', attempt: 1, status: 'completed', result: { files: [{ path: 'nested/report.txt', sha256: sha(artifact) }] } }];
  host.responders.set('job.artifact-content', p => chunk(artifact, p));
  host.responders.set('job.output-content', p => chunk(full, p));
  app = await createWorkbench({ host });
});
test.afterEach(async () => { await app.close(); });
async function open(page) {
  await page.goto(app.url);
  await page.getByRole('button', { name: 'Session 0', exact: true }).click();
  await expect(page.locator('#messages .message')).toHaveCount(2);
}
async function download(page, expected) {
  const received = page.waitForEvent('download');
  await page.locator('#content-download').click();
  const file = await received;
  expect(await readFile(await file.path(), 'utf8')).toBe(expected);
  return file;
}

test('full message pages, copy and download preserve Unicode and newlines on desktop and mobile', async ({ page, context }) => {
  await context.grantPermissions(['clipboard-read', 'clipboard-write']);
  await open(page);
  await page.getByRole('button', { name: '查看全文', exact: true }).click();
  await expect(page.locator('#content-body')).toHaveText([...full].slice(0, 8192).join(''));
  await page.locator('#content-next').click();
  await expect(page.locator('#content-body')).toHaveText([...full].slice(8192, 16384).join(''));
  await page.locator('#content-previous').click();
  await expect(page.locator('#content-status')).toContainText('字符 1–8192');
  await page.screenshot({ path: 'test-results/content-desktop.png', fullPage: true });
  await page.locator('#content-copy').click();
  await expect(page.locator('#content-status')).toHaveText('已复制完整内容');
  expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(full);
  const file = await download(page, full);
  expect(file.suggestedFilename()).toBe('session-000-message-2.txt');
  expect(await page.evaluate(() => window.injected)).toBeUndefined();
  await page.setViewportSize({ width: 390, height: 844 });
  await page.screenshot({ path: 'test-results/content-mobile.png', fullPage: true });
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  expect(await page.locator('#content-dialog').evaluate(el => el.scrollWidth <= el.clientWidth)).toBe(true);
  await page.keyboard.press('Escape');
  await expect(page.locator('#content-dialog')).toBeHidden();
  await expect(page.getByRole('button', { name: '查看全文', exact: true })).toBeFocused();
});

test('archived files and raw job output can be paged and downloaded past the old line preview', async ({ page }) => {
  await open(page);
  await page.locator('[data-view=jobs]').click();
  const longLine = host.hold('job.output');
  longLine.error = { code: -32000, message: 'Line exceeds preview', data: { code: 'workspace/line-limit' } };
  await page.locator('#jobs .job-row').click();
  await longLine.entered; longLine.release();
  await expect(page.locator('#job-output')).toContainText('超长单行');
  await page.getByRole('button', { name: 'nested/report.txt', exact: true }).click();
  await expect(page.locator('#content-body')).toHaveText([...artifact].slice(0, 8192).join(''));
  await page.locator('#content-next').click();
  await expect(page.locator('#content-status')).toContainText('字符 8193–16384');
  const file = await download(page, artifact);
  expect(file.suggestedFilename()).toBe('nested_report.txt');
  await page.locator('#content-close').click();
  await page.locator('#view-output').click();
  await download(page, full);
});

test('clipboard denial offers a working full download without claiming copy success', async ({ page }) => {
  await open(page);
  await page.evaluate(() => Object.defineProperty(navigator, 'clipboard', { value: { writeText: async () => { throw new DOMException('Denied', 'NotAllowedError'); } } }));
  await page.getByRole('button', { name: '查看原文', exact: true }).click();
  await page.locator('#content-copy').click();
  await expect(page.locator('#content-error')).toContainText('可改用“下载全文”');
  await expect(page.locator('#content-status')).not.toHaveText('已复制完整内容');
  await download(page, '另一条消息');
  await expect(page.locator('#content-status')).toHaveText('已下载完整内容');
});

test('closing or replacing a reader discards delayed pages and cancels further download reads', async ({ page }) => {
  await open(page);
  await page.getByRole('button', { name: '查看全文', exact: true }).click();
  await expect(page.locator('#content-next')).toBeEnabled();
  const gate = host.hold('session.message', p => p.index === 1 && p.offset === 8192);
  await page.locator('#content-next').click(); await gate.entered;
  await page.locator('#content-close').click();
  await page.getByRole('button', { name: '查看原文', exact: true }).click();
  await expect(page.locator('#content-body')).toHaveText('另一条消息');
  const received = page.waitForResponse(r => r.url().endsWith('/api/rpc') && r.request().postDataJSON()?.params?.offset === 8192);
  gate.release(); await (await received).finished();
  await expect(page.locator('#content-body')).toHaveText('另一条消息');
  await page.locator('#content-close').click();
  await page.getByRole('button', { name: '查看全文', exact: true }).click();
  await expect(page.locator('#content-download')).toBeEnabled();
  let downloads = 0; page.on('download', () => downloads++);
  const collecting = host.hold('session.message', p => p.offset === 8192);
  const before = host.calls.length;
  await page.locator('#content-download').click(); await collecting.entered;
  await page.locator('#content-close').click();
  const released = page.waitForResponse(r => r.url().endsWith('/api/rpc') && r.request().postDataJSON()?.params?.offset === 8192);
  collecting.release(); await (await released).finished();
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(resolve)));
  expect(downloads).toBe(0);
  expect(host.calls.slice(before).filter(call => call.method === 'session.message').map(call => call.params.offset)).toEqual([0, 8192]);
  await expect(page.locator('#content-dialog')).toBeHidden();
});

test('a changed text digest stops a full copy and reports the error inside the reader', async ({ page }) => {
  await open(page);
  await page.getByRole('button', { name: '查看全文', exact: true }).click();
  await expect(page.locator('#content-copy')).toBeEnabled();
  await page.route('**/api/rpc', async route => {
    const request = route.request().postDataJSON();
    if (request.method !== 'session.message' || request.params.offset !== 8192) return route.continue();
    await route.fulfill({ json: { jsonrpc: '2.0', id: request.id, error: { code: -32000, message: 'Content changed', data: { code: 'content/changed' } } } });
  });
  await page.locator('#content-copy').click();
  await expect(page.locator('#content-error')).toContainText('内容已发生变化');
  await expect(page.locator('#content-retry')).toBeHidden();
  await expect(page.locator('#content-dialog')).toBeVisible();
  await expect(page.locator('#notice')).toBeHidden();
});
