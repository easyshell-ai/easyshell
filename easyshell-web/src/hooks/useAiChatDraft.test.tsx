import { act, cleanup, renderHook } from '@testing-library/react';
import type { PropsWithChildren } from 'react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { ChatSubmissionError, sendChatRunStream } from '../api/ai';
import request, { clearSession, getSessionEpoch } from '../api/request';
import { VerifiedSessionContext } from '../contexts/verifiedSession';
import { readChatDraft, writeChatDraft } from '../utils/chatDraft';
import { deliveryStore } from './chatDelivery';
import { useAiChat } from './useAiChat';

vi.mock('../api/ai', async importOriginal => ({
  ...await importOriginal<typeof import('../api/ai')>(), sendChatRunStream: vi.fn(),
}));
vi.mock('antd', () => ({ theme: { useToken: () => ({ token: {} }) },
  message: { info: vi.fn(), error: vi.fn(), warning: vi.fn() } }));

let userId: number;
function layout({ children }: PropsWithChildren) {
  return <VerifiedSessionContext.Provider value={{ epoch: getSessionEpoch(), userId }}>{children}</VerifiedSessionContext.Provider>;
}

function deferred() {
  let resolve!: (result: unknown) => void;
  const promise = new Promise(done => { resolve = done; });
  return { promise, resolve };
}

const me = '/v1/auth/me';
const lookup = '/v1/ai/chat/runs/submission';
let receipt: ReturnType<typeof deferred>;
beforeEach(() => {
  userId = 1;
  receipt = deferred();
  vi.spyOn(request, 'get').mockImplementation(async path => {
    if (path === me) return { code: 200, data: { id: userId } };
    if (path === lookup) return await receipt.promise as never;
    const sessionId = path.match(/\/sessions\/([^/]+)\/recovery$/)?.[1];
    if (sessionId) return { code: 200, data: { sessionId, messages: [], run: null } };
    return { code: 200, data: path.endsWith('/compaction') ? null : [] };
  });
  vi.spyOn(request, 'post').mockImplementation(async () => await receipt.promise as never);
  vi.mocked(sendChatRunStream).mockReset().mockReturnValue(new AbortController());
});
afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  clearSession();
  vi.useRealTimers();
});

it('uses verified layout identity synchronously and fences stale text, targets and receipts on account replacement', async () => {
  writeChatDraft('1', 'a', 'first');
  writeChatDraft('2', 'a', 'second');
  sessionStorage.setItem('easyshell-chat-target-preferences', JSON.stringify({ accountId: '1',
    sessions: [{ sessionId: 'a', ids: ['host-a'], persistence: 'session' }] }));
  const hook = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => hook.result.current.handleSelectSession('a'));
  const old = hook.result.current;
  expect(old.inputValue).toBe('first');
  expect(old.selectedTargetIds).toEqual(['host-a']);
  expect(vi.mocked(request.get).mock.calls.filter(([path]) => path === me)).toHaveLength(0);
  act(() => { void old.handleFollowUp('queue', { message: 'first' }); });
  userId = 2;
  hook.rerender();
  act(() => {
    old.setSelectedTargetIds(['old-host']);
    old.setInputValue('leak');
  });
  await act(async () => receipt.resolve({ code: 200, data: { id: 1, sessionId: 'a' } }));
  expect(hook.result.current.inputValue).toBe('second');
  expect(hook.result.current.selectedTargetIds).toEqual([]);
  expect(hook.result.current.deliveryPending).toBeUndefined();
  expect(readChatDraft('1', 'a')).toBeNull();
  expect(readChatDraft('2', 'a')?.value).toBe('second');
  expect(deliveryStore('1', 'a').read()).toEqual([]);
});

