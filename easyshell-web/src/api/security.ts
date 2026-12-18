import request from './request';
import i18n from 'i18next';
import { visibleError } from '../i18n/visibleError';
import type { AiModelSettings, ApiResponse } from '../types';
import type { AutoApproveRequest } from './autoApprove';

/**
 * H-1 host-security API contract. Enum values mirror the server VO/DTO enums; JSON
 * fields (`verification`, `remediation`, `references`, snapshots) stay `unknown`
 * because the server returns arbitrary JsonNode content and the UI must only render it.
 */
export type SecuritySeverity = 'HIGH' | 'MEDIUM' | 'LOW';

export type SecurityDisposition =
  | 'OPEN'
  | 'ACKNOWLEDGED'
  | 'ACCEPTED'
  | 'FALSE_POSITIVE'
  | 'RESOLVED'
  | 'REOPENED'
  | 'NEEDS_REVIEW';

export type SecurityFindingType =
  | 'VULNERABILITY'
  | 'CONFIGURATION'
  | 'SUSPICIOUS_BEHAVIOR'
  | 'EXPOSURE'
  | 'INFORMATION';

export type SecurityConfidence = 'CONFIRMED' | 'LIKELY' | 'NEEDS_REVIEW';

export type SecurityObservationSource = 'AI' | 'VERIFY' | 'USER' | 'SYSTEM';

export type SecurityScanType = 'MANUAL' | 'SCHEDULED';

/** Render lifecycle of one immutable PDF report version. */
export type SecurityReportStatus = 'PENDING' | 'RENDERING' | 'READY' | 'FAILED' | 'UNKNOWN';

export interface SecurityReport {
  id: number;
  scanId: number;
  reportVersion: number;
  status: SecurityReportStatus;
  snapshotSha256: string | null;
  pdfSha256: string | null;
  sizeBytes: number | null;
  createdAt: string | null;
  generatedAt: string | null;
  lastError: string | null;
}

/** User-driven end of a scan; the server rejects every other terminal value. */
export type SecurityScanFinishStatus = 'COMPLETED' | 'CANCELLED';

export type SecurityScanStatus =
  | 'PENDING'
  | 'RUNNING'
  | 'WAITING'
  | 'COMPLETED'
  | 'PARTIAL'
  | 'FAILED'
  | 'CANCELLED';

export type SecurityScanTargetState =
  | 'PENDING'
  | 'RUNNING'
  | 'COMPLETED'
  | 'FAILED'
  | 'WAITING'
  | 'CANCELLED';

export interface SecurityOverview {
  totalFindings: number;
  unresolvedFindings: number;
  activeScans: number;
  bySeverity: Record<string, number>;
  byDisposition: Record<string, number>;
}

export interface SecurityFindingSummary {
  id: number;
  fingerprint: string;
  agentId: string;
  generation: number | null;
  assetKey: string | null;
  location: string | null;
  severity: SecuritySeverity;
  type: SecurityFindingType;
  confidence: SecurityConfidence;
  disposition: SecurityDisposition;
  title: string;
  firstSeenAt: string | null;
  lastSeenAt: string | null;
  resolvedAt: string | null;
  acceptedUntil: string | null;
  version: number | null;
  /** Current host identity projected by the server; null when the host is no longer known. */
  hostname?: string | null;
  hostIp?: string | null;
  hostOnline?: boolean | null;
  /** False when host retired or re-enrolled under a newer generation (read-only history). */
  generationCurrent?: boolean | null;
}

export interface SecurityObservation {
  id: number;
  scanId: number | null;
  source: SecurityObservationSource;
  taskId: string | null;
  jobId: string | null;
  sessionId: string | null;
  toolCallId: string | null;
  evidenceSummary: string | null;
  observedAt: string | null;
  receivedAt: string | null;
  late: boolean;
  findingRevision: number | null;
  resultCode: number | null;
  createdAt: string | null;
}

