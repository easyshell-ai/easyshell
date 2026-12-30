import { act, cleanup, renderHook, waitFor } from '@testing-library/react';
import type { PropsWithChildren } from 'react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { ChatSubmissionError, sendChatRunStream } from '../api/ai';
import request, { clearSession, getSessionEpoch } from '../api/request';
import { VerifiedSessionContext } from '../contexts/verifiedSession';
import { readChatDraft, writeChatDraft } from '../utils/chatDraft';
import { deliveryStore } from './chatDelivery';
import { chatRuntime } from './chatRuntime';
import { useAiChat } from './useAiChat';

vi.mock('../api/ai', async importOriginal => ({
  ...await importOriginal<typeof import('../api/ai')>(), sendChatRunStream: vi.fn(),
}));
vi.mock('antd', () => ({ theme: { useToken: () => ({ token: {} }) },
  message: { info: vi.fn(), error: vi.fn(), warning: vi.fn(), success: vi.fn() } }));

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
const marker = 'easyshell-chat-submission';
const original = await vi.importActual<typeof import('../api/ai')>('../api/ai');
const activeRun = { sessionId: 'b', runId: 'other', status: 'RUNNING', oldestSequence: 1, latestSequence: 0,
  content: '', contentTruncated: false, recoveryScope: 'PROCESS_LOCAL', events: [] } as const;
