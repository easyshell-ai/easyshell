import type { Agent, ClusterDetailVO, ClusterVO } from '../../types';

export const HEARTBEAT_STALE_MS = 90_000;
export type HostState = 'online' | 'offline' | 'unstable' | 'stale' | 'unknown';
export function hostState(host: Agent, now: number): HostState {
  void now;
  if (host.status === 0) return 'offline';
  if (host.status === 2) return 'unstable';
  if (host.status !== 1) return 'unknown';
  return 'online';
}
export function heartbeatFresh(host: Agent, now: number): boolean {
  if (typeof host.lastHeartbeatAgeSeconds === 'number' && Number.isFinite(host.lastHeartbeatAgeSeconds)) {
    const elapsed = typeof host.heartbeatObservedAt === 'number' ? Math.max(0, now - host.heartbeatObservedAt) : 0;
    const age = host.lastHeartbeatAgeSeconds * 1000 + elapsed;
    return age >= -30_000 && age <= HEARTBEAT_STALE_MS;
  }
  if (host.lastHeartbeatAgeSeconds === null) return false;
  // Older servers return a timezone-free local timestamp; it cannot establish freshness.
  if (!/(?:Z|[+-]\d\d:\d\d)$/i.test(host.lastHeartbeat || '')) return false;
  const heartbeat = Date.parse(host.lastHeartbeat);
  return Number.isFinite(heartbeat) && heartbeat <= now + 30_000 && now - heartbeat <= HEARTBEAT_STALE_MS;
}
export function hostMetrics(host: Agent, now: number): (number | null)[] {
  const fresh = hostState(host, now) === 'online' && heartbeatFresh(host, now);
  return [host.cpuUsage, host.memUsage, host.diskUsage].map(value =>
    fresh && typeof value === 'number' && Number.isFinite(value) && value >= 0 && value <= 100 ? value : null);
}
export function hostHeat(host: Agent, now: number): number | null {
  const known = hostMetrics(host, now).filter((value): value is number => value !== null);
  return known.length ? Math.max(...known) : null;
}
export function needsAttention(host: Agent, now: number): boolean {
  return hostState(host, now) !== 'online' || hostMetrics(host, now).some(value => value === null) || (hostHeat(host, now) ?? 0) >= 80;
}
export function summarizeOffice(hosts: Agent[], now: number) {
  const sums = [0, 0, 0];
  const counts = [0, 0, 0];
  let online = 0;
  let attention = 0;
  for (const host of hosts) {
    if (hostState(host, now) === 'online') online++;
    if (needsAttention(host, now)) attention++;
    hostMetrics(host, now).forEach((value, index) => {
      if (value !== null) { sums[index] += value; counts[index]++; }
    });
  }
  return { online, notOnline: hosts.length - online, attention, averages: sums.map((sum, index) => counts[index] ? sum / counts[index] : null), counts };
}
export type OfficeZone = { id: number | null; name: string; hosts: Agent[]; membershipKnown: boolean };
/** The global list is authoritative. Detail payloads only establish membership. */
export function buildOffice(hosts: Agent[], clusters: ClusterVO[], details: Map<number, ClusterDetailVO>) {
  const unique = [...new Map(hosts.map(host => [host.id, host])).values()].sort((a, b) => a.id.localeCompare(b.id));
  const ordered = [...clusters].sort((a, b) => a.id - b.id);
  const memberships = new Map<string, ClusterVO[]>();
  for (const cluster of ordered) for (const id of new Set(details.get(cluster.id)?.agents.map(host => host.id) ?? [])) {
    memberships.set(id, [...(memberships.get(id) ?? []), cluster]);
  }
  const zones: OfficeZone[] = ordered.map(cluster => ({ id: cluster.id, name: cluster.name,
    membershipKnown: details.has(cluster.id), hosts: unique.filter(host => memberships.get(host.id)?.[0]?.id === cluster.id) }));
  const ungrouped = unique.filter(host => !memberships.has(host.id));
  if (ungrouped.length) zones.push({ id: null, name: '', hosts: ungrouped, membershipKnown: details.size === ordered.length });
  return { zones, memberships, hosts: unique };
}
export function conversationUrl(kind: 'host' | 'cluster', id: string | number): string {
  return `/ai/chat?${kind === 'host' ? 'targetHost' : 'targetCluster'}=${encodeURIComponent(String(id))}`;
}