it('retries transient standalone verification, keeps typing usable and does not cache preference failures', async () => {
  vi.useFakeTimers();
  sessionStorage.setItem('easyshell-chat-target-preferences', '{bad');
  vi.mocked(request.get).mockRejectedValueOnce(new Error('offline'));
  const hook = renderHook(() => useAiChat());
  await act(async () => hook.result.current.handleSelectSession('a'));
  act(() => hook.result.current.setInputValue('offline edit'));
  expect(hook.result.current.targetPreferencesLoading).toBe(true);
  expect(readChatDraft('1', 'a')).toBeNull();
  await act(async () => vi.advanceTimersByTimeAsync(1_000));
  expect(hook.result.current.targetPreferencesLoading).toBe(false);
  expect(hook.result.current.inputValue).toBe('offline edit');
  act(() => hook.result.current.handleSend());
  expect(sendChatRunStream).toHaveBeenCalledOnce();
});

it('flushes the originating editor on rapid navigation, pagehide and remount, and forgets it on logout', async () => {
  const hook = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => {
    hook.result.current.setInputValue('new');
    hook.result.current.handleSelectSession('a');
    hook.result.current.setInputValue('  @knowledge:kb_team inspect  ');
    hook.result.current.handleSelectSession('b');
    hook.result.current.setInputValue('b');
  });
  window.dispatchEvent(new Event('pagehide'));
  expect(readChatDraft('1', 'b')?.value).toBe('b');
  await act(async () => hook.result.current.handleSelectSession('a'));
  expect(hook.result.current.inputValue).toBe('  @knowledge:kb_team inspect  ');
  act(() => hook.result.current.setInputValue('edit before unmount'));
  hook.unmount();
  const next = renderHook(() => useAiChat(), { wrapper: layout });
  expect(next.result.current.inputValue).toBe('new');
  await act(async () => next.result.current.handleSelectSession('a'));
  expect(next.result.current.inputValue).toBe('edit before unmount');
  const edit = next.result.current.setInputValue;
  act(() => {
    edit('pending debounce');
    clearSession();
    edit('stale callback');
  });
  await act(async () => {});
  window.dispatchEvent(new Event('pagehide'));
  expect(next.result.current.inputValue).toBe('');
  for (const scope of [null, 'a', 'b']) expect(readChatDraft('1', scope)).toBeNull();
  expect(request.post).not.toHaveBeenCalled();
  expect(sendChatRunStream).not.toHaveBeenCalled();
});

it.each(['away', 'returned', 'remounted', 'same text edited again'] as const)(
  'settles the original follow-up after navigation: %s', async position => {
    let hook = renderHook(() => useAiChat(), { wrapper: layout });
    await act(async () => hook.result.current.handleSelectSession('a'));
    act(() => {
      hook.result.current.setInputValue('same');
      void hook.result.current.handleFollowUp('queue', { message: 'same' });
    });
    const original = readChatDraft('1', 'a')!;
    await act(async () => hook.result.current.handleSelectSession('b'));
    act(() => hook.result.current.setInputValue('other'));
    if (position === 'remounted') {
      hook.unmount();
      hook = renderHook(() => useAiChat(), { wrapper: layout });
    }
    if (position !== 'away') {
      await act(async () => hook.result.current.handleSelectSession('a'));
      expect(hook.result.current.draftDelivery?.revision).toBe(original.revision);
      if (position === 'same text edited again') act(() => hook.result.current.setInputValue('same'));
    }
    await act(async () => receipt.resolve({ code: 200, data: { id: 7, sessionId: 'a' } }));
    window.dispatchEvent(new Event('pagehide'));
    expect(deliveryStore('1', 'a').read()).toEqual([]);
    expect(hook.result.current.deliveries).toEqual([]);
    expect(hook.result.current.inputValue).toBe(position === 'away' ? 'other' : position === 'same text edited again' ? 'same' : '');
    expect(readChatDraft('1', 'b')?.value).toBe('other');
    if (position === 'same text edited again') expect(readChatDraft('1', 'a')?.revision).not.toBe(original.revision);
    else expect(readChatDraft('1', 'a')).toBeNull();
    expect(request.post).toHaveBeenCalledOnce();
    expect(sendChatRunStream).not.toHaveBeenCalled();
  },
);

