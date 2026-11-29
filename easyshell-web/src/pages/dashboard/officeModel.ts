import type { Agent, ClusterDetailVO, ClusterVO, Task } from '../../types';

export const HEARTBEAT_STALE_MS = 90_000;
export type HostState = 'online' | 'offline' | 'unstable' | 'stale' | 'unknown';
export type HostTone = 'cool' | 'warm' | 'hot' | 'unknown';
export type HostFilterKey = 'all' | 'online' | 'notOnline' | 'attention' | 'hot';
export type HostSortKey = 'attention' | 'heat' | 'name';
export type EmployeeMood = 'relaxed' | 'busy' | 'overheated' | 'puzzled' | 'unstable' | 'offline';
export type EmployeeLocation =
  | 'lounge'
  | 'restroom'
  | 'desk_busy'
  | 'desk_hot'
  | 'desk_task'
  | 'desk_unstable'
  | 'desk_puzzled';
export type SupervisorMood = 'empty' | 'unconfirmed' | 'nominal' | 'busy' | 'alert';
export type BossMood = 'empty' | 'relaxed' | 'focused' | 'alert';
export type BottleneckKind = 'cpu' | 'mem' | 'disk' | null;

export interface EmployeeAppearance {
  hairStyle: 0 | 1 | 2 | 3 | 4 | 5;
  shirtVariant: 0 | 1 | 2 | 3 | 4;
  accessory: 'none' | 'glasses' | 'headphones' | 'cap';
}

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

export function hostTone(host: Agent, now: number): HostTone {
  const heat = hostHeat(host, now);
  if (heat === null) return 'unknown';
  if (heat >= 80) return 'hot';
  if (heat >= 50) return 'warm';
  return 'cool';
}

export function hostBottleneck(host: Agent, now: number): BottleneckKind {
  const [cpu, mem, disk] = hostMetrics(host, now);
  const candidates: Array<{ kind: Exclude<BottleneckKind, null>; value: number }> = [];
  if (cpu !== null && cpu >= 80) candidates.push({ kind: 'cpu', value: cpu });
  if (mem !== null && mem >= 80) candidates.push({ kind: 'mem', value: mem });
  if (disk !== null && disk >= 80) candidates.push({ kind: 'disk', value: disk });
  if (!candidates.length) return null;
  candidates.sort((a, b) => b.value - a.value);
  return candidates[0].kind;
}

export function employeeMood(host: Agent, now: number): EmployeeMood {
  const state = hostState(host, now);
  if (state === 'offline') return 'offline';
  if (state === 'unstable') return 'unstable';
  if (state !== 'online') return 'puzzled';
  const heat = hostHeat(host, now);
  if (heat === null) return 'puzzled';
  if (heat >= 80) return 'overheated';
  if (heat >= 50) return 'busy';
  return 'relaxed';
}

/**
 * Maps real telemetry to playful, honest office presence:
 * - Low-load (<50%) idle online hosts hang out in the Lounge / Pantry (desk keeps live telemetry).
 * - Offline hosts sneak into the Restroom (WC) to slack off (desk shows OFF / unknown).
 * - Busy, overheated, running-task, unstable, or stale/puzzled hosts stay at their workstation.
 */
export function employeeLocation(host: Agent, now: number, hasActiveTask = false): EmployeeLocation {
  const mood = employeeMood(host, now);
  if (mood === 'offline') return 'restroom';
  if (mood === 'unstable') return 'desk_unstable';
  if (mood === 'puzzled') return 'desk_puzzled';
  if (hasActiveTask) return 'desk_task';
  if (mood === 'overheated') return 'desk_hot';
  if (mood === 'busy') return 'desk_busy';
  return 'lounge';
}

export function needsAttention(host: Agent, now: number): boolean {
  return hostState(host, now) !== 'online' || hostMetrics(host, now).some(value => value === null) || (hostHeat(host, now) ?? 0) >= 80;
}

export interface OfficeSummary {
  online: number;
  notOnline: number;
  attention: number;
  averages: (number | null)[];
  counts: number[];
}

