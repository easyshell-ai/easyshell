import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, renderHook } from '@testing-library/react';
import { useAiChat } from './useAiChat';
import { getMe } from '../api/auth';
import { getChatSessions, saveProcessData } from '../api/ai';
import { ChatSubmissionError, type RecoverableChatRun } from '../api/ai';
import { getChatAttachment, uploadChatAttachment } from '../api/chatAttachments';
import { CHAT_QUEUE_REFRESH_EVENT } from '../pages/ai/chat/queueSendNow';
import { viewerZone } from '../utils/timeZone';
import type { AgentEvent, AiChatAttachment } from '../types';
vi.mock('../api/auth', () => ({ getMe: vi.fn().mockResolvedValue({ code: 200, data: { id: 1 } }) }));

const mocks = vi.hoisted(() => ({
  epoch: 0, listeners: new Set<() => void>(), recovery: vi.fn(), send: vi.fn(), stop: vi.fn(), error: vi.fn(), agentDefaults: vi.fn(),
  decideOperation: vi.fn(), approveExecution: vi.fn(), approveCheckpoint: vi.fn(), confirmPlan: vi.fn(), rejectPlan: vi.fn(),
  resolveSubmission: vi.fn(),
}));
vi.mock('../api/agent', () => ({ getAgentDefaults: mocks.agentDefaults }));
vi.mock('../api/request', () => ({ getSessionEpoch: () => mocks.epoch, subscribeSessionEpoch: (listener: () => void) => {
  mocks.listeners.add(listener); return () => { mocks.listeners.delete(listener); };
} }));
vi.mock('../api/ai', async importOriginal => ({
  ChatSubmissionError: (await importOriginal<typeof import('../api/ai')>()).ChatSubmissionError,
  resolveChatSubmission: mocks.resolveSubmission,
  getChatSessions: vi.fn().mockResolvedValue({ code: 200, data: [] }),
  getChatMessages: vi.fn().mockResolvedValue({ code: 200, data: [] }),
  getChatRecovery: mocks.recovery, sendChatRunStream: mocks.send, stopChatRun: mocks.stop,
  sendChatStream: vi.fn(), deleteChatSession: vi.fn(), approveExecution: mocks.approveExecution, rejectExecution: vi.fn(),
  saveProcessData: vi.fn().mockResolvedValue({ code: 200 }), confirmPlan: mocks.confirmPlan, rejectPlan: mocks.rejectPlan,
  approveCheckpoint: mocks.approveCheckpoint, rejectCheckpoint: vi.fn(), decidePlatformOperation: mocks.decideOperation,
}));
vi.mock('../api/chatAttachments', async importOriginal => ({
  ...await importOriginal<typeof import('../api/chatAttachments')>(), getChatAttachment: vi.fn(), uploadChatAttachment: vi.fn(),
}));
vi.mock('../api/cluster', () => ({ getClusterList: vi.fn().mockResolvedValue({ code: 200, data: [] }), getClusterDetail: vi.fn() }));
vi.mock('../api/host', () => ({ getHostList: vi.fn().mockResolvedValue({ code: 200, data: [] }) }));
vi.mock('antd', () => ({ Input: { TextArea: () => null }, theme: { useToken: () => ({ token: {} }) }, message: { error: mocks.error, warning: vi.fn(), success: vi.fn(), info: vi.fn() } }));
vi.mock('../i18n', () => ({ default: { t: (key: string) => key } }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
const run: RecoverableChatRun = { runId: 'run', sessionId: 'session', status: 'RUNNING', oldestSequence: 1, latestSequence: 0,
  content: '', contentTruncated: false, events: [], recoveryScope: 'PROCESS_LOCAL' };
const sequenced = (events: AgentEvent[]) => events.map((event, index) => ({ sequence: index + 1, event }));
const operation = (operationId: string): AgentEvent => ({ type: 'PLATFORM_OPERATION_CONFIRMATION',
  platformOperationData: { operationId, action: 'ADD_CLUSTER_MEMBERS' } });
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
  vi.mocked(getChatAttachment).mockReset();
  vi.mocked(uploadChatAttachment).mockReset();
  mocks.stop.mockReset().mockResolvedValue({ code: 200 });
  mocks.error.mockReset();
  for (const decide of [mocks.decideOperation, mocks.approveExecution, mocks.approveCheckpoint, mocks.confirmPlan, mocks.rejectPlan]) {
    decide.mockReset().mockResolvedValue({ code: 200 });
  }
  vi.mocked(saveProcessData).mockClear();
});
afterEach(() => { cleanup(); act(() => { mocks.epoch++; mocks.listeners.forEach(listener => listener()); }); });

