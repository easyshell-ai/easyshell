import request from './request';
import { getToken, clearSession, getSessionEpoch, subscribeSessionEpoch } from './request';
import i18n from '../i18n';
import { newIdempotencyKey } from '../utils/idempotencyKey';
import type {
  AiChatCompaction,
  AiChatMessagePage,
  ChatRunSnapshot,
  ChatRecoverySnapshot,
} from '../pages/ai/chat/types';
export type {
  AiChatCompaction,
  AiChatCompactionReason,
  AiChatCompactionStatus,
  AiChatMessagePage,
} from '../pages/ai/chat/types';
import type {
  ApiResponse,
  PageResponse,
  Task,
  AiConfigVO,
  AiConfigSaveRequest,
  AiTestRequest,
  AiTestResult,
  AiRiskRulesVO,
  AiRiskRulesSaveRequest,
  AiRiskAssessRequest,
  RiskAssessment,
  AiChatSession,
  AiChatMessage,
  AiChatRequest,
  AiScheduledTask,
  AiScheduledTaskRequest,
  AiInspectReport,
  AiAlertRequest,
  AiAlertAnalysis,
  BuiltInTemplate,
  AgentEvent,
} from '../types';

export function getAiConfig(): Promise<ApiResponse<AiConfigVO>> {
  return request.get('/v1/ai/config');
}

export function saveAiConfig(data: AiConfigSaveRequest): Promise<ApiResponse<null>> {
  return request.put('/v1/ai/config', data);
}

export function testAiConnection(data: AiTestRequest): Promise<ApiResponse<AiTestResult>> {
  return request.post('/v1/ai/config/test', data);
}

export interface AiReadiness {
  aiEnabled: boolean;
  chatProvider: string;
  chatModel: string;
  chatReady: boolean;
  embeddingProvider: string;
  embeddingModel: string;
  embeddingReady: boolean;
  sopReady: boolean;
  missing: string[];
}

export function getAiReadiness(): Promise<ApiResponse<AiReadiness>> {
  return request.get('/v1/ai/config/readiness');
}

export function isAiReadiness(value: unknown): value is AiReadiness {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return false;
  const candidate = value as Partial<AiReadiness>;
  return typeof candidate.aiEnabled === 'boolean' && typeof candidate.chatReady === 'boolean';
}

export interface AiProviderConnection {
  id: string;
  displayName: string;
  preset: string | null;
  protocol: string;
  authType: string;
  baseUrl: string | null;
  credentialPresent: boolean;
  enabled: boolean;
  archived: boolean;
  revision: number;
  discoveryStatus: string | null;
  discoveryError: string | null;
  lastDiscoveryAt: string | null;
  createdAt: string | null;
  updatedAt: string | null;
}

export interface ModelCapabilities {
  chat?: boolean | null;
  maxTools?: number | null;
  contextWindow?: number | null;
  maxOutputTokens?: number | null;
  imageInput?: boolean | null;
  pdfInput?: boolean | null;
}

export interface AiProviderModel {
  id: number;
  connectionId: string;
  modelId: string;
  displayName: string | null;
  source: string;
  enabled: boolean;
  missing: boolean;
  capabilitiesJson: string | null;
  capabilities?: ModelCapabilities;
  contextWindow: number | null;
  maxOutputTokens: number | null;
  paramsJson: string | null;
  firstSeenAt: string | null;
  lastSeenAt: string | null;
}

export interface AiProviderCatalog {
  connection: AiProviderConnection;
  models: AiProviderModel[];
}

export interface AiModelDefaults {
  chat: string;
  embedding: string;
}

export interface AiProviderDraft {
  displayName: string;
  preset?: string;
  protocol: string;
  authType?: string;
  baseUrl?: string;
  apiKey?: string;
  modelId?: string;
  modelDisplayName?: string;
  enabled?: boolean;
}

export interface AiProviderUpdate {
  displayName?: string;
  baseUrl?: string;
  apiKey?: string;
  replaceApiKey?: boolean;
  clearCredential?: boolean;
  enabled?: boolean;
  revision: number;
}

export function getProviderConnections(includeArchived = false): Promise<ApiResponse<AiProviderConnection[]>> {
  return request.get('/v1/ai/providers', { params: { includeArchived } });
}

export function getProviderCatalog(): Promise<ApiResponse<AiProviderCatalog[]>> {
  return request.get('/v1/ai/providers/catalog');
}

export interface ChatModelCatalog {
  legacyDiscovery: boolean;
  groups: Array<{
    provider: string;
    label: string;
    models: Array<{ model: string; label: string; capabilities?: ModelCapabilities }>;
  }>;
}

export function getChatModelCatalog(): Promise<ApiResponse<ChatModelCatalog>> {
  return request.get('/v1/ai/providers/chat-catalog');
}

export function getProviderConnection(id: string): Promise<ApiResponse<AiProviderCatalog>> {
  return request.get(`/v1/ai/providers/${encodeURIComponent(id)}`);
}

export function createProviderConnection(data: AiProviderDraft): Promise<ApiResponse<AiProviderConnection>> {
  return request.post('/v1/ai/providers', data);
}

export function updateProviderConnection(id: string, data: AiProviderUpdate): Promise<ApiResponse<AiProviderConnection>> {
  return request.patch(`/v1/ai/providers/${encodeURIComponent(id)}`, data);
}

export function archiveProviderConnection(id: string, revision: number): Promise<ApiResponse<void>> {
  return request.delete(`/v1/ai/providers/${encodeURIComponent(id)}`, { params: { revision } });
}

