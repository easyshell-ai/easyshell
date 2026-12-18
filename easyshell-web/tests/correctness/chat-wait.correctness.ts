import { expect, test } from '@playwright/test';
import type { BrowserContext, Page } from '@playwright/test';
import { chatUrl, startChatFixture } from '../perf/chat-stream.fixture';
import { buildFixture, marker, persistedAt, prompt, runId, scenarios, sessionId } from '../perf/chat-stream.scenarios';
import type { Frame, Scenario } from '../perf/chat-stream.scenarios';

const scenario = scenarios[0];
const waitText = '思考中...';
const busySelector = '.workspace-message[aria-busy="true"]';
const whitespace = ' \n\n';
const reference = '[ref]: /docs\n\n';
const runsPath = '/api/v1/ai/chat/runs';
const firstProgress = [
  { label: 'heading text', delta: ' Stream heading\n\n', element: 'h2', renderedText: 'Stream heading' },
  { label: 'a textless rule', delta: '\n\n***\n\n', element: 'h2:empty + hr', renderedText: '' },
] as const;

function gate() {
  let release!: () => void;
  const promise = new Promise<void>(resolve => { release = resolve; });
  return { promise, release };
}

test('shows saved questions while approval and shell history are unavailable', async ({ context, page }) => {
  const fixture = await startChatFixture(context, scenario);
  const session = `/api/v1/ai/chat/sessions/${sessionId}`;
  const release = gate();
  const pending = new Set<string>();
  const question = { id: 'answered', sessionId, runId, state: 'ANSWERED', requestType: 'ASK',
    question: 'Choose a region', options: ['East', 'West'], answerValues: ['East'], version: 2,
    createdAt: '2025-01-01T00:00:02Z', answeredAt: '2025-01-01T00:00:03Z' };
  try {
    for (const name of ['shell-invocations', 'approval-history']) {
      await page.route(`**${session}/${name}*`, async route => {
        pending.add(name);
        await release.promise;
        await route.fulfill({ status: 503, json: { code: 503 } });
        pending.delete(name);
      });
    }
    await page.route(`**${session}/snapshot*`, route => route.fulfill({ json: { code: 200, data: {
      approvals: [], questions: [], history: [question], workStates: [], securityInvestigation: false,
    } } }));
    await page.goto(fixture.origin + chatUrl);
    const card = page.locator('.workspace-question-history-card');
    await expect(card).toContainText(question.question);
    await expect(card).toContainText('East');
    await expect.poll(() => pending.size).toBe(2);
    release.release();
    await expect.poll(() => pending.size).toBe(0);
    await expect(card).toHaveCount(1);
    await expect(card).toBeVisible();
    await expect(page.getByText('Synthetic history row 2', { exact: true })).toBeVisible();
    expect(fixture.state().submissions).toBe(0);
  } finally {
    release.release();
    await fixture.close();
  }
});

function delayedFixture(input: Scenario, visibleDelta: string) {
  const fixture = buildFixture(input);
  const [diagnostic, ...reply] = fixture.frames;
  // These queue-refresh fences have no message payload: they let the test observe
  // that the production reader processed each prefix without changing the transcript.
  const fence: Frame['event'] = { type: 'STEER_APPLIED', sessionId };
  const chunks = [whitespace, reference, '#', visibleDelta];
  const prefix: Frame[] = [diagnostic, { sequence: 0, event: fence }, ...chunks.flatMap((content): Frame[] => [
    { sequence: 0, event: { type: 'CONTENT', content } }, { sequence: 0, event: fence },
  ])];
  const prefixContent = chunks.join('');
  return {
    ...fixture,
    frames: [...prefix, ...reply].map((frame, index) => ({ ...frame, sequence: index + 1 })),
    assistantMessage: {
      ...fixture.assistantMessage,
      content: prefixContent + fixture.assistantMessage.content,
      segments: fixture.assistantMessage.segments?.map((segment, index) => index === 0 && segment.kind === 'text'
        ? { ...segment, text: prefixContent + segment.text } : segment),
    },
  };
}

const waitRegion = (page: Page) => page.locator('.ai-chat-messages .workspace-reply-status');
const waiting = (page: Page) => waitRegion(page).locator('.workspace-reply-wait').filter({ hasText: waitText });
const send = (page: Page) => page.getByRole('button', { name: '发送消息' });