it('keeps a rejected request independently retryable after editing and a reload', async () => {
  const hook = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => hook.result.current.handleSelectSession('a'));
  act(() => {
    hook.result.current.setInputValue('original');
    void hook.result.current.handleFollowUp('queue', { message: 'original' });
    hook.result.current.setInputValue('replacement');
  });
  await act(async () => receipt.resolve({ code: 409 }));
  hook.unmount();
  const next = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => next.result.current.handleSelectSession('a'));
  expect(next.result.current.inputValue).toBe('replacement');
  expect(next.result.current.draftDelivery).toBeUndefined();
  expect(next.result.current.deliveries[0]?.request.message).toBe('original');
  expect(request.post).toHaveBeenCalledOnce();
});

it('does not consume a later attempt that the ordinary API blocked on an earlier pending marker', async () => {
  const hook = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => hook.result.current.handleSelectSession('a'));
  const draftRevision = crypto.randomUUID();
  sessionStorage.setItem('easyshell-chat-submission-generation', 'generation');
  sessionStorage.setItem('easyshell-chat-submission', JSON.stringify({
    key: crypto.randomUUID(), accountId: '1', generation: 'generation', draftRevision, requestedSessionId: 'a',
  }));
  act(() => hook.result.current.setInputValue('blocked by another submission'));
  act(() => hook.result.current.handleSend());
  const blocked = readChatDraft('1', 'a');
  expect(blocked?.revision).not.toBe(draftRevision);
  act(() => vi.mocked(sendChatRunStream).mock.calls[0][2](new ChatSubmissionError('unresolved')));
  expect(hook.result.current.submissionPending).toBe(true);
  await act(async () => {
    hook.result.current.handleResolveSubmission();
    const run = { sessionId: 'a', runId: 'earlier' };
    receipt.resolve({ code: 200, data: { status: 'ASSOCIATED', ...run, run } });
  });
  expect(hook.result.current.inputValue).toBe('blocked by another submission');
  expect(readChatDraft('1', 'a')).toEqual(blocked);
  expect(hook.result.current.submissionPending).toBe(false);
  expect(sendChatRunStream).toHaveBeenCalledOnce();
});

it('keeps a new file-only submission when a legacy attachment receipt has no draft revision', async () => {
  const hook = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => hook.result.current.handleSelectSession('a'));
  sessionStorage.setItem('easyshell-chat-submission-generation', 'generation');
  sessionStorage.setItem('easyshell-chat-submission', JSON.stringify({ key: crypto.randomUUID(), accountId: '1',
    generation: 'generation', requestedSessionId: 'a', attachmentIds: ['reuse:earlier'] }));
  act(() => hook.result.current.handleReuseAttachments([{ id: 'new', mediaType: 'text/plain', name: 'log', sizeBytes: 5, createdAt: '', inUse: true }]));
  act(() => hook.result.current.handleSend());
  const [body, , reject, , , , , revision] = vi.mocked(sendChatRunStream).mock.calls[0];
  expect(body?.attachmentIds).toEqual(['reuse:new']);
  expect(revision).toBeTruthy();
  expect(readChatDraft('1', 'a')).toEqual({ value: '', revision });
  act(() => reject(new ChatSubmissionError('unresolved')));
  await act(async () => {
    hook.result.current.handleResolveSubmission();
    const run = { sessionId: 'a', runId: 'earlier' };
    receipt.resolve({ code: 200, data: { status: 'ASSOCIATED', ...run, run } });
  });
  expect(hook.result.current.submissionPending).toBe(false);
  expect(hook.result.current.attachments.map(item => item.attachment?.id)).toEqual(['new']);
  expect(readChatDraft('1', 'a')?.revision).toBe(revision);
});

