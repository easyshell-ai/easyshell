import request from '../../api/request';
import type { AxiosRequestConfig } from 'axios';
import type { ApiResponse, PageResponse } from '../../types';
import type {
  ApprovalStatus,
  ValidationIssue,
  WorkflowDefinition,
  WorkflowDetail,
  WorkflowRun,
  WorkflowRunControlSummary,
  WorkflowRunDetail,
  WorkflowSummary,
  WorkflowTestRun,
  WorkflowValidationResult,
  WorkflowVersionDetail,
  WorkflowVersionSummary,
  WorkflowApproval,
} from './types';

/**
 * Workflow REST client for the 17 M1 endpoints (design §6.1).
 *
 * Endpoints are rooted at /api/v1/workflow. Since v3, trigger runs only through
 * POST /{id}/runs; the standalone POST /runs endpoint was removed.
 * Callers interpret the code/message envelope (§6.2): 400 for form errors, 403 and
 * 404 for error pages, 409 for draft conflict choices, 422 for validation issues,
 * 449 for approval confirmation, 429 for queuing, and 500 for server errors.
 *
 * WorkflowApiContractTest verifies the server contract. Details contain
 * {workflow, versions, draft}. Draft and version details add definition to a flat
 * version summary. The optimistic lock token is baseVersion. Validation returns
 * {valid, issues, estimatedRisk, riskMatches}. The trigger body contains input,
 * idempotencyKey, and versionId. Run and node run data use parsed JSON values.
 */

export interface WorkflowPageQuery {
  page?: number;
  size?: number;
  keyword?: string;
  status?: string;
  category?: string;
}

export interface WorkflowPageResult {
  content: WorkflowSummary[];
  totalElements: number;
  totalPages: number;
  size: number;
  number: number;
}

export interface WorkflowCreateRequest {
  name: string;
  description?: string;
  category?: string;
  visibility?: 'private' | 'public';
}

export interface WorkflowUpdateRequest {
  name?: string;
  description?: string;
  category?: string;
  visibility?: 'private' | 'public';
}

export interface SaveDraftRequest {
  definition: WorkflowDefinition;
  draftId?: number;
  baseVersion?: number;
  definitionSha256?: string;
  expectedAbsent?: true;
  changelog?: string;
  /** Conflict handling: reject by default, overwrite the draft, or save a copy. */
  onConflict?: 'reject' | 'overwrite' | 'copy';
}

export interface DraftToken {
  draftId: number;
  baseVersion: number;
  definitionSha256: string;
}

export interface PublishRequest {
  draftId: number;
  baseVersion: number;
  definitionSha256: string;
  changelog?: string;
}

/** Send input and idempotencyKey in the request body. The server does not read the key from a header. */
export interface TriggerRunRequest {
  input: Record<string, unknown>;
  idempotencyKey: string;
  versionId: number;
}

export interface ApprovalDecisionRequest {
  decision: 'approved' | 'rejected';
  comment?: string;
}

/* Workflow CRUD */

export function getWorkflowPage(params: WorkflowPageQuery = {}, signal?: AbortSignal): Promise<ApiResponse<PageResponse<WorkflowSummary>>> {
  return request.get('/v1/workflow/page', { params, signal });
}

export function createWorkflow(data: WorkflowCreateRequest): Promise<ApiResponse<WorkflowSummary>> {
  return request.post('/v1/workflow', data);
}

export function getWorkflowDetail(id: number, signal?: AbortSignal): Promise<ApiResponse<WorkflowDetail>> {
  return request.get(`/v1/workflow/${id}`, { signal });
}

export function updateWorkflow(id: number, data: WorkflowUpdateRequest): Promise<ApiResponse<WorkflowSummary>> {
  return request.put(`/v1/workflow/${id}`, data);
}

/** Soft-delete by switching the status to archived (G-18). */
export function archiveWorkflow(id: number): Promise<ApiResponse<null>> {
  return request.delete(`/v1/workflow/${id}`);
}

/* Versions and drafts */

export function getWorkflowVersions(id: number): Promise<ApiResponse<WorkflowVersionSummary[]>> {
  return request.get(`/v1/workflow/${id}/versions`);
}

export function getWorkflowVersion(id: number, versionId: number, signal?: AbortSignal): Promise<ApiResponse<WorkflowVersionDetail>> {
  return request.get(`/v1/workflow/${id}/versions/${versionId}`, { signal });
}

