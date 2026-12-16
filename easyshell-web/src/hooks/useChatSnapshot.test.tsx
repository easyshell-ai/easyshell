import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, renderHook } from '@testing-library/react';
import { CHAT_SNAPSHOT_REFRESH_EVENT, useChatSnapshot } from './useChatSnapshot';

const mocks = vi.hoisted(() => ({
  epoch: 0,
  listeners: new Set<() => void>(),
  snapshot: vi.fn(),
  approvalHistory: vi.fn(),
  shellInvocations: vi.fn(),
  approve: vi.fn(),
  automatic: vi.fn(),
  reject: vi.fn(),
  decide: vi.fn(),
  work: vi.fn(),
  act: vi.fn(),
}));

vi.mock('../api/request', () => ({
  getSessionEpoch: () => mocks.epoch,
  subscribeSessionEpoch: (listener: () => void) => {
    mocks.listeners.add(listener);
    return () => { mocks.listeners.delete(listener); };
  },
}));
vi.mock('../api/ai', () => ({ approveExecution: mocks.approve, rejectExecution: mocks.reject }));
vi.mock('../api/autoApprove', () => ({ confirmAutoApproval: mocks.automatic }));
vi.mock('../api/chatSnapshot', () => ({ getChatSnapshot: mocks.snapshot }));
vi.mock('../api/sessionApprovals', () => ({ getSessionApprovalHistory: mocks.approvalHistory }));
vi.mock('../api/shellInvocations', () => ({ getShellInvocations: mocks.shellInvocations }));
vi.mock('../api/questions', () => ({ decideChatQuestion: mocks.decide }));
vi.mock('../api/work', () => ({ getChatWork: mocks.work, actOnChatWork: mocks.act }));

const pendingQuestion = {
  id: 'q_1', sessionId: 'chat', question: 'Need input?', options: [], multiple: false,
  allowText: true, allowSkip: true, state: 'PENDING' as const, version: 1,
  createdAt: '2026-11-18T10:00:00', expiresAt: '2026-11-18T11:00:00',
};

beforeEach(() => {
  vi.clearAllMocks();
  mocks.epoch = 0;
  mocks.listeners.clear();
  mocks.snapshot.mockResolvedValue({ code: 200, data: {
    approvals: [], questions: [pendingQuestion], history: [], workStates: [],
  } });
  mocks.approvalHistory.mockResolvedValue({ code: 200, data: [{
    taskId: 'task_a', name: 'run it', state: 'SUCCESS', approvalStatus: 'approved',
    riskLevel: 'LOW', createdAt: '2026-11-18T09:00:00',
  }] });
  mocks.shellInvocations.mockResolvedValue({ code: 200, data: [] });
  mocks.approve.mockResolvedValue({ code: 200 });
  mocks.reject.mockResolvedValue({ code: 200 });
  mocks.work.mockResolvedValue({ code: 200, data: [] });
  mocks.act.mockResolvedValue({ code: 200 });
});

afterEach(cleanup);

it('uses the investigation marker only for the selected session', async () => {
  mocks.snapshot.mockImplementation(async (id: string) => ({
    code: 200,
    data: { approvals: [], questions: [], history: [], workStates: [], securityInvestigation: id === 'manual' },
  }));
  const hook = renderHook(({ id }) => useChatSnapshot(id, false), { initialProps: { id: 'ordinary' } });
  await act(async () => {});
  expect(hook.result.current.securityInvestigation).toBe(false);

  hook.rerender({ id: 'manual' });
  expect(hook.result.current.securityInvestigation).toBeUndefined();
  await act(async () => {});
  expect(hook.result.current.securityInvestigation).toBe(true);
});

describe('useChatSnapshot approval history', () => {
  it('hydrates approval history with the same snapshot poll', async () => {
    const hook = renderHook(() => useChatSnapshot('chat', false));
    await act(async () => {});

    expect(mocks.snapshot).toHaveBeenCalledWith('chat');
    expect(mocks.approvalHistory).toHaveBeenCalledWith('chat');
    expect(hook.result.current.questions).toEqual([pendingQuestion]);
    expect(hook.result.current.approvalHistory).toEqual([{
      taskId: 'task_a', name: 'run it', state: 'SUCCESS', approvalStatus: 'approved',
      riskLevel: 'LOW', createdAt: '2026-11-18T09:00:00',
    }]);
    // One history read per snapshot poll, never one per card.
    expect(mocks.approvalHistory).toHaveBeenCalledTimes(1);
  });

  it('keeps the last approval history when that read fails transiently', async () => {
    const hook = renderHook(() => useChatSnapshot('chat', false));
    await act(async () => {});
    expect(hook.result.current.approvalHistory).toHaveLength(1);

    mocks.approvalHistory.mockRejectedValueOnce(new Error('offline'));
    await act(async () => { await hook.result.current.refresh(); });
    expect(hook.result.current.approvalHistory).toHaveLength(1);
  });
});

