import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, renderHook } from '@testing-library/react';
import { useAiChat } from './useAiChat';
import { clearChatDrafts, readChatDraft, writeChatDraft } from '../utils/chatDraft';
import { CHAT_QUEUE_REFRESH_EVENT } from '../pages/ai/chat/queueSendNow';
vi.mock('./useChatAccount', () => ({ useChatAccount: () => '1' }));
import { getHostList } from '../api/host';
import { getChatClusterTargets } from '../api/cluster';
import { uploadChatAttachment } from '../api/chatAttachments';
vi.mock('../api/chatAttachments', async importOriginal => ({
  ...await importOriginal<typeof import('../api/chatAttachments')>(), uploadChatAttachment: vi.fn(),
}));

const mocks = vi.hoisted(() => ({
  epoch: 0,
  listeners: new Set<() => void>(),
  send: vi.fn(), steer: vi.fn(), messages: vi.fn(), save: vi.fn(), sessions: vi.fn(), deleteSession: vi.fn(),
  approve: vi.fn(), reject: vi.fn(), decidePlatformOperation: vi.fn(), warning: vi.fn(), error: vi.fn(), success: vi.fn(),
  t: (key: string) => key,
}));
vi.mock('../api/request', () => ({
  getSessionEpoch: () => mocks.epoch,
  subscribeSessionEpoch: (listener: () => void) => {
    mocks.listeners.add(listener);
    return () => { mocks.listeners.delete(listener); };
  },
}));
vi.mock('../api/ai', () => ({
  getChatSessions: mocks.sessions,
  getChatMessagesPage: async (sessionId: string) => {
    const { code, data } = await mocks.messages(sessionId);
    return { code, data: { items: data, revision: 0, hasMore: false, nextBeforeId: null } };
  },
  saveProcessData: mocks.save, sendChatStream: mocks.send,
  steerChat: mocks.steer,
  deleteChatSession: mocks.deleteSession, approveExecution: mocks.approve, rejectExecution: mocks.reject,
  decidePlatformOperation: mocks.decidePlatformOperation,
}));
vi.mock('../api/cluster', () => ({ getChatClusterTargets: vi.fn() }));
vi.mock('../api/host', () => ({ getHostList: vi.fn().mockResolvedValue({ code: 200, data: [] }) }));
vi.mock('antd', () => ({ Input: { TextArea: () => null }, theme: { useToken: () => ({ token: {} }) }, message: { error: mocks.error, success: mocks.success, warning: mocks.warning } }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: mocks.t }) }));

function changeEpoch() {
  mocks.epoch++;
  mocks.listeners.forEach(listener => listener());
}

beforeEach(() => {
  clearChatDrafts();
  vi.mocked(getHostList).mockReset().mockResolvedValue({ code: 200, data: [] } as never);
  vi.mocked(getChatClusterTargets).mockReset().mockResolvedValue({ code: 200, data: [] } as never);
  mocks.send.mockReset();
  mocks.steer.mockReset();
  vi.mocked(uploadChatAttachment).mockReset();
  mocks.warning.mockReset();
  mocks.error.mockReset();
  mocks.success.mockReset();
  mocks.t = (key: string) => key;
  mocks.sessions.mockReset().mockResolvedValue({ code: 200, data: [] });
  mocks.deleteSession.mockReset().mockResolvedValue({ code: 200 });
  mocks.messages.mockReset().mockResolvedValue({ code: 200, data: [] });
  mocks.save.mockReset().mockResolvedValue({ code: 200 });
  for (const mock of [mocks.approve, mocks.reject, mocks.decidePlatformOperation]) mock.mockReset().mockResolvedValue({ code: 200 });
});

describe('submitted setup discovery', () => {
  const origin = { id: 'origin', title: 'Source', workspaceClusterId: 7 };
  const setup = { id: 'setup_opaque-1', title: 'Server setup', workspaceClusterId: 12 };
  const list = (...data: unknown[]) => ({ code: 200, data });
  const advance = async (ms: number) => { await act(async () => { await vi.advanceTimersByTimeAsync(ms); }); };

  beforeEach(() => {
    vi.useFakeTimers();
    mocks.sessions.mockResolvedValue(list(origin));
  });
  afterEach(() => { vi.useRealTimers(); });

  it('adds only the confirmed setup once, retaining the selected project, transcript and draft', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    await act(async () => { hook.result.current.handleSelectSession(origin.id); });
    act(() => { hook.result.current.setInputValue('unsent'); });
    const view = hook.result.current.chatView;
    const signal = hook.result.current.discoverSetup;
    mocks.sessions.mockResolvedValue(list({ id: 'later-setup' }, setup, setup));
    await act(async () => {
      signal(setup.id, mocks.epoch);
      signal(setup.id, mocks.epoch);
    });
    expect(hook.result.current.sessions).toEqual([setup, origin]);
    expect(hook.result.current).toMatchObject({ currentSessionId: origin.id, activeWorkspaceClusterId: 7,
      inputValue: 'unsent', chatView: view, loadingSessions: false });
    expect(mocks.messages).toHaveBeenCalledTimes(1);
    act(() => signal(setup.id, mocks.epoch));
    await advance(60_000);
    expect(mocks.sessions).toHaveBeenCalledTimes(2);
    expect(mocks.send).not.toHaveBeenCalled();
  });

  it('waits through the first 404 and 20 seconds of list lag without substituting a later setup', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    mocks.sessions.mockResolvedValueOnce({ code: 404 }).mockResolvedValue(list({ id: 'later-setup' }));
    await act(async () => hook.result.current.discoverSetup(setup.id, mocks.epoch));
    await advance(19_999);
    expect(hook.result.current.sessions).toEqual([origin]);
    mocks.sessions.mockResolvedValue(list(setup));
    await advance(1);
    expect(hook.result.current.sessions).toEqual([setup, origin]);
    const reads = mocks.sessions.mock.calls.length;
    await advance(60_000);
    expect(mocks.sessions).toHaveBeenCalledTimes(reads);
    expect(hook.result.current.currentSessionId).toBeNull();
  });

  it('bounds reads even with repeated receipt notifications and rediscovers after re-entry', async () => {
    const first = renderHook(() => useAiChat());
    await act(async () => {});
    mocks.sessions.mockRejectedValueOnce({ response: { status: 404 } });
    for (let i = 0; i < 16; i++) {
      await act(async () => first.result.current.discoverSetup(setup.id, mocks.epoch));
      await advance(5000);
    }
    expect(mocks.sessions).toHaveBeenCalledTimes(7);
    expect(first.result.current.sessions).toEqual([origin]);
    first.unmount();
    mocks.sessions.mockResolvedValue(list(setup, setup, origin));
    const second = renderHook(() => useAiChat());
    await act(async () => {});
    await act(async () => second.result.current.discoverSetup(setup.id, mocks.epoch));
    expect(second.result.current.sessions).toEqual([setup, origin]);
    expect(mocks.sessions).toHaveBeenCalledTimes(8);
  });

  it('keeps the newest list when the initial response arrives after discovery', async () => {
    let finish!: (value: unknown) => void;
    mocks.sessions.mockReturnValueOnce(new Promise(resolve => { finish = resolve; })).mockResolvedValue(list(setup, origin));
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.discoverSetup(setup.id, mocks.epoch));
    await act(async () => finish(list({ id: 'stale' })));
    expect(hook.result.current.sessions).toEqual([setup, origin]);
    expect(hook.result.current.loadingSessions).toBe(false);
  });

  it('coalesces concurrent setups and lets a newer ordinary list settle both retries', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    const other = { id: 'other-setup' };
    let finish!: (value: unknown) => void;
    mocks.sessions.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }))
      .mockResolvedValue(list(setup, other, origin));
    act(() => {
      hook.result.current.discoverSetup(setup.id, mocks.epoch);
      hook.result.current.discoverSetup(other.id, mocks.epoch);
    });
    expect(mocks.sessions).toHaveBeenCalledTimes(2);
    await act(async () => hook.result.current.handleDeleteSession('unrelated'));
    await act(async () => finish(list({ ...setup, title: 'stale' })));
    await advance(60_000);
    expect(hook.result.current.sessions).toEqual([setup, other, origin]);
    expect(mocks.sessions).toHaveBeenCalledTimes(3);
  });

  it('ignores deleted targets even in a stale discovery and a later server list', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    let finish!: (value: unknown) => void;
    mocks.sessions.mockReturnValueOnce(new Promise(resolve => { finish = resolve; })).mockResolvedValue(list(setup, origin));
    act(() => hook.result.current.discoverSetup(setup.id, mocks.epoch));
    await act(async () => hook.result.current.handleDeleteSession(setup.id));
    await act(async () => finish(list(setup)));
    act(() => hook.result.current.discoverSetup(setup.id, mocks.epoch));
    await advance(60_000);
    expect(hook.result.current.sessions).toEqual([origin]);
    expect(mocks.sessions).toHaveBeenCalledTimes(3);
  });

  it('rejects invalid IDs, old actors and old responses, and cancels unmounted retries', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    const old = hook.result.current.discoverSetup;
    const epoch = mocks.epoch;
    let finish!: (value: unknown) => void;
    mocks.sessions.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
    act(() => {
      old('../bad', epoch);
      old(setup.id, epoch);
      changeEpoch();
    });
    await act(async () => finish(list(setup)));
    act(() => {
      old(setup.id, epoch);
      hook.result.current.discoverSetup(setup.id, epoch);
    });
    expect(hook.result.current.sessions).toEqual([origin]);
    expect(mocks.sessions).toHaveBeenCalledTimes(3);
    await act(async () => hook.result.current.discoverSetup(setup.id, mocks.epoch));
    hook.unmount();
    await advance(60_000);
    expect(mocks.sessions).toHaveBeenCalledTimes(4);
  });

  it('stops discovery on explicit refusal even when the transport status looks temporary', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    mocks.sessions.mockRejectedValueOnce({ response: { status: 503, data: { code: 403 } } });
    await act(async () => hook.result.current.discoverSetup(setup.id, mocks.epoch));
    await advance(60_000);
    expect(mocks.sessions).toHaveBeenCalledTimes(2);
    expect(hook.result.current.sessions).toEqual([origin]);
  });
});