export interface SecurityStateEvent {
  id: number;
  fromDisposition: SecurityDisposition | null;
  toDisposition: SecurityDisposition;
  actorUserId: number | null;
  source: SecurityObservationSource;
  reason: string | null;
  expectedVersion: number | null;
  createdAt: string | null;
}

export interface SecurityFindingDetail {
  id: number;
  fingerprint: string;
  agentId: string;
  generation: number | null;
  assetKey: string | null;
  location: string | null;
  severity: SecuritySeverity;
  type: SecurityFindingType;
  confidence: SecurityConfidence;
  disposition: SecurityDisposition;
  title: string;
  description: string | null;
  attackScenario: string | null;
  verification: unknown;
  remediation: unknown;
  references: unknown;
  firstSeenAt: string | null;
  lastSeenAt: string | null;
  resolvedAt: string | null;
  acceptedUntil: string | null;
  createdBy: number | null;
  createdAt: string | null;
  updatedAt: string | null;
  version: number | null;
  hostname?: string | null;
  hostIp?: string | null;
  hostOnline?: boolean | null;
  generationCurrent?: boolean | null;
  /** The AI's stated reason for the severity; null for older records. Not an independent standard. */
  severityRationale?: string | null;
  observations: SecurityObservation[];
  stateEvents: SecurityStateEvent[];
}

export interface SecurityFindingPage {
  items: SecurityFindingSummary[];
  page: number;
  size: number;
  total: number;
  totalPages: number;
}

export type SecurityScriptKind = 'VERIFY' | 'REMEDIATE';

export type SecurityScriptCoverage = 'FINDING' | 'SYMPTOM';

export type SecurityScriptExecutionState =
  | 'PREPARED'
  | 'DISPATCHED'
  | 'UNKNOWN'
  | 'COMPLETED'
  | 'FAILED';

export type SecurityScriptApplyState =
  | 'PENDING'
  | 'APPLIED'
  | 'LATE'
  | 'CONFLICT'
  | 'REJECTED';

/** Metadata for one immutable version; the body is only returned by preview. */
export interface SecurityScriptVersion {
  id: number;
  findingId: number;
  kind: SecurityScriptKind;
  version: number;
  sha256: string;
  purpose: string | null;
  preconditions: string | null;
  impact: string | null;
  coverage: SecurityScriptCoverage;
  resultContract: unknown;
  active: boolean;
  createdBy: number | null;
  createdAt: string | null;
}

export type SecurityScriptReceipt = Pick<SecurityScriptVersion, 'id' | 'findingId' | 'kind' | 'version' | 'sha256'>;

export interface SecurityScriptGeneration {
  findingId: number;
  kind: SecurityScriptKind;
  sessionId: string | null;
  /** Initial attempt, even after input resumes the generation. */
  runId: string | null;
  status: 'RUNNING' | 'WAITING_INPUT' | 'COMPLETED' | 'FAILED' | 'CANCELLED' | 'UNKNOWN';
  receipt?: SecurityScriptReceipt | null;
}

export interface SecurityScriptPreview {
  versionId: number;
  findingId: number;
  kind: SecurityScriptKind;
  version: number;
  sha256: string;
  coverage: SecurityScriptCoverage;
  purpose: string | null;
  preconditions: string | null;
  impact: string | null;
  content: string;
  resultContract: unknown;
  active: boolean;
}

export interface SecurityScriptAttempt {
  id: number;
  findingId: number;
  findingRevision: number | null;
  scriptVersionId: number;
  scriptSha256: string;
  agentId: string;
  generation: number | null;
  taskId: string | null;
  jobId: string | null;
  confirmationId: string | null;
  executionState: SecurityScriptExecutionState;
  resultCode: number | null;
  resultSummary: string | null;
  receivedAt: string | null;
  appliedAt: string | null;
  applyState: SecurityScriptApplyState;
  createdAt: string | null;
}

export interface SecurityScriptAttemptPage {
  items: SecurityScriptAttempt[];
  page: number;
  size: number;
  total: number;
  totalPages: number;
}

