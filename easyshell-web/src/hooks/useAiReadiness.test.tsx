import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { AI_READINESS_CHANGED_EVENT } from '../utils/settingsNavigation';
import { useAiReadiness } from './useAiReadiness';

const api = vi.hoisted(() => ({ epoch: 1, listeners: new Set<() => void>(), read: vi.fn() }));
vi.mock('../api/request', () => ({
  getSessionEpoch: () => api.epoch,
  subscribeSessionEpoch: (fn: () => void) => { api.listeners.add(fn); return () => api.listeners.delete(fn); },
}));
vi.mock('../api/ai', () => ({ getAiReadiness: api.read, isAiReadiness: () => true }));
afterEach(() => { cleanup(); api.read.mockReset(); });

it('coalesces settings changes and never inherits a late probe across accounts', async () => {
  let first!: (value: unknown) => void;
  let second!: (value: unknown) => void;
  api.read.mockReturnValueOnce(new Promise(resolve => { first = resolve; }))
    .mockReturnValueOnce(new Promise(resolve => { second = resolve; }))
    .mockRejectedValueOnce(new Error('unavailable'));
  const hook = renderHook(useAiReadiness);
  await act(async () => {
    await Promise.resolve();
    window.dispatchEvent(new Event(AI_READINESS_CHANGED_EVENT));
    window.dispatchEvent(new Event(AI_READINESS_CHANGED_EVENT));
  });
  expect(api.read).toHaveBeenCalledTimes(1);
  await act(async () => { first({ code: 200, data: { chatReady: false } }); });
  expect(hook.result.current.readiness).toBeNull();
  expect(api.read).toHaveBeenCalledTimes(2);
  await act(async () => { api.epoch++; api.listeners.forEach(listener => listener()); });
  await act(async () => { second({ code: 200, data: { chatReady: true } }); });
  expect(hook.result.current).toMatchObject({ readiness: null, error: true, loading: false });
  expect(api.read).toHaveBeenCalledTimes(3);
});