export function summarizeOffice(hosts: Agent[], now: number): OfficeSummary {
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
  return {
    online,
    notOnline: hosts.length - online,
    attention,
    averages: sums.map((sum, index) => counts[index] ? sum / counts[index] : null),
    counts,
  };
}

export type OfficeZone = {
  id: number | null;
  name: string;
  description?: string;
  hosts: Agent[];
  allMembers?: Agent[];
  membershipKnown: boolean;
};

/** The global list is authoritative. Detail payloads only establish membership. */
export function buildOffice(hosts: Agent[], clusters: ClusterVO[], details: Map<number, ClusterDetailVO>) {
  const unique = [...new Map(hosts.map(host => [host.id, host])).values()].sort((a, b) => a.id.localeCompare(b.id));
  const byId = new Map(unique.map(host => [host.id, host]));
  const ordered = [...clusters].sort((a, b) => a.id - b.id);
  const memberships = new Map<string, ClusterVO[]>();
  const clusterMembers = new Map<number, Agent[]>();
  for (const cluster of ordered) {
    const memberIds = new Set(details.get(cluster.id)?.agents.map(host => host.id) ?? []);
    const realMembers: Agent[] = [];
    for (const id of memberIds) {
      memberships.set(id, [...(memberships.get(id) ?? []), cluster]);
      const realHost = byId.get(id);
      if (realHost) realMembers.push(realHost);
    }
    clusterMembers.set(cluster.id, realMembers.sort((a, b) => a.id.localeCompare(b.id)));
  }
  const zones: OfficeZone[] = ordered.map(cluster => ({
    id: cluster.id,
    name: cluster.name,
    description: cluster.description,
    membershipKnown: details.has(cluster.id),
    hosts: unique.filter(host => memberships.get(host.id)?.[0]?.id === cluster.id),
    allMembers: clusterMembers.get(cluster.id) ?? [],
  }));
  const ungrouped = unique.filter(host => !memberships.has(host.id));
  if (ungrouped.length) {
    zones.push({
      id: null,
      name: '',
      hosts: ungrouped,
      allMembers: ungrouped,
      membershipKnown: details.size === ordered.length,
    });
  }
  return { zones, memberships, hosts: unique };
}

export interface ZoneSummary {
  total: number;
  online: number;
  offline: number;
  unstable: number;
  attention: number;
  maxHeat: number | null;
  averages: (number | null)[];
  counts: number[];
  mood: SupervisorMood;
}

export function summarizeZone(zone: OfficeZone, now: number): ZoneSummary {
  const members = zone.allMembers && zone.allMembers.length > 0 ? zone.allMembers : zone.hosts;
  const base = summarizeOffice(members, now);
  let offline = 0;
  let unstable = 0;
  let maxHeat: number | null = null;
  for (const host of members) {
    const state = hostState(host, now);
    if (state === 'offline') offline++;
    if (state === 'unstable') unstable++;
    const heat = hostHeat(host, now);
    if (heat !== null && (maxHeat === null || heat > maxHeat)) maxHeat = heat;
  }
  let mood: SupervisorMood = 'nominal';
  if (!zone.membershipKnown) mood = 'unconfirmed';
  else if (members.length === 0) mood = 'empty';
  else if (base.attention > 0 || offline > 0 || unstable > 0 || (maxHeat ?? 0) >= 80) mood = 'alert';
  else if ((maxHeat ?? 0) >= 50) mood = 'busy';
  return {
    total: members.length,
    online: base.online,
    offline,
    unstable,
    attention: base.attention,
    maxHeat,
    averages: base.averages,
    counts: base.counts,
    mood,
  };
}

export function computeBossMood(hosts: Agent[], summary: OfficeSummary, recentTasks: Task[] | null): BossMood {
  if (hosts.length === 0) return 'empty';
  const latestFailed = Boolean(recentTasks && recentTasks.length > 0 && recentTasks[0].status === 4);
  if (summary.notOnline > 0 || latestFailed) return 'alert';
  if (summary.attention > 0) return 'focused';
  return 'relaxed';
}

