import request from './request';
import { readFailure } from './readFailure';
import { readBusinessDraft, type BusinessDraft } from './businessDrafts';
import type { ChatSubmissionResult } from './ai';
import type { OpsIncidentPage } from './aiOps';
import type { SecurityScanStatus } from './security';
import type { AiChatRequest, ApiResponse } from '../types';
import { maskChatSecrets } from '../utils/chatDisplay';
import { viewerZone } from '../utils/timeZone';
import { scanEvidencePath } from '../router/paths';

export type EvidenceLocator = { messageId: number; runId?: never } | { runId: string; messageId?: never };

type RepairAttempt = {
  id: number;
  status?: string;
  state?: string;
  createdAt?: string;
  operatedBy?: string;
  approvalStatus?: string;
  decidedBy?: string;
  receiptAt?: string;
  verifiedAt?: string;
};

type ActivityHost = { hostId?: string | null; generation?: number | null };

/** Historical selection at submission time, independent of the hosts queried or returned. */
export type OperationBinding = {
  operationTargets: { hostId: string; generation: number }[];
  operationTargetCount: number;
};

export type SiteRecord = Partial<OperationBinding> & {
  ref: string;
  domain?: string;
  title?: string;
  status?: string;
  startedAt?: string;
  admittedAt?: string;
  executionStartedAt?: string | null;
  finishedAt?: string | null;
  operatedBy?: string | number | null;
  operatedById?: number;
  version?: number | string;
  planId?: number;
  probeId?: number;
  hostId?: string | null;
  generation?: number | null;
  memberCount?: number;
  currentMembers?: ActivityHost[];
  targetScope?: string;
  targetType?: string;
  targetCount?: number | null;
  targetsWithSuccessfulReceipt?: number | null;
  minimumTargetsWithSuccessfulReceipt?: number;
  targets?: (ActivityHost & { state?: string; status?: string })[];
  recoveredAt?: string | null;
  investigationStatus?: string | null;
  asOf?: string;
  coverage?: string;
  repairAttempts?: RepairAttempt[] | number | null;
  nextRef?: string;
};

export type SiteQueryResult = Partial<OperationBinding> & {
  scope?: string;
  domain?: string;
  status?: string;
  basis?: string;
  periodKind?: string;
  host?: string;
  hostCandidates?: { id: string; generation: number }[];
  generation?: number;
  planId?: number;
  probeId?: number;
  operatorFilter?: 'ME' | 'ALL' | 'SPECIFIC';
  operatorId?: number;
  statusFilter?: string;
  zone?: string;
  from?: string;
  toExclusive?: string;
  asOf?: string;
  coverage?: string;
  missing?: Record<string, string>;
  counts?: Record<string, number | null>;
  items?: (SiteRecord | null)[];
  hasMore?: boolean;
  nextCursor?: string | null;
};

export type BlockReference = {
  blockRef: string;
  sessionId?: string;
  title?: string;
  source?: string;
  revision?: number | string;
  baseId?: string;
  connectorId?: string;
  /** Display only, supplied after the server revalidates the exact cached selection. */
  connectorName?: string;
  complete?: boolean;
  status?: string;
  reason?: string;
  coverage?: string;
};

export type ToolTrace = {
  iteration: number;
  provided: string[];
  called: string[];
  elapsedMs?: number;
  schemaBytes?: number;
  reasons?: Record<string, string>;
};

export type KnowledgeEvidence = {
  items?: (BlockReference | null)[];
  sources?: { source: string; reason?: string }[];
  coverage?: string;
  status?: string;
  reason?: string;
};

export type ActionEvidence = {
  domain: 'SECURITY_SCAN';
  status: SecurityScanStatus | 'UNKNOWN';
  ref?: string;
  canStop: boolean;
  coverage: 'COMPLETE' | 'PARTIAL';
};

export type EvidenceItem =
  | { kind: 'SITE'; value: SiteQueryResult }
  | { kind: 'DETAIL'; value: SiteRecord }
  | { kind: 'ACTION'; value: ActionEvidence }
  | { kind: 'FORM'; value: BusinessDraft }
  | { kind: 'KNOWLEDGE'; value: KnowledgeEvidence }
  | { kind: 'BLOCK'; value: BlockReference }
  | { kind: 'TRACE'; value: ToolTrace };

export function isIncidentRef(ref: unknown): ref is string {
  return typeof ref === 'string' && /^ops:[1-9]\d{0,18}$/.test(ref);
}