async function sendPrompt(page: Page, origin: string) {
  await page.goto(origin + chatUrl);
  await expect(page.getByText(`Synthetic history row ${scenario.historyRows}`, { exact: true })).toBeVisible();
  await page.getByRole('textbox', { name: '消息输入' }).fill(prompt);
  await send(page).click();
}

async function checkWaitUntilVisible(page: Page, context: BrowserContext, progress: (typeof firstProgress)[number]) {
  const post = gate();
  const prefixes = [gate(), gate(), gate(), gate(), gate()]; // Diagnostics, whitespace, definition, #, visible output.
  const text = gate();
  const fixture = await startChatFixture(context, scenario, {
    build: input => delayedFixture(input, progress.delta),
    beforeSubmitReply: () => post.promise,
    beforeFrame: async frame => {
      if (frame.sequence % 2 === 1) await prefixes[(frame.sequence - 1) / 2]?.promise;
      if (frame.contentIndex === 1) await text.promise;
    },
  });
  try {
    await page.emulateMedia({ reducedMotion: 'reduce' });
    await page.clock.install();
    await page.addInitScript(() => {
      let parsedFences = 0;
      window.addEventListener('easyshell:chat-queue-refresh', () => {
        document.documentElement.dataset.waitTestFences = String(++parsedFences);
      });
    });
    const busy = page.locator(busySelector);
    await sendPrompt(page, fixture.origin);
    await expect(page.locator('.workspace-user-message').getByText(prompt, { exact: true })).toBeVisible();
    await expect.poll(() => fixture.state().submissions).toBe(1);
    await expect(waiting(page)).toBeVisible();
    await expect(busy).toBeVisible();
    await expect(waiting(page).locator('.typing-dots')).toHaveAttribute('aria-hidden', 'true');
    await expect(waiting(page).locator('.typing-dots span').first()).toHaveCSS('animation-name', 'none');
    await expect(waitRegion(page)).toHaveRole('status');
    expect(await waitRegion(page).ariaSnapshot()).toContain(waitText);
    await expect(busy.locator('.workspace-reply-status')).toHaveCount(0);
    expect(fixture.connections).toEqual([]);
    expect(fixture.written).toEqual([]);

    post.release();
    await expect.poll(() => fixture.connections.length).toBe(1);
    expect(fixture.written).toEqual([]);
    await expect(waiting(page)).toBeVisible();

    const markdown = busy.locator('.markdown-container');
    for (const [i, prefix] of prefixes.entries()) {
      prefix.release();
      await expect(page.locator('html')).toHaveAttribute('data-wait-test-fences', String(i + 1));
      // Run the production notification timer (50 ms foreground) after the reader
      // acknowledged this prefix, without letting the next SSE frame through.
      await page.clock.runFor(100);
      expect(fixture.written).toHaveLength((i + 1) * 2);
      if (i === 4) {
        await expect(markdown.locator(progress.element)).toBeVisible();
        await expect(markdown).toHaveText(progress.renderedText);
        await expect(waiting(page)).toBeHidden();
      } else {
        if (i === 3) await expect(markdown.locator('h2:empty')).toHaveCount(1);
        else if (i === 2) await expect(busy.locator('.markdown-container:empty')).toHaveCount(1);
        else await expect(markdown).toHaveCount(0);
        await expect(waiting(page)).toBeVisible();
      }
    }
    expect(fixture.written.map(frame => frame.type)).toEqual(['ITERATION_START', 'STEER_APPLIED',
      ...Array.from({ length: 4 }, () => ['CONTENT', 'STEER_APPLIED']).flat()]);
    await expect(waitRegion(page)).toHaveRole('status');
    expect(await waitRegion(page).ariaSnapshot()).not.toContain(waitText);

    text.release();
    await expect(busy).toContainText(marker(scenario.checkpoint));
    await expect(waiting(page)).toBeHidden();
    expect(fixture.state().eofAtMs).toBeNull();
    fixture.resumeSmoke();
    await expect(busy).toContainText(marker(scenario.contentFrames));
    fixture.finishStream();
    const persisted = page.locator('article.workspace-assistant-message').filter({
      has: page.locator(`time[datetime="${persistedAt}"]`),
    });
    await expect(persisted).toContainText(marker(scenario.contentFrames));
    await expect(busy).toHaveCount(0);
    await expect(waiting(page)).toHaveCount(0);
    expect(fixture.state().submissions).toBe(1);
    expect(fixture.unexpected).toEqual([]);
  } finally {
    for (const pending of [post, ...prefixes, text]) pending.release();
    await fixture.close();
  }
}

