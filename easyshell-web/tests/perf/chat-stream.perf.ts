import { writeFile } from 'node:fs/promises';
import { setTimeout as delay } from 'node:timers/promises';
import { expect, test } from '@playwright/test';
import type { Locator, Page, TestInfo } from '@playwright/test';
import { chatUrl, eventsPath, startChatFixture } from './chat-stream.fixture';
import { installProbe, liveReply, readProbe, waitForProgress } from './chat-stream.probe';
import { cadenceMs, marker, persistedAt, prompt, scenarios } from './chat-stream.scenarios';

function spread(values: number[]) {
  const sorted = values.toSorted((a, b) => a - b);
  const at = (percentile: number) => sorted.length ? Number(sorted[Math.ceil(sorted.length * percentile) - 1].toFixed(2)) : null;
  return { count: sorted.length, p50: at(0.5), p95: at(0.95), max: at(1) };
}

function gaps(values: number[]) {
  return values.slice(1).map((value, index) => value - values[index]);
}

async function persistJson(testInfo: TestInfo, name: string, data: unknown) {
  const filename = testInfo.outputPath(`${name}.json`);
  await writeFile(filename, `${JSON.stringify(data)}\n`, 'utf8');
  await testInfo.attach(name, { contentType: 'application/json', path: filename });
}

async function replyBlocks(reply: Locator) {
  return reply.locator('.markdown-container').locator('p, th, td, pre code').evaluateAll(blocks => blocks.map(block => ({
    tag: block.tagName.toLowerCase(), text: block.tagName === 'CODE' ? block.textContent ?? '' : block.textContent?.trim() ?? '',
  })));
}

async function typeSamples(page: Page, input: Locator, count: number) {
  await input.focus();
  for (let i = 0; i < count; i++) {
    await page.keyboard.press('x'); // Actual trusted keyboard/default editing path, not synthetic input dispatch.
    await delay(35);
  }
}

