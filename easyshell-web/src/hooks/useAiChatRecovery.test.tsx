import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, renderHook } from '@testing-library/react';
import { useAiChat } from './useAiChat';
import { getMe } from '../api/auth';
import { saveProcessData } from '../api/ai';
vi.mock('../api/auth', () => ({ getMe: vi.fn().mockResolvedValue({ code: 200, data: { id: 1 } }) }));

const mocks = vi.hoisted(() => ({ epoch: 0, listeners: new Set<() => void>(), recovery: vi.fn(), send: vi.fn(), stop: vi.fn(), error: vi.fn(), agentDefaults: vi.fn() }));
vi.mock('../api/agent', () => ({ getAgentDefaults: mocks.agentDefaults }));
vi.mock('../api/request', () => ({ getSessionEpoch: () => mocks.epoch, subscribeSessionEpoch: (listener: () => void) => {
  mocks.listeners.add(listener); return () => { mocks.listeners.delete(listener); };
} }));
vi.mock('../api/ai', () => ({
  getChatSessions: vi.fn().mockResolvedValue({ code: 200, data: [] }),
  getChatMessages: vi.fn().mockResolvedValue({ code: 200, data: [] }),
  getChatRecovery: mocks.recovery, sendChatRunStream: mocks.send, stopChatRun: mocks.stop,
  sendChatStream: vi.fn(), deleteChatSession: vi.fn(), approveExecution: vi.fn(), rejectExecution: vi.fn(),
  saveProcessData: vi.fn().mockResolvedValue({ code: 200 }), confirmPlan: vi.fn(), rejectPlan: vi.fn(), approveCheckpoint: vi.fn(), rejectCheckpoint: vi.fn(),
}));
vi.mock('../api/cluster', () => ({ getClusterList: vi.fn().mockResolvedValue({ code: 200, data: [] }), getClusterDetail: vi.fn() }));
vi.mock('../api/host', () => ({ getHostList: vi.fn().mockResolvedValue({ code: 200, data: [] }) }));
vi.mock('antd', () => ({ Input: { TextArea: () => null }, theme: { useToken: () => ({ token: {} }) }, message: { error: mocks.error, warning: vi.fn(), success: vi.fn() } }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
const run = { runId: 'run', sessionId: 'session', status: 'RUNNING', oldestSequence: 1, latestSequence: 0,
  content: '', contentTruncated: false, events: [], recoveryScope: 'PROCESS_LOCAL' };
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
  mocks.stop.mockReset().mockResolvedValue({ code: 200 });
  mocks.error.mockReset();
  vi.mocked(saveProcessData).mockClear();
});
afterEach(() => { cleanup(); act(() => { mocks.epoch++; mocks.listeners.forEach(listener => listener()); }); });