for (const progress of firstProgress) {
  test(`keeps the accessible wait before POST settles and until SSE renders ${progress.label}`,
    ({ page, context }) => checkWaitUntilVisible(page, context, progress));
}

test('clears the wait and preserves the draft after pre-admission rejection', async ({ page, context }) => {
  const post = gate();
  const fixture = await startChatFixture(context, scenario);
  let submissions = 0;
  let lookups = 0;
  try {
    await page.route(fixture.origin + runsPath, async route => {
      if (route.request().method() !== 'POST') return route.fallback();
      submissions++;
      await post.promise;
      return route.fulfill({ status: 400, json: { code: 400, message: 'Synthetic rejected submission', data: null } });
    });
    await page.route(fixture.origin + `${runsPath}/submission`, route => {
      if (route.request().method() !== 'GET') return route.fallback();
      lookups++;
      return route.fulfill({ status: 404, json: { code: 404, message: 'No associated submission', data: null } });
    });
    await sendPrompt(page, fixture.origin);
    await expect.poll(() => submissions).toBe(1);
    await expect(waiting(page)).toBeVisible();
    expect(lookups).toBe(0);
    post.release();
    await expect(page.getByText('Synthetic rejected submission', { exact: true })).toBeVisible();
    await expect(waiting(page)).toHaveCount(0);
    await expect(page.locator(busySelector)).toHaveCount(0);
    await expect(send(page)).toBeEnabled();
    await expect(page.getByRole('textbox', { name: '消息输入' })).toHaveValue(prompt);
    await expect(page.locator('.workspace-user-message').getByText(prompt, { exact: true })).toHaveCount(0);
    expect(submissions).toBe(1);
    expect(lookups).toBe(0);
    expect(fixture.connections).toEqual([]);
    expect(fixture.unexpected).toEqual([]);
  } finally {
    post.release();
    await fixture.close();
  }
});

test('checks a lost submission without sending the draft again, then unblocks an unused key', async ({ page, context }) => {
  const fixture = await startChatFixture(context, scenario);
  let submissions = 0;
  let key: string | undefined;
  let checks = 0;
  let attachmentReads = 0;
  const attachment = { id: 'synthetic-attachment', name: 'recovery.txt', mediaType: 'text/plain', sizeBytes: 4,
    sessionId, messageId: null, parseStatus: 'TEXT_EXTRACTED', text: 'test', truncated: false, createdAt: persistedAt };
  try {
    await page.route(fixture.origin + '/api/v1/ai/chat/attachments', route =>
      route.fulfill({ json: { code: 200, data: attachment } }));
    await page.route(fixture.origin + `/api/v1/ai/chat/attachments/${attachment.id}`, route => {
      attachmentReads++;
      return route.fulfill({ json: { code: 200, data: attachment } });
    });
    await page.route(fixture.origin + runsPath, route => {
      submissions++;
      key = route.request().headers()['idempotency-key'];
      expect(route.request().postDataJSON().attachmentIds).toEqual([attachment.id]);
      return route.abort('failed');
    });
    await page.route(fixture.origin + `${runsPath}/submission`, route =>
      route.fulfill({ status: 404, json: { code: 404, message: 'No submission', data: null } }));
    await page.route(fixture.origin + `${runsPath}/submission/abandon`, route => {
      expect(route.request().method()).toBe('POST');
      expect(route.request().headers()['idempotency-key']).toBe(key);
      expect(route.request().postData()).toBeNull();
      checks++;
      return route.fulfill({ json: { code: 200, data: { status: checks === 1 ? 'UNKNOWN' : 'ABANDONED' } } });
    });
    await page.goto(fixture.origin + chatUrl);
    await expect(page.getByText(`Synthetic history row ${scenario.historyRows}`, { exact: true })).toBeVisible();
    const composer = page.getByRole('textbox', { name: '消息输入' });
    const check = page.getByRole('button', { name: '核对上次发送' });
    await page.locator('input[type="file"]').setInputFiles({ name: attachment.name, mimeType: attachment.mediaType, buffer: Buffer.from('test') });
    await composer.fill(prompt);
    await send(page).click();
    await expect(check).toBeVisible();
    await expect(composer).toHaveValue('');
    await expect(send(page)).toBeDisabled();
    expect(submissions).toBe(1);
    await page.reload();
    await expect(check).toBeVisible();
    await expect(composer).toHaveValue(prompt);
    await check.click();
    await expect(check).toBeEnabled();
    await expect(send(page)).toBeDisabled();
    expect(attachmentReads).toBe(0);
    await check.click();
    await expect(check).toHaveCount(0);
    await expect(send(page)).toBeEnabled();
    await expect(composer).toHaveValue(prompt);
    await expect(page.getByText(attachment.name, { exact: true })).toBeVisible();
    expect(attachmentReads).toBe(1);
    expect(checks).toBe(2);
    expect(submissions).toBe(1);
    expect(fixture.connections).toEqual([]);
    expect(fixture.unexpected).toEqual([]);
  } finally {
    await fixture.close();
  }
});

