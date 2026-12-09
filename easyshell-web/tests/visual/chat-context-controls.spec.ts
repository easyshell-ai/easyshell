import { expect, test } from '@playwright/test';
import { mockWorkspaceRuntime } from './workspace-runtime.fixtures';

for (const width of [360, 1440]) {
  test(`context controls, Plan, polling and inherited attachments at ${width}px (mock API)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 900 });
    const mock = await mockWorkspaceRuntime(page);
    let sessionId = 'parent-contract';
    let revision = 7;
    let reverted = false;
    let running = false;
    let statusReads = 0;
    const mutations: Array<{ path: string; body: unknown; key?: string }> = [];
    const messages = () => reverted ? [] : [
      { id: 21, sessionId, sourceSessionId: 'original-source', role: 'user', content: 'Inherited source question', createdAt: '',
        attachments: [{ id: 'source-file', name: 'inherited.log', mediaType: 'text/plain', sizeBytes: 16,
          sessionId: 'original-source', messageId: 21, parseStatus: 'TEXT_EXTRACTED', createdAt: '' }] },
      { id: 22, sessionId, sourceSessionId: 'original-source', role: 'assistant', content: 'Completed inherited answer', createdAt: '' },
    ];
    const context = () => ({ sessionId, revision, branchSourceSessionId: 'original-source', branchFromMessageId: 22,
      branchBoundary: 'THROUGH', canRestore: reverted, activeMessages: messages(), revertedMessages: [], externalOperationsReverted: false });
    await page.route('**/api/v1/ai/workspace/status', route => {
      statusReads++;
      return route.fulfill({ json: { code: 200, data: { serverTime: '', sessions: [{ sessionId,
        parentSessionId: null, workspaceClusterId: 71, runId: 'mock-status-run', runStatus: running ? 'RUNNING' : 'COMPLETED',
        finalized: !running, statusVersion: statusReads, active: running, activeDescendantCount: 0,
        aggregateRunStatus: running ? 'RUNNING' : 'COMPLETED' }] } } });
    });
    await page.route('**/api/v1/ai/chat/context/**', async route => {
      const path = new URL(route.request().url()).pathname;
      if (route.request().method() === 'GET') return route.fulfill({ json: { code: 200, data: context() } });
      const body = route.request().postDataJSON();
      mutations.push({ path, body, key: route.request().headers()['idempotency-key'] });
      expect(body.expectedRevision).toBe(revision);
      revision++;
      if (path.endsWith('/fork')) {
        expect(body).toMatchObject({ messageId: 22, boundary: 'THROUGH' });
        sessionId = 'forked-contract';
      } else reverted = path.endsWith('/revert');
      return route.fulfill({ json: { code: 200, data: context() } });
    });
    await page.route('**/api/v1/ai/chat/sessions/*/recovery*', route => route.fulfill({ json: {
      code: 200, data: { sessionId, recoveryScope: 'PERSISTENT', messages: messages(), run: null },
    } }));
    await page.route('**/api/v1/ai/chat/sessions/forked-contract', route => route.fulfill({ json: {
      code: 200, data: { session: { id: sessionId, title: 'Forked conversation', resourceAgentId: null }, resourceAgent: null },
    } }));
    let attachmentReads = 0;
    await page.route('**/api/v1/ai/chat/attachments/source-file', route => {
      attachmentReads++;
      return route.fulfill({ json: { code: 200, data: { id: 'source-file', name: 'inherited.log', mediaType: 'text/plain',
        sizeBytes: 16, sessionId: 'original-source', messageId: 21, parseStatus: 'TEXT_EXTRACTED', text: 'Source attachment proof', createdAt: '' } } });
    });
    const openMessageMenu = async (text: string) => {
      await page.locator('article').filter({ hasText: text })
        .getByRole('button', { name: '更多操作' }).click();
    };
    await page.goto('/ai/chat?session=parent-contract');
    await openMessageMenu('Inherited source question');
    await expect(page.getByRole('menuitem', { name: '回退到此消息之前', exact: true })).toBeEnabled();
    await page.keyboard.press('Escape');
    const composer = page.getByRole('textbox', { name: '消息输入' });
    await composer.fill('Unsent draft');
    await expect(page.getByRole('button', { name: '发送消息', exact: true })).toBeEnabled();
    const plan = page.getByRole('radio', { name: 'Plan', exact: true });
    await page.getByRole('radiogroup', { name: 'segmented control' }).getByText('Plan', { exact: true }).click();
    await expect(plan).toBeChecked();
    const executionMode = page.getByRole('group', { name: '执行模式', exact: true });
    await expect(executionMode).toHaveAccessibleDescription(/禁止执行 Shell/);
    if (width === 1440) {
      await composer.hover();
      await executionMode.getByText('Plan', { exact: true }).hover();
      await expect(page.getByRole('tooltip').filter({ hasText: /不能执行 Shell/ })).toBeVisible();
      await page.mouse.move(0, 0);
    }
    await composer.clear();
    expect(mock.state.dispatches).toBe(0);
    expect(mutations).toHaveLength(0);
    await page.getByRole('button', { name: 'inherited.log', exact: true }).click();
    await expect(page.getByText('Source attachment proof', { exact: true })).toBeVisible();
    expect(attachmentReads).toBe(1);
    await page.getByRole('dialog').locator('button.ant-modal-close').click();
    await openMessageMenu('Inherited source question');
    await page.getByRole('menuitem', { name: '回退到此消息之前', exact: true }).click();
    // Revert is immediate and inline: no confirmation dialog and no top banner.
    await expect(page.getByRole('dialog')).toHaveCount(0);
    await expect.poll(() => mutations.length).toBe(1);
    await page.getByRole('button', { name: '恢复已回退消息', exact: true }).click();
    await page.getByRole('dialog').locator('.ant-modal-footer button.ant-btn-primary').click();
    await expect(page.getByText('Completed inherited answer', { exact: true })).toBeVisible();
    await openMessageMenu('Completed inherited answer');
    await page.getByRole('menuitem', { name: '从此回复之后分支', exact: true }).click();
    await page.getByRole('dialog').locator('.ant-modal-footer button.ant-btn-primary').click();
    await expect(page).toHaveURL(/session=forked-contract/);
    expect(mutations.map(item => item.path.split('/').at(-1))).toEqual(['revert', 'restore', 'fork']);
    expect(mutations[2].key).toMatch(/^[\da-f-]{36}$/i);
    running = true;
    await openMessageMenu('Inherited source question');
    await expect(page.getByRole('menuitem', { name: '回退到此消息之前', exact: true })).toBeDisabled({ timeout: 10000 });
    await page.keyboard.press('Escape');
    await openMessageMenu('Completed inherited answer');
    await expect(page.getByRole('menuitem', { name: '从此回复之后分支', exact: true })).toBeDisabled();
    expect(statusReads).toBeGreaterThanOrEqual(2);
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true);
    expect(mock.state.dispatches).toBe(0);
  });
}
