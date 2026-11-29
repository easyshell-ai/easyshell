import { act, cleanup, renderHook, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  AUTO_APPROVE_STORAGE_KEY,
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
    const { result } = renderHook(() => useAutoApprovePolicy());
    expect(result.current.ready).toBe(false);
    await act(async () => {});
    expect(result.current.ready).toBe(true);
  });

  it('restores a server-side backend policy over the local browser policy', async () => {
    window.localStorage.setItem(AUTO_APPROVE_STORAGE_KEY, JSON.stringify({
      enabled: true,
      levels: ['LOW'],
      mode: 'frontend',
    }));
    api.get.mockResolvedValue(response({ mode: 'BACKEND', levels: ['LOW', 'MEDIUM'] }));

    const { result } = renderHook(() => useAutoApprovePolicy());
    await act(async () => {});

    expect(result.current.policy).toEqual({
      enabled: true,
      levels: ['LOW', 'MEDIUM'],
      mode: 'backend',
    });
    expect(JSON.parse(window.localStorage.getItem(AUTO_APPROVE_STORAGE_KEY) || '{}')).toEqual({
      enabled: true,
      levels: ['LOW', 'MEDIUM'],
      mode: 'backend',
    });
  });

  it('clears a stale local backend mode when the server no longer has one', async () => {
    window.localStorage.setItem(AUTO_APPROVE_STORAGE_KEY, JSON.stringify({
      enabled: true,
      levels: ['HIGH'],
      mode: 'backend',
    }));

    const { result } = renderHook(() => useAutoApprovePolicy());
    await act(async () => {});

    expect(result.current.policy).toEqual({
      enabled: false,
      levels: ['HIGH'],
      mode: 'frontend',
    });
  });

  it('persists page mode as OFF and server mode with its levels', async () => {
    const { result } = renderHook(() => useAutoApprovePolicy());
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
    window.localStorage.setItem(AUTO_APPROVE_STORAGE_KEY, JSON.stringify({
      enabled: true,
      levels: ['LOW'],
      mode: 'frontend',
    }));
    api.save.mockRejectedValueOnce(new Error('offline'));
    const onError = vi.fn();
    const { result } = renderHook(() => useAutoApprovePolicy(onError));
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
    expect(JSON.parse(window.localStorage.getItem(AUTO_APPROVE_STORAGE_KEY) || '{}')).toEqual({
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

    const { result } = renderHook(() => useAutoApprovePolicy());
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
