import { expect, test, type Page } from '@playwright/test';
import { mockWorkspaceRuntime } from './workspace-runtime.fixtures';

async function openAttachmentPicker(page: Page) {
  await page.getByRole('button', { name: '添加到消息' }).click();
  const chooser = page.waitForEvent('filechooser');
  await page.getByRole('menuitem', { name: '上传附件' }).click();
  return chooser;
}

// These mocked browser contracts do not prove real provider execution or host operations.
test.describe('workspace runtime browser contracts (mock provider)', () => {
  test('recovery waterline rebuilds >512 evicted events and id-less reset using GET only', async ({ page }) => {
    const mock = await mockWorkspaceRuntime(page);
    mock.state.created = true;
    const reads: string[] = [];
    let reset = false;
    const snapshot = () => ({ runId: 'run-contract', sessionId: 'parent-contract', status: reset ? 'COMPLETED' : 'RUNNING',
      finalized: reset, recoveryScope: 'PERSISTENT', oldestSequence: reset ? 901 : 90,
      latestSequence: reset ? 1412 : 601, content: reset ? 'authoritative reset content' : 'authoritative evicted content',
      contentTruncated: false, presentationEvents: [{ type: 'THINKING', content: 'mock display projection' }],
      events: Array.from({ length: 512 }, (_, i) => ({ sequence: (reset ? 901 : 90) + i,
        event: { type: 'CONTENT', content: 'duplicate replay must not render' } })) });
    await page.route('**/api/v1/ai/chat/sessions/parent-contract/recovery*', route => {
      reads.push(route.request().method());
      return route.fulfill({ json: { code: 200, data: { sessionId: 'parent-contract', messages: [], run: snapshot() } } });
    });
    await page.route('**/api/v1/ai/chat/runs/run-contract{,/**}', async route => {
      const url = new URL(route.request().url());
      reads.push(`${route.request().method()} ${url.pathname}${url.search}`);
      if (url.pathname.endsWith('/events')) {
        expect(url.searchParams.get('after')).toBe('601');
        reset = true;
        return route.fulfill({ contentType: 'text/event-stream', body: 'event: reset\ndata: {"code":"EVENT_GAP"}\n\n' });
      }
      return route.fulfill({ json: { code: 200, data: snapshot() } });
    });
    await page.goto('/ai/chat?workspace=71&session=parent-contract');
    await expect(page.getByText('authoritative reset content', { exact: true })).toHaveCount(1);
    await expect(page.getByText('authoritative reset content', { exact: true })).toBeVisible();
    await expect(page.getByRole('button', { name: '发送消息' })).toBeVisible();
    await expect(page.getByText('duplicate replay must not render', { exact: false })).toHaveCount(0);
    expect(reads).toContain('GET /api/v1/ai/chat/runs/run-contract/events?after=601');
    expect(reads.every(read => read.startsWith('GET'))).toBe(true);
    const beforeReload = reads.length;
    await page.reload();
    await expect(page.getByText('authoritative reset content', { exact: true })).toBeVisible();
    expect(reads.slice(beforeReload)).not.toContain('GET /api/v1/ai/chat/runs/run-contract/events?after=601');
    expect(mock.requests.every(req => req.method === 'GET')).toBe(true);
    expect(mock.state.dispatches).toBe(0);
    expect(mock.unexpected).toEqual([]);
  });

  test('recovery FAILED waits for finalized then displays partial content and error with no POST', async ({ page }) => {
    const mock = await mockWorkspaceRuntime(page);
    mock.state.created = true;
    let finalized = false;
    let streams = 0;
    const snapshot = () => ({ runId: 'run-contract', sessionId: 'parent-contract', status: 'FAILED', finalized,
      recoveryScope: 'PERSISTENT', oldestSequence: 90, latestSequence: 601, content: 'failed partial browser content',
      contentTruncated: false, events: [], presentationEvents: [], errorCode: 'MODEL_STREAM_TIMEOUT', error: 'Untrusted detail' });
    await page.route('**/api/v1/ai/chat/sessions/parent-contract/recovery*', route =>
      route.fulfill({ json: { code: 200, data: { sessionId: 'parent-contract', messages: [], run: snapshot() } } }));
    await page.route('**/api/v1/ai/chat/runs/run-contract{,/**}', route => {
      expect(route.request().method()).toBe('GET');
      if (new URL(route.request().url()).pathname.endsWith('/events')) {
        streams++;
        return route.fulfill({ contentType: 'text/event-stream', body: ': heartbeat\n\n' });
      }
      return route.fulfill({ json: { code: 200, data: snapshot() } });
    });
    await page.goto('/ai/chat?workspace=71&session=parent-contract');
    await expect.poll(() => streams).toBeGreaterThan(0);
    await expect(page.getByText('failed partial browser content', { exact: true })).toBeVisible();
    await expect(page.getByRole('button', { name: '发送消息' })).toHaveCount(0);
    finalized = true;
    await expect(page.getByRole('button', { name: '发送消息' })).toBeVisible();
    await expect(page.locator('article.workspace-message')).toHaveCount(1);
    const timeout = page.getByText('等待模型响应超时。已保存的消息和工具结果仍可查看。', { exact: true });
    await expect(timeout).toBeVisible();
    await expect(page.getByText('Untrusted detail')).toHaveCount(0);
    const streamsBeforeReload = streams;
    await page.reload();
    await expect(page.getByRole('button', { name: '发送消息' })).toBeVisible();
    await expect(page.getByText('failed partial browser content', { exact: true })).toBeVisible();
    await expect(timeout).toBeVisible();
    await expect(page.getByText('Untrusted detail')).toHaveCount(0);
    expect(streams).toBe(streamsBeforeReload);
    expect(mock.requests.every(req => req.method === 'GET')).toBe(true);
    expect(mock.state.dispatches).toBe(0);
    expect(mock.unexpected).toEqual([]);
  });

  test('creates once and reload recovers the provider stream using GET only', async ({ page }) => {
    const mock = await mockWorkspaceRuntime(page);
    await page.goto('/ai/chat?workspace=71');
    await page.getByRole('textbox', { name: '消息输入' }).fill('mock run contract');
    await page.getByRole('button', { name: '发送消息' }).click();
    await expect(page.getByText('mock provider content', { exact: true })).toBeVisible();
    await expect(page).toHaveURL(/session=parent-contract/);
    expect(mock.state.dispatches).toBe(1);
    expect(mock.requests.filter(req => req.method === 'POST' && req.path === '/api/v1/ai/chat/runs')).toHaveLength(1);
    expect(mock.state.submissionKey).toMatch(/^[\da-f-]{36}$/i);

    const beforeReload = mock.requests.length;
    await page.reload();
    await expect.soft(page.getByText('mock provider content', { exact: true })).toBeVisible();
    await expect.poll(() => mock.requests.slice(beforeReload).filter(req => req.path.endsWith('/runs/run-contract')).length).toBeGreaterThan(0);
    const restored = mock.requests.slice(beforeReload);
    expect(restored.some(req => req.path.endsWith('/parent-contract/recovery'))).toBe(true);
    expect(restored.every(req => req.method === 'GET')).toBe(true);
    expect(mock.state.dispatches).toBe(1);
    expect(mock.unexpected).toEqual([]);
    expect.soft(restored.filter(req => req.path.endsWith('/run-contract/events')).length).toBeGreaterThan(0);
    expect.soft(restored.filter(req => req.path.endsWith('/runs/run-contract')).length).toBeGreaterThan(0);
  });

  test('completed first message is acknowledged and the second message gets a fresh key without reload redispatch', async ({ page }) => {
    const mock = await mockWorkspaceRuntime(page);
    await page.goto('/ai/chat');
    const input = page.getByRole('textbox', { name: '消息输入' });
    await input.fill('first independent intent');
    await page.getByRole('button', { name: '发送消息' }).click();
    await expect(page.getByText('mock provider content', { exact: true })).toBeVisible();
    await expect(page).toHaveURL(/session=parent-contract/);
    mock.state.complete = true;
    await expect(page.getByRole('button', { name: '发送消息' })).toBeVisible();
    await expect.poll(() => page.evaluate(() => sessionStorage.getItem('easyshell-chat-submission'))).toBeNull();

    await input.fill('second independent intent');
    await page.getByRole('button', { name: '发送消息' }).click();
    await expect.poll(() => mock.state.dispatches).toBe(2);
    await expect.poll(() => mock.requests.some(req => req.path.endsWith('/run-contract-2/events'))).toBe(true);
    const posts = mock.requests.filter(req => req.method === 'POST' && req.path.endsWith('/chat/runs'));
    expect(posts).toHaveLength(2);
    expect(posts[0].key).toMatch(/^[\da-f-]{36}$/i);
    expect(posts[1].key).toMatch(/^[\da-f-]{36}$/i);
    expect(posts[1].key).not.toBe(posts[0].key);
    expect(posts[1].body).toMatchObject({ sessionId: 'parent-contract', message: 'second independent intent' });
    expect(mock.requests.filter(req => req.path.endsWith('/runs/submission'))).toHaveLength(0);
    const beforeReload = mock.requests.length;
    await page.reload();
    await expect(page.getByText('mock provider content', { exact: true })).toBeVisible();
    await expect.poll(() => mock.requests.slice(beforeReload).some(req => req.path.endsWith('/run-contract-2/events'))).toBe(true);
    expect(mock.requests.slice(beforeReload).every(req => req.method === 'GET')).toBe(true);
    expect(mock.requests.filter(req => req.method === 'POST' && req.path.endsWith('/chat/runs'))).toHaveLength(2);
    expect(mock.state.dispatches).toBe(2);
    expect(mock.unexpected).toEqual([]);
  });

  test('lost new-session POST response retains the key across UNKNOWN and reload, then recovers with GET only', async ({ page }) => {
    const mock = await mockWorkspaceRuntime(page);
    mock.state.losePostResponse = true;
    mock.state.unknown = true;
    await page.goto('/ai/chat');
    await page.getByRole('textbox', { name: '消息输入' }).fill('private mock intent must not persist');
    await page.getByRole('button', { name: '发送消息' }).click();
    await expect.poll(() => mock.requests.filter(req => req.path.endsWith('/runs/submission')).length).toBe(3);
    await expect(page.getByRole('button', { name: '核对上次发送' })).toBeVisible();
    await expect(page.getByRole('textbox', { name: '消息输入' })).toHaveValue('');
    expect(new URL(page.url()).searchParams.has('session')).toBe(false);
    const key = mock.state.submissionKey;
    const stored = await page.evaluate(() => sessionStorage.getItem('easyshell-chat-submission'));
    expect(stored).toContain(key);
    expect(stored).not.toContain('private mock intent');
    expect(stored).not.toContain('stub-token');
    // Keep new drafts editable without allowing a second submission while outcome is unknown.
    await page.getByRole('textbox', { name: '消息输入' }).fill('do not create another run');
    await expect(page.getByRole('button', { name: '发送消息' })).toBeDisabled();
    mock.state.unknown = false;
    const beforeReload = mock.requests.length;
    await page.reload();
    await expect(page.getByText('mock provider content', { exact: true })).toBeVisible();
    await expect(page).toHaveURL(/session=parent-contract/);
    expect(mock.requests.slice(beforeReload).every(req => req.method === 'GET')).toBe(true);
    expect(mock.requests.filter(req => req.path.endsWith('/runs/submission')).every(req => req.key === key)).toBe(true);
    expect(mock.requests.filter(req => req.method === 'POST' && req.path.endsWith('/chat/runs'))).toHaveLength(1);
    expect(mock.state.dispatches).toBe(1);
  });

  test('child drawer is readonly, attaches with GET and stops the child run endpoint', async ({ page }) => {
    const mock = await mockWorkspaceRuntime(page);
    await page.route('**/api/v1/ai/chat/sessions/parent-contract/recovery*', route => route.fulfill({ json: {
      code: 200, data: { sessionId: 'parent-contract', recoveryScope: 'PERSISTENT', run: null, messages: [
        { id: 1, sessionId: 'parent-contract', role: 'user', content: 'delegate please', createdAt: '2026-11-18T10:00:00Z' },
        { id: 2, sessionId: 'parent-contract', role: 'assistant', content: 'delegated', createdAt: '2026-11-18T10:01:00Z', segments: [
          { kind: 'text', text: 'delegated' },
          { kind: 'tool', toolCallId: 't1', toolName: 'delegateTask', toolArgs: '{}', toolResult: '{"childSessionId":"child-contract"}' },
        ] },
      ] },
    } }));
    await page.goto('/ai/chat?workspace=71&session=parent-contract');
    await page.getByRole('group', { name: '子任务' }).getByRole('button', { name: /契约-security/ }).click();
    await expect(page.getByRole('heading', { name: '契约子任务' })).toBeVisible();
    await expect(page.getByText('mock child provider content', { exact: true })).toBeVisible();
    await expect(page.getByRole('textbox')).toHaveCount(0);
    await expect(page.getByText('子 Agent 会话只读，请在主会话中调整任务。')).toBeVisible();
    await expect.poll(() => mock.requests.filter(req => req.path.endsWith('/child-run-contract/events')).length).toBeGreaterThan(0);
    await page.getByRole('button', { name: '停止子任务', exact: true }).click();
    await expect.poll(() => mock.state.stoppedChild).toBe(true);
    expect(mock.requests.filter(req => req.method !== 'GET').map(req => `${req.method} ${req.path}`))
      .toEqual(['POST /api/v1/ai/chat/sessions/child-contract/work',
        'POST /api/v1/ai/chat/runs/child-run-contract/stop']);
    expect(mock.state.dispatches).toBe(0);
    expect(mock.unexpected).toEqual([]);
  });

  test('uploads an attachment once and sends only its metadata ID reference', async ({ page }) => {
    const mock = await mockWorkspaceRuntime(page);
    await page.goto('/ai/chat?workspace=71');
    await expect(page.locator('.workspace-cluster-summary')).toContainText('mock-only-host');
    await page.getByRole('textbox', { name: '消息输入' }).fill('summarize attached mock log');
    const picker = await openAttachmentPicker(page);
    await picker.setFiles({ name: 'contract.log', mimeType: 'text/plain', buffer: Buffer.from('mock attachment evidence') });
    await expect(page.getByRole('button', { name: /contract\.log/ }).first()).toBeEnabled();
    await page.getByRole('button', { name: '发送消息' }).click();
    await expect.poll(() => mock.state.dispatches).toBe(1);
    expect(mock.uploads).toHaveLength(1);
    expect(mock.uploads[0]).toContain('filename="contract.log"');
    expect(mock.uploads[0]).toContain('mock attachment evidence');
    const payload = mock.requests.find(req => req.path === '/api/v1/ai/chat/runs' && req.method === 'POST')!.body;
    expect(payload).toMatchObject({ attachmentIds: ['attachment-contract'], message: 'summarize attached mock log', workspaceClusterId: 71 });
    expect(JSON.stringify(payload)).not.toContain('mock attachment evidence');
    expect(JSON.stringify(payload)).not.toContain('base64');
    expect(mock.unexpected).toEqual([]);
  });

  test('unsupported file types show explicit limits and never upload or dispatch', async ({ page }) => {
    const mock = await mockWorkspaceRuntime(page);
    await page.goto('/ai/chat');
    await page.getByRole('textbox', { name: '消息输入' }).fill('mock unsupported files');
    const picker = await openAttachmentPicker(page);
    await picker.setFiles([
      { name: 'unsupported.exe', mimeType: 'application/x-msdownload', buffer: Buffer.from('MZ mock') },
      { name: 'unsupported.bin', mimeType: 'application/octet-stream', buffer: Buffer.from('mock binary') },
    ]);
    await expect(page.getByText('仅支持文本、日志、JSON、YAML、Markdown、PNG/JPEG/GIF/WebP 图片和 PDF。', { exact: true })).toHaveCount(2);
    await expect(page.getByRole('button', { name: '发送消息' })).toBeDisabled();
    expect(mock.uploads).toHaveLength(0);
    expect(mock.state.dispatches).toBe(0);
    expect(mock.unexpected).toEqual([]);
  });

  test('saved Agent settings and default selection appear in composer and explicit choice reaches runs', async ({ page }) => {
    const mock = await mockWorkspaceRuntime(page);
    await page.goto('/system/agents');
    await page.getByRole('button', { name: '编辑 契约-security', exact: true }).click();
    const drawer = page.getByRole('dialog');
    await drawer.getByLabel('名称', { exact: true }).fill('契约安全审查员');
    await drawer.getByRole('button', { name: /^保\s*存$/ }).click();
    await expect(drawer).not.toBeVisible();
    await page.locator('.ant-card').filter({ hasText: '契约安全审查员' }).getByRole('button', { name: '设为默认角色' }).click();
    await expect.poll(() => mock.settings.defaultAgentKey).toBe('security');
    await page.goto('/ai/chat');
    const agent = page.getByRole('combobox', { name: 'Agent', exact: true });
    await expect(page.locator('.workspace-composer-options')).toContainText('契约安全审查员');
    await agent.click();
    await page.locator('.ant-select-item-option').filter({ hasText: '契约-operations' }).click();
    await page.getByRole('textbox', { name: '消息输入' }).fill('mock explicit Agent selection');
    await page.getByRole('button', { name: '发送消息' }).click();
    await expect.poll(() => mock.state.dispatches).toBe(1);
    expect(mock.requests.find(req => req.path === '/api/v1/ai/chat/runs' && req.method === 'POST')!.body)
      .toMatchObject({ agentKey: 'operations' });
    expect(mock.requests.some(req => req.method === 'PUT' && req.path === '/api/agents/defaults/security')).toBe(true);
    expect(mock.unexpected).toEqual([]);
  });

  test('session workspace projection corrects a mismatched URL and scopes new conversations', async ({ page }) => {
    const mock = await mockWorkspaceRuntime(page);
    await page.goto('/ai/chat?workspace=72&session=parent-contract');
    await expect.poll(() => new URL(page.url()).searchParams.get('workspace')).toBe('71');
    await expect(page.locator('.workspace-context-title')).toContainText('契约集群-71');
    await expect(page.locator('.workspace-cluster-select').filter({ hasText: '契约集群-71' })).toHaveAttribute('aria-pressed', 'true');
    await page.getByRole('region', { name: '契约集群-71 (1)' })
      .getByRole('button', { name: '在此项目新建会话', exact: true }).click();
    await expect.poll(() => new URL(page.url()).searchParams.has('session')).toBe(false);
    expect(new URL(page.url()).searchParams.get('workspace')).toBe('71');
    await page.getByRole('textbox', { name: '消息输入' }).fill('mock workspace ownership');
    await page.getByRole('button', { name: '发送消息' }).click();
    await expect.poll(() => mock.state.dispatches).toBe(1);
    const submissions = mock.requests.filter(req => req.method === 'POST' && req.path.endsWith('/chat/runs'));
    expect(submissions).toHaveLength(1);
    expect(submissions[0].body).toMatchObject({ workspaceClusterId: 71 });
    expect(submissions[0].body).not.toHaveProperty('targetAgentIds');
    expect(mock.unexpected).toEqual([]);
  });
});
