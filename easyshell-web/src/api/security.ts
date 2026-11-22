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
  occurrenceId: number | null;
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

/** Explicit investigation end; only the admitted scan actor may call it. */
export function finishSecurityScan(
  id: number,
  status: SecurityScanFinishStatus,
): Promise<ApiResponse<SecurityScan>> {
  return request.post(`/v1/security/scans/${id}/finish`, { status });
}

/** Best-effort message from a rejected axios call; never includes response bodies. */
export function securityRequestError(error: unknown, fallback: string): string {
  const candidate = error as { response?: { data?: { message?: unknown } }; message?: unknown };
  const message = candidate?.response?.data?.message;
  if (typeof message === 'string' && message.trim()) return message;
  const generic = candidate?.message;
  return typeof generic === 'string' && generic.trim() ? generic : fallback;
}
