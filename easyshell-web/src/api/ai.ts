import request, { getToken, clearSession, getSessionEpoch, subscribeSessionEpoch } from './request';
import type { RepairReuse } from './aiOps';
import i18n from '../i18n';
import { newIdempotencyKey } from '../utils/idempotencyKey';
import { matchesSubmissionTarget, type ReviewFork } from './chatEvidence';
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
  TaskDetail,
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
  BuiltInTemplate,
  AgentEvent,
} from '../types';

export function getAiConfig(): Promise<ApiResponse<AiConfigVO>> {
  return request.get('/v1/ai/config');
}

export const BUILT_IN_PROMPT_MODULES = ['core', 'modes', 'agents', 'operations', 'security', 'inspection', 'internal'] as const;

export interface BuiltInPrompt {
  module: typeof BUILT_IN_PROMPT_MODULES[number];
  id: string;
  version: number;
  sha256: string;
  content: string;
}

export function getBuiltInPrompts(): Promise<ApiResponse<BuiltInPrompt[]>> {
  return request.get('/v1/ai/config/prompts');
}

export interface SavedCustomPrompt {
  key: string;
  scope: 'PRIMARY_BASE' | 'NOT_APPLIED';
  content: string;
}

export function getSavedCustomPrompts(): Promise<ApiResponse<SavedCustomPrompt[]>> {
  return request.get('/v1/ai/config/prompts/custom');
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
  automaticChat?: string;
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
  systemDefault?: { connectionId: string; modelId: string } | null;
  automatic?: boolean;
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

let childListRead: { epoch: number; request: ReturnType<typeof getChatSessions> } | undefined;

/** Batch simultaneous transcript and Shell reads, never a later refresh or a reopened view. */
export async function getChildChatSessions(parentSessionId: string): Promise<ApiResponse<AiChatSession[]>> {
  const epoch = getSessionEpoch();
  if (childListRead?.epoch !== epoch) {
    const flight = { epoch, request: getChatSessions() };
    childListRead = flight;
    const detach = () => {
      if (childListRead === flight) childListRead = undefined;
      document.removeEventListener('visibilitychange', detach);
    };
    document.addEventListener('visibilitychange', detach);
    queueMicrotask(detach);
  }
  const response = await childListRead.request;
  return { ...response, data: response.data?.filter(session => session.parentSessionId === parentSessionId) };
}

export function getChatMessages(sessionId: string): Promise<ApiResponse<AiChatMessage[]>> {
  return request.get(`/v1/ai/chat/sessions/${sessionId}/messages`, { reject4xxEnvelope: true });
}

/**
 * One cursor page of persisted history. `beforeId` is exclusive: omit it for the
 * newest page, then pass the previous `nextBeforeId` to walk toward the beginning.
 */
export function getChatMessagesPage(
  sessionId: string,
  options: { beforeId?: number; limit?: number; expectedRevision?: number } = {},
): Promise<ApiResponse<AiChatMessagePage>> {
  return request.get(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/messages/page`, {
    reject4xxEnvelope: true,
    params: {
      ...(options.beforeId != null ? { beforeId: options.beforeId } : {}),
      ...(options.expectedRevision != null ? { expectedRevision: options.expectedRevision } : {}),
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
export function sendChatQueueNow(id: number, cancelQuestion?: AiChatRequest['cancelQuestion']): Promise<ApiResponse<ChatQueueSendNowResult>> {
  const path = `/v1/ai/chat/queue/${id}/send-now`;
  return cancelQuestion ? request.post(path, cancelQuestion) : request.post(path);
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
  return request.post(path, { decision: decision === 'ALWAYS' ? 'ALWAYS' : 'ONCE' });
}

export function rejectExecution(taskId: string): Promise<ApiResponse<ChatDecisionResult>> {
  return request.post(`/v1/ai/chat/reject/${encodeURIComponent(taskId)}`);
}

export function decidePlatformOperation(sessionId: string, operationId: string, decision: 'confirm' | 'reject'): Promise<ApiResponse<null>> {
  return request.post(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/platform-operations/${encodeURIComponent(operationId)}/${decision}`);
}

export function saveProcessData(sessionId: string, processData: string): Promise<ApiResponse<null>> {
  return request.post(`/v1/ai/chat/sessions/${sessionId}/process-data`, { processData });
}

export type ApprovalTask = Pick<Task, 'id' | 'name' | 'createdAt' | 'source' | 'riskLevel' | 'approvalStatus'> & {
  createdBy?: number | null;
  scriptContent?: string | null;
  confirmation?: TaskDetail['confirmation'];
};

export function getPendingApprovals(status: 'pending' | 'approved' | 'rejected' | 'expired' | 'all' = 'pending', signal?: AbortSignal): Promise<ApiResponse<ApprovalTask[]>> {
  return request.get('/v1/ai/chat/pending-approvals', { params: { status }, signal });
}

export interface SessionApproval extends RepairReuse {
  id: string;
  name: string;
  riskLevel?: string | null;
  approvalStatus?: string | null;
  createdAt?: string | null;
  sessionId: string;
  opsSession?: AiChatSession['opsSession'];
  confirmationId?: string | null;
  confirmationStatus?: string | null;
  expiresAt?: string | null;
  canConfirm?: boolean;
  dispatchedTaskId?: string | null;
  /** Server-assigned provenance; AI operations never use the risk-based page policy. */
  source?: string | null;
}

/** Session-scoped pending approvals; the server derives them from frozen provenance. */
export function getSessionApprovals(sessionId: string, includeDescendants = false): Promise<ApiResponse<SessionApproval[]>> {
  return request.get(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/approvals`,
    includeDescendants ? { params: { includeDescendants } } : undefined);
}

const STREAM_TIMEOUT_MS = 180_000;

/** Display facts at latestSequence. These never authorize execution or resubmission. */
export type RecoverableChatRun = ChatRunSnapshot & {
  reviewFork?: ReviewFork;
  presentationEvents?: AgentEvent[];
};

export function isChatRunFinalized(run: RecoverableChatRun): boolean {
  return run.finalized !== false && !['RUNNING', 'STOPPING'].includes(run.status);
}

export function getChatRecovery(
  sessionId: string,
  messageLimit?: number,
  signal?: AbortSignal,
): Promise<ApiResponse<ChatRecoverySnapshot>> {
  return request.get(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/recovery`, {
    reject4xxEnvelope: true,
    params: messageLimit != null ? { messageLimit } : undefined,
    ...(signal ? { signal } : {}),
  });
}

export function getChatRun(runId: string, signal?: AbortSignal): Promise<ApiResponse<ChatRunSnapshot>> {
  const path = `/v1/ai/chat/runs/${encodeURIComponent(runId)}`;
  return request.get(path, { reject4xxEnvelope: true, signal });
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
  reviewFork?: ReviewFork | null;
}

const SUBMISSION_KEY = 'easyshell-chat-submission';
const SUBMISSION_GENERATION = 'easyshell-chat-submission-generation';
interface PendingSubmission {
  key: string;
  accountId: string;
  generation: string;
  requestedSessionId?: string;
  incidentRef?: string;
  sessionId?: string;
  runId?: string;
  draftRevision?: string;
  attachmentIds?: string[];
  removedAttachmentIds?: string[];
}

export interface SubmissionFileEdits {
  removed: Set<string>;
  persist?: () => void;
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

/** A concurrent reader may already have pinned a destination for this same key. */
function isCurrentSubmission(pending: PendingSubmission, receipt?: ChatSubmissionResult): boolean {
  const current = readSubmissionMarker();
  return current?.key === pending.key && current.accountId === pending.accountId && current.generation === pending.generation
    && current.requestedSessionId === pending.requestedSessionId && current.incidentRef === pending.incidentRef
    && current.draftRevision === pending.draftRevision
    && (!current.sessionId || current.sessionId === receipt?.sessionId)
    && (!current.runId || current.runId === receipt?.runId)
    && (!pending.sessionId || pending.sessionId === current.sessionId)
    && (!pending.runId || pending.runId === current.runId);
}

function matchesAssociation(pending: PendingSubmission, result: ChatSubmissionResult | null): result is ChatSubmissionResult & { runId: string; sessionId: string } {
  return result?.status === 'ASSOCIATED' && matchesSubmissionTarget(pending.requestedSessionId, result, pending.incidentRef)
    && isCurrentSubmission(pending, result);
}

function rememberAssociation(pending: PendingSubmission, result: ChatSubmissionResult | null): RecoverableChatRun | null {
  if (!matchesAssociation(pending, result) || result.sessionUnavailable || !result.run
    || result.run.runId !== result.runId || result.run.sessionId !== result.sessionId) return null;
  sessionStorage.setItem(SUBMISSION_KEY, JSON.stringify({ ...pending, sessionId: result.sessionId, runId: result.runId }));
  // Only the submitted key's receipt can prove a transfer, never the nested run projection.
  const run: RecoverableChatRun = { ...result.run };
  if (result.reviewFork) run.reviewFork = result.reviewFork;
  else delete run.reviewFork;
  return run;
}

function clearUnassociatedSubmission(pending: PendingSubmission) {
  if (!isCurrentSubmission(pending)) throw new ChatSubmissionError('unresolved');
  sessionStorage.removeItem(SUBMISSION_KEY);
}

export type ReleasedChatSubmission = { sessionId?: string; attachmentIds: string[]; retired: boolean; unavailable?: { draftRevision?: string } };
type RestoreSubmissionDraft = (draft: ReleasedChatSubmission) => void;

function releaseSubmission(pending: PendingSubmission, result: ChatSubmissionResult, restore?: RestoreSubmissionDraft) {
  // The user can edit the draft while the resolution request is in flight.
  const removed = readSubmissionMarker()?.removedAttachmentIds;
  clearUnassociatedSubmission(pending);
  restore?.({ sessionId: pending.requestedSessionId,
    attachmentIds: Array.isArray(pending.attachmentIds)
      ? pending.attachmentIds.filter(id => !Array.isArray(removed) || !removed.includes(id)) : [], retired: result.status === 'RETIRED' });
}

/** An accepted receipt with no readable session settles only the exact pending request. */
function settleUnavailableSession(pending: PendingSubmission, result: ChatSubmissionResult | null, restore?: RestoreSubmissionDraft): boolean {
  if (!matchesAssociation(pending, result) || result.sessionUnavailable !== true || result.run != null) return false;
  sessionStorage.removeItem(SUBMISSION_KEY);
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

async function lookupSubmission(pending: PendingSubmission, epoch: number, signal?: AbortSignal, restore?: RestoreSubmissionDraft): Promise<RecoverableChatRun | null> {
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
export async function recoverChatSubmission(signal?: AbortSignal, restore?: RestoreSubmissionDraft): Promise<RecoverableChatRun | null> {
  if (!sessionStorage.getItem(SUBMISSION_KEY)) return null;
  const epoch = getSessionEpoch();
  const owner = await submissionOwner(epoch);
  if (signal?.aborted) throw new Error('Submission reader detached');
  const pending = pendingSubmission(owner);
  return pending ? lookupSubmission(pending, epoch, signal, restore) : null;
}

/** An explicit resolution never resends chat data. Only the server can fence an unused key. */
export async function resolveChatSubmission(signal?: AbortSignal, restore?: RestoreSubmissionDraft, retire = false): Promise<RecoverableChatRun | null> {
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

async function submitChatRun(data: AiChatRequest | null, epoch: number, signal: AbortSignal, draftRevision?: string,
  edits?: SubmissionFileEdits): Promise<RecoverableChatRun> {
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
    incidentRef: data.incidentRef,
    removedAttachmentIds: edits?.removed.size ? [...edits.removed] : undefined,
    attachmentIds: data.attachmentIds?.length ? data.attachmentIds : undefined };
  // Save before POST. Storage failure fails closed before any execution request.
  sessionStorage.setItem(SUBMISSION_KEY, JSON.stringify(pending));
  if (edits) edits.persist = () => {
    try {
      if (epoch !== getSessionEpoch() || !isCurrentSubmission(pending)) return;
      sessionStorage.setItem(SUBMISSION_KEY, JSON.stringify({ ...pending, removedAttachmentIds: [...edits.removed] }));
    } catch { /* An unavailable store must not prevent local removal. */ }
  };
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
      clearUnassociatedSubmission(pending);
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

// AiChatController sends a comment every 20s, including while no model events arrive.
const RUN_STREAM_IDLE_MS = 60_000;

interface RunEventFrame { event: string; id: string; data: string }

function runEventParser() {
  const decoder = new TextDecoder();
  let partial = '', event = '', id = '';
  let data: string[] = [];
  let afterCR = false;
  return function* parse(bytes: Uint8Array): Generator<RunEventFrame> {
    let text = decoder.decode(bytes, { stream: true });
    if (!text) return;
    // A CR ends the line immediately, even if the optional LF arrives in another read.
    if (afterCR && text.startsWith('\n')) text = text.slice(1);
    afterCR = text.endsWith('\r');
    const lines = text.split(/\r\n|[\r\n]/);
    lines[0] = partial + lines[0];
    partial = lines.pop()!;
    for (const line of lines) {
      if (!line) {
        yield { event, id, data: data.join('\n') };
        // Run events require their own sequence; never infer one from a preceding frame.
        event = id = '';
        data = [];
        continue;
      }
      if (line.startsWith(':')) continue;
      const colon = line.indexOf(':');
      const field = colon < 0 ? line : line.slice(0, colon);
      let value = colon < 0 ? '' : line.slice(colon + 1);
      if (value.startsWith(' ')) value = value.slice(1);
      if (field === 'data') data.push(value);
      if (field === 'event') event = value;
      if (field === 'id' && !value.includes('\0')) id = value;
    }
  };
}

type RunStreamResult = 'offline' | 'lost' | 'refresh' | number;

/** One GET attempt. A lost connection must not abort the run's recovery controller. */
async function readRunEvents(
  runId: string, after: number, signal: AbortSignal, consume: (frame: RunEventFrame) => boolean,
): Promise<RunStreamResult> {
  const connection = new AbortController();
  const abort = () => connection.abort();
  let timer: ReturnType<typeof setTimeout> | undefined;
  let reader: ReadableStreamDefaultReader<Uint8Array> | undefined;
  const watch = () => {
    clearTimeout(timer);
    timer = setTimeout(abort, RUN_STREAM_IDLE_MS);
  };
  // Race the entire attempt once: even a half-open read or cancel may never settle.
  const stopped = new Promise<'lost'>(resolve => {
    connection.signal.addEventListener('abort', () => resolve('lost'), { once: true });
  });
  const read = async (): Promise<RunStreamResult> => {
    const token = getToken();
    const response = await fetch(`/api/v1/ai/chat/runs/${encodeURIComponent(runId)}/events?after=${after}`, {
      method: 'GET', signal: connection.signal,
      headers: { Authorization: token ? `Bearer ${token}` : '', Accept: 'text/event-stream', 'Accept-Language': i18n.language || 'zh-CN' },
    }).catch(() => null);
    if (!response) return 'offline';
    if (connection.signal.aborted || !response.ok) {
      void response.body?.cancel().catch(() => {});
      return response.status;
    }
    reader = response.body?.getReader();
    if (!reader) return 'lost';
    const parse = runEventParser();
    watch();
    while (!connection.signal.aborted) {
      const chunk = await reader.read().catch(() => null);
      if (!chunk || connection.signal.aborted) return 'lost';
      if (chunk.done) {
        reader.releaseLock();
        reader = undefined;
        break;
      }
      if (!chunk.value.byteLength) continue;
      watch();
      for (const frame of parse(chunk.value)) {
        if (connection.signal.aborted || !consume(frame)) return 'refresh';
      }
    }
    return 'refresh';
  };
  signal.addEventListener('abort', abort, { once: true });
  watch();
  try {
    return await Promise.race([stopped, read()]);
  } finally {
    clearTimeout(timer);
    signal.removeEventListener('abort', abort);
    if (reader) {
      void reader.cancel().catch(() => {});
      reader.releaseLock();
    }
    connection.abort();
  }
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
  onRecovering?: (recovering: boolean) => void,
  fileEdits?: SubmissionFileEdits,
): AbortController {
  const controller = new AbortController();
  const epoch = getSessionEpoch();
  const valid = () => !controller.signal.aborted && epoch === getSessionEpoch();
  const unsubscribe = subscribeSessionEpoch(() => { if (epoch !== getSessionEpoch()) controller.abort(); });
  let retryResolve: (() => void) | undefined;
  const cleanup = () => {
    controller.signal.removeEventListener('abort', cleanup);
    unsubscribe();
    retryResolve?.();
  };
  controller.signal.addEventListener('abort', cleanup, { once: true });
  const pause = (failures: number) => new Promise<void>(resolve => {
    const wake = () => {
      clearTimeout(timer);
      window.removeEventListener('online', wake);
      document.removeEventListener('visibilitychange', foreground);
      retryResolve = undefined;
      resolve();
    };
    const foreground = () => { if (!document.hidden) wake(); };
    retryResolve = wake;
    window.addEventListener('online', wake);
    document.addEventListener('visibilitychange', foreground);
    const timer = setTimeout(wake, 1000 * 2 ** Math.min(4, Math.max(0, failures - 4)));
  });
  const httpError = (status: number, code?: number) => {
    const unavailable = [401, 403, 404, 410].includes(status);
    return Object.assign(new Error(`HTTP ${status}`), { status, code, fatal: unavailable || status === 400, unavailable });
  };
  void (async () => {
    try {
      const run = recovered ?? await submitChatRun(data, epoch, controller.signal, draftRevision, fileEdits);
      if (!valid()) return;
      onEvent({ type: 'SESSION', sessionId: run.sessionId });
      if (!valid()) return;
      if (['INTERRUPTED', 'UNKNOWN'].includes(run.status)) {
        onRun?.(run); // Association is known even if the run itself was interrupted.
        throw new Error(i18n.t('workspace.streamInterrupted'));
      }
      let cursor = 0;
      let snapshot: RecoverableChatRun = run;
      const rebuild = (next: RecoverableChatRun) => {
        if (next.runId !== run.runId || next.sessionId !== run.sessionId
          || !Number.isSafeInteger(next.latestSequence) || next.latestSequence < 0)
          throw Object.assign(new Error('Invalid run snapshot'), { fatal: true });
        // A restart can interrupt the last durable checkpoint behind already streamed
        // tokens. Only an explicit final interruption may replace that longer tail.
        const interrupted = next.status === 'INTERRUPTED' && next.finalized === true;
        if (next.latestSequence < cursor && !interrupted) return;
        onRun?.(next);
        if (!valid()) return;
        if (interrupted) {
          onSnapshot?.(next);
          throw Object.assign(new Error(i18n.t('workspace.streamInterrupted')), { fatal: true });
        }
        if (next.presentationEvents) {
          if (onSnapshot) onSnapshot(next);
          else {
            if (cursor > 0) throw Object.assign(new Error('Snapshot replacement requires a display consumer'), { fatal: true });
            onEvent({ type: 'CONTENT', content: next.content });
            for (const event of next.presentationEvents) {
              if (!valid()) return;
              onEvent(event);
            }
          }
          cursor = next.latestSequence;
        } else {
          // Old servers can only supply a complete contiguous replay.
          if (next.contentTruncated || next.oldestSequence > 1)
            throw Object.assign(new Error('Event gap; reload persisted session messages'), { fatal: true });
          for (const item of next.events) {
            if (!valid()) return;
            apply(item.sequence, item.event);
          }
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
        const result = await getChatRun(run.runId, controller.signal).catch(error => {
          const code = error?.response?.data?.code ?? error?.code;
          const status = error?.response?.status ?? error?.status ?? code;
          if (typeof status !== 'number') throw error;
          throw httpError(status, typeof code === 'number' ? code : undefined);
        });
        if (!valid()) return;
        if (result.code !== 200 || !result.data) throw httpError(result.code, result.code);
        rebuild(result.data);
      };
      rebuild(run);
      let failures = 0;
      let rejectedCursor = false;
      let recovering = false;
      const setRecovering = (value: boolean) => {
        if (value === recovering) return;
        recovering = value;
        onRecovering?.(value);
      };
      const consume = ({ event, id, data }: RunEventFrame) => {
        if (!valid() || event === 'reset') return false;
        // Heartbeats prove connectivity, but only new events reset the retry backoff.
        setRecovering(false);
        if (!valid()) return false;
        if (!data || event === 'heartbeat') return true;
        const sequence = Number(id);
        if (!/^\d+$/.test(id) || !Number.isSafeInteger(sequence))
          throw Object.assign(new Error('Invalid event cursor'), { fatal: true });
        if (sequence > cursor + 1) return false;
        if (sequence > cursor) {
          apply(sequence, JSON.parse(data));
          failures = 0;
        }
        return valid();
      };
      while (valid()) {
        if (isChatRunFinalized(snapshot) && cursor === snapshot.latestSequence) {
          if (['INTERRUPTED', 'UNKNOWN'].includes(snapshot.status)) throw new Error(i18n.t('workspace.streamInterrupted'));
          onComplete();
          return;
        }
        const result = rejectedCursor ? 'refresh' : await readRunEvents(run.runId, cursor, controller.signal, consume);
        if (!valid()) return;
        if (result === 401) { clearSession(); return; }
        if (result === 400 && cursor > 0) rejectedCursor = true;
        else if (typeof result === 'number') {
          const error = httpError(result);
          if (error.fatal) throw error;
        }
        if (result !== 'refresh') setRecovering(true);
        if (!valid()) return;
        // A rejected cursor cannot be retried unchanged. If the exact run GET is
        // temporarily offline, retry only that read until the snapshot is available.
        if (result !== 'offline' || failures >= 4) {
          const previous = cursor;
          try {
            await refresh();
            if (!valid()) return;
            if (isChatRunFinalized(snapshot)) continue;
            if (rejectedCursor && cursor === previous) throw httpError(400);
            rejectedCursor = false;
          } catch (error) {
            if ((error as { fatal?: boolean }).fatal) throw error;
          }
        }
        // EOF can precede finalization. Back off without losing the reader's cursor.
        if (!valid()) return;
        setRecovering(true);
        if (valid()) await pause(++failures);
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
          throw Object.assign(new Error(`HTTP ${response.status}: ${response.statusText}`), { status: response.status });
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

export function getScheduledOccurrences(id: number, limit = 20, source?: import('../router/paths').ScheduleHistorySource): Promise<ApiResponse<import('../types').AiScheduleOccurrence[]>> {
  return request.get(`/v1/ai/scheduled-tasks/${id}/occurrences`, { params: { limit, ...source } });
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

export function runScheduledTask(id: number, intent: { key: string; definitionVersion: number }): Promise<ApiResponse<null>> {
  const url = `/v1/ai/scheduled-tasks/${id}/run`;
  return request.post(url, { definitionVersion: intent.definitionVersion }, {
    headers: { 'Idempotency-Key': intent.key },
  });
}

export function getTemplates(): Promise<ApiResponse<BuiltInTemplate[]>> {
  return request.get('/v1/ai/scheduled-tasks/templates');
}

export function getInspectReports(page = 0, size = 10, grid?: Record<string, string>): Promise<ApiResponse<PageResponse<AiInspectReport>>> {
  return request.get('/v1/ai/inspect/reports', { params: { page, size, ...grid } });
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