describe('chat run hook recovery', () => {
  it.each([
    [{ reviewOnly: true }, false],
    [{ securityInvestigation: true }, false],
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
    act(() => hook.result.current.setConnectorId(selection));
    expect(hook.result.current.connectorId).toBe(allowed ? selection : undefined);
  });

  it('adopts a verified Ops fork without copying investigation history or execution targets', async () => {
    const sessionId = 'ops_incident_original';
    const alternate = 'chat_1234567890abcdef';
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId, run: null, messages: [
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
    const [, event, , , , admit] = mocks.send.mock.calls[0];
    act(() => event({ type: 'SESSION', sessionId: alternate }));
    expect(hook.result.current.currentSessionId).toBe(sessionId);
    await act(async () => admit({ ...run, sessionId: alternate }));
    expect(hook.result.current.currentSessionId).toBe(alternate);
    expect(hook.result.current.connectorAllowed).toBe(false);
    expect(hook.result.current.messages.map(row => row.content)).toEqual(['What happened?']);
    expect(hook.result.current.messages[0].sessionId).toBe(alternate);
    expect(hook.result.current.selectedTargetIds).toEqual([]);
    expect(mocks.stop).not.toHaveBeenCalled();
  });

  it('transports an explicitly selected connector and the viewer zone for one admitted composer turn', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => {
      hook.result.current.setConnectorId('manual:9007199254740993');
      hook.result.current.setInputValue('Search the manual');
    });
    act(() => hook.result.current.handleSend());
    expect(mocks.send.mock.calls[0][0]).toMatchObject({ connectorId: 'manual:9007199254740993', viewerZone: viewerZone() });
    act(() => {
      mocks.send.mock.calls[0][1]({ type: 'SESSION', sessionId: run.sessionId });
      mocks.send.mock.calls[0][5](run);
    });
    expect(hook.result.current.connectorId).toBeUndefined();
    await act(async () => mocks.send.mock.calls[0][3]());
    act(() => hook.result.current.setInputValue('Another question'));
    act(() => hook.result.current.handleSend());
    expect(mocks.send.mock.calls[1][0]).not.toHaveProperty('connectorId');
  });

  it('keeps a rejected source with its own draft, never a newer draft or a stale send', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => {
      hook.result.current.setInputValue('Look up the manual');
      hook.result.current.setConnectorId('manual:1');
    });
    const sendOld = hook.result.current.handleSend;
    act(() => hook.result.current.setConnectorId('manual:2'));
    act(() => sendOld());
    expect(mocks.send).not.toHaveBeenCalled();
    act(() => hook.result.current.handleSend());
    expect(mocks.send.mock.calls[0][0]).toMatchObject({ connectorId: 'manual:2' });
    act(() => mocks.send.mock.calls[0][2](new ChatSubmissionError('rejected')));
    expect(hook.result.current.inputValue).toBe('Look up the manual');
    expect(hook.result.current.connectorId).toBe('manual:2');
    act(() => hook.result.current.handleSend());
    act(() => hook.result.current.setInputValue('new draft'));
    act(() => mocks.send.mock.calls[1][2](new ChatSubmissionError('rejected')));
    expect(hook.result.current.inputValue).toBe('new draft');
    expect(hook.result.current.connectorId).toBeUndefined();
  });

  it('does not infer source consent from a matching suggestion or an explicit resource marker', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => {
      hook.result.current.setConnectorId('manual:2');
      hook.result.current.setInputValue('@knowledge:kb_team Search');
    });
    act(() => hook.result.current.handleSend());
    expect(mocks.send).not.toHaveBeenCalled();
    act(() => hook.result.current.setInputValue('Search'));
    act(() => hook.result.current.handleSuggestedPrompt('Search'));
    expect(mocks.send.mock.calls[0][0]).not.toHaveProperty('connectorId');
    expect(hook.result.current.inputValue).toBe('Search');
    expect(hook.result.current.connectorId).toBe('manual:2');
  });

  it('does not carry a connector across chats or send it with tools off', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => hook.result.current.setConnectorId('manual'));
    act(() => hook.result.current.handleNewChat());
    expect(hook.result.current.connectorId).toBeUndefined();
    act(() => {
      hook.result.current.setConnectorId('manual');
      hook.result.current.setEnableTools(false);
      hook.result.current.setInputValue('Hello');
    });
    act(() => hook.result.current.handleSend());
    expect(mocks.send.mock.calls[0][0]).not.toHaveProperty('connectorId');
    expect(mocks.send.mock.calls[0][0]).toMatchObject({ enableTools: false, viewerZone: viewerZone() });
  });

  it('sends a reference as text with the selected PLAN host, never with other resources or disabled tools', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    const text = '@record:ops_plan:9007199254740993 review';
    act(() => {
      hook.result.current.setSelectedTargetIds(['host-a']);
      hook.result.current.setInputValue(text);
      hook.result.current.setConnectorId('manual:4');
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
    expect(mocks.send.mock.calls[0][0]).toMatchObject({
      message: text, executionMode: 'PLAN', enableTools: true, targetAgentIds: ['host-a'],
    });
    expect(mocks.send.mock.calls[0][0]).not.toHaveProperty('connectorId');
    act(() => mocks.send.mock.calls[0][2](new ChatSubmissionError('rejected')));
    expect(hook.result.current.inputValue).toBe(text);
  });

  it('recovers provider reasoning as progress and clears it before the next answer', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const [, onEvent, , , , , onSnapshot] = mocks.send.mock.calls[0];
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

  it('replaces snapshot display rather than appending and recovery completion never writes process data', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    expect(mocks.send.mock.calls[0][0]).toBeNull();
    act(() => {
      mocks.send.mock.calls[0][6]({ ...run, content: 'A', presentationEvents: [{ type: 'THINKING', content: 'first' }] });
      mocks.send.mock.calls[0][1]({ type: 'CONTENT', content: 'B' });
      mocks.send.mock.calls[0][6]({ ...run, content: 'ABC', presentationEvents: [{ type: 'THINKING', content: 'rebuilt' }] });
    });
    expect(hook.result.current.liveReply.getSnapshot().content).toBe('ABC');
    expect(hook.result.current.streamingThinkingLog).toEqual(['rebuilt']);
    await act(async () => mocks.send.mock.calls[0][3]());
    expect(hook.result.current.messages.at(-1)?.content).toBe('ABC');
    expect(saveProcessData).not.toHaveBeenCalled();
  });

  it('lets the user send a follow-up after the recovered run finishes', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    expect(hook.result.current.loadingMessages).toBe(false);
    expect(mocks.send.mock.calls[0][0]).toBeNull();

    await act(async () => mocks.send.mock.calls[0][3]());
    act(() => hook.result.current.setInputValue('Next question'));
    act(() => hook.result.current.handleSend());

    expect(mocks.send).toHaveBeenCalledTimes(2);
    expect(mocks.send.mock.calls[1][0]).toMatchObject({ sessionId: 'session', message: 'Next question' });
    expect(hook.result.current.inputValue).toBe('');
  });

  it('replaces the live body and segments together and appends the next delta to the new prefix', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const [, onEvent, , , , , onSnapshot] = mocks.send.mock.calls[0];
    act(() => {
      onEvent({ type: 'CONTENT', content: 'old text' });
      onEvent({ type: 'TOOL_CALL', toolName: 'delegateTask' });
      onEvent({ type: 'STEP_CHECKPOINT', stepIndex: 1 });
    });
    expect(hook.result.current.streamingHasDelegate).toBe(true);
    const previousCheckpoints = hook.result.current.checkpointSteps;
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
    expect(hook.result.current.checkpointSteps).toEqual(new Set([2]));
    expect(previousCheckpoints).toEqual(new Set([1]));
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
    const [, onEvent, , , , , onSnapshot] = mocks.send.mock.calls[0];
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
      const [, onEvent, , , , , onSnapshot] = mocks.send.mock.calls[0];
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

  it('restores text, tools and platform confirmations in event order after ring eviction', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const [, , , , , , onSnapshot] = mocks.send.mock.calls[0];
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

  it('applies a platform acknowledgement to the originating projection after reset and while off-view', async () => {
    let resolve!: (value: unknown) => void;
    mocks.decideOperation.mockReturnValueOnce(new Promise(done => { resolve = done; }));
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const [, onEvent, , , , , onSnapshot] = mocks.send.mock.calls[0];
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
    act(() => mocks.send.mock.calls[0][1](request));
    act(() => { void hook.result.current.handlePlatformOperation('same-id', 'confirm'); });

    const otherRun = { ...run, sessionId: 'other', runId: 'other-run' };
    mocks.recovery.mockResolvedValueOnce({ code: 200, data: { sessionId: 'other', messages: [], run: otherRun } });
    await act(async () => hook.result.current.handleSelectSession('other'));
    act(() => mocks.send.mock.calls[1][1](request));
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
    const [, onEvent, , , , , onSnapshot] = mocks.send.mock.calls[0];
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

  it.each(['confirm', 'reject'] as const)('keeps server continuation when reset clears a plan before %s returns', async (decision) => {
    let resolve!: (value: unknown) => void;
    const api = decision === 'confirm' ? mocks.confirmPlan : mocks.rejectPlan;
    api.mockReturnValueOnce(new Promise(done => { resolve = done; }));
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const [, onEvent, , , , , onSnapshot] = mocks.send.mock.calls[0];
    act(() => onEvent({ type: 'PLAN_AWAIT_CONFIRMATION', planId: 'plan' }));
    act(() => { void (decision === 'confirm' ? hook.result.current.handleConfirmPlan() : hook.result.current.handleRejectPlan()); });
    expect(api).toHaveBeenCalledExactlyOnceWith('session', 'plan');
    act(() => onSnapshot({ ...run, latestSequence: 2, presentationEvents: [] }));
    expect(hook.result.current.planConfirmationStatus).toBeUndefined();
    const resumed = vi.fn();
    window.addEventListener('easyshell:chat-resumed', resumed, { once: true });
    try {
      await act(async () => resolve({ code: 200, data: { suspended: true, resumedRunId: 'next-run' } }));
      expect(resumed).toHaveBeenCalledOnce();
      expect(resumed.mock.calls[0][0].detail).toEqual({ sessionId: 'session', runId: 'next-run', afterRunId: 'run' });
      expect(hook.result.current.planConfirmationStatus).toBeUndefined();
    } finally { window.removeEventListener('easyshell:chat-resumed', resumed); }
  });

  it('keeps acknowledged risk, checkpoint and plan controls from reopening on replay', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    const [, onEvent, , , , , onSnapshot] = mocks.send.mock.calls[0];
    const requests: AgentEvent[] = [
      { type: 'APPROVAL', approvalData: { taskId: 'risk' } },
      { type: 'STEP_CHECKPOINT', stepIndex: 1 },
      { type: 'PLAN_AWAIT_CONFIRMATION', planId: 'plan' },
    ];
    act(() => requests.forEach(event => onEvent(event)));
    await act(async () => hook.result.current.handleApprove('risk'));
    await act(async () => hook.result.current.handleApproveCheckpoint(1));
    await act(async () => hook.result.current.handleConfirmPlan());
    const events = sequenced(requests);
    act(() => onSnapshot({ ...run, latestSequence: events.length, events, presentationEvents: [] }));
    expect(hook.result.current.pendingApprovals).toMatchObject([{ taskId: 'risk', status: 'approved' }]);
    expect(hook.result.current.checkpointSteps.size).toBe(0);
    expect(hook.result.current.planConfirmationStatus).toBe('confirmed');
    await act(async () => hook.result.current.handleConfirmPlan());
    expect(mocks.confirmPlan).toHaveBeenCalledOnce();
    act(() => onEvent({ type: 'STEP_CHECKPOINT', stepIndex: 2 }));
    expect(hook.result.current.checkpointSteps).toEqual(new Set([2]));
  });

  it('restores FAILED content and error through a GET reader and finishes without a write', async () => {
    const failed = { ...run, status: 'FAILED', content: 'partial', finalized: true, error: 'Quota exceeded', presentationEvents: [] };
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: [], run: failed } });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    expect(mocks.send.mock.calls[0][0]).toBeNull();
    await act(async () => {
      mocks.send.mock.calls[0][5](failed);
      mocks.send.mock.calls[0][6](failed);
      mocks.send.mock.calls[0][3]();
    });
    expect(hook.result.current.messages.at(-1)?.content).toBe('partial\n\n> Quota exceeded');
    expect(mocks.error).toHaveBeenCalledWith('Quota exceeded');
    expect(saveProcessData).not.toHaveBeenCalled();
  });

  it('restores a failed investigation as saved evidence without reconnecting or replaying an error toast', async () => {
    const sessionId = 'ops_incident_timeout-fixture';
    const assistant = { id: 21, sessionId, role: 'assistant', content: 'Collected the probe sample.', createdAt: '2026-12-14T16:00:00' };
    const failed = { ...run, sessionId, status: 'FAILED', finalized: true, assistantMessageId: assistant.id, error: 'MODEL_STREAM_TIMEOUT' };
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId, messages: [assistant], run: failed } });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession(sessionId));
    expect(hook.result.current.messages).toEqual([assistant]);
    expect(hook.result.current.investigationFailure).toBe('MODEL_STREAM_TIMEOUT');
    expect(hook.result.current.loading).toBe(false);
    expect(mocks.send).not.toHaveBeenCalled();
    expect(mocks.error).not.toHaveBeenCalled();
  });
  it('blocks sends until authenticated restoration and removes persistence when switching to once', async () => {
    let resolve!: (value: unknown) => void;
    vi.mocked(getMe).mockReturnValue(new Promise(done => { resolve = done; }) as never);
    sessionStorage.setItem('easyshell-chat-target-preferences', JSON.stringify({ accountId: '1',
      sessions: [{ sessionId: 'saved', ids: [], persistence: 'session' }] }));
    vi.resetModules();
    const { useAiChat: refreshedHook } = await import('./useAiChat');
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'saved', messages: [], run: null } });
    const hook = renderHook(() => refreshedHook());
    await act(async () => hook.result.current.handleSelectSession('saved'));
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    expect(mocks.send).not.toHaveBeenCalled();
    expect(hook.result.current.targetPreferencesLoading).toBe(true);
    await act(async () => resolve({ code: 200, data: { id: 1 } }));
    expect(hook.result.current.targetSelectionMode).toBe('explicit-empty');
    act(() => hook.result.current.setTargetPersistence('once'));
    expect(JSON.parse(sessionStorage.getItem('easyshell-chat-target-preferences')!).sessions).toEqual([]);
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    expect(mocks.send.mock.calls[0][0].targetAgentIds).toEqual([]);
  });

  it.each([null, [], ['retired-host']] as (string[] | null)[])('restores persisted session scope %j after module reset (refresh)', async ids => {
    mocks.recovery.mockImplementation((sessionId: string) => Promise.resolve({ code: 200, data: { sessionId, messages: [], run: null } }));
    const first = renderHook(() => useAiChat());
    await act(async () => first.result.current.handleSelectSession('saved'));
    act(() => {
      if (ids !== null) first.result.current.setSelectedTargetIds(ids);
      if (ids === null) first.result.current.setTargetPersistence('session');
    });
    const stored = JSON.parse(sessionStorage.getItem('easyshell-chat-target-preferences')!);
    expect(stored).toEqual({ accountId: '1', sessions: [{ sessionId: 'saved', ids, persistence: 'session' }] });
    first.unmount();
    vi.resetModules();
    const { useAiChat: refreshedHook } = await import('./useAiChat');
    const second = renderHook(() => refreshedHook());
    await act(async () => second.result.current.handleSelectSession('saved'));
    expect(second.result.current.targetPersistence).toBe('session');
    expect(second.result.current.targetSelectionMode).toBe(ids === null ? 'default' : ids.length ? 'selected' : 'explicit-empty');
    act(() => second.result.current.handleSuggestedPrompt('inspect'));
    expect(mocks.send.mock.calls[0][0].targetAgentIds).toEqual(ids ?? undefined);
    act(() => second.result.current.handleNewChat());
    expect(second.result.current.targetSelectionMode).toBe('default');
    expect(second.result.current.targetPersistence).toBe('once');
  });

  it.each(['corrupt', 'wrong-account', 'once'])('ignores %s stored preferences after refresh', async kind => {
    sessionStorage.setItem('easyshell-chat-target-preferences', kind === 'corrupt' ? '{broken' : JSON.stringify({
      accountId: kind === 'wrong-account' ? 'other' : '1',
      sessions: [{ sessionId: 'saved', ids: ['host'], persistence: kind === 'once' ? 'once' : 'session' }],
    }));
    vi.resetModules();
    const { useAiChat: refreshedHook } = await import('./useAiChat');
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'saved', messages: [], run: null } });
    const hook = renderHook(() => refreshedHook());
    await act(async () => hook.result.current.handleSelectSession('saved'));
    expect(hook.result.current.targetSelectionMode).toBe('default');
    expect(hook.result.current.targetPersistence).toBe('once');
    act(() => { hook.result.current.setSelectedTargetIds([]); hook.result.current.setTargetPersistence('session'); });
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
    const submitted = mocks.send.mock.calls[0][0];
    expect(submitted.targetAgentIds).toEqual(ids ?? undefined);
    expect(hook.result.current.targetSelectionMode).toBe(ids === null ? 'default' : ids.length ? 'selected' : 'explicit-empty');
    act(() => {
      mocks.send.mock.calls[0][5](run);
      mocks.send.mock.calls[0][1]({ type: 'SESSION', sessionId: 'session' });
    });
    expect(hook.result.current.targetSelectionMode).toBe(ids === null ? 'default' : ids.length ? 'selected' : 'explicit-empty');
    expect(submitted.targetAgentIds).toEqual(ids ?? undefined);
  });

  it('isolates saved conversation scopes, restores them on remount and resets a new draft', async () => {
    mocks.recovery.mockImplementation((sessionId: string) => Promise.resolve({ code: 200, data: { sessionId, messages: [], run: null } }));
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('a'));
    act(() => { hook.result.current.setSelectedTargetIds(['host-a']); hook.result.current.setTargetPersistence('session'); });
    await act(async () => hook.result.current.handleSelectSession('b'));
    expect(hook.result.current.targetSelectionMode).toBe('default');
    act(() => hook.result.current.setSelectedTargetIds([]));
    await act(async () => hook.result.current.handleSelectSession('a'));
    expect(hook.result.current.selectedTargetIds).toEqual(['host-a']);
    expect(hook.result.current.targetPersistence).toBe('session');
    hook.unmount();
    const next = renderHook(() => useAiChat());
    await act(async () => next.result.current.handleSelectSession('b'));
    expect(next.result.current.targetSelectionMode).toBe('explicit-empty');
    act(() => next.result.current.resetTargetSelection());
    expect(next.result.current.targetSelectionMode).toBe('default');
    act(() => next.result.current.handleNewChat());
    expect(next.result.current.targetPersistence).toBe('once');
  });

  it('retains session selections after acceptance and preserves changed scopes during lost-response recovery', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => { hook.result.current.setSelectedTargetIds(['host-a']); hook.result.current.setTargetPersistence('session'); });
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    act(() => mocks.send.mock.calls[0][2](new ChatSubmissionError('unresolved')));
    expect(hook.result.current.selectedTargetIds).toEqual(['host-a']);
    act(() => hook.result.current.setSelectedTargetIds([]));
    act(() => hook.result.current.handleSuggestedPrompt('recover'));
    expect(mocks.send).toHaveBeenCalledOnce();
    mocks.resolveSubmission.mockResolvedValue(run);
    await act(async () => hook.result.current.handleResolveSubmission());
    expect(mocks.send.mock.calls[1][0]).toBeNull();
    expect(hook.result.current.selectedTargetIds).toEqual(['host-a']);
    expect(hook.result.current.targetPersistence).toBe('session');
    expect(mocks.send.mock.calls[0][0].targetAgentIds).toEqual(['host-a']);
    act(() => hook.result.current.handleNewChat());
    expect(hook.result.current.targetSelectionMode).toBe('default');
  });

  it('leaves expired unknown only on explicit retirement and restores the composer without sending', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => hook.result.current.setInputValue('  preserved draft  '));
    act(() => hook.result.current.setConnectorId('manual:3'));
    act(() => hook.result.current.handleSend());
    act(() => mocks.send.mock.calls[0][2](new ChatSubmissionError('unresolved', undefined, true)));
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
    expect(hook.result.current.submissionPending).toBe(false);
    expect(mocks.send).toHaveBeenCalledOnce();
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
    const { attachmentIds } = mocks.send.mock.calls[0][0];
    expect(attachmentIds).toEqual([`reuse:${file.id}`]);
    act(() => mocks.send.mock.calls[0][2](new ChatSubmissionError('unresolved')));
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
    expect(mocks.send.mock.calls[1][0]).toMatchObject({ message: 'Review these notes', attachmentIds: [`reuse:${file.id}`] });
    expect(uploadChatAttachment).not.toHaveBeenCalled();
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
    expect(mocks.send.mock.calls[0][0]).toMatchObject({ sessionId: 'session', attachmentIds: ['current', 'free'] });
  });

  it('clears the composer immediately, restores rejected text, and preserves a newer draft', async () => {
    vi.mocked(uploadChatAttachment).mockResolvedValue({ code: 200, data: {
      id: 'opaque-id', name: 'notes.txt', parseStatus: 'TEXT_EXTRACTED',
    } } as never);
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleAddAttachments([new File(['notes'], 'notes.txt')]));
    act(() => hook.result.current.setInputValue('  first draft  '));
    act(() => hook.result.current.handleSend());
    expect(hook.result.current.inputValue).toBe('');
    expect(hook.result.current.attachments).toHaveLength(1);
    act(() => mocks.send.mock.calls[0][2](new ChatSubmissionError('rejected', 'Attachment not admitted')));
    expect(hook.result.current.inputValue).toBe('  first draft  ');
    expect(hook.result.current.attachments).toHaveLength(1);
    expect(hook.result.current.messages).toEqual([]);
    act(() => hook.result.current.handleSend());
    expect(mocks.send.mock.calls[1][0]).toMatchObject({ message: 'first draft', attachmentIds: ['opaque-id'] });
    act(() => hook.result.current.setInputValue('new follow-up draft'));
    act(() => {
      mocks.send.mock.calls[1][1]({ type: 'SESSION', sessionId: run.sessionId });
      mocks.send.mock.calls[1][5](run);
    });
    expect(hook.result.current.inputValue).toBe('new follow-up draft');
    expect(hook.result.current.attachments).toEqual([]);
  });

  it('loads the actual default and all slot labels, leaving an unselected send to the server default', async () => {
    const hook = renderHook(() => useAiChat());
    expect(hook.result.current.agentSettingsStatus).toBe('loading');
    expect(hook.result.current.agentKey).toBeUndefined();
    await act(async () => {});
    expect(hook.result.current.agentSettingsStatus).toBe('ready');
    expect(hook.result.current.agentKey).toBe('operations');
    expect(hook.result.current.agentOptions).toEqual([
      { value: 'expert', label: '专家甲', isDefault: false },
      { value: 'operations', label: '运维乙', isDefault: true },
      { value: 'security', label: '安全丙', isDefault: false },
    ]);
    act(() => hook.result.current.handleSuggestedPrompt('hello'));
    expect(mocks.send.mock.calls[0][0]).not.toHaveProperty('agentKey');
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
    expect(mocks.send.mock.calls[0][0].agentKey).toBe('expert');
  });

  it.each(['network', 'business', 'invalid'])('keeps failed %s defaults explicitly unavailable', async kind => {
    if (kind === 'network') mocks.agentDefaults.mockRejectedValue(new Error('offline'));
    else mocks.agentDefaults.mockResolvedValue({ code: kind === 'business' ? 500 : 200, data: { slots: [], defaultAgentKey: 'expert' } });
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    expect(hook.result.current.agentSettingsStatus).toBe('error');
    expect(hook.result.current.agentOptions).toEqual([]);
    expect(hook.result.current.agentKey).toBeUndefined();
    expect(hook.result.current.defaultAgentKey).toBeUndefined();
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
    expect(hook.result.current.agentSettingsStatus).toBe('ready');
    expect(hook.result.current.agentKey).toBe('operations');
  });

  it('restores a selected URL session through the recovery API and retains the module stream on remount', async () => {
    const first = renderHook(() => useAiChat());
    await act(async () => { first.result.current.handleSelectSession('session'); });
    expect(mocks.recovery).toHaveBeenCalledWith('session', 50);
    expect(mocks.send).toHaveBeenCalledOnce();
    expect(mocks.send.mock.calls[0][4]).toEqual(run);
    act(() => mocks.send.mock.calls[0][1]({ type: 'CONTENT', content: 'recovered' }));
    expect(first.result.current.liveReply.getSnapshot().content).toBe('recovered');
    first.unmount();
    const second = renderHook(() => useAiChat());
    expect(second.result.current.liveReply.getSnapshot().content).toBe('recovered');
    expect(mocks.send).toHaveBeenCalledOnce();
    expect(mocks.stop).not.toHaveBeenCalled();
    await act(async () => {});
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
    await act(async () => resolve({ code: 200 }));
    act(() => mocks.send.mock.calls[0][1]({ type: 'CONTENT', content: 'late' }));
    expect(hook.result.current.liveReply.getSnapshot().content).toBe('');
    expect(hook.result.current.messages.at(-1)?.content).toContain('chat.stopped');
  });

  it('does not duplicate a bound assistant persisted while run finalization is still active', async () => {
    const stored = { id: 42, sessionId: 'session', role: 'assistant', content: 'already persisted', createdAt: '' };
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: [stored],
      run: { ...run, assistantMessageId: 42, recoveryScope: 'PERSISTENT' } } });
    const hook = renderHook(() => useAiChat());
    await act(async () => { hook.result.current.handleSelectSession('session'); });
    const events = sequenced([{ type: 'CONTENT', content: stored.content }, operation('stale-op')]);
    act(() => mocks.send.mock.calls[0][6]({ ...run, assistantMessageId: 42, content: stored.content,
      latestSequence: events.length, events, presentationEvents: [],
    }));
    expect(hook.result.current.pendingPlatformOperations).toEqual([]);
    expect(hook.result.current.liveReply.getSnapshot().content).toBe('');
    await act(async () => {
      mocks.send.mock.calls[0][1]({ type: 'CONTENT', content: 'already persisted' });
      mocks.send.mock.calls[0][1]({ type: 'APPROVAL', approvalData: { taskId: 'stale' } });
      mocks.send.mock.calls[0][3]();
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
    expect(hook.result.current.messages[0].content).toBe(bound ? 'partial' : 'partial\n\n> workspace.streamInterrupted');
    expect(mocks.error).toHaveBeenCalledWith('workspace.streamInterrupted');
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

  it('closes locally first and still sends the server stop when the run id arrives later', async () => {
    const controller = new AbortController();
    mocks.send.mockReturnValue(controller);
    const hook = renderHook(() => useAiChat());
    act(() => { hook.result.current.handleSuggestedPrompt('hello'); });
    act(() => { hook.result.current.handleStop(); hook.result.current.handleStop(); });
    expect(mocks.stop).not.toHaveBeenCalled();
    expect(controller.signal.aborted).toBe(true);
    expect(hook.result.current.isStreaming).toBe(false);
    await act(async () => { mocks.send.mock.calls[0][6](run); });
    expect(mocks.stop).toHaveBeenCalledExactlyOnceWith('run');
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

  it('deduplicates a replayed STEER_APPLIED against snapshot history', async () => {
    const steerMessage = { id: 9, sessionId: 'session', role: 'user' as const, content: 'durable steer', createdAt: '' };
    mocks.recovery.mockResolvedValue({ code: 200, data: {
      sessionId: 'session', messages: [steerMessage], run: { ...run, latestSequence: 0 },
    } });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    expect(mocks.send).toHaveBeenCalledOnce();

    act(() => mocks.send.mock.calls[0][6]({
      ...run, content: '', latestSequence: 1,
      presentationEvents: [{ type: 'STEER_APPLIED', messageId: 9, content: 'durable steer' }],
    }));

    expect(hook.result.current.messages.filter(message => message.id === 9)).toEqual([steerMessage]);
  });

  it('attaches only to a run different from afterRunId and keeps polling otherwise', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    await act(async () => mocks.send.mock.calls[0][3]());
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
