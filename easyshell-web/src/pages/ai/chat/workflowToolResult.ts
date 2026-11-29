export const WORKFLOW_DRAFT_TOOLS = [
  'createWorkflowDraft', 'readWorkflow', 'validateWorkflowDefinition', 'saveWorkflowDraft',
] as const;
export type WorkflowDraftToolName = typeof WORKFLOW_DRAFT_TOOLS[number];
export const WORKFLOW_RESULT_STATUSES = ['SUCCEEDED', 'INVALID', 'CONFLICT', 'NOT_FOUND', 'FORBIDDEN', 'FAILED'] as const;
export type WorkflowResultStatus = typeof WORKFLOW_RESULT_STATUSES[number];

export interface WorkflowResourceRef {
  type: 'workflow';
  id: string;
  versionId?: string;
}

export interface WorkflowDraftResultEnvelope {
  schemaVersion: 1;
  callId: string;
  toolName: WorkflowDraftToolName;
  result: {
    status: WorkflowResultStatus;
    code: string;
    resourceRef?: WorkflowResourceRef;
    draftId?: number;
    baseVersion?: number;
    definitionSha256?: string;
    validationValid?: boolean;
  };
}

function record(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value);
}

export function isWorkflowDecimalId(value: unknown): value is string {
  return typeof value === 'string' && /^[1-9]\d*$/.test(value) && Number.isSafeInteger(Number(value));
}

export function isWorkflowDigest(value: unknown): value is string {
  return typeof value === 'string' && /^[a-f0-9]{64}$/.test(value);
}

/** Shape validation only. Call exclusively with the dedicated server-owned VO/SSE field.
 * Never pass assistant content, toolResult strings, or client-written processData here.
 */
export function parseWorkflowDraftResult(value: unknown): WorkflowDraftResultEnvelope | null {
  if (!record(value) || value.schemaVersion !== 1 || typeof value.callId !== 'string'
    || !value.callId.trim() || value.callId.length > 256
    || !WORKFLOW_DRAFT_TOOLS.includes(value.toolName as WorkflowDraftToolName) || !record(value.result)) return null;
  const result = value.result;
  if (!WORKFLOW_RESULT_STATUSES.includes(result.status as WorkflowResultStatus)
    || typeof result.code !== 'string' || !/^[A-Z][A-Z0-9_]{0,127}$/.test(result.code)
    || (result.draftId != null && (typeof result.draftId !== 'number' || !Number.isSafeInteger(result.draftId) || result.draftId <= 0))
    || (result.baseVersion != null && (typeof result.baseVersion !== 'number' || !Number.isSafeInteger(result.baseVersion) || result.baseVersion < 0))
    || (result.definitionSha256 != null && !isWorkflowDigest(result.definitionSha256))
    || (result.validationValid != null && typeof result.validationValid !== 'boolean')) return null;
  let resourceRef: WorkflowResourceRef | undefined;
  if (result.resourceRef != null) {
    const ref = result.resourceRef;
    if (!record(ref) || ref.type !== 'workflow' || !isWorkflowDecimalId(ref.id)
      || (ref.versionId != null && !isWorkflowDecimalId(ref.versionId))) return null;
    resourceRef = { type: 'workflow', id: ref.id, ...(ref.versionId != null ? { versionId: ref.versionId as string } : {}) };
  }
  return {
    schemaVersion: 1, callId: value.callId, toolName: value.toolName as WorkflowDraftToolName,
    result: { status: result.status as WorkflowResultStatus, code: result.code, resourceRef,
      ...(typeof result.draftId === 'number' ? { draftId: result.draftId } : {}),
      ...(typeof result.baseVersion === 'number' ? { baseVersion: result.baseVersion } : {}),
      ...(typeof result.definitionSha256 === 'string' ? { definitionSha256: result.definitionSha256 } : {}),
      ...(value.toolName === 'validateWorkflowDefinition' && typeof result.validationValid === 'boolean' ? { validationValid: result.validationValid } : {}),
    },
  };
}

/** Revalidates input and constructs local routes; no supplied URL/action is consumed. */
export function workflowDraftResultRoutes(value: unknown): { view?: string; edit?: string } {
  const envelope = parseWorkflowDraftResult(value);
  if (!envelope || envelope.result.status !== 'SUCCEEDED' || envelope.toolName === 'validateWorkflowDefinition') return {};
  const successCodes = {
    createWorkflowDraft: 'WORKFLOW_DRAFT_CREATED',
    readWorkflow: 'WORKFLOW_READ',
    saveWorkflowDraft: 'WORKFLOW_DRAFT_SAVED',
  };
  if (envelope.result.code !== successCodes[envelope.toolName]) return {};
  const { resourceRef: ref, draftId, baseVersion, definitionSha256 } = envelope.result;
  if (!ref) return {};
  if (envelope.toolName !== 'readWorkflow' && (!ref.versionId || draftId === undefined
    || String(draftId) !== ref.versionId || baseVersion === undefined || !isWorkflowDigest(definitionSha256))) return {};
  const edit = `/workflow/editor/${ref.id}`;
  if (!ref.versionId) return { edit };
  const query = new URLSearchParams();
  if (definitionSha256) query.set('expectDigest', definitionSha256);
  if (baseVersion !== undefined) {
    query.set('expectBaseVersion', String(baseVersion));
  }
  const suffix = query.size ? `?${query.toString()}` : '';
  return { edit, view: `/workflow/view/${ref.id}/versions/${ref.versionId}${suffix}` };
}

export function uniqueWorkflowDraftResults(value: unknown): WorkflowDraftResultEnvelope[] {
  if (!Array.isArray(value)) return [];
  const seen = new Set<string>();
  return value.flatMap(item => {
    const parsed = parseWorkflowDraftResult(item);
    if (!parsed || seen.has(parsed.callId)) return [];
    seen.add(parsed.callId);
    return [parsed];
  });
}
