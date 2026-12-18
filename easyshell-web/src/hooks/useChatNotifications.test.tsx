import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { useChatNotifications } from './useChatNotifications';

const api = vi.hoisted(() => ({
  epoch: 1, listeners: new Set<() => void>(), read: vi.fn(), mark: vi.fn(),
}));
vi.mock('../api/request', () => ({
  getSessionEpoch: () => api.epoch,
  subscribeSessionEpoch: (fn: () => void) => { api.listeners.add(fn); return () => api.listeners.delete(fn); },
}));
vi.mock('../api/memory', () => ({ isGeneratingExperience: () => false }));
vi.mock('../api/notifications', () => ({
  CHAT_NOTIFICATIONS_CHANGED: 'notifications-changed', getChatNotifications: api.read,
  markChatNotificationsRead: api.mark, markAllChatNotificationsRead: api.mark,
}));

function page(id: string, unread = 1) {
  return { code: 200, data: { unread, items: [{ id, state: 'UNREAD' }] } };
}

beforeEach(() => {
  api.epoch = 1;
  api.read.mockReset().mockResolvedValue(page('current'));
  api.mark.mockReset();
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); vi.useRealTimers(); });

it('aborts departed reads and ignores the first A response after A/B/A', async () => {
  let finish!: (value: unknown) => void;
  api.read.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
  const hook = renderHook((id: string) => useChatNotifications(id, 'unread'), { initialProps: 'a' });
  const original = hook.result.current;
  hook.rerender('b');
  hook.rerender('a');
  await act(async () => { finish(page('stale', 99)); await original.refresh(); });
  expect(api.read.mock.calls[0][3].aborted).toBe(true);
  expect(api.read).toHaveBeenCalledTimes(3);
  expect(hook.result.current.items.map(item => item.id)).toEqual(['current']);
  expect(hook.result.current.unread).toBe(1);
});

it('ignores a previous account receipt and preserves the new mark-read owner', async () => {
  let first!: (value: unknown) => void;
  let second!: (value: unknown) => void;
  api.mark.mockReturnValueOnce(new Promise(resolve => { first = resolve; }))
    .mockReturnValueOnce(new Promise(resolve => { second = resolve; }));
  const hook = renderHook(() => useChatNotifications('a', 'unread'));
  await act(async () => {});
  act(() => { void hook.result.current.markRead('current'); void hook.result.current.markRead('current'); });
  expect(api.mark).toHaveBeenCalledTimes(1);
  await act(async () => { api.epoch++; api.listeners.forEach(listener => listener()); });
  act(() => { void hook.result.current.markRead('current'); });
  await act(async () => { first(page('old', 99)); });
  expect(hook.result.current.saving).toBe(true);
  expect(hook.result.current.unread).toBe(1);
  expect(hook.result.current.items).toHaveLength(1);
  await act(async () => { second(page('current', 0)); });
  expect(hook.result.current.items).toEqual([]);
  expect(hook.result.current.saving).toBe(false);
});

it('pauses hidden polling and skips ticks while the foreground read is pending', async () => {
  vi.useFakeTimers();
  const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(true);
  api.read.mockReturnValueOnce(new Promise(() => {}));
  renderHook(() => useChatNotifications(null, null));
  await act(async () => { await vi.advanceTimersByTimeAsync(30000); });
  expect(api.read).not.toHaveBeenCalled();
  hidden.mockReturnValue(false);
  await act(async () => {
    document.dispatchEvent(new Event('visibilitychange'));
    await vi.advanceTimersByTimeAsync(30000);
  });
  expect(api.read).toHaveBeenCalledTimes(1);
});
