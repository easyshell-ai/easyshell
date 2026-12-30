import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, renderHook } from '@testing-library/react';
import { useAiChat } from './useAiChat';
import { getMe } from '../api/auth';
import { getChatMessages, getChatMessagesPage, getChatSessions } from '../api/ai';
import { ChatSubmissionError, type RecoverableChatRun } from '../api/ai';
import { getChatAttachment, uploadChatAttachment } from '../api/chatAttachments';
import { getChatClusterTargets } from '../api/cluster';
import { CHAT_QUEUE_REFRESH_EVENT } from '../pages/ai/chat/queueSendNow';
import { viewerZone } from '../utils/timeZone';
import { readChatDraft, writeChatDraft } from '../utils/chatDraft';
import { deliveryStore } from './chatDelivery';
import type { AgentEvent, AiChatAttachment } from '../types';
vi.mock('../api/auth', () => ({ getMe: vi.fn().mockResolvedValue({ code: 200, data: { id: 1 } }) }));
vi.mock('./chatPresentationScheduler', () => ({ scheduleChatPresentation: (flush: () => void) => flush() }));

const mocks = vi.hoisted(() => ({
  epoch: 0, listeners: new Set<() => void>(), recovery: vi.fn(), send: vi.fn(), stop: vi.fn(), error: vi.fn(), agentDefaults: vi.fn(),
  decideOperation: vi.fn(),
  resolveSubmission: vi.fn(), steer: vi.fn(), enqueue: vi.fn(), runStatus: vi.fn(),
  http: { get: vi.fn(), post: vi.fn() },
}));
vi.mock('../api/agent', () => ({ getAgentDefaults: mocks.agentDefaults }));
vi.mock('../api/request', () => ({ default: mocks.http, getSessionEpoch: () => mocks.epoch, subscribeSessionEpoch: (listener: () => void) => {
  mocks.listeners.add(listener); return () => { mocks.listeners.delete(listener); };
} }));
vi.mock('../api/ai', async importOriginal => ({
  ChatSubmissionError: (await importOriginal<typeof import('../api/ai')>()).ChatSubmissionError,
  associatedChatDraft: (await importOriginal<typeof import('../api/ai')>()).associatedChatDraft,
  resolveChatSubmission: mocks.resolveSubmission,
  steerChat: mocks.steer, enqueueChatQueue: mocks.enqueue,
  getChatSessions: vi.fn().mockResolvedValue({ code: 200, data: [] }),
  getChatMessages: vi.fn().mockResolvedValue({ code: 200, data: [] }),
  getChatMessagesPage: vi.fn().mockResolvedValue({ code: 503 }),
  getChatCompaction: vi.fn().mockResolvedValue({ code: 200, data: null }),
  getChatRecovery: mocks.recovery, sendChatRunStream: mocks.send, stopChatRun: mocks.stop, getChatRun: mocks.runStatus,
  acknowledgeChatSubmission: (await importOriginal<typeof import('../api/ai')>()).acknowledgeChatSubmission,
  deleteChatSession: vi.fn(),
  decidePlatformOperation: mocks.decideOperation,
}));
vi.mock('../api/chatAttachments', async importOriginal => ({
  ...await importOriginal<typeof import('../api/chatAttachments')>(), getChatAttachment: vi.fn(), uploadChatAttachment: vi.fn(),
}));
vi.mock('../api/cluster', () => ({ getChatClusterTargets: vi.fn().mockResolvedValue({ code: 200, data: [] }) }));
vi.mock('../api/host', () => ({ getHostList: vi.fn().mockResolvedValue({ code: 200, data: [{ id: 'host-a' }] }) }));
vi.mock('antd', () => ({ Input: { TextArea: () => null }, theme: { useToken: () => ({ token: {} }) }, message: { error: mocks.error, warning: vi.fn(), success: vi.fn(), info: vi.fn() } }));
vi.mock('../i18n', () => ({ default: { t: (key: string) => key } }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
// Keep the transport and the hook's error class in the same module generation across reload tests.
const originalApi = await vi.importActual<typeof import('../api/ai')>('../api/ai');
const run: RecoverableChatRun = { runId: 'run', sessionId: 'session', status: 'RUNNING', oldestSequence: 1, latestSequence: 0,
  content: '', contentTruncated: false, events: [], recoveryScope: 'PROCESS_LOCAL' };
const sequenced = (events: AgentEvent[]) => events.map((event, index) => ({ sequence: index + 1, event }));
const operation = (operationId: string): AgentEvent => ({ type: 'PLATFORM_OPERATION_CONFIRMATION',
  platformOperationData: { operationId, action: 'ADD_CLUSTER_MEMBERS' } });
// Keep the positional transport contract in one place, including malformed event fixtures.
function streamAt(index = 0) {
  const [request, onEvent, reject, complete, recovered, onRun, onSnapshot, revision, , fileEdits] = mocks.send.mock.calls[index];
  return { request, onEvent, reject, complete, recovered, onRun, onSnapshot, revision, fileEdits };
}

function followUp(chat: ReturnType<typeof useAiChat>, mode: 'queue' | 'steer', text = chat.inputValue, runId?: string) {
  return chat.handleFollowUp(mode, chat.buildQueueRequest(text), runId);
}
beforeEach(() => {
  vi.mocked(getMe).mockReset().mockResolvedValue({ code: 200, data: { id: 1 } } as never);
  mocks.agentDefaults.mockReset().mockResolvedValue({ code: 200, data: {
    defaultAgentKey: 'operations', slots: [
      { key: 'expert', displayName: '专家甲', canBePrimary: true },
      { key: 'operations', displayName: '运维乙', canBePrimary: true },
      { key: 'security', displayName: '安全丙', canBePrimary: true },
    ],
  } });
  mocks.recovery.mockReset().mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: [], run } });
  mocks.send.mockReset().mockReturnValue(new AbortController());
  mocks.resolveSubmission.mockReset();
  mocks.steer.mockReset();
  mocks.enqueue.mockReset();
  vi.mocked(getChatAttachment).mockReset();
  vi.mocked(uploadChatAttachment).mockReset();
  mocks.stop.mockReset().mockResolvedValue({ code: 200 });
  mocks.runStatus.mockReset().mockResolvedValue({ code: 200, data: { ...run, status: 'CANCELLED', finalized: true } });
  mocks.error.mockReset();
  mocks.decideOperation.mockReset().mockResolvedValue({ code: 200 });
});
afterEach(() => { cleanup(); act(() => { mocks.epoch++; mocks.listeners.forEach(listener => listener()); }); });

