import { beforeEach, expect, it, vi } from 'vitest';
import request from './request';
import { getWorkspaceStatus } from './workspaceStatus';

vi.mock('./request', () => ({ default: { get: vi.fn() } }));
beforeEach(() => vi.clearAllMocks());

it('reads one global lightweight snapshot and forwards cancellation without submitting work', async () => {
  const snapshot = { code: 200, data: { serverTime: 'now', sessions: [] } };
  vi.mocked(request.get).mockResolvedValue(snapshot);
  const signal = new AbortController().signal;
  expect(await getWorkspaceStatus(signal)).toBe(snapshot);
  expect(request.get).toHaveBeenCalledExactlyOnceWith('/v1/ai/workspace/status', { signal });
});

it('preserves transport failure for an unknown UI state', async () => {
  vi.mocked(request.get).mockRejectedValue(new Error('offline'));
  await expect(getWorkspaceStatus()).rejects.toThrow('offline');
});
