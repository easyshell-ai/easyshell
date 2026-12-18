import { StrictMode } from 'react';
import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { clearSession } from '../../api/request';
import { useRemote } from './remote';

afterEach(cleanup);

function deferred() {
  let resolve!: (value: string) => void;
  const promise = new Promise<string>(done => { resolve = done; });
  return { promise, resolve };
}

it('joins duplicate reads but discards a pre-write response and reconciles once', async () => {
  const old = deferred();
  const fresh = deferred();
  const load = vi.fn().mockReturnValueOnce(old.promise).mockReturnValueOnce(fresh.promise);
  const hook = renderHook(() => useRemote<string>(load, true, 'failed'), { wrapper: StrictMode });
  act(() => {
    void hook.result.current.reload();
    void hook.result.current.reload(true);
    void hook.result.current.reload(true);
  });
  expect(load).toHaveBeenCalledTimes(1);
  await act(async () => old.resolve('outdated'));
  expect(load).toHaveBeenCalledTimes(2);
  expect(hook.result.current.data).toBeUndefined();
  expect(hook.result.current.loading).toBe(true);
  await act(async () => fresh.resolve('current'));
  expect(hook.result.current).toMatchObject({ data: 'current', loading: false });
});

it('rejects a stale reload and a late response across account and visibility changes', async () => {
  const old = deferred();
  const load = vi.fn().mockReturnValueOnce(old.promise).mockResolvedValue('new account');
  const hook = renderHook((enabled: boolean) => useRemote<string>(load, enabled, 'failed'), { initialProps: true });
  const staleReload = hook.result.current.reload;
  await act(async () => clearSession());
  expect(hook.result.current.data).toBe('new account');
  await act(async () => { old.resolve('old account'); await staleReload(); });
  expect(hook.result.current.data).toBe('new account');
  hook.rerender(false);
  await act(async () => hook.result.current.reload());
  expect(hook.result.current.data).toBeUndefined();
  expect(load).toHaveBeenCalledTimes(2);
});
