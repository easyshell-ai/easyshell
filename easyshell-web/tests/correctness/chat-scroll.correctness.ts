import { expect, test } from '@playwright/test';
import type { Locator } from '@playwright/test';
import { chatUrl, startChatFixture } from '../perf/chat-stream.fixture';
import { buildFixture, buildHistory, prompt, scenarios, sessionId } from '../perf/chat-stream.scenarios';

function gate() {
  let release!: () => void;
  const promise = new Promise<void>(resolve => { release = resolve; });
  return { promise, release };
}

const bottomGap = (scroller: Locator) => scroller.evaluate(node => node.scrollHeight - node.clientHeight - node.scrollTop);

test('pages a large transcript without losing the reading anchor or hydrating the entire session', async ({ page, context }) => {
  const fixture = await startChatFixture(context, scenarios[0]);
  const history = buildHistory(10002).map((row, contextOrdinal) => ({ ...row, contextOrdinal }));
  const cursors: number[] = [];
  const session = `/api/v1/ai/chat/sessions/${sessionId}`;
  const refresh = gate();
  let refreshing = false;
  let revision = 37;
  const length = () => revision === 37 ? 10000 : 10002;
  const latest = () => history.slice(length() - 50, length());
  const meta = () => ({ sessionId, revision, appendBaseRevision: 31, nextBeforeId: latest()[0].id });
  let fullReads = 0;
  try {
    await page.route(`**${session}/messages`, route => { fullReads++; return route.abort(); });
    await page.route(`**${session}/recovery*`, async route => {
      if (revision === 39) {
        refreshing = true;
        await refresh.promise;
      }
      await route.fulfill({ json: { code: 200, data: {
        ...meta(), recoveryScope: 'PERSISTENT', messages: latest(), hasMoreMessages: true, run: null,
      } } });
    });
    await page.route(`**/api/v1/ai/chat/context/${sessionId}*`, route => route.fulfill({ json: { code: 200, data: {
      ...meta(), activeMessages: latest(), revertedMessages: [], hasMore: true, canRestore: false, externalOperationsReverted: false,
    } } }));
    await page.route(`**${session}/messages/page*`, route => {
      const params = new URL(route.request().url()).searchParams;
      const cursor = Number(params.get('beforeId'));
      if (cursor) {
        cursors.push(cursor);
        expect(params.get('expectedRevision')).toBe(String(revision));
        if (cursor === 9751 && revision === 37) {
          revision = 39;
          return route.fulfill({ status: 409, json: { code: 409 } });
        }
      }
      const end = cursor ? history.findIndex(row => row.id === cursor) : length();
      const items = history.slice(Math.max(0, end - 50), end);
      return route.fulfill({ json: { code: 200, data: { items, revision, appendBaseRevision: 31, hasMore: end > 50, nextBeforeId: items[0].id } } });
    });
    await page.goto(fixture.origin + chatUrl);
    const viewport = page.locator('.ai-chat-messages');
    const rows = viewport.locator('article.workspace-message');
    await expect(rows).toHaveCount(50);
    await expect.poll(() => bottomGap(viewport)).toBeLessThan(12);
    for (let i = 0; i < 4; i++) {
      const anchor = viewport.getByText(`Synthetic history row ${9951 - 50 * i}`, { exact: true });
      await viewport.evaluate(node => { node.scrollTop = 0; });
      await expect.poll(() => cursors.length).toBe(i + 1);
      await expect.poll(() => viewport.evaluate(node => node.scrollTop)).toBeGreaterThan(300);
      await expect(anchor).toBeInViewport();
    }
    expect(cursors).toEqual([9951, 9901, 9851, 9801]);
    expect(await rows.count()).toBeLessThan(100);
    const anchor = viewport.locator('[data-history-row="message:9753"]');
    const actions = anchor.locator('.workspace-message-actions.has-revert');
    await expect(viewport.locator('.workspace-message-actions.has-revert').first()).toBeAttached();
    await viewport.evaluate(node => { node.scrollTop = 0; });
    await expect.poll(() => refreshing).toBe(true);
    await expect(viewport.locator('.workspace-history-control > span[role="status"]')).toBeVisible();
    await expect(anchor).toBeInViewport();
    await expect(actions).toHaveCount(0);
    const anchorOffset = () => anchor.evaluate(node => node.getBoundingClientRect().top
      - node.closest('.ai-chat-messages')!.getBoundingClientRect().top);
    const offset = await anchorOffset();
    refresh.release();
    await expect(actions).toBeAttached();
    await expect(anchor).toBeInViewport();
    await expect.poll(async () => Math.abs(await anchorOffset() - offset)).toBeLessThanOrEqual(4);
    await viewport.locator('.workspace-history-control button').click();
    await expect.poll(() => viewport.evaluate(node => node.scrollTop)).toBeGreaterThan(300);
    await expect(anchor).toBeInViewport();
    expect(cursors.slice(4)).toEqual([9751, 9751]);
    await viewport.evaluate(node => { node.scrollTop = node.scrollHeight; });
    await expect(viewport.getByText('Synthetic history row 10002', { exact: true })).toBeInViewport();
    expect(fullReads).toBe(0);
    expect(fixture.unexpected).toEqual([]);
  } finally { refresh.release(); await fixture.close(); }
});