describe('workspace membership', () => {
  it('sends the selected workspace on a new root and clears it across accounts', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [{ id: 'h' }] } as never);
    vi.mocked(getChatClusterTargets).mockResolvedValue({ code: 200, data: [
      { id: 42, name: 'Production', membershipRevision: 1, agentIds: ['h'] },
    ] } as never);
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => hook.result.current.setActiveWorkspaceClusterId(42));
    expect(mocks.send).not.toHaveBeenCalled();
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    expect(mocks.send.mock.calls[0][0]).toMatchObject({ workspaceClusterId: 42, message: 'inspect' });
    expect(mocks.send.mock.calls[0][0].targetAgentIds).toBeUndefined();
    act(changeEpoch);
    expect(hook.result.current.activeWorkspaceClusterId).toBeNull();
  });

  it('restores true server membership and resets a new draft to global', async () => {
    mocks.sessions.mockResolvedValue({ code: 200, data: [
      { id: 'bound', workspaceClusterId: 42 }, { id: 'legacy', workspaceClusterId: null },
    ] });
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    await act(async () => hook.result.current.handleSelectSession('bound'));
    expect(hook.result.current.activeWorkspaceClusterId).toBe(42);
    act(() => hook.result.current.handleNewChat());
    expect(hook.result.current.activeWorkspaceClusterId).toBeNull();
    await act(async () => hook.result.current.handleSelectSession('legacy'));
    expect(hook.result.current.activeWorkspaceClusterId).toBeNull();
  });

  it.each(['new', 'restored'])('sends an explicitly empty target list for a %s empty workspace', async mode => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [{ id: 'outside' }] } as never);
    vi.mocked(getChatClusterTargets).mockResolvedValue({ code: 200, data: [
      { id: 42, name: 'Empty', membershipRevision: 1, agentIds: [] },
    ] } as never);
    mocks.sessions.mockResolvedValue({ code: 200, data: [{ id: 'bound', workspaceClusterId: 42 }] });
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    expect(hook.result.current.targetTreeData[0]).toMatchObject({ value: 'cluster_42', children: [] });
    const staleSend = hook.result.current.handleSuggestedPrompt;
    if (mode === 'new') act(() => hook.result.current.setActiveWorkspaceClusterId(42));
    else await act(async () => hook.result.current.handleSelectSession('bound'));
    act(() => staleSend('stale'));
    expect(mocks.send).not.toHaveBeenCalled();
    act(() => hook.result.current.setInputValue('inspect'));
    act(() => hook.result.current.handleSend());
    expect(mocks.send).toHaveBeenCalledOnce();
    const request = mocks.send.mock.calls[0][0];
    expect(request).toMatchObject({ message: 'inspect', targetAgentIds: [] });
    if (mode === 'new') expect(request.workspaceClusterId).toBe(42);
    else {
      expect(request.sessionId).toBe('bound');
      expect(request).not.toHaveProperty('workspaceClusterId');
    }
  });

  it.each([
    ['missing workspace', []],
    ['missing membership', [{ id: 42, name: 'Unknown', membershipRevision: 1 }]],
    ['invalid revision', [{ id: 42, name: 'Unknown', membershipRevision: 0, agentIds: [] }]],
    ['missing host', [{ id: 42, name: 'Unknown', membershipRevision: 1, agentIds: ['missing'] }]],
  ] as const)('blocks an explicit empty selection with %s', async (_reason, data) => {
    vi.mocked(getChatClusterTargets).mockResolvedValue({ code: 200, data } as never);
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => hook.result.current.setActiveWorkspaceClusterId(42));
    act(() => hook.result.current.setSelectedTargetIds([]));
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    expect(mocks.send).not.toHaveBeenCalled();
  });

  it.each([{ agentIds: [] }, { agentIds: ['member'] }])('rejects a stale but globally visible host with members $agentIds', async ({ agentIds }) => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [{ id: 'member' }, { id: 'removed' }] } as never);
    vi.mocked(getChatClusterTargets).mockResolvedValue({ code: 200, data: [
      { id: 42, name: 'Production', membershipRevision: 2, agentIds },
    ] } as never);
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => hook.result.current.setActiveWorkspaceClusterId(42));
    act(() => hook.result.current.setSelectedTargetIds(['removed']));
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    expect(mocks.send).not.toHaveBeenCalled();
    act(() => hook.result.current.setSelectedTargetIds([]));
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    expect(mocks.send.mock.calls[0][0]).toMatchObject({ workspaceClusterId: 42, targetAgentIds: [] });
  });

  it('blocks duplicate or missing selected hosts without turning them into a default scope', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [{ id: 'h' }] } as never);
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    for (const ids of [['h', 'h'], ['h', 'missing']]) {
      act(() => hook.result.current.setSelectedTargetIds(ids));
      act(() => hook.result.current.handleSuggestedPrompt('inspect'));
      expect(hook.result.current.selectedTargetIds).toEqual(ids);
      expect(mocks.send).not.toHaveBeenCalled();
    }
    mocks.send.mockReturnValue(new AbortController());
    act(() => hook.result.current.setSelectedTargetIds([]));
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    expect(mocks.send.mock.calls[0][0].targetAgentIds).toEqual([]);
  });
});

describe('composer draft', () => {
  it('only withdraws the original transient edit even if the user retypes identical text', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    let discard!: () => void;
    act(() => { discard = hook.result.current.setTransientInputValue('starter'); });
    act(discard);
    expect(hook.result.current.inputValue).toBe('');
    act(() => { discard = hook.result.current.setTransientInputValue('starter'); });
    act(() => { hook.result.current.setInputValue(''); hook.result.current.setInputValue('starter'); });
    act(discard);
    expect(hook.result.current.inputValue).toBe('starter');
  });

  it('does not restore a transient host investigation or edits to it without the target', async () => {
    const first = renderHook(() => useAiChat());
    act(() => first.result.current.setTransientInputValue('Investigate the selected host'));
    act(() => first.result.current.setInputValue('Investigate the selected host, including containers'));
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 300)); });
    expect(readChatDraft('1', null)).toBeNull();
    first.unmount();
    const second = renderHook(() => useAiChat());
    expect(second.result.current.inputValue).toBe('');
  });

  it('restores and persists an unsent draft across a reload', async () => {
    writeChatDraft('1', null, 'unsent text');
    const first = renderHook(() => useAiChat());
    await act(async () => {});
    expect(first.result.current.inputValue).toBe('unsent text');

    act(() => first.result.current.setInputValue('edited draft'));
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 300)); });
    expect(readChatDraft('1', null)?.value).toBe('edited draft');

    first.unmount();
    const second = renderHook(() => useAiChat());
    await act(async () => {});
    expect(second.result.current.inputValue).toBe('edited draft');
  });
});

describe('chat attachments', () => {
  it('shows stream errors directly without a missing translation key prefix', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => hook.result.current.handleSuggestedPrompt('hello'));
    act(() => mocks.send.mock.calls[0][2](new Error('Connection interrupted')));
    expect(mocks.error).toHaveBeenCalledWith('Connection interrupted');
    expect(mocks.error.mock.calls.flat().join(' ')).not.toContain('chat.streamError');
  });
  it('uploads attachments on HTTP without randomUUID using secure distinct local keys', async () => {
    const getRandomValues = vi.fn(crypto.getRandomValues.bind(crypto));
    vi.stubGlobal('crypto', { getRandomValues });
    try {
      vi.mocked(uploadChatAttachment).mockImplementation(async file => ({ code: 200, message: '', data: {
        id: `uploaded-${file.name}`, name: file.name, sizeBytes: file.size, mediaType: 'text/plain',
        messageId: null, sessionId: null, createdAt: '', parseStatus: 'TEXT_EXTRACTED',
      } }));
      const hook = renderHook(() => useAiChat());
      await act(async () => {});
      await act(async () => hook.result.current.handleAddAttachments([new File(['a'], 'a.txt'), new File(['b'], 'b.txt')]));
      expect(uploadChatAttachment).toHaveBeenCalledTimes(2);
      expect(hook.result.current.attachments.every(item => item.status === 'ready')).toBe(true);
      expect(new Set(hook.result.current.attachments.map(item => item.key)).size).toBe(2);
      expect(getRandomValues).toHaveBeenCalledTimes(2);
    } finally { vi.unstubAllGlobals(); }
  });
  const attachment = { id: 'opaque-id', name: 'server.log', mediaType: 'text/plain', sizeBytes: 3,
    sessionId: null, messageId: null, parseStatus: 'TEXT_EXTRACTED', text: 'log', truncated: false, createdAt: '' };
  it('marks reused originals only on the wire and rejects stale or duplicate selections', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    const select = hook.result.current.handleReuseAttachments;
    const original = { ...attachment, inUse: true };
    act(() => select([original]));
    act(() => select([original]));
    expect(hook.result.current.attachments).toHaveLength(1);
    expect(hook.result.current.attachments[0].attachment?.id).toBe(original.id);
    act(() => hook.result.current.handleNewChat());
    act(() => select([original]));
    expect(hook.result.current.attachments).toEqual([]);
    act(() => hook.result.current.handleReuseAttachments([original]));
    act(() => hook.result.current.setInputValue('Review the log'));
    act(() => hook.result.current.handleSend());
    expect(mocks.send.mock.calls[0][0].attachmentIds).toEqual(['reuse:opaque-id']);
    expect(hook.result.current.messages[0].attachments?.[0].id).toBe('opaque-id');
    expect(uploadChatAttachment).not.toHaveBeenCalled();
  });

  it('blocks sends while uploading, then sends only opaque ids and clears the draft', async () => {
    let resolve!: (value: unknown) => void;
    vi.mocked(uploadChatAttachment).mockReturnValue(new Promise(done => { resolve = done; }) as never);
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => hook.result.current.handleAddAttachments([new File(['log'], 'server.log', { type: 'text/plain' })]));
    act(() => hook.result.current.handleSuggestedPrompt('review logs'));
    expect(mocks.send).not.toHaveBeenCalled();
    expect(hook.result.current.attachmentsUploading).toBe(true);
    await act(async () => resolve({ code: 200, data: attachment }));
    act(() => hook.result.current.handleSuggestedPrompt('review logs'));
    expect(mocks.send.mock.calls[0][0]).toMatchObject({ message: 'review logs', attachmentIds: ['opaque-id'] });
    expect(mocks.send.mock.calls[0][0]).not.toHaveProperty('attachments');
    expect(hook.result.current.messages[0].attachments).toEqual([attachment]);
    expect(hook.result.current.attachments).toEqual([]);
  });

  it.each(['session', 'epoch', 'remove'] as const)('discards late upload results after %s changes', async change => {
    let resolve!: (value: unknown) => void;
    vi.mocked(uploadChatAttachment).mockReturnValue(new Promise(done => { resolve = done; }) as never);
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => hook.result.current.handleAddAttachments([new File(['log'], 'server.log')]));
    const key = hook.result.current.attachments[0].key;
    await act(async () => {
      if (change === 'session') hook.result.current.handleSelectSession('next');
      if (change === 'epoch') changeEpoch();
      if (change === 'remove') hook.result.current.handleRemoveAttachment(key);
    });
    await act(async () => resolve({ code: 200, data: attachment }));
    expect(hook.result.current.attachments).toEqual([]);
    expect(vi.mocked(uploadChatAttachment).mock.calls[0][2]?.aborted).toBe(true);
  });

  it('accepts images/PDF, limits count and retains upload failures until removed', async () => {
    vi.mocked(uploadChatAttachment).mockRejectedValue(new Error('offline'));
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    await act(async () => hook.result.current.handleAddAttachments([
      new File(['image'], 'photo.png', { type: 'image/png' }),
      new File(['pdf'], 'report.pdf', { type: 'application/pdf' }),
      new File([new Uint8Array(1024 * 1024 + 1)], 'large.txt'),
      ...Array.from({ length: 5 }, (_, i) => new File(['log'], `${i}.log`)),
    ]));
    expect(hook.result.current.attachments).toHaveLength(6);
    expect(uploadChatAttachment).toHaveBeenCalledTimes(6);
    expect(hook.result.current.attachments.map(item => item.error)).toEqual(['uploadFailed', 'uploadFailed', 'uploadFailed', 'uploadFailed', 'uploadFailed', 'uploadFailed']);
    act(() => hook.result.current.handleSuggestedPrompt('review'));
    expect(mocks.send).not.toHaveBeenCalled();
    expect(mocks.warning).toHaveBeenCalledWith('chat.attachments.tooMany');
  });
});

describe('language changes', () => {
  it('updates the ungrouped target label when the translator changes', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [{ id: 'host', hostname: 'host', ip: '127.0.0.1' }] } as never);
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    expect(hook.result.current.targetTreeData[0].title).toBe('chat.ungroupedHosts');
    mocks.t = key => `new:${key}`;
    hook.rerender();
    expect(hook.result.current.targetTreeData[0].title).toBe('new:chat.ungroupedHosts');
  });

  it('uses the new language for subsequent history errors and copy notifications', async () => {
    mocks.messages.mockRejectedValue(new Error('offline'));
    const hook = renderHook(() => useAiChat());
    mocks.t = key => `new:${key}`;
    hook.rerender();
    await act(async () => { hook.result.current.handleSelectSession('history'); });
    expect(mocks.error).toHaveBeenCalledWith('new:chat.loadMessagesFailed');
    const writeText = vi.fn().mockResolvedValue(undefined);
    vi.stubGlobal('navigator', { clipboard: { writeText } });
    try {
      await act(async () => { hook.result.current.handleCopyMessage('text'); });
      expect(mocks.success).toHaveBeenCalledWith('new:common.copied');
    } finally {
      vi.unstubAllGlobals();
    }
  });
});