describe('useChatSnapshot Shell invocations', () => {
  const invocation = {
    invocationId: 'shell-1', originRunId: 'run-1', assistantMessageId: 2,
    toolName: 'executeScript', command: 'echo one', approvalTaskId: 'task_a',
    approvalStatus: 'approved', dispatchedTaskId: 'task_real',
    executionStatus: 'UNKNOWN', receiptAvailable: false,
  };
  const response = (item: typeof invocation) => ({ code: 200, data: [item] });

  it('accepts only a late receipt for the same task and suppresses stale pending SSE', async () => {
    mocks.approvalHistory.mockResolvedValue({ code: 404 });
    mocks.shellInvocations.mockResolvedValue(response(invocation));
    const hook = renderHook(() => useChatSnapshot('chat', false));
    await act(async () => {});
    expect(hook.result.current.approvalHistory[0]).toMatchObject({
      toolCallId: 'shell-1', dispatchedTaskId: 'task_real', state: 'UNKNOWN', approvalStatus: 'approved',
    });

    const refreshWith = async (item: typeof invocation) => {
      mocks.shellInvocations.mockResolvedValue(response(item));
      await act(async () => { await hook.result.current.refresh(); });
    };
    await refreshWith({ ...invocation, executionStatus: 'SUCCESS' });
    await refreshWith({ ...invocation, dispatchedTaskId: 'different_task', executionStatus: 'SUCCESS', receiptAvailable: true });
    expect(hook.result.current.shellInvocations[0]).toMatchObject(invocation);
    await refreshWith({ ...invocation, executionStatus: 'SUCCESS', receiptAvailable: true });
    await refreshWith({ ...invocation, executionStatus: 'PENDING', approvalStatus: 'pending' });

    await act(async () => {
      window.dispatchEvent(new CustomEvent(CHAT_SNAPSHOT_REFRESH_EVENT, {
        detail: { sessionId: 'chat', optimisticApproval: { id: 'task_a', name: 'stale pending' } },
      }));
    });
    expect(hook.result.current.approvals).toEqual([]);
    expect(hook.result.current.shellInvocations[0]).toMatchObject({
      dispatchedTaskId: 'task_real', executionStatus: 'SUCCESS', approvalStatus: 'approved', receiptAvailable: true,
    });
    expect(hook.result.current.approvalHistory[0].state).toBe('SUCCESS');
  });

  it('drops old session and account reads, and retains terminal facts when switching back', async () => {
    mocks.shellInvocations.mockResolvedValue(response({ ...invocation, executionStatus: 'SUCCESS', receiptAvailable: true }));
    const hook = renderHook(({ id }) => useChatSnapshot(id, false), { initialProps: { id: 'chat' } });
    await act(async () => {});
    let resolveSlow!: (value: unknown) => void;
    mocks.shellInvocations.mockReturnValueOnce(new Promise(resolve => { resolveSlow = resolve; }));
    let oldRequest!: Promise<void>;
    act(() => { oldRequest = hook.result.current.refresh(); });

    mocks.shellInvocations.mockResolvedValue({ code: 200, data: [] });
    hook.rerender({ id: 'other' });
    await act(async () => {});
    expect(hook.result.current.shellInvocations).toEqual([]);

    mocks.shellInvocations.mockResolvedValue(response(invocation));
    hook.rerender({ id: 'chat' });
    await act(async () => {});
    expect(hook.result.current.shellInvocations[0].executionStatus).toBe('SUCCESS');

    act(() => {
      ++mocks.epoch;
      for (const listener of mocks.listeners) listener();
    });
    await act(async () => {
      resolveSlow(response(invocation));
      await oldRequest;
    });
    expect(hook.result.current.shellInvocations).toEqual([]);
  });
});

