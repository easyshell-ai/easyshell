import { describe, expect, it } from 'vitest';
import type { Agent, ClusterDetailVO, ClusterVO } from '../../types';
import { buildOffice, conversationUrl, hostHeat, hostMetrics, hostState } from './officeModel';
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
    expect(hostState({ ...host, lastHeartbeat: '2026-11-13T11:00:00Z' }, now)).toBe('stale');
    expect(hostMetrics({ ...host, cpuUsage: NaN, memUsage: -1, diskUsage: 101 }, now)).toEqual([null, null, null]);
  });
  it('encodes only target IDs into chat routes', () => {
    expect(conversationUrl('host', 'a&prompt=run')).toBe('/ai/chat?targetHost=a%26prompt%3Drun');
    expect(conversationUrl('cluster', 12)).toBe('/ai/chat?targetCluster=12');
  });
});