describe('trusted workflow draft results', () => {
  const trusted = (callId = 'draft-call') => ({ schemaVersion: 1, callId, toolName: 'createWorkflowDraft',
    result: { status: 'SUCCEEDED', code: 'WORKFLOW_DRAFT_CREATED', resourceRef: { type: 'workflow', id: '12', versionId: '34' },
      draftId: 34, baseVersion: 0, definitionSha256: 'a'.repeat(64) } });

  it('accepts only the dedicated SSE field with exact top-level callId and tool name, deduplicating repeated events', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('draft'));
    const [, event] = mocks.send.mock.calls[0];
    act(() => {
      event({ type: 'TOOL_CALL', callId: 'draft-call', toolName: 'createWorkflowDraft', toolArgs: '{}' });
      event({ type: 'TOOL_RESULT', callId: 'wrong', toolName: 'createWorkflowDraft', workflowDraftResult: trusted() });
      event({ type: 'TOOL_RESULT', metadata: { callId: 'draft-call' }, toolName: 'createWorkflowDraft', workflowDraftResult: trusted() });
      event({ type: 'TOOL_RESULT', callId: 'draft-call', toolName: 'readWorkflow', workflowDraftResult: trusted() });
    });
    expect(hook.result.current.streamingToolCalls[0].workflowDraftResult).toBeUndefined();
    act(() => {
      event({ type: 'TOOL_RESULT', callId: 'draft-call', toolName: 'createWorkflowDraft', toolResult: '{}', workflowDraftResult: trusted() });
      event({ type: 'TOOL_RESULT', callId: 'draft-call', toolName: 'createWorkflowDraft', workflowDraftResult: trusted() });
    });
    expect(hook.result.current.streamingToolCalls[0].workflowDraftResult).toEqual(trusted());
    await act(async () => {});
  });

  it('does not promote JSON tool strings or name-only legacy calls to trusted results', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('draft'));
    const [, event] = mocks.send.mock.calls[0];
    act(() => {
      event({ type: 'TOOL_CALL', toolName: 'createWorkflowDraft', toolArgs: '{}' });
      event({ type: 'TOOL_RESULT', toolName: 'createWorkflowDraft', toolResult: JSON.stringify(trusted()), workflowDraftResult: trusted() });
    });
    expect(hook.result.current.streamingToolCalls[0].workflowDraftResult).toBeUndefined();
    await act(async () => {});
  });

  it('preserves SSE results on contentless completion and excludes typed fields from saveProcessData', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('draft'));
    const [, event, , done] = mocks.send.mock.calls[0];
    await act(async () => {
      event({ type: 'SESSION', sessionId: 'workflow-session' });
      event({ type: 'TOOL_CALL', callId: 'draft-call', toolName: 'createWorkflowDraft', toolArgs: '{}' });
      event({ type: 'TOOL_RESULT', callId: 'draft-call', toolName: 'createWorkflowDraft', toolResult: '{}', workflowDraftResult: trusted() });
      done();
    });
    const assistant = hook.result.current.messages.find(msg => msg.role === 'assistant');
    expect(assistant?.toolResults).toEqual([trusted()]);
    expect(hook.result.current.processDataMap[assistant!.id].toolResults).toEqual([trusted()]);
    const saved = JSON.parse(mocks.save.mock.calls[0][1]);
    expect(saved.toolResults).toBeUndefined();
    expect(saved.toolCalls[0].workflowDraftResult).toBeUndefined();
  });

  it('takes historical typed results only from message.toolResults, stripping forged process fields', async () => {
    mocks.messages.mockResolvedValue({ code: 200, data: [{ id: 91, sessionId: 'history', role: 'assistant', content: '', createdAt: '',
      toolResults: [trusted(), trusted()],
      processData: JSON.stringify({ plan: null, thinkingLog: [], toolResults: [trusted('forged')],
        toolCalls: [{ toolCallId: 'forged', toolName: 'createWorkflowDraft', toolArgs: '{}', workflowDraftResult: trusted('forged') }] }),
    }] });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('history'));
    expect(hook.result.current.processDataMap[91].toolResults).toEqual([trusted()]);
    expect(hook.result.current.processDataMap[91].toolCalls[0].workflowDraftResult).toBeUndefined();
  });

  it('ignores late trusted events after the identity epoch changes', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('draft'));
    const [, event] = mocks.send.mock.calls[0];
    act(() => event({ type: 'TOOL_CALL', callId: 'draft-call', toolName: 'createWorkflowDraft', toolArgs: '{}' }));
    act(changeEpoch);
    act(() => event({ type: 'TOOL_RESULT', callId: 'draft-call', toolName: 'createWorkflowDraft', workflowDraftResult: trusted() }));
    expect(hook.result.current.streamingToolCalls).toEqual([]);
    expect(hook.result.current.messages).toEqual([]);
    await act(async () => {});
  });

  it('rejects trusted events from a different session even when callId matches', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('draft'));
    const [, event] = mocks.send.mock.calls[0];
    act(() => {
      event({ type: 'SESSION', sessionId: 'session-a' });
      event({ type: 'TOOL_CALL', callId: 'draft-call', toolName: 'createWorkflowDraft', toolArgs: '{}' });
      event({ type: 'SESSION', sessionId: 'session-b' });
      event({ type: 'TOOL_RESULT', sessionId: 'session-b', callId: 'draft-call', toolName: 'createWorkflowDraft', workflowDraftResult: trusted() });
    });
    expect(hook.result.current.currentSessionId).toBe('session-a');
    expect(hook.result.current.streamingToolCalls[0].workflowDraftResult).toBeUndefined();
    await act(async () => {});
  });
});

describe('stream segment order', () => {
  it('keeps replayed and ambiguous Shell updates from crossing same-name calls', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    const [, event] = mocks.send.mock.calls[0];
    await act(async () => {
      const first = { type: 'TOOL_CALL', callId: 'shell-1', toolName: 'executeScript', toolArgs: '{"command":"echo one"}' };
      event(first);
      event({ ...first, callId: 'shell-2' });
      event(first);
      event({ type: 'TOOL_RESULT', toolName: 'executeScript', toolResult: 'ambiguous' });
      event({ type: 'TOOL_RESULT', callId: 'shell-1', toolName: 'createTask', toolResult: 'wrong tool' });
      event({ type: 'TOOL_RESULT', callId: 'shell-2', toolName: 'executeScript', toolResult: 'second result' });
    });
    expect(hook.result.current.streamingToolCalls.map(call => [call.toolCallId, call.toolResult]))
      .toEqual([['shell-1', undefined], ['shell-2', 'second result']]);
    expect(hook.result.current.liveReply.getSnapshot().segments).toHaveLength(2);
  });

  it('only replaces the live arrays changed by an event', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    await act(async () => {});
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    const [, event] = mocks.send.mock.calls[0];
    await act(async () => {
      event({ type: 'SESSION', sessionId: 'stable-live-arrays' });
      event({ type: 'THINKING', content: 'a diagnostic' });
      event({ type: 'PARALLEL_START', parallelGroup: 1, totalTasks: 2 });
      event({ type: 'APPROVAL', approvalData: { taskId: 'task' } });
      event({ type: 'PLATFORM_OPERATION_CONFIRMATION', platformOperationData: {
        operationId: 'op', action: 'ADD_CLUSTER_MEMBERS', target: 'cluster',
      } });
      event({ type: 'TOOL_CALL', callId: 'read', toolName: 'listHosts' });
      event({ type: 'STEP_CHECKPOINT', stepIndex: 3 });
    });
    const before = hook.result.current;
    const beforeReply = before.liveReply.getSnapshot();
    const publish = vi.fn();
    const unsubscribe = before.liveReply.subscribe(publish);
    act(() => event({ type: 'CONTENT', content: 'reply' }));
    const after = hook.result.current;
    expect(after).toBe(before);
    const afterReply = after.liveReply.getSnapshot();
    expect(afterReply.content).toBe('reply');
    expect(afterReply.segments).not.toBe(beforeReply.segments);
    expect(beforeReply.content).toBe('');
    expect(beforeReply.segments.map(segment => segment.kind)).toEqual(['platformOperation', 'tool']);
    expect(publish).toHaveBeenCalledOnce();
    expect(after.streamingThinkingLog).toBe(before.streamingThinkingLog);
    expect(after.streamingToolCalls).toBe(before.streamingToolCalls);
    expect(after.pendingApprovals).toBe(before.pendingApprovals);
    expect(after.pendingPlatformOperations).toBe(before.pendingPlatformOperations);
    expect(after.parallelProgress).toBe(before.parallelProgress);

    act(() => event({ type: 'THINKING', content: 'new diagnostic' }));
    expect(hook.result.current.liveReply).toBe(after.liveReply);
    expect(hook.result.current.liveReply.getSnapshot()).toBe(afterReply);
    expect(publish).toHaveBeenCalledOnce();
    expect(hook.result.current.streamingThinkingLog).not.toBe(after.streamingThinkingLog);
    act(() => event({ type: 'TOOL_RESULT', callId: 'read', toolName: 'listHosts', toolResult: 'hosts' }));
    expect(hook.result.current.streamingToolCalls[0].toolResult).toBe('hosts');
    expect(before.streamingToolCalls[0].toolResult).toBeUndefined();
    const originalTool = afterReply.segments.find(segment => segment.kind === 'tool');
    expect(originalTool?.call.toolResult).toBeUndefined();
    unsubscribe();
    act(() => event({ type: 'CONTENT', content: ' tail' }));
    expect(publish).toHaveBeenCalledTimes(2);
  });

  it('keeps assistant text and tool calls in event order', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    const [, event] = mocks.send.mock.calls[0];
    act(() => {
      event({ type: 'SESSION', sessionId: 'ordered' });
      event({ type: 'CONTENT', content: 'first words' });
      event({ type: 'TOOL_CALL', callId: 'tool-1', toolName: 'listHosts', toolArgs: '{}' });
      event({ type: 'TOOL_RESULT', callId: 'tool-1', toolName: 'listHosts', toolResult: 'hosts' });
      event({ type: 'CONTENT', content: 'second words' });
    });
    const { segments } = hook.result.current.liveReply.getSnapshot();
    expect(segments.map(segment => segment.kind)).toEqual(['text', 'tool', 'text']);
    expect(segments[0]).toEqual({ kind: 'text', text: 'first words' });
    expect(segments[1]).toMatchObject({ kind: 'tool', call: { toolName: 'listHosts', toolResult: 'hosts' } });
    expect(segments[2]).toEqual({ kind: 'text', text: 'second words' });
    await act(async () => {});
  });
});

