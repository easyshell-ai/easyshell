import { expect, test, type Page, type Request } from '@playwright/test';
import type { AiChatQueueItem } from '../../src/api/ai';
import type { AiChatRequest } from '../../src/types';
import { chatUrl, eventsPath, startChatFixture } from '../perf/chat-stream.fixture';
import { marker, prompt, runId, scenarios, sessionId } from '../perf/chat-stream.scenarios';

const sample = scenarios[0];
const chat = '/api/v1/ai/chat';
const session = `${chat}/sessions/${sessionId}`;
const input = (page: Page) => page.getByRole('textbox', { name: '消息输入' });
const line = '  indented text  ';
const raw = `${line}\n`;
const uuid = /^[a-f\d]{8}-(?:[a-f\d]{4}-){3}[a-f\d]{12}$/i;

function gate() {
  let release!: () => void;
  const pending = new Promise<void>(resolve => { release = resolve; });
  return { pending, release };
}

async function openChat(page: Page, origin: string) {
  await page.goto(origin + chatUrl);
  await expect(page.getByText(`Synthetic history row ${sample.historyRows}`, { exact: true })).toBeVisible();
}

test('composing Enter does not submit and a rejected run restores the exact typed draft', async ({ page, context }) => {
  const fixture = await startChatFixture(context, sample);
  const receipt = gate();
  const submissions: Request[] = [];
  const errors: Error[] = [];
  page.on('pageerror', error => errors.push(error));
  try {
    await page.route(`${fixture.origin}${chat}/runs`, async route => {
      if (route.request().method() !== 'POST') return route.fallback();
      submissions.push(route.request());
      await receipt.pending;
      return route.fulfill({ status: 400, json: { code: 400, message: 'Synthetic admission rejection' } });
    });
    await openChat(page, fixture.origin);
    const editor = input(page);
    await editor.pressSequentially(line);
    await expect(page.locator('.workspace-send-button')).toBeEnabled();
    const allowed = await editor.evaluate(node => {
      node.dispatchEvent(new CompositionEvent('compositionstart', { bubbles: true }));
      const result = node.dispatchEvent(new KeyboardEvent('keydown', {
        key: 'Enter', code: 'Enter', isComposing: true, bubbles: true, cancelable: true,
      }));
      node.dispatchEvent(new CompositionEvent('compositionend', { bubbles: true }));
      return result;
    });
    expect(allowed).toBe(true);
    await expect(editor).toHaveValue(line);
    await editor.press('Shift+Enter');
    await expect(editor).toHaveValue(raw);
    expect(submissions).toHaveLength(0);
    await editor.press('Enter');
    await expect.poll(() => submissions.length).toBe(1);
    expect(submissions[0].headers()['idempotency-key']).toMatch(uuid);
    expect(submissions[0].postDataJSON()).toMatchObject({ sessionId, message: raw });
    await expect(editor).toHaveValue('');
    receipt.release();
    await expect(page.locator('.ant-message-error').first()).toBeVisible();
    await expect(editor).toHaveValue(raw);
    expect(submissions).toHaveLength(1);
    expect(fixture.connections).toEqual([]);
    expect(fixture.unexpected).toEqual([]);
    expect(errors).toEqual([]);
  } finally {
    receipt.release();
    await fixture.close();
  }
});