let runningSession: string | undefined;
let receipt: ReturnType<typeof deferred>;
beforeEach(() => {
  userId = 1;
  runningSession = undefined;
  receipt = deferred();
  vi.spyOn(request, 'get').mockImplementation(async path => {
    if (path === me) return { code: 200, data: { id: userId } };
    if (path === '/v1/host/list') return { code: 200, data: [{ id: 'host-a' }, { id: 'host-b' }] };
    if (path === '/v1/cluster/chat-targets') return { code: 200, data: [
      { id: 42, name: 'cluster', membershipRevision: 1, agentIds: ['host-a', 'host-b'] },
    ] };
    if (path === lookup) return await receipt.promise as never;
    const sessionId = path.match(/\/sessions\/([^/]+)\/recovery$/)?.[1];
    if (sessionId) return { code: 200, data: { sessionId, messages: [], run: sessionId === runningSession ? activeRun : null } };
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
  act(() => { void old.handleFollowUp('queue', old.buildQueueRequest('first')); });
  expect(request.post).toHaveBeenCalledOnce();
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
  act(() => {
    hook.result.current.setSelectedTargetIds(['host-a']);
    hook.result.current.handleReuseAttachments([{ id: 'second-file', mediaType: 'text/plain', name: 'note',
      sizeBytes: 2, createdAt: '', inUse: true }]);
  });
  expect(hook.result.current.buildQueueRequest('second')).toMatchObject({
    targetAgentIds: ['host-a'], attachmentIds: ['reuse:second-file'],
  });
  const stale = old.buildQueueRequest('first');
  expect(stale).not.toHaveProperty('targetAgentIds');
  expect(stale).not.toHaveProperty('attachmentIds');
});

it.each(['live', 'completed'] as const)('retires the %s projection on same-epoch account replacement', async stage => {
  const hook = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => hook.result.current.handleSelectSession('a'));
  act(() => hook.result.current.handleSuggestedPrompt('private prompt'));
  const [, event, , complete] = vi.mocked(sendChatRunStream).mock.calls[0];
  const controller = vi.mocked(sendChatRunStream).mock.results[0].value as AbortController;
  act(() => event({ type: 'CONTENT', content: 'private answer' }));
  if (stage === 'completed') {
    await act(async () => complete());
    expect(hook.result.current.terminalReply?.message?.content).toBe('private answer');
  } else {
    await waitFor(() => expect(hook.result.current.liveReply.getSnapshot().content).toBe('private answer'));
  }
  const epoch = getSessionEpoch();
  userId = 2;
  hook.rerender();
  await act(async () => {
    event({ type: 'CONTENT', content: 'late' });
    complete();
  });
  expect(getSessionEpoch()).toBe(epoch);
  if (stage === 'live') expect(controller.signal.aborted).toBe(true);
  expect(hook.result.current.messages).toEqual([]);
  expect(hook.result.current.liveReply.getSnapshot().content).toBe('');
  expect(hook.result.current.terminalReply).toBeUndefined();
  hook.unmount();
  const next = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => next.result.current.handleSelectSession('a'));
  expect(next.result.current.messages).toEqual([]);
  expect(next.result.current.isStreaming).toBe(false);
  expect(sendChatRunStream).toHaveBeenCalledOnce();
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
      void hook.result.current.handleFollowUp('queue', hook.result.current.buildQueueRequest('same'));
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
    void hook.result.current.handleFollowUp('queue', hook.result.current.buildQueueRequest('original'));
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

async function submitDelayed(sessionId?: string, ids?: string[], workspace?: number) {
  vi.mocked(sendChatRunStream).mockImplementationOnce(original.sendChatRunStream);
  const post = deferred();
  vi.mocked(request.post).mockImplementationOnce(async () => await post.promise as never);
  const hook = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => { if (sessionId) hook.result.current.handleSelectSession(sessionId); });
  if (workspace) act(() => hook.result.current.setActiveWorkspaceClusterId(workspace));
  if (ids) act(() => hook.result.current.setSelectedTargetIds(ids));
  act(() => hook.result.current.setInputValue('original'));
  await act(async () => hook.result.current.handleSend());
  expect(request.post).toHaveBeenCalledOnce();
  expect(hook.result.current.submitting).toBe(true);
  expect(sessionStorage.getItem(marker)).not.toBeNull();
  return { hook, post, controller: vi.mocked(sendChatRunStream).mock.results[0].value as AbortController };
}

async function reloadChat(hook: { unmount(): void }, projectId: number | null = null) {
  hook.unmount();
  const storage = Object.entries(sessionStorage);
  chatRuntime.reset();
  for (const [key, value] of storage) sessionStorage.setItem(key, value);
  const next = renderHook(() => useAiChat({ projectId }), { wrapper: layout });
  await act(async () => {});
  return next;
}

it.each([[], ['host-a']].map(ids => ({ ids })))('reopens rejected global text only with its own scope $ids', async ({ ids }) => {
  const { hook, post } = await submitDelayed(undefined, ids);
  act(() => {
    hook.result.current.handleNewChat();
    hook.result.current.setActiveWorkspaceClusterId(42);
  });
  await act(async () => post.resolve({ code: 400 }));
  hook.unmount();
  const next = renderHook(() => useAiChat({ projectId: 42 }), { wrapper: layout });
  await act(async () => {});
  expect(next.result.current.inputValue).toBe('');
  act(() => next.result.current.handleNewChat());
  act(() => next.result.current.handleSend());
  expect(vi.mocked(sendChatRunStream).mock.calls[1]?.[0]).toMatchObject({
    message: 'original', targetAgentIds: ids, workspaceClusterId: null,
  });
});

it.each(['ABANDONED', 'RETIRED'])('returns released files and text to their project after global reload: %s', async status => {
  const file = { id: 'f1', name: 'note', mediaType: 'text/plain', sizeBytes: 2, createdAt: '', inUse: true };
  const get = vi.mocked(request.get).getMockImplementation()!;
  vi.mocked(request.get).mockImplementation((path, config) => path.endsWith('/f1')
    ? Promise.resolve({ code: 200, data: { ...file, sessionId: 'source', messageId: 1 } }) : get(path, config));
  const hook = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => {});
  act(() => hook.result.current.setActiveWorkspaceClusterId(42));
  act(() => {
    hook.result.current.handleReuseAttachments([file]);
    hook.result.current.setInputValue('project only');
  });
  vi.mocked(sendChatRunStream).mockImplementationOnce(original.sendChatRunStream);
  await act(async () => hook.result.current.handleSend());
  expect(vi.mocked(request.post).mock.calls[0][1]).toMatchObject({ workspaceClusterId: 42, attachmentIds: ['reuse:f1'] });
  act(() => hook.result.current.handleNewChat());
  const next = await reloadChat(hook);
  await act(async () => receipt.resolve({ code: 200, data: { status } }));
  expect(next.result.current).toMatchObject({ inputValue: '', attachments: [], activeWorkspaceClusterId: null });
  await act(async () => next.result.current.setActiveWorkspaceClusterId(42));
  expect(next.result.current.inputValue).toBe('project only');
  act(() => next.result.current.handleSend());
  expect(vi.mocked(sendChatRunStream).mock.calls[1]?.[0]).toMatchObject({
    message: 'project only', workspaceClusterId: 42, attachmentIds: ['reuse:f1'],
  });
});

it.each([null, 42])('detaches a hidden submission when starting another chat in the same slot %s', async projectId => {
  const post = deferred();
  vi.mocked(sendChatRunStream).mockImplementationOnce(original.sendChatRunStream);
  vi.mocked(request.post).mockImplementationOnce(async () => await post.promise as never);
  const hook = renderHook(() => useAiChat({ projectId }), { wrapper: layout });
  await act(async () => {});
  const file = { id: 'f1', name: 'note', mediaType: 'text/plain', sizeBytes: 2, createdAt: '', inUse: true };
  act(() => {
    hook.result.current.handleReuseAttachments([file]);
    hook.result.current.setSelectedTargetIds(['host-a']);
    hook.result.current.setInputValue('first');
  });
  await act(async () => hook.result.current.handleSend());
  expect(vi.mocked(request.post).mock.calls[0][1]).toMatchObject({ attachmentIds: ['reuse:f1'] });
  act(() => hook.result.current.handleNewChat(projectId));
  vi.mocked(request.get).mockResolvedValueOnce({ code: 200, data: file });
  await act(async () => post.resolve({ code: 400 }));
  expect(hook.result.current).toMatchObject({ inputValue: '', attachments: [], targetSelectionMode: 'default' });
  act(() => hook.result.current.setInputValue('second'));
  act(() => hook.result.current.handleSend());
  expect(vi.mocked(sendChatRunStream).mock.calls[1][0]).not.toHaveProperty('attachmentIds');
});

