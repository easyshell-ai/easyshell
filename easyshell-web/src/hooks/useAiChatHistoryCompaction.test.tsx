import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, renderHook } from '@testing-library/react';
import { useAiChat } from './useAiChat';
import type { AiChatCompaction } from '../pages/ai/chat/types';
import type { AiChatMessage } from '../types';

const mocks = vi.hoisted(() => ({
  epoch: 0,
  listeners: new Set<() => void>(),
  recovery: vi.fn(),
  page: vi.fn(),
  messages: vi.fn(),
  sessions: vi.fn(),
  compaction: vi.fn(),
  send: vi.fn(),
  error: vi.fn(),
  warning: vi.fn(),
  success: vi.fn(),
  t: (key: string) => key,
}));

vi.mock('../api/auth', () => ({ getMe: vi.fn().mockResolvedValue({ code: 200, data: { id: 1 } }) }));
vi.mock('../api/agent', () => ({ getAgentDefaults: vi.fn().mockResolvedValue({ code: 200, data: {
  defaultAgentKey: 'expert',
  slots: [{ key: 'expert', displayName: 'Expert', canBePrimary: true }],
} }) }));
vi.mock('../api/request', () => ({
  getSessionEpoch: () => mocks.epoch,
  subscribeSessionEpoch: (listener: () => void) => {
    mocks.listeners.add(listener);
    return () => { mocks.listeners.delete(listener); };
  },
}));
vi.mock('../api/ai', () => ({
  getChatSessions: mocks.sessions,
  getChatRecovery: mocks.recovery,
  getChatMessagesPage: mocks.page,
  getChatMessages: mocks.messages,
  getChatCompaction: mocks.compaction,
  sendChatRunStream: mocks.send,
  sendChatStream: vi.fn(),
  stopChatRun: vi.fn().mockResolvedValue({ code: 200 }),
  deleteChatSession: vi.fn(),
  approveExecution: vi.fn(), rejectExecution: vi.fn(),
  saveProcessData: vi.fn().mockResolvedValue({ code: 200 }),
  decidePlatformOperation: vi.fn(),
}));
vi.mock('../api/cluster', () => ({ getChatClusterTargets: vi.fn().mockResolvedValue({ code: 200, data: [] }) }));
vi.mock('../api/host', () => ({ getHostList: vi.fn().mockResolvedValue({ code: 200, data: [] }) }));
vi.mock('antd', () => ({
  Input: { TextArea: () => null },
  theme: { useToken: () => ({ token: {} }) },
  message: { error: mocks.error, success: mocks.success, warning: mocks.warning },
}));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: mocks.t }) }));

function message(id: number, role: 'user' | 'assistant' = id % 2 ? 'user' : 'assistant'): AiChatMessage {
  return {
    id, sessionId: 'session', role, content: `message-${id}`,
    createdAt: `2026-11-27T10:${String(id).padStart(2, '0')}:00`,
  };
}

function recoveryPage(sessionId: string, messages: AiChatMessage[], extra: Record<string, unknown> = {}) {
  return { code: 200, data: { sessionId, messages, run: null, ...extra } };
}

function compaction(overrides: Partial<AiChatCompaction> = {}): AiChatCompaction {
  return {
    id: 1, sessionId: 'session', status: 'COMPLETED', reason: 'MANUAL', summary: 'Earlier work',
    keepFromMessageId: 4, coveredToMessageId: 3, provider: 'openai', model: 'gpt',
    tokensBefore: 1200, tokensAfter: 300, error: null,
    createdAt: '2026-11-27T10:00:00', updatedAt: '2026-11-27T10:00:01', ...overrides,
  };
}