export function activeTaskHostIds(recentTasks: Task[] | null): Set<string> {
  const active = new Set<string>();
  if (!recentTasks) return active;
  for (const task of recentTasks) {
    if (task.status !== 1 || !task.targetAgentIds) continue;
    const raw = task.targetAgentIds.trim();
    if (!raw) continue;
    if (raw.startsWith('[')) {
      try {
        const parsed = JSON.parse(raw);
        if (Array.isArray(parsed)) {
          for (const item of parsed) if (typeof item === 'string' && item.trim()) active.add(item.trim());
          continue;
        }
      } catch {
        // Fall through to comma splitting.
      }
    }
    for (const part of raw.split(',')) {
      const id = part.trim();
      if (id) active.add(id);
    }
  }
  return active;
}

function attentionRank(host: Agent, now: number): number {
  const mood = employeeMood(host, now);
  if (mood === 'offline') return 0;
  if (mood === 'unstable') return 1;
  if (mood === 'overheated') return 2;
  if (mood === 'puzzled') return 3;
  if (mood === 'busy') return 4;
  return 5;
}

export function sortHosts(hosts: Agent[], sort: HostSortKey, now: number): Agent[] {
  const copy = [...hosts];
  copy.sort((a, b) => {
    if (sort === 'attention') {
      const rankDiff = attentionRank(a, now) - attentionRank(b, now);
      if (rankDiff !== 0) return rankDiff;
      const heatDiff = (hostHeat(b, now) ?? -1) - (hostHeat(a, now) ?? -1);
      if (heatDiff !== 0) return heatDiff;
      return a.id.localeCompare(b.id, undefined, { numeric: true });
    } else if (sort === 'heat') {
      const heatDiff = (hostHeat(b, now) ?? -1) - (hostHeat(a, now) ?? -1);
      if (heatDiff !== 0) return heatDiff;
    }
    return (a.hostname || a.id).localeCompare(b.hostname || b.id, undefined, { numeric: true });
  });
  return copy;
}

export function employeeAppearance(hostId: string): EmployeeAppearance {
  let hash = 2166136261;
  for (let i = 0; i < hostId.length; i++) {
    hash ^= hostId.charCodeAt(i);
    hash = Math.imul(hash, 16777619);
  }
  const unsigned = hash >>> 0;
  const hairStyle = (unsigned % 6) as EmployeeAppearance['hairStyle'];
  const shirtVariant = ((unsigned >>> 4) % 5) as EmployeeAppearance['shirtVariant'];
  const accSeed = (unsigned >>> 9) % 8;
  const accessory: EmployeeAppearance['accessory'] =
    accSeed === 0 ? 'glasses' : accSeed === 1 ? 'headphones' : accSeed === 2 ? 'cap' : 'none';
  return { hairStyle, shirtVariant, accessory };
}

export function hostOsBadge(os?: string | null): string {
  const value = (os || '').toLowerCase();
  if (!value) return '>_';
  if (value.includes('ubuntu')) return 'UBU';
  if (value.includes('debian')) return 'DEB';
  if (value.includes('centos')) return 'CNT';
  if (value.includes('rocky')) return 'RCK';
  if (value.includes('alpine')) return 'ALP';
  if (value.includes('darwin') || value.includes('mac')) return 'MAC';
  if (value.includes('win')) return 'WIN';
  if (value.includes('linux')) return 'LNX';
  return '>_';
}

export function formatMemoryCompact(bytes?: number | null): string | null {
  if (typeof bytes !== 'number' || !Number.isFinite(bytes) || bytes <= 0) return null;
  const gib = bytes / (1024 * 1024 * 1024);
  if (gib >= 1) return `${gib >= 10 ? Math.round(gib) : Number(gib.toFixed(1))}G`;
  const mib = bytes / (1024 * 1024);
  if (mib >= 1) return `${Math.round(mib)}M`;
  return null;
}

export function conversationUrl(kind: 'host' | 'cluster', id: string | number): string {
  return `/ai/chat?${kind === 'host' ? 'targetHost' : 'targetCluster'}=${encodeURIComponent(String(id))}`;
}