it.each([{ slot: 'a', id: 'f1' }, { slot: 'a', id: 'reuse:f1' }, { slot: 42, id: 'f1' }, { slot: 42, id: 'reuse:f1', failed: true }])(
  'waits for a restored attachment before sending ($slot, $id, $failed)', async ({ slot, id, failed }) => {
    const metadata = deferred();
    const get = vi.mocked(request.get).getMockImplementation()!;
    vi.mocked(request.get).mockImplementation((path, config) => path.endsWith('/f1') ? metadata.promise as never : get(path, config));
    writeChatDraft('1', slot, 'original', crypto.randomUUID(), [], [id]);
    const hook = renderHook(() => useAiChat(typeof slot === 'string'
      ? { resourceSession: { sessionId: slot, status: 'legacy', conversationAvailable: true } } : { projectId: slot }), { wrapper: layout });
    await act(async () => { if (typeof slot === 'string') hook.result.current.handleSelectSession(slot); });
    expect(hook.result.current.inputValue).toBe('original');
    act(() => hook.result.current.handleSend());
    expect(sendChatRunStream).not.toHaveBeenCalled();
    await act(async () => metadata.resolve({ code: failed ? 403 : 200, data: { id: 'f1', sizeBytes: 3, name: 'note' } }));
    if (failed) {
      act(() => hook.result.current.handleSend());
      expect(sendChatRunStream).not.toHaveBeenCalled();
      act(() => hook.result.current.handleRemoveAttachment(hook.result.current.attachments[0].key));
    }
    act(() => hook.result.current.handleSend());
    const body = vi.mocked(sendChatRunStream).mock.calls[0]?.[0];
    expect(body).toMatchObject({ message: 'original', targetAgentIds: [] });
    expect(body?.attachmentIds).toEqual(failed ? undefined : [id]);
  });

function failDraftWrite(matches: (record: { value?: string }) => boolean) {
  const write = Storage.prototype.setItem;
  let failed = false;
  vi.spyOn(Storage.prototype, 'setItem').mockImplementation(function (this: Storage, key, value) {
    if (!failed && key.startsWith('easyshell.chat.draft:') && matches(JSON.parse(value))) {
      failed = true;
      throw new DOMException('', 'QuotaExceededError');
    }
    write.call(this, key, value);
  });
  return () => failed;
}

it.each(['pin', 'consume'])('never reopens accepted text after a failed %s write', async phase => {
  const hook = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => hook.result.current.handleSelectSession('a'));
  act(() => {
    hook.result.current.setSelectedTargetIds([]);
    hook.result.current.setInputValue('once');
  });
  window.dispatchEvent(new Event('pagehide'));
  const failed = failDraftWrite(r => phase === 'pin' ? r.value === 'once' : r.value === undefined);
  vi.mocked(sendChatRunStream).mockImplementationOnce(original.sendChatRunStream);
  const run = { ...activeRun, sessionId: 'a', status: 'COMPLETED', finalized: true, presentationEvents: [] };
  await act(async () => {
    hook.result.current.handleSend();
    receipt.resolve({ code: 200, data: { status: 'ASSOCIATED', runId: run.runId, sessionId: 'a', run } });
  });
  expect(failed()).toBe(true);
  expect(sessionStorage.getItem(marker)).toBeNull();
  const next = await reloadChat(hook);
  await act(async () => next.result.current.handleSelectSession('a'));
  expect(next.result.current).toMatchObject({ inputValue: '', targetSelectionMode: 'explicit-empty' });
});

it('keeps an unmounted project edit after a failed final save and a background global acceptance', async () => {
  const { hook, post } = await submitDelayed(undefined, ['host-a']);
  act(() => {
    hook.result.current.handleNewChat();
    hook.result.current.setActiveWorkspaceClusterId(42);
  });
  act(() => {
    hook.result.current.setSelectedTargetIds([]);
    hook.result.current.setInputValue('project');
  });
  const failed = failDraftWrite(r => r.value === 'project');
  hook.unmount();
  expect(failed()).toBe(true);
  const run = { ...activeRun, sessionId: 'created', status: 'COMPLETED', finalized: true, presentationEvents: [] };
  await act(async () => post.resolve({ code: 200, data: { status: 'ASSOCIATED', runId: run.runId, sessionId: run.sessionId, run } }));
  const next = renderHook(() => useAiChat({ projectId: 42, draftRoute: 'project' }), { wrapper: layout });
  await act(async () => {});
  expect(next.result.current).toMatchObject({ inputValue: 'project', targetSelectionMode: 'explicit-empty', activeWorkspaceClusterId: 42 });
});

