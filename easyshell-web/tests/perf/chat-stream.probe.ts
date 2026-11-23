import type { Page } from '@playwright/test';

export const liveReply = '.workspace-message[aria-busy="true"]';
type Point = { atMs: number; contentIndex: number };
type InputSample = { keyAtMs: number; inputAtMs: number; frameAtMs?: number; valueLength: number };
type LongTask = { atMs: number; durationMs: number };
type Samples = {
  historyReadyObservedAtMs: number;
  sendClickAtMs: number | null;
  mutations: Point[];
  frames: number[];
  longTasks: LongTask[];
  longTaskSupported: boolean;
  inputs: InputSample[];
};
type ProbeWindow = Window & { chatPerf?: { read: () => Samples; stop: () => Samples } };

export async function installProbe(page: Page) {
  await page.evaluate(({ live }) => {
    const view = window as ProbeWindow;
    const timeline = document.querySelector('.ai-chat-messages .workspace-reading-column');
    const composer = document.querySelector<HTMLTextAreaElement>('textarea.workspace-textarea');
    if (!timeline || !composer) throw new Error('Chat benchmark needs a mounted timeline and composer');

    const samples: Samples = {
      historyReadyObservedAtMs: performance.now(), sendClickAtMs: null,
      mutations: [], frames: [], inputs: [], longTasks: [],
      longTaskSupported: PerformanceObserver.supportedEntryTypes.includes('longtask'),
    };
    let tail: Element | null = null;
    let maxContentIndex = 0;
    const sampleText = () => {
      const markdown = tail?.querySelectorAll('.markdown-container');
      const block = markdown?.[markdown.length - 1]?.lastElementChild;
      if (!block) return;
      // Only inspect the last growing block, not the entire timeline or table.
      const table = block.querySelector('table');
      const leaf = table?.tBodies[0]?.rows[table.tBodies[0].rows.length - 1]?.lastElementChild
        ?? block.querySelector('pre code') ?? block;
      const text = leaf.textContent?.slice(-80) ?? '';
      const match = /P(\d{4})Z(?![\s\S]*P\d{4}Z)/.exec(text);
      const idx = match ? Number(match[1]) : 0;
      if (idx > maxContentIndex) {
        maxContentIndex = idx;
        samples.mutations.push({ atMs: performance.now(), contentIndex: idx });
      }
    };
    const bodyObserver = new MutationObserver(sampleText);
    const syncTail = () => {
      const next = timeline.querySelector(live);
      if (tail === next) return;
      bodyObserver.disconnect();
      tail = next;
      if (tail) {
        bodyObserver.observe(tail, { childList: true, characterData: true, subtree: true });
        sampleText();
      }
    };
    const tailObserver = new MutationObserver(syncTail);
    tailObserver.observe(timeline, { childList: true });
    syncTail();

    let animation = 0;
    const frameTick = () => {
      samples.frames.push(performance.now());
      animation = requestAnimationFrame(frameTick);
    };
    animation = requestAnimationFrame(frameTick);
    const recordLongTasks = (entries: PerformanceEntry[]) => {
      for (const { startTime, duration } of entries) samples.longTasks.push({ atMs: startTime, durationMs: duration });
    };
    const longTasks = new PerformanceObserver(list => recordLongTasks(list.getEntries()));
    if (samples.longTaskSupported) longTasks.observe({ type: 'longtask' });

    const lifecycle = new AbortController();
    const options = { capture: true, signal: lifecycle.signal };
    let keyAtMs: number | null = null;
    const inputFrames = new Set<number>();
    composer.addEventListener('keydown', (event) => {
      if (event.isTrusted && event.key === 'x') keyAtMs = event.timeStamp;
    }, options);
    composer.addEventListener('input', (event) => {
      if (!event.isTrusted || keyAtMs === null) return;
      const sample: InputSample = { keyAtMs, inputAtMs: performance.now(), valueLength: composer.value.length };
      keyAtMs = null;
      samples.inputs.push(sample);
      const frame = requestAnimationFrame(() => {
        inputFrames.delete(frame);
        sample.frameAtMs = performance.now();
      });
      inputFrames.add(frame);
    }, options);
    document.addEventListener('click', (event) => {
      if (samples.sendClickAtMs === null && event.isTrusted && event.target instanceof Element
        && event.target.closest('.workspace-send-button')) samples.sendClickAtMs = event.timeStamp;
    }, options);

    view.chatPerf = {
      read: () => samples,
      stop: () => {
        tailObserver.disconnect();
        bodyObserver.disconnect();
        cancelAnimationFrame(animation);
        for (const frame of inputFrames) cancelAnimationFrame(frame);
        recordLongTasks(longTasks.takeRecords());
        longTasks.disconnect();
        lifecycle.abort();
        return samples;
      },
    };
  }, { live: liveReply });
}

export function readProbe(page: Page, stop = false) {
  return page.evaluate(done => {
    const probe = (window as ProbeWindow).chatPerf!;
    return done ? probe.stop() : probe.read();
  }, stop);
}

export async function waitForProgress(page: Page, contentIndex: number, timeout = 10_000) {
  await page.waitForFunction(index => {
    const probe = (window as ProbeWindow).chatPerf;
    return (probe?.read().mutations.at(-1)?.contentIndex ?? 0) >= index;
  }, contentIndex, { timeout });
}