describe('useChatSnapshot question decisions', () => {
  it('reattaches once after the streamed MCP lookup is approved automatically', async () => {
    const decision = { ...pendingQuestion, runId: 'original-run', requestType: 'MCP_APPROVAL',
      state: 'ANSWERED', automaticallyApproved: true };
    mocks.snapshot.mockResolvedValue({ code: 200, data: {
      approvals: [], questions: [], history: [decision], workStates: [],
    } });
    const resume = vi.fn();
    window.addEventListener('easyshell:chat-resumed', resume);
    try {
      const initialProps: { running: boolean; runId: string | null } = { running: true, runId: 'original-run' };
      const hook = renderHook(({ running, runId }) => useChatSnapshot('chat', running, runId), { initialProps });
      await act(async () => {});
      expect(resume).not.toHaveBeenCalled();

      hook.rerender({ running: false, runId: null });
      await act(async () => { await hook.result.current.refresh(); });
      expect(resume).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
        detail: { sessionId: 'chat', afterRunId: 'original-run' },
      }));
      expect(mocks.decide).not.toHaveBeenCalled();
    } finally {
      window.removeEventListener('easyshell:chat-resumed', resume);
    }
  });

  it('moves a decided question into history immediately and keeps the poll authoritative', async () => {
    const decided = {
      ...pendingQuestion, state: 'ANSWERED' as const, answerValues: ['yes'], version: 2,
    };
    mocks.decide.mockResolvedValue({ code: 200, data: { question: decided, suspended: false } });
    mocks.snapshot.mockResolvedValue({ code: 200, data: {
      approvals: [], questions: [], history: [], workStates: [],
    } });
    const hook = renderHook(() => useChatSnapshot('chat', true));
    await act(async () => {});

    let ok = false;
    await act(async () => {
      ok = await hook.result.current.decide('q_1', {
        action: 'ANSWER', values: ['yes'], expectedVersion: 1,
      });
    });

    expect(ok).toBe(true);
    expect(hook.result.current.questions).toEqual([]);
    expect(hook.result.current.history.map(item => [item.id, item.state])).toEqual([['q_1', 'ANSWERED']]);
  });
});

