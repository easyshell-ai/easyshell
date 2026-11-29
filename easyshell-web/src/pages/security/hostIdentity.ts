import type {
  SecurityFindingSummary,
  SecurityScanTarget,
  SecurityScanTargetBrief,
} from '../../api/security';
import type { Agent } from '../../types';

export interface HostPeerInput {
  agentId: string;
  hostname?: string | null;
  ip?: string | null;
  online?: boolean | null;
  generationCurrent?: boolean | null;
}

export interface ResolvedHostIdentity {
  agentId: string;
  hostname: string | null;
  ip: string | null;
  online: boolean | null;
  generationCurrent: boolean | null;
  /** True when both hostname and ip are absent (current host record unknown/retired). */
  identityUnknown: boolean;
  /** True when hostname/ip collides across distinct hosts or only partial identity exists. */
  needsShortId: boolean;
  /** Short, stable, peer-unique disambiguator derived from agentId. */
  shortId: string;
  /** Single-line readable label suitable for plain text contexts. */
  primaryText: string;
}

export interface TargetSnapshotAssessment {
  kind: 'missing' | 'same' | 'changed';
  snapshotDisplay: string | null;
}

function cleanText(value?: string | null): string | null {
  if (typeof value !== 'string') return null;
  const trimmed = value.trim();
  return trimmed ? trimmed : null;
}

export function agentToPeer(host: Agent): HostPeerInput {
  return {
    agentId: host.id,
    hostname: host.hostname,
    ip: host.ip,
    online: host.status === 1,
    generationCurrent: true,
  };
}

export function findingToPeer(finding: SecurityFindingSummary): HostPeerInput {
  return {
    agentId: finding.agentId,
    hostname: finding.hostname,
    ip: finding.hostIp,
    online: finding.hostOnline,
    generationCurrent: finding.generationCurrent,
  };
}

export function targetToPeer(
  target: SecurityScanTarget | SecurityScanTargetBrief,
): HostPeerInput {
  return {
    agentId: target.agentId,
    hostname: target.hostname,
    ip: target.ip,
    online: target.online,
    generationCurrent: 'generationCurrent' in target ? target.generationCurrent : null,
  };
}

/**
 * Computes a short stable disambiguator from `agentId` that remains unique across
 * `distinctAgentIds` even if multiple long IDs share suffixes or prefixes.
 */
export function computeStableShortIds(distinctAgentIds: Iterable<string>): Map<string, string> {
  const uniqueIds = Array.from(
    new Set(Array.from(distinctAgentIds, (id) => id.trim()).filter(Boolean)),
  );
  const result = new Map<string, string>();

  const candidateFor = (id: string, mode: 's6' | 's8' | 'p4s4' | 's12' | 'full'): string => {
    if (id.length <= 8 || mode === 'full') return id;
    if (mode === 's6') return id.slice(-6);
    if (mode === 's8') return id.slice(-8);
    if (mode === 'p4s4') return `${id.slice(0, 4)}…${id.slice(-4)}`;
    if (id.length <= 12) return id;
    return id.slice(-12);
  };

  const modes: ('s6' | 's8' | 'p4s4' | 's12' | 'full')[] = ['s6', 's8', 'p4s4', 's12', 'full'];
  let remaining = uniqueIds;

  for (const mode of modes) {
    if (remaining.length === 0) break;
    const buckets = new Map<string, string[]>();
    for (const id of remaining) {
      const candidate = candidateFor(id, mode);
      const list = buckets.get(candidate);
      if (list) list.push(id);
      else buckets.set(candidate, [id]);
    }
    const nextRemaining: string[] = [];
    for (const [candidate, ids] of buckets.entries()) {
      if (ids.length === 1 || mode === 'full') {
        for (const id of ids) result.set(id, candidate);
      } else {
        nextRemaining.push(...ids);
      }
    }
    remaining = nextRemaining;
  }

  return result;
}

/**
 * Builds a lookup map of `agentId -> ResolvedHostIdentity` for a set of peers,
 * detecting same-hostname and same-IP collisions across distinct servers.
 */
