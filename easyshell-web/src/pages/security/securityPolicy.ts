/**
 * H-3 typed security plan policy, stored verbatim in
 * `ai_scheduled_task.security_policy_json`. H3A only validates the envelope and the
 * objective; notification routing is owned by H-3B. Keep unknown fields when a form
 * round-trips an existing policy so a later server-side field is not silently dropped.
 */
export type SecurityPolicySeverity = 'HIGH' | 'MEDIUM' | 'LOW';

export const SECURITY_POLICY_SEVERITIES: readonly SecurityPolicySeverity[] = [
  'HIGH',
  'MEDIUM',
  'LOW',
] as const;

export const SECURITY_POLICY_EVENTS = [
  'FINDING_NEW',
  'REOPENED',
  'NEEDS_REVIEW',
  'SCAN_FAILED',
  'SCAN_PARTIAL',
] as const;

export type SecurityPolicyEvent = (typeof SECURITY_POLICY_EVENTS)[number];

export type SecurityChannelsBySeverity = Partial<Record<SecurityPolicySeverity, string[]>>;

export interface SecurityPolicyValues {
  objective?: string;
  scope?: string;
  minimumSeverity?: SecurityPolicySeverity;
  channels?: string[];
  channelsBySeverity?: SecurityChannelsBySeverity;
  events?: SecurityPolicyEvent[];
}

export interface ParsedSecurityPolicy {
  values: SecurityPolicyValues;
  /** Full parsed object, used to preserve fields this form does not edit. */
  base: Record<string, unknown>;
  /** Existing notifyPolicy object, used to preserve future notification fields. */
  notifyBase: Record<string, unknown>;
  missing: boolean;
  invalid: boolean;
}

export interface SecurityPolicyDraft {
  objective: string;
  scope?: string;
  minimumSeverity?: SecurityPolicySeverity;
  channels?: string[];
  channelsBySeverity?: SecurityChannelsBySeverity;
  events: SecurityPolicyEvent[];
  base?: Record<string, unknown>;
  notifyBase?: Record<string, unknown>;
}

const EMPTY_VALUES: SecurityPolicyValues = {};

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function isSeverity(value: unknown): value is SecurityPolicySeverity {
  return value === 'HIGH' || value === 'MEDIUM' || value === 'LOW';
}

function isEvent(value: unknown): value is SecurityPolicyEvent {
  return typeof value === 'string' && (SECURITY_POLICY_EVENTS as readonly string[]).includes(value);
}

function cleanChannels(value: unknown): string[] | undefined {
  if (!Array.isArray(value)) return undefined;
  const seen = new Set<string>();
  const result: string[] = [];
  for (const item of value) {
    if (typeof item !== 'string') continue;
    const trimmed = item.trim();
    if (!trimmed || seen.has(trimmed)) continue;
    seen.add(trimmed);
    result.push(trimmed);
  }
  return result;
}

function stringList(value: unknown): string[] | undefined {
  if (!Array.isArray(value)) return undefined;
  return value.filter((item): item is string => typeof item === 'string' && item.trim() !== '');
}

function parseChannelsBySeverity(value: unknown): SecurityChannelsBySeverity | undefined {
  if (!isRecord(value)) return undefined;
  const result: SecurityChannelsBySeverity = {};
  let hasAny = false;
  for (const severity of SECURITY_POLICY_SEVERITIES) {
    const channels = cleanChannels(value[severity]);
    if (channels !== undefined) {
      result[severity] = channels;
      hasAny = true;
    }
  }
  return hasAny ? result : undefined;
}

function serializeChannelsBySeverity(
  value: SecurityChannelsBySeverity,
): Record<string, string[]> {
  const serialized: Record<string, string[]> = {};
  for (const severity of SECURITY_POLICY_SEVERITIES) {
    const list = value[severity];
    if (Array.isArray(list)) {
      serialized[severity] = cleanChannels(list) ?? [];
    }
  }
  return serialized;
}

function unionChannelsFromSeverityMap(map: Record<string, string[]>): string[] {
  const seen = new Set<string>();
  const merged: string[] = [];
  for (const severity of SECURITY_POLICY_SEVERITIES) {
    for (const channel of map[severity] ?? []) {
      if (!seen.has(channel)) {
        seen.add(channel);
        merged.push(channel);
      }
    }
  }
  return merged;
}

function eventList(value: unknown): SecurityPolicyEvent[] | undefined {
  if (!Array.isArray(value)) return undefined;
  return value.filter(isEvent);
}

/**
 * Tolerant read for edit forms and schedule summaries. Missing and malformed JSON are
 * distinct so the UI can say "not configured" instead of pretending it was loaded.
 */
export function parseSecurityPolicy(raw?: string | null): ParsedSecurityPolicy {
  if (raw == null || raw.trim() === '') {
    return {
      values: EMPTY_VALUES,
      base: {},
      notifyBase: {},
      missing: true,
      invalid: false,
    };
  }

  let parsed: unknown;
  try {
    parsed = JSON.parse(raw);
  } catch {
    return {
      values: EMPTY_VALUES,
      base: {},
      notifyBase: {},
      missing: false,
      invalid: true,
    };
  }

  if (!isRecord(parsed)) {
    return {
      values: EMPTY_VALUES,
      base: {},
      notifyBase: {},
      missing: false,
      invalid: true,
    };
  }

  const notifyPolicy = isRecord(parsed.notifyPolicy)
    ? parsed.notifyPolicy
    : isRecord(parsed.severityNotifyPolicy)
      ? parsed.severityNotifyPolicy
      : {};

  const rawMinSeverity = notifyPolicy.minimumSeverity ?? notifyPolicy.minSeverity;

  return {
    values: {
      objective: typeof parsed.objective === 'string' ? parsed.objective : undefined,
      scope: typeof parsed.scope === 'string' ? parsed.scope : undefined,
      minimumSeverity: isSeverity(rawMinSeverity) ? rawMinSeverity : undefined,
      channels: stringList(notifyPolicy.channels),
      channelsBySeverity: parseChannelsBySeverity(notifyPolicy.channelsBySeverity),
      events: eventList(notifyPolicy.events),
    },
    base: parsed,
    notifyBase: notifyPolicy,
    missing: false,
    invalid: false,
  };
}

/** Serializes exactly the H3A/H3B envelope; unknown top-level/notify fields are retained. */
export function buildSecurityPolicyJson(draft: SecurityPolicyDraft): string {
  const root: Record<string, unknown> = { ...(draft.base ?? {}) };
  root.objective = draft.objective.trim();

  const scope = draft.scope?.trim();
  if (scope) root.scope = scope;
  else delete root.scope;

  if (typeof root.executionMode !== 'string' || root.executionMode.trim() === '') {
    root.executionMode = 'BUILD';
  }

  const notify: Record<string, unknown> = { ...(draft.notifyBase ?? {}) };
  if (draft.minimumSeverity) notify.minimumSeverity = draft.minimumSeverity;

  if (draft.channelsBySeverity !== undefined) {
    const serializedMap = serializeChannelsBySeverity(draft.channelsBySeverity);
    notify.channelsBySeverity = serializedMap;
    notify.channels = draft.channels
      ? [...draft.channels]
      : unionChannelsFromSeverityMap(serializedMap);
  } else {
    notify.channels = draft.channels ? [...draft.channels] : [];
  }

  notify.events = [...draft.events];
  root.notifyPolicy = notify;

  return JSON.stringify(root);
}