describe('server tool outcomes', () => {
  const receipt = { invocationId: 'call:2', toolName: 'notebook', status: 'FAILED', code: 'SAVE_FAILED' };

  it('keeps same-name receipts separate through live and local completion, excluding them from client writes', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('notes'));
    const [, event, , done] = mocks.send.mock.calls[0];
    act(() => {
      event({ type: 'SESSION', sessionId: 'notes' });
      event({ type: 'TOOL_CALL', callId: 'call:1', toolName: 'notebook' });
      event({ type: 'TOOL_CALL', callId: 'call:2', toolName: 'notebook' });
      event({ type: 'TOOL_RESULT', callId: 'call:2', toolName: 'notebook', toolOutcome: receipt });
      event({ type: 'TOOL_RESULT', callId: 'call:2', toolName: 'notebook', toolOutcome: { ...receipt, status: 'SUCCEEDED' } });
      event({ type: 'TOOL_RESULT', callId: 'call:1', toolName: 'notebook', toolResult: JSON.stringify({ ...receipt, invocationId: 'call:1' }) });
    });
    expect(hook.result.current.streamingToolCalls.map(call => call.toolOutcome)).toEqual([undefined, receipt]);
    expect(hook.result.current.liveReply.getSnapshot().segments[1]).toMatchObject({ call: { toolOutcome: receipt } });
    await act(async () => { done(); });
    const assistant = hook.result.current.messages.find(msg => msg.role === 'assistant');
    expect(assistant?.segments?.map(segment => segment.toolOutcome)).toEqual([undefined, receipt]);
    expect(JSON.parse(mocks.save.mock.calls[0][1]).toolCalls[1].toolOutcome).toBeUndefined();
  });

  it('requires canonical identities on both events, rejects ambiguous calls, and never derives a receipt from text', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('notes'));
    const [, event] = mocks.send.mock.calls[0];
    const call = { type: 'TOOL_CALL', callId: 'call:2', toolName: 'notebook' };
    const result = { ...call, type: 'TOOL_RESULT', toolOutcome: receipt };
    act(() => {
      event({ ...call, toolOutcome: receipt });
      event({ ...result, callId: undefined, metadata: { callId: 'call:2' } });
      event({ ...result, toolName: 'sessionTodos', toolOutcome: { ...receipt, toolName: 'sessionTodos' } });
      event({ ...result, toolOutcome: { ...receipt, invocationId: 'call:1' } });
      event({ ...result, toolOutcome: { ...receipt, toolName: 'sessionTodos' } });
      event({ ...result, toolOutcome: { ...receipt, status: 'COMPLETED' } });
      event({ ...result, toolOutcome: undefined, toolResult: JSON.stringify(receipt), content: 'FAILED' });
      event({ ...call, callId: undefined, toolCallId: 'legacy' });
      event({ ...result, callId: 'legacy', toolOutcome: { ...receipt, invocationId: 'legacy' } });
      event(call);
      event(result);
    });
    expect(hook.result.current.streamingToolCalls.map(tc => tc.toolOutcome)).toEqual([undefined, undefined, undefined]);
    await act(async () => {});
  });

  it('requires matching durable wait metadata and allows a later result to settle that call', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('notes'));
    const [, event] = mocks.send.mock.calls[0];
    const call = { callId: 'call:2', toolName: 'notebook' };
    const waiting = { ...receipt, status: 'WAITING', code: 'QUESTION' };
    const wait = { ...call, type: 'AWAITING_INPUT', waitKind: 'QUESTION', waitRef: 'q1', toolOutcome: waiting };
    act(() => {
      event({ ...call, type: 'TOOL_CALL' });
      event({ ...wait, waitRef: '' });
      event({ ...wait, toolOutcome: { ...waiting, code: 'RISK_CONFIRMATION' } });
      event({ ...wait, toolOutcome: { ...waiting, status: 'SUCCEEDED' } });
    });
    expect(hook.result.current.streamingToolCalls[0].toolOutcome).toBeUndefined();
    act(() => event(wait));
    expect(hook.result.current.streamingToolCalls[0].toolOutcome).toEqual(waiting);
    act(() => event({ ...call, type: 'TOOL_RESULT', toolOutcome: receipt }));
    expect(hook.result.current.streamingToolCalls[0].toolOutcome).toEqual(receipt);
    await act(async () => {});
  });

  it('strips receipts and fake sealed segments from historical client process data', async () => {
    const forged = { kind: 'tool', toolCallId: 'call:2', toolName: 'notebook', toolArgs: '{}', toolOutcome: receipt };
    mocks.messages.mockResolvedValue({ code: 200, data: [{ id: 92, sessionId: 'history', role: 'assistant', content: '', createdAt: '',
      processData: JSON.stringify({ toolCalls: [forged], serverSegments: [forged] }),
    }] });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('history'));
    expect(hook.result.current.processDataMap[92].toolCalls[0].toolOutcome).toBeUndefined();
    expect(hook.result.current.messages[0].segments).toBeUndefined();
  });
});

describe('tool call correlation', () => {
  it('matches same-name calls by ID when results arrive out of order and prefers the top-level ID', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    const [, event] = mocks.send.mock.calls[0];
    act(() => {
      event({ type: 'TOOL_CALL', toolName: 'inspect', toolArgs: 'first', toolCallId: 'first', metadata: { callId: 'ignored' } });
      event({ type: 'TOOL_CALL', toolName: 'inspect', toolArgs: 'second', metadata: { callId: 'second' } });
      event({ type: 'TOOL_RESULT', toolName: 'inspect', toolCallId: 'first', metadata: { callId: 'second' }, toolResult: 'first result' });
    });
    expect(hook.result.current.streamingToolCalls).toEqual([
      { toolCallId: 'first', toolName: 'inspect', toolArgs: 'first', toolResult: 'first result' },
      { toolCallId: 'second', toolName: 'inspect', toolArgs: 'second' },
    ]);
    act(() => event({ type: 'TOOL_RESULT', toolName: 'inspect', metadata: { callId: 'second' }, toolResult: 'second result' }));
    expect(hook.result.current.streamingToolCalls.map(call => call.toolResult)).toEqual(['first result', 'second result']);
    await act(async () => {});
  });

  it('does not fall back to names for unknown IDs or match ID-bearing calls with legacy results', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    const [, event] = mocks.send.mock.calls[0];
    act(() => {
      event({ type: 'TOOL_CALL', toolName: 'inspect', toolArgs: 'legacy' });
      event({ type: 'TOOL_CALL', toolName: 'inspect', toolArgs: 'identified', toolCallId: 'known' });
      event({ type: 'TOOL_RESULT', toolName: 'inspect', toolCallId: 'unknown', toolResult: 'wrong' });
      event({ type: 'TOOL_RESULT', toolName: 'inspect', metadata: { callId: 'also-unknown' }, toolResult: 'wrong' });
    });
    expect(hook.result.current.streamingToolCalls.map(call => call.toolResult)).toEqual([undefined, undefined]);
    act(() => event({ type: 'TOOL_RESULT', toolName: 'inspect', toolResult: 'legacy result' }));
    expect(hook.result.current.streamingToolCalls.map(call => call.toolResult)).toEqual(['legacy result', undefined]);
    act(() => event({ type: 'TOOL_RESULT', toolName: 'inspect', toolResult: 'another legacy result' }));
    expect(hook.result.current.streamingToolCalls.map(call => call.toolResult)).toEqual(['legacy result', undefined]);
    await act(async () => {});
  });

  it('treats empty results as completed and preserves reverse-name matching for legacy calls', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    const [, event] = mocks.send.mock.calls[0];
    act(() => {
      event({ type: 'TOOL_CALL', toolName: 'inspect', toolArgs: 'older' });
      event({ type: 'TOOL_CALL', toolName: 'inspect', toolArgs: 'newer' });
      event({ type: 'TOOL_RESULT', toolName: 'inspect', toolResult: '' });
      event({ type: 'TOOL_RESULT', toolName: 'inspect', toolResult: 'older result' });
      event({ type: 'TOOL_CALL', toolName: 'inspect', toolArgs: 'identified', toolCallId: 'empty' });
      event({ type: 'TOOL_RESULT', toolName: 'inspect', toolCallId: 'empty', toolResult: '' });
      event({ type: 'TOOL_RESULT', toolName: 'inspect', toolCallId: 'empty', toolResult: 'duplicate' });
    });
    expect(hook.result.current.streamingToolCalls.map(call => call.toolResult)).toEqual(['older result', '', '']);
    await act(async () => {});
  });

  it.each(['complete', 'stop', 'error'] as const)('retains IDs and empty results through active remount and %s recovery', async ending => {
    mocks.send.mockReturnValue(new AbortController());
    const first = renderHook(() => useAiChat());
    act(() => first.result.current.handleSuggestedPrompt('inspect'));
    const [, event, fail, complete] = mocks.send.mock.calls[0];
    act(() => {
      event({ type: 'SESSION', sessionId: 'a' });
      event({ type: 'TOOL_CALL', toolName: 'inspect', toolArgs: '{}', metadata: { callId: 'retained' } });
      event({ type: 'TOOL_RESULT', toolName: 'inspect', toolCallId: 'retained', toolResult: '' });
    });
    const expected = [{ toolCallId: 'retained', toolName: 'inspect', toolArgs: '{}', toolResult: '' }];
    first.unmount();
    const second = renderHook(() => useAiChat());
    expect(second.result.current.streamingToolCalls).toEqual(expected);
    act(() => {
      event({ type: 'CONTENT', content: 'done' });
      if (ending === 'stop') second.result.current.handleStop();
    });
    second.unmount();
    await act(async () => {
      if (ending === 'complete') complete();
      if (ending === 'error') fail(new Error('interrupted'));
    });
    const third = renderHook(() => useAiChat());
    const assistant = third.result.current.messages.find(message => message.role === 'assistant');
    expect(assistant).toBeDefined();
    expect(third.result.current.processDataMap[assistant!.id].toolCalls).toEqual(expected);
    if (ending === 'complete') {
      expect(mocks.save).toHaveBeenCalledWith('a', expect.any(String));
      expect(JSON.parse(mocks.save.mock.calls[0][1]).toolCalls).toEqual(expected);
    }
    await act(async () => {});
  });

  it('restores identified and legacy tool calls from historical processData', async () => {
    const toolCalls = [
      { toolCallId: 'saved', toolName: 'inspect', toolArgs: '{}', toolResult: '' },
      { toolName: 'inspect', toolArgs: 'legacy', toolResult: 'old result' },
    ];
    mocks.messages.mockResolvedValue({ code: 200, data: [{
      id: 42, sessionId: 'history', role: 'assistant', content: 'saved answer',
      processData: JSON.stringify({ plan: null, thinkingLog: [], toolCalls }),
    }] });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('history'));
    expect(hook.result.current.processDataMap[42].toolCalls).toEqual(toolCalls);
  });
});

describe('decision isolation', () => {
  it('marks the target catalog unavailable rather than treating a failed host request as an empty scope', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 503, data: [] } as never);
    const hook = renderHook(() => useAiChat());
    expect(hook.result.current.targetsStatus).toBe('loading');
    await act(async () => { await Promise.resolve(); });
    expect(hook.result.current.targetsStatus).toBe('error');
  });
  it('requires the membership projection before declaring targets ready', async () => {
    vi.mocked(getChatClusterTargets).mockResolvedValue({ code: 500 } as never);
    const hook = renderHook(() => useAiChat());
    await act(async () => { await Promise.resolve(); });
    expect(hook.result.current.targetsStatus).toBe('error');
  });
  it.each([
    ['approve', 'handleApprove', 'approved'],
    ['reject', 'handleReject', 'rejected'],
  ] as const)('preserves approval %s result across view switches and later events', async (mockName, handler, status) => {
    let resolve!: (value: unknown) => void;
    mocks[mockName].mockReturnValue(new Promise(res => { resolve = res; }));
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('hello'));
    const event = mocks.send.mock.calls[0][1];
    act(() => {
      event({ type: 'SESSION', sessionId: 'a' });
      event({ type: 'APPROVAL', approvalData: { taskId: 'task' } });
      event({ type: 'STEP_CHECKPOINT', stepIndex: 3 });
      event({ type: 'PLAN_AWAIT_CONFIRMATION', planId: 'plan' });
    });
    act(() => { void hook.result.current[handler]('task'); });
    act(() => hook.result.current.handleSelectSession('b'));
    await act(async () => resolve({ code: 200 }));
    expect(hook.result.current.currentSessionId).toBe('b');
    expect(hook.result.current.pendingApprovals).toEqual([]);
    act(() => hook.result.current.handleSelectSession('a'));
    act(() => event({ type: 'CONTENT', content: 'later' }));
    expect(hook.result.current.pendingApprovals[0].status).toBe(status);
  });

  it('shows a platform operation card only for its live run and clears it after the decision', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('hello'));
    const event = mocks.send.mock.calls[0][1];
    act(() => {
      event({ type: 'SESSION', sessionId: 'a' });
      event({ type: 'PLATFORM_OPERATION_CONFIRMATION', platformOperationData: {
        operationId: 'op', title: 't', action: 'ADD_CLUSTER_MEMBERS', target: 'prod', clusterId: 3,
        clusterName: 'prod', agentIds: ['b'], risk: 'r',
      } });
    });
    expect(hook.result.current.pendingPlatformOperations).toHaveLength(1);
    await act(async () => hook.result.current.handlePlatformOperation('missing', 'confirm'));
    expect(mocks.decidePlatformOperation).not.toHaveBeenCalled();
    await act(async () => hook.result.current.handlePlatformOperation('op', 'confirm'));
    expect(mocks.decidePlatformOperation).toHaveBeenCalledWith('a', 'op', 'confirm');
    expect(hook.result.current.pendingPlatformOperations).toEqual([]);
  });

  it('anchors a stopped response before the first token without reviving action state', () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('hello'));
    act(() => hook.result.current.handleStop());
    expect(hook.result.current.messages.some(message => message.role === 'assistant' && message.content.includes('chat.stopped'))).toBe(true);
    expect(hook.result.current.pendingApprovals).toEqual([]);
  });
  it('clears all actionable state on stop and ignores late decisions after epoch change', async () => {
    let resolve!: (value: unknown) => void;
    mocks.approve.mockReturnValue(new Promise(res => { resolve = res; }));
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('hello'));
    const event = mocks.send.mock.calls[0][1];
    act(() => { event({ type: 'SESSION', sessionId: 'a' }); event({ type: 'APPROVAL', approvalData: { taskId: 'task' } }); event({ type: 'STEP_CHECKPOINT', stepIndex: 3 }); event({ type: 'PLAN_AWAIT_CONFIRMATION', planId: 'plan' }); });
    act(() => { hook.result.current.handleApprove('task'); hook.result.current.handleStop(); });
    expect(hook.result.current.pendingApprovals).toEqual([]);
    expect(hook.result.current.approvalLoading).toBe(false);
    act(changeEpoch);
    await act(async () => resolve({ code: 200 }));
    expect(hook.result.current.pendingApprovals).toEqual([]);
  });
});
afterEach(() => { cleanup(); act(changeEpoch); });