export function syncProviderModels(id: string): Promise<ApiResponse<AiProviderModel[]>> {
  return request.post(`/v1/ai/providers/${encodeURIComponent(id)}/sync-models`);
}

export function getConnectionModels(id: string, includeDisabled = true): Promise<ApiResponse<AiProviderModel[]>> {
  return request.get(`/v1/ai/providers/${encodeURIComponent(id)}/models`, { params: { includeDisabled } });
}

export function patchProviderModel(id: string, modelRecordId: number, data: {
  enabled?: boolean; displayName?: string; contextWindow?: number; maxOutputTokens?: number;
  params?: Record<string, unknown>;
}): Promise<ApiResponse<AiProviderModel>> {
  return request.patch(`/v1/ai/providers/${encodeURIComponent(id)}/models/${modelRecordId}`, data);
}

export function deleteProviderModel(id: string, modelRecordId: number): Promise<ApiResponse<void>> {
  return request.delete(`/v1/ai/providers/${encodeURIComponent(id)}/models/${modelRecordId}`);
}

export function previewProviderModels(data: { protocol: string; baseUrl?: string; apiKey?: string }): Promise<ApiResponse<{ id: string; name: string }[]>> {
  return request.post('/v1/ai/providers/preview', data);
}

export function importLegacyConnections(): Promise<ApiResponse<AiProviderConnection[]>> {
  return request.post('/v1/ai/providers/import-legacy');
}

export function testProviderConnection(id: string, model?: string): Promise<ApiResponse<AiTestResult>> {
  return request.post(`/v1/ai/providers/${encodeURIComponent(id)}/test`, null, { params: model ? { model } : undefined });
}

export function getModelDefaults(): Promise<ApiResponse<AiModelDefaults>> {
  return request.get('/v1/ai/model-defaults');
}

export function saveModelDefaults(data: { chat?: string; embedding?: string }): Promise<ApiResponse<AiModelDefaults>> {
  return request.patch('/v1/ai/model-defaults', data);
}

export function getRiskRules(): Promise<ApiResponse<AiRiskRulesVO>> {
  return request.get('/v1/ai/risk/rules');
}

export function saveRiskRules(data: AiRiskRulesSaveRequest): Promise<ApiResponse<null>> {
  return request.put('/v1/ai/risk/rules', data);
}

export function assessRisk(data: AiRiskAssessRequest): Promise<ApiResponse<RiskAssessment>> {
  return request.post('/v1/ai/risk/assess', data);
}

export function getChatSessions(): Promise<ApiResponse<AiChatSession[]>> {
  return request.get('/v1/ai/chat/sessions');
}

/** Creates an empty transcript shell without starting a model run. */
export function createChatSession(data?: { title?: string; workspaceClusterId?: number | null }): Promise<ApiResponse<AiChatSession>> {
  return request.post('/v1/ai/chat/sessions', data ?? {});
}

/** Reads the existing session list; child discovery never starts a run. */
export async function getChildChatSessions(parentSessionId: string): Promise<ApiResponse<AiChatSession[]>> {
  const response = await getChatSessions();
  return { ...response, data: response.data?.filter(session => session.parentSessionId === parentSessionId) };
}

export function getChatMessages(sessionId: string): Promise<ApiResponse<AiChatMessage[]>> {
  return request.get(`/v1/ai/chat/sessions/${sessionId}/messages`);
}

/**
 * One cursor page of persisted history. `beforeId` is exclusive: omit it for the
 * newest page, then pass the previous `nextBeforeId` to walk toward the beginning.
 */
export function getChatMessagesPage(
  sessionId: string,
  options: { beforeId?: number; limit?: number } = {},
): Promise<ApiResponse<AiChatMessagePage>> {
  return request.get(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/messages/page`, {
    params: {
      ...(options.beforeId != null ? { beforeId: options.beforeId } : {}),
      ...(options.limit != null ? { limit: options.limit } : {}),
    },
  });
}

/** Latest persisted context checkpoint for a session, including failed/running ones. */
export function getChatCompaction(sessionId: string): Promise<ApiResponse<AiChatCompaction | null>> {
  return request.get(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/compaction`);
}

/**
 * Offer a durable steer. The server decides between steer and queue admission and
 * always returns the stored row, so callers must not append the message locally.
 */
