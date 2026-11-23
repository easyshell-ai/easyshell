import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, renderHook } from '@testing-library/react';
import { useChatSnapshot } from './useChatSnapshot';

const mocks = vi.hoisted(() => ({
  epoch: 0,
  listeners: new Set<() => void>(),
  snapshot: vi.fn(),
  approvalHistory: vi.fn(),
  approve: vi.fn(),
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
vi.mock('../api/chatSnapshot', () => ({ getChatSnapshot: mocks.snapshot }));
vi.mock('../api/sessionApprovals', () => ({ getSessionApprovalHistory: mocks.approvalHistory }));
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
  mocks.approve.mockResolvedValue({ code: 200 });
  mocks.reject.mockResolvedValue({ code: 200 });
  mocks.work.mockResolvedValue({ code: 200, data: [] });
  mocks.act.mockResolvedValue({ code: 200 });
});

afterEach(cleanup);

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

describe('useChatSnapshot question decisions', () => {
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