it.each([{ ids: undefined }, { ids: ['host-a'] }, { ids: ['host-a'], pending: true }])(
  'retries a scope-only edit after a failed write (ids=$ids, pending=$pending)', async ({ ids, pending }) => {
    const { hook, post } = await submitDelayed(undefined, ids);
    if (pending) act(() => hook.result.current.handleStop());
    await act(async () => post.resolve({ code: 400 }));
    vi.spyOn(Storage.prototype, 'setItem').mockImplementationOnce(() => { throw new DOMException('', 'QuotaExceededError'); });
    act(() => hook.result.current.setSelectedTargetIds([]));
    if (pending) await act(async () => {
      hook.result.current.handleResolveSubmission();
      receipt.resolve({ code: 200, data: { status: 'ABANDONED' } });
    });
    window.dispatchEvent(new Event('pagehide'));
    const next = await reloadChat(hook);
    act(() => next.result.current.handleSend());
    expect(vi.mocked(sendChatRunStream).mock.calls[1][0]).toMatchObject({ targetAgentIds: [], message: 'original' });
  });

it.each([
  { edit: [] }, { edit: ['host-b'] }, { edit: null },
  { edit: [], replacement: 'new text' },
  { edit: ['host-b'], accepted: true },
])('separates a pending first send from edits across refresh: $edit, replacement=$replacement, accepted=$accepted',
  async ({ edit, replacement, accepted }) => {
    const { hook, post } = await submitDelayed(undefined, ['host-a']);
    act(() => hook.result.current.handleStop());
    await act(async () => post.resolve({ code: 400 }));
    expect(hook.result.current.submissionPending).toBe(true);
    act(() => {
      if (edit === null) hook.result.current.resetTargetSelection();
      else hook.result.current.setSelectedTargetIds(edit);
      if (replacement) hook.result.current.setInputValue(replacement);
    });
    const next = await reloadChat(hook);
    const run = { sessionId: 'assigned', runId: 'accepted' };
    const data = accepted ? { status: 'ASSOCIATED', ...run, run } : { status: 'ABANDONED' };
    await act(async () => receipt.resolve({ code: 200, data }));
    expect(sessionStorage.getItem(marker)).toBeNull();
    expect(request.post).toHaveBeenCalledOnce();
    if (accepted) {
      expect(next.result.current.currentSessionId).toBe(run.sessionId);
      act(() => next.result.current.handleSuggestedPrompt('continue'));
    } else {
      expect(next.result.current.inputValue).toBe(replacement ?? 'original');
      act(() => next.result.current.handleSend());
    }
    const requestBody = vi.mocked(sendChatRunStream).mock.calls[1][0];
    if (edit === null) expect(requestBody).not.toHaveProperty('targetAgentIds');
    else expect(requestBody?.targetAgentIds).toEqual(accepted ? ['host-a'] : edit);
  });

it.each([
  { ids: ['host-a'], check: true }, { ids: [], check: true },
  { ids: ['host-a'], check: false }, { ids: [], check: false },
  { ids: ['host-a'], check: true, edit: [] },
  { ids: ['host-a'], check: true, workspace: 42 },
])('keeps scope $ids after settling in the original tab before refresh (check=$check, edit=$edit, workspace=$workspace)', async ({ ids, check, edit, workspace }) => {
  const { hook, post } = await submitDelayed(undefined, ids, workspace);
  if (check) {
    act(() => hook.result.current.handleStop());
    await act(async () => post.resolve({ code: 400 }));
    expect(hook.result.current.submissionPending).toBe(true);
    if (edit) act(() => hook.result.current.setSelectedTargetIds(edit));
    await act(async () => {
      hook.result.current.handleResolveSubmission();
      receipt.resolve({ code: 200, data: { status: 'ABANDONED' } });
    });
  } else await act(async () => post.resolve({ code: 400 }));
  expect(hook.result.current.inputValue).toBe('original');
  expect(sessionStorage.getItem(marker)).toBeNull();
  const next = await reloadChat(hook);
  if (workspace) act(() => next.result.current.setActiveWorkspaceClusterId(workspace));
  expect(next.result.current.inputValue).toBe('original');
  act(() => next.result.current.handleSend());
  expect(vi.mocked(sendChatRunStream).mock.calls[1][0]).toMatchObject({
    message: 'original', workspaceClusterId: workspace ?? null, targetAgentIds: edit ?? ids,
  });
});