export interface SecurityScriptConfirmation {
  id: string;
  status: string;
  dispatchedTaskId: string | null;
  expiresAt: string | null;
  confirmable: boolean;
}

export interface SecurityScriptExecution {
  attempt: SecurityScriptAttempt;
  confirmation: SecurityScriptConfirmation | null;
}

export interface SecurityScriptCreateRequest {
  kind: SecurityScriptKind;
  coverage: SecurityScriptCoverage;
  content: string;
  purpose?: string;
  preconditions?: string;
  impact?: string;
  resultContract?: Record<string, unknown>;
}

export interface SecurityScriptFetchResult {
  content: string;
  sourceUrl: string;
  truncated: boolean;
}

export interface SecurityScriptExecuteRequest {
  /** Hash from the preview the user actually approved. */
  expectedSha256: string;
  note?: string;
}

/** `NOT_STARTED`: registered only, no AI submission exists. `UNKNOWN`: submission outcome unproven. */
export type SecurityLaunchState = 'NOT_STARTED' | 'SUBMITTED' | 'UNKNOWN' | 'STARTED';

export interface SecurityScanTarget {
  agentId: string;
  /** Current host identity (name / IP / online); null when the host record no longer exists. */
  hostname?: string | null;
  ip?: string | null;
  online?: boolean | null;
  /** Frozen identity recorded at scan admission; null on older scans (never backfilled). */
  snapshotHostname?: string | null;
  snapshotIp?: string | null;
  generationCurrent?: boolean | null;
  generation: number | null;
  state: SecurityScanTargetState;
  lastTaskId: string | null;
  lastSeenAt: string | null;
}

export interface SecurityScanProgress {
  latestStep?: {
    kind: 'TASK_EVIDENCE' | 'AI_RECORD' | 'HOST_TASK';
    summary: string;
    status?: number | null;
  } | null;
  waiting?: {
    kind: 'QUESTION' | 'RISK_CONFIRMATION' | 'PLAN_CONFIRMATION' | 'REPEATED_CALL' | 'OTHER';
    expiresAt?: string | null;
  } | null;
}

export interface SecurityScan extends SecurityScanProgress {
  id: number;
  scanType: SecurityScanType;
  actorUserId: number | null;
  aiSessionId: string;
  status: SecurityScanStatus;
  coverage: string | null;
  aiSummary?: string | null;
  requestSnapshot: unknown;
  definitionSnapshot: unknown;
  targets: SecurityScanTarget[];
  findingCount: number;
  observationCount: number;
  scheduledTaskId: number | null;
  occurrenceId: string | null;
  reportState: string | null;
  notificationState: string | null;
  createdAt: string | null;
  startedAt: string | null;
  finishedAt: string | null;
  version: number | null;
  /** Server-derived start facts; see SecurityLaunchState. */
  launchState?: SecurityLaunchState;
  /** True only for a MANUAL scan proven never submitted (also covers legacy empty #11/#12). */
  canStart?: boolean;
  /** True while the AI run may still be executing (RUNNING/WAITING manual or scheduled scan). */
  canStop?: boolean;
  /** Only the owner of a confirmed failed manual attempt can explicitly resume it. */
  canResume?: boolean;
  aiRunId?: string | null;
  /** Authoritative user-visible turn; aiRunId is one attempt inside it. */
  aiTurnId?: string | null;
  firstAiRunId?: string | null;
  firstAiTurnId?: string | null;
  objective?: string | null;
  scope?: string | null;
  updatedAt?: string | null;
  /** Count of session Shell tasks still running on hosts (distinguished from AI run stop). */
  inFlightTasks?: number;
}

export interface SecurityScanFields extends AiModelSettings {
  objective: string;
  scope?: string;
  agentKey?: string;
  targetAgentIds: string[];
  autoApprove?: AutoApproveRequest;
}

export type SecurityScanCreateRequest = SecurityScanFields & (
  | { createSession: true; sessionTitle?: string; aiSessionId?: never }
  | { aiSessionId: string; createSession?: never; sessionTitle?: never }
);