describe('chat run hook recovery', () => {
  it('replaces snapshot display rather than appending and recovery completion never writes process data', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('session'));
    expect(mocks.send.mock.calls[0][0]).toBeNull();
    act(() => {
      mocks.send.mock.calls[0][6]({ ...run, content: 'A', presentationEvents: [{ type: 'THINKING', content: 'first' }] });
      mocks.send.mock.calls[0][1]({ type: 'CONTENT', content: 'B' });
      mocks.send.mock.calls[0][6]({ ...run, content: 'ABC', presentationEvents: [{ type: 'THINKING', content: 'rebuilt' }] });
    });
    expect(hook.result.current.streamingContent).toBe('ABC');
    expect(hook.result.current.streamingThinkingLog).toEqual(['rebuilt']);
    await act(async () => mocks.send.mock.calls[0][3]());
    expect(hook.result.current.messages.at(-1)?.content).toBe('ABC');
    expect(saveProcessData).not.toHaveBeenCalled();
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
    act(() => mocks.send.mock.calls[0][2](new Error('UNKNOWN')));
    expect(hook.result.current.selectedTargetIds).toEqual(['host-a']);
    act(() => hook.result.current.setSelectedTargetIds([]));
    act(() => hook.result.current.handleSuggestedPrompt('recover'));
    act(() => {
      mocks.send.mock.calls[1][5](run);
      mocks.send.mock.calls[1][1]({ type: 'SESSION', sessionId: 'session' });
    });
    expect(hook.result.current.selectedTargetIds).toEqual(['host-a']);
    expect(hook.result.current.targetPersistence).toBe('session');
    expect(mocks.send.mock.calls[0][0].targetAgentIds).toEqual(['host-a']);
    act(() => hook.result.current.handleNewChat());
    expect(hook.result.current.targetSelectionMode).toBe('default');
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
    expect(mocks.recovery).toHaveBeenCalledWith('session');
    expect(mocks.send).toHaveBeenCalledOnce();
    expect(mocks.send.mock.calls[0][4]).toEqual(run);
    act(() => mocks.send.mock.calls[0][1]({ type: 'CONTENT', content: 'recovered' }));
    expect(first.result.current.streamingContent).toBe('recovered');
    first.unmount();
    const second = renderHook(() => useAiChat());
    expect(second.result.current.streamingContent).toBe('recovered');
    expect(mocks.send).toHaveBeenCalledOnce();
    expect(mocks.stop).not.toHaveBeenCalled();
    await act(async () => {});
  });

  it('waits for server stop and deduplicates clicks, then ignores late callbacks', async () => {
    let resolve!: (value: unknown) => void;
    mocks.stop.mockReturnValue(new Promise(done => { resolve = done; }));
    const controller = new AbortController();
    mocks.send.mockReturnValue(controller);
    const hook = renderHook(() => useAiChat());
    await act(async () => { hook.result.current.handleSelectSession('session'); });
    act(() => { hook.result.current.handleStop(); hook.result.current.handleStop(); });
    expect(mocks.stop).toHaveBeenCalledExactlyOnceWith('run');
    expect(controller.signal.aborted).toBe(false);
    expect(hook.result.current.isStreaming).toBe(true);
    await act(async () => resolve({ code: 200 }));
    expect(controller.signal.aborted).toBe(true);
    expect(hook.result.current.isStreaming).toBe(false);
    act(() => mocks.send.mock.calls[0][1]({ type: 'CONTENT', content: 'late' }));
    expect(hook.result.current.streamingContent).toBe('');
    expect(hook.result.current.messages.at(-1)?.content).toContain('chat.stopped');
  });

  it('does not duplicate a bound assistant persisted while run finalization is still active', async () => {
    const stored = { id: 42, sessionId: 'session', role: 'assistant', content: 'already persisted', createdAt: '' };
    mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: [stored],
      run: { ...run, assistantMessageId: 42, recoveryScope: 'PERSISTENT' } } });
    const hook = renderHook(() => useAiChat());
    await act(async () => { hook.result.current.handleSelectSession('session'); });
    await act(async () => {
      mocks.send.mock.calls[0][1]({ type: 'CONTENT', content: 'already persisted' });
      mocks.send.mock.calls[0][1]({ type: 'APPROVAL', approvalData: { taskId: 'stale' } });
      mocks.send.mock.calls[0][3]();
    });
    expect(hook.result.current.messages).toEqual([stored]);
    expect(hook.result.current.streamingContent).toBe('');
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

  it('keeps the stream attached when server stop fails', async () => {
    mocks.stop.mockRejectedValue(new Error('offline'));
    const controller = new AbortController();
    mocks.send.mockReturnValue(controller);
    const hook = renderHook(() => useAiChat());
    await act(async () => { hook.result.current.handleSelectSession('session'); });
    await act(async () => { hook.result.current.handleStop(); });
    expect(controller.signal.aborted).toBe(false);
    expect(hook.result.current.isStreaming).toBe(true);
    expect(mocks.error).toHaveBeenCalledWith('common.error');
  });

  it('remembers stop before run creation returns and waits for its server acknowledgement', async () => {
    const controller = new AbortController();
    mocks.send.mockReturnValue(controller);
    const hook = renderHook(() => useAiChat());
    act(() => { hook.result.current.handleSuggestedPrompt('hello'); });
    act(() => { hook.result.current.handleStop(); hook.result.current.handleStop(); });
    expect(mocks.stop).not.toHaveBeenCalled();
    expect(controller.signal.aborted).toBe(false);
    await act(async () => { mocks.send.mock.calls[0][5](run); });
    expect(mocks.stop).toHaveBeenCalledExactlyOnceWith('run');
    expect(controller.signal.aborted).toBe(true);
    expect(hook.result.current.isStreaming).toBe(false);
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
