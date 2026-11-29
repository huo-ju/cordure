import { test, expect } from '@playwright/test';
import { createWorkbench } from '../../server.mjs';
import { ControlledHost } from '../controlled-host.mjs';

class DraftHost extends ControlledHost {
  constructor() { super(); this.inputs = new Map(); }
  async request(request) {
    const p = request.params;
    if (request.method === 'session.transcript' && !this.sessions.some(item => item['session/id'] === p.session)) {
      return { jsonrpc: '2.0', id: request.id, error: { code: -32004, message: 'Not found', data: { code: 'session/not-found' } } };
    }
    if (request.method === 'session.update') {
      Object.assign(this.sessions.find(item => item['session/id'] === p.session), { title: p.title });
      return { jsonrpc: '2.0', id: request.id, result: {} };
    }
    if (request.method !== 'session.enqueue') return super.request(request);
    this.calls.push(request);
    if (!this.sessions.some(item => item['session/id'] === p.session)) this.sessions.push({ 'session/id': p.session });
    this.inputs.set(p['input-id'], p);
    return { jsonrpc: '2.0', id: request.id, result: { 'input/id': p['input-id'] } };
  }
}
let host, app;
test.beforeEach(async () => { host = new DraftHost(); app = await createWorkbench({ host }); });
test.afterEach(async () => { await app.close(); });
async function open(page, session = 'Session 0') {
  await page.goto(app.url);
  await page.getByRole('button', { name: session, exact: true }).click();
  await expect(page.locator('#session-subtitle')).toContainText('已暂停');
}

test('drafts and input modes survive refresh and reopening, separated by session and store', async ({ page, context }) => {
  await open(page);
  await page.locator('#message').fill('第一份草稿 🧑🏽‍💻\n尚未发送');
  await page.locator('#input-mode').selectOption('follow-up');
  await page.getByRole('button', { name: 'Session 1', exact: true }).click();
  await expect(page.locator('#message')).toHaveValue('');
  await expect(page.locator('#input-mode')).toHaveValue('auto');
  await page.locator('#message').fill('另一会话草稿');
  await page.reload();
  await expect(page.locator('#message')).toHaveValue('另一会话草稿');
  await page.getByRole('button', { name: 'Session 0', exact: true }).click();
  await expect(page.locator('#message')).toHaveValue('第一份草稿 🧑🏽‍💻\n尚未发送');
  await expect(page.locator('#input-mode')).toHaveValue('follow-up');
  host.identity = 'another-store'; host.emit('status', host.status());
  await expect(page.locator('#session-title')).toHaveText('新会话');
  await expect(page.locator('#message')).toHaveValue('');
  await page.getByRole('button', { name: 'Session 0', exact: true }).click();
  await page.locator('#message').fill('另一目录同名会话');
  host.identity = 'controlled-store'; host.emit('status', host.status());
  await expect(page.locator('#message')).toHaveValue('第一份草稿 🧑🏽‍💻\n尚未发送');
  await page.close();
  const reopened = await context.newPage();
  await open(reopened);
  await expect(reopened.locator('#message')).toHaveValue('第一份草稿 🧑🏽‍💻\n尚未发送');
  expect(host.inputs.size).toBe(0);
});

test('unsent new conversations stay discoverable after switching and reopening the browser page', async ({ page, context }) => {
  await open(page);
  for (const [name, text] of [['待整理方案', '第一份尚未发送的任务'], ['另一份计划', '第二份尚未发送的任务']]) {
    await page.locator('#new-session').click();
    await page.getByLabel('会话名称', { exact: true }).fill(name);
    await page.locator('#dialog-submit').click();
    await page.locator('#message').fill(text);
  }
  await page.getByRole('button', { name: '草稿 · 待整理方案', exact: true }).click();
  await expect(page.locator('#message')).toHaveValue('第一份尚未发送的任务');
  await page.close();
  const reopened = await context.newPage();
  await reopened.goto(app.url);
  await reopened.getByRole('button', { name: '草稿 · 待整理方案', exact: true }).click();
  await expect(reopened.locator('#session-title')).toHaveText('待整理方案');
  await expect(reopened.locator('#message')).toHaveValue('第一份尚未发送的任务');
  await reopened.locator('#input-mode').selectOption('follow-up');
  await reopened.locator('#send').click();
  await expect(reopened.getByRole('button', { name: '草稿 · 待整理方案', exact: true })).toHaveCount(0);
  await expect(reopened.getByRole('button', { name: '草稿 · 另一份计划', exact: true })).toBeVisible();
  await expect(reopened.locator('#session-title')).toHaveText('待整理方案');
  await reopened.locator('#more-sessions').click();
  await expect(reopened.getByRole('button', { name: '待整理方案', exact: true })).toBeVisible();
  expect([...host.inputs.values()].map(p => p.content)).toEqual(['第一份尚未发送的任务']);
  await reopened.getByRole('button', { name: '草稿 · 另一份计划', exact: true }).click();
  await reopened.locator('#discard-draft').click();
  await reopened.locator('#dialog-submit').click();
  await expect(reopened.locator('#draft-section')).toBeHidden();
  await expect(reopened.locator('#message')).toHaveValue('');
  expect(host.inputs.size).toBe(1);
});