it('releases a replaced POST into verification when another session resumes and abort never calls back', async () => {
  const { hook, post, controller } = await submitDelayed('a');
  runningSession = 'b';
  await act(async () => hook.result.current.handleSelectSession('b'));
  expect(controller.signal.aborted).toBe(true);
  const [, , , complete, recovered] = vi.mocked(sendChatRunStream).mock.calls[1];
  expect(recovered).toEqual(activeRun);
  await act(async () => { post.resolve({ code: 400 }); complete(); });
  expect(hook.result.current.currentSessionId).toBe('b');
  expect(hook.result.current.isStreaming).toBe(false);
  expect(hook.result.current.submitting).toBe(false);
  expect(hook.result.current.submissionPending).toBe(true);
  act(() => hook.result.current.handleSuggestedPrompt('duplicate'));
  expect(request.post).toHaveBeenCalledOnce();
  await act(async () => {
    hook.result.current.handleResolveSubmission();
    receipt.resolve({ code: 200, data: { status: 'ABANDONED' } });
  });
  expect(hook.result.current.submissionPending).toBe(false);
  expect(hook.result.current.currentSessionId).toBe('b');
  expect(readChatDraft('1', 'a')?.value).toBe('original');
  expect(sessionStorage.getItem(marker)).toBeNull();
});

it.each([{ ids: [] }, { ids: ['host-a'] }, { ids: ['host-a'], edit: [] },
  { ids: [], quota: true }, { ids: ['host-a'], edit: ['host-b'], quota: true }])(
  'keeps a newer draft scoped after opening a background first-send receipt and returning ($ids, edit=$edit, quota=$quota)',
  async ({ ids, edit, quota }) => {
    const { hook, post } = await submitDelayed(undefined, ids);
    act(() => {
      if (edit) hook.result.current.setSelectedTargetIds(edit);
      hook.result.current.setInputValue('next');
    });
    if (quota) vi.spyOn(Storage.prototype, 'setItem').mockImplementationOnce(() => { throw new DOMException('', 'QuotaExceededError'); });
    await act(async () => hook.result.current.handleSelectSession('other'));
    if (quota) expect(JSON.parse(sessionStorage.getItem('easyshell.chat.draft:["1",null]')!).value).toBe('original');
    const run = { ...activeRun, sessionId: 'created', runId: 'new', status: 'COMPLETED', finalized: true,
      content: 'answer', presentationEvents: [] };
    await act(async () => post.resolve({ code: 200, data: { status: 'ASSOCIATED', sessionId: run.sessionId, runId: run.runId, run } }));
    expect(hook.result.current.currentSessionId).toBe('other');
    await act(async () => hook.result.current.handleResolveSubmission());
    expect(hook.result.current).toMatchObject({ currentSessionId: 'created', selectedTargetIds: ids });
    act(() => hook.result.current.handleNewChat());
    expect(hook.result.current.inputValue).toBe('next');
    act(() => hook.result.current.handleSend());
    expect(vi.mocked(sendChatRunStream).mock.calls[1][0]).toMatchObject({
      message: 'next', sessionId: undefined, targetAgentIds: edit ?? ids,
    });
  });

it('respects an explicit reset in the assigned session before the first-send receipt arrives', async () => {
  const { hook, post } = await submitDelayed(undefined, ['host-a']);
  act(() => hook.result.current.handleStop());
  await act(async () => post.resolve({ code: 400 }));
  act(() => hook.result.current.handleResolveSubmission());
  await act(async () => hook.result.current.handleSelectSession('assigned'));
  act(() => {
    hook.result.current.setSelectedTargetIds([]);
    hook.result.current.resetTargetSelection();
  });
  const run = { sessionId: 'assigned', runId: 'accepted' };
  await act(async () => receipt.resolve({ code: 200, data: { status: 'ASSOCIATED', ...run, run } }));
  act(() => hook.result.current.handleSuggestedPrompt('next'));
  expect(vi.mocked(sendChatRunStream).mock.calls[1][0]).not.toHaveProperty('targetAgentIds');
});

it.each([
  { check: false, edit: [] }, { check: true, edit: ['host-b'] }, { check: false, edit: null },
  { check: false, edit: [], quota: true }, { check: true, edit: [], quota: true },
  { check: false, edit: [], remount: true },
])('moves the next message before debounce (check=$check, edit=$edit, quota=$quota, remount=$remount)', async ({ check, edit, quota, remount }) => {
  const { hook: first, post } = await submitDelayed(undefined, ['host-a']);
  let hook = first;
  if (check) {
    act(() => hook.result.current.handleStop());
    await act(async () => post.resolve({ code: 400 }));
  }
  act(() => hook.result.current.setInputValue('partial'));
  window.dispatchEvent(new Event('pagehide'));
  expect(readChatDraft('1', null)?.value).toBe('partial');
  if (remount) {
    hook.unmount();
    hook = renderHook(() => useAiChat(), { wrapper: layout });
    await act(async () => {});
    expect(hook.result.current.inputValue).toBe('partial');
  }
  const setItem = Storage.prototype.setItem;
  let failed = false;
  if (quota) vi.spyOn(Storage.prototype, 'setItem').mockImplementation(function (this: Storage, key, value) {
    if (!failed && key === 'easyshell.chat.draft:["1","created"]') {
      failed = true;
      throw new DOMException('', 'QuotaExceededError');
    }
    setItem.call(this, key, value);
  });
  const run = { ...activeRun, sessionId: 'created', runId: 'new', status: 'COMPLETED', finalized: true,
    content: 'answer', presentationEvents: [] };
  await act(async () => {
    hook.result.current.setInputValue('next');
    if (edit === null) hook.result.current.resetTargetSelection();
    else hook.result.current.setSelectedTargetIds(edit);
    if (check) hook.result.current.handleResolveSubmission();
    (check ? receipt : post).resolve({ code: 200, data: { status: 'ASSOCIATED', sessionId: run.sessionId, runId: run.runId, run } });
  });
  expect(hook.result.current).toMatchObject({ currentSessionId: 'created', inputValue: 'next' });
  if (quota) {
    expect(failed).toBe(true);
    act(() => hook.result.current.handleNewChat());
    expect(hook.result.current.inputValue).toBe('');
    await act(async () => hook.result.current.handleSelectSession('created'));
  }
  expect(readChatDraft('1', 'created')?.value).toBe('next');
  expect(readChatDraft('1', null)).toBeNull();
  act(() => hook.result.current.handleSend());
  expect(vi.mocked(request.post).mock.calls[0][1]).toMatchObject({ targetAgentIds: ['host-a'] });
  const second = vi.mocked(sendChatRunStream).mock.calls[1][0];
  expect(second).toMatchObject({ sessionId: 'created', message: 'next' });
  if (edit === null) expect(second).not.toHaveProperty('targetAgentIds');
  else expect(second?.targetAgentIds).toEqual(edit);
});