async function checkRepeatSend(page: Page, touch: boolean, theme: 'light' | 'dark', mode: AiChatQueueItem['delivery']) {
  const fixture = await startChatFixture(page.context(), sample, { theme });
  const receipt = gate();
  const sent: AiChatRequest[] = [];
  const rows: AiChatQueueItem[] = [];
  const errors: Error[] = [];
  page.on('pageerror', error => errors.push(error));
  const queueUrl = `${fixture.origin}${chat}/queue`;
  const postUrl = mode === 'steer' ? `${fixture.origin}${session}/steer` : queueUrl;
  const checkIntent = (body: AiChatRequest) => {
    expect(body).toMatchObject({ sessionId, message: raw, deliveryKey: expect.stringMatching(uuid) });
    expect(body.expectedRunId).toBe(mode === 'steer' ? runId : undefined);
  };
  try {
    await page.addInitScript(value => localStorage.setItem('easyshell-followup-mode', value), mode);
    await page.route(`${queueUrl}?sessionId=${sessionId}`, route => route.request().method() === 'GET'
      ? route.fulfill({ json: { code: 200, data: rows } }) : route.fallback());
    await page.route(postUrl, async route => {
      if (route.request().method() !== 'POST') return route.fallback();
      const body: AiChatRequest = route.request().postDataJSON();
      sent.push(body);
      await receipt.pending;
      const row: AiChatQueueItem = { id: rows.length + 1, sessionId, message: body.message,
        state: 'PENDING', delivery: mode, attempts: 0, createdAt: new Date().toISOString() };
      rows.push(row);
      return route.fulfill({ json: { code: 200, data: row } });
    });
    await openChat(page, fixture.origin);
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await expect(page.locator('html')).toHaveCSS('color-scheme', theme);
    // Emulated WebKit touch can report zero maxTouchPoints. Verify the actual inputs below.
    expect(await page.evaluate(() => navigator.maxTouchPoints > 0 || 'ontouchstart' in window)).toBe(touch);
    const editor = input(page);
    const send = page.locator('.workspace-send-button');
    await editor.fill(prompt);
    await expect(send).toBeEnabled();
    const submission = page.waitForRequest(`${fixture.origin}${chat}/runs`);
    await editor.press('Enter');
    const request = await submission;
    expect(request.method()).toBe('POST');
    expect(request.headers()['idempotency-key']).toMatch(uuid);
    expect(request.postDataJSON()).toMatchObject({ sessionId, message: prompt });
    await expect(page.locator('.workspace-message[aria-busy="true"]')).toContainText(marker(sample.checkpoint));
    await expect(page.locator('.workspace-followup-mode')).toBeVisible();

    await editor.pressSequentially(line);
    await editor.press('Shift+Enter');
    await expect(editor).toHaveValue(raw);
    await expect(send).toBeEnabled();
    const pointers = await page.evaluateHandle(() => {
      const types: string[] = [];
      document.addEventListener('pointerdown', event => {
        if (event.isTrusted) types.push(event.pointerType);
      }, true);
      return types;
    });
    if (touch) {
      await send.tap({ trial: true });
      const box = (await send.boundingBox())!;
      // Tap the same point twice without waiting for the disabled button to re-enable.
      const tap = () => page.touchscreen.tap(box.x + box.width / 2, box.y + box.height / 2);
      await tap();
      await tap();
    } else {
      await send.dblclick();
    }
    expect(await pointers.jsonValue()).toEqual(touch ? ['touch', 'touch'] : ['mouse', 'mouse']);
    await expect(send).toHaveAttribute('aria-busy', 'true');
    await expect(send).toBeDisabled();
    await expect(editor).toHaveValue(raw);
    await expect.poll(() => sent.length).toBe(1);
    checkIntent(sent[0]);
    const items = page.locator(`.workspace-queued-item[data-delivery="${mode}"]`);
    receipt.release();
    await expect(items).toHaveCount(1);
    await expect(editor).toHaveValue('');
    expect(sent).toHaveLength(1);

    await editor.fill(raw);
    if (touch) await send.tap();
    else await send.click();
    await expect(items).toHaveCount(2);
    await expect(editor).toHaveValue('');
    expect(sent).toHaveLength(2);
    checkIntent(sent[1]);
    expect(sent[1].deliveryKey).not.toBe(sent[0].deliveryKey);
    expect(fixture.state().submissions).toBe(1);
    expect(fixture.connections.map(connection => connection.after)).toEqual(['0']);
    expect(fixture.state().streamProblem).toBeUndefined();
    expect(fixture.unexpected).toEqual([]);
    await expect(page.locator('.ant-message-error')).toHaveCount(0);
    expect(errors).toEqual([]);
  } finally {
    receipt.release();
    await fixture.close();
  }
}

for (const width of [1440, 390]) {
  const touch = width === 390;
  test.describe(`running follow-up at ${width}px`, () => {
    test.use({ viewport: { width, height: 860 }, isMobile: touch, hasTouch: touch });
    for (const theme of ['light', 'dark'] as const) {
      for (const mode of ['queue', 'steer'] as const) {
        test(`${theme} ${mode} ignores repeat ${touch ? 'taps' : 'clicks'} but accepts identical text after receipt`, async ({ page }) => {
          await checkRepeatSend(page, touch, theme, mode);
        });
      }
    }
  });
}