beforeEach(() => {
  mocks.recovery.mockReset().mockResolvedValue(recoveryPage('session', []));
  mocks.page.mockReset().mockResolvedValue({ code: 200, data: { items: [], hasMore: false, nextBeforeId: null } });
  mocks.messages.mockReset().mockResolvedValue({ code: 200, data: [] });
  mocks.sessions.mockReset().mockResolvedValue({ code: 200, data: [] });
  mocks.compaction.mockReset().mockResolvedValue({ code: 200, data: null });
  mocks.send.mockReset().mockReturnValue(new AbortController());
  mocks.error.mockReset();
  mocks.warning.mockReset();
  mocks.success.mockReset();
  mocks.t = (key: string) => key;
});
afterEach(() => {
  cleanup();
  vi.useRealTimers();
  act(() => {
    mocks.epoch++;
    mocks.listeners.forEach(listener => listener());
  });
});

describe('history pagination', () => {
  it('loads only the newest recovery page and exposes the older cursor', async () => {
    mocks.recovery.mockResolvedValue(recoveryPage('session', [message(51), message(52)], {
      hasMoreMessages: true, nextBeforeId: 51,
    }));
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleSelectSession('session'); });

    expect(mocks.recovery).toHaveBeenCalledWith('session', 50);
    expect(hook.result.current.messages.map(item => item.id)).toEqual([51, 52]);
    expect(hook.result.current.hasOlderMessages).toBe(true);
    expect(hook.result.current.loadingOlderMessages).toBe(false);
    expect(hook.result.current.oldestMessageId).toBe(51);
  });

  it('uses the page endpoint when recovery is unavailable', async () => {
    mocks.recovery.mockResolvedValue({ code: 404, data: null });
    mocks.page.mockResolvedValue({ code: 200, data: { items: [message(10), message(11)], hasMore: true, nextBeforeId: 10 } });
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleSelectSession('session'); });

    expect(mocks.page).toHaveBeenCalledWith('session', { limit: 50 });
    expect(hook.result.current.messages.map(item => item.id)).toEqual([10, 11]);
    expect(hook.result.current.hasOlderMessages).toBe(true);
    expect(hook.result.current.oldestMessageId).toBe(10);
  });

  it('derives the recovery cursor from timeline order, not the smallest numeric id', async () => {
    mocks.recovery.mockResolvedValue(recoveryPage('session', [
      { ...message(10), createdAt: '2026-11-27T09:00:00' },
      { ...message(2), createdAt: '2026-11-27T12:00:00' },
    ], { hasMoreMessages: true }));
    mocks.page.mockResolvedValue({
      code: 200,
      data: {
        items: [{ ...message(5), createdAt: '2026-11-27T08:00:00' }],
        hasMore: false,
        nextBeforeId: null,
      },
    });
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleSelectSession('session'); });
    expect(hook.result.current.oldestMessageId).toBe(10);

    await act(async () => { await hook.result.current.loadOlderMessages('session'); });
    expect(mocks.page).toHaveBeenCalledWith('session', { beforeId: 10, limit: 50 });
    expect(hook.result.current.messages.map(item => item.id)).toEqual([5, 10, 2]);
  });

  it('prepends older pages in order without duplicating the cursor row', async () => {
    mocks.recovery.mockResolvedValue(recoveryPage('session', [message(3), message(4)], {
      hasMoreMessages: true, nextBeforeId: 3,
    }));
    mocks.page.mockResolvedValue({
      code: 200,
      data: { items: [message(1), message(2), message(3)], hasMore: false, nextBeforeId: null },
    });
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleSelectSession('session'); });
    expect(hook.result.current.hasOlderMessages).toBe(true);

    await act(async () => { await hook.result.current.loadOlderMessages('session'); });

    expect(mocks.page).toHaveBeenCalledWith('session', { beforeId: 3, limit: 50 });
    expect(hook.result.current.messages.map(item => item.id)).toEqual([1, 2, 3, 4]);
    expect(hook.result.current.messages.filter(item => item.id === 3)).toHaveLength(1);
    expect(hook.result.current.hasOlderMessages).toBe(false);
    expect(hook.result.current.oldestMessageId).toBe(1);
  });

  it('does not retire a pending row against older pages or revive it when a later view hides the receipt', async () => {
    mocks.recovery.mockResolvedValue(recoveryPage('session', [message(3)], { hasMoreMessages: true, nextBeforeId: 3 }));
    const hook = renderHook(() => useAiChat());
    await act(async () => { hook.result.current.handleSelectSession('session'); });
    act(() => { hook.result.current.addPendingOutgoing('message-1'); });
    mocks.page.mockResolvedValue({ code: 200, data: { items: [message(1)], hasMore: false } });
    await act(async () => { await hook.result.current.loadOlderMessages('session'); });
    expect(hook.result.current.pendingMessages).toHaveLength(1);
    mocks.recovery.mockResolvedValue(recoveryPage('session', [{ ...message(5), content: 'message-1' }]));
    await act(async () => { await hook.result.current.reloadCurrentSessionHistory(); });
    expect(hook.result.current.pendingMessages).toEqual([]);
    mocks.recovery.mockResolvedValue(recoveryPage('session', []));
    await act(async () => { await hook.result.current.reloadCurrentSessionHistory(); });
    expect(hook.result.current.pendingMessages).toEqual([]);
  });

  it('resets the older cursor on session switch and restores cached pages', async () => {
    mocks.recovery.mockImplementation((sessionId: string) => Promise.resolve(sessionId === 'a'
      ? recoveryPage('a', [message(3), message(4)], { hasMoreMessages: true, nextBeforeId: 3 })
      : recoveryPage('b', [message(9)], { hasMoreMessages: false })));
    mocks.page.mockResolvedValue({
      code: 200,
      data: { items: [message(1), message(2)], hasMore: false, nextBeforeId: null },
    });
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleSelectSession('a'); });
    expect(hook.result.current.hasOlderMessages).toBe(true);
    await act(async () => { await hook.result.current.loadOlderMessages('a'); });
    expect(hook.result.current.messages.map(item => item.id)).toEqual([1, 2, 3, 4]);

    await act(async () => { await hook.result.current.handleSelectSession('b'); });
    expect(hook.result.current.hasOlderMessages).toBe(false);
    expect(hook.result.current.oldestMessageId).toBe(9);

    // A page request for the hidden session cannot prepend into B.
    await act(async () => { await hook.result.current.loadOlderMessages('a'); });
    expect(mocks.page).toHaveBeenCalledTimes(1);
    expect(hook.result.current.messages.map(item => item.id)).toEqual([9]);

    // Re-opening A keeps its loaded older page and its end-of-history state.
    await act(async () => { await hook.result.current.handleSelectSession('a'); });
    expect(hook.result.current.messages.map(item => item.id)).toEqual([1, 2, 3, 4]);
    expect(hook.result.current.hasOlderMessages).toBe(false);
    expect(hook.result.current.oldestMessageId).toBe(1);
  });

  it('keeps already-loaded older pages when a resumed run reloads only the newest recovery page', async () => {
    vi.useFakeTimers();
    mocks.recovery.mockResolvedValueOnce(recoveryPage('session', [message(3), message(4)], {
      hasMoreMessages: true, nextBeforeId: 3,
    }));
    mocks.page.mockResolvedValue({
      code: 200,
      data: { items: [message(1), message(2)], hasMore: false, nextBeforeId: null },
    });
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleSelectSession('session'); });
    await act(async () => { await hook.result.current.loadOlderMessages('session'); });
    expect(hook.result.current.messages.map(item => item.id)).toEqual([1, 2, 3, 4]);
    expect(hook.result.current.hasOlderMessages).toBe(false);

    mocks.recovery.mockResolvedValueOnce(recoveryPage('session', [message(3), message(4)], {
      hasMoreMessages: true, nextBeforeId: 3,
      run: {
        runId: 'run-2', sessionId: 'session', status: 'RUNNING', oldestSequence: 0,
        latestSequence: 0, content: '', contentTruncated: false, events: [],
        recoveryScope: 'PERSISTENT',
      },
    }));
    act(() => window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', {
      detail: { sessionId: 'session', runId: 'run-2' },
    })));
    await act(async () => { await vi.advanceTimersByTimeAsync(250); });

    expect(hook.result.current.messages.map(item => item.id)).toEqual([1, 2, 3, 4]);
    expect(hook.result.current.hasOlderMessages).toBe(false);
    expect(mocks.send).toHaveBeenCalledOnce();
    expect(mocks.send.mock.calls[0][4]).toMatchObject({ runId: 'run-2' });
  });

  it('finalizes with the newest persisted page and keeps loaded older pagination', async () => {
    mocks.recovery.mockResolvedValueOnce(recoveryPage('session', [message(4), message(5)], {
      hasMoreMessages: true, nextBeforeId: 4,
    }));
    mocks.page
      .mockResolvedValueOnce({
        code: 200,
        data: { items: [message(2), message(3)], hasMore: true, nextBeforeId: 2 },
      })
      .mockResolvedValueOnce({
        code: 200,
        data: {
          items: [
            message(4), message(5),
            message(6, 'user'), message(7, 'assistant'),
          ],
          hasMore: true, nextBeforeId: 4,
        },
      });
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleSelectSession('session'); });
    await act(async () => { await hook.result.current.loadOlderMessages('session'); });
    expect(hook.result.current.messages.map(item => item.id)).toEqual([2, 3, 4, 5]);
    expect(hook.result.current.hasOlderMessages).toBe(true);

    act(() => hook.result.current.handleSuggestedPrompt('follow-up'));
    const [, event, , complete, , onRun] = mocks.send.mock.calls[0];
    act(() => {
      event({ type: 'SESSION', sessionId: 'session' });
      onRun?.({ runId: 'run-2', sessionId: 'session', status: 'RUNNING', assistantMessageId: 7,
        oldestSequence: 0, latestSequence: 0, content: '', contentTruncated: false, events: [],
        recoveryScope: 'PERSISTENT' });
      event({ type: 'CONTENT', content: 'answer' });
    });
    await act(async () => { complete(); });
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 0)); });

    expect(mocks.page).toHaveBeenLastCalledWith('session', { limit: 50 });
    expect(mocks.messages).not.toHaveBeenCalled();
    expect(hook.result.current.messages.map(item => item.id)).toEqual([2, 3, 4, 5, 6, 7]);
    expect(hook.result.current.hasOlderMessages).toBe(true);
    expect(hook.result.current.oldestMessageId).toBe(2);

    mocks.page.mockResolvedValueOnce({
      code: 200,
      data: { items: [message(1)], hasMore: false, nextBeforeId: null },
    });
    await act(async () => { await hook.result.current.loadOlderMessages('session'); });
    expect(mocks.page).toHaveBeenLastCalledWith('session', { beforeId: 2, limit: 50 });
    expect(hook.result.current.messages.map(item => item.id)).toEqual([1, 2, 3, 4, 5, 6, 7]);
    expect(hook.result.current.hasOlderMessages).toBe(false);
  });

  it('falls back to the legacy full read only when the terminal assistant is not on the newest page', async () => {
    mocks.page.mockResolvedValueOnce({
      code: 200,
      data: { items: [message(4), message(5)], hasMore: true, nextBeforeId: 4 },
    });
    mocks.messages.mockResolvedValue({
      code: 200,
      data: [
        message(4), message(5),
        message(6, 'user'), message(7, 'assistant'),
      ],
    });
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleSelectSession('session'); });
    act(() => hook.result.current.handleSuggestedPrompt('follow-up'));
    const [, event, , complete, , onRun] = mocks.send.mock.calls[0];
    act(() => {
      event({ type: 'SESSION', sessionId: 'session' });
      onRun?.({ runId: 'run-2', sessionId: 'session', status: 'RUNNING', assistantMessageId: 7,
        oldestSequence: 0, latestSequence: 0, content: '', contentTruncated: false, events: [],
        recoveryScope: 'PERSISTENT' });
      event({ type: 'CONTENT', content: 'answer' });
    });
    await act(async () => { complete(); });
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 0)); });

    expect(mocks.messages).toHaveBeenCalledWith('session');
    expect(hook.result.current.messages.map(item => item.id)).toEqual([4, 5, 6, 7]);
    expect(hook.result.current.hasOlderMessages).toBe(false);
  });

  it('uses the bounded recovery page when the page endpoint is unavailable', async () => {
    mocks.page.mockRejectedValue(new Error('404'));
    mocks.recovery.mockResolvedValueOnce(recoveryPage('session', [], { hasMoreMessages: false }));
    mocks.recovery.mockResolvedValueOnce(recoveryPage('session', [
      message(4), message(5), message(6, 'user'), message(7, 'assistant'),
    ], { hasMoreMessages: false }));
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleSelectSession('session'); });
    act(() => hook.result.current.handleSuggestedPrompt('follow-up'));
    const [, event, , complete, , onRun] = mocks.send.mock.calls[0];
    act(() => {
      event({ type: 'SESSION', sessionId: 'session' });
      onRun?.({ runId: 'run-2', sessionId: 'session', status: 'RUNNING', assistantMessageId: 7,
        oldestSequence: 0, latestSequence: 0, content: '', contentTruncated: false, events: [],
        recoveryScope: 'PERSISTENT' });
      event({ type: 'CONTENT', content: 'answer' });
    });
    await act(async () => { complete(); });
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 0)); });

    expect(mocks.messages).not.toHaveBeenCalled();
    expect(hook.result.current.messages.map(item => item.id)).toEqual([4, 5, 6, 7]);
    expect(hook.result.current.hasOlderMessages).toBe(false);
  });

  it('keeps streamed rows when an older page arrives mid-stream', async () => {
    mocks.recovery.mockResolvedValue(recoveryPage('session', [message(3), message(4)], {
      hasMoreMessages: true, nextBeforeId: 3,
    }));
    mocks.page.mockResolvedValue({
      code: 200,
      data: { items: [message(1), message(2)], hasMore: false, nextBeforeId: null },
    });
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleSelectSession('session'); });
    act(() => hook.result.current.handleSuggestedPrompt('follow-up'));
    expect(mocks.send).toHaveBeenCalledOnce();

    await act(async () => { await hook.result.current.loadOlderMessages('session'); });
    const contents = hook.result.current.messages.map(item => item.content);
    expect(contents.slice(0, 4)).toEqual(['message-1', 'message-2', 'message-3', 'message-4']);
    expect(contents).toContain('follow-up');

    const [, event, , complete] = mocks.send.mock.calls[0];
    await act(async () => {
      event({ type: 'SESSION', sessionId: 'session' });
      event({ type: 'CONTENT', content: 'answer' });
      complete();
    });
    expect(hook.result.current.messages.map(item => item.content)).toContain('message-1');
    expect(hook.result.current.messages.map(item => item.content)).toContain('answer');
  });
});

