import request from './request';
import { readFailure } from './readFailure';
import { businessErrorCode } from '../i18n/visibleError';
import type { AiModelSettings, ApiResponse } from '../types';

export interface DraftFields extends AiModelSettings {
  name?: string;
  objective?: string;
  scope?: string;
  agentKey?: string;
  targetType?: 'agent' | 'cluster' | null;
  targetIds?: string[];
  expectedGenerations?: Record<string, number>;
  enabled?: boolean;
  notifyCompleted?: boolean;
  notifyChannels?: string[];
  networkTargets?: string[];
  probeIds?: number[];
}

const targetSources = ['SCOPED', 'HINT', 'ONLINE_GLOBAL', 'ONLINE_SCOPED', 'ONLINE_EMPTY', 'ONLINE_LIMIT', 'MANUAL'] as const;

export interface BusinessDraft {
  id: string;
  version: number;
  type: 'OPS_PLAN' | 'SECURITY_SCAN' | 'MANUAL_PLAN';
  fields: DraftFields;
  targetSource?: typeof targetSources[number];
  staleTargets?: boolean;
  businessId?: number | null;
  cancelled?: boolean;
}

export interface BusinessFormProps {
  draft: BusinessDraft;
  onEdit: (fields: DraftFields) => void;
  beforeSubmit: () => Promise<Pick<BusinessDraft, 'id' | 'version'>>;
  onConflict?: () => void;
  onAccepted: (businessId: number) => void;
  onCancel: () => void;
}

export class DraftConflict extends Error {}
export class DraftSelectionError extends Error {
  readonly reason: 'targetLimit' | 'targetsChanged';

  constructor(reason: DraftSelectionError['reason']) {
    super(reason);
    this.reason = reason;
  }
}

/** Preserve the installation seen at selection time until that host is explicitly removed. */
export function observeHosts(ids: string[], catalog: { id: string; generation?: number | null }[],
  previous?: Record<string, number>) {
  if (!ids.length) return undefined;
  const hosts = new Map(catalog.map(host => [host.id, host.generation]));
  return Object.fromEntries(ids.map(id => [
    id, previous && Object.hasOwn(previous, id) ? previous[id] : hosts.get(id) ?? 0,
  ]));
}

function validId(id: string) {
  return typeof id === 'string' && /^[\w-]{1,128}$/.test(id);
}

function positive(id: number) {
  return Number.isSafeInteger(id) && id > 0;
}

/** Project both directions: neither a stored suggestion nor a form snapshot carries approval settings. */
export function draftFields(fields: DraftFields): DraftFields {
  if (!fields || typeof fields !== 'object' || Array.isArray(fields)) throw new Error('Invalid draft fields');
  const result: DraftFields = {};
  for (const key of ['name', 'objective', 'scope', 'model', 'provider', 'agentKey'] as const) {
    const value = fields[key];
    if (value == null) continue;
    if (typeof value !== 'string') throw new Error('Invalid draft text');
    result[key] = value;
  }
  const { reasoningEffort, targetType, probeIds } = fields;
  if (reasoningEffort != null) {
    if (!['', 'low', 'medium', 'high'].includes(reasoningEffort)) throw new Error('Invalid reasoning effort');
    result.reasoningEffort = reasoningEffort;
  }
  if (targetType !== undefined) {
    if (targetType !== null && targetType !== 'agent' && targetType !== 'cluster') throw new Error('Invalid target type');
    result.targetType = targetType;
  }
  for (const key of ['targetIds', 'networkTargets', 'notifyChannels'] as const) {
    const values = fields[key];
    if (values == null) continue;
    if (!Array.isArray(values) || !values.every(value => typeof value === 'string')) throw new Error('Invalid selection');
    result[key] = [...values];
  }
  if (probeIds != null) {
    if (!Array.isArray(probeIds) || !probeIds.every(positive)) throw new Error('Invalid probe identifiers');
    result.probeIds = [...probeIds];
  }
  for (const key of ['enabled', 'notifyCompleted'] as const) {
    const value = fields[key];
    if (value == null) continue;
    if (typeof value !== 'boolean') throw new Error('Invalid draft option');
    result[key] = value;
  }
  return result;
}

export function readBusinessDraft(value: BusinessDraft): BusinessDraft | null {
  if (!value || !validId(value.id) || !positive(value.version)
    || !['OPS_PLAN', 'SECURITY_SCAN', 'MANUAL_PLAN'].includes(value.type)
    || (value.staleTargets != null && typeof value.staleTargets !== 'boolean')
    || (value.cancelled !== undefined && typeof value.cancelled !== 'boolean')
    || (value.businessId != null && (!positive(value.businessId) || value.type === 'MANUAL_PLAN'))) return null;
  const { id, type, version, staleTargets, businessId, cancelled, targetSource } = value;
  if (targetSource !== undefined && (type !== 'OPS_PLAN' || !targetSources.includes(targetSource))) return null;
  try {
    const fields = draftFields(value.fields);
    if (cancelled) {
      if (version < 2 || type === 'MANUAL_PLAN' || businessId != null || staleTargets || Object.keys(value.fields).length) return null;
      return { id, type, version, fields: {}, cancelled };
    }
    // The server omits null properties. Only the network editor writes a network selection without a host type.
    if (type === 'OPS_PLAN' && fields.targetType === undefined && fields.networkTargets && !fields.targetIds?.length) {
      fields.targetType = null;
    }
    return { id, type, version, fields, staleTargets, businessId, ...(targetSource && { targetSource }) };
  } catch {
    return null;
  }
}

