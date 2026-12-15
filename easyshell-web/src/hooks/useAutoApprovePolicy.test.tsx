import { act, cleanup, renderHook, waitFor } from '@testing-library/react';
import type { PropsWithChildren } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { clearSession, getSessionEpoch } from '../api/request';
import { VerifiedSessionContext, type VerifiedSession } from '../contexts/verifiedSession';
import {
  AUTO_APPROVE_STORAGE_KEY,
  autoApproveStorageKey,
  useAutoApprovePolicy,
} from './useAutoApprovePolicy';

const api = vi.hoisted(() => ({
  get: vi.fn(),
  save: vi.fn(),
}));

vi.mock('../api/autoApprove', () => ({
  getAutoApprovePolicy: api.get,
  saveAutoApprovePolicy: api.save,
}));

function response(data: unknown) {
  return { code: 200, message: 'ok', data };
}

const userKey = autoApproveStorageKey(1);
const pagePolicy = { enabled: true, levels: ['HIGH'], mode: 'frontend' } as const;

function mountPolicy(onError?: () => void, userId = 1) {
  let session: VerifiedSession | null = { epoch: getSessionEpoch(), userId };
  const view = renderHook(() => useAutoApprovePolicy(onError), {
    wrapper: ({ children }: PropsWithChildren) =>
      <VerifiedSessionContext.Provider value={session}>{children}</VerifiedSessionContext.Provider>,
  });
  const switchAccount = (id: number | null) => {
    act(() => { clearSession(); });
    session = id == null ? null : { epoch: getSessionEpoch(), userId: id };
    view.rerender();
  };
  return { ...view, switchAccount };
}

beforeEach(() => {
  window.localStorage.clear();
  api.get.mockReset().mockResolvedValue(response({ mode: 'OFF', levels: [] }));
  api.save.mockReset().mockResolvedValue(response({ mode: 'OFF', levels: [] }));
});

afterEach(() => {
  cleanup();
  window.localStorage.clear();
  vi.clearAllMocks();
});

