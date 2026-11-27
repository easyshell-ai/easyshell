import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, renderHook } from '@testing-library/react';
import { useAiChat } from './useAiChat';

const mocks = vi.hoisted(() => ({ epoch: 0, listeners: new Set<() => void>(), recovery: vi.fn(), send: vi.fn(), error: vi.fn() }));
vi.mock('../api/auth', () => ({ getMe: vi.fn().mockResolvedValue({ code: 200, data: { id: 1 } }) }));
vi.mock('../api/agent', () => ({ getAgentDefaults: vi.fn().mockResolvedValue({ code: 200, data: {
  defaultAgentKey: 'expert', slots: [{ key: 'expert', displayName: 'Expert', canBePrimary: true }],
} }) }));
vi.mock('../api/request', () => ({ getSessionEpoch: () => mocks.epoch, subscribeSessionEpoch: (listener: () => void) => {
  mocks.listeners.add(listener); return () => { mocks.listeners.delete(listener); };
} }));
vi.mock('../api/ai', () => ({
  getChatSessions: vi.fn().mockResolvedValue({ code: 200, data: [] }), getChatMessages: vi.fn(),
  getChatRecovery: mocks.recovery, sendChatRunStream: mocks.send,
  stopChatRun: vi.fn(), sendChatStream: vi.fn(), deleteChatSession: vi.fn(), approveExecution: vi.fn(), rejectExecution: vi.fn(),
  saveProcessData: vi.fn(), confirmPlan: vi.fn(), rejectPlan: vi.fn(), approveCheckpoint: vi.fn(), rejectCheckpoint: vi.fn(),
}));
vi.mock('../api/cluster', () => ({ getClusterList: vi.fn().mockResolvedValue({ code: 200, data: [] }), getClusterDetail: vi.fn() }));
vi.mock('../api/host', () => ({ getHostList: vi.fn().mockResolvedValue({ code: 200, data: [] }) }));
vi.mock('antd', () => ({ Input: { TextArea: () => null }, theme: { useToken: () => ({ token: {} }) }, message: { error: mocks.error, warning: vi.fn(), success: vi.fn() } }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
const run = { runId: 'context-run', sessionId: 'session', status: 'RUNNING', oldestSequence: 1, latestSequence: 0,
  content: '', contentTruncated: false, events: [], recoveryScope: 'PROCESS_LOCAL' };
beforeEach(() => {
  mocks.recovery.mockReset().mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: [], run } });
  mocks.send.mockReset().mockReturnValue(new AbortController());
  mocks.error.mockReset();
});
afterEach(() => { cleanup(); act(() => { mocks.epoch++; mocks.listeners.forEach(listener => listener()); }); });

it('invalidates completed cache and reloads active history through GET recovery without submitting', async () => {
  const hook = renderHook(() => useAiChat());
  await act(async () => hook.result.current.handleSelectSession('session'));
  await act(async () => {
    mocks.send.mock.calls[0][6]({ ...run, content: 'excluded completed answer' });
    mocks.send.mock.calls[0][3]();
  });
  expect(hook.result.current.messages.at(-1)?.content).toBe('excluded completed answer');
  const active = [{ id: 21, sessionId: 'session', sourceSessionId: 'origin', role: 'user', content: 'active context', createdAt: '' }];
  mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: active, run: null } });
  await act(async () => hook.result.current.reloadCurrentSessionHistory());
  expect(hook.result.current.messages).toEqual(active);
  expect(hook.result.current.processDataMap).toEqual({});
  await act(async () => hook.result.current.handleSelectSession('session'));
  expect(mocks.recovery).toHaveBeenCalledTimes(4);
  expect(hook.result.current.messages).toEqual(active);
  expect(mocks.send.mock.calls.every(call => call[0] === null)).toBe(true);
});

it('does not refresh or submit while the same session stream is active', async () => {
  const hook = renderHook(() => useAiChat());
  await act(async () => hook.result.current.handleSelectSession('session'));
  await act(async () => hook.result.current.reloadCurrentSessionHistory());
  expect(mocks.recovery).toHaveBeenCalledTimes(1);
  expect(mocks.send).toHaveBeenCalledOnce();
  expect(mocks.send.mock.calls[0][0]).toBeNull();
});

it('blocks a new submission after a context refresh GET fails', async () => {
  mocks.recovery.mockResolvedValue({ code: 200, data: { sessionId: 'session', messages: [
    { id: 1, sessionId: 'session', role: 'user', content: 'excluded history', createdAt: '' },
  ], run: null } });
  const hook = renderHook(() => useAiChat());
  await act(async () => hook.result.current.handleSelectSession('session'));
  mocks.recovery.mockRejectedValue(new Error('GET offline'));
  await act(async () => hook.result.current.reloadCurrentSessionHistory());
  act(() => hook.result.current.handleSuggestedPrompt('new intent after failed refresh'));
  expect(mocks.error).toHaveBeenCalledWith('chat.loadMessagesFailed');
  expect(mocks.send).not.toHaveBeenCalled();
});