export function buildHostIdentityMap(peers: readonly HostPeerInput[]): Map<string, ResolvedHostIdentity> {
  const hostnameAgents = new Map<string, Set<string>>();
  const ipAgents = new Map<string, Set<string>>();
  const distinctIds: string[] = [];

  for (const peer of peers) {
    const id = peer.agentId.trim();
    if (!id) continue;
    distinctIds.push(id);
    const hostname = cleanText(peer.hostname);
    const ip = cleanText(peer.ip);
    if (hostname) {
      const key = hostname.toLowerCase();
      const set = hostnameAgents.get(key) ?? new Set<string>();
      set.add(id);
      hostnameAgents.set(key, set);
    }
    if (ip) {
      const key = ip.toLowerCase();
      const set = ipAgents.get(key) ?? new Set<string>();
      set.add(id);
      ipAgents.set(key, set);
    }
  }

  const shortIds = computeStableShortIds(distinctIds);
  const resolved = new Map<string, ResolvedHostIdentity>();

  for (const peer of peers) {
    const id = peer.agentId.trim();
    if (!id) continue;
    // Prefer an entry with concrete hostname/ip if multiple peer entries share an agentId.
    const existing = resolved.get(id);
    const hostname = cleanText(peer.hostname) ?? existing?.hostname ?? null;
    const ip = cleanText(peer.ip) ?? existing?.ip ?? null;
    const online = peer.online !== undefined ? peer.online : (existing?.online ?? null);
    const generationCurrent =
      peer.generationCurrent !== undefined
        ? peer.generationCurrent
        : (existing?.generationCurrent ?? null);

    const identityUnknown = hostname === null && ip === null;
    const hostnameCollision = Boolean(
      hostname && (hostnameAgents.get(hostname.toLowerCase())?.size ?? 0) > 1,
    );
    const ipCollision = Boolean(ip && (ipAgents.get(ip.toLowerCase())?.size ?? 0) > 1);
    const partialIdentity = !identityUnknown && (hostname === null || ip === null);
    const needsShortId = !identityUnknown && (hostnameCollision || ipCollision || partialIdentity);
    const shortId = shortIds.get(id) ?? (id.length <= 8 ? id : id.slice(-6));

    const baseParts = [hostname, ip].filter(Boolean);
    const baseLabel = identityUnknown ? id : baseParts.join(' · ');
    const primaryText = needsShortId ? `${baseLabel} [${shortId}]` : baseLabel;

    resolved.set(id, {
      agentId: id,
      hostname,
      ip,
      online,
      generationCurrent,
      identityUnknown,
      needsShortId,
      shortId,
      primaryText,
    });
  }

  return resolved;
}

export function resolveHostIdentity(
  target: HostPeerInput,
  peers: readonly HostPeerInput[] = [target],
): ResolvedHostIdentity {
  const combined = peers.some((peer) => peer.agentId === target.agentId)
    ? peers
    : [target, ...peers];
  // Keep target's own projected fields authoritative (e.g., null hostname on a retired finding)
  // while using peers strictly for collision detection and shortId uniqueness.
  const peerMap = buildHostIdentityMap(combined);
  const peerEntry = peerMap.get(target.agentId.trim());

  const hostname = cleanText(target.hostname);
  const ip = cleanText(target.ip);
  const identityUnknown = hostname === null && ip === null;
  const shortId =
    peerEntry?.shortId ??
    (target.agentId.length <= 8 ? target.agentId : target.agentId.slice(-6));

  let hostnameCollision = false;
  let ipCollision = false;
  if (!identityUnknown) {
    for (const other of combined) {
      if (other.agentId.trim() === target.agentId.trim()) continue;
      if (
        hostname &&
        cleanText(other.hostname)?.toLowerCase() === hostname.toLowerCase()
      ) {
        hostnameCollision = true;
      }
      if (ip && cleanText(other.ip)?.toLowerCase() === ip.toLowerCase()) {
        ipCollision = true;
      }
    }
  }
  const partialIdentity = !identityUnknown && (hostname === null || ip === null);
  const needsShortId = !identityUnknown && (hostnameCollision || ipCollision || partialIdentity);
  const baseLabel = identityUnknown ? target.agentId : [hostname, ip].filter(Boolean).join(' · ');
  const primaryText = needsShortId ? `${baseLabel} [${shortId}]` : baseLabel;

  return {
    agentId: target.agentId,
    hostname,
    ip,
    online: target.online ?? null,
    generationCurrent: target.generationCurrent ?? null,
    identityUnknown,
    needsShortId,
    shortId,
    primaryText,
  };
}

export function matchesHostQuery(host: HostPeerInput, rawQuery: string): boolean {
  const query = rawQuery.trim().toLowerCase();
  if (!query) return true;
  const haystack = [host.hostname ?? '', host.ip ?? '', host.agentId]
    .join(' ')
    .toLowerCase();
  return query.split(/\s+/).every((token) => haystack.includes(token));
}

export function describeTargetSnapshot(target: SecurityScanTarget): TargetSnapshotAssessment {
  const snapHost = cleanText(target.snapshotHostname);
  const snapIp = cleanText(target.snapshotIp);
  if (!snapHost && !snapIp) {
    return { kind: 'missing', snapshotDisplay: null };
  }
  const snapshotDisplay = [snapHost, snapIp].filter(Boolean).join(' · ');
  const curHost = cleanText(target.hostname);
  const curIp = cleanText(target.ip);
  if (snapHost === curHost && snapIp === curIp) {
    return { kind: 'same', snapshotDisplay };
  }
  return { kind: 'changed', snapshotDisplay };
}

export function summarizeScanTargets(
  targets: readonly SecurityScanTargetBrief[] | undefined,
  targetCount: number,
  maxShown = 2,
): {
  visible: ResolvedHostIdentity[];
  all: ResolvedHostIdentity[];
  remainingCount: number;
  hasTargets: boolean;
} {
  const list = targets ?? [];
  if (list.length === 0) {
    return {
      visible: [],
      all: [],
      remainingCount: Math.max(0, targetCount),
      hasTargets: false,
    };
  }
  const peers = list.map(targetToPeer);
  const all = peers.map((peer) => resolveHostIdentity(peer, peers));
  const visible = all.slice(0, Math.max(1, maxShown));
  const effectiveTotal = Math.max(targetCount, all.length);
  return {
    visible,
    all,
    remainingCount: Math.max(0, effectiveTotal - visible.length),
    hasTargets: true,
  };
}