export function isEvidenceHost(host: unknown, limit: 64 | 128 = 64): host is string {
  return typeof host === 'string' && host.length <= limit && /^[\p{L}\p{N}._-]+$/u.test(host)
    && !/password|passwd|pwd|secret|token|(?:api|access|private)[_-]?key|credential|AKIA[A-Z0-9]{16}/i.test(host)
    && maskChatSecrets(host) === host;
}

function validHosts(hosts: { id?: string; hostId?: string; generation: number }[], key: 'id' | 'hostId') {
  const ids = new Set<string>();
  for (const host of hosts) {
    const id = host?.[key];
    if (!isEvidenceHost(id) || ids.has(id) || Object.keys(host).length !== 2
      || !Number.isSafeInteger(host.generation) || host.generation <= 0) return false;
    ids.add(id);
  }
  return true;
}

/** An ambiguous query has no resolved host. Never turn a partial list into a single match. */
export function evidenceHostCandidates(query: SiteQueryResult) {
  const { hostCandidates } = query;
  if (query.domain !== 'OPS_INCIDENT' || query.coverage !== 'PARTIAL' || query.missing?.total !== 'AMBIGUOUS_HOST'
    || query.status !== undefined || (query.scope !== undefined && query.scope !== 'SITE')
    || !Array.isArray(hostCandidates) || hostCandidates.length < 2 || hostCandidates.length > 10
    || !validHosts(hostCandidates, 'id')) return undefined;
  return hostCandidates;
}

/** A partial or inconsistent preview cannot stand in for the submitted selection. */
export function hasOperationBinding(value: Partial<OperationBinding>): value is OperationBinding {
  const { operationTargets: targets, operationTargetCount: count } = value;
  return typeof count === 'number' && Number.isSafeInteger(count) && count > 0 && count <= 2_147_483_647
    && Array.isArray(targets) && targets.length === Math.min(count, 3) && validHosts(targets, 'hostId');
}

/** Durable reader prefixes are lowercase domain codes, except the original Ops reader. */
export function siteRecordDomain(ref: unknown) {
  if (isIncidentRef(ref)) return 'OPS_INCIDENT';
  const prefix = typeof ref === 'string' && /^([a-z][a-z0-9_]{0,31}):[\w.-]{1,128}$/.exec(ref)?.[1];
  if (!prefix || prefix === 'ops' || prefix === 'ops_incident') return undefined;
  return prefix.toUpperCase();
}

export function readableSiteRecord(record: SiteRecord, domain: string, detail: boolean) {
  if ((record.domain != null && record.domain !== domain) || record.coverage === 'UNAVAILABLE'
    || record.status === 'REFERENCE_UNAVAILABLE' || record.status === 'RESTRICTED') return false;
  if (record.status !== 'UNAVAILABLE') return true;
  // A missing sample value is a business status. Only detail records carry their own coverage.
  return domain === 'MONITOR_METRIC' && /^monitor_metric:[1-9]\d{0,18}$/.test(record.ref)
    && (!detail || (record.domain === domain && record.coverage === 'PARTIAL'));
}

export { scanEvidencePath };

const actionStatuses = new Set<ActionEvidence['status']>([
  'UNKNOWN', 'PENDING', 'RUNNING', 'WAITING', 'COMPLETED', 'PARTIAL', 'FAILED', 'CANCELLED',
]);

/** Only a server admission receipt can supply an actionable identity. Ignore all extra fields. */
function actionReceipt(value: ActionEvidence): EvidenceItem | null {
  if (!value || value.domain !== 'SECURITY_SCAN' || !actionStatuses.has(value.status)
    || typeof value.canStop !== 'boolean' || (value.coverage !== 'COMPLETE' && value.coverage !== 'PARTIAL')) return null;
  const { domain, status, ref, canStop, coverage } = value;
  if (ref === undefined) {
    if (status !== 'UNKNOWN' || canStop) return null;
    return { kind: 'ACTION', value: { domain, status, canStop, coverage } };
  }
  if (typeof ref !== 'string' || !ref.startsWith('security_scan:') || !scanEvidencePath(ref.slice('security_scan:'.length))) return null;
  return { kind: 'ACTION', value: { domain, status, ref, canStop, coverage } };
}

export interface ReviewFork {
  fromSessionId: string;
  sessionId: string;
  runId: string;
  incidentRef?: string | null;
}

type Association = Pick<ChatSubmissionResult, 'sessionId' | 'runId' | 'reviewFork'>;

