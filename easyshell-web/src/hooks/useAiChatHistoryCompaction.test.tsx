import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, renderHook, waitFor } from '@testing-library/react';
import { useAiChat } from './useAiChat';
import type { AiChatCompaction } from '../pages/ai/chat/types';
import type { AiChatMessage } from '../types';
import type { ChatContextView } from '../api/chatContext';
import { contextContainsTerminalAssistant } from '../pages/ai/chat/terminalReply';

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
  acknowledgeChatSubmission: vi.fn(),
  stopChatRun: vi.fn().mockResolvedValue({ code: 200 }),
  deleteChatSession: vi.fn(),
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
  return { code: 200, data: { sessionId, messages, revision: 0, hasMoreMessages: false, run: null, ...extra } };
}

function contextPage(activeMessages: AiChatMessage[], overrides: Partial<ChatContextView> = {}): ChatContextView {
  return { sessionId: 'session', revision: 0, hasMore: true, nextBeforeId: activeMessages[0].id,
    activeMessages, revertedMessages: [], canRestore: false, branchSourceSessionId: null,
    branchFromMessageId: null, branchBoundary: null, externalOperationsReverted: false, ...overrides };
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
  mocks.page.mockReset().mockResolvedValue({ code: 200, data: { revision: 0, items: [], hasMore: false, nextBeforeId: null } });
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
    expect(hook.result.current.history?.messages[0].id).toBe(51);
  });

  it('uses the page endpoint when recovery is unavailable', async () => {
    mocks.recovery.mockResolvedValue({ code: 404, data: null });
    mocks.page.mockResolvedValue({ code: 200, data: { revision: 0, items: [message(10), message(11)], hasMore: true, nextBeforeId: 10 } });
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleSelectSession('session'); });

    expect(mocks.page).toHaveBeenCalledWith('session', { limit: 50 });
    expect(hook.result.current.messages.map(item => item.id)).toEqual([10, 11]);
    expect(hook.result.current.hasOlderMessages).toBe(true);
    expect(hook.result.current.history?.messages[0].id).toBe(10);
  });

  it('retains the server order and cursor even when source IDs and timestamps disagree', async () => {
    mocks.recovery.mockResolvedValue(recoveryPage('session', [
      { ...message(10), contextOrdinal: 10, createdAt: '2026-11-27T13:00:00' },
      { ...message(2), contextOrdinal: 11, createdAt: '2026-11-27T12:00:00' },
    ], { revision: 9, hasMoreMessages: true, nextBeforeId: 10 }));
    mocks.page.mockResolvedValue({
      code: 200,
      data: {
        revision: 9, items: [{ ...message(5), contextOrdinal: 9, createdAt: '2026-11-27T14:00:00' }],
        hasMore: false,
        nextBeforeId: null,
      },
    });
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleSelectSession('session'); });
    expect(hook.result.current.history?.messages[0].id).toBe(10);

    await act(async () => { await hook.result.current.loadOlderMessages('session'); });
    expect(mocks.page).toHaveBeenCalledWith('session', { beforeId: 10, expectedRevision: 9, limit: 50 });
    expect(hook.result.current.messages.map(item => item.id)).toEqual([5, 10, 2]);
  });

  it('prepends older pages in order without duplicating the cursor row', async () => {
    mocks.recovery.mockResolvedValue(recoveryPage('session', [message(3), message(4)], {
      hasMoreMessages: true, nextBeforeId: 3,
    }));
    mocks.page.mockResolvedValue({
      code: 200,
      data: { revision: 0, items: [message(1), message(2), message(3)], hasMore: false, nextBeforeId: null },
    });
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleSelectSession('session'); });
    expect(hook.result.current.hasOlderMessages).toBe(true);

    await act(async () => { await hook.result.current.loadOlderMessages('session'); });

    expect(mocks.page).toHaveBeenCalledWith('session', { beforeId: 3, expectedRevision: 0, limit: 50 });
    expect(hook.result.current.messages.map(item => item.id)).toEqual([1, 2, 3, 4]);
    expect(hook.result.current.messages.filter(item => item.id === 3)).toHaveLength(1);
    expect(hook.result.current.hasOlderMessages).toBe(false);
    expect(hook.result.current.history?.messages[0].id).toBe(1);
  });

  it.each(['context first', 'older first'])('preserves expanded pages and their cursor when context arrives (%s)', async order => {
    mocks.recovery.mockResolvedValue(recoveryPage('session', [message(4), message(5)], { hasMoreMessages: true, nextBeforeId: 4 }));
    const hook = renderHook(() => useAiChat());
    await act(async () => { hook.result.current.handleSelectSession('session'); });
    let resolve!: (value: unknown) => void;
    mocks.page.mockReturnValueOnce(new Promise(done => { resolve = done; }));
    act(() => { void hook.result.current.loadOlderMessages(); });
    const publish = () => act(() => {
      hook.result.current.acceptContext(contextPage([message(4), message(5), message(6)]));
    });
    if (order === 'context first') publish();
    await act(async () => resolve({ code: 200, data: { revision: 0, items: [message(2), message(3)], hasMore: true, nextBeforeId: 2 } }));
    if (order === 'older first') publish();
    expect(hook.result.current.history?.messages.map(item => item.id)).toEqual([2, 3, 4, 5, 6]);
    expect(hook.result.current.messages).toEqual(hook.result.current.history?.messages);
    expect(hook.result.current.history?.nextBeforeId).toBe(2);
  });

  it('fences a late page and a stale context after a new revision, even with an identical cursor', async () => {
    mocks.recovery.mockResolvedValue(recoveryPage('session', [message(4), message(5)], { hasMoreMessages: true, nextBeforeId: 4 }));
    const hook = renderHook(() => useAiChat());
    await act(async () => { hook.result.current.handleSelectSession('session'); });
    let resolve!: (value: unknown) => void;
    mocks.page.mockReturnValueOnce(new Promise(done => { resolve = done; }));
    act(() => { void hook.result.current.loadOlderMessages(); });
    act(() => { hook.result.current.acceptContext(contextPage([message(4)], { revision: 1 })); });
    await act(async () => resolve({ code: 200, data: { revision: 0, items: [message(2), message(3)], hasMore: false } }));
    act(() => { expect(hook.result.current.acceptContext(contextPage([message(4), message(5)]))).toBe(false); });
    expect(hook.result.current.messages).toEqual([message(4)]);
    expect(hook.result.current.loadingOlderMessages).toBe(false);
  });

  it.each([409, 200])('restarts from recovery on a cursor conflict or mismatched page revision (%s)', async code => {
    mocks.recovery.mockResolvedValueOnce(recoveryPage('session', [message(4)], { hasMoreMessages: true, nextBeforeId: 4 }))
      .mockResolvedValueOnce(recoveryPage('session', [message(8)], { revision: 2 }));
    mocks.page.mockResolvedValue({ code, data: { revision: 2, items: [message(3)], hasMore: false } });
    const hook = renderHook(() => useAiChat());
    await act(async () => { hook.result.current.handleSelectSession('session'); });
    await act(async () => { await hook.result.current.loadOlderMessages(); });
    expect(hook.result.current.messages).toEqual([message(8)]);
    expect(hook.result.current.hasOlderMessages).toBe(false);
    expect(mocks.messages).not.toHaveBeenCalled();
  });

  it.each(['append', 'revert', 'denied'])('keeps the expanded window during delayed 409 recovery, then applies %s atomically', async outcome => {
    let release!: (response: unknown) => void;
    mocks.recovery.mockResolvedValueOnce(recoveryPage('session', [message(5), message(6)], {
      revision: 7, appendBaseRevision: 4, hasMoreMessages: true, nextBeforeId: 5,
    })).mockReturnValueOnce(new Promise(resolve => { release = resolve; }));
    mocks.page.mockResolvedValueOnce({ code: 200, data: {
      revision: 7, appendBaseRevision: 4, items: [message(3), message(4)], hasMore: true, nextBeforeId: 3,
    } }).mockRejectedValueOnce({ response: { status: 409 } });
    const hook = renderHook(() => useAiChat());
    await act(async () => { hook.result.current.handleSelectSession('session'); });
    await act(async () => { await hook.result.current.loadOlderMessages(); });
    const { history, messages } = hook.result.current;
    let pending!: Promise<boolean>;
    await act(async () => { pending = hook.result.current.loadOlderMessages(); });
    expect(hook.result.current.history).toBe(history);
    expect(hook.result.current.messages).toBe(messages);
    expect(hook.result.current.readingHistory).toBe(true);
    expect(hook.result.current.loadingOlderMessages).toBe(true);
    expect(await hook.result.current.loadOlderMessages()).toBe(false);
    expect(mocks.page).toHaveBeenCalledTimes(2);
    await act(async () => {
      release(outcome === 'denied' ? { code: 403 } : recoveryPage('session', [message(6), message(7), message(8)], {
        revision: 9, appendBaseRevision: outcome === 'append' ? 4 : 9, hasMoreMessages: true, nextBeforeId: 6,
      }));
      await pending;
    });
    expect(hook.result.current.readingHistory).toBe(false);
    expect(hook.result.current.loadingOlderMessages).toBe(false);
    if (outcome === 'denied') {
      expect(hook.result.current.runUnavailable).toBe(true);
      expect(hook.result.current.messages).toEqual([]);
      expect(hook.result.current.history).toBeUndefined();
    } else {
      const expected = outcome === 'append' ? [3, 4, 5, 6, 7, 8] : [6, 7, 8];
      expect(hook.result.current.messages.map(row => row.id)).toEqual(expected);
      expect(hook.result.current.history).toMatchObject({ revision: 9, nextBeforeId: expected[0] });
    }
    expect(mocks.messages).not.toHaveBeenCalled();
  });

  it.each([
    { base: 6, newest: [5, 6, 7], expected: [3, 4, 5, 6, 7] },
    { base: 7, newest: [5, 6, 7], expected: [3, 4, 5, 6, 7] },
    { base: 8, newest: [5, 6, 7], expected: [5, 6, 7] },
    { base: 9, newest: [5, 6, 7], expected: [5, 6, 7] },
    { base: null, newest: [5, 6, 7], expected: [5, 6, 7] },
    { base: 6, newest: [8, 9], expected: [8, 9] },
    { base: 6, newest: [5, 8, 9], expected: [5, 8, 9] },
  ])('revalidates only a continuous prefix after 409 at revision 7: base=$base, newest=$newest', async ({ base, newest, expected }) => {
    mocks.recovery.mockResolvedValueOnce(recoveryPage('session', [message(5), message(6)], {
      revision: 7, hasMoreMessages: true, nextBeforeId: 5,
    })).mockResolvedValueOnce(recoveryPage('session', newest.map(id => message(id)), {
      revision: 9, appendBaseRevision: base, hasMoreMessages: true, nextBeforeId: newest[0],
    }));
    mocks.page.mockResolvedValueOnce({ code: 200, data: {
      revision: 7, items: [message(3), message(4)], hasMore: true, nextBeforeId: 3,
    } }).mockResolvedValueOnce({ code: 409 });
    const hook = renderHook(() => useAiChat());
    await act(async () => { hook.result.current.handleSelectSession('session'); });
    await act(async () => { await hook.result.current.loadOlderMessages(); });
    await act(async () => { await hook.result.current.loadOlderMessages(); });
    expect(hook.result.current.history).toMatchObject({ revision: 9, nextBeforeId: expected[0] });
    expect(hook.result.current.messages.map(row => row.id)).toEqual(expected);
  });

  it('drops a disconnected cached prefix and does not replay a finalized assistant outside the recovery window', async () => {
    mocks.recovery.mockResolvedValueOnce(recoveryPage('session', [message(2)]))
      .mockResolvedValueOnce(recoveryPage('session', [message(8)], { hasMoreMessages: true, nextBeforeId: 8,
        responseSource: 'MESSAGE', assistantMessageId: 6, run: { runId: 'earlier', sessionId: 'session',
          status: 'COMPLETED', finalized: true, assistantMessageId: 6, content: 'stored outside page' } }));
    const hook = renderHook(() => useAiChat());
    await act(async () => { hook.result.current.handleSelectSession('session'); });
    await act(async () => { hook.result.current.handleSelectSession('session'); });
    expect(hook.result.current.messages).toEqual([message(8)]);
    expect(hook.result.current.hasOlderMessages).toBe(true);
    expect(mocks.send).not.toHaveBeenCalled();
  });

  it('does not retire a pending row against older pages or revive it when a later view hides the receipt', async () => {
    mocks.recovery.mockResolvedValue(recoveryPage('session', [message(3)], { hasMoreMessages: true, nextBeforeId: 3 }));
    const hook = renderHook(() => useAiChat());
    await act(async () => { hook.result.current.handleSelectSession('session'); });
    act(() => { hook.result.current.addPendingOutgoing('message-1'); });
    mocks.page.mockResolvedValue({ code: 200, data: { revision: 0, items: [message(1)], hasMore: false } });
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
      data: { revision: 0, items: [message(1), message(2)], hasMore: false, nextBeforeId: null },
    });
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleSelectSession('a'); });
    expect(hook.result.current.hasOlderMessages).toBe(true);
    await act(async () => { await hook.result.current.loadOlderMessages('a'); });
    expect(hook.result.current.messages.map(item => item.id)).toEqual([1, 2, 3, 4]);

    await act(async () => { await hook.result.current.handleSelectSession('b'); });
    expect(hook.result.current.hasOlderMessages).toBe(false);
    expect(hook.result.current.history?.messages[0].id).toBe(9);

    // A page request for the hidden session cannot prepend into B.
    await act(async () => { await hook.result.current.loadOlderMessages('a'); });
    expect(mocks.page).toHaveBeenCalledTimes(1);
    expect(hook.result.current.messages.map(item => item.id)).toEqual([9]);

    // Re-opening A keeps its loaded older page and its end-of-history state.
    await act(async () => { await hook.result.current.handleSelectSession('a'); });
    expect(hook.result.current.messages.map(item => item.id)).toEqual([1, 2, 3, 4]);
    expect(hook.result.current.hasOlderMessages).toBe(false);
    expect(hook.result.current.history?.messages[0].id).toBe(1);
  });

  it('keeps already-loaded older pages when a resumed run reloads only the newest recovery page', async () => {
    vi.useFakeTimers();
    mocks.recovery.mockResolvedValueOnce(recoveryPage('session', [message(3), message(4)], {
      hasMoreMessages: true, nextBeforeId: 3,
    }));
    mocks.page.mockResolvedValue({
      code: 200,
      data: { revision: 0, items: [message(1), message(2)], hasMore: false, nextBeforeId: null },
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

  it.each([
    { detached: false, initial: 0, revision: 0, appendBaseRevision: null },
    { detached: false, initial: 7, revision: 9, appendBaseRevision: 4 },
    { detached: true, initial: 7, revision: 9, appendBaseRevision: 4 },
  ])('keeps expanded history through terminal completion at revision $revision (detached=$detached)', async ({ detached, initial, revision, appendBaseRevision }) => {
    mocks.recovery.mockResolvedValueOnce(recoveryPage('session', [message(4), message(5)], {
      revision: initial, appendBaseRevision, hasMoreMessages: true, nextBeforeId: 4,
    }));
    const newest = [message(5), message(6, 'user'), message(7, 'assistant')];
    mocks.page.mockResolvedValueOnce({ code: 200, data: {
      revision: initial, appendBaseRevision, items: [message(2), message(3)], hasMore: true, nextBeforeId: 2,
    } });
    if (!detached) mocks.page.mockResolvedValueOnce({ code: 200, data: {
      revision, appendBaseRevision, items: newest, hasMore: true, nextBeforeId: 5,
    } });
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
    if (detached) hook.unmount();
    await act(async () => { complete(); });
    const current = detached ? renderHook(() => useAiChat()) : hook;
    if (detached) {
      await waitFor(() => expect(current.result.current.accountId).toBe('1'));
    } else {
      expect(mocks.page).toHaveBeenLastCalledWith('session', { limit: 50 });
      expect(current.result.current.history).toMatchObject({ revision, nextBeforeId: 2 });
    }
    const reply = current.result.current.terminalReply;
    expect(reply?.assistantMessageId).toBe(7);
    act(() => { current.result.current.acceptContext(contextPage(newest, {
      revision, appendBaseRevision, assistantId: 7, assistantState: 'ACTIVE',
    }), reply, true); });
    expect(mocks.messages).not.toHaveBeenCalled();
    expect(current.result.current.messages.map(item => item.id)).toEqual([2, 3, 4, 5, 6, 7]);
    expect(current.result.current.history).toMatchObject({ revision, nextBeforeId: 2 });
    expect(current.result.current.history?.messages[0].id).toBe(2);

    mocks.page.mockResolvedValueOnce({
      code: 200,
      data: { revision, appendBaseRevision, items: [message(1)], hasMore: false, nextBeforeId: null },
    });
    await act(async () => { await current.result.current.loadOlderMessages('session'); });
    expect(mocks.page).toHaveBeenLastCalledWith('session', { beforeId: 2, expectedRevision: revision, limit: 50 });
    expect(current.result.current.messages.map(item => item.id)).toEqual([1, 2, 3, 4, 5, 6, 7]);
    expect(current.result.current.hasOlderMessages).toBe(false);
  });

  it('keeps the provisional reply for exact bounded reconciliation when the page misses it', async () => {
    mocks.page.mockResolvedValueOnce({
      code: 200,
      data: { revision: 0, items: [message(4), message(5)], hasMore: true, nextBeforeId: 4 },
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

    expect(mocks.messages).not.toHaveBeenCalled();
    const reply = hook.result.current.terminalReply;
    expect(reply?.message?.content).toBe('answer');
    const view = contextPage([message(8), message(9)], { assistantId: 7, assistantState: 'ACTIVE' });
    expect(contextContainsTerminalAssistant(view, 8)).toBe(false);
    expect(contextContainsTerminalAssistant({ ...view, assistantState: 'ABSENT' }, 7)).toBe(false);
    expect(contextContainsTerminalAssistant({ ...view, assistantState: 'REVERTED' }, 7)).toBe(true);
    act(() => { hook.result.current.acceptContext(view, reply, contextContainsTerminalAssistant(view, reply?.assistantMessageId)); });
    expect(hook.result.current.messages.map(item => item.id)).toEqual([8, 9]);
    expect(hook.result.current.terminalReply).toBeUndefined();
    expect(hook.result.current.hasOlderMessages).toBe(true);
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
      data: { revision: 0, items: [message(1), message(2)], hasMore: false, nextBeforeId: null },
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
