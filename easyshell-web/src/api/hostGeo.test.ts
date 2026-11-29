import { beforeEach, describe, expect, it, vi } from 'vitest';
import request from './request';
import { getHostGeo } from './hostGeo';
import type { HostGeo } from '../types/hostGeo';

vi.mock('./request', () => ({ default: { get: vi.fn() } }));

describe('getHostGeo', () => {
  beforeEach(() => vi.clearAllMocks());

  it('reads a stored host without supplying an IP or query parameters', async () => {
    const data: HostGeo = {
      agentId: 'host', addressSource: 'agent_report', addressScope: 'public',
      countryCode: null, region: null, city: null, source: 'unknown',
      databaseVersion: null, lookedUpAt: null, unknownReason: 'NO_OFFLINE_DATABASE',
    };
    const response = { code: 200, data };
    vi.mocked(request.get).mockResolvedValue(response);
    expect(await getHostGeo('host')).toBe(response);
    expect(request.get).toHaveBeenCalledExactlyOnceWith('/v1/host/host/geo');
  });

  it('encodes the host ID as a single path segment', async () => {
    await getHostGeo('host/other?ip=8.8.8.8#fragment');
    expect(request.get).toHaveBeenCalledExactlyOnceWith('/v1/host/host%2Fother%3Fip%3D8.8.8.8%23fragment/geo');
  });

  it('propagates denied reads without inventing location data', async () => {
    const denied = new Error('denied');
    vi.mocked(request.get).mockRejectedValue(denied);
    await expect(getHostGeo('host')).rejects.toBe(denied);
  });
});