for (const width of [1440, 390]) {
  test(`one steer per intent; late success and queue rejection preserve new input at ${width}px`, async ({ page, context }) => {
    await page.setViewportSize({ width, height: 860 });
    const fixture = await startChatFixture(context, sample);
    const steer = gate();
    const queue = gate();
    const sent: { message: string; deliveryKey?: string }[] = [];
    const steerUrl = `${fixture.origin}${session}/steer`;
    const queueUrl = `${fixture.origin}${chat}/queue`;
    try {
      await page.route(steerUrl, async route => {
        const body = route.request().postDataJSON();
        sent.push(body);
        await steer.pending;
        return route.fulfill({ json: { code: 200, data: {
          id: 17, sessionId, state: 'PENDING', delivery: 'steer', message: body.message, createdAt: new Date().toISOString(),
        } } });
      });
      await page.route(queueUrl, async route => {
        if (route.request().method() !== 'POST') return route.fallback();
        sent.push(route.request().postDataJSON());
        await queue.pending;
        return route.fulfill({ status: 409, json: { code: 409, message: 'Queue conflict' } });
      });
      await openChat(page, fixture.origin);
      const editor = input(page);
      await editor.fill(prompt);
      await editor.press('Enter');
      await expect(page.locator('.workspace-followup-mode')).toBeVisible();
      await editor.fill('first steer');
      const accepted = page.waitForResponse(steerUrl);
      await editor.press('Control+Enter');
      await expect.poll(() => sent.length).toBe(1);
      await editor.press('Control+Enter');
      await editor.fill('edit after steer');
      steer.release();
      await (await accepted).finished();
      await expect(page.locator('.workspace-user-message').filter({ hasText: 'first steer' })).toHaveCount(1);
      await expect(editor).toHaveValue('edit after steer');

      await editor.fill('first enqueue');
      const rejected = page.waitForResponse(response => response.url() === queueUrl && response.request().method() === 'POST');
      await editor.press('Enter');
      await expect.poll(() => sent.map(body => body.message)).toEqual(['first steer', 'first enqueue']);
      await editor.fill('edit after enqueue');
      queue.release();
      await (await rejected).finished();
      await expect(page.locator('.ant-message-error').first()).toBeVisible();
      await expect(editor).toHaveValue('edit after enqueue');
      expect(sent).toHaveLength(2);
      for (const intent of sent) expect(intent.deliveryKey).toEqual(expect.any(String));
      expect(sent[0].deliveryKey).not.toBe(sent[1].deliveryKey);
      expect(fixture.state().submissions).toBe(1);
      expect(fixture.unexpected).toEqual([]);
    } finally {
      steer.release();
      queue.release();
      await fixture.close();
    }
  });
}

test('an unconfirmed steer survives reload and retries its original intent without consuming the new draft', async ({ page, context }) => {
  const fixture = await startChatFixture(context, sample, { reconnectAtCheckpoint: true });
  const sent: Array<{ deliveryKey: string; message: string }> = [];
  const steerUrl = `${fixture.origin}${session}/steer`;
  try {
    await page.route(steerUrl, async route => {
      const body = route.request().postDataJSON();
      sent.push(body);
      if (sent.length === 1) return route.abort('connectionreset');
      return route.fulfill({ json: { code: 200, data: {
        id: 22, sessionId, state: 'PENDING', delivery: 'steer', message: body.message, createdAt: new Date().toISOString(),
      } } });
    });
    await openChat(page, fixture.origin);
    const editor = input(page);
    await editor.fill(prompt);
    await editor.press('Enter');
    await expect(page.locator('.workspace-followup-mode')).toBeVisible();
    const retry = page.getByRole('status').filter({ hasText: 'lost steer' }).getByRole('button', { name: '重试', exact: true });
    await editor.fill('lost steer');
    await editor.press('Control+Enter');
    await expect(retry).toBeVisible();
    await expect(page.locator('.workspace-message[aria-busy="true"]')).toContainText(marker(sample.checkpoint));
    await page.reload();
    await expect.poll(() => fixture.connections.map(connection => connection.after)).toEqual(['0', String(fixture.written.length)]);
    await expect(retry).toBeEnabled();
    expect(sent).toHaveLength(1);
    expect(sent[0].deliveryKey).toMatch(/^[0-9a-f-]{36}$/i);
    await editor.fill('unsent draft');
    await retry.click();
    await expect(retry).toHaveCount(0);
    expect(sent).toEqual([sent[0], sent[0]]);
    await expect(editor).toHaveValue('unsent draft');
    expect(fixture.state().submissions).toBe(1);
    expect(fixture.unexpected).toEqual([]);
  } finally {
    await fixture.close();
  }
});

