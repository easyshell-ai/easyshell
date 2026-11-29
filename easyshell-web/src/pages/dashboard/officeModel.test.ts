import { describe, expect, it } from 'vitest';
import type { Agent, ClusterDetailVO, ClusterVO, Task } from '../../types';
import {
  activeTaskHostIds,
  buildOffice,
  computeBossMood,
  conversationUrl,
  employeeAppearance,
  employeeLocation,
  employeeMood,
  formatMemoryCompact,
  hostBottleneck,
  hostHeat,
  hostMetrics,
  hostOsBadge,
  hostState,
  sortHosts,
  summarizeOffice,
  summarizeZone,
} from './officeModel';

const now = Date.parse('2026-11-13T12:00:00Z');
const host = { id: 'a', hostname: 'alpha-1', status: 1, lastHeartbeat: '2026-11-13T11:59:50Z', cpuUsage: 0, memUsage: 40, diskUsage: 95 } as Agent;

describe('office facts', () => {
  it('chooses the first stable cluster, preserves empty clusters and excludes ghost members', () => {
    const clusters = [{ id: 3 }, { id: 2 }, { id: 1 }] as ClusterVO[];
    const details = new Map([[2, { agents: [host] }], [1, { agents: [host, { id: 'ghost' }] }], [3, { agents: [] }]]) as Map<number, ClusterDetailVO>;
    const office = buildOffice([host, host, { ...host, id: 'b' }], clusters, details);
    expect(office.zones.map(zone => [zone.id, zone.hosts.map(h => h.id)])).toEqual([[1, ['a']], [2, []], [3, []], [null, ['b']]]);
    expect(office.memberships.get('a')?.map(cluster => cluster.id)).toEqual([1, 2]);
    // Full real membership for cluster 2 still includes host a even though primary desk is in cluster 1.
    expect(office.zones[1].allMembers?.map(h => h.id)).toEqual(['a']);
  });

  it('distinguishes real zero from invalid, stale, offline, unstable and unknown readings', () => {
    expect(hostMetrics(host, now)).toEqual([0, 40, 95]);
    expect(hostHeat(host, now)).toBe(95);
    expect(hostBottleneck(host, now)).toBe('disk');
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

  it('derives employee, supervisor and boss moods strictly from real telemetry', () => {
    const calm = { ...host, id: 'calm', cpuUsage: 12, memUsage: 20, diskUsage: 30 };
    const busy = { ...host, id: 'busy', cpuUsage: 62, memUsage: 40, diskUsage: 30 };
    const offline = { ...host, id: 'off', status: 0 };
    const unstable = { ...host, id: 'uns', status: 2 };
    const stale = { ...host, id: 'stl', lastHeartbeat: '2026-11-13T10:00:00Z' };

    expect(employeeMood(calm, now)).toBe('relaxed');
    expect(employeeLocation(calm, now, false)).toBe('lounge');
    expect(employeeLocation(calm, now, true)).toBe('desk_task');
    expect(employeeMood(busy, now)).toBe('busy');
    expect(employeeLocation(busy, now, false)).toBe('desk_busy');
    expect(employeeMood(host, now)).toBe('overheated');
    expect(employeeLocation(host, now, false)).toBe('desk_hot');
    expect(employeeMood(offline, now)).toBe('offline');
    expect(employeeLocation(offline, now, false)).toBe('restroom');
    expect(employeeMood(unstable, now)).toBe('unstable');
    expect(employeeLocation(unstable, now, false)).toBe('desk_unstable');
    expect(employeeMood(stale, now)).toBe('puzzled');
    expect(employeeLocation(stale, now, false)).toBe('desk_puzzled');

    expect(summarizeZone({ id: 1, name: 'Empty', hosts: [], allMembers: [], membershipKnown: true }, now).mood).toBe('empty');
    expect(summarizeZone({ id: 2, name: 'Unk', hosts: [], allMembers: [], membershipKnown: false }, now).mood).toBe('unconfirmed');
    expect(summarizeZone({ id: 3, name: 'Calm', hosts: [calm], allMembers: [calm], membershipKnown: true }, now).mood).toBe('nominal');
    expect(summarizeZone({ id: 4, name: 'Busy', hosts: [busy], allMembers: [busy], membershipKnown: true }, now).mood).toBe('busy');
    expect(summarizeZone({ id: 5, name: 'Alert', hosts: [calm, offline], allMembers: [calm, offline], membershipKnown: true }, now).mood).toBe('alert');

    expect(computeBossMood([], summarizeOffice([], now), null)).toBe('empty');
    expect(computeBossMood([calm], summarizeOffice([calm], now), null)).toBe('relaxed');
    expect(computeBossMood([host], summarizeOffice([host], now), null)).toBe('focused');
    expect(computeBossMood([offline], summarizeOffice([offline], now), null)).toBe('alert');
    expect(computeBossMood([calm], summarizeOffice([calm], now), [{ id: 't1', status: 4 } as Task])).toBe('alert');
  });

  it('sorts hosts by attention priority, heat and natural numeric name order', () => {
    const calm = { ...host, id: 'h10', hostname: 'web-10', cpuUsage: 15, memUsage: 20, diskUsage: 20 };
    const calm2 = { ...host, id: 'h2', hostname: 'web-2', cpuUsage: 15, memUsage: 20, diskUsage: 20 };
    const hot = { ...host, id: 'h3', hostname: 'web-3', cpuUsage: 90, memUsage: 20, diskUsage: 20 };
    const off = { ...host, id: 'h4', hostname: 'web-4', status: 0 };

    expect(sortHosts([calm, hot, calm2, off], 'attention', now).map(h => h.id)).toEqual(['h4', 'h3', 'h2', 'h10']);
    expect(sortHosts([calm, hot, off], 'heat', now).map(h => h.id)).toEqual(['h3', 'h10', 'h4']);
    expect(sortHosts([calm, calm2], 'name', now).map(h => h.id)).toEqual(['h2', 'h10']);
  });

  it('extracts active running task hosts only from explicit targetAgentIds', () => {
    const tasks = [
      { id: 't1', status: 1, targetAgentIds: '["h1", "h2"]' },
      { id: 't2', status: 1, targetAgentIds: 'h3, h4' },
      { id: 't3', status: 2, targetAgentIds: '["h5"]' },
      { id: 't4', status: 1, name: 'restart h6' },
    ] as Task[];
    expect([...activeTaskHostIds(tasks)].sort()).toEqual(['h1', 'h2', 'h3', 'h4']);
  });

  it('generates deterministic employee appearance and formats OS/memory labels', () => {
    expect(employeeAppearance('host-42')).toEqual(employeeAppearance('host-42'));
    expect(hostOsBadge('Ubuntu 24.04')).toBe('UBU');
    expect(hostOsBadge('Rocky Linux 9')).toBe('RCK');
    expect(hostOsBadge('')).toBe('>_');
    expect(formatMemoryCompact(16 * 1024 ** 3)).toBe('16G');
    expect(formatMemoryCompact(512 * 1024 ** 2)).toBe('512M');
    expect(formatMemoryCompact(0)).toBeNull();
  });
});
