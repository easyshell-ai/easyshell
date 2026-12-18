import { expect, test } from '@playwright/test';
import { mockWorkspaceRuntime } from './workspace-runtime.fixtures';

for (const [width, input] of [[320, 'keyboard'], [375, 'pointer'], [1440, 'pointer']] as const) {
  test(`request details via ${input} use the exact reply and withdraw on lost access at ${width}px`, async ({ page, colorScheme }) => {
    await page.setViewportSize({ width, height: 812 });
    const mock = await mockWorkspaceRuntime(page, colorScheme === 'light' ? 'light' : 'dark');
    const sessionId = 'global-contract';
    const messages = [{ id: 12, sessionId, role: 'assistant', content: 'Captured reply', createdAt: '' }];
    const steps: string[] = [];
    await page.route('**/api/v1/ai/chat/context/global-contract*', route => route.fulfill({ json: {
      code: 200, data: { sessionId, revision: 1, activeMessages: messages, revertedMessages: [] },
    } }));
    await page.route('**/api/v1/ai/chat/sessions/global-contract/recovery*', route => route.fulfill({ json: {
      code: 200, data: { sessionId, recoveryScope: 'PERSISTENT', messages, run: null },
    } }));
    await page.route('**/api/v1/ai/chat/sessions/global-contract/messages/12/requests*', route => {
      const step = new URL(route.request().url()).searchParams.get('step');
      steps.push(`${route.request().method()}:${step}`);
      if (step !== '0') return route.fulfill({ status: 403, json: { code: 403, errorCode: 'CHAT_REQUEST_UNAVAILABLE' } });
      const digest = 'a'.repeat(64);
      return route.fulfill({ json: { code: 200, data: {
        sessionId, messageId: 12, runId: 'run-1', turnId: 'turn-1', attemptNo: 1, step: 0, total: 2,
        iteration: 1, retry: 0, delivery: 'UNKNOWN', outcome: 'UNKNOWN', mode: 'PLAN', compacted: true,
        instructions: [{ content: '<script>inert_text()</script>', sources: [
          { module: 'core', id: 'assistant', version: 1, sha256: digest, visibility: 'INCLUDED' },
        ] }], inputs: [], schemaBytes: 12, bindingRevision: 2, offerDigest: digest,
        tools: [{ name: 'getTaskDetail', contractVersion: 1, sha256: digest, visibility: 'INCLUDED',
          description: 'Captured definition', inputSchema: '{"type":"object"}' }],
      } } });
    });
    await page.goto(`/ai/chat?session=${sessionId}`);
    const trigger = page.locator('article').filter({ hasText: 'Captured reply' }).getByRole('button', { name: '更多操作' });
    const item = page.getByRole('menuitem', { name: '查看执行过程' });
    if (input === 'keyboard') {
      await trigger.press('Enter');
      await expect(item).toBeVisible();
      await page.keyboard.press('Tab');
      await expect(item).toBeFocused();
    } else {
      await trigger.click();
    }
    expect(steps).toEqual([]);
    if (input === 'keyboard') await page.keyboard.press('Enter');
    else await item.click();
    const dialog = page.getByRole('dialog');
    await expect(dialog.getByText('<script>inert_text()</script>')).toBeVisible();
    if (input === 'keyboard') await expect(dialog.locator(':focus')).toHaveCount(1);
    await expect(dialog.locator('script')).toHaveCount(0);
    await expect(dialog.getByText('发送状态未知')).toBeVisible();
    await dialog.locator('summary').filter({ hasText: 'getTaskDetail' }).press('Enter');
    await expect(dialog.getByText('Captured definition')).toBeVisible();
    expect(await dialog.locator('.ant-modal-body').evaluate(el => el.scrollWidth <= el.clientWidth + 1)).toBe(true);
    await dialog.getByRole('button', { name: '下一步' }).press('Enter');
    await expect(dialog.getByText('暂无可查看的请求详情。')).toBeVisible();
    await expect(dialog.getByText('Captured definition')).toHaveCount(0);
    expect(steps).toEqual(['GET:0', 'GET:1']);
    expect(mock.requests.filter(r => r.path.endsWith('/trace'))).toEqual([]);
    expect(mock.state.dispatches).toBe(0);
  });
}