export function steerChat(sessionId: string, data: AiChatRequest): Promise<ApiResponse<AiChatQueueItem>> {
  return request.post(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/steer`, data);
}

export interface AiChatQueueItem {
  id: number;
  sessionId: string;
  message: string;
  state: 'PENDING' | 'SENDING' | 'FAILED';
  delivery: 'queue' | 'steer';
  attempts: number;
  lastError?: string | null;
  createdAt?: string;
}

/** One server-side send-now decision; only queue rows expose the action. */
export type ChatQueueSendNowAction = 'STEER' | 'DISPATCHED' | 'QUEUED' | 'QUEUED_AFTER_RUN' | 'REJECTED';

export interface ChatQueueSendNowResult {
  id: number;
  delivery: 'queue' | 'steer';
  action: ChatQueueSendNowAction;
  runId?: string | null;
  sessionId?: string | null;
  reason?: string | null;
}

export function getChatQueue(sessionId?: string): Promise<ApiResponse<AiChatQueueItem[]>> {
  return request.get('/v1/ai/chat/queue', { params: sessionId ? { sessionId } : undefined });
}

export function enqueueChatQueue(data: AiChatRequest): Promise<ApiResponse<AiChatQueueItem>> {
  return request.post('/v1/ai/chat/queue', data);
}

export function editChatQueue(id: number, message: string): Promise<ApiResponse<AiChatQueueItem>> {
  return request.patch(`/v1/ai/chat/queue/${id}`, { message });
}

export function deleteChatQueue(id: number): Promise<ApiResponse<void>> {
  return request.delete(`/v1/ai/chat/queue/${id}`);
}

/** One server-side decision for a queued item; busy sessions keep the row queued. */
export function sendChatQueueNow(id: number): Promise<ApiResponse<ChatQueueSendNowResult>> {
  return request.post(`/v1/ai/chat/queue/${id}/send-now`);
}

export function retryChatQueue(id: number): Promise<ApiResponse<void>> {
  return request.post(`/v1/ai/chat/queue/${id}/retry`);
}

export function getChatTrace(sessionId: string): Promise<ApiResponse<import('../types').ChatTraceEntry[]>> {
  return request.get(`/v1/ai/chat/sessions/${sessionId}/trace`);
}

export function deleteChatSession(sessionId: string): Promise<ApiResponse<null>> {
  return request.delete(`/v1/ai/chat/sessions/${sessionId}`);
}

export interface AiChatSessionUpdate {
  title?: string;
  archived?: boolean;
}

/** Rename or archive/restore a user root; delegated children stay read-only. */
export function updateChatSession(sessionId: string, data: AiChatSessionUpdate): Promise<ApiResponse<import('../types').AiChatSession>> {
  return request.patch(`/v1/ai/chat/sessions/${sessionId}`, data);
}

export interface ChatDecisionResult {
  suspended?: boolean;
  suspendedRunId?: string | null;
  resumedRunId?: string | null;
}

export function approveExecution(taskId: string, decision?: 'ALWAYS'): Promise<ApiResponse<ChatDecisionResult>> {
  const path = `/v1/ai/chat/approve/${encodeURIComponent(taskId)}`;
  return decision ? request.post(path, { decision }) : request.post(path);
}

export function rejectExecution(taskId: string): Promise<ApiResponse<ChatDecisionResult>> {
  return request.post(`/v1/ai/chat/reject/${taskId}`);
}

export function confirmPlan(sessionId: string, planId: string): Promise<ApiResponse<ChatDecisionResult>> {
  return request.post(`/v1/ai/chat/sessions/${sessionId}/plan/confirm`, { planId });
}

export function rejectPlan(sessionId: string, planId: string): Promise<ApiResponse<ChatDecisionResult>> {
  return request.post(`/v1/ai/chat/sessions/${sessionId}/plan/reject`, { planId });
}

export function decidePlatformOperation(sessionId: string, operationId: string, decision: 'confirm' | 'reject'): Promise<ApiResponse<null>> {
  return request.post(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/platform-operations/${encodeURIComponent(operationId)}/${decision}`);
}

export function approveCheckpoint(sessionId: string, stepIndex: number): Promise<ApiResponse<null>> {
  return request.post(`/v1/ai/chat/sessions/${sessionId}/checkpoint/${stepIndex}/approve`);
}

export function rejectCheckpoint(sessionId: string, stepIndex: number): Promise<ApiResponse<null>> {
  return request.post(`/v1/ai/chat/sessions/${sessionId}/checkpoint/${stepIndex}/reject`);
}

export function saveProcessData(sessionId: string, processData: string): Promise<ApiResponse<null>> {
  return request.post(`/v1/ai/chat/sessions/${sessionId}/process-data`, { processData });
}

export function getPendingApprovals(status: 'pending' | 'approved' | 'rejected' | 'expired' | 'all' = 'pending'): Promise<ApiResponse<Task[]>> {
  return request.get('/v1/ai/chat/pending-approvals', { params: { status } });
}

export interface SessionApproval {
  id: string;
  name: string;
  riskLevel?: string | null;
  approvalStatus?: string | null;
  createdAt?: string | null;
  sessionId: string;
  confirmationId?: string | null;
  confirmationStatus?: string | null;
  expiresAt?: string | null;
  canConfirm?: boolean;
  dispatchedTaskId?: string | null;
  /** Server-assigned provenance; AI operations never use the risk-based page policy. */
  source?: string | null;
  eligible?: boolean;
}

/** Session-scoped pending approvals; the server derives them from frozen provenance. */
export function getSessionApprovals(sessionId: string, includeDescendants = false): Promise<ApiResponse<SessionApproval[]>> {
  return request.get(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/approvals`,
    includeDescendants ? { params: { includeDescendants } } : undefined);
}

const STREAM_TIMEOUT_MS = 180_000;

/** Display facts at latestSequence. These never authorize execution or resubmission. */
export type RecoverableChatRun = ChatRunSnapshot & {
  finalized?: boolean;
  presentationEvents?: AgentEvent[];
  error?: string | null;
};

export function isChatRunFinalized(run: RecoverableChatRun): boolean {
  return run.finalized ?? !['RUNNING', 'STOPPING'].includes(run.status);
}

export function getChatRecovery(
  sessionId: string,
  messageLimit?: number,
): Promise<ApiResponse<ChatRecoverySnapshot>> {
  return request.get(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/recovery`, {
    params: messageLimit != null ? { messageLimit } : undefined,
  });
}

export function getChatRun(runId: string, signal?: AbortSignal): Promise<ApiResponse<ChatRunSnapshot>> {
  const path = `/v1/ai/chat/runs/${encodeURIComponent(runId)}`;
  return signal ? request.get(path, { signal }) : request.get(path);
}

export function stopChatRun(runId: string): Promise<ApiResponse<null>> {
  return request.post(`/v1/ai/chat/runs/${encodeURIComponent(runId)}/stop`);
}