test('an accepted delayed response clears only the submitted draft revision', async ({ page }) => {
  await open(page);
  let release, accepted;
  const gate = new Promise(resolve => { release = resolve; });
  const entered = new Promise(resolve => { accepted = resolve; });
  await page.route('**/api/rpc', async route => {
    if (route.request().postDataJSON()?.method !== 'session.enqueue') return route.continue();
    const response = await route.fetch(); accepted(); await gate; await route.fulfill({ response });
  });
  await page.locator('#message').fill('原始任务');
  await page.locator('#send').click(); await entered;
  await page.locator('#message').fill('等待期间写下的新草稿');
  release();
  await expect(page.locator('#send')).toBeEnabled();
  await expect(page.locator('#message')).toHaveValue('等待期间写下的新草稿');
  await page.reload();
  await expect(page.locator('#message')).toHaveValue('等待期间写下的新草稿');
  expect([...host.inputs.values()].map(p => p.content)).toEqual(['原始任务']);
});

test('a lost response retains its draft; acknowledgement with the original id clears it once', async ({ page }) => {
  await open(page);
  await page.locator('#message').fill('需要核对的任务');
  const lose = async route => {
    if (route.request().postDataJSON()?.method !== 'session.enqueue') return route.continue();
    await route.fetch(); await route.abort('failed');
  };
  await page.route('**/api/rpc', lose);
  await page.locator('#send').click();
  await expect(page.locator('#uncertain')).toBeVisible();
  await expect(page.locator('#send')).toBeEnabled();
  await page.unroute('**/api/rpc', lose);
  await page.reload();
  await expect(page.locator('#message')).toHaveValue('需要核对的任务');
  await page.locator('#retry-pending').click();
  await expect(page.locator('#uncertain')).toBeHidden();
  await expect(page.locator('#message')).toHaveValue('');
  expect(host.inputs.size).toBe(1);
  expect(host.calls.filter(call => call.method === 'session.enqueue')).toHaveLength(2);
});

test('two tabs retain conflicting text across refresh and require an explicit draft choice', async ({ page, context }) => {
  await open(page);
  await page.locator('#message').fill('原草稿');
  const other = await context.newPage();
  await open(other);
  await expect(other.locator('#message')).toHaveValue('原草稿');
  await page.locator('#message').fill('第一标签页的修改');
  await expect(other.locator('#draft-conflict')).toBeVisible();
  await other.locator('#message').fill('第二标签页保留的文字');
  await other.reload();
  await expect(other.locator('#message')).toHaveValue('第二标签页保留的文字');
  await expect(other.locator('#send')).toBeDisabled();
  await other.locator('#keep-local-draft').click();
  await expect(other.locator('#draft-conflict')).toBeHidden();
  await expect(page.locator('#draft-conflict')).toBeVisible();
  await expect(page.locator('#message')).toHaveValue('第一标签页的修改');
  await page.setViewportSize({ width: 390, height: 844 });
  await page.screenshot({ path: 'test-results/draft-conflict-mobile.png', fullPage: true });
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
  await page.locator('#use-remote-draft').click();
  await expect(page.locator('#message')).toHaveValue('第二标签页保留的文字');
  await expect(page.locator('#send')).toBeEnabled();
  await page.locator('#discard-draft').click();
  await other.locator('#message').fill('确认清空期间，另一标签页保存的新文字');
  await page.locator('#dialog-submit').click();
  await expect(page.locator('#message')).toHaveValue('确认清空期间，另一标签页保存的新文字');
  await page.reload();
  await expect(page.locator('#message')).toHaveValue('确认清空期间，另一标签页保存的新文字');
});

test('storage failure is visible and the per-tab fallback survives refresh', async ({ page }) => {
  await page.addInitScript(() => {
    const original = Storage.prototype.setItem;
    Storage.prototype.setItem = function(key, value) {
      if (this === localStorage && key.startsWith('cordure.draft.')) throw new DOMException('Full', 'QuotaExceededError');
      return original.call(this, key, value);
    };
  });
  await open(page);
  await page.locator('#message').fill('浏览器存储已满时仍然保留的文字');
  await expect(page.locator('#draft-status')).toContainText('仅保存在此标签页');
  await page.reload();
  await expect(page.locator('#message')).toHaveValue('浏览器存储已满时仍然保留的文字');
  await expect(page.locator('#retry-draft')).toBeVisible();
});