describe('resource session send admission', () => {
  type Options = Parameters<typeof useAiChat>[0];
  type Status = NonNullable<NonNullable<Options>['resourceSession']>['status'];
  const options = (status: Status, conversationAvailable = true, sessionId: string | null = 'a'): Options => ({
    resourceSession: { sessionId, status, conversationAvailable },
  });
  const history = [
    { id: 1, sessionId: 'a', role: 'user', content: 'question' },
    { id: 2, sessionId: 'a', role: 'assistant', content: 'answer' },
  ];
  const actions = ['send', 'retry', 'suggestion', 'Enter'] as const;
  function invoke(chat: ReturnType<typeof useAiChat>, action: typeof actions[number]) {
    if (action === 'send') chat.handleSend();
    else if (action === 'retry') chat.handleRetry();
    else if (action === 'suggestion') chat.handleSuggestedPrompt('suggestion');
    else chat.handleKeyDown({ key: 'Enter', shiftKey: false, preventDefault: vi.fn() } as unknown as React.KeyboardEvent);
  }

  it.each(actions)('omits targetAgentIds from bound %s despite previously selected legacy targets', async action => {
    mocks.messages.mockResolvedValue({ code: 200, data: history });
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(({ admission }: { admission: Options }) => useAiChat(admission), {
      initialProps: { admission: options('legacy') },
    });
    await act(async () => hook.result.current.handleSelectSession('a'));
    act(() => {
      hook.result.current.setInputValue('draft');
      hook.result.current.setSelectedTargetIds(['old-host', 'cluster_1', 'ungrouped']);
    });
    const retainedChat = hook.result.current;
    hook.rerender({ admission: options('bound') });
    act(() => invoke(retainedChat, action));
    expect(mocks.send).toHaveBeenCalledOnce();
    expect(mocks.send.mock.calls[0][0]).toMatchObject({ sessionId: 'a', message: action === 'retry' ? 'question' : action === 'suggestion' ? 'suggestion' : 'draft' });
    expect(mocks.send.mock.calls[0][0]).not.toHaveProperty('targetAgentIds');
    await act(async () => {});
  });

  it.each([
    ['loading', options('loading')],
    ['blocked', options('blocked')],
    ['unavailable bound session', options('bound', false)],
    ['mismatched bound session', options('bound', true, 'b')],
    ['mismatched legacy session', options('legacy', true, 'b')],
  ] as const)('blocks every send entry point for %s, including retained callbacks', async (_reason, admission) => {
    mocks.messages.mockResolvedValue({ code: 200, data: history });
    const hook = renderHook(({ admission }: { admission: Options }) => useAiChat(admission), {
      initialProps: { admission: options('legacy') },
    });
    await act(async () => hook.result.current.handleSelectSession('a'));
    act(() => hook.result.current.setInputValue('keep draft'));
    const retainedChat = hook.result.current;
    hook.rerender({ admission });
    act(() => {
      for (const action of actions) {
        invoke(retainedChat, action);
        invoke(hook.result.current, action);
      }
    });
    expect(mocks.send).not.toHaveBeenCalled();
    expect(hook.result.current.messages).toEqual(history);
    expect(hook.result.current.inputValue).toBe('keep draft');
    expect(hook.result.current.loading).toBe(false);
  });

  it.each([undefined, options('legacy', false)])('preserves opaque target IDs even when they match group names with options %j', async admission => {
    const ids = ['host-1', 'cluster_1', 'ungrouped', 'cluster_opaque'];
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: ids.map(id => ({ id })) } as never);
    vi.mocked(getChatClusterTargets).mockResolvedValue({ code: 200, data: [
      { id: 1, name: 'Production', membershipRevision: 1, agentIds: ['host-1'] },
    ] } as never);
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat(admission));
    await act(async () => hook.result.current.handleSelectSession('a'));
    act(() => hook.result.current.setSelectedTargetIds(['cluster_1', 'ungrouped', 'cluster_opaque']));
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    expect(mocks.send.mock.calls[0][0].targetAgentIds).toEqual(['cluster_1', 'ungrouped', 'cluster_opaque']);
    await act(async () => {});
  });

  it('rejects old context after switching sessions, then admits only the matching context', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(({ admission }: { admission: Options }) => useAiChat(admission), {
      initialProps: { admission: options('bound') },
    });
    await act(async () => hook.result.current.handleSelectSession('a'));
    const oldPrompt = hook.result.current.handleSuggestedPrompt;
    act(() => {
      hook.result.current.handleSelectSession('b');
      oldPrompt('old callback before render');
    });
    await act(async () => {});
    act(() => hook.result.current.handleSuggestedPrompt('old context in new view'));
    expect(mocks.send).not.toHaveBeenCalled();
    hook.rerender({ admission: options('bound', true, 'b') });
    act(() => {
      oldPrompt('old callback after admission');
      hook.result.current.handleSuggestedPrompt('fresh');
    });
    expect(mocks.send).toHaveBeenCalledOnce();
    expect(mocks.send.mock.calls[0][0]).toMatchObject({ sessionId: 'b', message: 'fresh' });
    expect(mocks.send.mock.calls[0][0]).not.toHaveProperty('targetAgentIds');
    await act(async () => {});
  });

  it('requires the page to clear old context for a new chat and resumes legacy targeting once cleared', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [{ id: 'new-host' }] } as never);
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(({ admission }: { admission: Options }) => useAiChat(admission), {
      initialProps: { admission: options('bound') },
    });
    await act(async () => hook.result.current.handleSelectSession('a'));
    act(() => hook.result.current.handleNewChat());
    act(() => hook.result.current.handleSuggestedPrompt('must not reuse a'));
    expect(mocks.send).not.toHaveBeenCalled();
    hook.rerender({ admission: undefined });
    act(() => hook.result.current.setSelectedTargetIds(['new-host']));
    act(() => hook.result.current.handleSuggestedPrompt('new chat'));
    expect(mocks.send).toHaveBeenCalledOnce();
    expect(mocks.send.mock.calls[0][0]).toMatchObject({ message: 'new chat', targetAgentIds: ['new-host'] });
    await act(async () => {});
  });

  it('retains epoch protection even when old resource context matches the reselected session', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat(options('bound')));
    await act(async () => hook.result.current.handleSelectSession('a'));
    const oldPrompt = hook.result.current.handleSuggestedPrompt;
    act(changeEpoch);
    await act(async () => hook.result.current.handleSelectSession('a'));
    act(() => oldPrompt('old epoch'));
    expect(mocks.send).not.toHaveBeenCalled();
    act(() => hook.result.current.handleSuggestedPrompt('fresh epoch'));
    expect(mocks.send).toHaveBeenCalledOnce();
    expect(mocks.send.mock.calls[0][0]).not.toHaveProperty('targetAgentIds');
    await act(async () => {});
  });

  it('blocks restored history while page admission still refers to the initial null session', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const first = renderHook(() => useAiChat());
    act(() => first.result.current.handleSuggestedPrompt('restored question'));
    const [, event] = mocks.send.mock.calls[0];
    act(() => {
      event({ type: 'SESSION', sessionId: 'restored' });
      first.result.current.handleStop();
    });
    first.unmount();
    mocks.send.mockClear();

    const hook = renderHook(({ admission }: { admission: Options }) => useAiChat(admission), {
      initialProps: { admission: options('legacy', true, null) },
    });
    expect(hook.result.current.currentSessionId).toBe('restored');
    act(() => hook.result.current.setInputValue('keep draft'));
    const restoredMessages = hook.result.current.messages;
    act(() => { for (const action of actions) invoke(hook.result.current, action); });
    expect(mocks.send).not.toHaveBeenCalled();
    expect(hook.result.current.messages).toEqual(restoredMessages);
    expect(hook.result.current.inputValue).toBe('keep draft');

    hook.rerender({ admission: options('bound', true, 'restored') });
    await act(async () => {});
    act(() => hook.result.current.handleSend());
    expect(mocks.send).toHaveBeenCalledOnce();
    expect(mocks.send.mock.calls[0][0]).toMatchObject({ sessionId: 'restored', message: 'keep draft' });
    expect(mocks.send.mock.calls[0][0]).not.toHaveProperty('targetAgentIds');
    await act(async () => {});
  });

  it('allows initial legacy null admission for an actual new chat', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat(options('legacy', true, null)));
    act(() => hook.result.current.handleSuggestedPrompt('new question'));
    expect(mocks.send).toHaveBeenCalledOnce();
    expect(mocks.send.mock.calls[0][0].sessionId).toBeUndefined();
    await act(async () => {});
  });
});

describe('restored legacy approval admission', () => {
  type Options = Parameters<typeof useAiChat>[0];
  const admission = (status: 'loading' | 'legacy' | 'bound' | 'blocked', sessionId: string | null = 'a'): Options => ({
    resourceSession: { sessionId, status, conversationAvailable: true },
  });

  it.each([
    ['handleApprove', 'approve', 'approved'],
    ['handleReject', 'reject', 'rejected'],
  ] as const)('guards restored %s using latest admission and permits matching legacy', async (handler, mock, status) => {
    mocks.send.mockReturnValue(new AbortController());
    const first = renderHook(() => useAiChat());
    act(() => first.result.current.handleSuggestedPrompt('inspect'));
    const event = mocks.send.mock.calls[0][1];
    act(() => {
      event({ type: 'SESSION', sessionId: 'a' });
      event({ type: 'APPROVAL', approvalData: { taskId: 'task' } });
    });
    first.unmount();

    const hook = renderHook(({ options }: { options: Options }) => useAiChat(options), {
      initialProps: { options: admission('legacy') },
    });
    expect(hook.result.current.pendingApprovals[0].status).toBe('pending');
    const retainedDecision = hook.result.current[handler];
    for (const options of [admission('loading'), admission('blocked'), admission('bound'), admission('legacy', 'b'), admission('legacy', null)]) {
      hook.rerender({ options });
      await act(async () => {
        await retainedDecision('task');
        await hook.result.current[handler]('task');
      });
      expect(mocks.approve).not.toHaveBeenCalled();
      expect(mocks.reject).not.toHaveBeenCalled();
      expect(hook.result.current.pendingApprovals[0].status).toBe('pending');
      expect(hook.result.current.approvalLoading).toBe(false);
    }
    hook.rerender({ options: admission('legacy') });
    await act(async () => retainedDecision('task'));
    expect(mocks[mock]).toHaveBeenCalledExactlyOnceWith('task');
    expect(hook.result.current.pendingApprovals[0].status).toBe(status);
  });

  it.each(['handleApprove', 'handleReject'] as const)('rejects old-epoch %s even with matching current legacy admission', async handler => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat(admission('legacy')));
    await act(async () => hook.result.current.handleSelectSession('a'));
    const oldDecision = hook.result.current[handler];
    act(changeEpoch);
    await act(async () => hook.result.current.handleSelectSession('a'));
    act(() => hook.result.current.handleSuggestedPrompt('new epoch'));
    const event = mocks.send.mock.calls[0][1];
    act(() => event({ type: 'APPROVAL', approvalData: { taskId: 'task' } }));
    await act(async () => oldDecision('task'));
    expect(mocks.approve).not.toHaveBeenCalled();
    expect(mocks.reject).not.toHaveBeenCalled();
    await act(async () => hook.result.current[handler]('task'));
    expect(handler === 'handleApprove' ? mocks.approve : mocks.reject).toHaveBeenCalledExactlyOnceWith('task');
  });
});