for (const scenario of scenarios) {
  test(`chat stream ${scenario.name}`, async ({ page, context, browser }, testInfo) => {
    let startedFixture: Awaited<ReturnType<typeof startChatFixture>> | undefined;
    let browserSamples: Awaited<ReturnType<typeof readProbe>> | undefined;
    try {
      const mock = startedFixture = await startChatFixture(context, scenario);
      const fixture = mock.fixture;
      const articles = page.locator('.ai-chat-messages article.workspace-message');
      const input = page.getByRole('textbox', { name: '消息输入' });
      const send = page.getByRole('button', { name: '发送消息' });
      const live = page.locator(liveReply);
      const checkFinalDom = async () => {
        const answer = articles.filter({ has: page.locator(`time[datetime="${persistedAt}"]`) });
        await expect(answer).toHaveCount(1);
        await expect(articles.filter({ hasText: marker(1) })).toHaveCount(1);
        await expect(articles).toHaveCount(scenario.historyRows + 2);
        expect(await replyBlocks(answer)).toEqual(fixture.blocks);
        await expect(page.getByText(prompt, { exact: true })).toHaveCount(1);
        await expect(live).toHaveCount(0);
      };

      await page.goto(mock.origin + chatUrl);
      if (scenario.historyRows > 50) {
        await expect(articles).toHaveCount(50);
        const viewport = page.locator('.ai-chat-messages');
        await viewport.evaluate(node => { node.scrollTop = 0; });
        await expect(articles).toHaveCount(scenario.historyRows);
        await viewport.evaluate(node => { node.scrollTop = node.scrollHeight; });
      }
      await expect(articles).toHaveCount(scenario.historyRows);
      // Verify the full ordered history, not just readiness of the composer or last row.
      await expect(articles.locator('.workspace-message-body')).toHaveText(fixture.history.map(message => message.content));
      await expect(input).toBeEditable();
      await page.evaluate(() => document.fonts.ready.then(() => undefined));
      await installProbe(page);

      const probes = 6;
      if (scenario.name !== 'smoke') {
        await typeSamples(page, input, probes);
        await expect(input).toHaveValue('x'.repeat(probes));
      }
      await input.fill(prompt);
      const httpRequest = page.waitForEvent('requestfinished', { predicate: req => new URL(req.url()).pathname === eventsPath });
      // The caller awaits this at EOF; register a handler now so an early failure cannot be unhandled.
      void httpRequest.catch(() => undefined);
      await send.click();

      if (scenario.name === 'smoke') {
        await waitForProgress(page, scenario.checkpoint);
        const checkpointText = fixture.frames.filter(frame => frame.contentIndex).slice(0, scenario.checkpoint)
          .map(frame => frame.event.content).join('');
        await expect(live.locator('.markdown-container p')).toHaveText(checkpointText);
        expect(mock.written.at(-1)?.contentIndex).toBe(scenario.checkpoint);
        expect(mock.state().eofAtMs).toBeNull();
        mock.resumeSmoke();
      } else {
        const targets = scenario.name === 'long' ? [Math.floor(scenario.contentFrames / 8), Math.floor(scenario.contentFrames * 5 / 8)] : [5, 60];
        for (const [index, target] of targets.entries()) {
          await waitForProgress(page, target, 80_000);
          await typeSamples(page, input, probes);
          await expect(input).toHaveValue('x'.repeat(probes * (index + 1)));
        }
        await input.fill('');
      }

      await waitForProgress(page, scenario.contentFrames, 80_000);
      await expect(live).toBeVisible();
      expect(await replyBlocks(live)).toEqual(fixture.blocks);
      browserSamples = await readProbe(page, true);
      expect(browserSamples.mutations.length).toBeGreaterThan(1);
      expect(browserSamples.mutations[0].contentIndex).toBeLessThan(scenario.contentFrames);
      expect(browserSamples.mutations.at(-1)?.contentIndex).toBe(scenario.contentFrames);
      expect(mock.connections).toEqual([{ after: '0', accept: 'text/event-stream' }]);
      expect(mock.state()).toMatchObject({ submissions: 1, finalized: false, eofAtMs: null, finishedAtMs: null });
      expect(mock.runReads).toEqual([]);
      expect(mock.persistedMessageReads).toEqual([]);

      mock.finishStream();
      await httpRequest;
      await expect.poll(() => mock.runReads).toContainEqual({
        latestSequence: fixture.frames.length, assistantMessageId: fixture.assistantMessage.id, finalized: true,
      });
      await expect.poll(() => mock.persistedMessageReads).toContainEqual([
        ...fixture.history.map(message => message.id), fixture.userMessage.id, fixture.assistantMessage.id,
      ].slice(-50));
      await checkFinalDom();
      await expect(send).toBeVisible();
      await expect.poll(() => page.evaluate(() => sessionStorage.getItem('easyshell-chat-submission'))).toBeNull();
      expect(mock.written.map(frame => frame.sequence)).toEqual(fixture.frames.map(frame => frame.sequence));
      expect(mock.state()).toMatchObject({ submissions: 1, finalized: true, eofAtMs: expect.any(Number), finishedAtMs: expect.any(Number) });
      expect(mock.state().streamProblem).toBeUndefined();

      if (scenario.name === 'smoke') {
        await page.reload();
        await checkFinalDom();
      }
      expect(mock.connections).toHaveLength(1);
      expect(mock.requestPaths.filter(request => request === 'POST /api/v1/ai/chat/runs')).toHaveLength(1);
      expect(mock.unexpected).toEqual([]);
      const earlyRecovery = mock.recoveryReads.filter(read => read.beforeEof);
      expect(earlyRecovery.length).toBeGreaterThan(0);
      expect(earlyRecovery.filter(read => read.contentBytes || read.contentEvents || read.persistedAnswer)).toEqual([]);

      const rendered = browserSamples.mutations;
      const first = rendered[0].atMs;
      const last = rendered.at(-1)!.atMs;
      expect(browserSamples.sendClickAtMs).not.toBeNull();
      const click = browserSamples.sendClickAtMs!;
      const idleInputs = browserSamples.inputs.filter(sample => sample.keyAtMs < click);
      const liveInputs = browserSamples.inputs.filter(sample => sample.keyAtMs >= first && sample.keyAtMs <= last);
      if (scenario.name !== 'smoke') {
        expect(idleInputs).toHaveLength(probes);
        expect(liveInputs).toHaveLength(2 * probes);
        expect(browserSamples.inputs).toHaveLength(probes + 2 * probes);
        expect(browserSamples.inputs.filter(sample => sample.frameAtMs === undefined)).toEqual([]);
      }
      const sentContent = mock.written.filter(frame => frame.contentIndex !== undefined);
      const split = Math.floor(scenario.contentFrames / 2);
      const phases = [
        { name: 'firstHalf', lower: 1, upper: split },
        { name: 'secondHalf', lower: split + 1, upper: scenario.contentFrames },
      ];
      const breaks = [...fixture.boundaries, ...('checkpoint' in scenario ? [scenario.checkpoint + 1] : [])];
      const phaseSummaries = Object.fromEntries(phases.map(({ name, lower, upper }) => {
        type Sample = { contentIndex?: number; atMs: number };
        const within = ({ contentIndex = 0 }: Sample) => contentIndex >= lower && contentIndex <= upper;
        const steadyGaps = (points: Sample[]) => points.slice(1).flatMap((point, i) => {
          const previous = points[i];
          return breaks.some(boundary => previous.contentIndex! < boundary && point.contentIndex! >= boundary)
            ? [] : [point.atMs - previous.atMs];
        });
        const writes = sentContent.filter(within);
        const changes = rendered.filter(within);
        return [name, {
          contentIndexRange: [lower, upper],
          nodeWriteIntervalsMs: spread(steadyGaps(writes)),
          domMutationIntervalsMs: spread(steadyGaps(changes)),
          domUpdates: changes.length,
          observedContentIndexJumps: spread(gaps(changes.map(change => change.contentIndex))),
        }];
      }));
      const { frames, longTasks, longTaskSupported, historyReadyObservedAtMs } = browserSamples;
      const frameGaps = (from: number, to: number) => spread(gaps(frames.filter(at => at >= from && at <= to)));
      const inputStats = (samples: typeof idleInputs) => ({
        keyEventToValueObservedMs: spread(samples.map(sample => sample.inputAtMs - sample.keyAtMs)),
        keyEventToNextRafMs: spread(samples.flatMap(sample => sample.frameAtMs === undefined ? [] : [sample.frameAtMs - sample.keyAtMs])),
      });
      const liveLongTasks = longTasks.filter(task => task.atMs >= first && task.atMs <= last);
      const summary = {
        scenario: scenario.name,
        repeat: testInfo.repeatEachIndex + 1,
        ...mock.buildIdentity,
        browser: browser.version(),
        viewport: page.viewportSize(),
        historyRows: scenario.historyRows,
        plannedContentCadenceMs: cadenceMs,
        plannedFirstContentDelayMs: scenario.firstContentDelayMs,
        writtenContent: sentContent.length,
        writeBackpressureCount: mock.written.filter(frame => frame.backpressured).length,
        nodeContentWindowMs: sentContent.at(-1)!.atMs - sentContent[0].atMs,
        clickToFirstDomMutationMs: first - click,
        domContentWindowMs: last - first,
        domUpdates: rendered.length,
        phaseSummaries,
        idleRafGapsMs: frameGaps(historyReadyObservedAtMs, click),
        liveRafGapsMs: frameGaps(first, last),
        liveLongTasksMs: longTaskSupported ? spread(liveLongTasks.map(task => task.durationMs)) : null,
        idleComposer: inputStats(idleInputs),
        streamingComposer: inputStats(liveInputs),
      };
      await persistJson(testInfo, 'chat-stream-metrics', {
        summary,
        // No cross-process subtraction. An index jump is batching/coverage, not receive→render backlog.
        nodeMsSinceRequest: { writes: mock.written, eof: mock.state().eofAtMs, responseFinish: mock.state().finishedAtMs },
        browserMsSinceNavigation: browserSamples,
        mockReads: { connections: mock.connections, recovery: mock.recoveryReads, snapshots: mock.runReads,
          persistedMessageIds: mock.persistedMessageReads },
        note: 'Mutation/RAF samples approximate presentation; neither identifies pixels painted. Node writes are not browser receipts.',
      });
      console.log(`[chat-perf] ${JSON.stringify(summary)}`);
    } catch (error) {
      const mock = startedFixture;
      await persistJson(testInfo, 'chat-stream-fixture-diagnostics', {
        scenario: scenario.name, repeat: testInfo.repeatEachIndex + 1,
        buildIdentity: mock?.buildIdentity ?? { sourceBuildSha: process.env.CHAT_PERF_BUILD_SHA ?? null },
        message: error instanceof Error ? error.message : String(error),
        observedApiRoutes: mock?.requestPaths, unexpected: mock?.unexpected, connections: mock?.connections,
        runReads: mock?.runReads, recoveryReads: mock?.recoveryReads, persistedMessageReads: mock?.persistedMessageReads,
        state: mock?.state(), writes: mock?.written, browserMsSinceNavigation: browserSamples ?? await readProbe(page).catch(() => null),
      });
      throw error;
    } finally {
      await startedFixture?.close();
    }
  });
}