it('reloads the migrated text and scope together when separate preference storage is unavailable', async () => {
  const { hook, post } = await submitDelayed(undefined, ['host-a']);
  act(() => {
    hook.result.current.setInputValue('next');
    hook.result.current.setSelectedTargetIds([]);
  });
  const setItem = Storage.prototype.setItem;
  vi.spyOn(Storage.prototype, 'setItem').mockImplementation(function (this: Storage, key, value) {
    if (key === 'easyshell-chat-target-preferences') throw new DOMException('', 'QuotaExceededError');
    setItem.call(this, key, value);
  });
  const run = { ...activeRun, sessionId: 'created', runId: 'new', status: 'COMPLETED', finalized: true,
    content: 'answer', presentationEvents: [] };
  await act(async () => post.resolve({ code: 200, data: { status: 'ASSOCIATED', sessionId: run.sessionId, runId: run.runId, run } }));
  vi.mocked(Storage.prototype.setItem).mockRestore();
  const next = await reloadChat(hook);
  await act(async () => next.result.current.handleSelectSession('created'));
  act(() => next.result.current.handleSend());
  expect(vi.mocked(sendChatRunStream).mock.calls[1][0]).toMatchObject({ sessionId: 'created', targetAgentIds: [], message: 'next' });
});

it.each(['associated', 'rejected', 'unresolved'] as const)('settles a delayed %s POST in the remounted editor', async outcome => {
  const { hook, post } = await submitDelayed();
  hook.unmount();
  const next = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => {});
  expect(next.result.current.isStreaming).toBe(true);
  expect(next.result.current.submitting).toBe(true);
  const run = { ...activeRun, sessionId: 'created', runId: 'new', status: 'COMPLETED', finalized: true,
    content: 'answer', presentationEvents: [] };
  await act(async () => {
    if (outcome === 'associated') post.resolve({ code: 200, data: { status: 'ASSOCIATED', sessionId: run.sessionId, runId: run.runId, run } });
    else if (outcome === 'rejected') post.resolve({ code: 400, message: 'rejected' });
    else {
      post.resolve({ code: 503 });
      receipt.resolve({ code: 200, data: { status: 'UNKNOWN', canRetire: true } });
    }
  });
  expect(next.result.current.isStreaming).toBe(false);
  expect(next.result.current.submitting).toBe(false);
  expect(next.result.current.submissionPending).toBe(outcome === 'unresolved');
  expect(next.result.current.submissionCanRetire).toBe(outcome === 'unresolved');
  expect(request.post).toHaveBeenCalledOnce();
  if (outcome === 'associated') {
    expect(next.result.current.currentSessionId).toBe('created');
    expect(next.result.current.messages.at(-1)?.content).toBe('answer');
    expect(readChatDraft('1', null)).toBeNull();
  } else {
    expect(next.result.current.messages).toEqual([]);
    expect(next.result.current.currentSessionId).toBeNull();
    expect(next.result.current.inputValue).toBe('original');
  }
  expect(!!sessionStorage.getItem(marker)).toBe(outcome === 'unresolved');
});