describe('chat authentication epoch isolation', () => {
  it('rejects old draft and prompt callbacks for a new chat, including before rerender', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.setInputValue('private draft'));
    const oldSend = hook.result.current.handleSend;
    const oldPrompt = hook.result.current.handleSuggestedPrompt;
    act(() => {
      changeEpoch();
      oldSend();
      oldPrompt('private suggestion');
    });
    expect(mocks.send).not.toHaveBeenCalled();
    expect(hook.result.current.messages).toEqual([]);
    expect(hook.result.current.inputValue).toBe('');
    expect(hook.result.current.loading).toBe(false);
    act(() => hook.result.current.handleSuggestedPrompt('fresh'));
    expect(mocks.send).toHaveBeenCalledOnce();
    expect(mocks.send.mock.calls[0][0].message).toBe('fresh');
    await act(async () => {});
  });

  it('rejects callbacks from A after A → B → A and preserves the new draft', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => { hook.result.current.handleSelectSession('a'); hook.result.current.setInputValue('old A draft'); });
    const oldSend = hook.result.current.handleSend;
    const oldPrompt = hook.result.current.handleSuggestedPrompt;
    act(changeEpoch);
    act(() => hook.result.current.handleSelectSession('b'));
    act(changeEpoch);
    act(() => { hook.result.current.handleSelectSession('a'); hook.result.current.setInputValue('new A draft'); });
    await act(async () => { await Promise.resolve(); oldSend(); oldPrompt('old A prompt'); });
    expect(mocks.send).not.toHaveBeenCalled();
    expect(hook.result.current.inputValue).toBe('new A draft');
    expect(hook.result.current.messages).toEqual([]);
    act(() => hook.result.current.handleSend());
    expect(mocks.send.mock.calls[0][0]).toMatchObject({ sessionId: 'a', message: 'new A draft' });
  });

  it('does not let a stale retry mutate new-epoch messages', async () => {
    mocks.messages.mockResolvedValue({ code: 200, data: [
      { id: 1, role: 'user', content: 'old question' },
      { id: 2, role: 'assistant', content: 'old answer' },
    ] });
    const hook = renderHook(() => useAiChat());
    await act(async () => { hook.result.current.handleSelectSession('a'); });
    const oldRetry = hook.result.current.handleRetry;
    act(changeEpoch);
    mocks.messages.mockResolvedValue({ code: 200, data: [
      { id: 3, role: 'user', content: 'new question' },
      { id: 4, role: 'assistant', content: 'new answer' },
    ] });
    await act(async () => { hook.result.current.handleSelectSession('a'); });
    await act(async () => { await Promise.resolve(); oldRetry(); });
    expect(mocks.send).not.toHaveBeenCalled();
    expect(hook.result.current.messages.map(m => m.content)).toEqual(['new question', 'new answer']);
  });

  it('clears drafts and message hover when credentials change', async () => {
    const hook = renderHook(() => useAiChat());
    act(() => {
      hook.result.current.setInputValue('private draft');
      hook.result.current.setHoveredMsgId(42);
    });
    act(changeEpoch);
    expect(hook.result.current.inputValue).toBe('');
    expect(hook.result.current.hoveredMsgId).toBeNull();
    await act(async () => {});
  });
  it('aborts and discards an unmounted stream immediately on session change', async () => {
    const controller = new AbortController();
    mocks.send.mockReturnValue(controller);
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('private'));
    const event = mocks.send.mock.calls[0][1];
    act(() => event({ type: 'CONTENT', content: 'secret' }));
    hook.unmount();
    act(changeEpoch);
    expect(controller.signal.aborted).toBe(true);
    const next = renderHook(() => useAiChat());
    expect(next.result.current.liveReply.getSnapshot().content).toBe('');
    expect(next.result.current.messages).toEqual([]);
    await act(async () => {});
  });

  it.each(['resolve', 'reject'] as const)('does not finalize with new credentials when save %s arrives late', async (outcome) => {
    let resolve!: (value: unknown) => void;
    let reject!: (error: Error) => void;
    mocks.save.mockReturnValue(new Promise((res, rej) => { resolve = res; reject = rej; }));
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('private'));
    const [, event, , complete] = mocks.send.mock.calls[0];
    act(() => { event({ type: 'SESSION', sessionId: 'old-id' }); event({ type: 'THINKING', content: 'private' }); complete(); });
    expect(mocks.save).toHaveBeenCalledOnce();
    act(changeEpoch);
    await act(async () => { if (outcome === 'resolve') resolve({ code: 200 }); else reject(new Error('late')); });
    expect(mocks.messages).not.toHaveBeenCalled();
    expect(hook.result.current.messages).toEqual([]);
  });

  it('clears a completed stream cached while the hook is unmounted', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('private'));
    const [, event, , complete] = mocks.send.mock.calls[0];
    act(() => { event({ type: 'SESSION', sessionId: 'old-id' }); event({ type: 'CONTENT', content: 'secret' }); });
    hook.unmount();
    act(() => complete());
    act(changeEpoch);
    const next = renderHook(() => useAiChat());
    expect(next.result.current.currentSessionId).toBeNull();
    expect(next.result.current.messages).toEqual([]);
    await act(async () => {});
  });

  it('ignores a message response from the old epoch', async () => {
    let resolve!: (value: unknown) => void;
    mocks.messages.mockReturnValue(new Promise(res => { resolve = res; }));
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSelectSession('old-id'));
    act(changeEpoch);
    await act(async () => resolve({ code: 200, data: [{ id: 1, content: 'secret' }] }));
    expect(hook.result.current.messages).toEqual([]);
  });
});

describe('durable steer timeline', () => {
  it('offers the full request without appending a local user message', async () => {
    mocks.steer.mockResolvedValue({ code: 200, data: {
      id: 12, sessionId: 'chat', message: 'steer me', state: 'PENDING', delivery: 'steer', attempts: 0,
    } });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('chat'));
    hook.result.current.setInputValue('steer me');

    let applied: unknown;
    await act(async () => {
      applied = await hook.result.current.handleSteer({
        sessionId: 'chat', message: 'steer me', provider: 'openai', model: 'gpt', executionMode: 'PLAN',
      }, 'workspace-run');
    });

    expect(mocks.steer).toHaveBeenCalledExactlyOnceWith('chat', {
      sessionId: 'chat', message: 'steer me', provider: 'openai', model: 'gpt', executionMode: 'PLAN',
      deliveryKey: expect.stringMatching(/^[a-f\d-]{36}$/), expectedRunId: 'workspace-run',
    });
    expect(applied).toMatchObject({ id: 12, delivery: 'steer' });
    expect(hook.result.current.messages).toEqual([]);
    expect(hook.result.current.inputValue).toBe('');
  });

  it('inserts the raw STEER_APPLIED text once and refreshes the queue per event', () => {
    mocks.send.mockReturnValue(new AbortController());
    const queueRefresh = vi.fn();
    const resumed = vi.fn();
    window.addEventListener(CHAT_QUEUE_REFRESH_EVENT, queueRefresh);
    window.addEventListener('easyshell:chat-resumed', resumed);
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('question'));
    const [, event] = mocks.send.mock.calls[0];

    act(() => {
      event({ type: 'SESSION', sessionId: 'chat' });
      event({ type: 'STEER_APPLIED', messageId: 42, content: 'password=steer-secret' });
      event({ type: 'STEER_APPLIED', messageId: 42, content: 'password=steer-secret' });
    });

    const steers = hook.result.current.messages.filter(message => message.id === 42);
    expect(steers).toHaveLength(1);
    expect(steers[0]).toMatchObject({ role: 'user', content: 'password=steer-secret', sessionId: 'chat' });
    expect(queueRefresh).toHaveBeenCalledTimes(2);
    expect(queueRefresh.mock.calls[0][0]).toMatchObject({ detail: { sessionId: 'chat' } });
    expect(resumed).not.toHaveBeenCalled();
    window.removeEventListener(CHAT_QUEUE_REFRESH_EVENT, queueRefresh);
    window.removeEventListener('easyshell:chat-resumed', resumed);
  });

  it('replaces an optimistic steer with the served row on STEER_APPLIED', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleSelectSession('chat'); });
    act(() => { hook.result.current.addPendingOutgoing('steer me', 'sending', 12); });
    expect(hook.result.current.pendingMessages).toHaveLength(1);
    act(() => hook.result.current.handleSuggestedPrompt('question'));
    const [, event] = mocks.send.mock.calls[0];

    act(() => {
      event({ type: 'SESSION', sessionId: 'chat' });
      event({ type: 'STEER_APPLIED', messageId: 42, content: 'steer me' });
    });

    expect(hook.result.current.pendingMessages).toEqual([]);
    expect(hook.result.current.messages.map(message => message.id)).toContain(42);
  });

  it('keeps an optimistic send-now turn until authoritative history contains it', async () => {
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleSelectSession('chat'); });
    let pending: ReturnType<typeof hook.result.current.addPendingOutgoing> = null;
    act(() => { pending = hook.result.current.addPendingOutgoing('send now', 'sending', 12); });

    expect(pending).toMatchObject({ content: 'send now', pendingState: 'sending', queueItemId: 12 });
    expect(hook.result.current.pendingMessages).toHaveLength(1);

    mocks.messages.mockResolvedValue({ code: 200, data: [{
      id: 7, sessionId: 'chat', role: 'user', content: 'send now', createdAt: '2026-11-18T10:01:31',
    }] });
    await act(async () => { await hook.result.current.reloadCurrentSessionHistory(); });

    expect(hook.result.current.messages.map(message => message.id)).toEqual([7]);
    expect(hook.result.current.pendingMessages).toEqual([]);
  });

  it('ignores unknown event types without touching the timeline', () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('question'));
    const [, event] = mocks.send.mock.calls[0];
    act(() => {
      event({ type: 'SESSION', sessionId: 'chat' });
      event({ type: 'FUTURE_EVENT' as never, content: 'ignored' });
    });

    expect(hook.result.current.messages.map(message => message.content)).toEqual(['question']);
    expect(mocks.error).not.toHaveBeenCalled();
  });
});