describe('chat run hook recovery', () => {
  it.each(['rejected', 'FAILED', 'COMPLETED', 'edited'] as const)('settles only the submitted model selection: %s', async outcome => {
    const key = 'easyshell-chat-model-selection';
    const previous = { provider: 'conn_previous', model: 'working', reasoningEffort: 'low' };
    const selected = { provider: 'conn_selected', model: 'alternative', reasoningEffort: 'high' };
    localStorage.setItem(key, JSON.stringify(previous));
    try {
      const hook = renderHook(() => useAiChat());
      await act(async () => {});
      act(() => {
        hook.result.current.handleProviderChange(selected.provider);
        hook.result.current.setModel(selected.model);
        hook.result.current.setReasoningEffort('high');
        hook.result.current.setInputValue('query');
      });
      act(() => hook.result.current.handleSend());
      const { request, reject, onRun: receive } = streamAt();
      expect(request).toMatchObject(selected);
      expect(JSON.parse(localStorage.getItem(key)!)).toEqual(previous);
      if (outcome === 'edited') {
        act(() => hook.result.current.setModel('other'));
        act(() => hook.result.current.setModel(selected.model));
      }
      if (outcome === 'rejected') act(() => reject(new ChatSubmissionError('rejected')));
      else act(() => receive({ ...run, status: outcome === 'edited' ? 'FAILED' : outcome, finalized: true }));
      expect(hook.result.current).toMatchObject(outcome === 'COMPLETED' || outcome === 'edited' ? selected : previous);
      expect(JSON.parse(localStorage.getItem(key)!)).toEqual(outcome === 'COMPLETED' ? selected : previous);
    } finally { localStorage.removeItem(key); }
  });

  describe('model selection after a lost submission acknowledgement', () => {
    const key = 'easyshell-chat-model-selection';
    const previous = { provider: 'conn_previous', model: 'working', reasoningEffort: 'low' };
    const selected = { provider: 'conn_selected', model: 'alternative', reasoningEffort: 'high' };
    const nextDraft = '  next draft\n';
    afterEach(() => { localStorage.removeItem(key); });

    async function submit(receipt: RecoverableChatRun) {
      localStorage.setItem(key, JSON.stringify(previous));
      mocks.send.mockImplementationOnce(originalApi.sendChatRunStream);
      mocks.resolveSubmission.mockImplementationOnce(originalApi.resolveChatSubmission);
      mocks.http.get.mockReset().mockImplementation(async path => path === '/v1/auth/me'
        ? { code: 200, data: { id: 1 } } : { code: 200, data: { status: 'UNKNOWN' } });
      mocks.http.post.mockReset().mockRejectedValueOnce(new Error()).mockResolvedValueOnce({ code: 200,
        data: { status: 'ASSOCIATED', sessionId: receipt.sessionId, runId: receipt.runId, run: receipt } });
      const hook = renderHook(() => useAiChat());
      await act(async () => {});
      act(() => {
        hook.result.current.handleProviderChange(selected.provider);
        hook.result.current.setModel(selected.model);
        hook.result.current.setReasoningEffort('high');
        hook.result.current.setInputValue('query');
      });
      await act(async () => { hook.result.current.handleSend(); });
      expect(mocks.http.post.mock.calls[0][1]).toMatchObject(selected);
      expect(hook.result.current.submissionPending).toBe(true);
      expect(hook.result.current).toMatchObject(selected);
      expect(JSON.parse(localStorage.getItem(key)!)).toEqual(previous);
      act(() => hook.result.current.setInputValue(nextDraft));
      return hook;
    }

    it.each(['FAILED', 'COMPLETED'] as const)('settles the exact %s receipt and carries the next draft into the assigned session', async status => {
      const hook = await submit({ ...run, status, finalized: true });
      if (status === 'COMPLETED') act(() => hook.result.current.setModel('newer'));
      mocks.recovery.mockResolvedValueOnce({ code: 200, data: { sessionId: run.sessionId, messages: [], run: null } });
      await act(async () => hook.result.current.handleResolveSubmission());
      expect(hook.result.current).toMatchObject(status === 'FAILED' ? previous : { ...selected, model: 'newer' });
      expect(JSON.parse(localStorage.getItem(key)!)).toEqual(status === 'FAILED' ? previous : selected);
      expect(hook.result.current.inputValue).toBe(nextDraft);
      expect(readChatDraft('1', run.sessionId)?.value).toBe(nextDraft);
      expect(mocks.send).toHaveBeenCalledOnce();
    });

    it.each([false, true])('waits for the matching stream failure and respects a later same-value edit (%s)', async edited => {
      const hook = await submit(run);
      await act(async () => hook.result.current.handleResolveSubmission());
      const { recovered: resumed, onRun: receive } = streamAt(1);
      expect(resumed).toMatchObject(run);
      const failed = { ...run, status: 'FAILED', finalized: true };
      act(() => receive({ ...failed, finalized: false }));
      expect(hook.result.current).toMatchObject(selected);
      if (edited) act(() => {
        hook.result.current.setModel('other');
        hook.result.current.setModel(selected.model);
      });
      act(() => receive(failed));
      expect(hook.result.current).toMatchObject(edited ? selected : previous);
      expect(hook.result.current.inputValue).toBe(nextDraft);
      expect(JSON.parse(localStorage.getItem(key)!)).toEqual(previous);
    });

    it.each(['matching', 'unrelated', 'epoch'] as const)('checks the run and epoch before confirming from saved history: %s', async scenario => {
      const hook = await submit(run);
      mocks.recovery.mockResolvedValueOnce({ code: 200, data: { sessionId: run.sessionId, messages: [], run: null } });
      await act(async () => hook.result.current.handleResolveSubmission());
      expect(JSON.parse(localStorage.getItem(key)!)).toEqual(previous);
      if (scenario === 'epoch') act(() => { mocks.epoch++; mocks.listeners.forEach(listener => listener()); });
      const saved = { id: 12, sessionId: run.sessionId, role: 'assistant', content: 'saved', createdAt: '' };
      mocks.recovery.mockResolvedValueOnce({ code: 200, data: { sessionId: run.sessionId, messages: [saved],
        run: { ...run, runId: scenario === 'unrelated' ? 'another' : run.runId,
          status: 'WAITING_INPUT', finalized: true, assistantMessageId: saved.id } } });
      await act(async () => hook.result.current.handleSelectSession(run.sessionId));
      expect(hook.result.current.messages).toEqual([saved]);
      expect(JSON.parse(localStorage.getItem(key)!)).toEqual(scenario === 'matching' ? selected : previous);
      expect(mocks.send).toHaveBeenCalledOnce();
    });

    it('does not bind a blocked suggestion to an earlier receipt without a draft revision', async () => {
      localStorage.setItem(key, JSON.stringify(previous));
      const hook = renderHook(() => useAiChat());
      await act(async () => {});
      sessionStorage.setItem('easyshell-chat-submission-generation', 'generation');
      sessionStorage.setItem('easyshell-chat-submission', JSON.stringify({
        key: crypto.randomUUID(), accountId: '1', generation: 'generation',
      }));
      mocks.http.get.mockReset().mockResolvedValue({ code: 200, data: { id: 1 } });
      mocks.http.post.mockReset().mockResolvedValue({ code: 200, data: { status: 'ASSOCIATED',
        sessionId: run.sessionId, runId: run.runId, run: { ...run, status: 'FAILED', finalized: true } } });
      mocks.send.mockImplementationOnce(originalApi.sendChatRunStream);
      mocks.resolveSubmission.mockImplementationOnce(originalApi.resolveChatSubmission);
      mocks.recovery.mockResolvedValueOnce({ code: 200, data: { sessionId: run.sessionId, messages: [], run: null } });
      act(() => hook.result.current.setModel(selected.model));
      await act(async () => hook.result.current.handleSuggestedPrompt('inspect'));
      expect(hook.result.current.submissionPending).toBe(true);
      expect(mocks.http.post).not.toHaveBeenCalled();
      await act(async () => hook.result.current.handleResolveSubmission());
      expect(hook.result.current.submissionPending).toBe(false);
      expect(hook.result.current.model).toBe(selected.model);
      expect(JSON.parse(localStorage.getItem(key)!)).toEqual(previous);
    });
  });

  it.each(['COMPLETED', 'WAITING_INPUT'] as const)('loads a persisted %s as history without reader, completion, or title timers', async status => {
    vi.useFakeTimers();
    try {
      const saved = { id: 12, sessionId: 'session', role: 'assistant', content: 'stored reply', createdAt: '', attachments: [{ id: 'file' }] };
      mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: [saved], responseSource: 'MESSAGE',
        run: { ...run, status, assistantMessageId: 12, recoveryScope: 'PERSISTENT', finalized: true } } });
      const hook = renderHook(() => useAiChat());
      await act(async () => {});
      vi.mocked(getChatSessions).mockClear();
      await act(async () => hook.result.current.handleSelectSession('session'));
      await act(async () => vi.advanceTimersByTimeAsync(12_000));
      expect(hook.result.current.runState).toMatchObject({ status, runId: run.runId });
      expect(hook.result.current.messages).toEqual([saved]);
      expect(hook.result.current.isStreaming).toBe(false);
      expect(mocks.send).not.toHaveBeenCalled();
      expect(mocks.recovery).toHaveBeenCalledTimes(1);
      expect(getChatSessions).not.toHaveBeenCalled();
    } finally { vi.useRealTimers(); }
  });

  it.each(['FAILED', 'CANCELLED'] as const)('accepts a finalized %s origin if resume ended without a successor', async status => {
    vi.useFakeTimers();
    try {
      const saved = { id: 12, sessionId: 'session', role: 'assistant', content: 'stored reply', createdAt: '' };
      const snapshot = (state: string, finalized = true) => ({ code: 200, data: {
        sessionId: 'session', messages: [saved], responseSource: 'MESSAGE',
        run: { ...run, status: state, assistantMessageId: saved.id, recoveryScope: 'PERSISTENT', finalized },
      } });
      mocks.recovery.mockResolvedValueOnce(snapshot('WAITING_INPUT'))
        .mockResolvedValueOnce(snapshot('WAITING_INPUT'))
        .mockResolvedValueOnce(snapshot(status, false))
        .mockResolvedValue(snapshot(status));
      const hook = renderHook(() => useAiChat());
      await act(async () => hook.result.current.handleSelectSession('session'));
      window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', {
        detail: { sessionId: 'session', afterRunId: run.runId },
      }));
      await act(async () => vi.advanceTimersByTimeAsync(1100));
      expect(hook.result.current.runState?.status).toBe('WAITING_INPUT');
      await act(async () => vi.advanceTimersByTimeAsync(1000));
      expect(hook.result.current.runState).toMatchObject({ runId: run.runId, status, finalized: true });
      await act(async () => vi.advanceTimersByTimeAsync(20_000));
      expect(mocks.recovery).toHaveBeenCalledTimes(4);
      expect(mocks.send).not.toHaveBeenCalled();
      act(() => hook.result.current.setInputValue('next'));
      act(() => hook.result.current.handleSend());
      expect(mocks.send).toHaveBeenCalledOnce();
    } finally { vi.useRealTimers(); }
  });

  it('does not promote a resume GET from an earlier A view after A → B → A', async () => {
    vi.useFakeTimers();
    try {
      mocks.recovery.mockImplementation(async sessionId => ({ code: 200, data: { sessionId, messages: [], run: null } }));
      const hook = renderHook(() => useAiChat());
      await act(async () => hook.result.current.handleSelectSession('session'));
      let release!: (response: unknown) => void;
      mocks.recovery.mockReturnValueOnce(new Promise(resolve => { release = resolve; }));
      window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', { detail: { sessionId: 'session', runId: 'run' } }));
      await act(async () => vi.advanceTimersByTimeAsync(201));
      await act(async () => hook.result.current.handleSelectSession('other'));
      await act(async () => hook.result.current.handleSelectSession('session'));
      await act(async () => release({ code: 200, data: { sessionId: 'session', messages: [], run } }));
      await act(async () => vi.advanceTimersByTimeAsync(5000));
      expect(mocks.recovery).toHaveBeenCalledTimes(4);
      expect(mocks.send).not.toHaveBeenCalled();
    } finally { vi.useRealTimers(); }
  });

  it.each([
    { scope: 'default', direct: undefined, deferred: [] },
    { scope: 'reference', direct: undefined, deferred: undefined },
    { scope: 'explicitEmpty', direct: [], deferred: [] },
    { scope: 'selected', direct: ['host-a'], deferred: ['host-a'] },
    { scope: 'emptyCluster', direct: [], deferred: [] },
    { scope: 'bound', direct: undefined, deferred: undefined },
    { scope: 'incident', direct: undefined, deferred: undefined },
    { scope: 'configuration', direct: undefined, deferred: undefined },
  ])('uses the admitted $scope scope on direct, queue and steer requests', async ({ scope, direct, deferred }) => {
    const sessionId = 'session';
    const opsSession = scope === 'incident' ? 'INCIDENT' : scope === 'configuration' ? 'CONFIGURATION' : undefined;
    if (scope === 'emptyCluster') {
      vi.mocked(getChatSessions).mockResolvedValueOnce({ code: 200, message: '', data: [{
        id: sessionId, title: 'Chat', provider: '', createdAt: '', updatedAt: '', messageCount: 0, workspaceClusterId: 7,
      }] });
      vi.mocked(getChatClusterTargets).mockResolvedValueOnce({ code: 200, message: '', data: [
        { id: 7, name: 'Empty', membershipRevision: 1, agentIds: [] },
      ] });
    }
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId, messages: [], run: null, opsSession } });
    const receipt = { code: 200, data: { id: 1, sessionId } };
    mocks.steer.mockResolvedValue(receipt);
    mocks.enqueue.mockResolvedValue(receipt);
    const hook = renderHook(() => useAiChat({ resourceSession: {
      sessionId, status: scope === 'bound' ? 'bound' : 'legacy', conversationAvailable: true,
    } }));
    await act(async () => hook.result.current.handleSelectSession(sessionId));
    const text = scope === 'default' ? 'inspect' : '@record:ops_plan:9007199254740993 inspect';
    act(() => {
      const chat = hook.result.current;
      chat.setExecutionMode('PLAN');
      chat.setEnableTools(false);
      chat.setReasoningEffort('high');
      if (scope === 'selected') {
        chat.setSelectedTargetIds(['host-a']);
        chat.setAgentKey('security');
      }
      if (scope === 'explicitEmpty') chat.setSelectedTargetIds([]);
      if (opsSession || scope === 'bound') chat.setSelectedTargetIds(['retired']);
    });
    for (const mode of ['queue', 'steer'] as const) {
      act(() => hook.result.current.setInputValue(text));
      await act(async () => { await followUp(hook.result.current, mode, text, 'origin'); });
    }
    act(() => hook.result.current.setInputValue(text));
    act(() => hook.result.current.handleSend());
    const sent = streamAt().request;
    const queued = mocks.enqueue.mock.calls[0][0];
    const steered = mocks.steer.mock.calls[0][1];
    for (const request of [sent, queued, steered]) {
      expect(request).toMatchObject({ sessionId, message: text, executionMode: 'PLAN', enableTools: true,
        viewerZone: viewerZone(), reasoningEffort: 'high' });
      const targets = request === sent ? direct : deferred;
      if (targets === undefined) expect(request).not.toHaveProperty('targetAgentIds');
      else expect(request.targetAgentIds).toEqual(targets);
      expect(request.agentKey).toBe(scope === 'selected' ? 'security' : request === sent ? undefined : 'operations');
      expect(request).not.toHaveProperty('workspaceClusterId');
    }
    expect(queued).not.toHaveProperty('expectedRunId');
    expect(steered.expectedRunId).toBe('origin');
    expect(steered.deliveryKey).not.toBe(queued.deliveryKey);
  });

  it('reserves one steer/queue slot, keeps the following edit and assigns a fresh key to a deliberate identical message', async () => {
    let resolve!: (response: unknown) => void;
    const receipt = { code: 200, data: { id: 42, sessionId: 'session', delivery: 'steer' } };
    mocks.steer.mockReturnValueOnce(new Promise(done => { resolve = done; })).mockResolvedValue(receipt);
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const request = hook.result.current.buildQueueRequest('same');
    act(() => hook.result.current.setInputValue(request.message));
    act(() => {
      void hook.result.current.handleFollowUp('steer', request);
      void hook.result.current.handleFollowUp('steer', request);
      void hook.result.current.handleFollowUp('queue', request);
    });
    expect(mocks.steer).toHaveBeenCalledOnce();
    expect(mocks.enqueue).not.toHaveBeenCalled();
    act(() => hook.result.current.setInputValue('next'));
    window.dispatchEvent(new Event('pagehide'));
    await act(async () => resolve(receipt));
    expect(hook.result.current.inputValue).toBe('next');
    expect(readChatDraft('1', 'session')?.value).toBe('next');
    act(() => hook.result.current.setInputValue(request.message));
    await act(async () => { await hook.result.current.handleFollowUp('steer', request); });
    expect(mocks.steer.mock.calls[0][1].deliveryKey).not.toBe(mocks.steer.mock.calls[1][1].deliveryKey);
    expect(hook.result.current.inputValue).toBe('');
  });

  it.each(['steer', 'queue'] as const)('retries the original %s and attachment references after reload without sending on mount', async mode => {
    const transport = mode === 'steer' ? mocks.steer : mocks.enqueue;
    transport.mockRejectedValueOnce(new Error('lost receipt')).mockResolvedValue({ code: 200, data: { id: 42, sessionId: 'session' } });
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: [], run: null } });
    const first = renderHook(() => useAiChat());
    await act(async () => first.result.current.handleSelectSession('session'));
    act(() => {
      first.result.current.setInputValue('  inspect logs\n');
      first.result.current.setSelectedTargetIds(['host-a']);
      first.result.current.setAgentKey('security');
      first.result.current.handleReuseAttachments([{ id: 'file', mediaType: 'text/plain', name: 'log', sizeBytes: 5, createdAt: '', inUse: true }]);
    });
    await act(async () => { await followUp(first.result.current, mode, first.result.current.inputValue, 'origin'); });
    const original = transport.mock.calls[0].at(-1);
    expect(original).toMatchObject({ message: '  inspect logs\n', targetAgentIds: ['host-a'], agentKey: 'security',
      attachmentIds: ['reuse:file'], deliveryKey: expect.stringMatching(/^[a-f\d-]{36}$/) });
    if (mode === 'steer') expect(original.expectedRunId).toBe('origin');
    else expect(original).not.toHaveProperty('expectedRunId');
    expect(first.result.current.attachments).toHaveLength(1);
    first.unmount();
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: [], run: { ...run, runId: 'next' } } });
    const second = renderHook(() => useAiChat());
    await act(async () => second.result.current.handleSelectSession('session'));
    expect(second.result.current.runState?.runId).toBe('next');
    expect(transport).toHaveBeenCalledOnce();
    expect(second.result.current.draftDelivery?.request).toEqual(original);
    act(() => {
      second.result.current.setInputValue('different question');
      second.result.current.setSelectedTargetIds([]);
      second.result.current.setAgentKey('expert');
    });
    await act(async () => { await second.result.current.handleFollowUp(mode, second.result.current.deliveries[0].request); });
    expect(transport.mock.calls[1].at(-1)).toEqual(original);
    expect(second.result.current.inputValue).toBe('different question');
    expect(second.result.current.deliveries).toEqual([]);
  });

  it('retries a file-only steer with the original prompt, endpoint and run after the locale changes', async () => {
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: [], run: null } });
    mocks.steer.mockRejectedValueOnce(new Error('lost receipt')).mockResolvedValue({ code: 200, data: { id: 42, sessionId: 'session' } });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    act(() => hook.result.current.handleReuseAttachments([{ id: 'file', mediaType: 'text/plain', name: 'log', sizeBytes: 5, createdAt: '', inUse: true }]));
    await act(async () => { await followUp(hook.result.current, 'steer', 'prompt-a', 'origin'); });
    const first = mocks.steer.mock.calls[0][1];
    expect(first).toMatchObject({ message: 'prompt-a', attachmentIds: ['reuse:file'], expectedRunId: 'origin' });
    expect(hook.result.current.draftDelivery?.request).toEqual(first);
    expect(readChatDraft('1', 'session')).toEqual({ value: '', revision: hook.result.current.draftDelivery?.revision });
    await act(async () => { await followUp(hook.result.current, 'queue', 'prompt-b'); });
    expect(mocks.enqueue).not.toHaveBeenCalled();
    expect(mocks.steer.mock.calls[1]).toEqual(['session', first]);
    expect(hook.result.current.attachments).toEqual([]);
    expect(hook.result.current.deliveries).toEqual([]);
    expect(readChatDraft('1', 'session')).toBeNull();
  });

  it('excludes blank text without files and preserves the entire optimistic follow-up', async () => {
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: [], run: null } });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const blank = ' \t\n';
    act(() => hook.result.current.setInputValue(blank));
    await act(async () => {
      hook.result.current.handleSend();
      await followUp(hook.result.current, 'queue', blank);
      expect(hook.result.current.addPendingOutgoing(blank)).toBeNull();
    });
    expect(mocks.send).not.toHaveBeenCalled();
    expect(mocks.enqueue).not.toHaveBeenCalled();
    expect(hook.result.current.inputValue).toBe(blank);
    const text = '  example\n\tline two\n';
    act(() => { hook.result.current.addPendingOutgoing(text, 'sending', 42, true); });
    expect(hook.result.current.pendingMessages.map(item => item.content)).toEqual([text]);
  });

  it('detaches a reselected file even with the same ID and keeps it through the earlier receipt', async () => {
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: [], run: null } });
    mocks.enqueue.mockRejectedValueOnce(new Error('lost receipt')).mockResolvedValue({ code: 200, data: { id: 42, sessionId: 'session' } });
    const file = { id: 'file', mediaType: 'text/plain', name: 'log', sizeBytes: 5, createdAt: '', inUse: true };
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    act(() => hook.result.current.handleReuseAttachments([file]));
    const request = hook.result.current.buildQueueRequest('attachment prompt');
    await act(async () => { await hook.result.current.handleFollowUp('queue', request); });
    const original = hook.result.current.deliveries[0].request;
    const staleSend = hook.result.current.handleSend;
    act(() => {
      hook.result.current.handleRemoveAttachment(hook.result.current.attachments[0].key);
      hook.result.current.handleReuseAttachments([file]);
    });
    expect(hook.result.current.draftDelivery).toBeUndefined();
    const replacement = hook.result.current.attachments[0];
    act(() => staleSend());
    expect(mocks.send).not.toHaveBeenCalled();
    await act(async () => { await hook.result.current.handleFollowUp('queue', original); });
    expect(mocks.enqueue.mock.calls[1][0]).toEqual(original);
    expect(hook.result.current.attachments).toEqual([replacement]);
    await act(async () => { await hook.result.current.handleFollowUp('queue', request); });
    expect(mocks.enqueue.mock.calls[2][0].deliveryKey).not.toBe(original.deliveryKey);
    expect(hook.result.current.attachments).toEqual([]);
  });

  it('replays an older trimmed request by revision and treats an identical re-edit as a fresh intent', async () => {
    const revision = crypto.randomUUID();
    const original = { sessionId: 'session', message: 'before', deliveryKey: crypto.randomUUID(), targetAgentIds: ['h1'] };
    const message = '  before\n';
    writeChatDraft('1', 'session', message, revision);
    deliveryStore('1', 'session').add({ revision, mode: 'queue', attachmentKeys: [], request: original });
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: [], run: null } });
    mocks.enqueue.mockRejectedValueOnce(new Error('lost receipt')).mockResolvedValue({ code: 200, data: { id: 42, sessionId: 'session' } });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    expect(hook.result.current.inputValue).toBe(message);
    expect(hook.result.current.draftDelivery?.request).toEqual(original);
    await act(async () => { await followUp(hook.result.current, 'queue', message); });
    expect(mocks.enqueue).toHaveBeenCalledExactlyOnceWith(original);
    const stale = hook.result.current;
    act(() => hook.result.current.setInputValue(message));
    expect(hook.result.current.draftDelivery).toBeUndefined();
    await act(async () => { await followUp(stale, 'queue', message); });
    await act(async () => { await followUp(hook.result.current, 'queue', 'before'); });
    expect(mocks.enqueue).toHaveBeenCalledOnce();
    await act(async () => { await followUp(hook.result.current, 'queue', message); });
    expect(mocks.enqueue.mock.calls[1][0].message).toBe(message);
    expect(mocks.enqueue.mock.calls[1][0].deliveryKey).not.toBe(original.deliveryKey);
    expect(hook.result.current.deliveries.map(item => item.request)).toEqual([original]);
  });

  it('does not invent a target for a steer or accept an unverified caller-supplied target', async () => {
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: [], run: null } });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    act(() => hook.result.current.setInputValue('stay here'));
    await act(async () => {
      await followUp(hook.result.current, 'steer', 'stay here');
      await hook.result.current.handleFollowUp('steer', { ...hook.result.current.buildQueueRequest('stay here'), expectedRunId: 'unverified' }, 'verified');
    });
    expect(mocks.steer).not.toHaveBeenCalled();
    expect(hook.result.current.inputValue).toBe('stay here');
    expect(hook.result.current.deliveries).toEqual([]);
  });

  it('retains readable history but blocks all sends until a background GET verifies the running turn', async () => {
    vi.useFakeTimers();
    try {
      const messages = [{ id: 1, role: 'user', sessionId: 'session', content: 'saved', createdAt: '' }];
      mocks.recovery.mockRejectedValueOnce(new Error('offline'))
        .mockResolvedValueOnce({ code: 200, data: { sessionId: 'session', messages, run: { ...run, sessionId: 'other' } } })
        .mockResolvedValueOnce({ code: 200, data: { sessionId: 'session', messages, run } });
      vi.mocked(getChatMessagesPage).mockResolvedValueOnce({ code: 200, data: {
        items: messages, revision: 0, hasMore: false, nextBeforeId: null,
      } } as never);
      const hook = renderHook(() => useAiChat());
      await act(async () => hook.result.current.handleSelectSession('session'));
      expect(hook.result.current.runIssue).toBe('unverified');
      expect(hook.result.current.messages).toEqual(messages);
      act(() => hook.result.current.setInputValue('keep draft'));
      await act(async () => {
        hook.result.current.handleSend();
        hook.result.current.handleRetry();
        hook.result.current.handleSuggestedPrompt('go');
        await followUp(hook.result.current, 'queue', 'keep draft');
      });
      await act(async () => vi.advanceTimersByTimeAsync(1000));
      expect(mocks.recovery).toHaveBeenCalledTimes(2);
      expect(hook.result.current.runIssue).toBe('unverified');
      expect(mocks.send).not.toHaveBeenCalled();
      expect(mocks.enqueue).not.toHaveBeenCalled();
      await act(async () => vi.advanceTimersByTimeAsync(2000));
      expect(hook.result.current.runIssue).toBeUndefined();
      expect(hook.result.current.inputValue).toBe('keep draft');
      expect(hook.result.current.isStreaming).toBe(true);
      expect(mocks.send).toHaveBeenCalledOnce();
      expect(streamAt().request).toBeNull();
      expect(streamAt().recovered).toEqual(run);
    } finally { vi.useRealTimers(); }
  });

  it('drops a temporary run retry and its late denial across A → B → A', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    act(() => streamAt().reject(Object.assign(new Error('Unavailable'), { status: 404, unavailable: true })));
    expect(hook.result.current.runIssue).toBe('temporary');
    const retry = hook.result.current.retryRun;
    let finish!: (response: unknown) => void;
    mocks.recovery.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }))
      .mockResolvedValueOnce({ code: 200, data: { sessionId: 'b', messages: [], run: null } });
    act(() => { retry(); retry(); });
    expect(mocks.recovery).toHaveBeenCalledTimes(2);
    await act(async () => hook.result.current.handleSelectSession('b'));
    await act(async () => hook.result.current.handleSelectSession('session'));
    await act(async () => { retry(); finish({ code: 403 }); });
    expect(mocks.recovery).toHaveBeenCalledTimes(4);
    expect(hook.result.current.runIssue).toBeUndefined();
    expect(hook.result.current.isStreaming).toBe(true);
  });

  it('withdraws the transcript on a denied run read without a fallback, resume or retry', async () => {
    vi.useFakeTimers();
    try {
      mocks.recovery.mockResolvedValueOnce({ code: 200, data: { sessionId: 'session', run,
        messages: [{ id: 1, role: 'user', sessionId: 'session', content: 'private', createdAt: '' }] } });
      const hook = renderHook(() => useAiChat());
      await act(async () => hook.result.current.handleSelectSession('session'));
      expect(hook.result.current.messages).toHaveLength(1);
      act(() => streamAt().reject(Object.assign(new Error('Unavailable'), { status: 403, unavailable: true })));
      expect(hook.result.current.messages).toEqual([]);
      expect(hook.result.current.runIssue).toBe('denied');
      act(() => {
        hook.result.current.retryRun();
        window.dispatchEvent(new Event('online'));
        window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', { detail: { sessionId: 'session', runId: 'run' } }));
      });
      await act(async () => vi.advanceTimersByTimeAsync(20_000));
      expect(mocks.recovery).toHaveBeenCalledOnce();
      expect(mocks.send).toHaveBeenCalledOnce();
    } finally { vi.useRealTimers(); }
  });

  it('keeps a newer persisted revision and drops callbacks from an earlier view or login', async () => {
    mocks.recovery.mockImplementation(async sessionId => ({ code: 200, data: { sessionId, messages: [], run: null } }));
    const receipt = { code: 200, data: { id: 42, sessionId: 'session' } };
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    for (const action of ['tab', 'switch', 'epoch']) {
      let resolve!: (response: unknown) => void;
      mocks.enqueue.mockReturnValueOnce(new Promise(done => { resolve = done; }));
      act(() => hook.result.current.setInputValue('original'));
      act(() => { void followUp(hook.result.current, 'queue', 'original'); });
      if (action === 'switch') {
        await act(async () => hook.result.current.handleSelectSession('b'));
        expect(hook.result.current.inputValue).toBe('');
        act(() => hook.result.current.setInputValue('other draft'));
        await act(async () => hook.result.current.handleSelectSession('session'));
        expect(hook.result.current.inputValue).toBe('original');
        act(() => hook.result.current.setInputValue('replacement'));
      } else if (action === 'epoch') {
        act(() => { mocks.epoch++; mocks.listeners.forEach(listener => listener()); });
      }
      localStorage.setItem('easyshell.chat.draft', 'other tab');
      localStorage.setItem('easyshell.chat.draft-revision', 'another');
      await act(async () => resolve(receipt));
      expect(localStorage.getItem('easyshell.chat.draft-revision')).toBe('another');
      if (action === 'switch') {
        expect(hook.result.current.inputValue).toBe('replacement');
        expect(hook.result.current.deliveries).toEqual([]);
        expect(readChatDraft('1', 'b')?.value).toBe('other draft');
      }
      if (action === 'epoch') expect(hook.result.current.deliveries).toEqual([]);
    }
  });

  it.each([
    [{ reviewOnly: true }, false],
    [{ securityInvestigation: true }, false],
    [{ opsSession: 'INCIDENT' }, false],
    [{ opsSession: 'CONFIGURATION' }, false],
    [{ parentSessionId: 'parent' }, false],
    [{ reviewOnly: false }, true],
  ] as const)('restores source availability from the session catalog: %o', async (flags, allowed) => {
    const sessionId = 'chat_1234567890abcdef';
    vi.mocked(getChatSessions).mockResolvedValueOnce({ code: 200, message: '', data: [{
      id: sessionId, title: 'Chat', provider: '', createdAt: '', updatedAt: '', messageCount: 0, ...flags,
    }] });
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId, messages: [], run: null } });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession(sessionId));
    expect(hook.result.current.connectorAllowed).toBe(allowed);
    const selection = `${'a'.repeat(32)}:1`;
    act(() => hook.result.current.setConnectorId(selection, ['502']));
    expect(hook.result.current.connectorId).toBe(allowed ? selection : undefined);
  });

  it.each(['same-id', 'A-B-A', 'login'])('withdraws the prior recovery projection during a new selection: %s', async action => {
    mocks.recovery.mockResolvedValueOnce({ code: 200, data: { sessionId: 'A', opsSession: 'CONFIGURATION',
      messages: [], run: null } });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('A'));
    expect(hook.result.current.opsSession).toBe('CONFIGURATION');
    const replies: ((response: unknown) => void)[] = [];
    mocks.recovery.mockImplementation(() => new Promise(resolve => replies.push(resolve)));
    if (action === 'login') {
      vi.mocked(getMe).mockResolvedValue({ code: 200, data: { id: 2 } } as never);
      await act(async () => { mocks.epoch++; mocks.listeners.forEach(listener => listener()); });
    }
    if (action === 'A-B-A') await act(async () => hook.result.current.handleSelectSession('B'));
    await act(async () => hook.result.current.handleSelectSession('A'));
    expect(hook.result.current.opsSession).toBeUndefined();
    await act(async () => replies.pop()!({ code: 200, data: { sessionId: 'A', messages: [],
      securityInvestigation: true, run: null } }));
    if (action === 'A-B-A') await act(async () => replies.pop()!({ code: 200, data: {
      sessionId: 'B', opsSession: 'INCIDENT', messages: [], run: null } }));
    expect(hook.result.current.currentSessionId).toBe('A');
    expect(hook.result.current.opsSession).toBeUndefined();
    expect(hook.result.current.securityInvestigation).toBe(true);
    expect(mocks.send).not.toHaveBeenCalled();
  });

  it('adopts a verified Ops fork without copying investigation history or execution targets', async () => {
    const sessionId = 'opaque-origin';
    const alternate = 'opaque-destination';
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId, opsSession: 'INCIDENT', run: null, messages: [
      { id: 7, sessionId, role: 'assistant', content: 'Original investigation', createdAt: '' },
    ] } });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession(sessionId));
    expect(hook.result.current.connectorAllowed).toBe(false);
    act(() => {
      hook.result.current.setSelectedTargetIds(['host-a']);
      hook.result.current.setInputValue('What happened?');
    });
    act(() => hook.result.current.handleSend());
    const { onEvent: event, onRun: admit } = streamAt();
    act(() => event({ type: 'SESSION', sessionId: alternate }));
    expect(hook.result.current.currentSessionId).toBe(sessionId);
    await act(async () => admit({ ...run, sessionId: alternate,
      reviewFork: { fromSessionId: sessionId, sessionId: alternate, runId: run.runId } }));
    expect(hook.result.current.currentSessionId).toBe(alternate);
    expect(hook.result.current.reviewOnly).toBe(true);
    expect(hook.result.current.connectorAllowed).toBe(false);
    expect(hook.result.current.messages.map(row => row.content)).toEqual(['What happened?']);
    expect(hook.result.current.messages[0].sessionId).toBe(alternate);
    expect(hook.result.current.selectedTargetIds).toEqual([]);
    expect(mocks.stop).not.toHaveBeenCalled();
  });

  it('does not adopt a late review after selecting A → B → A or copy the result into A', async () => {
    const fromSessionId = 'A';
    mocks.recovery.mockImplementation(async (sessionId: string) => ({ code: 200, data: {
      sessionId, run: null, opsSession: sessionId === 'A' ? 'INCIDENT' : null,
      messages: [{ id: 7, sessionId, role: 'assistant', content: `Original ${sessionId}`, createdAt: '' }],
    } }));
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession(fromSessionId));
    act(() => hook.result.current.setInputValue('Question'));
    act(() => hook.result.current.handleSend());
    const { onEvent: event, complete: done, onRun: admit } = streamAt();
    await act(async () => hook.result.current.handleSelectSession('B'));
    await act(async () => hook.result.current.handleSelectSession(fromSessionId));
    act(() => hook.result.current.setInputValue('Later edit'));
    await act(async () => {
      admit({ ...run, reviewFork: { fromSessionId, sessionId: run.sessionId, runId: run.runId } });
      event({ type: 'CONTENT', content: 'Separate reply' });
      done();
    });
    expect(hook.result.current.currentSessionId).toBe('A');
    expect(hook.result.current.inputValue).toBe('Later edit');
    expect(hook.result.current.messages.map(row => row.content)).toEqual(['Original A']);
    expect(mocks.stop).not.toHaveBeenCalled();
  });

  it('transports an explicitly selected connector and the viewer zone for one admitted composer turn', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => {
      hook.result.current.setConnectorId('manual:9007199254740993', ['502', 'nginx']);
      hook.result.current.setInputValue('Search the manual');
    });
    act(() => hook.result.current.handleSend());
    expect(streamAt().request).toMatchObject({ connectorId: 'manual:9007199254740993', connectorQueryIds: ['502', 'nginx'], viewerZone: viewerZone() });
    act(() => {
      streamAt().onEvent({ type: 'SESSION', sessionId: run.sessionId });
      streamAt().onRun(run);
    });
    expect(hook.result.current.connectorId).toBeUndefined();
    act(() => streamAt().onRun({ ...run, status: 'COMPLETED', finalized: true }));
    await act(async () => streamAt().complete());
    act(() => hook.result.current.setInputValue('Another question'));
    act(() => hook.result.current.handleSend());
    expect(streamAt(1).request).not.toHaveProperty('connectorId');
    expect(streamAt(1).request).not.toHaveProperty('connectorQueryIds');
  });

  it('never backfills a missing, invalid or stale query from the prompt or another connector version', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => {
      hook.result.current.setInputValue('nginx 502');
      hook.result.current.setConnectorId('manual:1', ['nginx']);
    });
    const stale = hook.result.current.handleSend;
    for (const ids of [undefined, [], [''], ['502', '502'], ['two words'], Array.from('123456789'), ['x'.repeat(247), '502']]) {
      act(() => hook.result.current.setConnectorId('manual:2', ids));
      act(() => hook.result.current.handleSend());
    }
    const ids = ['502'];
    act(() => hook.result.current.setConnectorId('manual:1', ids));
    ids.push('nginx');
    act(() => stale());
    expect(mocks.send).not.toHaveBeenCalled();
    act(() => hook.result.current.handleSend());
    expect(streamAt().request).toMatchObject({ connectorId: 'manual:1', connectorQueryIds: ['502'] });
  });

  it.each(['steer', 'queue'] as const)('rejects even orphan query IDs in a %s or its persisted retry', async mode => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const request = { message: 'follow-up', connectorQueryIds: ['502'] };
    act(() => hook.result.current.setInputValue(request.message));
    await act(async () => { await hook.result.current.handleFollowUp(mode, request); });
    expect(mocks.steer).not.toHaveBeenCalled();
    expect(mocks.enqueue).not.toHaveBeenCalled();
    const store = deliveryStore('1', 'session');
    store.add({ mode, attachmentKeys: [], revision: crypto.randomUUID(),
      request: { ...request, sessionId: 'session', deliveryKey: crypto.randomUUID() } });
    expect(store.read()).toEqual([]);
    store.clear();
  });

  it('rejects stale connector sends after edits and preserves exact composer text on rejection', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    const message = '  query\n\tsecond line\n';
    act(() => {
      hook.result.current.setConnectorId('manual:1', ['dns']);
      hook.result.current.setInputValue(message);
    });
    const staleSend = hook.result.current.handleSend;
    act(() => {
      hook.result.current.setInputValue(message.trim());
      staleSend();
    });
    expect(mocks.send).not.toHaveBeenCalled();
    act(() => hook.result.current.setInputValue(message));
    act(() => staleSend());
    expect(mocks.send).not.toHaveBeenCalled();
    act(() => hook.result.current.handleSend());
    expect(streamAt().request).toMatchObject({ message, connectorId: 'manual:1', provider: 'default' });
    expect(hook.result.current.messages[0].content).toBe(message);
    expect(readChatDraft('1', null)).toEqual({ value: message, revision: streamAt().revision });
    act(() => streamAt().reject(new ChatSubmissionError('rejected')));
    expect(hook.result.current.inputValue).toBe(message);
    expect(hook.result.current.connectorId).toBe('manual:1');
    expect(hook.result.current.connectorQueryIds).toEqual(['dns']);
  });

  it('keeps a rejected source with its own draft, never a newer draft or a stale send', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => {
      hook.result.current.setInputValue('Look up the manual');
      hook.result.current.setConnectorId('manual:1', ['dns']);
    });
    const sendOld = hook.result.current.handleSend;
    act(() => hook.result.current.setConnectorId('manual:2', ['502']));
    act(() => sendOld());
    expect(mocks.send).not.toHaveBeenCalled();
    act(() => hook.result.current.handleSend());
    expect(streamAt().request).toMatchObject({ connectorId: 'manual:2', connectorQueryIds: ['502'] });
    act(() => streamAt().reject(new ChatSubmissionError('rejected')));
    expect(hook.result.current.inputValue).toBe('Look up the manual');
    expect(hook.result.current.connectorId).toBe('manual:2');
    act(() => hook.result.current.handleSend());
    act(() => hook.result.current.setInputValue('new draft'));
    act(() => streamAt(1).reject(new ChatSubmissionError('rejected')));
    expect(hook.result.current.inputValue).toBe('new draft');
    expect(hook.result.current.connectorId).toBeUndefined();
  });

  it('does not infer source consent from a matching suggestion or an explicit resource marker', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => {
      hook.result.current.setConnectorId('manual:2', ['dns']);
      hook.result.current.setInputValue('@knowledge:kb_team Search');
    });
    act(() => hook.result.current.handleSend());
    expect(mocks.send).not.toHaveBeenCalled();
    act(() => hook.result.current.setInputValue('Search'));
    act(() => hook.result.current.handleSuggestedPrompt('Search'));
    expect(streamAt().request).not.toHaveProperty('connectorId');
    expect(streamAt().request).not.toHaveProperty('connectorQueryIds');
    expect(hook.result.current.inputValue).toBe('Search');
    expect(hook.result.current.connectorId).toBe('manual:2');
  });

  it('does not carry a connector across chats or send it with tools off', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => hook.result.current.setConnectorId('manual:1', ['dns']));
    act(() => hook.result.current.handleNewChat());
    expect(hook.result.current.connectorId).toBeUndefined();
    expect(hook.result.current.connectorQueryIds).toBeUndefined();
    act(() => {
      hook.result.current.setConnectorId('manual:1', ['502']);
      hook.result.current.setEnableTools(false);
      hook.result.current.setInputValue('Hello');
    });
    act(() => hook.result.current.handleSend());
    expect(streamAt().request).not.toHaveProperty('connectorId');
    expect(streamAt().request).toMatchObject({ enableTools: false, viewerZone: viewerZone() });
  });

  it('does not give a history retry the current composer query, even for identical text', async () => {
    const sessionId = 'chat_1234567890abcdef';
    const message = 'nginx 502';
    vi.mocked(getChatSessions).mockResolvedValueOnce({ code: 200, message: '', data: [{
      id: sessionId, title: 'Chat', provider: '', createdAt: '', updatedAt: '', messageCount: 1,
    }] });
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId, run: null,
      messages: [{ id: 1, role: 'user', sessionId, content: message, createdAt: '' }] } });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession(sessionId));
    act(() => {
      hook.result.current.setInputValue(message);
      hook.result.current.setConnectorId('manual:1', ['dns']);
    });
    expect(hook.result.current.connectorQueryIds).toEqual(['dns']);
    act(() => hook.result.current.handleRetry());
    expect(mocks.send).toHaveBeenCalledOnce();
    expect(streamAt().request).toMatchObject({ sessionId, message });
    expect(streamAt().request).not.toHaveProperty('connectorId');
    expect(streamAt().request).not.toHaveProperty('connectorQueryIds');
  });

  it('sends a reference as text with the selected PLAN host, never with other resources or disabled tools', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    const text = '@record:ops_plan:9007199254740993 review';
    act(() => {
      hook.result.current.setSelectedTargetIds(['host-a']);
      hook.result.current.setInputValue(text);
      hook.result.current.setConnectorId('manual:4', ['dns']);
    });
    act(() => hook.result.current.handleSend());
    act(() => {
      hook.result.current.setConnectorId(undefined);
      hook.result.current.setInputValue(`@knowledge:kb_team ${text}`);
    });
    act(() => hook.result.current.handleSend());
    act(() => {
      hook.result.current.setInputValue(text);
      hook.result.current.setEnableTools(false);
    });
    act(() => hook.result.current.handleSend());
    expect(mocks.send).not.toHaveBeenCalled();
    act(() => hook.result.current.setExecutionMode('PLAN'));
    act(() => hook.result.current.handleSend());
    expect(mocks.send).toHaveBeenCalledOnce();
    expect(streamAt().request).toMatchObject({
      message: text, executionMode: 'PLAN', enableTools: true, targetAgentIds: ['host-a'],
    });
    expect(streamAt().request).not.toHaveProperty('connectorId');
    act(() => streamAt().reject(new ChatSubmissionError('rejected')));
    expect(hook.result.current.inputValue).toBe(text);
  });

  it('keeps confirmed models scoped to live, replayed and restored replies without changing the selection', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    act(() => hook.result.current.setModel('next-choice'));
    const { onEvent: event, onSnapshot: snapshot } = streamAt();
    const reply = hook.result.current.liveReply;
    const used: AgentEvent = { type: 'MODEL_USED', sessionId: run.sessionId, actualModel: 'worker-model' };
    act(() => event(used));
    expect(reply.getSnapshot().actualModel).toBe('worker-model');
    act(() => event({ ...used, sessionId: 'foreign', actualModel: 'wrong' }));
    expect(reply.getSnapshot().actualModel).toBe('worker-model');
    act(() => snapshot(run));
    expect(reply.getSnapshot().actualModel).toBeUndefined();
    act(() => snapshot({ ...run, latestSequence: 1, events: sequenced([used]) }));
    expect(reply.getSnapshot().actualModel).toBe('worker-model');
    act(() => snapshot({ ...run, oldestSequence: 2, latestSequence: 2, presentationEvents: [used] }));
    expect(reply.getSnapshot().actualModel).toBe('worker-model');
    expect(hook.result.current.model).toBe('next-choice');
  });

  it('keeps the confirmed run model on sealed assistants through steers and both replay formats', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const { onEvent: event, onSnapshot: snapshot } = streamAt();
    const used: AgentEvent = { type: 'MODEL_USED', sessionId: run.sessionId, actualModel: 'worker-model' };
    const seal = (id: number): AgentEvent => ({
      type: 'STEER_ADMITTED', messageId: id, content: 'partial',
      admittedSteers: [{ messageId: id + 1, content: 'follow-up' }],
    });
    act(() => {
      event({ ...used, sessionId: 'foreign' });
      event(seal(10));
    });
    expect(hook.result.current.messages.find(message => message.id === 10)?.actualModel).toBeUndefined();
    act(() => snapshot({ ...run, latestSequence: 2, events: sequenced([used, seal(10)]) }));
    act(() => event(seal(12)));
    act(() => snapshot({ ...run, oldestSequence: 4, latestSequence: 5, presentationEvents: [used, seal(14)] }));
    expect(hook.result.current.messages.filter(message => message.id >= 10)
      .map(({ id, actualModel }) => [id, actualModel])).toEqual([
      [10, 'worker-model'], [11, undefined], [12, 'worker-model'], [13, undefined], [14, 'worker-model'], [15, undefined],
    ]);
    expect(hook.result.current.liveReply.getSnapshot().actualModel).toBe('worker-model');
  });

  it('loads the model of each saved answer across operations session switches and re-entry', async () => {
    const config = 'ops_config_test';
    const incident = 'ops_incident_test';
    mocks.recovery.mockImplementation(async (sessionId: string) => ({ code: 200, data: {
      sessionId, opsSession: sessionId === config ? 'CONFIGURATION' : 'INCIDENT', run: null,
      messages: [{ id: 2, sessionId, role: 'assistant', content: 'Answer', createdAt: '',
        actualModel: sessionId === config ? 'setup-model' : 'incident-model' }],
    } }));
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.setModel('next-choice'));
    for (const session of [config, incident, config]) {
      await act(async () => hook.result.current.handleSelectSession(session));
      expect(hook.result.current.messages.map(item => item.actualModel))
        .toEqual([session === config ? 'setup-model' : 'incident-model']);
      expect(hook.result.current.model).toBe('next-choice');
    }
    expect(mocks.send).not.toHaveBeenCalled();
  });

  it('recovers provider reasoning as progress and clears it before the next answer', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const { onEvent, onSnapshot } = streamAt();
    act(() => onSnapshot({ ...run, oldestSequence: 2, latestSequence: 2,
      presentationEvents: [{ type: 'MODEL_REASONING', reasoningActive: true }] }));
    const reply = hook.result.current.liveReply;
    expect(reply.getSnapshot()).toMatchObject({ reasoningActive: true, content: '' });
    act(() => {
      onEvent({ type: 'MODEL_REASONING', reasoningActive: false });
      onEvent({ type: 'CONTENT', content: 'Investigation result' });
    });
    expect(reply.getSnapshot()).toMatchObject({ reasoningActive: false, content: 'Investigation result' });
    expect(mocks.error).not.toHaveBeenCalled();
  });

  it.each([false, true])('keeps masked review history on completion (snapshot replacement: %s)', async replace => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const { onEvent: event, onSnapshot: snapshot, complete } = streamAt();
    const start: AgentEvent = { type: 'REVIEW_START', content: 'token=private' };
    const end: AgentEvent = { type: 'REVIEW_COMPLETE', content: 'PASS / 失败 / PARTIAL password=private' };
    act(() => snapshot({ ...run, latestSequence: 1, events: sequenced([start]) }));
    act(() => event(end));
    if (replace) act(() => snapshot({ ...run, oldestSequence: 3, latestSequence: 3, presentationEvents: [{ type: 'REVIEW_COMPLETE' }] }));
    expect(hook.result.current.liveReply.getSnapshot()).toMatchObject({ content: '', segments: [] });
    act(() => event({ type: 'CONTENT', content: 'answer' }));
    await act(async () => complete());
    const assistant = hook.result.current.messages.at(-1)!;
    expect(hook.result.current.processDataMap[assistant.id].thinkingLog).toEqual(replace ? ['[[review_complete]]'] : [
      '[[review_start]] token=***', '[[review_complete]] PASS / 失败 / PARTIAL password=***',
    ]);
    expect(streamAt().request).toBeNull();
  });

  it('replaces snapshot display rather than appending and recovery completion never writes process data', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    expect(streamAt().request).toBeNull();
    act(() => {
      streamAt().onSnapshot({ ...run, content: 'A', presentationEvents: [{ type: 'THINKING', content: 'first' }] });
      streamAt().onEvent({ type: 'CONTENT', content: 'B' });
      streamAt().onSnapshot({ ...run, content: 'ABC', presentationEvents: [{ type: 'THINKING', content: 'rebuilt' }] });
    });
    expect(hook.result.current.liveReply.getSnapshot().content).toBe('ABC');
    await act(async () => streamAt().complete());
    expect(hook.result.current.messages.at(-1)?.content).toBe('ABC');
    expect(Object.values(hook.result.current.processDataMap)[0].thinkingLog).toEqual(['rebuilt']);
    expect(mocks.send).toHaveBeenCalledOnce();
  });

  it.each(['http', 'envelope'])('withdraws on terminal history denial via %s without a legacy read', async kind => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const { onEvent: event, complete } = streamAt();
    act(() => event({ type: 'CONTENT', content: 'private' }));
    vi.mocked(getChatMessages).mockClear();
    if (kind === 'http') mocks.recovery.mockRejectedValueOnce({ response: { status: 403 }, code: 404 });
    else mocks.recovery.mockResolvedValueOnce({ code: 401 });
    await act(async () => complete());
    expect(getChatMessages).not.toHaveBeenCalled();
    expect(hook.result.current.runIssue).toBe('denied');
    expect(hook.result.current.messages).toEqual([]);
    expect(hook.result.current.terminalReply).toBeUndefined();
  });

  it('lets the user send a follow-up after the recovered run finishes', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    expect(hook.result.current.loadingMessages).toBe(false);
    expect(streamAt().request).toBeNull();

    act(() => streamAt().onRun({ ...run, status: 'COMPLETED', finalized: true }));
    await act(async () => streamAt().complete());
    act(() => hook.result.current.setInputValue('Next question'));
    act(() => hook.result.current.handleSend());

    expect(mocks.send).toHaveBeenCalledTimes(2);
    expect(streamAt(1).request).toMatchObject({ sessionId: 'session', message: 'Next question' });
    expect(hook.result.current.inputValue).toBe('');
  });

  it('replaces the live body and segments together and appends the next delta to the new prefix', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const { onEvent, onSnapshot } = streamAt();
    act(() => {
      onEvent({ type: 'CONTENT', content: 'old text' });
      onEvent({ type: 'TOOL_CALL', toolName: 'delegateTask' });
      onEvent({ type: 'STEP_CHECKPOINT', stepIndex: 1 });
    });
    expect(hook.result.current.streamingHasDelegate).toBe(true);
    const reply = hook.result.current.liveReply;
    const published = vi.fn(() => reply.getSnapshot());
    const unsubscribe = reply.subscribe(published);
    const dispatch = vi.spyOn(window, 'dispatchEvent');
    try {
      const steer = { type: 'STEER_APPLIED', messageId: 42, content: 'applied steer' };
      act(() => onSnapshot({ ...run, content: 'authoritative text', presentationEvents: [
        { type: 'TOOL_CALL', toolName: 'listHosts', callId: 'hosts' },
        { type: 'STEP_CHECKPOINT', stepIndex: 2 },
        steer, steer,
      ] }));
      expect(hook.result.current.messages.filter(message => message.id === 42)).toHaveLength(1);
      expect(dispatch.mock.calls.some(([event]) => event.type === CHAT_QUEUE_REFRESH_EVENT)).toBe(false);
    } finally {
      dispatch.mockRestore();
    }
    expect(published).toHaveBeenCalledOnce();
    const snapshot = reply.getSnapshot();
    expect(snapshot).toEqual({ content: 'authoritative text', segments: [
      { kind: 'text', text: 'authoritative text' },
      { kind: 'tool', call: { toolName: 'listHosts', toolCallId: 'hosts', toolArgs: '' } },
    ] });
    expect(hook.result.current.streamingHasDelegate).toBe(false);
    act(() => onEvent({ type: 'CONTENT', content: ' tail' }));
    expect(published).toHaveBeenCalledTimes(2);
    expect(reply.getSnapshot()).toEqual({
      content: 'authoritative text tail', segments: [...snapshot.segments, { kind: 'text', text: ' tail' }],
    });
    unsubscribe();
  });

  it('replays a verified full ring in sequence, publishing text and tool segments together once', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const { onEvent, onSnapshot } = streamAt();
    const plan = { summary: 'complete', steps: [] };
    const events = sequenced([
      { type: 'SESSION', sessionId: 'session' },
      { type: 'CONTENT', content: 'before ' },
      { type: 'TOOL_CALL', callId: 'call', toolName: 'listHosts' },
      { type: 'TOOL_RESULT', callId: 'call', toolName: 'listHosts', toolResult: 'result' },
      { type: 'PLAN_SUMMARY', content: 'after', plan },
    ]);
    act(() => onEvent({ type: 'CONTENT', content: 'replace this' }));
    const reply = hook.result.current.liveReply;
    const publication = vi.fn(() => reply.getSnapshot());
    const unsubscribe = reply.subscribe(publication);
    act(() => onSnapshot({ ...run, latestSequence: events.length, events, content: 'before after',
      presentationEvents: [{ type: 'TOOL_CALL', toolName: 'compact-only' }],
    }));
    expect(publication).toHaveBeenCalledOnce();
    expect(publication.mock.results[0].value).toEqual({ content: 'before after', segments: [
      { kind: 'text', text: 'before ' },
      { kind: 'tool', call: { toolCallId: 'call', toolName: 'listHosts', toolArgs: '', toolResult: 'result' } },
      { kind: 'text', text: 'after' },
    ] });
    expect(hook.result.current.streamingPlan).toEqual(plan);
    act(() => onEvent({ type: 'CONTENT', content: ' tail' }));
    expect(publication).toHaveBeenCalledTimes(2);
    expect(reply.getSnapshot().content).toBe('before after tail');
    expect(reply.getSnapshot().segments.at(-1)).toEqual({ kind: 'text', text: 'after tail' });
    unsubscribe();
  });

  it.each(['text mismatch', 'internal discontinuity', 'evicted prefix', 'truncated content'] as const)(
    'uses the compact projection when the raw ring has %s', async (reason) => {
      const hook = renderHook(() => useAiChat());
      await act(async () => hook.result.current.handleSelectSession('session'));
      const { onEvent, onSnapshot } = streamAt();
      const events = sequenced([
        { type: 'CONTENT', content: reason === 'text mismatch' ? 'different text' : 'authoritative ' },
        { type: 'TOOL_CALL', toolName: 'ring-only' },
        { type: 'PLAN_SUMMARY', content: reason === 'text mismatch' ? '' : 'text' },
      ]);
      if (reason === 'internal discontinuity') events[1].sequence = 3;
      if (reason === 'evicted prefix') events.shift();
      const plan = { summary: 'retained metadata', steps: [] };
      act(() => onEvent(operation('absent-from-reset')));
      expect(hook.result.current.pendingPlatformOperations).toHaveLength(1);
      const reply = hook.result.current.liveReply;
      const publication = vi.fn();
      const unsubscribe = reply.subscribe(publication);
      act(() => onSnapshot({
        ...run, oldestSequence: reason === 'evicted prefix' ? 2 : 1, latestSequence: 3,
        content: 'authoritative text', contentTruncated: reason === 'truncated content', events,
        presentationEvents: [
          { type: 'CONTENT', content: 'must not append' },
          { type: 'TOOL_CALL', toolName: 'compact-only' },
          { type: 'PLAN_SUMMARY', content: 'must not append either', plan },
          operation('present-in-reset'),
        ],
      }));
      expect(publication).toHaveBeenCalledOnce();
      expect(reply.getSnapshot()).toEqual({ content: 'authoritative text', segments: [
        { kind: 'text', text: 'authoritative text' },
        { kind: 'tool', call: { toolName: 'compact-only', toolArgs: '' } },
        { kind: 'platformOperation', operationId: 'present-in-reset' },
      ] });
      expect(hook.result.current.streamingPlan).toEqual(plan);
      expect(hook.result.current.pendingPlatformOperations.map(item => item.operationId)).toEqual(['present-in-reset']);
      unsubscribe();
    },
  );

  it('rebinds tool outcomes to the current full or compact snapshot only', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const { onSnapshot } = streamAt();
    const call = { callId: 'i1', toolName: 'notebook' };
    const toolOutcome = { invocationId: 'i1', toolName: 'notebook', status: 'UNKNOWN' as const, code: 'WRITE_UNCERTAIN' };
    const events: AgentEvent[] = [{ ...call, type: 'TOOL_CALL' }, { ...call, type: 'TOOL_RESULT', toolOutcome }];
    act(() => onSnapshot({ ...run, latestSequence: 2, events: sequenced(events) }));
    expect(hook.result.current.streamingToolCalls[0].toolOutcome).toEqual(toolOutcome);
    const compact = { ...run, oldestSequence: 4, latestSequence: 5, events: [] };
    act(() => onSnapshot({ ...compact, presentationEvents: events.slice(0, 1) }));
    expect(hook.result.current.streamingToolCalls[0].toolOutcome).toBeUndefined();
    act(() => onSnapshot({ ...compact, presentationEvents: events }));
    expect(hook.result.current.liveReply.getSnapshot().segments).toMatchObject([{ kind: 'tool', call: { toolOutcome } }]);
  });

  it('restores a facts-only reply from full and compact snapshots without duplicating the live event', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const { onEvent, onSnapshot } = streamAt();
    const facts = { sections: [{ header: [{ code: 'disabled', fields: [] }], rows: [] }] };
    const event = { type: 'FACTS' as const, facts };
    const expected = { content: '', segments: [{ kind: 'facts', facts }] };
    act(() => onEvent(event));
    expect(hook.result.current.liveReply.getSnapshot()).toEqual(expected);
    act(() => onSnapshot({ ...run, oldestSequence: 1, latestSequence: 1, content: '', events: sequenced([event]) }));
    expect(hook.result.current.liveReply.getSnapshot()).toEqual(expected);
    act(() => onSnapshot({ ...run, oldestSequence: 3, latestSequence: 3, content: '', events: [],
      presentationEvents: [{ ...event, replyTextOffset: 0 }] }));
    expect(hook.result.current.liveReply.getSnapshot()).toEqual(expected);
  });

  it('restores text, tools and platform confirmations in event order after ring eviction', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const { onSnapshot } = streamAt();
    act(() => onSnapshot({ ...run, oldestSequence: 6, latestSequence: 7, events: [], content: 'first middle last',
      presentationEvents: [
        { type: 'TOOL_CALL', toolName: 'listHosts', replyTextOffset: 6 },
        { ...operation('middle-op'), replyTextOffset: 13 },
      ],
    }));
    expect(hook.result.current.liveReply.getSnapshot().segments).toMatchObject([
      { kind: 'text', text: 'first ' }, { kind: 'tool' }, { kind: 'text', text: 'middle ' },
      { kind: 'platformOperation', operationId: 'middle-op' }, { kind: 'text', text: 'last' },
    ]);
  });

  it('keeps notification consent bound to a single unchanged preview across live, full and compact replay', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const { onEvent, onSnapshot } = streamAt();
    const data = { operationId: 'notice', action: 'SEND_NOTIFICATION', target: 'discord', risk: 'EXTERNAL_DELIVERY',
      expiresAt: new Date(Date.now() + 60_000).toISOString(), notificationMessage: '[INFO] exact\n  text' };
    const event: AgentEvent = { type: 'PLATFORM_OPERATION_CONFIRMATION', platformOperationData: data };
    act(() => onEvent(event));
    expect(hook.result.current.pendingPlatformOperations).toEqual([data]);
    const full = { ...run, latestSequence: 1, events: sequenced([event]) };
    act(() => onSnapshot(full));
    expect(hook.result.current.pendingPlatformOperations).toEqual([data]);
    const compact = { ...run, oldestSequence: 2, latestSequence: 2, presentationEvents: [event] };
    act(() => onSnapshot(compact));
    expect(hook.result.current.pendingPlatformOperations).toEqual([data]);
    expect(mocks.decideOperation).not.toHaveBeenCalled();
    await act(async () => hook.result.current.handlePlatformOperation('notice', 'confirm'));
    act(() => onSnapshot(full));
    act(() => onEvent(event));
    expect(hook.result.current.pendingPlatformOperations).toEqual([]);
    await act(async () => hook.result.current.handlePlatformOperation('notice', 'confirm'));
    expect(mocks.decideOperation).toHaveBeenCalledExactlyOnceWith('session', 'notice', 'confirm');
  });

  it('blocks stale, malformed and conflicting notification data at the decision boundary while preserving rejection', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const { onEvent, onSnapshot } = streamAt();
    const data = { action: 'SEND_NOTIFICATION', target: 'feishu', risk: 'EXTERNAL_DELIVERY',
      expiresAt: new Date(Date.now() + 60_000).toISOString(), notificationMessage: '[INFO] exact' };
    const event = (operationId: unknown, patch: Record<string, unknown> = {}): AgentEvent => ({
      type: 'PLATFORM_OPERATION_CONFIRMATION', platformOperationData: { ...data, operationId, ...patch },
    });
    act(() => onEvent(event(42)));
    expect(hook.result.current.pendingPlatformOperations).toEqual([]);
    const stale = event('changed');
    act(() => onEvent(stale));
    const bad = [event('expired', { expiresAt: new Date(Date.now() - 1).toISOString() }),
      event('changed', { target: 'dingtalk' }), event('object', { notificationMessage: { text: 'body' } }),
      event('array', { target: ['discord'] }), event('action', { action: false }), event('risk', { risk: null })];
    act(() => onSnapshot({ ...run, latestSequence: bad.length, events: sequenced(bad) }));
    act(() => onEvent(stale));
    const ids = hook.result.current.pendingPlatformOperations.map(item => item.operationId);
    expect(ids).toHaveLength(bad.length);
    for (const id of ids) await act(async () => hook.result.current.handlePlatformOperation(id, 'confirm'));
    expect(mocks.decideOperation).not.toHaveBeenCalled();
    for (const id of ids) await act(async () => hook.result.current.handlePlatformOperation(id, 'reject'));
    expect(mocks.decideOperation.mock.calls).toEqual(ids.map(id => ['session', id, 'reject']));
  });

  it('applies a platform acknowledgement to the originating projection after reset and while off-view', async () => {
    let resolve!: (value: unknown) => void;
    mocks.decideOperation.mockReturnValueOnce(new Promise(done => { resolve = done; }));
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const { onEvent, onSnapshot } = streamAt();
    const oldRequest = operation('deciding');
    act(() => onEvent(oldRequest));
    act(() => { void hook.result.current.handlePlatformOperation('deciding', 'reject'); });
    expect(mocks.decideOperation).toHaveBeenCalledExactlyOnceWith('session', 'deciding', 'reject');
    expect(hook.result.current.approvalLoading).toBe(true);

    // Reset can drop an in-flight request; a later replay must still respect its acknowledgement.
    const newRequest = operation('survives');
    act(() => onSnapshot({ ...run, latestSequence: 3, presentationEvents: [newRequest] }));
    expect(hook.result.current.pendingPlatformOperations.map(item => item.operationId)).toEqual(['survives']);
    const otherMessage = { id: 12, sessionId: 'other', role: 'assistant', content: 'other conversation', createdAt: '' };
    mocks.recovery.mockResolvedValueOnce({ code: 200, data: { sessionId: 'other', messages: [otherMessage], run: null } });
    await act(async () => hook.result.current.handleSelectSession('other'));
    expect(hook.result.current.pendingPlatformOperations).toEqual([]);
    const otherReply = hook.result.current.liveReply.getSnapshot();
    act(() => onEvent(operation('arrives-off-view')));
    expect(hook.result.current.pendingPlatformOperations).toEqual([]);
    await act(async () => resolve({ code: 200 }));
    const events = sequenced([oldRequest, newRequest, operation('arrives-off-view')]);
    act(() => onSnapshot({ ...run, latestSequence: events.length, events, presentationEvents: [] }));
    expect(hook.result.current.messages).toEqual([otherMessage]);
    expect(hook.result.current.pendingPlatformOperations).toEqual([]);
    expect(hook.result.current.liveReply.getSnapshot()).toBe(otherReply);
    expect(hook.result.current.approvalLoading).toBe(false);

    act(() => hook.result.current.handleSelectSession('session'));
    expect(mocks.send).toHaveBeenCalledOnce();
    expect(hook.result.current.pendingPlatformOperations.map(item => item.operationId)).toEqual(['survives', 'arrives-off-view']);
    act(() => onSnapshot({ ...run, latestSequence: 4, presentationEvents: [oldRequest, newRequest] }));
    expect(hook.result.current.pendingPlatformOperations.map(item => item.operationId)).toEqual(['survives']);
    expect(mocks.decideOperation).toHaveBeenCalledOnce();
  });

  it.each(['succeeds', 'rejects'] as const)('ignores a replaced run decision that %s while the new run is deciding', async (outcome) => {
    let resolveOld!: (value: unknown) => void;
    let rejectOld!: (error: Error) => void;
    let resolveNew!: (value: unknown) => void;
    mocks.send.mockImplementation(() => new AbortController());
    mocks.decideOperation.mockReturnValueOnce(new Promise((resolve, reject) => { resolveOld = resolve; rejectOld = reject; }));
    mocks.decideOperation.mockReturnValueOnce(new Promise(resolve => { resolveNew = resolve; }));
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const request = operation('same-id');
    act(() => streamAt().onEvent(request));
    act(() => { void hook.result.current.handlePlatformOperation('same-id', 'confirm'); });

    const otherRun = { ...run, sessionId: 'other', runId: 'other-run' };
    mocks.recovery.mockResolvedValueOnce({ code: 200, data: { sessionId: 'other', messages: [], run: otherRun } });
    await act(async () => hook.result.current.handleSelectSession('other'));
    act(() => streamAt(1).onEvent(request));
    act(() => { void hook.result.current.handlePlatformOperation('same-id', 'confirm'); });
    expect(mocks.decideOperation.mock.calls.map(([sessionId]) => sessionId)).toEqual(['session', 'other']);
    await act(async () => {
      if (outcome === 'succeeds') resolveOld({ code: 200 });
      else rejectOld(new Error('old request failed'));
    });
    expect(hook.result.current.pendingPlatformOperations.map(item => item.operationId)).toEqual(['same-id']);
    expect(hook.result.current.approvalLoading).toBe(true);
    expect(mocks.error).not.toHaveBeenCalled();

    await act(async () => resolveNew({ code: 200 }));
    expect(hook.result.current.pendingPlatformOperations).toEqual([]);
    expect(hook.result.current.approvalLoading).toBe(false);
  });

  it('keeps a platform decision single-flight across reset and reattachment', async () => {
    let resolve!: (value: unknown) => void;
    mocks.decideOperation.mockReturnValueOnce(new Promise(done => { resolve = done; }));
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const { onEvent, onSnapshot } = streamAt();
    const request = operation('deciding');
    act(() => onEvent(request));
    act(() => { void hook.result.current.handlePlatformOperation('deciding', 'confirm'); });
    mocks.recovery.mockResolvedValueOnce({ code: 200, data: { sessionId: 'other', messages: [], run: null } });
    await act(async () => hook.result.current.handleSelectSession('other'));
    act(() => onSnapshot({ ...run, latestSequence: 2, presentationEvents: [request] }));
    act(() => hook.result.current.handleSelectSession('session'));
    expect(hook.result.current.approvalLoading).toBe(true);
    await act(async () => hook.result.current.handlePlatformOperation('deciding', 'reject'));
    expect(mocks.decideOperation).toHaveBeenCalledOnce();
    await act(async () => resolve({ code: 200 }));
    expect(hook.result.current.approvalLoading).toBe(false);
    expect(hook.result.current.pendingPlatformOperations).toEqual([]);
  });

  it.each(['approved', 'rejected'] as const)('keeps %s risk controls closed on replay and compact snapshots', async status => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const { onEvent, onSnapshot } = streamAt();
    const requests: AgentEvent[] = [
      { type: 'APPROVAL', approvalData: { taskId: 'risk' } },
      { type: 'STEP_CHECKPOINT', stepIndex: 1 },
      { type: 'PLAN_AWAIT_CONFIRMATION', planId: 'plan', plan: { summary: 'legacy', steps: [] } },
    ];
    act(() => requests.forEach(event => onEvent(event)));
    const { recordLiveApproval, pendingApprovals: [live] } = hook.result.current;
    expect(live).toMatchObject({ status: 'pending', runId: run.runId, sessionId: run.sessionId });
    for (const mismatch of [{ runId: 'other' }, { sessionId: 'other' }, { taskId: 'other' }]) {
      act(() => recordLiveApproval('risk', status, { ...live, ...mismatch }));
      expect(hook.result.current.pendingApprovals[0].status).toBe('pending');
    }
    act(() => recordLiveApproval('risk', status, live));
    const closed = [{ taskId: 'risk', status, canConfirm: false, awaitingDetails: false }];
    expect(hook.result.current.pendingApprovals).toMatchObject(closed);
    const events = sequenced(requests);
    act(() => onSnapshot({ ...run, latestSequence: events.length, events, presentationEvents: [] }));
    expect(hook.result.current.pendingApprovals).toMatchObject(closed);
    expect(hook.result.current.streamingPlan).toEqual({ summary: 'legacy', steps: [] });
    const wait = { type: 'AWAITING_INPUT', waitKind: 'RISK_CONFIRMATION', waitRef: 'risk' };
    act(() => onSnapshot({ ...run, oldestSequence: 4, latestSequence: 4, presentationEvents: [wait] }));
    act(() => recordLiveApproval('risk', status === 'approved' ? 'rejected' : 'approved', live));
    expect(hook.result.current.pendingApprovals).toMatchObject(closed);
    expect(mocks.send).toHaveBeenCalledOnce();
  });

  it('restores FAILED content and error through a GET reader and finishes without a write', async () => {
    const failed = { ...run, status: 'FAILED', content: 'partial', finalized: true, error: 'Quota exceeded', presentationEvents: [] };
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: [], run: failed } });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    expect(streamAt().request).toBeNull();
    await act(async () => {
      streamAt().onRun(failed);
      streamAt().onSnapshot(failed);
      streamAt().complete();
    });
    expect(hook.result.current.messages.at(-1)?.content).toBe('partial');
    expect(hook.result.current.runState?.status).toBe('FAILED');
    expect(mocks.error).not.toHaveBeenCalled();
    expect(streamAt().request).toBeNull();
  });

  it('restores a failed investigation as saved evidence without reconnecting or replaying an error toast', async () => {
    const sessionId = 'opaque-timeout-fixture';
    const assistant = { id: 21, sessionId, role: 'assistant', content: 'Collected the probe sample.', createdAt: '2026-12-14T16:00:00' };
    const failed = { ...run, sessionId, status: 'FAILED', finalized: true, assistantMessageId: assistant.id,
      errorCode: 'MODEL_STREAM_TIMEOUT', error: 'Untrusted detail' };
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId, opsSession: 'INCIDENT', messages: [assistant], run: failed } });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession(sessionId));
    expect(hook.result.current.messages).toEqual([assistant]);
    expect(hook.result.current.runState?.errorCode).toBe('MODEL_STREAM_TIMEOUT');
    expect(hook.result.current.loading).toBe(false);
    expect(mocks.send).not.toHaveBeenCalled();
    expect(mocks.error).not.toHaveBeenCalled();
  });
  it('blocks sends until authenticated restoration of the explicit empty selection', async () => {
    let resolve!: (value: unknown) => void;
    vi.mocked(getMe).mockReturnValue(new Promise(done => { resolve = done; }) as never);
    sessionStorage.setItem('easyshell-chat-target-preferences', JSON.stringify({ accountId: '1',
      sessions: [{ sessionId: 'saved', ids: [], persistence: 'session' }] }));
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'saved', messages: [], run: null } });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('saved'));
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    expect(mocks.send).not.toHaveBeenCalled();
    expect(hook.result.current.targetPreferencesLoading).toBe(true);
    await act(async () => resolve({ code: 200, data: { id: 1 } }));
    expect(hook.result.current.targetSelectionMode).toBe('explicit-empty');
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    expect(streamAt().request.targetAgentIds).toEqual([]);
  });

  it('does not open a new chat target selection or send a suggestion before verification', async () => {
    let verify!: (value: unknown) => void;
    vi.mocked(getMe).mockReturnValueOnce(new Promise(done => { verify = done; }) as never);
    const hook = renderHook(() => useAiChat());
    const unverified = hook.result.current;
    act(() => {
      unverified.setActiveWorkspaceClusterId(7);
      unverified.setSelectedTargetIds(['host-a']);
      unverified.handleSuggestedPrompt('early');
    });
    expect(hook.result.current.targetsStatus).toBe('loading');
    expect(hook.result.current.hosts).toEqual([]);
    expect(hook.result.current.activeWorkspaceClusterId).toBeNull();
    expect(mocks.send).not.toHaveBeenCalled();
    await act(async () => verify({ code: 200, data: { id: 1 } }));
    act(() => unverified.setSelectedTargetIds(['host-a']));
    expect(hook.result.current.targetSelectionMode).toBe('default');
    expect(hook.result.current.targetsStatus).toBe('ready');
    act(() => hook.result.current.handleSuggestedPrompt('verified'));
    expect(mocks.send).toHaveBeenCalledOnce();
  });

  it.each([null, [], ['host-a'], ['retired-host']] as (string[] | null)[])('restores persisted session scope %j after module reset (refresh)', async ids => {
    mocks.recovery.mockImplementation((sessionId: string) => Promise.resolve({ code: 200, data: { sessionId, messages: [], run: null } }));
    const first = renderHook(() => useAiChat());
    await act(async () => first.result.current.handleSelectSession('saved'));
    act(() => {
      first.result.current.setSelectedTargetIds(ids ?? ['host-a']);
      if (ids === null) first.result.current.resetTargetSelection();
    });
    const stored = JSON.parse(sessionStorage.getItem('easyshell-chat-target-preferences')!);
    expect(stored).toEqual({ accountId: '1', sessions: ids === null ? [] : [{ sessionId: 'saved', ids, persistence: 'session' }] });
    first.unmount();
    vi.resetModules();
    const { useAiChat: refreshedHook } = await import('./useAiChat');
    const second = renderHook(() => refreshedHook());
    await act(async () => second.result.current.handleSelectSession('saved'));
    expect(second.result.current.targetSelectionMode).toBe(ids === null ? 'default' : ids.length ? 'selected' : 'explicit-empty');
    act(() => second.result.current.handleSuggestedPrompt('inspect'));
    if (ids?.includes('retired-host')) expect(mocks.send).not.toHaveBeenCalled();
    else expect(streamAt().request.targetAgentIds).toEqual(ids ?? undefined);
    act(() => second.result.current.handleNewChat());
    expect(second.result.current.targetSelectionMode).toBe('default');
  });

  it.each(['corrupt', 'wrong-account', 'once'])('ignores %s stored preferences after refresh', async kind => {
    sessionStorage.setItem('easyshell-chat-target-preferences', kind === 'corrupt' ? '{broken' : JSON.stringify({
      accountId: kind === 'wrong-account' ? 'other' : '1',
      sessions: [{ sessionId: 'saved', ids: ['host'], persistence: kind === 'once' ? 'once' : 'session' }],
    }));
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'saved', messages: [], run: null } });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('saved'));
    expect(hook.result.current.targetSelectionMode).toBe('default');
    act(() => hook.result.current.setSelectedTargetIds([]));
    act(() => { mocks.epoch++; mocks.listeners.forEach(listener => listener()); });
    expect(sessionStorage.getItem('easyshell-chat-target-preferences')).toBeNull();
    expect(hook.result.current.targetSelectionMode).toBe('default');
    await act(async () => {});
  });

  it.each([null, [], ['host-a']] as (string[] | null)[])('preserves target payload %j and automatically keeps explicit selections after acceptance', async ids => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    if (ids !== null) act(() => hook.result.current.setSelectedTargetIds(ids));
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    const submitted = streamAt().request;
    expect(submitted.targetAgentIds).toEqual(ids ?? undefined);
    expect(hook.result.current.targetSelectionMode).toBe(ids === null ? 'default' : ids.length ? 'selected' : 'explicit-empty');
    act(() => {
      streamAt().onRun(run);
      streamAt().onEvent({ type: 'SESSION', sessionId: 'session' });
    });
    expect(hook.result.current.targetSelectionMode).toBe(ids === null ? 'default' : ids.length ? 'selected' : 'explicit-empty');
    expect(submitted.targetAgentIds).toEqual(ids ?? undefined);
  });

  it('isolates saved conversation scopes, restores them on remount and resets a new draft', async () => {
    mocks.recovery.mockImplementation((sessionId: string) => Promise.resolve({ code: 200, data: { sessionId, messages: [], run: null } }));
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('a'));
    act(() => hook.result.current.setSelectedTargetIds(['host-a']));
    await act(async () => hook.result.current.handleSelectSession('b'));
    expect(hook.result.current.targetSelectionMode).toBe('default');
    act(() => hook.result.current.setSelectedTargetIds([]));
    await act(async () => hook.result.current.handleSelectSession('a'));
    expect(hook.result.current.selectedTargetIds).toEqual(['host-a']);
    hook.unmount();
    const next = renderHook(() => useAiChat());
    await act(async () => next.result.current.handleSelectSession('b'));
    expect(next.result.current.targetSelectionMode).toBe('explicit-empty');
    act(() => next.result.current.resetTargetSelection());
    expect(next.result.current.targetSelectionMode).toBe('default');
    act(() => next.result.current.handleNewChat());
    expect(next.result.current.targetSelectionMode).toBe('default');
  });

  it('retains session selections after acceptance and preserves changed scopes during lost-response recovery', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => hook.result.current.setSelectedTargetIds(['host-a']));
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    act(() => streamAt().reject(new ChatSubmissionError('unresolved')));
    expect(hook.result.current.selectedTargetIds).toEqual(['host-a']);
    act(() => hook.result.current.setSelectedTargetIds([]));
    act(() => hook.result.current.handleSuggestedPrompt('recover'));
    expect(mocks.send).toHaveBeenCalledOnce();
    mocks.resolveSubmission.mockResolvedValue(run);
    await act(async () => hook.result.current.handleResolveSubmission());
    expect(streamAt(1).request).toBeNull();
    expect(hook.result.current.selectedTargetIds).toEqual(['host-a']);
    expect(JSON.parse(sessionStorage.getItem('easyshell-chat-target-preferences')!).sessions)
      .toEqual([{ sessionId: run.sessionId, ids: ['host-a'], persistence: 'session' }]);
    expect(streamAt().request.targetAgentIds).toEqual(['host-a']);
    act(() => hook.result.current.handleNewChat());
    expect(hook.result.current.targetSelectionMode).toBe('default');
  });

  it('leaves expired unknown only on explicit retirement and restores the composer without sending', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => hook.result.current.setInputValue('  preserved draft  '));
    act(() => hook.result.current.setConnectorId('manual:3', ['nginx']));
    act(() => hook.result.current.handleSend());
    act(() => streamAt().reject(new ChatSubmissionError('unresolved', undefined, true)));
    expect(hook.result.current.submissionCanRetire).toBe(true);
    expect(hook.result.current.submissionPending).toBe(true);
    act(() => hook.result.current.handleSend());
    expect(mocks.send).toHaveBeenCalledOnce();
    mocks.resolveSubmission.mockImplementation(async (_signal, restore) => {
      restore({ attachmentIds: [], retired: true });
      return null;
    });
    await act(async () => hook.result.current.handleResolveSubmission('retire'));
    expect(mocks.resolveSubmission).toHaveBeenCalledWith(expect.any(AbortSignal), expect.any(Function), true);
    expect(hook.result.current.inputValue).toBe('  preserved draft  ');
    expect(hook.result.current.connectorId).toBe('manual:3');
    expect(hook.result.current.connectorQueryIds).toEqual(['nginx']);
    expect(hook.result.current.submissionPending).toBe(false);
    expect(mocks.send).toHaveBeenCalledOnce();
  });

  it('rejects malformed, already bound or foreign upload receipts before draft admission', async () => {
    const invalid = [{ sizeBytes: undefined }, { sizeBytes: '1' }, { sizeBytes: 1.5 },
      { sessionId: 'other' }, { messageId: 7 }, { id: 'reuse:other' }];
    invalid.forEach((value, id) => vi.mocked(uploadChatAttachment).mockResolvedValueOnce({ code: 200, message: '',
      data: { id: `u-${id}`, name: 'doc.txt', sizeBytes: 1, mediaType: 'text/plain', createdAt: '',
        sessionId: null, messageId: null, ...value } as AiChatAttachment }));
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    await act(async () => hook.result.current.handleAddAttachments(invalid.map(() => new File(['x'], 'doc.txt'))));
    expect(hook.result.current.attachments.map(item => item.status)).toEqual(invalid.map(() => 'failed'));
    expect(mocks.send).not.toHaveBeenCalled();
  });

  it('keeps stored uploads sendable when text extraction is limited, absent or unverified', async () => {
    const files: AiChatAttachment[] = [
      { parseStatus: 'NO_TEXT', extractionCoverage: 'COMPLETE' },
      { parseStatus: 'TIMEOUT', extractionCoverage: 'NONE' },
      { parseStatus: 'SIZE_LIMIT', extractionCoverage: 'NONE' },
      { parseStatus: 'UNAVAILABLE', extractionCoverage: 'UNKNOWN' },
      { parseStatus: 'TEXT_EXTRACTED', extractionCoverage: 'CHAR_LIMIT', textPages: 2, totalPages: 2 },
      {},
    ].map((receipt, index) => ({ ...receipt, id: `id-${index}`, name: `${index}.pdf`, mediaType: 'application/pdf',
      sizeBytes: 123, sessionId: null, messageId: null, createdAt: '' } as AiChatAttachment));
    files.forEach(data => vi.mocked(uploadChatAttachment).mockResolvedValueOnce({ code: 200, message: '', data }));
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    await act(async () => hook.result.current.handleAddAttachments(files.map(file => new File(['pdf'], file.name))));
    expect(hook.result.current.attachments).toMatchObject(files.map(attachment => ({ status: 'ready', attachment })));
    expect(mocks.send).not.toHaveBeenCalled();
    act(() => hook.result.current.handleSend());
    expect(streamAt().request.attachmentIds).toEqual(files.map(file => file.id));
    expect(hook.result.current.messages[0].attachments).toEqual(files);
  });

  it('restores authorized originals after reload without mistaking missing extraction for a missing file', async () => {
    const base = { sessionId: null, messageId: null, mediaType: 'application/pdf', sizeBytes: 123, createdAt: '' };
    const files: AiChatAttachment[] = [
      { ...base, id: 'legacy', name: 'legacy.pdf', sessionId: 'original', messageId: 13 },
      { ...base, id: 'limited', name: 'large.pdf', parseStatus: 'SIZE_LIMIT', extractionCoverage: 'NONE' },
      { ...base, id: 'gone', name: 'gone.pdf', sizeBytes: 0, parseStatus: 'UNAVAILABLE', extractionCoverage: 'UNKNOWN' },
      { ...base, id: 'denied', name: 'denied.pdf', parseStatus: 'NO_TEXT', extractionCoverage: 'COMPLETE' },
    ];
    mocks.resolveSubmission.mockImplementationOnce(async (_signal, restore) => {
      restore({ attachmentIds: ['reuse:legacy', 'limited', 'gone', 'denied'], retired: false });
      return null;
    });
    vi.mocked(getChatAttachment).mockImplementation(async id => ({
      code: id === 'denied' ? 403 : 200, message: '', data: files.find(file => file.id === id)!,
    }));
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleResolveSubmission());
    expect(hook.result.current.attachments).toMatchObject([
      { status: 'ready', reused: true, attachment: files[0] }, { status: 'ready', attachment: files[1] },
    ]);
    expect(mocks.send).not.toHaveBeenCalled();
    act(() => hook.result.current.handleSend());
    expect(streamAt().request.attachmentIds).toEqual(['reuse:legacy', 'limited']);
  });

  it('restores a rejected reuse after reload by original ID and keeps the marker on explicit resend', async () => {
    const file = { id: '6f166082-8833-41b0-bc92-1ac310dab328', name: 'notes.txt', inUse: true,
      mediaType: 'text/plain', sizeBytes: 123, createdAt: '2026-12-01T10:00:00Z' };
    const original: AiChatAttachment = { ...file, sessionId: 'original-chat', messageId: 42, parseStatus: 'TEXT_EXTRACTED' };
    const first = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => {
      first.result.current.handleReuseAttachments([file]);
      first.result.current.setInputValue('Review these notes');
    });
    act(() => first.result.current.handleSend());
    const { attachmentIds } = streamAt().request;
    expect(attachmentIds).toEqual([`reuse:${file.id}`]);
    act(() => streamAt().reject(new ChatSubmissionError('unresolved')));
    expect(first.result.current.submissionPending).toBe(true);
    first.unmount();

    mocks.resolveSubmission.mockImplementationOnce(async (_signal, restore) => {
      restore({ attachmentIds, retired: false });
      return null;
    });
    vi.mocked(getChatAttachment).mockResolvedValueOnce({ code: 200, message: '', data: original });
    const refreshed = renderHook(() => useAiChat());
    await act(async () => refreshed.result.current.handleResolveSubmission());
    expect(getChatAttachment).toHaveBeenCalledExactlyOnceWith(file.id, expect.any(AbortSignal));
    expect(refreshed.result.current.attachments).toMatchObject([{ status: 'ready', reused: true, attachment: original }]);
    expect(refreshed.result.current.inputValue).toBe('Review these notes');
    expect(refreshed.result.current.submissionPending).toBe(false);
    expect(mocks.send).toHaveBeenCalledOnce();
    act(() => refreshed.result.current.handleSend());
    expect(streamAt(1).request).toMatchObject({ message: 'Review these notes', attachmentIds: [`reuse:${file.id}`] });
    expect(uploadChatAttachment).not.toHaveBeenCalled();
  });

  it.each([false, true])('keeps file edits across unresolved submission, reload and explicit abandonment (transient=%s)', async transient => {
    mocks.send.mockImplementationOnce(originalApi.sendChatRunStream);
    mocks.resolveSubmission.mockImplementationOnce(originalApi.resolveChatSubmission);
    mocks.http.get.mockReset().mockImplementation(async path => path === '/v1/auth/me'
      ? { code: 200, data: { id: 1 } } : { code: 200, data: { status: 'UNKNOWN' } });
    mocks.http.post.mockReset().mockRejectedValueOnce(new Error('lost receipt'))
      .mockResolvedValueOnce({ code: 200, data: { status: 'ABANDONED' } });
    const files = ['remove', 'keep'].map(id => ({ id, name: `${id}.txt`, mediaType: 'text/plain', sizeBytes: 5, createdAt: '', inUse: true }));
    const first = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => {
      first.result.current.handleReuseAttachments(files);
      if (transient) first.result.current.setTransientInputValue('  transient input\n');
      else first.result.current.setInputValue('  original\n');
    });
    const key = first.result.current.attachments[0].key;
    await act(async () => { first.result.current.handleSend(); });
    const { request: body } = streamAt();
    expect(first.result.current.submissionPending).toBe(true);
    act(() => first.result.current.handleRemoveAttachment(key));
    expect([...streamAt().fileEdits.removed]).toEqual(['reuse:remove']);
    first.unmount();
    const marker = JSON.parse(sessionStorage.getItem('easyshell-chat-submission')!);
    expect(marker.attachmentIds).toEqual(body.attachmentIds);
    expect(marker.removedAttachmentIds).toEqual(['reuse:remove']);
    expect(JSON.stringify(sessionStorage)).not.toContain('transient input');
    expect(body.attachmentIds).toEqual(['reuse:remove', 'reuse:keep']);
    vi.mocked(getChatAttachment).mockImplementation(async id => ({ code: 200, message: '', data: {
      ...files.find(file => file.id === id)!, parseStatus: 'TEXT_EXTRACTED', sessionId: 'source', messageId: 1,
    } }));
    const refreshed = renderHook(() => useAiChat());
    await act(async () => {});
    await act(async () => refreshed.result.current.handleResolveSubmission());
    expect(refreshed.result.current.inputValue).toBe(transient ? '' : '  original\n');
    expect(mocks.http.post.mock.calls.map(([url, , config]) => [url, config.headers['Idempotency-Key']])).toEqual([
      ['/v1/ai/chat/runs', marker.key], ['/v1/ai/chat/runs/submission/abandon', marker.key],
    ]);
    expect(getChatAttachment).toHaveBeenCalledExactlyOnceWith('keep', expect.any(AbortSignal));
    expect(refreshed.result.current.attachments.map(file => file.attachment?.id)).toEqual(['keep']);
    expect(mocks.send).toHaveBeenCalledOnce();
  });

  it('restores plain pending uploads only when unbound and available to the current draft', async () => {
    const draft = { sessionId: 'session', messageId: null, mediaType: 'text/plain', sizeBytes: 123,
      parseStatus: 'TEXT_EXTRACTED', createdAt: '2026-12-01T10:00:00Z' };
    const files: AiChatAttachment[] = [
      { ...draft, id: 'bound', name: 'bound.txt', messageId: 42 },
      { ...draft, id: 'other', name: 'other.txt', sessionId: 'other-chat' },
      { ...draft, id: 'current', name: 'current.txt' },
      { ...draft, id: 'free', name: 'free.txt', sessionId: null },
    ];
    mocks.recovery.mockResolvedValueOnce({ code: 200, data: { sessionId: 'session', run: null, messages: [] } });
    mocks.resolveSubmission.mockImplementationOnce(async (_signal, restore) => {
      restore({ sessionId: 'session', attachmentIds: files.map(file => file.id), retired: false });
      return null;
    });
    vi.mocked(getChatAttachment).mockImplementation(async id => ({
      code: 200, message: '', data: files.find(file => file.id === id)!,
    }));
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    await act(async () => hook.result.current.handleResolveSubmission());
    expect(hook.result.current.attachments.map(item => item.attachment?.id)).toEqual(['current', 'free']);
    expect(mocks.send).not.toHaveBeenCalled();
    act(() => hook.result.current.handleSend());
    expect(streamAt().request).toMatchObject({ sessionId: 'session', attachmentIds: ['current', 'free'] });
  });

  it.each([
    { timing: 'before debounce', delayed: false, replace: false },
    { timing: 'after debounce', delayed: true, replace: false },
    { timing: 'after a newer edit', delayed: true, replace: true },
  ])('keeps the hidden direct draft when a submitted file is removed and rejection arrives $timing', async ({ delayed, replace }) => {
    vi.useFakeTimers();
    try {
      const hook = renderHook(() => useAiChat());
      await act(async () => {});
      const original = '  first line\n\tsecond line  \n';
      const replacement = '\tnewer text\n  ';
      act(() => {
        hook.result.current.handleReuseAttachments([{ id: 'notes', name: 'notes.txt', mediaType: 'text/plain', sizeBytes: 5, createdAt: '', inUse: true }]);
        hook.result.current.setInputValue(original);
      });
      const key = hook.result.current.attachments[0].key;
      act(() => hook.result.current.handleSend());
      const { request: body, reject, revision } = streamAt();
      expect(body).toMatchObject({ message: original, attachmentIds: ['reuse:notes'] });
      expect(revision).toBeTruthy();
      const pinned = { value: original, revision };
      expect(readChatDraft('1', null)).toEqual(pinned);
      expect(hook.result.current.submitting).toBe(true);
      expect(hook.result.current.inputValue).toBe('');
      act(() => hook.result.current.handleRemoveAttachment(key));
      expect(hook.result.current.attachments).toEqual([]);
      if (delayed) await act(async () => vi.advanceTimersByTimeAsync(300));
      expect(hook.result.current.inputValue).toBe('');
      const beforeEdit = readChatDraft('1', null);
      if (replace) {
        act(() => hook.result.current.setInputValue(replacement));
        window.dispatchEvent(new Event('pagehide'));
      }
      const beforeRejection = readChatDraft('1', null);
      act(() => reject(new ChatSubmissionError('rejected')));
      window.dispatchEvent(new Event('pagehide'));
      expect(hook.result.current.inputValue).toBe(replace ? replacement : original);
      expect(hook.result.current.attachments).toEqual([]);
      expect(beforeEdit).toEqual(pinned);
      if (replace) {
        expect(beforeRejection?.value).toBe(replacement);
        expect(beforeRejection?.revision).not.toBe(revision);
      }
      expect(readChatDraft('1', null)).toEqual(replace ? beforeRejection : pinned);
      expect(mocks.send).toHaveBeenCalledOnce();
    } finally { vi.useRealTimers(); }
  });

  it('restores transient direct text only in memory after file removal and rejection', async () => {
    writeChatDraft('1', null, '  saved independently\n');
    const saved = readChatDraft('1', null);
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    const text = '  transient\n\tdetails\n';
    act(() => {
      hook.result.current.handleReuseAttachments([{ id: 'log', name: 'log.txt', mediaType: 'text/plain', sizeBytes: 5, createdAt: '', inUse: true }]);
      hook.result.current.setTransientInputValue(text);
    });
    act(() => hook.result.current.handleSend());
    expect(streamAt().request.message).toBe(text);
    expect(streamAt().revision).toBeUndefined();
    expect(hook.result.current.inputValue).toBe('');
    act(() => hook.result.current.handleRemoveAttachment(hook.result.current.attachments[0].key));
    window.dispatchEvent(new Event('pagehide'));
    expect(readChatDraft('1', null)).toEqual(saved);
    act(() => streamAt().reject(new ChatSubmissionError('rejected')));
    expect(hook.result.current.inputValue).toBe(text);
    expect(hook.result.current.attachments).toEqual([]);
    act(() => hook.result.current.setInputValue(`${text}more`));
    window.dispatchEvent(new Event('pagehide'));
    expect(readChatDraft('1', null)).toEqual(saved);
  });

  it('clears the composer immediately, restores rejected text, and preserves a newer draft', async () => {
    vi.mocked(uploadChatAttachment).mockResolvedValue({ code: 200, message: '', data: {
      id: 'opaque-id', name: 'notes.txt', parseStatus: 'TEXT_EXTRACTED', sizeBytes: 5,
      mediaType: 'text/plain', messageId: null, sessionId: null, createdAt: '',
    } });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleAddAttachments([new File(['notes'], 'notes.txt')]));
    act(() => hook.result.current.setInputValue('  first draft  '));
    act(() => hook.result.current.handleSend());
    expect(streamAt().request.message).toBe('  first draft  ');
    expect(hook.result.current.inputValue).toBe('');
    expect(hook.result.current.attachments).toHaveLength(1);
    act(() => streamAt().reject(new ChatSubmissionError('rejected', 'Attachment not admitted')));
    expect(hook.result.current.inputValue).toBe('  first draft  ');
    expect(hook.result.current.attachments).toHaveLength(1);
    expect(hook.result.current.messages).toEqual([]);
    act(() => hook.result.current.handleSend());
    expect(streamAt(1).request).toMatchObject({ message: '  first draft  ', attachmentIds: ['opaque-id'] });
    act(() => hook.result.current.setInputValue('new follow-up draft'));
    act(() => {
      streamAt(1).onEvent({ type: 'SESSION', sessionId: run.sessionId });
      streamAt(1).onRun(run);
    });
    expect(hook.result.current.inputValue).toBe('new follow-up draft');
    expect(hook.result.current.attachments).toEqual([]);
  });

  it('loads the actual default and all slot labels, leaving an unselected send to the server default', async () => {
    const hook = renderHook(() => useAiChat());
    expect(hook.result.current.agentKey).toBeUndefined();
    await act(async () => {});
    expect(hook.result.current.agentKey).toBe('operations');
    expect(hook.result.current.agentOptions).toEqual([
      { value: 'expert', label: '专家甲', isDefault: false },
      { value: 'operations', label: '运维乙', isDefault: true },
      { value: 'security', label: '安全丙', isDefault: false },
    ]);
    act(() => hook.result.current.handleSuggestedPrompt('hello'));
    expect(streamAt().request).not.toHaveProperty('agentKey');
  });

  it('sends the explicitly selected agent and allows resetting to the actual server default', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => hook.result.current.setAgentKey('security'));
    expect(hook.result.current.agentKey).toBe('security');
    act(() => hook.result.current.setAgentKey(undefined));
    expect(hook.result.current.agentKey).toBe('operations');
    act(() => hook.result.current.setAgentKey('expert'));
    act(() => hook.result.current.handleSuggestedPrompt('hello'));
    expect(streamAt().request.agentKey).toBe('expert');
  });

  it.each(['network', 'business', 'invalid'])('keeps failed %s defaults explicitly unavailable', async kind => {
    if (kind === 'network') mocks.agentDefaults.mockRejectedValue(new Error('offline'));
    else mocks.agentDefaults.mockResolvedValue({ code: kind === 'business' ? 500 : 200, data: { slots: [], defaultAgentKey: 'expert' } });
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    expect(hook.result.current.agentOptions).toEqual([]);
    expect(hook.result.current.agentKey).toBeUndefined();
  });

  it('clears agent settings and selection on epoch change and ignores the old response and setter', async () => {
    let resolve!: (value: unknown) => void;
    mocks.agentDefaults.mockReturnValueOnce(new Promise(done => { resolve = done; }));
    const hook = renderHook(() => useAiChat());
    const oldSetter = hook.result.current.setAgentKey;
    act(() => oldSetter('security'));
    act(() => { mocks.epoch++; mocks.listeners.forEach(listener => listener()); });
    await act(async () => {});
    await act(async () => resolve({ code: 200, data: { defaultAgentKey: 'security', slots: [] } }));
    act(() => oldSetter('security'));
    expect(hook.result.current.agentKey).toBe('operations');
  });

  it('restores the same reader and its incident binding only after verifying the remounted account', async () => {
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: [], run, opsSession: 'INCIDENT' } });
    const first = renderHook(() => useAiChat());
    await act(async () => { first.result.current.handleSelectSession('session'); });
    expect(mocks.recovery).toHaveBeenCalledWith('session', 50);
    expect(mocks.send).toHaveBeenCalledOnce();
    expect(streamAt().recovered).toEqual(run);
    act(() => streamAt().onEvent({ type: 'CONTENT', content: 'recovered' }));
    expect(first.result.current.liveReply.getSnapshot().content).toBe('recovered');
    first.unmount();
    let verify!: (value: unknown) => void;
    vi.mocked(getMe).mockReturnValueOnce(new Promise(resolve => { verify = resolve; }) as never);
    const second = renderHook(() => useAiChat());
    act(() => second.result.current.handleSelectSession('session'));
    expect(second.result.current.liveReply.getSnapshot().content).toBe('');
    await act(async () => verify({ code: 200, data: { id: 1 } }));
    expect(second.result.current.liveReply.getSnapshot().content).toBe('recovered');
    expect(mocks.recovery).toHaveBeenCalledOnce();
    expect(second.result.current.opsSession).toBe('INCIDENT');
    expect(second.result.current.buildQueueRequest('inspect')).not.toHaveProperty('targetAgentIds');
    expect(mocks.send).toHaveBeenCalledOnce();
    expect(mocks.stop).not.toHaveBeenCalled();
    const { onEvent: event } = streamAt();
    act(() => event({ type: 'STEER_APPLIED', sessionId: 'session', messageId: 42, content: 'follow-up' }));
    expect(second.result.current.messages.at(-1)).toMatchObject({ id: 42, content: 'follow-up' });
  });

  it('stops locally first, sends server stop once, and ignores late callbacks', async () => {
    let resolve!: (value: unknown) => void;
    mocks.stop.mockReturnValue(new Promise(done => { resolve = done; }));
    const controller = new AbortController();
    mocks.send.mockReturnValue(controller);
    const hook = renderHook(() => useAiChat());
    await act(async () => { hook.result.current.handleSelectSession('session'); });
    act(() => { hook.result.current.handleStop(); hook.result.current.handleStop(); });
    expect(mocks.stop).toHaveBeenCalledExactlyOnceWith('run');
    expect(controller.signal.aborted).toBe(true);
    expect(hook.result.current.isStreaming).toBe(false);
    expect(hook.result.current.stopPending).toBe(true);
    expect(mocks.runStatus).not.toHaveBeenCalled();
    await act(async () => resolve({ code: 200 }));
    expect(hook.result.current.runState).toMatchObject({ status: 'CANCELLED', finalized: true });
    expect(hook.result.current.stopPending).toBe(false);
    act(() => streamAt().onEvent({ type: 'CONTENT', content: 'late' }));
    expect(hook.result.current.liveReply.getSnapshot().content).toBe('');
    expect(hook.result.current.messages.at(-1)?.content).toContain('chat.stopped');
  });

  it('never reopens SSE on a stop acknowledgement, a mismatched snapshot or an unfinalized cancellation', async () => {
    vi.useFakeTimers();
    try {
      mocks.runStatus.mockResolvedValueOnce({ code: 200, data: { ...run, status: 'STOPPING' } })
        .mockResolvedValueOnce({ code: 200, data: { ...run, runId: 'other', status: 'CANCELLED', finalized: true } })
        .mockResolvedValueOnce({ code: 200, data: { ...run, status: 'CANCELLED', finalized: false } });
      const hook = renderHook(() => useAiChat());
      await act(async () => { hook.result.current.handleSelectSession('session'); });
      await act(async () => hook.result.current.handleStop());
      await act(async () => vi.advanceTimersByTimeAsync(750));
      expect(mocks.runStatus).toHaveBeenCalledTimes(3);
      expect(hook.result.current.stopPending).toBe(true);
      window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', { detail: { sessionId: 'session', runId: 'run' } }));
      await act(async () => vi.advanceTimersByTimeAsync(1000));
      expect(hook.result.current.runState).toMatchObject({ status: 'CANCELLED', finalized: true });
      expect(hook.result.current.stopPending).toBe(false);
      window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', { detail: { sessionId: 'session', runId: 'run' } }));
      await act(async () => vi.advanceTimersByTimeAsync(1000));
      expect(mocks.stop).toHaveBeenCalledOnce();
      expect(mocks.send).toHaveBeenCalledOnce();
      expect(mocks.recovery).toHaveBeenCalledOnce();
    } finally { vi.useRealTimers(); }
  });

  it('does not duplicate a bound assistant persisted while run finalization is still active', async () => {
    const stored = { id: 42, sessionId: 'session', role: 'assistant', content: 'already persisted', createdAt: '' };
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: [stored],
      run: { ...run, assistantMessageId: 42, recoveryScope: 'PERSISTENT' } } });
    const hook = renderHook(() => useAiChat());
    await act(async () => { hook.result.current.handleSelectSession('session'); });
    const events = sequenced([{ type: 'CONTENT', content: stored.content }, operation('stale-op')]);
    act(() => streamAt().onSnapshot({ ...run, assistantMessageId: 42, content: stored.content,
      latestSequence: events.length, events, presentationEvents: [],
    }));
    expect(hook.result.current.pendingPlatformOperations).toEqual([]);
    expect(hook.result.current.liveReply.getSnapshot().content).toBe('');
    await act(async () => {
      streamAt().onEvent({ type: 'CONTENT', content: 'already persisted' });
      streamAt().onEvent({ type: 'APPROVAL', approvalData: { taskId: 'stale' } });
      streamAt().complete();
    });
    expect(hook.result.current.messages).toEqual([stored]);
    expect(hook.result.current.liveReply.getSnapshot().content).toBe('');
    expect(hook.result.current.pendingApprovals).toEqual([]);
  });

  it.each([true, false])('reads INTERRUPTED as terminal without dispatching or duplicating stored content (bound=%s)', async bound => {
    const stored = { id: 42, sessionId: 'session', role: 'assistant', content: 'partial', createdAt: '' };
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: bound ? [stored] : [],
      run: { ...run, status: 'INTERRUPTED', content: 'partial', assistantMessageId: 42, recoveryScope: 'PERSISTENT' } } });
    const hook = renderHook(() => useAiChat());
    await act(async () => { hook.result.current.handleSelectSession('session'); });
    expect(mocks.send).not.toHaveBeenCalled();
    expect(hook.result.current.isStreaming).toBe(false);
    expect(hook.result.current.messages).toHaveLength(1);
    expect(hook.result.current.messages[0].content).toBe('partial');
    expect(hook.result.current.runState?.status).toBe('INTERRUPTED');
    expect(mocks.error).not.toHaveBeenCalled();
  });

  it('reattaches only on a verified RUNNING response after a failed stop', async () => {
    mocks.stop.mockRejectedValueOnce(new Error('lost'));
    let verify!: (value: unknown) => void;
    mocks.runStatus.mockReturnValueOnce(new Promise(resolve => { verify = resolve; }));
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    await act(async () => hook.result.current.handleStop());
    expect(hook.result.current.isStreaming).toBe(false);
    expect(hook.result.current.stopPending).toBe(true);
    expect(mocks.send).toHaveBeenCalledOnce();
    await act(async () => verify({ code: 200, data: run }));
    expect(hook.result.current.isStreaming).toBe(true);
    expect(hook.result.current.terminalReply).toBeUndefined();
    expect(hook.result.current.stopPending).toBe(false);
    expect(hook.result.current.messages).toEqual([]);
    expect(mocks.send).toHaveBeenCalledTimes(2);
    expect(streamAt(1).request).toBeNull();
    expect(streamAt(1).recovered).toEqual(run);
    expect(mocks.stop).toHaveBeenCalledOnce();
  });

  it('stops the local stream even when the best-effort server stop fails', async () => {
    mocks.stop.mockRejectedValue(new Error('offline'));
    const controller = new AbortController();
    mocks.send.mockReturnValue(controller);
    const hook = renderHook(() => useAiChat());
    await act(async () => { hook.result.current.handleSelectSession('session'); });
    await act(async () => { hook.result.current.handleStop(); });
    expect(controller.signal.aborted).toBe(true);
    expect(hook.result.current.isStreaming).toBe(false);
    await act(async () => {});
    expect(mocks.error).toHaveBeenCalledWith('common.error');
  });

  it('detaches an unassociated POST for verification and ignores a late identity after stop', async () => {
    const controller = new AbortController();
    mocks.send.mockReturnValue(controller);
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => { hook.result.current.handleSuggestedPrompt('hello'); });
    act(() => { hook.result.current.handleStop(); hook.result.current.handleStop(); });
    expect(mocks.stop).not.toHaveBeenCalled();
    expect(controller.signal.aborted).toBe(true);
    expect(hook.result.current.isStreaming).toBe(false);
    expect(hook.result.current.submitting).toBe(false);
    expect(hook.result.current.submissionPending).toBe(true);
    await act(async () => { streamAt().onRun(run); streamAt().onSnapshot(run); });
    expect(mocks.stop).not.toHaveBeenCalled();
    expect(hook.result.current.submissionPending).toBe(true);
    expect(hook.result.current.currentSessionId).toBeNull();
  });

  it('does not let a late stop acknowledgement replace the new account state', async () => {
    let resolve!: (value: unknown) => void;
    mocks.stop.mockReturnValue(new Promise(done => { resolve = done; }));
    const hook = renderHook(() => useAiChat());
    await act(async () => { hook.result.current.handleSelectSession('session'); });
    act(() => { hook.result.current.handleStop(); });
    act(() => { mocks.epoch++; mocks.listeners.forEach(listener => listener()); });
    await act(async () => resolve({ code: 200 }));
    expect(hook.result.current.messages).toEqual([]);
    expect(hook.result.current.currentSessionId).toBeNull();
  });

  it('discards delayed recovery and stop results on account change', async () => {
    let resolve!: (value: unknown) => void;
    mocks.recovery.mockReturnValue(new Promise(done => { resolve = done; }));
    const hook = renderHook(() => useAiChat());
    act(() => { hook.result.current.handleSelectSession('session'); });
    act(() => { mocks.epoch++; mocks.listeners.forEach(listener => listener()); });
    await act(async () => resolve({ code: 200, data: { sessionId: 'session', messages: [], run } }));
    expect(mocks.send).not.toHaveBeenCalled();
    expect(hook.result.current.messages).toEqual([]);
    expect(hook.result.current.currentSessionId).toBeNull();
  });

  it('keeps identical human and subagent inputs distinct across history, live steers and replay', async () => {
    const content = 'same text';
    const saved = { id: 1, sessionId: 'session', role: 'user', content, createdAt: '2026-11-23T10:00:00' };
    const history = [saved, { ...saved, id: 2, role: 'background' }];
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: history, run } });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const { onEvent, onSnapshot } = streamAt();
    const report: AgentEvent = { type: 'STEER_APPLIED', messageId: 3, messageRole: 'background', content };
    act(() => {
      hook.result.current.addPendingOutgoing(content);
      onEvent(report);
    });
    expect(hook.result.current.pendingMessages).toHaveLength(1);
    const mixed: AgentEvent = { type: 'STEER_ADMITTED', admittedSteers: [
      { messageId: 4, role: 'background', content }, { messageId: 5, role: 'user', content },
    ] };
    act(() => onEvent(mixed));
    expect(hook.result.current.pendingMessages).toEqual([]);
    expect(hook.result.current.messages.map(message => message.role)).toEqual([
      'user', 'background', 'background', 'background', 'user',
    ]);

    const events = sequenced([report, mixed, { ...report, messageId: 6 }]);
    act(() => onSnapshot({ ...run, events, latestSequence: events.length }));
    act(() => onSnapshot({ ...run, oldestSequence: 4, latestSequence: 4, presentationEvents: [
      { ...report, messageId: 2 }, { ...report, messageId: 4 },
      { type: 'STEER_ADMITTED', admittedSteers: [{ messageId: 7, content }, { messageId: 8, role: 'background', content }] },
    ] }));
    expect(hook.result.current.messages.map(({ id, role, content }) => [id, role, content])).toEqual([
      [1, 'user', content], [2, 'background', content], [3, 'background', content], [4, 'background', content],
      [5, 'user', content], [6, 'background', content], [7, 'user', content], [8, 'background', content],
    ]);
    expect(hook.result.current.liveReply.getSnapshot().content).toBe('');
  });

  it('deduplicates a replayed STEER_APPLIED against snapshot history', async () => {
    const steerMessage = { id: 9, sessionId: 'session', role: 'user' as const, content: 'durable steer', createdAt: '' };
    mocks.recovery.mockResolvedValue({ code: 200, data: {
      sessionId: 'session', messages: [steerMessage], run: { ...run, latestSequence: 0 },
    } });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    expect(mocks.send).toHaveBeenCalledOnce();

    act(() => streamAt().onSnapshot({
      ...run, content: '', latestSequence: 1,
      presentationEvents: [{ type: 'STEER_APPLIED', messageId: 9, content: 'durable steer' }],
    }));

    expect(hook.result.current.messages.filter(message => message.id === 9)).toEqual([steerMessage]);
  });

  it('attaches only to a run different from afterRunId and keeps polling otherwise', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    await act(async () => streamAt().complete());
    const sendsAfterRecovery = mocks.send.mock.calls.length;
    expect(sendsAfterRecovery).toBe(1);

    act(() => window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', {
      detail: { sessionId: 'session', afterRunId: 'run' },
    })));
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 250)); });
    expect(mocks.send).toHaveBeenCalledTimes(sendsAfterRecovery);

    const nextRun = { ...run, runId: 'run-2' };
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: [], run: nextRun } });
    act(() => window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', {
      detail: { sessionId: 'session', afterRunId: 'run' },
    })));
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 250)); });

    expect(mocks.send).toHaveBeenCalledTimes(sendsAfterRecovery + 1);
    expect(mocks.send.mock.calls.at(-1)?.[4]).toMatchObject({ runId: 'run-2' });
  });
});