function path(id: string) {
  if (!validId(id)) throw new Error('Invalid draft identifier');
  return `/v1/ai/chat/drafts/${encodeURIComponent(id)}`;
}

function checked(result: ApiResponse<BusinessDraft>, expected: BusinessDraft, saved: boolean) {
  if (result.code === 409 || result.code === 412) throw new DraftConflict();
  const current = result.code === 200 && readBusinessDraft(result.data);
  if (!current || current.id !== expected.id || current.type !== expected.type) throw new Error('Draft unavailable');
  if (current.version < expected.version || (saved && current.version === expected.version && current.businessId == null)
    || (expected.cancelled && (!current.cancelled || current.version !== expected.version))
    || (current.cancelled && !expected.cancelled && current.version === expected.version)
    || (expected.businessId != null && current.businessId !== expected.businessId)) throw new DraftConflict();
  return current;
}

export async function getBusinessDraft(expected: BusinessDraft, signal: AbortSignal) {
  const result = await request.get<never, ApiResponse<BusinessDraft>>(path(expected.id), {
    signal, reject4xxEnvelope: true, headers: { 'Cache-Control': 'no-store' },
  });
  const conflict = (result?.code === 409 || result?.code === 412) && readFailure(result) === 'invalid';
  if (!conflict && (result?.code !== 200 || result.errorCode)) throw { code: result?.code, errorCode: result?.errorCode };
  return checked(result, expected, false);
}

export async function cancelBusinessDraft(expected: BusinessDraft, signal: AbortSignal) {
  if (expected.cancelled || expected.businessId != null || expected.type === 'MANUAL_PLAN'
    || !positive(expected.version) || !positive(expected.version + 1)) throw new DraftConflict();
  const result = await request.post<never, ApiResponse<BusinessDraft>>(`${path(expected.id)}/cancel`,
    { version: expected.version }, { signal, reject4xxEnvelope: true });
  const cancelled = checked(result, expected, false);
  if (!cancelled.cancelled || cancelled.version !== expected.version + 1) throw new DraftConflict();
  return cancelled;
}

type Reply = {
  status: 'PENDING' | 'RUNNING' | 'COMPLETED' | 'FAILED' | 'UNKNOWN' | 'WITHDRAWN';
  content?: string;
};

const updateKinds = ['WAITING_QUESTION', 'WAITING_APPROVAL', 'COMPLETED', 'PARTIAL', 'CANCELLED', 'FAILED', 'UNKNOWN'] as const;
type ReplyUpdate = Reply & { id: number; kind: typeof updateKinds[number] };
export type DraftReply = Reply & { updates?: ReplyUpdate[]; watching?: boolean };

function readReply({ status, content }: Reply): Reply | undefined {
  switch (status) {
    case 'COMPLETED': return typeof content === 'string' && content.trim() ? { status, content } : { status };
    case 'PENDING': case 'RUNNING': case 'FAILED': case 'UNKNOWN': case 'WITHDRAWN': return { status };
  }
}

export async function getBusinessDraftReply(id: string, signal: AbortSignal): Promise<DraftReply> {
  const { code, data } = await request.get<never, ApiResponse<DraftReply>>(`${path(id)}/reply`, {
    signal, reject4xxEnvelope: true, headers: { 'Cache-Control': 'no-store' },
  });
  if (code !== 200 || !data) throw new Error('Draft reply unavailable');
  const acceptance = readReply(data);
  if (!acceptance) throw new Error('Invalid draft reply');
  if (acceptance.status === 'WITHDRAWN' || acceptance.status === 'UNKNOWN') return acceptance;
  const updates: ReplyUpdate[] = [];
  const seen = new Set<number>();
  if (Array.isArray(data.updates)) {
    for (const row of data.updates.slice(-20)) {
      if (!row || !positive(row.id) || seen.has(row.id) || !updateKinds.includes(row.kind)) continue;
      const reply = readReply(row);
      if (!reply) continue;
      seen.add(row.id);
      updates.push({ id: row.id, kind: row.kind, ...reply });
    }
  }
  return { ...acceptance, updates, watching: data.watching === true };
}

export async function saveBusinessDraft(expected: BusinessDraft, fields: DraftFields, signal: AbortSignal) {
  if (expected.type === 'MANUAL_PLAN' || expected.businessId != null || expected.cancelled) throw new DraftConflict();
  const { expectedGenerations } = fields;
  if (expectedGenerations && !Object.values(expectedGenerations).every(positive)) {
    throw new DraftSelectionError('targetsChanged');
  }
  const body = { version: expected.version, fields: draftFields(fields), ...(expectedGenerations && { expectedGenerations }) };
  // A normal navigation can outlive the document. Keep small edits eligible for fetch's unload budget.
  const keepalive = new Blob([JSON.stringify(body)]).size < 64 * 1024;
  const result = await request.put<never, ApiResponse<BusinessDraft>>(path(expected.id), body, {
    signal, adapter: ['fetch', 'xhr'], fetchOptions: { keepalive },
  });
  if (result.code === 400) {
    const code = businessErrorCode(result);
    if (code === 'CHAT_DRAFT_TARGET_LIMIT') throw new DraftSelectionError('targetLimit');
    if (code === 'CHAT_DRAFT_TARGETS_CHANGED') throw new DraftSelectionError('targetsChanged');
  }
  return checked(result, expected, true);
}