test('reattaches the original run after five transport resets without posting a second run', async ({ page, context }) => {
  test.setTimeout(60_000);
  const fixture = await startChatFixture(context, sample);
  const reconnect = gate();
  const cursors: string[] = [];
  try {
    await page.route(url => url.origin === fixture.origin && url.pathname === eventsPath, async route => {
      cursors.push(new URL(route.request().url()).searchParams.get('after') ?? '');
      if (cursors.length <= 5) return route.abort('connectionreset');
      await reconnect.pending;
      return route.fallback();
    });
    await openChat(page, fixture.origin);
    await input(page).fill(prompt);
    await input(page).press('Enter');
    await expect.poll(() => cursors.length, { timeout: 42_000 }).toBeGreaterThanOrEqual(6);
    await expect(page.locator('.workspace-followup-mode')).toBeVisible();
    reconnect.release();
    const live = page.locator('.workspace-message[aria-busy="true"]');
    await expect(live).toContainText(marker(sample.checkpoint));
    expect(cursors).toEqual(Array(6).fill('0'));
    expect(fixture.connections).toHaveLength(1);
    expect(fixture.state().submissions).toBe(1);
    expect(fixture.unexpected).toEqual([]);
  } finally {
    reconnect.release();
    await fixture.close();
  }
});

test('a pending ASK requires confirmation bound to its id and version, even with a slow Shell panel', async ({ page, context }) => {
  const fixture = await startChatFixture(context, sample);
  const shell = gate();
  const question = {
    id: 'pending-ask', sessionId, runId, state: 'PENDING', version: 7, requestType: 'ASK',
    canReplaceWithMessage: true,
    question: 'Pick a host', multiple: false, allowText: true, allowSkip: false, options: ['Host A', 'Host B'],
    createdAt: new Date().toISOString(), expiresAt: new Date(Date.now() + 60_000).toISOString(),
  };
  const sends: unknown[] = [];
  const workFlags: (string | null)[] = [];
  try {
    await page.route(`${fixture.origin}${session}/shell-invocations`, async route => {
      await shell.pending;
      return route.fulfill({ json: { code: 200, data: [] } });
    });
    await page.route(url => url.origin === fixture.origin && url.pathname === `${session}/snapshot`, route => {
      workFlags.push(new URL(route.request().url()).searchParams.get('includeWork'));
      return route.fulfill({ json: { code: 200, data: { approvals: [], questions: [question], history: [] } } });
    });
    await page.route(`${fixture.origin}/api/v1/ai/workspace/status`, route => route.fulfill({ json: {
      code: 200, data: { serverTime: new Date().toISOString(), sessions: [{
        sessionId, runId, runStatus: 'WAITING_INPUT', turnStatus: 'WAITING_QUESTION', active: true,
        finalized: true, aggregateRunStatus: 'WAITING_INPUT', activeDescendantCount: 0, statusVersion: 1,
      }] },
    } }));
    await page.route(`${fixture.origin}${chat}/runs`, route => {
      sends.push(route.request().postDataJSON());
      return route.fulfill({ status: 400, json: { code: 400, message: 'Synthetic admission rejection' } });
    });
    await openChat(page, fixture.origin);
    await expect(page.locator('.workspace-question-card')).toContainText(question.question);
    expect(workFlags.length).toBeGreaterThan(0);
    expect(workFlags.every(flag => flag === 'false')).toBe(true);
    shell.release();
    const editor = input(page);
    await editor.fill(prompt);
    await editor.press('Enter');
    const confirm = page.getByRole('dialog');
    await expect(confirm).toBeVisible();
    // The dialog scales in; its moving hit area can cross the pointer during a real click.
    await expect(confirm).not.toHaveClass(/ant-zoom-(appear|enter|leave)/);
    await confirm.getByRole('button', { name: '保留提问', exact: true }).click();
    await expect(confirm).toBeHidden();
    expect(sends).toEqual([]);
    await expect(editor).toHaveValue(prompt);
    await editor.press('Enter');
    await expect(confirm).toBeVisible();
    await expect(confirm).not.toHaveClass(/ant-zoom-(appear|enter|leave)/);
    await confirm.getByRole('button', { name: '取消提问并发送', exact: true }).click();
    await expect(confirm).toBeHidden();
    await expect.poll(() => sends).toEqual([expect.objectContaining({
      sessionId, message: prompt, cancelQuestion: { id: question.id, version: question.version },
    })]);
  } finally {
    shell.release();
    await fixture.close();
  }
});

