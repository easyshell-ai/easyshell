import type { Agent, ClusterDetailVO, ClusterVO } from '../../types';

export const HEARTBEAT_STALE_MS = 90_000;
export type HostState = 'online' | 'offline' | 'unstable' | 'stale' | 'unknown';
export function hostState(host: Agent, now: number): HostState {
  if (host.status === 0) return 'offline';
  if (host.status === 2) return 'unstable';
  if (host.status !== 1) return 'unknown';
  const heartbeat = Date.parse(host.lastHeartbeat);
  if (!Number.isFinite(heartbeat) || heartbeat > now + 30_000) return 'unknown';
  return now - heartbeat > HEARTBEAT_STALE_MS ? 'stale' : 'online';
}
export function hostMetrics(host: Agent, now: number): (number | null)[] {
  const fresh = hostState(host, now) === 'online';
  return [host.cpuUsage, host.memUsage, host.diskUsage].map(value =>
    fresh && typeof value === 'number' && Number.isFinite(value) && value >= 0 && value <= 100 ? value : null);
}
export function hostHeat(host: Agent, now: number): number | null {
  const known = hostMetrics(host, now).filter((value): value is number => value !== null);
  return known.length ? Math.max(...known) : null;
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