/** Bounded scan-list projection; request/definition snapshots stay detail-only. */
export interface SecurityScanSummary extends SecurityScanProgress {
  id: number;
  scanType: SecurityScanType;
  actorUserId: number | null;
  status: SecurityScanStatus;
  coverage: string | null;
  createdAt: string | null;
  startedAt: string | null;
  finishedAt: string | null;
  targetCount: number;
  findingCount: number;
  aiSessionId?: string | null;
  aiRunId?: string | null;
  objective?: string | null;
  launchState?: SecurityLaunchState;
  canStart?: boolean;
  canStop?: boolean;
  scheduledTaskId?: number | null;
  reportState?: string | null;
  updatedAt?: string | null;
  /** Up to 5 targets for list display; use targetCount for the total. */
  targets?: SecurityScanTargetBrief[];
}

export interface SecurityScanTargetBrief {
  agentId: string;
  hostname: string | null;
  ip: string | null;
  online: boolean | null;
}

export interface SecurityScanPage {
  items: SecurityScanSummary[];
  page: number;
  size: number;
  total: number;
  totalPages: number;
}

export interface SecurityScanQuery {
  status?: SecurityScanStatus;
  /** true: only PENDING/RUNNING/WAITING scans (active investigations). */
  active?: boolean;
  page?: number;
  size?: number;
}

export interface SecurityDispositionRequest {
  disposition: SecurityDisposition;
  reason: string;
  expectedVersion: number;
  /** RFC3339 timestamp with offset, only valid for ACCEPTED. */
  acceptedUntil?: string;
}

export interface SecurityFindingQuery {
  severity?: SecuritySeverity;
  /** Server query name; the value is a disposition enum. */
  status?: SecurityDisposition;
  /** Matches agent id, current hostname or IP (substring); no need to type an agentId. */
  host?: string;
  keyword?: string;
  scanId?: number;
  page?: number;
  size?: number;
}

export function getSecurityOverview(): Promise<ApiResponse<SecurityOverview>> {
  return request.get('/v1/security/overview');
}

export function getSecurityFindings(
  params: SecurityFindingQuery = {},
): Promise<ApiResponse<SecurityFindingPage>> {
  return request.get('/v1/security/findings', { params });
}

export function getSecurityFinding(id: number): Promise<ApiResponse<SecurityFindingDetail>> {
  return request.get(`/v1/security/findings/${id}`);
}

export function disposeSecurityFinding(
  id: number,
  data: SecurityDispositionRequest,
): Promise<ApiResponse<SecurityFindingDetail>> {
  return request.post(`/v1/security/findings/${id}/disposition`, data);
}

/** A card's draft id is also its submission key. Page launches have no draft headers. */
export function createSecurityScan(
  data: SecurityScanCreateRequest,
  idempotencyKey: string,
  draftVersion?: number,
): Promise<ApiResponse<SecurityScan>> {
  return request.post('/v1/security/scans', data, {
    headers: {
      'Idempotency-Key': idempotencyKey,
      ...(draftVersion != null && {
        'X-Chat-Draft': idempotencyKey,
        'X-Chat-Draft-Version': String(draftVersion),
      }),
    },
  });
}

export function getSecurityScanBySubmission(key: string): Promise<ApiResponse<SecurityScan>> {
  return request.get(`/v1/security/scans/submission/${encodeURIComponent(key)}`);
}

export function getSecurityScan(id: number, signal?: AbortSignal): Promise<ApiResponse<SecurityScan>> {
  const path = `/v1/security/scans/${id}`;
  return signal ? request.get(path, { signal, reject4xxEnvelope: true, headers: { 'Cache-Control': 'no-store' } })
    : request.get(path);
}

export interface SecurityInvestigationEdit {
  id: number;
  findingId: number | null;
  actorUserId: number;
  sessionId: string;
  toolCallId: string | null;
  kind: 'SUMMARY' | 'FINDING' | 'SCRIPT';
  previousVersion: number | null;
  currentVersion: number | null;
  reason: string;
  before: Record<string, string | number | null> | null;
  after: Record<string, string | number | null>;
  createdAt: string;
}

