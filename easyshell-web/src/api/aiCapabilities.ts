import type { ApiResponse } from '../types';
import request from './request';

export interface CapabilityGroup {
  key: string;
  effect: 'READ' | 'PREPARE' | 'DISPATCH' | 'OUTBOUND';
  state: 'EXPECTED' | 'CONDITIONAL';
  reason?: 'DISABLED' | 'MODEL' | 'TOOLS' | 'SETTINGS' | 'HISTORY' | 'TARGET' | 'GLOBAL'
    | 'BUILD_HOST' | 'BUILD_FORM' | 'EXTENSION' | 'REVIEW' | null;
}

export interface CapabilityPreview {
  sessionId?: string | null;
  scope: 'NEW' | 'GLOBAL' | 'HOST' | 'CLUSTER' | 'SELECTION' | 'OPERATIONS'
    | 'INVESTIGATION' | 'REVIEW' | 'HISTORY' | 'UNAVAILABLE';
  mode?: 'PLAN' | 'BUILD' | null;
  toolsEnabled?: boolean | null;
  model?: string | null;
  embeddingConfigured: boolean;
  groups: CapabilityGroup[];
  attempts: { runId: string; number: number; status: string }[];
}

export async function getCapabilityPreview(sessionId: string | null, signal: AbortSignal) {
  const response = await request.get<never, ApiResponse<CapabilityPreview>>('/v1/ai/capabilities', {
    params: sessionId === null ? {} : { sessionId }, signal,
  });
  const data = response.data;
  if (response.code !== 200 || !data || (data.sessionId ?? null) !== sessionId
    || !Array.isArray(data.groups) || !Array.isArray(data.attempts)) {
    throw new Error('Capability preview unavailable');
  }
  return data;
}

export interface ActivityDomain {
  domain: string;
  prefix: string;
  bases: string[];
  filters: string[];
  statuses: string[];
}

const enumCode = /^[A-Z][A-Z0-9_]{0,63}$/;

function identifiers(values: unknown, pattern: RegExp) {
  return Array.isArray(values) && values.every(value => typeof value === 'string' && pattern.test(value));
}

function validDomain(row: ActivityDomain) {
  return typeof row?.domain === 'string' && enumCode.test(row.domain)
    && typeof row.prefix === 'string' && /^[a-z][a-z0-9_-]{0,31}$/.test(row.prefix)
    && identifiers(row.bases, enumCode) && identifiers(row.filters, /^[A-Za-z][A-Za-z0-9_]{0,63}$/)
    && identifiers(row.statuses, enumCode);
}

// This endpoint describes registered readers, independently of the selected conversation.
export async function getActivityDomains(signal: AbortSignal): Promise<ActivityDomain[]> {
  const { code, data } = await request.get<never, ApiResponse<ActivityDomain[]>>(
    '/v1/ai/activity/domains', { signal });
  if (code !== 200 || !Array.isArray(data) || !data.every(validDomain)
    || new Set(data.map(row => row.domain)).size !== data.length) {
    throw new Error('Query coverage unavailable');
  }
  return data;
}

export type EvidenceLocator = { messageId: string; runId?: never } | { runId: string; messageId?: never };

// This view only needs counts and trace identities. Never render raw content, parameters or diagnostics.
export interface CapabilityEvidence {
  kind: string;
  value: {
    iteration?: number;
    provided?: string[];
    called?: string[];
    coverage?: string;
    status?: string;
    hasMore?: boolean;
    items?: ({ ref?: string; blockRef?: string } | null)[];
    nextCursor?: string | null;
    ref?: string;
    blockRef?: string;
  };
}

export async function getCapabilityEvidence(sessionId: string, locator: EvidenceLocator, signal: AbortSignal) {
  const response = await request.get<never, ApiResponse<{ items: CapabilityEvidence[] }>>(
    `/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/evidence`, { params: locator, signal });
  if (response.code !== 200 || !Array.isArray(response.data?.items)) throw new Error('Evidence unavailable');
  return response.data.items;
}