/** Stop the active run when the client has not received its runId yet. */
export function stopChatSession(sessionId: string): Promise<ApiResponse<null>> {
  return request.post(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/stop`);
}

export interface ChatSubmissionResult {
  status: 'ASSOCIATED' | 'UNKNOWN' | 'ABANDONED' | 'RETIRED';
  canRetire?: boolean;
  sessionUnavailable?: boolean;
  retryable: false;
  runId: string | null;
  sessionId: string | null;
  run: ChatRunSnapshot | null;
}

const SUBMISSION_KEY = 'easyshell-chat-submission';
const SUBMISSION_GENERATION = 'easyshell-chat-submission-generation';
interface PendingSubmission {
  key: string;
  accountId: string;
  generation: string;
  requestedSessionId?: string;
  sessionId?: string;
  runId?: string;
  draftRevision?: string;
  attachmentIds?: string[];
}

export class ChatSubmissionError extends Error {
  readonly outcome: 'unresolved' | 'rejected' | 'unavailable';
  readonly canRetire: boolean;

  constructor(outcome: ChatSubmissionError['outcome'], detail?: string, canRetire = false) {
    super(detail || i18n.t(outcome === 'unavailable' ? 'workspace.resourceSessionUnavailable' : `workspace.submission.${outcome}`));
    this.outcome = outcome;
    this.canRetire = canRetire;
  }
}

subscribeSessionEpoch(() => {
  try {
    sessionStorage.removeItem(SUBMISSION_KEY);
    sessionStorage.removeItem(SUBMISSION_GENERATION);
  } catch { /* Storage policy must not interrupt logout and other epoch listeners. */ }
});

async function submissionOwner(epoch: number): Promise<{ accountId: string; generation: string }> {
  // Never infer an account from a token, a display name or persisted client data.
  const response = await request.get<never, ApiResponse<{ id: number | string }>>('/v1/auth/me');
  if (epoch !== getSessionEpoch()) throw new Error('Request belongs to an expired session');
  const id = response.code === 200 ? response.data?.id : null;
  if ((typeof id !== 'number' && typeof id !== 'string') || !String(id).trim()) throw new Error('Account unavailable');
  let generation = sessionStorage.getItem(SUBMISSION_GENERATION);
  if (!generation) {
    generation = newIdempotencyKey();
    sessionStorage.setItem(SUBMISSION_GENERATION, generation);
  }
  return { accountId: String(id), generation };
}

function readSubmissionMarker(): PendingSubmission | null {
  try {
    return JSON.parse(sessionStorage.getItem(SUBMISSION_KEY) || 'null') as PendingSubmission | null;
  } catch { /* Corrupt metadata must never become an execution request. */ }
  return null;
}

function pendingSubmission(owner: { accountId: string; generation: string }): PendingSubmission | null {
  const value = readSubmissionMarker();
  if (value && value.accountId === owner.accountId && value.generation === owner.generation
    && typeof value.key === 'string' && /^[\da-f-]{36}$/i.test(value.key)) return value;
  sessionStorage.removeItem(SUBMISSION_KEY);
  return null;
}

function isCurrentSubmission(pending: PendingSubmission): boolean {
  const current = readSubmissionMarker();
  return current?.key === pending.key && current.accountId === pending.accountId && current.generation === pending.generation;
}

function matchesAssociation(pending: PendingSubmission, result: ChatSubmissionResult | null): result is ChatSubmissionResult & { runId: string; sessionId: string } {
  return result?.status === 'ASSOCIATED' && !!result.runId && !!result.sessionId
    && (!pending.requestedSessionId || pending.requestedSessionId === result.sessionId)
    && (!pending.sessionId || pending.sessionId === result.sessionId)
    && (!pending.runId || pending.runId === result.runId) && isCurrentSubmission(pending);
}

function rememberAssociation(pending: PendingSubmission, result: ChatSubmissionResult | null): ChatRunSnapshot | null {
  if (!matchesAssociation(pending, result) || result.sessionUnavailable || !result.run
    || result.run.runId !== result.runId || result.run.sessionId !== result.sessionId) return null;
  sessionStorage.setItem(SUBMISSION_KEY, JSON.stringify({ ...pending, sessionId: result.sessionId, runId: result.runId }));
  return result.run;
}

function clearSubmission(pending: PendingSubmission) {
  if (isCurrentSubmission(pending)) sessionStorage.removeItem(SUBMISSION_KEY);
}

export type ReleasedChatSubmission = { sessionId?: string; attachmentIds: string[]; retired: boolean; unavailable?: { draftRevision?: string } };
type RestoreSubmissionDraft = (draft: ReleasedChatSubmission) => void;

function releaseSubmission(pending: PendingSubmission, result: ChatSubmissionResult, restore?: RestoreSubmissionDraft) {
  clearSubmission(pending);
  restore?.({ sessionId: pending.requestedSessionId,
    attachmentIds: Array.isArray(pending.attachmentIds) ? pending.attachmentIds : [], retired: result.status === 'RETIRED' });
}

/** An accepted receipt with no readable session settles only the exact pending request. */
function settleUnavailableSession(pending: PendingSubmission, result: ChatSubmissionResult | null, restore?: RestoreSubmissionDraft): boolean {
  if (!matchesAssociation(pending, result) || result.sessionUnavailable !== true || result.run != null) return false;
  clearSubmission(pending);
  if (!restore) throw new ChatSubmissionError('unavailable');
  restore({ sessionId: result.sessionId, attachmentIds: [], retired: false, unavailable: { draftRevision: pending.draftRevision } });
  return true;
}

export function associatedChatDraftRevision(run: ChatRunSnapshot): string | undefined {
  try {
    const pending = JSON.parse(sessionStorage.getItem(SUBMISSION_KEY) || 'null') as PendingSubmission | null;
    return pending?.runId === run.runId && pending.sessionId === run.sessionId ? pending.draftRevision : undefined;
  } catch { return undefined; }
}

async function lookupSubmission(pending: PendingSubmission, epoch: number, signal?: AbortSignal, restore?: RestoreSubmissionDraft): Promise<ChatRunSnapshot | null> {
  // Bounded reads only. A 404 can race admission/association and is not permission to POST.
  for (let attempt = 0; attempt < 3; attempt++) {
    if (epoch !== getSessionEpoch() || signal?.aborted) throw new Error('Submission reader detached');
    try {
      const response = await request.get<never, ApiResponse<ChatSubmissionResult>>('/v1/ai/chat/runs/submission', {
        headers: { 'Idempotency-Key': pending.key }, signal,
      });
      if (epoch !== getSessionEpoch() || signal?.aborted) throw new Error('Submission reader detached');
      const result = response.code === 200 ? response.data : null;
      if (settleUnavailableSession(pending, result, restore)) return null;
      if (result?.status === 'ABANDONED' || result?.status === 'RETIRED') {
        // A submission reader has no draft-restoration owner; leave terminal metadata
        // for the explicit check or reload to consume.
        if (!restore && result.status === 'RETIRED') throw new ChatSubmissionError('unresolved');
        releaseSubmission(pending, result, restore);
        return null;
      }
      const run = rememberAssociation(pending, result);
      if (run) return run;
      if (result?.status === 'UNKNOWN' && result.canRetire === true) {
        throw new ChatSubmissionError('unresolved', undefined, true);
      }
      if ([400, 401, 403, 409].includes(response.code)) break;
    } catch (error) {
      if (epoch !== getSessionEpoch() || signal?.aborted) throw new Error('Submission reader detached', { cause: error });
      if (error instanceof ChatSubmissionError) throw error;
    }
  }
  throw new ChatSubmissionError('unresolved');
}

/** A reload without a session locator can still find a lost new-session POST. */
export async function recoverChatSubmission(signal?: AbortSignal, restore?: RestoreSubmissionDraft): Promise<ChatRunSnapshot | null> {
  if (!sessionStorage.getItem(SUBMISSION_KEY)) return null;
  const epoch = getSessionEpoch();
  const owner = await submissionOwner(epoch);
  if (signal?.aborted) throw new Error('Submission reader detached');
  const pending = pendingSubmission(owner);
  return pending ? lookupSubmission(pending, epoch, signal, restore) : null;
}

/** An explicit resolution never resends chat data. Only the server can fence an unused key. */
export async function resolveChatSubmission(signal?: AbortSignal, restore?: RestoreSubmissionDraft, retire = false): Promise<ChatRunSnapshot | null> {
  if (!sessionStorage.getItem(SUBMISSION_KEY)) return null;
  const epoch = getSessionEpoch();
  const owner = await submissionOwner(epoch);
  if (signal?.aborted) return null;
  const pending = pendingSubmission(owner);
  if (!pending) return null;
  try {
    const response = await request.post<never, ApiResponse<ChatSubmissionResult>>(`/v1/ai/chat/runs/submission/${retire ? 'retire' : 'abandon'}`, null, {
      headers: { 'Idempotency-Key': pending.key }, signal,
    });
    if (epoch !== getSessionEpoch() || signal?.aborted) throw new Error('Submission reader detached');
    const result = response.code === 200 ? response.data : null;
    if (settleUnavailableSession(pending, result, restore)) return null;
    if (result?.status === 'ABANDONED' || result?.status === 'RETIRED') {
      releaseSubmission(pending, result, restore);
      return null;
    }
    const run = rememberAssociation(pending, result);
    if (run) return run;
    if (result?.status === 'UNKNOWN' && result.canRetire === true) {
      throw new ChatSubmissionError('unresolved', undefined, true);
    }
  } catch (error) {
    if (epoch !== getSessionEpoch() || signal?.aborted) throw new Error('Submission reader detached', { cause: error });
    if (error instanceof ChatSubmissionError) throw error;
  }
  // An older server may not expose abandon. Association can still be recovered by GET.
  return lookupSubmission(pending, epoch, signal, restore);
}

/** Clear only after React has committed the associated session locator. */
export function acknowledgeChatSubmission(sessionId: string, runId: string): void {
  try {
    const pending = JSON.parse(sessionStorage.getItem(SUBMISSION_KEY) || 'null') as PendingSubmission | null;
    if (pending?.sessionId === sessionId && pending.runId === runId) sessionStorage.removeItem(SUBMISSION_KEY);
  } catch { /* Leave uncertain metadata for the authenticated recovery path. */ }
}

async function submitChatRun(data: AiChatRequest | null, epoch: number, signal: AbortSignal, draftRevision?: string): Promise<ChatRunSnapshot> {
  const owner = await submissionOwner(epoch);
  if (signal.aborted || epoch !== getSessionEpoch()) throw new Error('Submission reader detached');
  const prior = pendingSubmission(owner);
  if (prior) {
    // A new composer intent must not be consumed by an earlier submission.
    if (data) throw new ChatSubmissionError('unresolved');
    const run = await lookupSubmission(prior, epoch, signal);
    if (!run) throw new ChatSubmissionError('rejected');
    return run;
  }
  if (!data) throw new ChatSubmissionError('unresolved');
  const pending = { ...owner, key: newIdempotencyKey(), requestedSessionId: data.sessionId, draftRevision,
    attachmentIds: data.attachmentIds?.length ? data.attachmentIds : undefined };
  // Save before POST. Storage failure fails closed before any execution request.
  sessionStorage.setItem(SUBMISSION_KEY, JSON.stringify(pending));
  try {
    const response = await request.post<never, ApiResponse<ChatSubmissionResult>>('/v1/ai/chat/runs', data, {
      headers: { 'Idempotency-Key': pending.key }, signal,
    });
    if (epoch !== getSessionEpoch() || signal.aborted) throw new Error('Submission reader detached');
    const result = response.code === 200 ? response.data : null;
    settleUnavailableSession(pending, result);
    const run = rememberAssociation(pending, result);
    if (run) return run;
    // This endpoint returns UNKNOWN for failures after admission. The first POST's
    // validation/admission rejection can be retried explicitly with a new key.
    if (response.code === 400 || response.errorCode === 'CHAT_ADMISSION_REJECTED'
      || (response.code === 200 && response.data?.status === 'ABANDONED')) {
      clearSubmission(pending);
      throw new ChatSubmissionError('rejected', response.code === 200 ? undefined : response.message);
    }
  } catch (error) {
    if (epoch !== getSessionEpoch() || signal.aborted) throw new Error('Submission reader detached', { cause: error });
    if (error instanceof ChatSubmissionError) throw error;
  }
  const run = await lookupSubmission(pending, epoch, signal);
  if (!run) throw new ChatSubmissionError('rejected');
  return run;
}

/** Starts once; every recovery request is a GET. Aborting only detaches the reader. */
export function sendChatRunStream(
  data: AiChatRequest | null,
  onEvent: (event: AgentEvent) => void,
  onError: (error: Error) => void,
  onComplete: () => void,
  recovered?: ChatRunSnapshot,
  onRun?: (run: RecoverableChatRun) => void,
  onSnapshot?: (run: RecoverableChatRun) => void,
  draftRevision?: string,
): AbortController {
  const controller = new AbortController();
  const epoch = getSessionEpoch();
  const valid = () => !controller.signal.aborted && epoch === getSessionEpoch();
  const unsubscribe = subscribeSessionEpoch(() => { if (epoch !== getSessionEpoch()) controller.abort(); });
  let retryTimer: ReturnType<typeof setTimeout> | undefined;
  let retryResolve: (() => void) | undefined;
  const cleanup = () => { unsubscribe(); clearTimeout(retryTimer); retryResolve?.(); };
  controller.signal.addEventListener('abort', cleanup, { once: true });
  const pause = () => new Promise<void>(resolve => {
    retryResolve = resolve;
    retryTimer = setTimeout(resolve, 1000);
  });
  void (async () => {
    try {
      const run = recovered ?? await submitChatRun(data, epoch, controller.signal, draftRevision);
      if (!valid()) return;
      onEvent({ type: 'SESSION', sessionId: run.sessionId });
      if (['INTERRUPTED', 'UNKNOWN'].includes(run.status)) {
        onRun?.(run); // Association is known even if the run itself was interrupted.
        throw new Error(i18n.t('workspace.streamInterrupted'));
      }
      let cursor = 0;
      let snapshot: RecoverableChatRun = run;
      const rebuild = (next: RecoverableChatRun) => {
        if (next.runId !== run.runId || next.sessionId !== run.sessionId
          || !Number.isSafeInteger(next.latestSequence) || next.latestSequence < cursor)
          throw Object.assign(new Error('Invalid run snapshot'), { fatal: true });
        onRun?.(next);
        if (next.presentationEvents) {
          if (onSnapshot) onSnapshot(next);
          else {
            if (cursor > 0) throw Object.assign(new Error('Snapshot replacement requires a display consumer'), { fatal: true });
            onEvent({ type: 'CONTENT', content: next.content });
            next.presentationEvents.forEach(onEvent);
          }
          cursor = next.latestSequence;
        } else {
          // Old servers can only supply a complete contiguous replay.
          if (next.contentTruncated || next.oldestSequence > 1)
            throw Object.assign(new Error('Event gap; reload persisted session messages'), { fatal: true });
          for (const item of next.events) apply(item.sequence, item.event);
          if (cursor !== next.latestSequence) throw Object.assign(new Error('Incomplete run snapshot'), { fatal: true });
        }
        snapshot = next;
      };
      const apply = (sequence: number, event: AgentEvent) => {
        if (sequence <= cursor) return;
        if (sequence !== cursor + 1) throw new Error('Event gap; reload persisted session messages');
        cursor = sequence;
        onEvent(event);
      };
      const refresh = async () => {
        const result = await getChatRun(run.runId);
        if (!valid()) return;
        if (result.code !== 200 || !result.data) throw Object.assign(new Error(result.message || 'Run unavailable'), { fatal: true });
        rebuild(result.data);
      };
      rebuild(run);
      let failures = 0;
      while (valid()) {
        if (isChatRunFinalized(snapshot) && cursor === snapshot.latestSequence) {
          if (['INTERRUPTED', 'UNKNOWN'].includes(snapshot.status)) throw new Error(i18n.t('workspace.streamInterrupted'));
          onComplete();
          return;
        }
        let connected = false;
        try {
          const response = await fetch(`/api/v1/ai/chat/runs/${encodeURIComponent(run.runId)}/events?after=${cursor}`, {
            method: 'GET', signal: controller.signal,
            headers: { Authorization: getToken() ? `Bearer ${getToken()}` : '', Accept: 'text/event-stream', 'Accept-Language': i18n.language || 'zh-CN' },
          });
          connected = true;
          if (!valid()) return;
          if (!response.ok) {
            if (response.status === 401) { clearSession(); return; }
            if (response.status === 409) { await refresh(); continue; }
            if ([400, 401, 403, 410].includes(response.status)) throw Object.assign(new Error(`HTTP ${response.status}`), { fatal: true });
            throw new Error(`HTTP ${response.status}`);
          }
          const reader = response.body?.getReader();
          if (!reader) throw new Error('No response body');
          const decoder = new TextDecoder();
          let buffer = '';
          let reset = false;
          try {
            while (valid()) {
              const chunk = await reader.read();
              if (!valid()) return;
              if (chunk.done) break;
              buffer += decoder.decode(chunk.value, { stream: true }).replace(/\r\n/g, '\n');
              let boundary: number;
              while ((boundary = buffer.indexOf('\n\n')) >= 0) {
                const frame = buffer.slice(0, boundary);
                buffer = buffer.slice(boundary + 2);
                const lines = frame.split('\n');
                const payload = lines.filter(line => line.startsWith('data:')).map(line => line.slice(5).trimStart()).join('\n');
                 if (!payload) continue;
                 if (lines.some(line => line.trim() === 'event: reset')) {
                   reset = true;
                   break;
                 }
                const id = lines.find(line => line.startsWith('id:'))?.slice(3).trim();
                const sequence = Number(id);
                if (!id || !Number.isSafeInteger(sequence)) throw Object.assign(new Error('Invalid event cursor'), { fatal: true });
                 if (sequence > cursor + 1) { reset = true; break; }
                 try { apply(sequence, JSON.parse(payload)); }
                 catch (error) { throw Object.assign(error as Error, { fatal: true }); }
                failures = 0;
               }
               if (reset) { await reader.cancel(); break; }
            }
          } finally { reader.releaseLock(); }
          await refresh();
          if (!valid()) return;
          // EOF may precede finalization; reconnect from the last applied waterline.
          if (!isChatRunFinalized(snapshot)) await pause();
        } catch (error) {
          if (!valid()) return;
          if ((error as { fatal?: boolean }).fatal || ++failures >= 5) throw error;
          // An SSE read can fail after the service has finalized (including FAILED).
          // Ask for facts before reconnecting; never infer completion from EOF alone.
          try { if (connected) await refresh(); }
          catch (refreshError) {
            if ((refreshError as { fatal?: boolean }).fatal) throw refreshError;
          }
          if (!valid()) return;
          if (isChatRunFinalized(snapshot)) continue;
          await pause();
        }
      }
    } catch (error) {
      if (valid()) onError(error instanceof Error ? error : new Error(String(error)));
    } finally { cleanup(); }
  })();
  return controller;
}

export function sendChatStream(
  data: AiChatRequest,
  onEvent: (event: AgentEvent) => void,
  onError: (error: Error) => void,
  onComplete: () => void,
): AbortController {
  const controller = new AbortController();
  const epoch = getSessionEpoch();
  const isCurrentSession = () => epoch === getSessionEpoch();
  let fetchAbort: AbortController | undefined;
  let reader: ReadableStreamDefaultReader<Uint8Array> | undefined;
  let timeoutId: ReturnType<typeof setTimeout> | undefined;
  const cleanup = () => {
    clearTimeout(timeoutId);
    unsubscribe();
    controller.signal.removeEventListener('abort', cancel);
  };
  const cancel = () => {
    fetchAbort?.abort();
    if (reader) void reader.cancel().catch(() => {});
    cleanup();
  };
  const unsubscribe = subscribeSessionEpoch(() => {
    if (!isCurrentSession()) cancel();
  });
  controller.signal.addEventListener('abort', cancel, { once: true });

  const doFetch = () => {
    if (controller.signal.aborted || !isCurrentSession()) { cleanup(); return; }
    const token = getToken();
    let receivedTerminalEvent = false;
    let timedOut = false;

    const wrappedOnEvent = (event: AgentEvent) => {
      if (!isCurrentSession()) return;
      if (event.type === 'DONE' || event.type === 'ERROR') {
        receivedTerminalEvent = true;
      }
      onEvent(event);
    };

    // Keep timeout distinct from user cancellation, which is silent.
    fetchAbort = new AbortController();
    const activeFetch = fetchAbort;
    timeoutId = setTimeout(() => {
      if (!receivedTerminalEvent && !controller.signal.aborted) {
        timedOut = true;
        activeFetch.abort(new DOMException('Stream timeout', 'TimeoutError'));
      }
    }, STREAM_TIMEOUT_MS);

    fetch('/api/v1/ai/chat/stream', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'Authorization': token ? `Bearer ${token}` : '',
        'Accept': 'text/event-stream',
        'Accept-Language': i18n.language || 'zh-CN',
      },
      body: JSON.stringify(data),
      signal: activeFetch.signal,
    })
      .then(async (response) => {
        clearTimeout(timeoutId);
        if (!isCurrentSession() || controller.signal.aborted) { cleanup(); return; }
        if (!response.ok) {
          if (response.status === 401) {
            cleanup();
            clearSession();
            window.location.href = '/login';
            return;
          }
          throw new Error(`HTTP ${response.status}: ${response.statusText}`);
        }
        reader = response.body?.getReader();
        if (!reader) throw new Error('No response body');
        const activeReader = reader;

        const decoder = new TextDecoder();
        let buffer = '';

        try {
          while (true) {
            const { done, value } = await activeReader.read();
            if (!isCurrentSession() || controller.signal.aborted) { cleanup(); return; }
            if (done) break;

            buffer += decoder.decode(value, { stream: true });
            const lines = buffer.split('\n');
            buffer = lines.pop() || '';

            for (const line of lines) {
              if (line.startsWith('data:')) {
                const jsonStr = line.slice(5).trim();
                if (jsonStr) {
                  try {
                    const event: AgentEvent = JSON.parse(jsonStr);
                    wrappedOnEvent(event);
                  } catch { }
                }
              }
            }

            if (receivedTerminalEvent) {
              // After receiving DONE/ERROR, drain remaining buffer then let stream close naturally
              // DO NOT call reader.cancel() - it triggers server-side cancellation before doFinally runs
              if (buffer.startsWith('data:')) {
                const jsonStr = buffer.slice(5).trim();
                if (jsonStr) {
                  try {
                    const event: AgentEvent = JSON.parse(jsonStr);
                    wrappedOnEvent(event);
                  } catch { }
                }
                buffer = '';
              }
              // Simply break the loop - the server will close the stream naturally
              break;
            }
          }
        } catch (readErr) {
          if (!receivedTerminalEvent) throw readErr;
        }

        if (buffer.startsWith('data:')) {
          const jsonStr = buffer.slice(5).trim();
          if (jsonStr) {
            try {
              const event: AgentEvent = JSON.parse(jsonStr);
              wrappedOnEvent(event);
            } catch { }
          }
        }

        if (!receivedTerminalEvent) throw new Error(i18n.t('workspace.streamInterrupted'));
        if (isCurrentSession() && !controller.signal.aborted) onComplete();
        cleanup();
      })
      .catch((err) => {
        clearTimeout(timeoutId);

        if (controller.signal.aborted || !isCurrentSession()) { cleanup(); return; }

        if (receivedTerminalEvent) {
          cleanup();
          onComplete();
          return;
        }

        // A failed POST may already have side effects; without server-side
        // idempotency, even a network error must not trigger another request.
        cleanup();
        onError(timedOut ? new DOMException('Stream timeout', 'TimeoutError') :
          err instanceof Error ? err : new Error(String(err)));
      });
  };

  doFetch();
  return controller;
}

export function getScheduledTasks(): Promise<ApiResponse<AiScheduledTask[]>> {
  return request.get('/v1/ai/scheduled-tasks');
}

export function getScheduledOccurrences(id: number, limit = 20): Promise<ApiResponse<import('../types').AiScheduleOccurrence[]>> {
  return request.get(`/v1/ai/scheduled-tasks/${id}/occurrences`, { params: { limit } });
}

export function getScheduledTask(id: number): Promise<ApiResponse<AiScheduledTask>> {
  return request.get(`/v1/ai/scheduled-tasks/${id}`);
}

export function createScheduledTask(data: AiScheduledTaskRequest): Promise<ApiResponse<AiScheduledTask>> {
  return request.post('/v1/ai/scheduled-tasks', data);
}

export function updateScheduledTask(id: number, data: AiScheduledTaskRequest): Promise<ApiResponse<AiScheduledTask>> {
  return request.put(`/v1/ai/scheduled-tasks/${id}`, data);
}

export function deleteScheduledTask(id: number): Promise<ApiResponse<null>> {
  return request.delete(`/v1/ai/scheduled-tasks/${id}`);
}

export function enableScheduledTask(id: number): Promise<ApiResponse<null>> {
  return request.post(`/v1/ai/scheduled-tasks/${id}/enable`);
}

export function disableScheduledTask(id: number): Promise<ApiResponse<null>> {
  return request.post(`/v1/ai/scheduled-tasks/${id}/disable`);
}

export function runScheduledTask(id: number): Promise<ApiResponse<null>> {
  return request.post(`/v1/ai/scheduled-tasks/${id}/run`);
}

export function getTemplates(): Promise<ApiResponse<BuiltInTemplate[]>> {
  return request.get('/v1/ai/scheduled-tasks/templates');
}

export function analyzeAlert(data: AiAlertRequest): Promise<ApiResponse<AiAlertAnalysis>> {
  return request.post('/v1/ai/scheduled-tasks/alert/analyze', data);
}

export function getInspectReports(page: number = 0, size: number = 10): Promise<ApiResponse<PageResponse<AiInspectReport>>> {
  return request.get(`/v1/ai/inspect/reports?page=${page}&size=${size}`);
}

export function getInspectReport(id: number): Promise<ApiResponse<AiInspectReport>> {
  return request.get(`/v1/ai/inspect/reports/${id}`);
}

// GitHub Copilot OAuth Device Flow
export function copilotRequestDeviceCode(): Promise<ApiResponse<{ deviceCode: string; userCode: string; verificationUri: string; expiresIn: number; interval: number }>> {
  return request.post('/v1/ai/copilot/device-code');
}

export function copilotPollToken(deviceCode: string): Promise<ApiResponse<{ status: string; message: string }>> {
  return request.post('/v1/ai/copilot/poll-token', { deviceCode });
}

export function copilotGetStatus(): Promise<ApiResponse<{ authenticated: boolean }>> {
  return request.get('/v1/ai/copilot/status');
}

export function copilotLogout(): Promise<ApiResponse<null>> {
  return request.delete('/v1/ai/copilot/logout');
}

export function getCopilotModels(): Promise<ApiResponse<{ id: string; name: string; version: string }[]>> {
  return request.get('/v1/ai/copilot/models');
}

export function getProviderModels(provider: string): Promise<ApiResponse<{ id: string; name: string; capabilities?: ModelCapabilities }[]>> {
  return request.get('/v1/ai/config/models', { params: { provider } });
}
