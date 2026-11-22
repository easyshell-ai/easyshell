import request from './request';
import type { ApiResponse } from '../types';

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

export interface SecurityScanTarget {
  agentId: string;
  generation: number | null;
  state: SecurityScanTargetState;
  lastTaskId: string | null;
  lastSeenAt: string | null;
}

export interface SecurityScan {
  id: number;
  scanType: SecurityScanType;
  actorUserId: number | null;
  aiSessionId: string;
  status: SecurityScanStatus;
  coverage: string | null;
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
}

export interface SecurityScanCreateRequest {
  aiSessionId: string;
  objective: string;
  scope?: string;
  targetAgentIds: string[];
}

/** Bounded scan-list projection; request/definition snapshots stay detail-only. */
export interface SecurityScanSummary {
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
  page?: number;
  size?: number;
}

export interface SecurityDispositionRequest {
  disposition: SecurityDisposition;
  reason: string;
  expectedVersion: number;
  /** Local date-time (`YYYY-MM-DDTHH:mm:ss`), only valid for ACCEPTED. */
  acceptedUntil?: string;
}

export interface SecurityFindingQuery {
  severity?: SecuritySeverity;
  /** Server query name; the value is a disposition enum. */
  status?: SecurityDisposition;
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

/**
 * The Idempotency-Key is supplied by the caller and reused for retries of the same
 * intent. Tokens never travel in the URL.
 */
export function createSecurityScan(
  data: SecurityScanCreateRequest,
  idempotencyKey: string,
): Promise<ApiResponse<SecurityScan>> {
  return request.post('/v1/security/scans', data, {
    headers: { 'Idempotency-Key': idempotencyKey },
  });
}

export function getSecurityScan(id: number): Promise<ApiResponse<SecurityScan>> {
  return request.get(`/v1/security/scans/${id}`);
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
    const body = JSON.parse(await data.text()) as { message?: unknown };
    return typeof body.message === 'string' && body.message.trim() ? body.message : null;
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

export function getSecurityScriptVersions(
  id: number,
): Promise<ApiResponse<SecurityScriptVersion[]>> {
  return request.get(`/v1/security/findings/${id}/script-versions`);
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
  const candidate = error as { response?: { data?: { message?: unknown } }; message?: unknown };
  const message = candidate?.response?.data?.message;
  if (typeof message === 'string' && message.trim()) return message;
  const generic = candidate?.message;
  return typeof generic === 'string' && generic.trim() ? generic : fallback;
}