describe('useChatSnapshot stability, generation guard, and shell approval decisions', () => {
  it('rejects optimistic, child and stale automatic requests and never falls back to a manual decision on conflict', async () => {
    const pending = { sessionId: 'chat', name: 'Inspect', canConfirm: true, approvalStatus: 'pending', riskLevel: 'LOW' };
    const approvals = [{ ...pending, id: 'waiting' }, { ...pending, id: 'child-task', sessionId: 'child' }];
    mocks.snapshot.mockResolvedValue({ code: 200, data: { approvals, securityInvestigation: false } });
    mocks.automatic.mockResolvedValue({ code: 409 });
    const hook = renderHook((id: string) => useChatSnapshot(id, false), { initialProps: 'chat' });
    await act(async () => {});
    const original = hook.result.current.autoApprove;
    await act(async () => {
      await original('waiting', 0);
      await original('child-task', 1);
      await original('optimistic', 1, { name: 'Preview', sessionId: 'chat' });
    });
    expect(mocks.automatic).not.toHaveBeenCalled();
    hook.rerender('other');
    hook.rerender('chat');
    await act(async () => { await original('waiting', 1); });
    expect(mocks.automatic).not.toHaveBeenCalled();
    await act(async () => { expect((await hook.result.current.autoApprove('waiting', 7)).ok).toBe(false); });
    expect(mocks.automatic).toHaveBeenCalledExactlyOnceWith('chat', 'waiting', 7);
    expect(mocks.approve).not.toHaveBeenCalled();
    expect(hook.result.current.approvals).toEqual(approvals);
    await act(async () => { await hook.result.current.approve('waiting'); });
    expect(mocks.approve).toHaveBeenCalledExactlyOnceWith('waiting');
  });

  it('preserves state references when consecutive polls return identical data', async () => {
    const hook = renderHook(() => useChatSnapshot('chat', true));
    await act(async () => {});
    const initial = {
      approvals: hook.result.current.approvals,
      questions: hook.result.current.questions,
      history: hook.result.current.history,
      approvalHistory: hook.result.current.approvalHistory,
      workStates: hook.result.current.workStates,
    };

    await act(async () => { await hook.result.current.refresh(); });

    expect(hook.result.current.approvals).toBe(initial.approvals);
    expect(hook.result.current.questions).toBe(initial.questions);
    expect(hook.result.current.history).toBe(initial.history);
    expect(hook.result.current.approvalHistory).toBe(initial.approvalHistory);
    expect(hook.result.current.workStates).toBe(initial.workStates);
  });

  it('ignores out-of-order stale poll responses and preserves state on transient errors', async () => {
    let resolveSlow!: (value: unknown) => void;
    const slowPoll = new Promise(resolve => { resolveSlow = resolve; });
    mocks.snapshot
      .mockResolvedValueOnce({ code: 200, data: {
        approvals: [{ id: 'task_1', sessionId: 'chat', name: 'first', canConfirm: true }],
        questions: [pendingQuestion], history: [], workStates: [],
      } })
      .mockReturnValueOnce(slowPoll)
      .mockResolvedValueOnce({ code: 200, data: {
        approvals: [{ id: 'task_2', sessionId: 'chat', name: 'newer', canConfirm: true }],
        questions: [], history: [], workStates: [],
      } })
      .mockRejectedValueOnce(new Error('network blip'));

    const hook = renderHook(() => useChatSnapshot('chat', true));
    await act(async () => {});
    expect(hook.result.current.approvals.map(item => item.id)).toEqual(['task_1']);

    let slowPromise!: Promise<void>;
    act(() => { slowPromise = hook.result.current.refresh(); });
    await act(async () => { await hook.result.current.refresh(); });
    expect(hook.result.current.approvals.map(item => item.id)).toEqual(['task_2']);

    // Stale slow poll resolves after the newer poll: must be discarded.
    await act(async () => {
      resolveSlow({ code: 200, data: {
        approvals: [{ id: 'task_stale', sessionId: 'chat', name: 'stale', canConfirm: true }],
        questions: [pendingQuestion], history: [], workStates: [],
      } });
      await slowPromise;
    });
    expect(hook.result.current.approvals.map(item => item.id)).toEqual(['task_2']);

    // Transient poll failure keeps the last known approvals instead of clearing them.
    await act(async () => { await hook.result.current.refresh(); });
    expect(hook.result.current.approvals.map(item => item.id)).toEqual(['task_2']);
  });

  it('deduplicates per-task approval decisions, emits chat-resumed on suspended, and blocks stale polls from reverting', async () => {
    let resolveApprove!: (value: unknown) => void;
    mocks.approve.mockReturnValueOnce(new Promise(resolve => { resolveApprove = resolve; }));
    mocks.snapshot.mockResolvedValue({ code: 200, data: {
      approvals: [
        { id: 'task_a', sessionId: 'chat', name: 'restart nginx', canConfirm: true },
        { id: 'task_b', sessionId: 'chat', name: 'reload haproxy', canConfirm: true },
      ],
      questions: [], history: [], workStates: [],
    } });
    const resumed = vi.fn();
    window.addEventListener('easyshell:chat-resumed', resumed);

    try {
      const hook = renderHook(() => useChatSnapshot('chat', true));
      await act(async () => {});

      let firstCall!: Promise<unknown>;
      let duplicateCall!: Promise<unknown>;
      act(() => {
        firstCall = hook.result.current.approve('task_a');
        duplicateCall = hook.result.current.approve('task_a');
      });
      expect(mocks.approve).toHaveBeenCalledTimes(1);
      expect(hook.result.current.decidingTaskIds.has('task_a')).toBe(true);
      expect(hook.result.current.decidingTaskIds.has('task_b')).toBe(false);
      await expect(duplicateCall).resolves.toMatchObject({ ok: false, duplicate: true });

      // Even if the next poll still reports task_a pending, the local terminal decision wins.
      await act(async () => {
        resolveApprove({ code: 200, data: { suspended: true, suspendedRunId: 'run-suspended', resumedRunId: 'run-resumed' } });
        await firstCall;
      });
      expect(hook.result.current.decidingTaskIds.size).toBe(0);
      expect(hook.result.current.approvals.map(item => item.id)).toEqual(['task_b']);
      expect(hook.result.current.approvalHistory.find(item => item.taskId === 'task_a')?.approvalStatus).toBe('approved');
      expect(resumed).toHaveBeenCalledOnce();
      expect((resumed.mock.calls[0][0] as CustomEvent).detail).toEqual({
        sessionId: 'chat', runId: 'run-resumed', afterRunId: 'run-suspended',
      });
    } finally {
      window.removeEventListener('easyshell:chat-resumed', resumed);
    }
  });

  it('reconciles via read-only refresh on network error without retrying POST and refreshes on event hint', async () => {
    mocks.approve.mockRejectedValueOnce(new Error('connection reset'));
    const hook = renderHook(() => useChatSnapshot('chat', true));
    await act(async () => {});
    const initialReads = mocks.snapshot.mock.calls.length;

    let outcome: unknown;
    await act(async () => { outcome = await hook.result.current.approve('task_err'); });
    expect(outcome).toEqual({ ok: false });
    expect(mocks.approve).toHaveBeenCalledTimes(1);
    expect(mocks.snapshot.mock.calls.length).toBeGreaterThan(initialReads);

    const beforeHint = mocks.snapshot.mock.calls.length;
    await act(async () => {
      window.dispatchEvent(new CustomEvent(CHAT_SNAPSHOT_REFRESH_EVENT, { detail: { sessionId: 'other' } }));
    });
    expect(mocks.snapshot.mock.calls.length).toBe(beforeHint);

    await act(async () => {
      window.dispatchEvent(new CustomEvent(CHAT_SNAPSHOT_REFRESH_EVENT, { detail: { sessionId: 'chat' } }));
    });
    expect(mocks.snapshot.mock.calls.length).toBe(beforeHint + 1);
  });

  it('shares one decision between a live-only approval and the later snapshot card', async () => {
    let accepted!: (value: unknown) => void;
    mocks.approve.mockReturnValueOnce(new Promise(resolve => { accepted = resolve; }));
    const hook = renderHook(() => useChatSnapshot('chat', true));
    await act(async () => {});
    let initial!: Promise<unknown>;
    act(() => { initial = hook.result.current.approve('live', { name: 'Live approval', sessionId: 'chat', runId: 'run' }); });
    mocks.snapshot.mockResolvedValue({ code: 200, data: {
      approvals: [{ id: 'live', sessionId: 'chat', name: 'Snapshot approval', approvalStatus: 'pending', canConfirm: true }],
      questions: [], history: [], workStates: [],
    } });
    await act(async () => { await hook.result.current.refresh(); });
    await expect(hook.result.current.reject('live')).resolves.toMatchObject({ duplicate: true });
    expect(mocks.approve).toHaveBeenCalledOnce();
    expect(mocks.reject).not.toHaveBeenCalled();
    await act(async () => {
      accepted({ code: 200 });
      await initial;
    });
    expect(hook.result.current.approvals.some(item => item.id === 'live')).toBe(false);
    expect(hook.result.current.approvalHistory).toContainEqual(expect.objectContaining({ taskId: 'live', approvalStatus: 'approved' }));
  });

  it('keeps task ownership through A/B/A and prevents a prior account from clearing a new decision', async () => {
    let finishA!: (value: unknown) => void;
    let finishNewAccount!: (value: unknown) => void;
    mocks.approve
      .mockReturnValueOnce(new Promise(resolve => { finishA = resolve; }))
      .mockReturnValueOnce(new Promise(resolve => { finishNewAccount = resolve; }));
    const hook = renderHook(({ id }) => useChatSnapshot(id, true), { initialProps: { id: 'a' } });
    await act(async () => {});
    let original!: Promise<unknown>;
    act(() => { original = hook.result.current.approve('task-a'); });
    hook.rerender({ id: 'b' });
    expect(hook.result.current.decidingTaskIds.has('task-a')).toBe(false);
    hook.rerender({ id: 'a' });
    expect(hook.result.current.decidingTaskIds.has('task-a')).toBe(true);
    await expect(hook.result.current.reject('task-a')).resolves.toMatchObject({ duplicate: true });
    expect(mocks.reject).not.toHaveBeenCalled();

    act(() => { mocks.epoch++; mocks.listeners.forEach(listener => listener()); });
    expect(hook.result.current.decidingTaskIds.size).toBe(0);
    let replacement!: Promise<unknown>;
    act(() => { replacement = hook.result.current.approve('task-a'); });
    await act(async () => { finishA({ code: 200 }); await original; });
    expect(hook.result.current.decidingTaskIds.has('task-a')).toBe(true);
    await expect(hook.result.current.reject('task-a')).resolves.toMatchObject({ duplicate: true });
    await act(async () => { finishNewAccount({ code: 200 }); await replacement; });
    expect(hook.result.current.decidingTaskIds.size).toBe(0);
    expect(mocks.approve).toHaveBeenCalledTimes(2);
  });

  it('does not append child-session approval decisions into the parent session approvalHistory', async () => {
    mocks.snapshot.mockResolvedValue({ code: 200, data: {
      approvals: [
        { id: 'task_child', sessionId: 'child-1', name: 'child cleanup', canConfirm: true },
      ],
      questions: [], history: [], workStates: [],
    } });
    mocks.approvalHistory.mockResolvedValue({ code: 200, data: [] });
    mocks.approve.mockResolvedValueOnce({ code: 200, data: { suspended: false } });

    const hook = renderHook(() => useChatSnapshot('parent-1', true));
    await act(async () => {});
    expect(hook.result.current.approvals.map(item => item.id)).toEqual(['task_child']);

    await act(async () => { await hook.result.current.approve('task_child'); });
    expect(hook.result.current.approvals).toEqual([]);
    expect(hook.result.current.approvalHistory).toEqual([]);
  });
});