export function getSecurityInvestigationEdits(id: number, beforeId?: number): Promise<ApiResponse<SecurityInvestigationEdit[]>> {
  return request.get(`/v1/security/scans/${id}/edits`, { params: { beforeId } });
}

/** Paged scan history; the server sorts newest first and validates the status filter. */
export function getSecurityScans(
  params: SecurityScanQuery = {},
): Promise<ApiResponse<SecurityScanPage>> {
  return request.get('/v1/security/scans', { params });
}

/** Explicit investigation end; only the admitted scan actor may call it. */
export function finishSecurityScan(
  id: number,
  status: SecurityScanFinishStatus,
): Promise<ApiResponse<SecurityScan>> {
  return request.post(`/v1/security/scans/${id}/finish`, { status });
}

/**
 * Explicit, idempotent start of an admitted MANUAL scan: the server submits the AI
 * investigation once under a stable key. Re-calling returns the original; it never
 * re-dispatches an already submitted or UNKNOWN investigation.
 */
export function startSecurityScan(id: number): Promise<ApiResponse<SecurityScan>> {
  return request.post(`/v1/security/scans/${id}/start`);
}

export function resumeSecurityScan(id: number, expectedRunId: string): Promise<ApiResponse<SecurityScan>> {
  return request.post(`/v1/security/scans/${id}/resume`, { expectedRunId });
}

/**
 * Requests cancellation of the investigation's AI run through the existing chat stop
 * mechanism. The scan turns CANCELLED only when the run actually ends; tasks already
 * dispatched to hosts may still be running.
 */
export function stopSecurityScan(id: number): Promise<ApiResponse<SecurityScan>> {
  return request.post(`/v1/security/scans/${id}/stop`);
}

/** All immutable report versions for one scan, oldest and newest alike. */
export function getSecurityScanReports(
  scanId: number,
): Promise<ApiResponse<SecurityReport[]>> {
  return request.get(`/v1/security/scans/${scanId}/reports`);
}

/**
 * Requests one new report version. Rendering is asynchronous; a retry after a
 * failure creates a new version and never overwrites an already downloaded PDF.
 */
export function createSecurityScanReport(
  scanId: number,
): Promise<ApiResponse<SecurityReport>> {
  return request.post(`/v1/security/scans/${scanId}/reports`);
}

export function getSecurityReport(id: number): Promise<ApiResponse<SecurityReport>> {
  return request.get(`/v1/security/reports/${id}`);
}

async function blobErrorMessage(error: unknown): Promise<string | null> {
  const data = (error as { response?: { data?: unknown } })?.response?.data;
  if (!(data instanceof Blob)) return null;
  try {
    const body = JSON.parse(await data.text()) as { message?: unknown; errorCode?: unknown };
    return visibleError(i18n.t, body.message, i18n.t('common.requestFailed'), body.errorCode);
  } catch {
    return null;
  }
}

/**
 * Downloads the exact PDF bytes of a READY report through the authenticated request
 * instance. Tokens stay in the Authorization header and never enter the URL.
 */
export async function downloadSecurityReport(id: number): Promise<Blob> {
  try {
    const blob = await request.get(`/v1/security/reports/${id}/download`, {
      responseType: 'blob',
    });
    if (!(blob instanceof Blob)) throw new Error('Security report download returned no PDF');
    return blob;
  } catch (error) {
    // A 4xx with an envelope can arrive as a Blob because responseType is blob.
    const message = await blobErrorMessage(error);
    if (message) throw new Error(message, { cause: error });
    throw error;
  }
}

export function startSecurityScriptGeneration(
  findingId: number, kind: SecurityScriptKind, idempotencyKey: string, signal?: AbortSignal,
): Promise<ApiResponse<SecurityScriptGeneration>> {
  return request.post(`/v1/security/findings/${findingId}/script-generations/${kind}`, undefined, {
    headers: { 'Idempotency-Key': idempotencyKey }, reject4xxEnvelope: true, signal,
  });
}