test('changing sessions never refreshes the old snapshot or displays its late todos', async ({ page, context }) => {
  const fixture = await startChatFixture(context, sample);
  const late = gate();
  const oldTodoStarted = gate();
  const oldTodoFinished = gate();
  const other = { id: 'second-view', title: 'Second view', workspaceClusterId: null, parentSessionId: null };
  const otherPath = `${chat}/sessions/${other.id}`;
  const views: string[] = [];
  const todo = (text: string) => [{ id: text, text, state: 'IN_PROGRESS', position: 1,
    createdAt: new Date().toISOString(), updatedAt: new Date().toISOString() }];
  try {
    await page.route(url => url.origin === fixture.origin && url.pathname.startsWith(chat + '/'), async route => {
      const req = route.request();
      const { pathname } = new URL(req.url());
      const ok = (data: unknown) => route.fulfill({ json: { code: 200, data } });
      if (pathname === `${chat}/sessions`) return ok([{ ...other, id: sessionId, title: 'First view' }, other]);
      if (pathname.endsWith('/work') && req.method() === 'POST') return ok(null);
      if (req.method() !== 'GET') return route.fallback();
      if (pathname.endsWith('/snapshot')) views.push(pathname);
      if (pathname === `${session}/todos`) {
        oldTodoStarted.release();
        await late.pending;
        try { await ok(todo('OLD-A')); } finally { oldTodoFinished.release(); }
        return;
      }
      if (pathname === `${chat}/context/${other.id}`) return ok({
        sessionId: other.id, revision: 0, activeMessages: [], revertedMessages: [], canRestore: false,
      });
      if (pathname === otherPath) return ok({ session: { ...other, resourceAgentId: null }, resourceAgent: null });
      if (!pathname.startsWith(`${otherPath}/`)) return route.fallback();
      switch (pathname.slice(otherPath.length)) {
        case '/recovery': return ok({ sessionId: other.id, messages: [], run: null, recoveryScope: 'PERSISTENT' });
        case '/messages/page': return ok({ items: [], hasMore: false, nextBeforeId: null });
        case '/snapshot': return ok({ questions: [], history: [], approvals: [] });
        case '/todos': return ok(todo('NEW-B'));
        case '/approval-history': case '/messages': case '/shell-invocations': return ok([]);
        case '/turn-stats': case '/compaction': return ok(null);
        default: return route.fallback();
      }
    });
    await openChat(page, fixture.origin);
    await oldTodoStarted.pending;
    await expect.poll(() => views).toEqual([`${session}/snapshot`]);
    await page.locator('.workspace-session-select').filter({ hasText: other.title }).first().click();
    await expect(page.locator('.workspace-todo-current')).toHaveText('NEW-B');
    late.release();
    await oldTodoFinished.pending;
    // Allow the old response to reach the renderer, including any pending React commit.
    await page.evaluate(() => new Promise<void>(resolve => requestAnimationFrame(() => requestAnimationFrame(() => resolve()))));
    await expect(page.locator('.workspace-todo-current')).toHaveText('NEW-B');
    expect(views).toEqual([`${session}/snapshot`, `${otherPath}/snapshot`]);
    expect(fixture.unexpected).toEqual([]);
  } finally {
    late.release();
    await fixture.close();
  }
});