it.each(['open', 'delete'])('settles a detached receipt on %s without taking over later navigation', async action => {
  const { hook, post, controller } = await submitDelayed('a');
  const stale = hook.result.current;
  hook.unmount();
  const next = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => {});
  act(() => stale.handleStop());
  expect(controller.signal.aborted).toBe(false);
  act(() => next.result.current.handleStop());
  expect(controller.signal.aborted).toBe(true);
  expect(next.result.current).toMatchObject({ submitting: false, submissionPending: true, isStreaming: false, messages: [] });
  const run = { sessionId: 'a', runId: 'receipt' };
  await act(async () => {
    post.resolve({ code: 400 });
    next.result.current.handleResolveSubmission();
    next.result.current.handleResolveSubmission();
  });
  expect(next.result.current.submissionChecking).toBe(true);
  await act(async () => next.result.current.handleSelectSession('b'));
  act(() => next.result.current.setInputValue('next edit'));
  await act(async () => receipt.resolve({ code: 200, data: { status: 'ASSOCIATED', ...run, run } }));
  expect(next.result.current).toMatchObject({ currentSessionId: 'b', inputValue: 'next edit', submissionChecking: false });
  expect(readChatDraft('1', 'a')).toBeNull();
  expect(sessionStorage.getItem(marker)).not.toBeNull();
  if (action === 'delete') {
    vi.spyOn(request, 'delete').mockResolvedValue({ code: 200 });
    await act(async () => next.result.current.handleDeleteSession('a'));
    expect(next.result.current).toMatchObject({ currentSessionId: 'b', inputValue: 'next edit' });
  } else await act(async () => next.result.current.handleSelectSession('a'));
  expect(next.result.current.submissionPending).toBe(false);
  expect(sessionStorage.getItem(marker)).toBeNull();
  expect(vi.mocked(request.post).mock.calls.map(([path]) => path)).toEqual(['/v1/ai/chat/runs', `${lookup}/abandon`]);
  expect(sendChatRunStream).toHaveBeenCalledOnce();
  if (action === 'delete') {
    act(() => next.result.current.handleSend());
    expect(vi.mocked(sendChatRunStream).mock.lastCall?.[0]).toMatchObject({ sessionId: 'b', message: 'next edit' });
  }
});

it('prepares files in another idle editor while the first session streams', async () => {
  const hook = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => hook.result.current.handleSelectSession('a'));
  act(() => hook.result.current.handleSuggestedPrompt('work'));
  act(() => vi.mocked(sendChatRunStream).mock.calls[0][5]!({ ...activeRun, events: [], sessionId: 'a' }));
  const first = hook.result.current;
  expect(first.isStreaming).toBe(true);
  await act(async () => first.handleSelectSession('b'));
  const file = { mediaType: 'text/plain', sizeBytes: 2, name: 'note.txt', createdAt: '', inUse: true };
  act(() => first.handleReuseAttachments([{ ...file, id: 'stale' }]));
  act(() => hook.result.current.handleReuseAttachments([{ ...file, id: 'b-file' }]));
  expect(hook.result.current.buildQueueRequest('inspect')).toMatchObject({ sessionId: 'b', attachmentIds: ['reuse:b-file'] });
});

it('fences late submission callbacks after an account change with the same session and epoch', async () => {
  const hook = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => hook.result.current.handleSelectSession('a'));
  act(() => hook.result.current.handleSuggestedPrompt('first'));
  const [, event, fail, complete, , associate] = vi.mocked(sendChatRunStream).mock.calls[0];
  const first = vi.mocked(sendChatRunStream).mock.results[0].value as AbortController;
  userId = 2;
  hook.rerender();
  await act(async () => {});
  expect(first.signal.aborted).toBe(true);
  expect(hook.result.current).toMatchObject({ submitting: false, submissionPending: false });
  vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());
  act(() => hook.result.current.setInputValue('second'));
  act(() => hook.result.current.handleSend());
  act(() => {
    event({ type: 'SESSION', sessionId: 'a' });
    associate!({ ...activeRun, events: [], sessionId: 'a' });
    fail(new ChatSubmissionError('unresolved'));
    complete();
  });
  expect(hook.result.current).toMatchObject({ submitting: true, submissionPending: false, currentSessionId: 'a' });
  expect(readChatDraft('2', 'a')?.value).toBe('second');
  expect(hook.result.current.messages.map(item => item.content)).toEqual(['second']);
});

it('blocks a second composer until the detached POST is settled without taking navigation', async () => {
  const hook = renderHook(() => useAiChat(), { wrapper: layout });
  for (const sessionId of ['a', 'b']) {
    await act(async () => hook.result.current.handleSelectSession(sessionId));
    act(() => hook.result.current.setInputValue('same'));
    act(() => hook.result.current.handleSend());
  }
  expect(sendChatRunStream).toHaveBeenCalledOnce();
  const [first] = vi.mocked(sendChatRunStream).mock.calls;
  expect(readChatDraft('1', 'a')?.revision).toBe(first[7]);
  act(() => first[5]!({ sessionId: 'a', runId: 'first', status: 'RUNNING', oldestSequence: 1, latestSequence: 0,
    content: '', contentTruncated: false, recoveryScope: 'PROCESS_LOCAL', events: [] }));
  expect(readChatDraft('1', 'a')).toBeNull();
  expect(hook.result.current.currentSessionId).toBe('b');
  expect(hook.result.current.inputValue).toBe('same');
  expect(hook.result.current.submitting).toBe(false);
  await act(async () => hook.result.current.handleResolveSubmission());
  expect(hook.result.current.currentSessionId).toBe('a');
  expect(hook.result.current.submissionPending).toBe(false);
  expect(readChatDraft('1', 'b')?.value).toBe('same');
  expect(sendChatRunStream).toHaveBeenCalledOnce();
});

