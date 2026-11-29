import { test, expect } from '@playwright/test';
import { createWorkbench } from '../../server.mjs';
import { harnessFixture } from '../harness.mjs';

test('a lost request survives same-store restart and cannot cross to another real store on the same origin', async ({ page }) => {
  test.setTimeout(180_000);
  let original, replacement, app;
  try {
    original = await harnessFixture();
    replacement = await harnessFixture();
    const session = 'shared-session-name';
    for (const [fixture, title] of [[original, 'Original conversation'], [replacement, 'Replacement conversation']]) {
      await fixture.rpc('session.cancel', { session });
      await fixture.rpc('session.update', { session, title });
    }
    const originalId = (await original.rpc('system.info'))['store/id'];
    const replacementId = (await replacement.rpc('system.info'))['store/id'];
    expect(originalId).not.toBe(replacementId);
    app = await createWorkbench({ host: original.host });
    const port = Number(new URL(app.origin).port);
    await page.goto(app.url);
    await page.getByRole('button', { name: 'Original conversation', exact: true }).click();
    await expect(page.locator('#session-subtitle')).toContainText('已暂停');
    await page.evaluate(() => { window.connectionMarker = 'same-document'; });
    let dropped = 0;
    const loseResponse = async route => {
      if (route.request().postDataJSON()?.method === 'session.enqueue') {
        await route.fetch(); dropped++; await route.abort('failed');
      } else await route.continue();
    };
    await page.route('**/api/rpc', loseResponse);
    await page.locator('#message').fill('Only the original directory owns this queued input.');
    await page.locator('#input-mode').selectOption('follow-up');
    await page.locator('#send').click();
    await expect.poll(() => dropped).toBe(1);
    await expect(page.locator('#send')).toBeEnabled();
    await expect(page.locator('#uncertain')).toBeVisible();
    const saved = await page.evaluate(id => JSON.parse(sessionStorage.getItem(`cordure.${id}.pending-request`)), originalId);
    expect(saved.store).toBe(originalId);
    expect((await original.rpc('session.pending', { session })).length).toBe(1);

    await original.host.stop();
    await original.host.start();
    await expect(page.locator('#send')).toBeEnabled();
    await page.locator('#retry-pending').click();
    await expect.poll(() => dropped).toBe(2);
    await expect(page.locator('#notice')).toHaveClass(/error/);
    expect((await original.rpc('session.pending', { session })).length).toBe(1);
    expect((await original.rpc('system.info'))['store/id']).toBe(originalId);
    await page.unroute('**/api/rpc', loseResponse);

    await app.close();
    app = await createWorkbench({ host: replacement.host, port });
    await page.goto(app.url);
    await expect.poll(() => page.evaluate(() => sessionStorage.getItem('cordure.store'))).toBe(replacementId);
    expect(await page.evaluate(() => window.connectionMarker)).toBe('same-document');
    await expect(page.locator('#session-title')).toHaveText('新会话');
    await expect(page.locator('#uncertain')).toBeHidden();
    await expect(page.locator('#messages')).toBeEmpty();
    const refused = await fetch(`${app.origin}/api/rpc`, { method: 'POST', headers: {
      Authorization: `Bearer ${app.token}`, 'Content-Type': 'application/json', 'X-Cordure-Store': originalId,
    }, body: JSON.stringify({ jsonrpc: '2.0', id: 'old-request', method: saved.method, params: saved.params }) });
    expect(refused.status).toBe(409);
    expect((await refused.json()).error.code).toBe('request/store-mismatch');
    expect(await replacement.rpc('session.pending', { session })).toEqual([]);
    await page.getByRole('button', { name: 'Replacement conversation', exact: true }).click();
    await expect(page.locator('#session-title')).toHaveText('Replacement conversation');
    expect(await page.evaluate(id => JSON.parse(sessionStorage.getItem(`cordure.${id}.pending-request`)), originalId)).toEqual(saved);

    await app.close();
    await original.host.start();
    app = await createWorkbench({ host: original.host, port });
    await page.goto(app.url);
    await expect(page.locator('#session-title')).toHaveText('Original conversation');
    await expect(page.locator('#uncertain')).toBeVisible();
    await page.locator('#retry-pending').click();
    await expect(page.locator('#uncertain')).toBeHidden();
    const inputs = await original.rpc('session.pending', { session });
    expect(inputs.length).toBe(1);
    expect(inputs[0]['input/id']).toBe(saved.params['input-id']);
    expect(await page.evaluate(id => sessionStorage.getItem(`cordure.${id}.session`), replacementId)).toBe(session);
    expect(original.requests.length + replacement.requests.length).toBe(0);
  } finally {
    if (app) await app.close();
    if (original) await original.close();
    if (replacement) await replacement.close();
  }
});