describe('useAutoApprovePolicy', () => {
  it('does not mark the policy ready until the server policy has been read', async () => {
    const { result } = mountPolicy();
    expect(result.current.ready).toBe(false);
    await act(async () => {});
    expect(result.current.ready).toBe(true);
  });

  it('ignores legacy enablement and only restores page settings for the verified owner across logins', async () => {
    window.localStorage.setItem(AUTO_APPROVE_STORAGE_KEY, JSON.stringify(pagePolicy));
    const { result, switchAccount } = mountPolicy();
    await act(async () => {});
    expect(result.current.policy.enabled).toBe(false);
    await act(async () => {
      await result.current.setPolicy({ enabled: true, levels: ['HIGH'], mode: 'frontend' });
    });
    expect(JSON.parse(window.localStorage.getItem(userKey)!)).toEqual(pagePolicy);
    switchAccount(null);
    expect(result.current.ready).toBe(false);
    expect(result.current.policy.enabled).toBe(false);
    switchAccount(2);
    expect(result.current.ready).toBe(false);
    await act(async () => {});
    expect(result.current.ready).toBe(true);
    expect(result.current.policy.enabled).toBe(false);
    expect(window.localStorage.getItem(autoApproveStorageKey(2))).toBeNull();
    switchAccount(1);
    await act(async () => {});
    expect(result.current.policy).toEqual(pagePolicy);
  });

  it('does not use storage or save without a valid verified account', async () => {
    window.localStorage.setItem(autoApproveStorageKey(0), JSON.stringify(pagePolicy));
    const { result } = mountPolicy(undefined, 0);
    await act(async () => {});
    expect(result.current.ready).toBe(false);
    expect(result.current.policy.enabled).toBe(false);
    expect(await result.current.setPolicy({ enabled: true, levels: ['LOW'], mode: 'backend' })).toBe(false);
    expect(await result.current.flush()).toBe(false);
    expect(api.get).not.toHaveBeenCalled();
    expect(api.save).not.toHaveBeenCalled();
  });

  it('discards late server reads across a session change', async () => {
    let release!: (value: unknown) => void;
    api.get.mockImplementationOnce(() => new Promise(resolve => { release = resolve; }));
    const { result, switchAccount } = mountPolicy();
    switchAccount(2);
    await act(async () => {});
    expect(result.current.ready).toBe(true);
    await act(async () => { release(response({ mode: 'BACKEND', levels: ['HIGH'] })); });
    expect(result.current.policy.enabled).toBe(false);
    expect(window.localStorage.getItem(userKey)).toBeNull();
    expect(window.localStorage.getItem(autoApproveStorageKey(2))).toBeNull();
  });

  it('does not reinstate revoked page permissions if the consumer leaves during a save', async () => {
    window.localStorage.setItem(userKey, JSON.stringify(pagePolicy));
    let release!: (value: unknown) => void;
    api.save.mockImplementationOnce(() => new Promise(resolve => { release = resolve; }));
    const { result, unmount } = mountPolicy();
    await act(async () => {});
    await act(async () => {
      void result.current.setPolicy({ ...result.current.policy, enabled: false });
    });
    unmount();
    await act(async () => { release({ code: 409 }); });
    const next = mountPolicy();
    await act(async () => {});
    expect(next.result.current.ready).toBe(true);
    expect(next.result.current.policy.enabled).toBe(false);
  });

  it('isolates queued writes, pending flushes, errors and captured callbacks from the next login', async () => {
    let fail!: (reason: Error) => void;
    api.save.mockImplementationOnce(() => new Promise((_, reject) => { fail = reject; }));
    const onError = vi.fn();
    const { result, switchAccount } = mountPolicy(onError);
    await act(async () => {});
    const previous = result.current;
    let flush!: Promise<boolean>;
    await act(async () => {
      void previous.setPolicy({ enabled: true, levels: ['LOW'], mode: 'frontend' });
      void previous.setPolicy({ enabled: true, levels: ['HIGH'], mode: 'backend' });
      flush = previous.flush();
    });
    expect(api.save).toHaveBeenCalledTimes(1);
    switchAccount(2);
    expect(result.current.saving).toBe(false);
    await act(async () => {});
    expect(await result.current.flush()).toBe(true);
    await act(async () => {
      fail(new Error('expired session'));
      expect(await flush).toBe(false);
      expect(await previous.setPolicy({ enabled: true, levels: ['HIGH'], mode: 'frontend' })).toBe(false);
      expect(await previous.flush()).toBe(false);
    });
    expect(onError).not.toHaveBeenCalled();
    expect(api.save).toHaveBeenCalledTimes(1);
    expect(result.current.policy.enabled).toBe(false);
    expect(window.localStorage.getItem(autoApproveStorageKey(2))).toBeNull();
  });

  it('restores a server-side backend policy over the local browser policy', async () => {
    window.localStorage.setItem(userKey, JSON.stringify({
      enabled: true,
      levels: ['LOW'],
      mode: 'frontend',
    }));
    api.get.mockResolvedValue(response({ mode: 'BACKEND', levels: ['LOW', 'MEDIUM'] }));

    const { result } = mountPolicy();
    await act(async () => {});

    expect(result.current.policy).toEqual({
      enabled: true,
      levels: ['LOW', 'MEDIUM'],
      mode: 'backend',
    });
    expect(JSON.parse(window.localStorage.getItem(userKey) || '{}')).toEqual({
      enabled: true,
      levels: ['LOW', 'MEDIUM'],
      mode: 'backend',
    });
  });

  it('clears a stale local backend mode when the server no longer has one', async () => {
    window.localStorage.setItem(userKey, JSON.stringify({
      enabled: true,
      levels: ['HIGH'],
      mode: 'backend',
    }));

    const { result } = mountPolicy();
    await act(async () => {});

    expect(result.current.policy).toEqual({
      enabled: false,
      levels: ['HIGH'],
      mode: 'frontend',
    });
  });

  it('persists page mode as OFF and server mode with its levels', async () => {
    const { result } = mountPolicy();
    await act(async () => {});

    await act(async () => {
      await result.current.setPolicy({ enabled: true, levels: ['LOW', 'HIGH'], mode: 'frontend' });
    });
    expect(api.save).toHaveBeenLastCalledWith('OFF', []);

    api.save.mockResolvedValueOnce(response({ mode: 'BACKEND', levels: ['LOW'] }));
    await act(async () => {
      await result.current.setPolicy({ enabled: true, levels: ['LOW'], mode: 'backend' });
    });
    expect(api.save).toHaveBeenLastCalledWith('BACKEND', ['LOW']);
  });

  it('rolls back to the last saved policy and reports a failed save', async () => {
    window.localStorage.setItem(userKey, JSON.stringify({
      enabled: true,
      levels: ['LOW'],
      mode: 'frontend',
    }));
    api.save.mockRejectedValueOnce(new Error('offline'));
    const onError = vi.fn();
    const { result } = mountPolicy(onError);
    await act(async () => {});

    await act(async () => {
      expect(await result.current.setPolicy({
        enabled: true,
        levels: ['LOW', 'HIGH'],
        mode: 'frontend',
      })).toBe(false);
    });

    expect(result.current.policy).toEqual({
      enabled: true,
      levels: ['LOW'],
      mode: 'frontend',
    });
    expect(JSON.parse(window.localStorage.getItem(userKey) || '{}')).toEqual({
      enabled: true,
      levels: ['LOW'],
      mode: 'frontend',
    });
    expect(onError).toHaveBeenCalledTimes(1);
  });

  it('serializes rapid policy saves and waits for the latest write', async () => {
    let releaseFirst: ((value: unknown) => void) | null = null;
    api.save
      .mockImplementationOnce(() => new Promise(resolve => { releaseFirst = resolve; }))
      .mockResolvedValueOnce(response({ mode: 'OFF', levels: [] }));

    const { result } = mountPolicy();
    await act(async () => {});

    let first: Promise<boolean> | undefined;
    let second: Promise<boolean> | undefined;
    act(() => {
      first = result.current.setPolicy({ enabled: true, levels: ['LOW'], mode: 'frontend' });
    });
    act(() => {
      second = result.current.setPolicy({ enabled: true, levels: ['LOW', 'MEDIUM'], mode: 'frontend' });
    });
    // The first write starts on the next microtask; the second must queue behind it.
    await act(async () => {});
    expect(api.save).toHaveBeenCalledTimes(1);

    await act(async () => {
      releaseFirst?.(response({ mode: 'OFF', levels: [] }));
      await Promise.all([first, second]);
    });

    expect(api.save).toHaveBeenCalledTimes(2);
    expect(result.current.policy.levels).toEqual(['LOW', 'MEDIUM']);
    await waitFor(() => expect(result.current.saving).toBe(false));
  });
});
