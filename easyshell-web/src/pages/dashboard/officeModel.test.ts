import { describe, expect, it } from 'vitest';
import type { Agent, ClusterDetailVO, ClusterVO } from '../../types';
import { buildOffice, conversationUrl, hostHeat, hostMetrics, hostState, summarizeOffice } from './officeModel';
const now = Date.parse('2026-11-13T12:00:00Z');
const host = { id: 'a', status: 1, lastHeartbeat: '2026-11-13T11:59:50Z', cpuUsage: 0, memUsage: 40, diskUsage: 95 } as Agent;
describe('office facts', () => {
  it('chooses the first stable cluster, preserves empty clusters and excludes ghost members', () => {
    const clusters = [{ id: 3 }, { id: 2 }, { id: 1 }] as ClusterVO[];
    const details = new Map([[2, { agents: [host] }], [1, { agents: [host, { id: 'ghost' }] }], [3, { agents: [] }]]) as Map<number, ClusterDetailVO>;
    const office = buildOffice([host, host, { ...host, id: 'b' }], clusters, details);
    expect(office.zones.map(zone => [zone.id, zone.hosts.map(h => h.id)])).toEqual([[1, ['a']], [2, []], [3, []], [null, ['b']]]);
    expect(office.memberships.get('a')?.map(cluster => cluster.id)).toEqual([1, 2]);
  });
  it('distinguishes real zero from invalid, stale, offline, unstable and unknown readings', () => {
    expect(hostMetrics(host, now)).toEqual([0, 40, 95]);
    expect(hostHeat(host, now)).toBe(95);
    for (const changed of [{ status: 0 }, { status: 2 }, { status: 9 }, { lastHeartbeat: '' }, { lastHeartbeat: '2026-11-13T11:00:00Z' }]) {
      expect(hostMetrics({ ...host, ...changed }, now)).toEqual([null, null, null]);
    }
    expect(hostState({ ...host, lastHeartbeat: '2026-11-13T11:00:00Z' }, now)).toBe('online');
    expect(hostMetrics({ ...host, cpuUsage: NaN, memUsage: -1, diskUsage: 101 }, now)).toEqual([null, null, null]);
  });
  it('uses server heartbeat age independent of browser timezone and rejects unverified or stale metrics', () => {
    const localTime = { ...host, lastHeartbeat: '2026-11-13T21:00:00', lastHeartbeatAgeSeconds: 5, heartbeatObservedAt: now };
    expect(hostState(localTime, now)).toBe('online');
    expect(hostMetrics(localTime, now)).toEqual([0, 40, 95]);
    expect(hostMetrics(localTime, now + 86_000)).toEqual([null, null, null]);
    expect(hostMetrics({ ...localTime, lastHeartbeatAgeSeconds: null }, now)).toEqual([null, null, null]);
    expect(hostMetrics({ ...localTime, lastHeartbeatAgeSeconds: undefined }, now)).toEqual([null, null, null]);
    expect(hostMetrics({ ...localTime, lastHeartbeatAgeSeconds: -31 }, now)).toEqual([null, null, null]);
  });
  it('encodes only target IDs into chat routes', () => {
    expect(conversationUrl('host', 'a&prompt=run')).toBe('/ai/chat?targetHost=a%26prompt%3Drun');
    expect(conversationUrl('cluster', 12)).toBe('/ai/chat?targetCluster=12');
  });
  it('averages each valid fresh sample independently and counts non-online hosts', () => {
    const result = summarizeOffice([host, { ...host, id: 'b', cpuUsage: 100, memUsage: NaN, diskUsage: 5 }, { ...host, id: 'c', status: 0 }], now);
    expect(result).toEqual({ online: 2, notOnline: 1, attention: 3, averages: [50, 40, 50], counts: [2, 1, 2] });
    expect(summarizeOffice([], now).averages).toEqual([null, null, null]);
  });
});
