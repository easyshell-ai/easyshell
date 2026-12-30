import { cleanup, renderHook } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import type { WorkspaceRunStatus, WorkspaceSessionStatus } from '../../../api/workspaceStatus';
import { useChatResumeSignals } from './useChatResumeSignals';

function status(runId: string, runStatus: WorkspaceRunStatus): WorkspaceSessionStatus {
  return {
    sessionId: 'chat', parentSessionId: null, workspaceClusterId: null, runId, runStatus,
    finalized: runStatus !== 'RUNNING', statusVersion: 1, active: runStatus === 'RUNNING',
    activeDescendantCount: 0, aggregateRunStatus: runStatus, startedAtEpochMs: 1,
  };
}

let listener: (event: Event) => void;
let events: Array<Record<string, string>>;

beforeEach(() => {
  events = [];
  listener = (event: Event) => events.push((event as CustomEvent).detail);
  window.addEventListener('easyshell:chat-resumed', listener);
});
afterEach(() => {
  cleanup();
  window.removeEventListener('easyshell:chat-resumed', listener);
});

describe('useChatResumeSignals', () => {
  it('recovers a fast successor only after the exact suspended approval settles', () => {
    const props = { sessionId: 'chat', isStreaming: false, hasPendingQueue: false, waitingForInput: true,
      workspaceStatus: status('successor', 'COMPLETED'), settledRunId: 'origin', resolvedApprovalRunId: 'older' };
    const view = renderHook(useChatResumeSignals, { initialProps: props });
    const resolved = { ...props, resolvedApprovalRunId: 'origin' };
    view.rerender({ ...resolved, isStreaming: true });
    expect(events).toEqual([]);
    view.rerender(resolved);
    view.rerender({ ...resolved, workspaceStatus: status('successor', 'COMPLETED') });
    expect(events).toEqual([{ sessionId: 'chat', afterRunId: 'origin' }]);
    view.rerender({ ...resolved, settledRunId: 'successor' });
    window.dispatchEvent(new Event('online'));
    expect(events).toHaveLength(1);
  });

  it('reattaches a detached RUNNING run without skipping to a different queued run', () => {
    const props: Parameters<typeof useChatResumeSignals>[0] = {
      sessionId: 'chat', isStreaming: true, hasPendingQueue: true, waitingForInput: false,
      workspaceStatus: status('run-1', 'RUNNING'),
    };
    const view = renderHook((current: Parameters<typeof useChatResumeSignals>[0]) => useChatResumeSignals(current), { initialProps: props });
    view.rerender({ ...props, isStreaming: false });
    expect(events).toEqual([{ sessionId: 'chat', runId: 'run-1' }]);
    view.rerender(props);
    view.rerender({ ...props, isStreaming: false, settledRunId: 'run-1' });
    expect(events.at(-1)).toEqual({ sessionId: 'chat', afterRunId: 'run-1' });
  });

  it('waits for an exact stop result before signalling queued work against a stale running poll', () => {
    const props: Parameters<typeof useChatResumeSignals>[0] = {
      sessionId: 'chat', isStreaming: true, streamingRunId: 'run-1', hasPendingQueue: true,
      waitingForInput: false, workspaceStatus: status('run-1', 'RUNNING'),
    };
    const view = renderHook(useChatResumeSignals, { initialProps: props });
    view.rerender({ ...props, isStreaming: false, disabled: true });
    window.dispatchEvent(new Event('online'));
    expect(events).toEqual([]);
    view.rerender({ ...props, isStreaming: false, settledRunId: 'run-1' });
    window.dispatchEvent(new Event('online'));
    expect(events).toEqual([{ sessionId: 'chat', afterRunId: 'run-1' }]);
  });
  it('attaches to a server-started RUNNING run once without any queue request', () => {
    const view = renderHook((props: Parameters<typeof useChatResumeSignals>[0]) => useChatResumeSignals(props), {
      initialProps: {
        sessionId: 'chat', isStreaming: false, hasPendingQueue: true, waitingForInput: false,
        workspaceStatus: status('run-1', 'RUNNING'),
      },
    });

    expect(events).toEqual([{ sessionId: 'chat', runId: 'run-1' }]);

    view.rerender({
      sessionId: 'chat', isStreaming: false, hasPendingQueue: true, waitingForInput: false,
      workspaceStatus: status('run-1', 'RUNNING'),
    });
    expect(events).toHaveLength(1);

    view.rerender({
      sessionId: 'chat', isStreaming: false, hasPendingQueue: true, waitingForInput: false,
      workspaceStatus: status('run-2', 'RUNNING'),
    });
    expect(events.map(event => event.runId)).toEqual(['run-1', 'run-2']);
  });

  it('emits one afterRunId signal when the streamed answer ends with queued work', () => {
    const view = renderHook((props: Parameters<typeof useChatResumeSignals>[0]) => useChatResumeSignals(props), {
      initialProps: {
        sessionId: 'chat', isStreaming: true, hasPendingQueue: true, waitingForInput: false,
        workspaceStatus: status('run-1', 'RUNNING'),
      },
    });

    view.rerender({
      sessionId: 'chat', isStreaming: false, hasPendingQueue: true, waitingForInput: false,
      workspaceStatus: status('run-1', 'COMPLETED'),
    });

    expect(events).toEqual([{ sessionId: 'chat', afterRunId: 'run-1' }]);

    // The same terminal poll repeats; no duplicate attach signal.
    view.rerender({
      sessionId: 'chat', isStreaming: false, hasPendingQueue: true, waitingForInput: false,
      workspaceStatus: status('run-1', 'COMPLETED'),
    });
    expect(events).toHaveLength(1);
  });

  it('attaches to the next run in the same update where the previous stream ends', () => {
    const view = renderHook((props: Parameters<typeof useChatResumeSignals>[0]) => useChatResumeSignals(props), {
      initialProps: {
        sessionId: 'chat', isStreaming: true, hasPendingQueue: true, waitingForInput: false,
        workspaceStatus: status('run-1', 'RUNNING'),
      },
    });

    view.rerender({
      sessionId: 'chat', isStreaming: false, hasPendingQueue: true, waitingForInput: false,
      workspaceStatus: status('run-2', 'RUNNING'),
    });

    expect(events).toEqual([
      { sessionId: 'chat', afterRunId: 'run-1' },
      { sessionId: 'chat', runId: 'run-2' },
    ]);
  });

  it('does not signal or attach when WAITING_INPUT ends the run', () => {    const view = renderHook((props: Parameters<typeof useChatResumeSignals>[0]) => useChatResumeSignals(props), {
      initialProps: {
        sessionId: 'chat', isStreaming: true, hasPendingQueue: true, waitingForInput: false,
        workspaceStatus: status('run-1', 'RUNNING'),
      },
    });

    view.rerender({
      sessionId: 'chat', isStreaming: false, hasPendingQueue: true, waitingForInput: true,
      workspaceStatus: status('run-1', 'WAITING_INPUT'),
    });
    expect(events).toEqual([]);
  });

  it('does not emit after-run when no PENDING queue remains', () => {
    const view = renderHook((props: Parameters<typeof useChatResumeSignals>[0]) => useChatResumeSignals(props), {
      initialProps: {
        sessionId: 'chat', isStreaming: true, hasPendingQueue: false, waitingForInput: false,
        workspaceStatus: status('run-1', 'RUNNING'),
      },
    });

    view.rerender({
      sessionId: 'chat', isStreaming: false, hasPendingQueue: false, waitingForInput: false,
      workspaceStatus: status('run-1', 'COMPLETED'),
    });
    expect(events).toEqual([]);
  });
});
