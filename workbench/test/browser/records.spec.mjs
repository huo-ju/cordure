import { test, expect } from '@playwright/test';
import { readFile } from 'node:fs/promises';
import { join } from 'node:path';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { createHash } from 'node:crypto';
import { createWorkbench, launchOptions } from '../../server.mjs';
import { RpcHost } from '../../rpc-client.mjs';
import { harnessFixture, waitUntil } from '../harness.mjs';

const run = promisify(execFile);
const hash = async path => createHash('sha256').update(await readFile(path)).digest('hex');

for (const legacy of [false, true]) test(`read-only browsing works for an incompatible ${legacy ? 'legacy anonymous' : 'identified'} store without executing or changing it`, async ({ page }) => {
  test.setTimeout(180_000);
  let fixture, reader, app;
  try {
    fixture = await harnessFixture();
    const content = `历史内容\r\n${'汉🙂原文\n'.repeat(1200)}末尾\n`;
    await fixture.rpc('session.run', { session: 'history', content, 'operation-id': 'seed-history' });
    await fixture.settled('seed-history');
    await fixture.rpc('session.update', { session: 'history', title: '历史工作' });
    await fixture.invoke('job_manager', { action: 'start', profile: 'quick', job_id: 'saved-job' });
    await waitUntil(async () => (await fixture.rpc('job.get', { 'job-id': 'saved-job' })).status === 'completed');
    const info = await fixture.rpc('system.info'), modelCalls = fixture.requests.length;
    await fixture.host.stop();
    const db = join(fixture.directory, 'store/harness.sqlite');
    await run('python3', ['-c', `import sqlite3,sys
db=sqlite3.connect(sys.argv[1])
db.execute('UPDATE installations SET data=replace(data,?,?)',(sys.argv[2],'old-reader-only-build'))
db.commit()
db.close()`, db, info['active-installation']['host-build-id']]);
    await expect(fixture.host.start()).rejects.toThrow();
    expect(fixture.host.diagnostics).toContain('installation/incompatible');
    if (legacy) await run('python3', ['-c', `import sqlite3,sys
db=sqlite3.connect(sys.argv[1])
db.execute("DELETE FROM meta WHERE key='store/id'")
db.execute('DROP TABLE session_metadata')
db.commit()
db.close()`, db]);
    const before = await hash(db);
    reader = new RpcHost(await launchOptions(fixture.config, 'clojure', 'records'));
    app = await createWorkbench({ host: reader });
    await reader.start();
    expect(reader.info.mode).toBe('records');
    expect(Boolean(reader.info['store/id'])).toBe(!legacy);
    await page.goto(app.url);
    await expect(page.locator('#connection-label')).toHaveText('只读浏览已连接');
    await expect(page.locator('#readonly-banner')).toBeVisible();
    await expect(page.locator('#composer')).toBeHidden();
    await expect(page.locator('#new-session')).toBeHidden();
    await expect(page.locator('[data-view=plugins]')).toBeHidden();
    await page.getByRole('button', { name: legacy ? 'history' : '历史工作', exact: true }).click();
    await expect(page.locator('#messages .message')).toHaveCount(2);
    await expect(page.locator('#rename-session')).toBeHidden();
    await page.getByRole('button', { name: '查看全文', exact: true }).last().click();
    const received = page.waitForEvent('download');
    await page.locator('#content-download').click();
    expect(await readFile(await (await received).path(), 'utf8')).toBe(`处理中。已完成：${content}`);
    await page.locator('#content-close').click();
    await page.screenshot({ path: `test-results/records-${legacy ? 'legacy' : 'desktop'}.png`, fullPage: true });
    await page.locator('[data-view=jobs]').click();
    await page.locator('#jobs .job-row').filter({ hasText: 'quick' }).click();
    await expect(page.locator('#job-output')).toContainText('background-ready');
    await expect(page.locator('#start-job')).toBeHidden();
    await expect(page.locator('#cancel-job')).toBeHidden();
    await page.locator('[data-view=system]').click();
    const archiveFile = page.waitForEvent('download');
    await page.locator('#export-session').click();
    const archive = JSON.parse(await readFile(await (await archiveFile).path(), 'utf8'));
    const rpcArchive = await reader.request({ jsonrpc: '2.0', id: 'export-proof', method: 'session.export', params: { session: 'history' } });
    expect(archive).toEqual(rpcArchive.result);
    const denied = await fetch(`${app.origin}/api/rpc`, { method: 'POST', headers: { Authorization: `Bearer ${app.token}`, 'Content-Type': 'application/json' },
      body: JSON.stringify({ jsonrpc: '2.0', id: 'denied', method: 'session.run', params: { session: 'history', content: 'must not run', 'operation-id': 'forbidden' } }) });
    expect(denied.status).toBe(403);
    await page.locator('#stop-host').click();
    await expect(page.locator('#connection-label')).toHaveText('已停止');
    await page.locator('#start-host').click();
    await expect(page.locator('#connection-label')).toHaveText('只读浏览已连接');
    await page.setViewportSize({ width: 390, height: 844 });
    await page.screenshot({ path: `test-results/records-${legacy ? 'legacy-' : ''}mobile.png`, fullPage: true });
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
    await reader.stop();
    expect(fixture.requests.length).toBe(modelCalls);
    expect(fixture.serviceCalls()).toBe(0);
    expect(await hash(db)).toBe(before);
  } finally { if (app) await app.close(); else if (reader) await reader.stop(); if (fixture) await fixture.close(); }
});