describe('context compaction', () => {
  it('loads the latest checkpoint for the open session', async () => {
    mocks.compaction.mockResolvedValue({ code: 200, data: compaction() });
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleSelectSession('session'); });

    expect(mocks.compaction).toHaveBeenCalledWith('session');
    expect(hook.result.current.compaction?.status).toBe('COMPLETED');
    expect(hook.result.current.compaction?.tokensBefore).toBe(1200);
  });

  it('keeps history usable when the compaction status endpoint is unavailable', async () => {
    mocks.recovery.mockResolvedValue(recoveryPage('session', [message(1)], { hasMoreMessages: false }));
    mocks.compaction.mockRejectedValue(new Error('503'));
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleSelectSession('session'); });

    expect(hook.result.current.messages.map(item => item.id)).toEqual([1]);
    expect(hook.result.current.compaction).toBeNull();
  });

  it('follows a running automatic checkpoint until it settles', async () => {
    vi.useFakeTimers();
    mocks.compaction
      .mockResolvedValueOnce({ code: 200, data: compaction({ status: 'RUNNING', summary: null }) })
      .mockResolvedValue({ code: 200, data: compaction() });
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleSelectSession('session'); });
    expect(hook.result.current.compaction?.status).toBe('RUNNING');

    await act(async () => { await vi.advanceTimersByTimeAsync(2_000); });
    expect(hook.result.current.compaction?.status).toBe('COMPLETED');
  });
});