test('keeps a short, chronological conversation near the composer on mobile', async ({ page, context }) => {
  await page.setViewportSize({ width: 390, height: 844 });
  const fixture = await startChatFixture(context, scenarios[0]);
  try {
    await page.goto(fixture.origin + chatUrl);
    const viewport = page.locator('.ai-chat-messages');
    const rows = viewport.locator('article.workspace-message');
    await expect(rows).toHaveCount(2);
    const bounds = await viewport.evaluate(node => {
      const [first, last] = node.querySelectorAll('article');
      const area = node.getBoundingClientRect();
      return { topGap: first.getBoundingClientRect().top - area.top,
        tailGap: area.bottom - last.getBoundingClientRect().bottom,
        first: first.textContent, last: last.textContent, windowScroll: scrollY };
    });
    expect(bounds.first).toContain('Synthetic history row 1');
    expect(bounds.last).toContain('Synthetic history row 2');
    expect(bounds.topGap).toBeGreaterThan(100);
    expect(bounds.tailGap).toBeLessThan(100);
    expect(bounds.windowScroll).toBe(0);
    expect(fixture.unexpected).toEqual([]);
  } finally { await fixture.close(); }
});

test('follows stream and composer growth until a user scrolls away, then keeps the reading position', async ({ page, context }) => {
  const first = gate();
  const second = gate();
  const third = gate();
  let approval: 'none' | 'pending' | 'approved' = 'none';
  const fixture = await startChatFixture(context, scenarios[2], {
    build: scenario => {
      const initial = buildFixture(scenario);
      const chunks = initial.frames.slice(1, 13).map(frame => ({
        ...frame, event: { ...frame.event, content: `\n\n${'Growing reply text. '.repeat(55)} chunk ${frame.contentIndex}.\n\n` },
      }));
      const content = chunks.map(frame => frame.event.content).join('');
      return { ...initial, frames: [initial.frames[0], ...chunks, { sequence: 14, event: { type: 'DONE' } }],
        assistantMessage: { ...initial.assistantMessage, content, segments: [{ kind: 'text', text: content }] } };
    },
    beforeFrame: async frame => {
      if (frame.contentIndex === 1) await first.promise;
      if (frame.contentIndex === 5) await second.promise;
      if (frame.contentIndex === 9) await third.promise;
    },
  });
  try {
    await page.route(url => url.origin === fixture.origin && url.pathname === `/api/v1/ai/chat/sessions/${sessionId}/snapshot`, route => route.fulfill({ json: {
      code: 200, data: { approvals: approval === 'pending' ? [{ id: 'synthetic-approval', name: 'Synthetic pending approval', riskLevel: 'HIGH',
        approvalStatus: 'pending', confirmationStatus: 'pending', canConfirm: true, createdAt: '2025-01-01T00:00:02.500Z' }] : [],
      questions: [], history: [], workStates: [] },
    } }));
    await page.route(`${fixture.origin}/api/v1/ai/chat/sessions/${sessionId}/approval-history`, route => route.fulfill({ json: {
      code: 200, data: approval === 'approved' ? [{ taskId: 'synthetic-approval', name: 'Synthetic pending approval', state: 'SUCCESS',
        approvalStatus: 'approved', createdAt: '2025-01-01T00:00:02.500Z' }] : [],
    } }));
    await page.goto(fixture.origin + chatUrl);
    const viewport = page.locator('.ai-chat-messages');
    const input = page.getByRole('textbox', { name: '消息输入' });
    const jump = page.getByRole('button', { name: '回到最新消息' });
    await expect(viewport.locator('article')).toHaveCount(50);
    await viewport.evaluate(node => { node.scrollTop = 0; });
    await expect(viewport.locator('article')).toHaveCount(100);
    await viewport.evaluate(node => { node.scrollTop = node.scrollHeight; });
    await expect.poll(() => bottomGap(viewport)).toBeLessThanOrEqual(2);
    await input.fill(prompt);
    await page.getByRole('button', { name: '发送消息' }).click();
    first.release();
    await expect(viewport.getByText(/chunk 4\./)).toBeVisible();
    await expect.poll(() => bottomGap(viewport)).toBeLessThanOrEqual(2);
    const initialHeight = await viewport.evaluate(node => node.clientHeight);
    await input.fill('a\nb\nc\nd\ne\nf');
    await expect.poll(() => viewport.evaluate(node => node.clientHeight)).toBeLessThan(initialHeight);
    await expect.poll(() => bottomGap(viewport)).toBeLessThanOrEqual(2);
    const bounds = (await viewport.boundingBox())!;
    await page.mouse.move(bounds.x + bounds.width / 2, bounds.y + bounds.height / 2);
    const tailTop = await viewport.evaluate(node => node.scrollTop);
    await page.mouse.wheel(0, -1020);
    second.release();
    await expect(jump).toBeVisible();
    await expect(viewport.getByText(/chunk 8\./)).toBeAttached();
    await expect.poll(() => bottomGap(viewport)).toBeGreaterThan(300);
    // WebKit can deliver a wheel gesture across multiple frames. Measure the
    // reading anchor only after the requested motion has reached its destination.
    await expect.poll(() => viewport.evaluate((node, start) => Math.abs(start - node.scrollTop - 1020), tailTop))
      .toBeLessThanOrEqual(2);

    const anchor = await viewport.evaluate(node => {
      const top = node.getBoundingClientRect().top;
      const bottom = node.getBoundingClientRect().bottom;
      const rows = [...node.querySelectorAll('article')];
      const index = rows.findIndex((row, i) => i > 4 && row.getBoundingClientRect().top >= top && row.getBoundingClientRect().bottom < bottom);
      return index < 0 ? null : { index, offset: rows[index].getBoundingClientRect().top - top };
    });
    expect(anchor).not.toBeNull();
    approval = 'pending';
    third.release();
    await expect(viewport.getByText(/chunk 12\./)).toBeAttached();
    const approvalSelector = '[data-approval-task-id="synthetic-approval"]';
    const dock = page.getByRole('region', { name: '待审批' });
    await expect(dock.locator(approvalSelector)).toBeVisible();
    await expect(viewport.locator(approvalSelector)).toHaveCount(0);
    const inputBox = (await input.boundingBox())!;
    const dockBox = (await dock.boundingBox())!;
    expect(dockBox.y + dockBox.height).toBeLessThanOrEqual(inputBox.y);
    approval = 'approved';
    await expect(viewport.locator(approvalSelector)).toBeAttached();
    await expect(dock).toHaveCount(0);
    await expect.poll(async () => Math.abs(await viewport.evaluate((node, index) =>
      node.querySelectorAll('article')[index].getBoundingClientRect().top - node.getBoundingClientRect().top, anchor!.index) - anchor!.offset)).toBeLessThanOrEqual(4);
    await jump.focus();
    await page.keyboard.press('Enter');
    await expect(jump).toHaveCount(0);
    await expect(viewport).toBeFocused();
    await expect.poll(() => bottomGap(viewport)).toBeLessThanOrEqual(2);
    await page.keyboard.press('PageUp');
    await expect(jump).toBeVisible();
    fixture.finishStream();
    await expect.poll(() => fixture.runReads.some(read => read.finalized)).toBe(true);
    await expect(viewport.locator('.workspace-message[aria-busy="true"]')).toHaveCount(0);
    // Completion previously scheduled composer focus 100 ms after the terminal event.
    await page.evaluate(() => new Promise(resolve => setTimeout(resolve, 150)));
    await expect(viewport).toBeFocused();
    await page.getByRole('button', { name: /新对话$/ }).click();
    await expect(page).not.toHaveURL(/session=/);
    await expect(viewport).toHaveAttribute('data-following', 'true');
    await expect(jump).toHaveCount(0);
    expect(fixture.unexpected).toEqual([]);
  } finally {
    first.release(); second.release(); third.release();
    await fixture.close();
  }
});
