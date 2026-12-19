import { expect, test } from '@playwright/test';
import { chatUrl, startChatFixture } from '../perf/chat-stream.fixture';
import { scenarios, sessionId } from '../perf/chat-stream.scenarios';

test('a submitted plan recovers inline, discovers its setup and withdraws links on denial', async ({ page, context }) => {
  const fixture = await startChatFixture(context, scenarios[0]);
  const ai = `${fixture.origin}/api/v1/ai`;
  const chat = `${ai}/chat`;
  const setup = { id: 'ops_config_fixture', title: 'Linked setup', workspaceClusterId: null, parentSessionId: null };
  const original = { ...setup, id: sessionId, title: 'Synthetic chat benchmark' };
  const draft = { id: 'saved-plan', type: 'OPS_PLAN', fields: {}, businessId: 45, version: 2 };
  const writes: string[] = [];
  let evidenceAvailable = false;
  let discovered = false;
  let receiptReads = 0;
  let finishRecovery!: () => void;
  const recovery = new Promise<void>(resolve => { finishRecovery = resolve; });
  try {
    page.on('request', request => {
      if (request.url().startsWith(ai) && request.method() !== 'GET') writes.push(request.method());
    });
    await page.route(`${chat}/sessions/${sessionId}/evidence?*`, route => evidenceAvailable
      ? route.fulfill({ json: { code: 200, data: { items: [{ kind: 'FORM', value: draft }] } } })
      : route.fulfill({ status: 503, json: { code: 503 } }));
    await page.route(`${chat}/drafts/${draft.id}`, route => route.fulfill({ json: { code: 200, data: draft } }));
    await page.route(`${chat}/drafts/${draft.id}/reply`, route => route.fulfill({
      json: { code: 200, data: { status: 'COMPLETED', content: 'Owner only',
        updates: [{ id: 1, kind: 'COMPLETED', status: 'COMPLETED', content: 'Redundant update' }] } },
    }));
    await page.route(`${chat}/sessions`, route => route.fulfill({
      json: { code: 200, data: discovered ? [setup, original] : [original] },
    }));
    await page.route(`${ai}/ops/plans/submission/${draft.id}`, async route => {
      const read = ++receiptReads;
      if (read === 1) return route.fulfill({ json: { code: 200, data: {
        id: 45, actorId: 1, version: 1, submittedVersion: 1, enabled: true, monitoring: { activeRules: 0, sampledRules: 0 },
      } } });
      if (read === 3) return route.abort('failed');
      if (read === 4) await recovery;
      if (read > 4) return route.fulfill({ status: 403, json: { code: 403, errorCode: 'ACCESS_DENIED' } });
      discovered = true;
      return route.fulfill({ json: { code: 200, data: {
        id: 45, actorId: 1, version: 1, submittedVersion: 1, enabled: true,
        initializationSessionId: setup.id, configuration: { sessionId: setup.id, status: 'COMPLETED' },
        monitoring: { activeRules: 2, sampledRules: read === 2 ? 0 : 1 },
      } } });
    });

    await page.goto(fixture.origin + chatUrl);
    const message = page.locator('.workspace-assistant-message').filter({ hasText: 'Synthetic history row 2' });
    const retry = message.locator('.chat-evidence-warning button');
    await expect(retry).toBeVisible();
    evidenceAvailable = true;
    await retry.press('Enter');
    const receipt = message.locator('.business-receipt');
    await expect(receipt).toContainText('Owner only');
    await expect(receipt).not.toContainText('Redundant update');
    await expect(receipt.getByRole('button')).toHaveCount(0);
    await expect(receipt.locator('a')).toHaveCount(2);
    const entry = receipt.locator(`a[href="/ai/chat?session=${setup.id}"]`);
    await expect(entry).toBeVisible();
    await expect(receipt.locator('a').first()).toHaveAttribute('href', `/ai/chat?session=${setup.id}`);
    await expect(receipt.getByRole('button')).toHaveCount(0);
    await expect(page.locator('.workspace-session-title', { hasText: setup.title })).toHaveCount(1);
    await expect(page.locator('.workspace-session-select[aria-current="page"]')).toContainText(original.title);
    await expect(receipt.locator('.chat-evidence-warning')).toBeVisible({ timeout: 15_000 });
    await expect(receipt).not.toContainText('Owner only');
    await expect(receipt.locator('a')).toHaveCount(2);
    finishRecovery();
    await expect(receipt).toContainText('Owner only', { timeout: 10_000 });
    expect(receiptReads).toBe(4);
    await expect(receipt.getByRole('button')).toHaveCount(0);
    await expect(receipt.locator('a')).toHaveCount(0, { timeout: 15_000 });
    await expect(receipt).not.toContainText('Owner only');
    expect(receiptReads).toBe(5);
    expect(page.url()).toBe(fixture.origin + chatUrl);
    expect(writes).toEqual([]);
    expect(fixture.unexpected).toEqual([]);
  } finally {
    finishRecovery();
    await fixture.close();
  }
});
