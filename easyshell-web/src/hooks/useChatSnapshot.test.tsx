import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, render, renderHook } from '@testing-library/react';
import { StrictMode } from 'react';
import { VerifiedSessionContext } from '../contexts/verifiedSession';
import { ChatQuestionTimelineCard } from '../pages/ai/chat/ChatQuestionsDock';
import { CHAT_SNAPSHOT_REFRESH_EVENT, useChatSnapshot } from './useChatSnapshot';

const mocks = vi.hoisted(() => ({
  epoch: 0,
  listeners: new Set<() => void>(),
  snapshot: vi.fn(),
  earlier: vi.fn(),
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
vi.mock('../api/questions', () => ({ decideChatQuestion: mocks.decide, earlierQuestions: mocks.earlier }));
vi.mock('../api/work', () => ({ getChatWork: mocks.work, actOnChatWork: mocks.act }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));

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

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  vi.useRealTimers();
  vi.restoreAllMocks();
});

function deferred() {
  let resolve!: (value: unknown) => void;
  const promise = new Promise<unknown>(complete => { resolve = complete; });
  return { promise, resolve };
}

function setHidden(hidden: boolean) {
  vi.spyOn(document, 'hidden', 'get').mockReturnValue(hidden);
  document.dispatchEvent(new Event('visibilitychange'));
}

describe('local question timing', () => {
  function clock() {
    vi.useFakeTimers();
    const measure = vi.fn();
    const clearMeasures = vi.fn();
    vi.stubGlobal('performance', { now: performance.now.bind(performance), measure, clearMeasures });
    return { measure, clearMeasures };
  }

  it('only counts a stable mounted restore once across StrictMode, polling and slot changes', async () => {
    const { measure } = clock();
    vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
    function Timeline({ show }: { show: boolean }) {
      const { questions, questionMounted, decide } = useChatSnapshot('chat', false);
      return show && questions[0] ? <ChatQuestionTimelineCard question={questions[0]} currentSessionId="chat"
        busy={false} onDecide={decide} onMounted={questionMounted} /> : null;
    }
    const view = render(<StrictMode><Timeline show={false} /></StrictMode>);
    await act(async () => {});
    await act(() => vi.advanceTimersByTimeAsync(100));
    view.rerender(<StrictMode><Timeline show /></StrictMode>);
    await act(() => vi.advanceTimersByTimeAsync(16));
    view.rerender(<StrictMode><Timeline show={false} /></StrictMode>);
    await act(() => vi.advanceTimersByTimeAsync(100));
    expect(measure).not.toHaveBeenCalled();
    view.rerender(<StrictMode><Timeline show /></StrictMode>);
    await act(() => vi.advanceTimersByTimeAsync(8100));
    view.rerender(<StrictMode><Timeline show={false} /></StrictMode>);
    view.rerender(<StrictMode><Timeline show /></StrictMode>);
    await act(() => vi.advanceTimersByTimeAsync(100));
    expect(mocks.snapshot).toHaveBeenCalledTimes(2);
    expect(measure.mock.calls).toEqual([['easyshell.chat.question.restore.pending', { start: 0 }]]);
  });

  it('drops scheduled samples after A-B-A, account change or a hidden page', async () => {
    const { measure } = clock();
    const hook = renderHook((id: string) => useChatSnapshot(id, false), { initialProps: 'chat' });
    await act(async () => {});
    hook.result.current.questionMounted(pendingQuestion);
    hook.rerender('other');
    hook.rerender('chat');
    await act(async () => {});
    await act(() => vi.advanceTimersByTimeAsync(40));
    hook.result.current.questionMounted(pendingQuestion);
    act(() => setHidden(true));
    await act(() => vi.advanceTimersByTimeAsync(40));
    await act(async () => setHidden(false));
    hook.result.current.questionMounted(pendingQuestion);
    mocks.epoch++;
    await act(() => vi.advanceTimersByTimeAsync(40));
    expect(measure).not.toHaveBeenCalled();
  });

  it('samples the selected session even after many pending descendant questions', async () => {
    const { measure } = clock();
    const children = Array.from({ length: 40 }, (_, i) => ({ ...pendingQuestion, sessionId: 'child', id: `child-${i}` }));
    mocks.snapshot.mockResolvedValueOnce({ code: 200, data: { approvals: [], questions: [...children, pendingQuestion] } });
    const hook = renderHook(() => useChatSnapshot('chat', false));
    await act(async () => {});
    hook.result.current.questionMounted(pendingQuestion);
    await act(() => vi.advanceTimersByTimeAsync(50));
    expect(measure).toHaveBeenCalledWith('easyshell.chat.question.restore.pending', { start: 0 });
  });

  it('keeps the original stream read through teardown and ignores unrelated run cards', async () => {
    const { measure } = clock();
    const request = deferred();
    const live = { ...pendingQuestion, runId: 'live' };
    const other = { ...pendingQuestion, id: 'old', runId: 'earlier' };
    const snapshot = { code: 200, data: { approvals: [], questions: [live, other], history: [] } };
    mocks.snapshot.mockResolvedValueOnce({ code: 200, data: { approvals: [], questions: [] } })
      .mockReturnValueOnce(request.promise).mockResolvedValueOnce(snapshot);
    const hook = renderHook((running: boolean) => useChatSnapshot('chat', running, running ? 'live' : null),
      { initialProps: false });
    await act(() => vi.advanceTimersByTimeAsync(100));
    hook.rerender(true);
    await act(() => vi.advanceTimersByTimeAsync(200));
    hook.rerender(false);
    await act(async () => { request.resolve(snapshot); });
    for (const card of hook.result.current.questions) hook.result.current.questionMounted(card);
    await act(() => vi.advanceTimersByTimeAsync(50));
    expect(measure.mock.calls).toEqual([['easyshell.chat.question.stream.pending', { start: 100 }]]);
  });

  it('coalesces repeated snapshot failures, redacts errors and tolerates blocked User Timing', async () => {
    const { measure, clearMeasures } = clock();
    const privateError = { isAxiosError: true, code: 'ERR_NETWORK', message: 'private-value' };
    mocks.snapshot.mockRejectedValueOnce(privateError).mockRejectedValueOnce(privateError);
    const hook = renderHook(() => useChatSnapshot('chat', false));
    await act(async () => {});
    await act(() => vi.advanceTimersByTimeAsync(16000));
    expect(hook.result.current.questions).toEqual([pendingQuestion]);
    mocks.decide.mockRejectedValueOnce({ ...privateError, code: 'ETIMEDOUT' });
    await act(async () => { expect(await hook.result.current.decide('q_1', { action: 'SKIP', expectedVersion: 1 })).toBe(false); });
    expect(measure.mock.calls).toEqual([
      ['easyshell.chat.question.snapshot.failure.network', { start: 0 }],
      ['easyshell.chat.question.decision.failure.timeout', { start: 16000 }],
    ]);
    clearMeasures.mockImplementation(() => { throw new Error('blocked'); });
    mocks.snapshot.mockResolvedValueOnce({ code: 503, message: 'private-value' });
    await act(async () => { await hook.result.current.refresh(); });
    expect(clearMeasures).toHaveBeenLastCalledWith('easyshell.chat.question.snapshot.failure.response');
    expect(hook.result.current.questions).toEqual([pendingQuestion]);
  });
});

describe('session reads and account work', () => {
  it('replaces the owner of pending decisions, Shell receipts and work even when the epoch and locator match', async () => {
    const delayed = deferred();
    const decision = deferred();
    const fresh = deferred();
    let userId = 11;
    const wrapper = ({ children }: React.PropsWithChildren) =>
      <VerifiedSessionContext.Provider value={{ epoch: mocks.epoch, userId }}>{children}</VerifiedSessionContext.Provider>;
    mocks.work.mockResolvedValueOnce({ code: 200, data: [{ sessionId: 'chat', state: 'DONE' }] })
      .mockReturnValueOnce(fresh.promise);
    mocks.snapshot.mockResolvedValueOnce({ code: 200, data: { opsSession: 'INCIDENT', questions: [pendingQuestion],
      history: [], approvals: [{ id: 'same', sessionId: 'chat' }] } }).mockReturnValueOnce(delayed.promise)
      .mockResolvedValue({ code: 200, data: { approvals: [{ id: 'same', sessionId: 'chat' }], questions: [], history: [] } });
    mocks.approvalHistory.mockResolvedValueOnce({ code: 200, data: [{ taskId: 'old', approvalStatus: 'approved' }] })
      .mockResolvedValue({ code: 200, data: [] });
    mocks.shellInvocations.mockResolvedValueOnce({ code: 200, data: [
      { invocationId: 'old', toolName: 'executeScript', command: 'old', executionStatus: 'SUCCESS', receiptAvailable: true },
    ] }).mockResolvedValue({ code: 200, data: [] });
    mocks.approve.mockReturnValueOnce(decision.promise);
    const hook = renderHook(() => useChatSnapshot('chat', false), { wrapper });
    await act(async () => {});
    const first = hook.result.current;
    expect(first.workStates.chat.state).toBe('DONE');
    expect(first.shellInvocations).toHaveLength(1);
    expect(first.opsSession).toBe('INCIDENT');
    act(() => { void first.refresh(); void first.approve('same'); });
    expect(hook.result.current.decidingTaskIds.has('same')).toBe(true);
    userId = 22;
    hook.rerender();
    expect(hook.result.current.workStates).toEqual({});
    expect(hook.result.current.decidingTaskIds.size).toBe(0);
    expect(hook.result.current.shellInvocations).toEqual([]);
    await act(async () => {
      fresh.resolve({ code: 200, data: [{ sessionId: 'chat', state: 'IN_WORK' }] });
      delayed.resolve({ code: 200, data: { opsSession: 'INCIDENT', questions: [pendingQuestion], approvals: [], history: [] } });
      decision.resolve({ code: 200 });
    });
    expect(hook.result.current.opsSession).toBeUndefined();
    expect(hook.result.current.questions).toEqual([]);
    expect(hook.result.current.approvalHistory).toEqual([]);
    expect(hook.result.current.workStates.chat.state).toBe('IN_WORK');
    await expect(first.act('chat', 'DONE')).resolves.toBe(false);
    await expect(first.reject('same')).resolves.toMatchObject({ ok: false });
    expect(mocks.act).not.toHaveBeenCalled();
    expect(mocks.reject).not.toHaveBeenCalled();
    await act(async () => { expect(await hook.result.current.approve('same')).toMatchObject({ ok: true }); });
    expect(mocks.approve).toHaveBeenCalledTimes(2);
  });

  it('reopens an exhausted history after a full window turns over, even during an earlier page read', async () => {
    const page = (start: number) => Array.from({ length: 200 }, (_, i) => ({ ...pendingQuestion,
      id: `q-${start + i}`, state: 'ANSWERED' }));
    const snapshot = (start: number) => ({ code: 200, data: { approvals: [], questions: [], history: page(start) } });
    mocks.snapshot.mockResolvedValueOnce(snapshot(0)).mockResolvedValueOnce(snapshot(201)).mockResolvedValueOnce(snapshot(402));
    const { result } = renderHook(() => useChatSnapshot('chat', false));
    await act(async () => {});
    mocks.earlier.mockResolvedValueOnce({ code: 200, data: [] });
    await act(async () => { await result.current.loadOlderQuestions(); });
    expect(result.current.hasOlderQuestions).toBe(false);
    await act(async () => result.current.refresh());
    const slow = deferred();
    mocks.earlier.mockReturnValueOnce(slow.promise);
    act(() => { void result.current.loadOlderQuestions(); });
    await act(async () => result.current.refresh());
    await act(async () => slow.resolve({ code: 200, data: page(1) }));
    mocks.earlier.mockResolvedValueOnce({ code: 200, data: page(202) });
    await act(async () => { await result.current.loadOlderQuestions(); });
    expect(mocks.earlier).toHaveBeenLastCalledWith('chat', expect.objectContaining({ id: 'q-402' }));
    expect(new Set(result.current.history.map(item => item.id)).size).toBe(602);
  });

  it('uses the original tree cursor once, preserving timestamp precision and exhaustion across polls', async () => {
    const history = Array.from({ length: 200 }, (_, i) => ({ ...pendingQuestion, state: 'ANSWERED',
      id: `child-${i}`, sessionId: 'child', createdAt: '2026-11-18T10:00:00.123456+08:00' }));
    mocks.snapshot.mockResolvedValue({ code: 200, data: { approvals: [], questions: [], history } });
    const page = deferred();
    mocks.earlier.mockReturnValueOnce(page.promise);
    const { result } = renderHook(() => useChatSnapshot('chat', false));
    await act(async () => {});
    expect(result.current.hasOlderQuestions).toBe(true);
    act(() => { void result.current.loadOlderQuestions(); void result.current.loadOlderQuestions(); });
    expect(mocks.earlier).toHaveBeenCalledOnce();
    expect(mocks.earlier).toHaveBeenCalledWith('chat', { id: history[0].id, createdAt: history[0].createdAt });
    await act(async () => page.resolve({ code: 200, data: [{ ...pendingQuestion, state: 'ANSWERED' }] }));
    await act(async () => result.current.refresh());
    expect(result.current.history).toHaveLength(201);
    expect(result.current.history[0].sessionId).toBe('chat');
    expect(result.current.hasOlderQuestions).toBe(false);
  });

  it('keeps a failed page retryable and discards a late page after navigation', async () => {
    const history = Array.from({ length: 200 }, (_, i) => ({ ...pendingQuestion, id: `q-${i}`, state: 'EXPIRED' }));
    mocks.snapshot.mockResolvedValueOnce({ code: 200, data: { approvals: [], questions: [], history } });
    const page = deferred();
    mocks.earlier.mockRejectedValueOnce(new Error()).mockReturnValueOnce(page.promise);
    const { result, rerender } = renderHook((id: string) => useChatSnapshot(id, false), { initialProps: 'chat' });
    await act(async () => {});
    await act(async () => { expect(await result.current.loadOlderQuestions()).toBe(false); });
    expect(result.current.hasOlderQuestions).toBe(true);
    act(() => { void result.current.loadOlderQuestions(); });
    rerender('different');
    await act(async () => page.resolve({ code: 200, data: [history[0]] }));
    expect(result.current.history).toEqual([]);
    expect(result.current.loadingOlderQuestions).toBe(false);
    expect(result.current.hasOlderQuestions).toBe(false);
  });

  it('delivers questions and history without waiting for either auxiliary read or account work', async () => {
    const shell = deferred();
    const approvals = deferred();
    const work = deferred();
    mocks.shellInvocations.mockReturnValueOnce(shell.promise);
    mocks.approvalHistory.mockReturnValueOnce(approvals.promise);
    mocks.work.mockReturnValueOnce(work.promise);
    const history = [{ ...pendingQuestion, id: 'answered', state: 'ANSWERED' }];
    mocks.snapshot.mockResolvedValueOnce({ code: 200, data: { approvals: [], questions: [pendingQuestion], history } });
    const hook = renderHook(() => useChatSnapshot('chat', false));
    await act(async () => {});
    expect(hook.result.current.questions).toEqual([pendingQuestion]);
    expect(hook.result.current.history).toEqual(history);
    expect(hook.result.current.approvalHistory).toEqual([]);

    const item = { taskId: 'done', state: 'SUCCESS', approvalStatus: 'approved' };
    await act(async () => { approvals.resolve({ code: 200, data: [item] }); });
    expect(hook.result.current.approvalHistory).toEqual([item]);
    mocks.snapshot.mockRejectedValueOnce(new Error('offline'));
    await act(async () => { await hook.result.current.refresh(); });
    expect(hook.result.current.questions).toEqual([pendingQuestion]);
    expect(hook.result.current.approvalHistory).toContainEqual(item);
    expect(mocks.shellInvocations).toHaveBeenCalledOnce();
    await act(async () => {
      shell.resolve({ code: 500 });
      work.resolve({ code: 500 });
    });
    expect(hook.result.current.history).toEqual(history);
  });

  it('coalesces hints during an in-flight poll and preserves an optimistic approval through the handoff', async () => {
    vi.useFakeTimers();
    const first = deferred();
    const next = deferred();
    const slowShell = deferred();
    mocks.snapshot.mockReturnValueOnce(first.promise).mockReturnValueOnce(next.promise);
    mocks.shellInvocations.mockReturnValueOnce(slowShell.promise);
    const hook = renderHook((running: boolean) => useChatSnapshot('chat', running), { initialProps: true });
    await act(async () => {});
    const optimisticApproval = { id: 'new', sessionId: 'chat', canConfirm: false, name: 'Review' };
    act(() => {
      for (let i = 0; i < 20; i++) window.dispatchEvent(new CustomEvent(CHAT_SNAPSHOT_REFRESH_EVENT, {
        detail: { sessionId: 'chat', optimisticApproval },
      }));
    });
    hook.rerender(false);
    await act(async () => { await vi.advanceTimersByTimeAsync(1000); });
    expect(mocks.snapshot).toHaveBeenCalledOnce();
    expect(mocks.shellInvocations).toHaveBeenCalledOnce();
    expect(hook.result.current.approvals).toEqual([optimisticApproval]);
    await act(async () => { first.resolve({ code: 200, data: { approvals: [], questions: [] } }); });
    expect(mocks.snapshot).toHaveBeenCalledTimes(2);
    expect(hook.result.current.approvals).toEqual([optimisticApproval]);
    expect(hook.result.current.confirmedApprovals).toEqual([]);
    const confirmed = { ...optimisticApproval, canConfirm: true, riskLevel: 'HIGH' };
    await act(async () => { next.resolve({ code: 200, data: { approvals: [confirmed], questions: [pendingQuestion] } }); });
    expect(hook.result.current.approvals).toEqual([confirmed]);
    expect(hook.result.current.questions).toEqual([pendingQuestion]);
    await act(async () => { slowShell.resolve({ code: 200, data: [] }); });
    expect(mocks.shellInvocations).toHaveBeenCalledTimes(2);
    expect(mocks.snapshot).toHaveBeenCalledTimes(2);
    expect(mocks.work).toHaveBeenCalledOnce();
  });

  it('bounds rapid switches and discards queued work and answers from departed views, including the first A', async () => {
    const a = deferred();
    const b = deferred();
    const c = deferred();
    mocks.snapshot.mockReturnValueOnce(a.promise).mockReturnValueOnce(b.promise).mockReturnValueOnce(c.promise);
    const hook = renderHook((id: string) => useChatSnapshot(id, false), { initialProps: 'chat' });
    await act(async () => {
      await Promise.resolve();
      window.dispatchEvent(new CustomEvent(CHAT_SNAPSHOT_REFRESH_EVENT));
    });
    for (const id of ['b', 'c', 'd', 'e', 'chat']) {
      hook.rerender(id);
      await act(async () => {});
    }
    expect(mocks.snapshot.mock.calls.map(call => call[0])).toEqual(['chat', 'b', 'c']);
    await act(async () => { c.resolve({ code: 500 }); });
    expect(mocks.snapshot.mock.calls.map(call => call[0])).toEqual(['chat', 'b', 'c', 'chat']);
    expect(hook.result.current.questions).toEqual([pendingQuestion]);
    await act(async () => {
      a.resolve({ code: 200, data: { approvals: [{ id: 'stale' }], questions: [], history: [pendingQuestion] } });
      b.resolve({ code: 500 });
    });
    expect(mocks.snapshot).toHaveBeenCalledTimes(4);
    expect(mocks.work).toHaveBeenCalledOnce();
    expect(hook.result.current.confirmedApprovals).toEqual([]);
    expect(hook.result.current.questions).toEqual([pendingQuestion]);
    expect(hook.result.current.history).toEqual([]);
  });

  it('keeps account work across drafts and switches, and coalesces VIEW without reading a departed chat', async () => {
    vi.useFakeTimers();
    const row = { sessionId: 'a', state: 'IN_WORK', unreadCount: 2 };
    const view = deferred();
    mocks.act.mockReturnValueOnce(view.promise);
    mocks.work.mockResolvedValueOnce({ code: 200, data: [row] });
    const hook = renderHook((id: string | null) => useChatSnapshot(id, false), { initialProps: null as string | null });
    await act(async () => {});
    expect(hook.result.current.workStates.a).toEqual(row);
    expect(mocks.snapshot).not.toHaveBeenCalled();
    hook.rerender('a');
    await act(async () => {});
    const oldView = hook.result.current;
    act(() => { void oldView.act('b', 'VIEW'); });
    hook.rerender('b');
    await act(async () => {
      view.resolve({ code: 200 });
      await oldView.refresh();
      await hook.result.current.act('c', 'VIEW');
    });
    hook.rerender('c');
    await act(async () => {});
    expect(hook.result.current.workStates.a).toEqual(row);
    expect(mocks.work).toHaveBeenCalledOnce();
    await act(async () => { await vi.advanceTimersByTimeAsync(4000); });
    expect(mocks.work).toHaveBeenCalledTimes(2);
    for (const read of [mocks.snapshot, mocks.approvalHistory, mocks.shellInvocations]) {
      expect(read.mock.calls.map(call => call[0])).toEqual(['a', 'b', 'c']);
    }
    await act(async () => {
      await hook.result.current.act('c', 'DONE');
      await hook.result.current.act('b', 'REOPEN');
      await vi.advanceTimersByTimeAsync(250);
    });
    expect(mocks.work).toHaveBeenCalledTimes(3);
    expect(mocks.snapshot).toHaveBeenCalledTimes(3);
  });

  it('serializes work invalidations and rejects a late account response and action', async () => {
    vi.useFakeTimers();
    const oldWork = deferred();
    const oldAction = deferred();
    const current = { sessionId: 'new', state: 'IN_WORK' };
    mocks.work.mockReturnValueOnce(oldWork.promise).mockResolvedValueOnce({ code: 200, data: [current] });
    const hook = renderHook(() => useChatSnapshot('chat', false));
    await act(async () => {
      await hook.result.current.act('chat', 'DONE');
      await vi.advanceTimersByTimeAsync(1000);
    });
    expect(mocks.work).toHaveBeenCalledOnce();
    mocks.act.mockReturnValueOnce(oldAction.promise);
    act(() => { void hook.result.current.act('chat', 'REOPEN'); });
    await act(async () => { ++mocks.epoch; mocks.listeners.forEach(listener => listener()); });
    expect(hook.result.current.workStates).toEqual({ new: current });
    await act(async () => {
      oldWork.resolve({ code: 200, data: [{ sessionId: 'old' }] });
      oldAction.resolve({ code: 200 });
      await vi.advanceTimersByTimeAsync(4000);
    });
    expect(mocks.work).toHaveBeenCalledTimes(2);
    expect(hook.result.current.workStates).toEqual({ new: current });
  });

  it('applies only a post-mutation work read if the initial list was still in flight', async () => {
    vi.useFakeTimers();
    const slow = deferred();
    const fresh = { sessionId: 'chat', state: 'DONE' };
    mocks.work.mockReturnValueOnce(slow.promise).mockResolvedValueOnce({ code: 200, data: [fresh] });
    const hook = renderHook(() => useChatSnapshot('chat', false));
    await act(async () => {});
    await act(async () => {
      await hook.result.current.act('chat', 'DONE');
      slow.resolve({ code: 200, data: [{ ...fresh, state: 'IN_WORK' }] });
    });
    expect(hook.result.current.workStates).toEqual({});
    await act(async () => { await vi.advanceTimersByTimeAsync(1000); });
    expect(hook.result.current.workStates).toEqual({ chat: fresh });
    expect(mocks.snapshot).toHaveBeenCalledOnce();
    expect(mocks.work).toHaveBeenCalledTimes(2);
  });

  it('reuses foreground reconciliation when the returning tab discovers a running session', async () => {
    vi.useFakeTimers();
    setHidden(true);
    const hook = renderHook((running: boolean) => useChatSnapshot('chat', running), { initialProps: false });
    await act(async () => { setHidden(false); });
    const reads = [mocks.snapshot, mocks.approvalHistory, mocks.shellInvocations];
    for (const read of reads) expect(read).toHaveBeenCalledOnce();
    hook.rerender(true);
    await act(async () => { await vi.advanceTimersByTimeAsync(2999); });
    for (const read of reads) expect(read).toHaveBeenCalledOnce();
    await act(async () => { await vi.advanceTimersByTimeAsync(1); });
    for (const read of reads) expect(read).toHaveBeenCalledTimes(2);
    hook.rerender(false);
    await act(async () => {});
    for (const read of reads) expect(read).toHaveBeenCalledTimes(3);
  });

  it('does no hidden reads, reconciles once on resume, and polls work independently of streaming', async () => {
    vi.useFakeTimers();
    setHidden(true);
    const hook = renderHook(() => useChatSnapshot('chat', true));
    const reads = [mocks.snapshot, mocks.approvalHistory, mocks.shellInvocations, mocks.work];
    await act(async () => {
      window.dispatchEvent(new CustomEvent(CHAT_SNAPSHOT_REFRESH_EVENT));
      await hook.result.current.refresh();
      await vi.advanceTimersByTimeAsync(30_000);
    });
    for (const read of reads) expect(read).not.toHaveBeenCalled();
    await act(async () => { setHidden(false); });
    for (const read of reads) expect(read).toHaveBeenCalledOnce();
    await act(async () => { await vi.advanceTimersByTimeAsync(9000); });
    expect(mocks.snapshot).toHaveBeenCalledTimes(4);
    expect(mocks.work).toHaveBeenCalledOnce();
    await act(async () => {
      setHidden(true);
      await vi.advanceTimersByTimeAsync(30_000);
      setHidden(false);
    });
    expect(mocks.snapshot).toHaveBeenCalledTimes(5);
    expect(mocks.work).toHaveBeenCalledTimes(2);
  });
});

it('uses the investigation marker only for the selected session', async () => {
  mocks.snapshot.mockImplementation(async (id: string) => ({
    code: 200,
    data: { approvals: [], questions: [], history: [], workStates: [], securityInvestigation: id === 'manual',
      opsSession: id === 'opaque' ? 'INCIDENT' : null },
  }));
  const hook = renderHook(({ id }) => useChatSnapshot(id, false), { initialProps: { id: 'ordinary' } });
  await act(async () => {});
  expect(hook.result.current.securityInvestigation).toBe(false);

  hook.rerender({ id: 'opaque' });
  await act(async () => {});
  expect(hook.result.current.opsSession).toBe('INCIDENT');
  hook.rerender({ id: 'manual' });
  expect(hook.result.current.opsSession).toBeUndefined();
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
  it('clears the run-ended warning on a new run without reviving it when that run stops', async () => {
    mocks.decide.mockResolvedValueOnce({ code: 409, errorCode: 'QUESTION_RUN_ENDED' });
    const hook = renderHook((running: boolean) => useChatSnapshot('chat', running), { initialProps: false });
    await act(async () => {});
    await act(async () => { await hook.result.current.decide('q_1', { action: 'SKIP', expectedVersion: 1 }); });
    expect(hook.result.current.runEnded).toBe(true);
    hook.rerender(true);
    expect(hook.result.current.runEnded).toBe(false);
    hook.rerender(false);
    expect(hook.result.current.runEnded).toBe(false);
    await act(async () => {});
  });

  it('ignores an old answer and its cleanup after A/B/A while the new view is submitting', async () => {
    const first = deferred();
    const second = deferred();
    mocks.decide.mockReturnValueOnce(first.promise).mockReturnValueOnce(second.promise);
    const hook = renderHook((id: string) => useChatSnapshot(id, false), { initialProps: 'chat' });
    await act(async () => {});
    const old = hook.result.current;
    const decision = { action: 'SKIP' as const, expectedVersion: 1 };
    act(() => { void old.decide('old', decision); });
    hook.rerender('other');
    await act(async () => {});
    hook.rerender('chat');
    await act(async () => {});
    const resumed = vi.fn();
    window.addEventListener('easyshell:chat-resumed', resumed);
    try {
      act(() => { void hook.result.current.decide('new', decision); });
      await act(async () => {
        expect(await old.decide('old', decision)).toBe(false);
        first.resolve({ code: 200, data: { question: { ...pendingQuestion, state: 'SKIPPED' }, suspended: true } });
      });
      expect(mocks.decide).toHaveBeenCalledTimes(2);
      expect(mocks.snapshot).toHaveBeenCalledTimes(3);
      expect(resumed).not.toHaveBeenCalled();
      expect(hook.result.current.answering).toBe('new');
      expect(hook.result.current.history).toEqual([]);
      await act(async () => { second.resolve({ code: 409, errorCode: 'QUESTION_RUN_ENDED' }); });
      expect(hook.result.current.answering).toBeNull();
      expect(hook.result.current.runEnded).toBe(true);
    } finally {
      window.removeEventListener('easyshell:chat-resumed', resumed);
    }
  });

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

  it('joins duplicate polls, invalidates pre-resume reads and preserves state on transient errors', async () => {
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
    act(() => {
      slowPromise = hook.result.current.refresh();
      void hook.result.current.refresh();
      setHidden(true);
      setHidden(false);
    });
    expect(mocks.snapshot).toHaveBeenCalledTimes(2);
    expect(hook.result.current.confirmedApprovals).toBeUndefined();
    await act(async () => {
      resolveSlow({ code: 200, data: {
        approvals: [{ id: 'task_stale', sessionId: 'chat', name: 'stale', canConfirm: true }],
        questions: [pendingQuestion], history: [], workStates: [],
      } });
      await slowPromise;
    });
    expect(mocks.snapshot).toHaveBeenCalledTimes(3);
    expect(hook.result.current.approvals.map(item => item.id)).toEqual(['task_2']);
    expect(hook.result.current.questions).toEqual([]);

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