export function saveWorkflowDraft(id: number, data: SaveDraftRequest): Promise<ApiResponse<WorkflowVersionDetail>> {
  return request.put(`/v1/workflow/${id}/versions/draft`, data);
}

/* Validation, publication, and triggers */

/**
 * Read issues from the runtime payload. A successful validate response and a
 * 422 publish response both carry issues, even though the declared response types
 * are WorkflowValidationResult and WorkflowVersionSummary, respectively.
 */
export function issuesOf(data: unknown): ValidationIssue[] {
  const issues = (data as { issues?: unknown } | null | undefined)?.issues;
  return Array.isArray(issues) ? (issues as ValidationIssue[]) : [];
}

/**
 * Include the exact definition to validate in the request body.
 *
 * <p>POST /{id}/validate rejects a missing body with 400 WORKFLOW_PARAM_INVALID.
 * Previously, when required=false was missing, Jackson raised an error that surfaced
 * as 500. A caller treated any non-200 response as having no issues and incorrectly
 * presented a failing definition as ready to publish.</p>
 *
 * <p>The editor submits its current draft, including unsaved edits. The list page
 * has no local editor state, so it first fetches the server's draft definition.</p>
 */
export function validateWorkflow(
  id: number,
  definition: WorkflowDefinition,
  config?: AxiosRequestConfig
): Promise<ApiResponse<WorkflowValidationResult>> {
  return request.post(`/v1/workflow/${id}/validate`, { definition }, config);
}

export function publishWorkflow(id: number, data: PublishRequest): Promise<ApiResponse<WorkflowVersionSummary>> {
  return request.post(`/v1/workflow/${id}/publish`, data);
}

/**
 * Trigger a run with an idempotency key in the request body. The server's
 * uk_wfr_idem constraint scopes keys to started_by. Repeating a key with the same
 * inputs returns the first run; different inputs return 400 IDEMPOTENCY_CONFLICT.
 */
export function triggerWorkflowRun(id: number, data: TriggerRunRequest): Promise<ApiResponse<WorkflowRunControlSummary>> {
  return request.post(`/v1/workflow/${id}/runs`, data);
}

/* Workflow runs */

export function getWorkflowRuns(
  params: { page?: number; size?: number; workflowId?: number; status?: string } = {},
  signal?: AbortSignal,
): Promise<ApiResponse<PageResponse<WorkflowRunControlSummary>>> {
  return request.get('/v1/workflow/runs', { params, signal });
}

export function getWorkflowRun(runId: string, signal?: AbortSignal): Promise<ApiResponse<WorkflowRunDetail>> {
  return request.get(`/v1/workflow/runs/${runId}`, { signal });
}

/** Cancellation propagates at the next checkpoint. Make that delay clear to the user (B10). */
export function cancelWorkflowRun(runId: string): Promise<ApiResponse<WorkflowRunControlSummary>> {
  return request.post(`/v1/workflow/runs/${runId}/cancel`);
}

export function testRunNode(runId: string, nodeKey: string): Promise<ApiResponse<WorkflowTestRun>> {
  return request.post(`/v1/workflow/runs/${runId}/nodes/${nodeKey}/test-run`);
}

export function testWorkflowCode(id: number, data: {
  language: 'javascript' | 'python';
  code: string;
  timeoutSec: number;
  input: Record<string, unknown>;
}): Promise<ApiResponse<unknown>> {
  return request.post(`/v1/workflow/${id}/nodes/code/test`, data);
}

/* Approvals */

export function getPendingWorkflowApprovals(): Promise<ApiResponse<WorkflowApproval[]>> {
  return request.get('/v1/workflow/approvals/pending');
}

export function getWorkflowApprovals(status: ApprovalStatus | 'all' = 'all', signal?: AbortSignal): Promise<ApiResponse<WorkflowApproval[]>> {
  return request.get('/v1/workflow/approvals', { params: { status }, signal });
}

export function decideWorkflowApproval(approvalId: number, data: ApprovalDecisionRequest): Promise<ApiResponse<WorkflowApproval>> {
  return request.post(`/v1/workflow/approvals/${approvalId}/decision`, data);
}

export type {
  ApprovalStatus,
  ValidationIssue,
  WorkflowApproval,
  WorkflowDefinition,
  WorkflowDetail,
  WorkflowRun,
  WorkflowRunDetail,
  WorkflowSummary,
  WorkflowVersionDetail,
  WorkflowVersionSummary,
};