describe('chat stream view lifecycle', () => {
  it('rejects callbacks from a new chat after selecting a session, even before rerender', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.setInputValue('old draft'));
    const { handleSend, handleSuggestedPrompt } = hook.result.current;
    act(() => {
      hook.result.current.handleSelectSession('a');
      handleSend();
      handleSuggestedPrompt('old prompt');
    });
    expect(mocks.send).not.toHaveBeenCalled();
    expect(hook.result.current.inputValue).toBe('');
    act(() => hook.result.current.handleNewChat());
    expect(hook.result.current.inputValue).toBe('old draft');
    await act(async () => {});
  });

  it('rejects same-epoch A → B → A callbacks including retry', async () => {
    mocks.send.mockReturnValue(new AbortController());
    mocks.messages.mockResolvedValue({ code: 200, data: [
      { id: 1, role: 'user', content: 'question' },
      { id: 2, role: 'assistant', content: 'answer' },
    ] });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('a'));
    act(() => hook.result.current.setInputValue('draft'));
    const { handleSend, handleSuggestedPrompt, handleRetry } = hook.result.current;
    await act(async () => hook.result.current.handleSelectSession('b'));
    await act(async () => hook.result.current.handleSelectSession('a'));
    act(() => { handleSend(); handleSuggestedPrompt('old'); handleRetry(); });
    expect(mocks.send).not.toHaveBeenCalled();
    expect(hook.result.current.messages.map(m => m.content)).toEqual(['question', 'answer']);
    expect(hook.result.current.inputValue).toBe('draft');
  });

  it('rejects callbacks after unmount', async () => {
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.setInputValue('draft'));
    const { handleSend, handleSuggestedPrompt, handleRetry } = hook.result.current;
    hook.unmount();
    act(() => { handleSend(); handleSuggestedPrompt('old'); handleRetry(); });
    expect(mocks.send).not.toHaveBeenCalled();
    await act(async () => {});
  });

  it('keeps messages unchanged when retry is blocked and reuses the last user message when allowed', async () => {
    let finishDelete!: (value: unknown) => void;
    mocks.deleteSession.mockReturnValue(new Promise(resolve => { finishDelete = resolve; }));
    mocks.send.mockReturnValue(new AbortController());
    mocks.messages.mockResolvedValue({ code: 200, data: [
      { id: 1, role: 'user', content: 'question' },
      { id: 2, role: 'assistant', content: 'answer' },
    ] });
    const hook = renderHook(() => useAiChat());
    await act(async () => hook.result.current.handleSelectSession('a'));
    act(() => { void hook.result.current.handleDeleteSession('b'); hook.result.current.handleRetry(); });
    expect(mocks.send).not.toHaveBeenCalled();
    expect(hook.result.current.messages.map(m => m.content)).toEqual(['question', 'answer']);
    await act(async () => finishDelete({ code: 403 }));
    act(() => hook.result.current.handleRetry());
    expect(mocks.send).toHaveBeenCalledOnce();
    expect(mocks.send.mock.calls[0][0]).toMatchObject({ sessionId: 'a', message: 'question' });
    expect(hook.result.current.messages.map(m => m.content)).toEqual(['question']);
  });

  it.each(['before rerender', 'after rerender'] as const)('rejects retry from the snapshot before finalize %s', async timing => {
    let finishMessages!: (value: unknown) => void;
    mocks.messages.mockReturnValue(new Promise(resolve => { finishMessages = resolve; }));
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('question'));
    const [, event, , complete] = mocks.send.mock.calls[0];
    await act(async () => { event({ type: 'SESSION', sessionId: 'a' }); event({ type: 'CONTENT', content: 'local answer' }); complete(); });
    const oldRetry = hook.result.current.handleRetry;
    act(() => hook.result.current.setInputValue('keep draft'));
    const serverMessages = [
      { id: 1, role: 'user', content: 'server question' },
      { id: 2, role: 'assistant', content: 'server answer' },
    ];
    await act(async () => {
      finishMessages({ code: 200, data: serverMessages });
      await new Promise(resolve => setTimeout(resolve, 0));
      if (timing === 'before rerender') oldRetry();
    });
    if (timing === 'after rerender') act(() => oldRetry());
    expect(mocks.send).toHaveBeenCalledTimes(1);
    expect(hook.result.current.messages).toEqual(serverMessages);
    expect(hook.result.current.inputValue).toBe('keep draft');
    expect(hook.result.current.loading).toBe(false);
    expect(hook.result.current.isStreaming).toBe(false);
    act(() => hook.result.current.handleRetry());
    expect(mocks.send).toHaveBeenCalledTimes(2);
    expect(mocks.send.mock.calls[1][0]).toMatchObject({ sessionId: 'a', message: 'server question' });
    expect(hook.result.current.messages.map(m => m.content)).toEqual(['server question']);
  });

  it.each([
    ['send', 'before rerender'], ['send', 'after rerender'],
    ['suggested prompt', 'before rerender'], ['suggested prompt', 'after rerender'],
  ] as const)('rejects stale %s after finalize %s and permits the fresh callback', async (kind, timing) => {
    let finishMessages!: (value: unknown) => void;
    mocks.messages.mockReturnValue(new Promise(resolve => { finishMessages = resolve; }));
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('question'));
    const [, event, , complete] = mocks.send.mock.calls[0];
    await act(async () => { event({ type: 'SESSION', sessionId: 'a' }); event({ type: 'CONTENT', content: 'local answer' }); complete(); });
    act(() => hook.result.current.setInputValue('keep draft'));
    const { handleSend, handleSuggestedPrompt } = hook.result.current;
    const staleSend = () => kind === 'send' ? handleSend() : handleSuggestedPrompt('suggestion');
    const serverMessages = [
      { id: 1, role: 'user', content: 'server question' },
      { id: 2, role: 'assistant', content: 'server answer' },
    ];
    await act(async () => {
      finishMessages({ code: 200, data: serverMessages });
      await new Promise(resolve => setTimeout(resolve, 0));
      if (timing === 'before rerender') staleSend();
    });
    if (timing === 'after rerender') act(staleSend);
    expect(mocks.send).toHaveBeenCalledTimes(1);
    expect(hook.result.current.messages).toEqual(serverMessages);
    expect(hook.result.current.inputValue).toBe('keep draft');
    expect(hook.result.current.loading).toBe(false);
    expect(hook.result.current.isStreaming).toBe(false);
    act(() => kind === 'send' ? hook.result.current.handleSend() : hook.result.current.handleSuggestedPrompt('suggestion'));
    expect(mocks.send).toHaveBeenCalledTimes(2);
    expect(mocks.send.mock.calls[1][0]).toMatchObject({ sessionId: 'a', message: kind === 'send' ? 'keep draft' : 'suggestion' });
    expect(hook.result.current.messages.map(m => m.content)).toEqual(['server question', 'server answer', kind === 'send' ? 'keep draft' : 'suggestion']);
  });

  it('permits only one stream across views and hook instances, including synchronous sends', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const first = renderHook(() => useAiChat());
    const second = renderHook(() => useAiChat());
    act(() => {
      first.result.current.handleSuggestedPrompt('one');
      first.result.current.handleSuggestedPrompt('two');
      second.result.current.handleSuggestedPrompt('three');
    });
    expect(mocks.send).toHaveBeenCalledTimes(1);
    await act(async () => {});
  });

  it('ignores out-of-order message responses after switching or starting a new chat', async () => {
    const pending: Array<(value: unknown) => void> = [];
    mocks.messages.mockImplementation(() => new Promise(resolve => pending.push(resolve)));
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSelectSession('a'));
    act(() => hook.result.current.handleSelectSession('b'));
    await act(async () => pending[1]({ code: 200, data: [{ id: 2, content: 'b' }] }));
    await act(async () => pending[0]({ code: 200, data: [{ id: 1, content: 'a' }] }));
    expect(hook.result.current.messages[0].content).toBe('b');
    act(() => hook.result.current.handleSelectSession('a'));
    act(() => hook.result.current.handleNewChat());
    await act(async () => pending[2]({ code: 200, data: [{ id: 1, content: 'a' }] }));
    expect(hook.result.current.messages).toEqual([]);
  });

  it('keeps background events out of the view and restores their snapshot on return', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('hello'));
    const [, event, , complete] = mocks.send.mock.calls[0];
    act(() => event({ type: 'SESSION', sessionId: 'a' }));
    act(() => hook.result.current.handleSelectSession('b'));
    await act(async () => {});
    act(() => {
      event({ type: 'CONTENT', content: 'background' });
      event({ type: 'THINKING', content: 'thought' });
      event({ type: 'STEP_CHECKPOINT', stepIndex: 3 });
      event({ type: 'SESSION', sessionId: 'a' });
    });
    expect(hook.result.current.currentSessionId).toBe('b');
    expect(hook.result.current.liveReply.getSnapshot().content).toBe('');
    act(() => hook.result.current.handleSelectSession('a'));
    expect(hook.result.current.liveReply.getSnapshot().content).toBe('background');
    expect(hook.result.current.streamingThinkingLog).toContain('thought');
    act(() => hook.result.current.handleNewChat());
    act(() => complete());
    expect(hook.result.current.messages).toEqual([]);
    act(() => hook.result.current.handleSelectSession('a'));
    expect(hook.result.current.messages.map(m => m.content)).toContain('background');
    await act(async () => {});
  });

  it.each(['switch session', 'change account'])('fences a scheduled reply publication after %s', async boundary => {
    vi.stubEnv('MODE', 'production');
    vi.useFakeTimers();
    const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(false);
    try {
      mocks.send.mockReturnValue(new AbortController());
      const hook = renderHook(() => useAiChat());
      act(() => hook.result.current.handleSuggestedPrompt('inspect'));
      const [, event] = mocks.send.mock.calls[0];
      const reply = hook.result.current.liveReply;
      const empty = reply.getSnapshot();
      const publish = vi.fn();
      const unsubscribe = reply.subscribe(publish);
      act(() => {
        event({ type: 'SESSION', sessionId: 'a' });
        event({ type: 'CONTENT', sessionId: 'a', content: 'pending' });
      });
      expect(publish).not.toHaveBeenCalled();
      if (boundary === 'switch session') act(() => hook.result.current.handleSelectSession('b'));
      else act(changeEpoch);
      await act(async () => { vi.advanceTimersByTime(50); });
      expect(hook.result.current.liveReply).toBe(reply);
      expect(reply.getSnapshot()).toBe(empty);
      expect(publish).not.toHaveBeenCalled();
      if (boundary === 'switch session') {
        act(() => hook.result.current.handleSelectSession('a'));
        expect(publish).toHaveBeenCalledOnce();
        expect(reply.getSnapshot().content).toBe('pending');
      }
      unsubscribe();
    } finally {
      act(() => { vi.advanceTimersByTime(50); });
      hidden.mockRestore();
      vi.unstubAllEnvs();
      vi.useRealTimers();
    }
  });

  it('delivers completion to a remounted subscriber', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const first = renderHook(() => useAiChat());
    act(() => first.result.current.handleSuggestedPrompt('hello'));
    const [, event, , complete] = mocks.send.mock.calls[0];
    act(() => event({ type: 'SESSION', sessionId: 'a' }));
    first.unmount();
    const second = renderHook(() => useAiChat(), { reactStrictMode: true });
    expect(second.result.current.currentSessionId).toBe('a');
    expect(second.result.current.isStreaming).toBe(true);
    act(() => { event({ type: 'CONTENT', content: 'answer' }); complete(); });
    expect(second.result.current.isStreaming).toBe(false);
    expect(second.result.current.messages.map(m => m.content)).toContain('answer');
    await act(async () => {});
  });

  it('marks unfinished tool calls cancelled on a local stop', () => {
    const controller = new AbortController();
    mocks.send.mockReturnValue(controller);
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('inspect'));
    const [, event] = mocks.send.mock.calls[0];
    act(() => {
      event({ type: 'SESSION', sessionId: 'a' });
      event({ type: 'TOOL_CALL', toolName: 'inspect', toolArgs: '{}', metadata: { callId: 'open-call' } });
    });
    act(() => hook.result.current.handleStop());
    const assistant = hook.result.current.messages.at(-1);
    expect(assistant?.role).toBe('assistant');
    expect(hook.result.current.processDataMap[assistant!.id].toolCalls[0].partStatus).toBe('CANCELLED');
    expect(controller.signal.aborted).toBe(true);
  });

  it('stop aborts locally and ignores callbacks from the stopped stream', async () => {
    const controller = new AbortController();
    mocks.send.mockReturnValue(controller);
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('hello'));
    const [, event, , complete] = mocks.send.mock.calls[0];
    act(() => { event({ type: 'SESSION', sessionId: 'a' }); event({ type: 'CONTENT', content: 'partial' }); });
    act(() => hook.result.current.handleStop());
    expect(controller.signal.aborted).toBe(true);
    act(() => { event({ type: 'CONTENT', content: 'late' }); complete(); });
    expect(hook.result.current.messages.at(-1)?.content).toContain('partial');
    expect(hook.result.current.messages.at(-1)?.content).not.toContain('late');
    await act(async () => {});
  });
});