test('clears the wait after the user stops an open stream before its first text', async ({ page, context }) => {
  const content = gate();
  const stop = gate();
  const fixture = await startChatFixture(context, scenario, {
    beforeFrame: async frame => { if (frame.contentIndex === 1) await content.promise; },
    beforeStopReply: () => stop.promise,
  });
  const stopRequests = () => fixture.requestPaths.filter(request => request === `POST ${runsPath}/${runId}/stop`);
  try {
    await sendPrompt(page, fixture.origin);
    await expect.poll(() => fixture.written.map(frame => frame.type)).toEqual(['ITERATION_START']);
    await expect(waiting(page)).toBeVisible();
    await page.getByRole('button', { name: '停止响应' }).click();
    await expect.poll(stopRequests).toHaveLength(1);
    await expect(waiting(page)).toHaveCount(0);
    await expect(page.locator(busySelector)).toHaveCount(0);
    expect(fixture.connections).toHaveLength(1);
    stop.release();
    await expect(send(page)).toBeVisible();
    await expect.poll(() => fixture.state().streamProblem).toBe('SSE closed before normal EOF');
    expect(fixture.written.map(frame => frame.type)).toEqual(['ITERATION_START']);
    expect(fixture.state()).toMatchObject({ submissions: 1, eofAtMs: null });
    expect(stopRequests()).toHaveLength(1);
    expect(fixture.unexpected).toEqual([]);
  } finally {
    stop.release();
    content.release();
    await fixture.close();
  }
});

test('clears the wait when the submission reports interruption before SSE opens', async ({ page, context }) => {
  const post = gate();
  const fixture = await startChatFixture(context, scenario, {
    beforeSubmitReply: () => post.promise, interruptSubmission: true,
  });
  try {
    await sendPrompt(page, fixture.origin);
    await expect(waiting(page)).toBeVisible();
    post.release();
    await expect(waiting(page)).toHaveCount(0);
    await expect(page.locator(busySelector)).toHaveCount(0);
    await expect(send(page)).toBeVisible();
    expect(fixture.connections).toEqual([]);
    expect(fixture.state().submissions).toBe(1);
    expect(fixture.unexpected).toEqual([]);
  } finally {
    post.release();
    await fixture.close();
  }
});

test('does not carry the wait into a different view while the old stream is open', async ({ page, context }) => {
  const content = gate();
  const fixture = await startChatFixture(context, scenario, {
    beforeFrame: async frame => { if (frame.contentIndex === 1) await content.promise; },
  });
  try {
    await sendPrompt(page, fixture.origin);
    await expect.poll(() => fixture.written.length).toBe(1);
    await expect(waiting(page)).toBeVisible();
    await page.getByRole('button', { name: /新对话$/ }).click();
    await expect(page).not.toHaveURL(/session=/);
    await expect(page.getByText(prompt, { exact: true })).toHaveCount(0);
    await expect(waiting(page)).toHaveCount(0);
    await expect(page.locator(busySelector)).toHaveCount(0);
    expect(fixture.state().eofAtMs).toBeNull();
    expect(fixture.unexpected).toEqual([]);
  } finally {
    content.release();
    await fixture.close();
  }
});
