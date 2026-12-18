import { isAxiosError } from 'axios';
import type { ChatQuestion } from '../api/questions';

type Failure = 'response' | 'timeout' | 'network' | 'client';
type Metric = 'restore.pending' | 'restore.history' | 'stream.pending' | 'decision.ready'
  | `${'snapshot' | 'decision'}.failure.${Failure}`;
const MAX_PENDING = 32;

export function questionClock() {
  try { return performance.now(); } catch { return NaN; }
}

// Keep only the latest local sample per fixed name. No marks, details or global clears.
function measure(metric: Metric, start: number) {
  if (!Number.isFinite(start)) return;
  try {
    const name = `easyshell.chat.question.${metric}`;
    performance.clearMeasures(name);
    performance.measure(name, { start });
  } catch { /* User Timing is optional. */ }
}

function failureKind(error: unknown): Failure {
  if (!isAxiosError(error)) return 'client';
  if (error.response) return 'response';
  if (error.code === 'ECONNABORTED' || error.code === 'ETIMEDOUT') return 'timeout';
  return error.code === 'ERR_NETWORK' ? 'network' : 'client';
}

/** One owner per selected view, shared across timeline slot changes and StrictMode replays. */
export function createQuestionTiming(sessionId: string | null) {
  let restored = false;
  let history: WeakSet<ChatQuestion> | undefined;
  let restoreStart = NaN;
  let lastFailure: Failure | undefined;
  let decision: { id: string; version: number; start: number } | undefined;
  const pending = new Map<string, { version: number; start: number; initial: boolean; live: boolean; ready: boolean }>();

  return {
    failed(operation: 'snapshot' | 'decision', start: number, error?: unknown) {
      if (document.hidden) return;
      const kind = error === undefined ? 'response' : failureKind(error);
      if (operation === 'snapshot') {
        if (lastFailure === kind) return;
        lastFailure = kind;
      }
      measure(`${operation}.failure.${kind}`, start);
    },
    // Start at the request that first supplied the card, never at an unrelated earlier poll.
    snapshot(start: number, questions: ChatQuestion[], items: ChatQuestion[], activeRun?: string | null) {
      lastFailure = undefined;
      if (!restored) {
        restoreStart = start;
        if (Array.isArray(items)) history = new WeakSet(items.filter(item => item && typeof item === 'object'));
      }
      // Keep a small recent window even across a transient omission from a poll.
      let remaining = MAX_PENDING;
      for (const item of questions) {
        if (item.sessionId !== sessionId) continue;
        if (remaining-- === 0) break;
        const sample = pending.get(item.id);
        if (sample && sample.version >= item.version) continue;
        const live = !!activeRun && item.runId === activeRun;
        pending.set(item.id, { version: item.version, start, initial: !restored, live, ready: false });
        if (pending.size > MAX_PENDING) pending.delete(pending.keys().next().value!);
      }
      restored = true;
    },
    decided(start: number, item: ChatQuestion) {
      if (item.sessionId === sessionId && item.state !== 'PENDING' && !document.hidden) {
        decision = { id: item.id, version: item.version, start };
      }
    },
    mounted(item: ChatQuestion, current: () => boolean, activeRun?: string | null) {
      const visible = () => current() && !document.hidden;
      if (item.sessionId !== sessionId || !visible() || typeof requestAnimationFrame !== 'function'
          || typeof cancelAnimationFrame !== 'function') return;
      const sample = pending.get(item.id);
      const answer = decision;
      const isAnswer = answer?.id === item.id && answer.version === item.version;
      if (item.state === 'PENDING') {
        if (!sample || sample.ready || sample.version !== item.version) return;
        // The stream may be attached after the read starts, or end before the first paint.
        if (activeRun && item.runId === activeRun) sample.live = true;
        if (!sample.initial && !sample.live) return;
      } else if (!isAnswer && !history?.has(item)) return;

      // Require a paint opportunity with the same mounted card. Cleanup cancels both frames.
      let frame = requestAnimationFrame(() => {
        frame = requestAnimationFrame(() => {
          if (!visible()) return;
          if (item.state === 'PENDING') {
            if (!sample || sample.ready || pending.get(item.id) !== sample) return;
            sample.ready = true;
            measure(sample.live ? 'stream.pending' : 'restore.pending', sample.start);
          } else if (isAnswer && decision === answer) {
            decision = undefined;
            measure('decision.ready', answer.start);
          } else if (history?.has(item)) {
            history = undefined;
            measure('restore.history', restoreStart);
          }
        });
      });
      return () => cancelAnimationFrame(frame);
    },
  };
}