export function getSecurityScriptGeneration(
  findingId: number, kind: SecurityScriptKind, idempotencyKey: string, signal?: AbortSignal,
): Promise<ApiResponse<SecurityScriptGeneration>> {
  return request.get(`/v1/security/findings/${findingId}/script-generations/${kind}`, {
    headers: { 'Idempotency-Key': idempotencyKey }, reject4xxEnvelope: true, signal,
  });
}

export function getSecurityScriptVersions(
  id: number,
): Promise<ApiResponse<SecurityScriptVersion[]>> {
  return request.get(`/v1/security/findings/${id}/script-versions`, { reject4xxEnvelope: true });
}

/** Creates one immutable version; the server computes sha256 from the exact content. */
export function createSecurityScriptVersion(
  id: number,
  data: SecurityScriptCreateRequest,
): Promise<ApiResponse<SecurityScriptVersion>> {
  return request.post(`/v1/security/findings/${id}/script-versions`, data);
}

/** Preparation only: fetches editable material and never creates or executes a version. */
export function fetchSecurityScriptContent(
  id: number,
  url: string,
): Promise<ApiResponse<SecurityScriptFetchResult>> {
  return request.post(`/v1/security/findings/${id}/script-versions/fetch`, { url });
}

export function previewSecurityScriptVersion(
  id: number,
  versionId: number,
): Promise<ApiResponse<SecurityScriptPreview>> {
  return request.get(`/v1/security/findings/${id}/script-versions/${versionId}/preview`);
}

/**
 * Executes exactly the previewed, stored version. The caller must use one key per intent and
 * keep it for network retries; a changed hash is rejected by the server.
 */
export function executeSecurityScriptVersion(
  id: number,
  versionId: number,
  data: SecurityScriptExecuteRequest,
  idempotencyKey: string,
): Promise<ApiResponse<SecurityScriptExecution>> {
  return request.post(`/v1/security/findings/${id}/script-versions/${versionId}/execute`, data, {
    headers: { 'Idempotency-Key': idempotencyKey },
  });
}

export function getSecurityScriptAttempts(
  id: number,
  page = 0,
  size = 20,
): Promise<ApiResponse<SecurityScriptAttemptPage>> {
  return request.get(`/v1/security/findings/${id}/attempts`, { params: { page, size } });
}

export function getSecurityScriptAttempt(
  id: number,
  attemptId: number,
): Promise<ApiResponse<SecurityScriptAttempt>> {
  return request.get(`/v1/security/findings/${id}/attempts/${attemptId}`);
}

/** Best-effort message from a rejected axios call; never includes response bodies. */
export function securityRequestError(error: unknown, fallback: string): string {
  const candidate = error as {
    response?: { data?: { message?: unknown; errorCode?: unknown } };
    message?: unknown;
  };
  const data = candidate?.response?.data;
  const code = typeof data?.errorCode === 'string' ? data.errorCode : '';
  if (code && i18n.exists(`errors.${code}`)) return i18n.t(`errors.${code}`);
  const message = data?.message;
  if (typeof message === 'string' && message.trim()) {
    const language = i18n.resolvedLanguage || i18n.language || 'en-US';
    if (!language.startsWith('zh') && /[\u4e00-\u9fff]/.test(message)) return fallback;
    return message;
  }
  const generic = candidate?.message;
  return typeof generic === 'string' && generic.trim() ? generic : fallback;
}

export interface SecurityVulnerability {
  cve: string;
  title: string | null;
  severity: SecuritySeverity | null;
  findingCount: number;
  hostCount: number;
  findingIds: number[];
  referenceUrl: string | null;
  lastSeenAt: string | null;
}

export function getSecurityVulnerabilities(params: {
  keyword?: string;
  severity?: SecuritySeverity;
  limit?: number;
} = {}): Promise<ApiResponse<SecurityVulnerability[]>> {
  return request.get('/v1/security/vulnerabilities', { params });
}