it('retains a newly persisted edit and its scope through a delayed ordinary rejection and pagehide', async () => {
  const hook = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => {});
  act(() => hook.result.current.setSelectedTargetIds(['host-a']));
  act(() => hook.result.current.setInputValue('submitted'));
  act(() => hook.result.current.handleSend());
  writeChatDraft('1', null, 'another editor', crypto.randomUUID(), []);
  const later = readChatDraft('1', null);
  act(() => vi.mocked(sendChatRunStream).mock.calls[0][2](new ChatSubmissionError('rejected')));
  window.dispatchEvent(new Event('pagehide'));
  expect(hook.result.current.inputValue).toBe('another editor');
  expect(hook.result.current.targetSelectionMode).toBe('explicit-empty');
  expect(readChatDraft('1', null)).toEqual(later);
});

it.each([true, false])('migrates a released selection only for its exact draft (matching=%s)', async matching => {
  const revision = crypto.randomUUID();
  writeChatDraft('1', null, 'inspect', revision);
  sessionStorage.setItem('easyshell-chat-target-preferences', JSON.stringify({ accountId: '1', sessions: [],
    draft: { ids: ['host-a'], revision: matching ? revision : crypto.randomUUID() } }));
  const first = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => {});
  const next = await reloadChat(first);
  act(() => next.result.current.handleSend());
  const body = vi.mocked(sendChatRunStream).mock.calls[0][0];
  expect(body?.targetAgentIds).toEqual(matching ? ['host-a'] : undefined);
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
  await act(async () => { await hook.result.current.handleFollowUp('queue', hook.result.current.buildQueueRequest('still editing')); });
  expect(request.post).not.toHaveBeenCalled();
  expect(hook.result.current.inputValue).toBe('still editing');
});

it.each([
  { ids: ['host-a'], status: 'ABANDONED' },
  { ids: [], status: 'RETIRED' },
  { ids: ['unavailable'], status: 'RETIRED' },
  { ids: ['host-a'], status: 'ABANDONED', edit: [] },
  { ids: ['host-a'], status: 'ABANDONED', edit: null },
])('retains first-send targets $ids after reload and $status, respecting later edits', async ({ ids, status, edit }) => {
  const revision = crypto.randomUUID();
  writeChatDraft('1', null, 'inspect', revision);
  const first = original.sendChatRunStream({ message: 'inspect', targetAgentIds: ids }, vi.fn(), vi.fn(), vi.fn(),
    undefined, undefined, undefined, revision);
  await waitFor(() => expect(request.post).toHaveBeenCalledOnce());
  first.abort();
  const hook = renderHook(() => useAiChat(), { wrapper: layout });
  await act(async () => {});
  if (edit === null) act(() => hook.result.current.resetTargetSelection());
  else if (edit) act(() => hook.result.current.setSelectedTargetIds(edit));
  await act(async () => receipt.resolve({ code: 200, data: { status } }));
  expect(sessionStorage.getItem(marker)).toBeNull();
  expect(hook.result.current.inputValue).toBe('inspect');
  expect(sendChatRunStream).not.toHaveBeenCalled();
  act(() => hook.result.current.handleSend());
  if (ids.includes('unavailable')) expect(sendChatRunStream).not.toHaveBeenCalled();
  else if (edit === null) expect(vi.mocked(sendChatRunStream).mock.calls[0][0]).not.toHaveProperty('targetAgentIds');
  else expect(vi.mocked(sendChatRunStream).mock.calls[0][0]).toMatchObject({ message: 'inspect', targetAgentIds: edit ?? ids });
});

it.each([{ ids: ['host-a'] }, { ids: [] }])('keeps the first send scope $ids when reload precedes the session receipt', async ({ ids }) => {
  const first = original.sendChatRunStream({ message: 'inspect', targetAgentIds: ids }, vi.fn(), vi.fn(), vi.fn());
  await waitFor(() => expect(request.post).toHaveBeenCalledOnce());
  first.abort();

  const hook = renderHook(() => useAiChat(), { wrapper: layout });
  const run = { sessionId: 'assigned', runId: 'accepted' };
  await act(async () => receipt.resolve({ code: 200, data: { status: 'ASSOCIATED', ...run, run } }));
  expect(hook.result.current.currentSessionId).toBe(run.sessionId);
  expect(request.post).toHaveBeenCalledOnce();
  expect(sessionStorage.getItem(marker)).toBeNull();
  act(() => hook.result.current.handleSuggestedPrompt('continue'));
  expect(vi.mocked(sendChatRunStream).mock.calls[0][0]).toMatchObject({ sessionId: run.sessionId, targetAgentIds: ids });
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