/** A busy incident can transfer the submitted question only to the admitted read-only root. */
export function isIncidentReviewFork(requested: string | null | undefined, receipt: Association, expectedIncident?: string) {
  const fork = receipt.reviewFork;
  return !!requested && !!fork && requested !== receipt.sessionId && requested === fork.fromSessionId
    && !!receipt.sessionId && receipt.sessionId === fork.sessionId && !!receipt.runId && receipt.runId === fork.runId
    // Historical receipts have only the origin, destination and run.
    && (fork.incidentRef == null || (isIncidentRef(fork.incidentRef)
      && (expectedIncident == null || fork.incidentRef === expectedIncident)));
}

export function matchesSubmissionTarget(requested: string | null | undefined, receipt: Association, expectedIncident?: string) {
  return typeof receipt.sessionId === 'string' && !!receipt.sessionId.trim()
    && typeof receipt.runId === 'string' && !!receipt.runId.trim()
    && (receipt.reviewFork == null ? !requested || requested === receipt.sessionId
      : isIncidentReviewFork(requested, receipt, expectedIncident));
}

export async function getChatEvidence(sessionId: string, locator: EvidenceLocator, signal: AbortSignal, actionsOnly = false) {
  let result: ApiResponse<{ items: EvidenceItem[] }>;
  try {
    result = await request.get<never, typeof result>(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/evidence`,
      { params: locator, signal, reject4xxEnvelope: true });
    if (result?.code !== 200 || result.errorCode) throw { code: result?.code, errorCode: result?.errorCode };
  } catch (error) {
    // Only the unanswered-question fallback treats a missing admission as normal.
    const failure = error as { code?: unknown; status?: unknown; response?: { status?: unknown } } | null;
    const status = failure?.response?.status ?? failure?.status ?? failure?.code;
    if (actionsOnly && status === 404 && readFailure(error) === 'missing') return [];
    throw error;
  }
  if (!Array.isArray(result.data?.items)) throw new Error('Invalid evidence');
  const items: (EvidenceItem | null)[] = [];
  const drafts = new Set<string>();
  for (const item of result.data.items) {
    if (item?.kind === 'ACTION') {
      const receipt = actionReceipt(item.value);
      if (receipt || !actionsOnly) items.push(receipt);
    } else if (!actionsOnly && item?.kind === 'FORM') {
      const draft = readBusinessDraft(item.value);
      if (!draft) items.push(null);
      else if (!drafts.has(draft.id)) {
        drafts.add(draft.id);
        items.push({ kind: 'FORM', value: draft });
      }
    } else if (!actionsOnly) items.push(item);
  }
  return items;
}

export async function getSiteRecord(ref: string, signal: AbortSignal, nextRef?: string) {
  const domain = siteRecordDomain(ref);
  if (!domain || (nextRef != null && (!isIncidentRef(ref) || !nextRef.startsWith(`${ref}~`) || !/^ops:\d+~[\w-]+$/.test(nextRef)))) {
    throw new Error('Invalid activity reference');
  }
  const result = await request.get<never, ApiResponse<SiteRecord>>(
    `/v1/ai/activity/records/${encodeURIComponent(nextRef ?? ref)}`, { signal });
  const record = result.data;
  if (result.code !== 200 || record?.ref !== ref || !readableSiteRecord(record, domain, true)) throw new Error('Record unavailable');
  return record;
}

/** An investigation session ID is opaque. Match the exact binding, never the transcript or a previous session. */
export async function incidentForSession(sessionId: string, page: number, signal: AbortSignal) {
  const size = 100;
  const result = await request.get<never, ApiResponse<OpsIncidentPage>>('/v1/ai/ops/incidents/page', {
    params: { page, size }, signal,
  });
  if (result.code !== 200 || !Array.isArray(result.data?.items)) throw new Error('Incident unavailable');
  const match = result.data.items.find(row => row.sessionId === sessionId);
  if (match && Number.isSafeInteger(match.id)) return { incidentRef: `ops:${match.id}` };
  const total = Object.values(result.data.counts).reduce((sum, n) => sum + n, 0);
  if (result.data.page === page && page * size < total) return { next: page + 1 };
  throw new Error('Incident unavailable');
}

type KnowledgeBlock = BlockReference & {
  content: string; complete: boolean; nextCursor?: string | null;
};

export class StaleBlockError extends Error {}

export function expiredBlock(block?: Pick<BlockReference, 'status' | 'reason'>) {
  return block?.status === 'EXPIRED' || block?.reason === 'REFERENCE_UNAVAILABLE'
    || block?.reason === 'EXTERNAL_REFERENCE_UNAVAILABLE' || block?.reason === 'EXTERNAL_VERSION_CONFLICT'
    || block?.reason === 'KNOWLEDGE_VERSION_UNAVAILABLE' || (typeof block?.reason === 'string' && /(?:^|_)EXPIRED$/.test(block.reason));
}

export function readableBlock(block: BlockReference | null): block is BlockReference {
  if (!block || block.status === 'UNAVAILABLE' || block.coverage === 'UNAVAILABLE' || expiredBlock(block)) return false;
  const { blockRef, connectorId, revision } = block;
  if (typeof blockRef !== 'string' || !/^[a-z][a-z0-9_-]{0,31}:[\w.~:=-]{1,990}$/.test(blockRef)
    || !(Number.isSafeInteger(revision) || (typeof revision === 'string' && /^[\w.:-]{1,128}$/.test(revision)))) return false;
  if (!blockRef.startsWith('external:')) return connectorId == null && block.source !== 'external';
  return /^external:[\w.~-]{1,990}$/.test(blockRef) && block.baseId == null && block.sessionId == null
    && (block.source == null || block.source === 'external') && (block.status == null || block.status === 'HIT')
    && typeof block.complete === 'boolean' && (typeof revision !== 'number' || revision > 0)
    && typeof connectorId === 'string' && connectorId.length <= 128 && /^[\w-][\w.-]*:[1-9]\d{0,18}$/.test(connectorId);
}

export async function getEvidenceBlock(block: BlockReference, cursor: string | undefined, signal: AbortSignal) {
  if (!readableBlock(block)) throw new Error('Block unavailable');
  const { blockRef, revision, baseId, sessionId, connectorId } = block;
  const external = blockRef.startsWith('external:');
  if (external && cursor != null) throw new Error('Invalid external cursor');
  const project = blockRef.startsWith('project:');
  if (project && (!sessionId || !/^[\w-]+$/.test(sessionId) || baseId)) throw new Error('Invalid project reference');
  const path = project ? `/v1/ai/chat/sessions/${encodeURIComponent(sessionId!)}/materials` : '/v1/knowledge/blocks';
  const result = await request.get<never, ApiResponse<KnowledgeBlock>>(
    `${path}/${encodeURIComponent(blockRef)}`, {
      params: external ? { connectorId, direction: 'CURRENT' } : project ? { cursor } : { direction: 'CURRENT', cursor, baseId }, signal,
    });
  const current = result.data;
  if (result.code === 410 || expiredBlock(current) || (result.code === 200 && current?.blockRef === blockRef
    && (String(current.revision) !== String(revision) || (external && current.connectorId !== connectorId)))) throw new StaleBlockError();
  if (result.code !== 200 || current?.status === 'UNAVAILABLE' || current?.coverage === 'UNAVAILABLE' || current?.blockRef !== blockRef
    || typeof current.content !== 'string') throw new Error('Block unavailable');
  // A historical external hit is one cached block. Never expose a provider cursor or adjacent reference.
  if (external) {
    if (!readableBlock(current)) throw new Error('Block unavailable');
    return { blockRef, connectorId, revision, title: current.title, source: 'external',
      content: current.content, complete: current.complete, nextCursor: null };
  }
  return current;
}

export type ReviewModel = Pick<AiChatRequest, 'provider' | 'model' | 'reasoningEffort' | 'enableTools'>;

// Review has its own receipt. A busy or foreign session can legitimately resolve to a different chat.
// Do not overwrite the main composer's pending submission, attachments, or recovery locator.
export function submitIncidentReview(
  key: string, incidentRef: string, sessionId: string | undefined, message: string, model: ReviewModel, signal: AbortSignal,
): Promise<ApiResponse<ChatSubmissionResult>> {
  if (!isIncidentRef(incidentRef)) throw new Error('Invalid incident reference');
  const body: AiChatRequest = {
    incidentRef, sessionId, message, viewerZone: viewerZone(), executionMode: 'PLAN',
    enableTools: model.enableTools ?? true, provider: model.provider, model: model.model, reasoningEffort: model.reasoningEffort,
  };
  return request.post('/v1/ai/chat/runs', body, { signal, headers: { 'Idempotency-Key': key } });
}

export function checkIncidentReview(key: string, signal: AbortSignal): Promise<ApiResponse<ChatSubmissionResult>> {
  return request.get('/v1/ai/chat/runs/submission', { signal, headers: { 'Idempotency-Key': key } });
}
