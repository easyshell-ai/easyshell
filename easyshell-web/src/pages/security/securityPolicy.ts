import type { AiModelSettings } from '../../types';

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
  aiSettings?: AiModelSettings;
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
  aiSettings?: AiModelSettings;
  objective: string;
  scope?: string;
  minimumSeverity?: SecurityPolicySeverity;
  channels?: string[];
  /** null selects threshold routing; omission preserves a map for older callers. */
  channelsBySeverity?: SecurityChannelsBySeverity | null;
  events: SecurityPolicyEvent[];
  base?: Record<string, unknown>;
  notifyBase?: Record<string, unknown>;
}

const EMPTY_VALUES: SecurityPolicyValues = {};

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

function parseSeverity(value: unknown): SecurityPolicySeverity | undefined {
  const key = typeof value === 'string' ? value.trim().toUpperCase() : '';
  return key === 'HIGH' || key === 'MEDIUM' || key === 'LOW' ? key : undefined;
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

function parseChannelsBySeverity(value: unknown): SecurityChannelsBySeverity | undefined {
  if (!isRecord(value)) return undefined;
  const result: SecurityChannelsBySeverity = {};
  for (const [key, channels] of Object.entries(value)) {
    const severity = parseSeverity(key);
    if (severity) result[severity] = cleanChannels(channels) ?? [];
  }
  // Even an empty map overrides any fallback channels on the server.
  return result;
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

function unionChannelsFromSeverityMap(map: SecurityChannelsBySeverity): string[] {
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
  if (value == null) return undefined;
  if (!Array.isArray(value)) return [];
  const events = new Set<SecurityPolicyEvent>();
  for (const item of value) {
    const event = typeof item === 'string' ? item.trim().toUpperCase() : '';
    if (event === 'FINDING_REOPENED') events.add('REOPENED');
    else if (isEvent(event)) events.add(event);
  }
  return [...events];
}

const ROUTING_FIELDS = ['channels', 'channelsBySeverity', 'minimumSeverity', 'minSeverity', 'events'];

function notificationBase(root: Record<string, unknown>): Record<string, unknown> {
  // Match the resolver's precedence. Only extensions can migrate from inactive aliases.
  const [active, ...older] = [root.notifyPolicy, root.notifications, root.severityNotifyPolicy]
    .filter(value => value !== undefined);
  const extensions = older.filter(isRecord).reverse().flatMap(policy => Object.entries(policy)
    .filter(([key]) => !ROUTING_FIELDS.includes(key) && !parseSeverity(key)));
  const notify = { ...Object.fromEntries(extensions), ...(isRecord(active) ? active : {}) };

  if (!ROUTING_FIELDS.some(key => Object.hasOwn(notify, key))) {
    // Flat legacy keys represent one threshold and a union, not independent routes.
    const flat = parseChannelsBySeverity(notify) ?? {};
    for (const severity of SECURITY_POLICY_SEVERITIES) {
      if (flat[severity]) notify.minimumSeverity = severity;
    }
    if (notify.minimumSeverity) notify.channels = unionChannelsFromSeverityMap(flat);
  }
  return notify;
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

  const notifyPolicy = notificationBase(parsed);
  const rawMinSeverity = notifyPolicy.minimumSeverity ?? notifyPolicy.minSeverity;
  const effort = parsed.reasoningEffort;

  return {
    values: {
      aiSettings: {
        provider: typeof parsed.provider === 'string' ? parsed.provider : undefined,
        model: typeof parsed.model === 'string' ? parsed.model : undefined,
        reasoningEffort: effort === 'low' || effort === 'medium' || effort === 'high' ? effort : undefined,
      },
      objective: typeof parsed.objective === 'string' ? parsed.objective : undefined,
      scope: typeof parsed.scope === 'string' ? parsed.scope : undefined,
      minimumSeverity: parseSeverity(rawMinSeverity),
      channels: cleanChannels(notifyPolicy.channels),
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
  if (draft.aiSettings) {
    for (const field of ['provider', 'model', 'reasoningEffort'] as const) {
      const value = draft.aiSettings[field];
      if (value) root[field] = value;
      else delete root[field];
    }
  }

  const scope = draft.scope?.trim();
  if (scope) root.scope = scope;
  else delete root.scope;

  if (typeof root.executionMode !== 'string' || root.executionMode.trim() === '') {
    root.executionMode = 'BUILD';
  }

  const notify = { ...(draft.notifyBase ?? notificationBase(root)) };
  delete root.notifications;
  delete root.severityNotifyPolicy;
  for (const key of Object.keys(notify)) {
    if (parseSeverity(key)) delete notify[key];
  }
  const minimumSeverity = draft.minimumSeverity ?? notify.minimumSeverity ?? notify.minSeverity;
  delete notify.minSeverity;

  if (draft.channelsBySeverity != null) {
    const serializedMap = serializeChannelsBySeverity(draft.channelsBySeverity);
    delete notify.minimumSeverity;
    notify.channelsBySeverity = serializedMap;
    notify.channels = draft.channels
      ? [...draft.channels]
      : unionChannelsFromSeverityMap(serializedMap);
  } else {
    if (draft.channelsBySeverity === null) delete notify.channelsBySeverity;
    if (minimumSeverity != null) notify.minimumSeverity = minimumSeverity;
    notify.channels = draft.channels ? [...draft.channels] : [];
  }

  notify.events = [...draft.events];
  root.notifyPolicy = notify;

  return JSON.stringify(root);
}