it('retires a detached ordinary receipt by its captured revision while a second composer is submitting', async () => {
  const hook = renderHook(() => useAiChat(), { wrapper: layout });
  for (const sessionId of ['a', 'b']) {
    await act(async () => hook.result.current.handleSelectSession(sessionId));
    act(() => hook.result.current.setInputValue('same'));
    act(() => hook.result.current.handleSend());
  }
  const [first, second] = vi.mocked(sendChatRunStream).mock.calls;
  expect(readChatDraft('1', 'a')?.revision).toBe(first[7]);
  expect(readChatDraft('1', 'b')?.revision).toBe(second[7]);
  act(() => first[5]!({ sessionId: 'a', runId: 'first', status: 'RUNNING', oldestSequence: 1, latestSequence: 0,
    content: '', contentTruncated: false, recoveryScope: 'PROCESS_LOCAL', events: [] }));
  expect(readChatDraft('1', 'a')).toBeNull();
  expect(readChatDraft('1', 'b')?.revision).toBe(second[7]);
  expect(hook.result.current.currentSessionId).toBe('b');
  act(() => second[2](new ChatSubmissionError('rejected')));
  expect(hook.result.current.inputValue).toBe('same');
});

it('retains a newly persisted edit through a delayed ordinary rejection and pagehide', async () => {
  const hook = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => {});
  act(() => hook.result.current.setInputValue('submitted'));
  act(() => hook.result.current.handleSend());
  writeChatDraft('1', null, 'another editor');
  const later = readChatDraft('1', null);
  act(() => vi.mocked(sendChatRunStream).mock.calls[0][2](new ChatSubmissionError('rejected')));
  window.dispatchEvent(new Event('pagehide'));
  expect(hook.result.current.inputValue).toBe('another editor');
  expect(readChatDraft('1', null)).toEqual(later);
});

it('keeps composing in memory across session changes when draft writes are unavailable', async () => {
  const hook = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => hook.result.current.handleSelectSession('a'));
  vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw new Error('quota'); });
  act(() => hook.result.current.setInputValue('still editing'));
  await act(async () => hook.result.current.handleSelectSession('b'));
  expect(hook.result.current.inputValue).toBe('');
  await act(async () => hook.result.current.handleSelectSession('a'));
  expect(hook.result.current.inputValue).toBe('still editing');
  await act(async () => { await hook.result.current.handleFollowUp('queue', { message: 'still editing' }); });
  expect(request.post).not.toHaveBeenCalled();
  expect(hook.result.current.inputValue).toBe('still editing');
});

it.each(['associated', 'unavailable', 'newer edit'] as const)(
  'verifies a pending ordinary submission independently of the layout, settling only its exact origin: %s', async outcome => {
    const draftRevision = crypto.randomUUID();
    const key = crypto.randomUUID();
    sessionStorage.setItem('easyshell-chat-submission-generation', 'generation');
    sessionStorage.setItem('easyshell-chat-submission', JSON.stringify({
      key, accountId: '1', generation: 'generation', draftRevision, requestedSessionId: 'a',
    }));
    writeChatDraft('1', 'a', 'original', draftRevision);
    writeChatDraft('1', null, 'new');
    const hook = renderHook(() => useAiChat(), { wrapper: layout });
    await act(async () => hook.result.current.handleSelectSession('a'));
    if (outcome === 'newer edit') act(() => hook.result.current.setInputValue('original'));
    await act(async () => hook.result.current.handleSelectSession('b'));
    act(() => hook.result.current.setInputValue('unrelated'));
    expect(request.get).toHaveBeenCalledWith(me);
    expect(request.get).toHaveBeenCalledWith(lookup, expect.objectContaining({ headers: { 'Idempotency-Key': key } }));
    const run = { sessionId: 'a', runId: 'run' };
    await act(async () => receipt.resolve({ code: 200, data: { status: 'ASSOCIATED', ...run,
      ...(outcome === 'unavailable' ? { sessionUnavailable: true, run: null } : { run }) } }));
    expect(hook.result.current.currentSessionId).toBe('b');
    expect(hook.result.current.inputValue).toBe('unrelated');
    expect(readChatDraft('1', null)?.value).toBe('new');
    if (outcome === 'newer edit') {
      expect(readChatDraft('1', 'a')?.value).toBe('original');
      expect(readChatDraft('1', 'a')?.revision).not.toBe(draftRevision);
    } else expect(readChatDraft('1', 'a')).toBeNull();
    expect(request.post).not.toHaveBeenCalled();
    expect(sendChatRunStream).not.toHaveBeenCalled();
  },
);