describe('concurrent subscribers and request ordering', () => {
  it('blocks deletion across hooks while the stream ID is unknown or matches, and allows it after stop', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const first = renderHook(() => useAiChat());
    const second = renderHook(() => useAiChat());
    act(() => first.result.current.handleSuggestedPrompt('hello'));
    const [, event, , complete] = mocks.send.mock.calls[0];
    await act(async () => second.result.current.handleDeleteSession('a'));
    expect(mocks.deleteSession).not.toHaveBeenCalled();
    act(() => event({ type: 'SESSION', sessionId: 'a' }));
    await act(async () => second.result.current.handleDeleteSession('a'));
    expect(mocks.deleteSession).not.toHaveBeenCalled();
    expect(mocks.warning).toHaveBeenCalledTimes(2);
    await act(async () => second.result.current.handleDeleteSession('b'));
    expect(mocks.deleteSession).toHaveBeenCalledWith('b');
    act(() => first.result.current.handleStop());
    await act(async () => first.result.current.handleDeleteSession('a'));
    act(() => complete());
    expect(mocks.deleteSession).toHaveBeenCalledWith('a');
    first.unmount();
    second.unmount();
    const next = renderHook(() => useAiChat());
    expect(next.result.current.currentSessionId).toBeNull();
    expect(next.result.current.messages).toEqual([]);
  });

  it.each(['resolve', 'reject'] as const)('blocks cross-hook sends during a pending delete and releases on %s', async outcome => {
    let resolve!: (value: unknown) => void;
    let reject!: (error: Error) => void;
    mocks.deleteSession.mockReturnValue(new Promise((res, rej) => { resolve = res; reject = rej; }));
    mocks.send.mockReturnValue(new AbortController());
    const first = renderHook(() => useAiChat());
    const second = renderHook(() => useAiChat());
    act(() => { void first.result.current.handleDeleteSession('a'); second.result.current.handleSuggestedPrompt('hello'); });
    expect(mocks.send).not.toHaveBeenCalled();
    expect(mocks.warning).toHaveBeenCalledOnce();
    await act(async () => { if (outcome === 'resolve') resolve({ code: 200 }); else reject(new Error('failed')); });
    act(() => second.result.current.handleSuggestedPrompt('hello'));
    expect(mocks.send).toHaveBeenCalledOnce();
  });

  it('keeps other subscribers attached when one switches away or unmounts, and broadcasts stop', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const first = renderHook(() => useAiChat());
    act(() => first.result.current.handleSuggestedPrompt('hello'));
    const [, event] = mocks.send.mock.calls[0];
    act(() => event({ type: 'SESSION', sessionId: 'a' }));
    const second = renderHook(() => useAiChat());
    const third = renderHook(() => useAiChat());
    act(() => second.result.current.handleNewChat());
    third.unmount();
    act(() => event({ type: 'CONTENT', content: 'partial' }));
    expect(first.result.current.liveReply.getSnapshot().content).toBe('partial');
    act(() => second.result.current.handleSelectSession('a'));
    act(() => first.result.current.handleStop());
    for (const hook of [first, second]) {
      expect(hook.result.current.isStreaming).toBe(false);
      expect(hook.result.current.messages.at(-1)?.content).toContain('partial');
      expect(hook.result.current.messages.at(-1)?.content).toContain('chat.stopped');
    }
    await act(async () => {});
  });

  it('does not let a prior run overwrite the cached result of a newer run in the same session', async () => {
    const pending: Array<(value: unknown) => void> = [];
    mocks.messages.mockImplementation(() => new Promise(resolve => pending.push(resolve)));
    mocks.send.mockReturnValue(new AbortController());
    const first = renderHook(() => useAiChat());
    act(() => first.result.current.handleSuggestedPrompt('first'));
    const [, event1, , complete1] = mocks.send.mock.calls[0];
    await act(async () => { event1({ type: 'SESSION', sessionId: 'a' }); event1({ type: 'CONTENT', content: 'old' }); complete1(); });
    act(() => first.result.current.handleSuggestedPrompt('second'));
    const [, event2, , complete2] = mocks.send.mock.calls[1];
    act(() => event2({ type: 'CONTENT', content: 'new' }));
    first.unmount();
    act(() => complete2());
    await act(async () => pending[0]({ code: 200, data: [{ id: 9, content: 'stale' }] }));
    const next = renderHook(() => useAiChat());
    expect(next.result.current.messages.map(m => m.content)).toContain('new');
    expect(next.result.current.messages.map(m => m.content)).not.toContain('stale');
    await act(async () => {});
  });

  it.each(['resolve', 'reject'] as const)('ignores a delete %s after epoch change', async outcome => {
    let resolve!: (value: unknown) => void;
    let reject!: (error: Error) => void;
    mocks.deleteSession.mockReturnValue(new Promise((res, rej) => { resolve = res; reject = rej; }));
    const hook = renderHook(() => useAiChat());
    act(() => { void hook.result.current.handleDeleteSession('a'); });
    act(changeEpoch);
    act(() => hook.result.current.handleSelectSession('a'));
    await act(async () => { if (outcome === 'resolve') resolve({ code: 200 }); else reject(new Error('late')); });
    expect(hook.result.current.currentSessionId).toBe('a');
    expect(mocks.sessions).toHaveBeenCalledTimes(2);
  });

  it('does not allow an older session list to replace the post-delete list', async () => {
    const pending: Array<(value: unknown) => void> = [];
    mocks.sessions.mockImplementation(() => new Promise(resolve => pending.push(resolve)));
    const hook = renderHook(() => useAiChat());
    await act(async () => { await hook.result.current.handleDeleteSession('a'); });
    expect(pending).toHaveLength(2);
    await act(async () => pending[1]({ code: 200, data: [{ id: 'new' }] }));
    await act(async () => pending[0]({ code: 200, data: [{ id: 'old' }] }));
    expect(hook.result.current.sessions.map(s => s.id)).toEqual(['new']);
    expect(hook.result.current.loadingSessions).toBe(false);
  });
});

describe('deletion and completion races', () => {
  it('refreshes every subscriber and rejects all pre-delete list responses', async () => {
    const pending: Array<(value: unknown) => void> = [];
    mocks.sessions.mockImplementation(() => new Promise(resolve => pending.push(resolve)));
    const first = renderHook(() => useAiChat());
    const second = renderHook(() => useAiChat());
    await act(async () => first.result.current.handleDeleteSession('a'));
    expect(pending).toHaveLength(4);
    await act(async () => {
      pending[2]({ code: 200, data: [{ id: 'fresh-1' }] });
      pending[3]({ code: 200, data: [{ id: 'fresh-2' }] });
      pending[0]({ code: 200, data: [{ id: 'stale-1' }] });
      pending[1]({ code: 200, data: [{ id: 'stale-2' }] });
    });
    expect(first.result.current.sessions.map(s => s.id)).toEqual(['fresh-1']);
    expect(second.result.current.sessions.map(s => s.id)).toEqual(['fresh-2']);
  });

  it.each(['success', 'failure'] as const)('waits for a matching deletion before applying a finalize response (%s)', async outcome => {
    let finishDelete!: (value: unknown) => void;
    let finishMessages!: (value: unknown) => void;
    mocks.deleteSession.mockReturnValue(new Promise(resolve => { finishDelete = resolve; }));
    mocks.messages.mockReturnValue(new Promise(resolve => { finishMessages = resolve; }));
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('hello'));
    const [, event, , complete] = mocks.send.mock.calls[0];
    await act(async () => { event({ type: 'SESSION', sessionId: 'a' }); complete(); });
    act(() => { void hook.result.current.handleDeleteSession('a'); });
    await act(async () => finishMessages({ code: 200, data: [{ id: 1, content: 'server' }] }));
    expect(hook.result.current.messages.map(m => m.content)).not.toContain('server');
    await act(async () => finishDelete({ code: outcome === 'success' ? 200 : 403 }));
    expect(hook.result.current.messages.map(m => m.content).includes('server')).toBe(outcome === 'failure');
  });

  it('finalizes while an unrelated deletion remains pending', async () => {
    let finishDelete!: (value: unknown) => void;
    mocks.deleteSession.mockReturnValue(new Promise(resolve => { finishDelete = resolve; }));
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('hello'));
    const [, event, , complete] = mocks.send.mock.calls[0];
    act(() => { event({ type: 'SESSION', sessionId: 'a' }); void hook.result.current.handleDeleteSession('b'); });
    await act(async () => complete());
    expect(mocks.messages).toHaveBeenCalledWith('a');
    await act(async () => finishDelete({ code: 200 }));
  });

  it.each(['failure', 'success', 'epoch'] as const)('rechecks a matching deletion before starting finalize (%s)', async outcome => {
    let finishSave!: (value: unknown) => void;
    let finishDelete!: (value: unknown) => void;
    mocks.save.mockReturnValue(new Promise(resolve => { finishSave = resolve; }));
    mocks.deleteSession.mockReturnValue(new Promise(resolve => { finishDelete = resolve; }));
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('hello'));
    const [, event, , complete] = mocks.send.mock.calls[0];
    act(() => { event({ type: 'SESSION', sessionId: 'a' }); event({ type: 'THINKING', content: 'thought' }); complete(); });
    act(() => { void hook.result.current.handleDeleteSession('a'); });
    await act(async () => finishSave({ code: 200 }));
    expect(mocks.messages).not.toHaveBeenCalled();
    if (outcome === 'epoch') act(changeEpoch);
    await act(async () => finishDelete({ code: outcome === 'success' ? 200 : 403 }));
    expect(mocks.messages).toHaveBeenCalledTimes(outcome === 'failure' ? 1 : 0);
  });
  it('reloads sessions after an epoch change without letting the old request win', async () => {
    const pending: Array<(value: unknown) => void> = [];
    mocks.sessions.mockImplementation(() => new Promise(resolve => pending.push(resolve)));
    const hook = renderHook(() => useAiChat());
    expect(hook.result.current.loadingSessions).toBe(true);
    act(changeEpoch);
    expect(pending).toHaveLength(2);
    await act(async () => pending[1]({ code: 200, data: [{ id: 'new' }] }));
    await act(async () => pending[0]({ code: 200, data: [{ id: 'old' }] }));
    expect(hook.result.current.sessions.map(s => s.id)).toEqual(['new']);
    expect(hook.result.current.loadingSessions).toBe(false);
  });

  it('broadcasts successful deletion and invalidates another hook’s pending message load and stale sender', async () => {
    let resolveMessages!: (value: unknown) => void;
    mocks.messages.mockReturnValue(new Promise(resolve => { resolveMessages = resolve; }));
    mocks.send.mockReturnValue(new AbortController());
    const first = renderHook(() => useAiChat());
    const second = renderHook(() => useAiChat());
    act(() => second.result.current.handleSelectSession('a'));
    const staleSend = second.result.current.handleSuggestedPrompt;
    await act(async () => first.result.current.handleDeleteSession('a'));
    await act(async () => resolveMessages({ code: 200, data: [{ id: 1, content: 'deleted' }] }));
    act(() => staleSend('should not send'));
    expect(second.result.current.currentSessionId).toBeNull();
    expect(second.result.current.messages).toEqual([]);
    expect(mocks.send).not.toHaveBeenCalled();
  });

  it('does not broadcast a business-level delete failure', async () => {
    mocks.deleteSession.mockResolvedValue({ code: 403 });
    const first = renderHook(() => useAiChat());
    const second = renderHook(() => useAiChat());
    act(() => second.result.current.handleSelectSession('a'));
    await act(async () => first.result.current.handleDeleteSession('a'));
    expect(second.result.current.currentSessionId).toBe('a');
  });

  it.each(['delete', 'new run'] as const)('does not issue old finalize after %s while save is pending', async scenario => {
    let resolveSave!: (value: unknown) => void;
    mocks.save.mockReturnValue(new Promise(resolve => { resolveSave = resolve; }));
    mocks.send.mockReturnValue(new AbortController());
    const hook = renderHook(() => useAiChat());
    act(() => hook.result.current.handleSuggestedPrompt('first'));
    const [, event, , complete] = mocks.send.mock.calls[0];
    act(() => { event({ type: 'SESSION', sessionId: 'a' }); event({ type: 'THINKING', content: 'thinking' }); complete(); });
    if (scenario === 'delete') await act(async () => hook.result.current.handleDeleteSession('a'));
    else {
      await act(async () => {});
      act(() => hook.result.current.handleSuggestedPrompt('second'));
    }
    await act(async () => resolveSave({ code: 200 }));
    expect(mocks.messages).not.toHaveBeenCalled();
  });

  it('retains a stopped snapshot for multiple later consumers', async () => {
    mocks.send.mockReturnValue(new AbortController());
    const first = renderHook(() => useAiChat());
    act(() => first.result.current.handleSuggestedPrompt('hello'));
    const [, event] = mocks.send.mock.calls[0];
    act(() => { event({ type: 'SESSION', sessionId: 'a' }); event({ type: 'CONTENT', content: 'partial' }); });
    act(() => first.result.current.handleStop());
    first.unmount();
    const second = renderHook(() => useAiChat());
    const third = renderHook(() => useAiChat());
    expect(second.result.current.messages.at(-1)?.content).toContain('partial');
    expect(third.result.current.messages.at(-1)?.content).toContain('partial');
    await act(async () => {});
  });
});
