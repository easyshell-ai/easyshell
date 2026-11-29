import { describe, expect, it } from 'vitest';
import { parseWorkflowDraftResult, workflowDraftResultRoutes } from './workflowToolResult';

const digest = 'a'.repeat(64);
const envelope = () => ({
  schemaVersion: 1, callId: 'server-call-1', toolName: 'createWorkflowDraft',
  result: { status: 'SUCCEEDED', code: 'WORKFLOW_DRAFT_CREATED',
    resourceRef: { type: 'workflow', id: '12', versionId: '34' },
    draftId: 34, baseVersion: 2, definitionSha256: digest },
});

describe('dedicated workflow result shape and local routes', () => {
  it('uses only the allowlisted workflow route and server revision fields', () => {
    const value = { ...envelope(), href: 'https://evil.example' };
    expect(workflowDraftResultRoutes(value)).toEqual({ edit: '/workflow/editor/12',
      view: `/workflow/view/12/versions/34?expectDigest=${digest}&expectBaseVersion=2` });
  });

  it.each(['createWorkflowDraft', 'readWorkflow', 'validateWorkflowDefinition', 'saveWorkflowDraft'])('accepts exact tool %s', toolName => {
    expect(parseWorkflowDraftResult({ ...envelope(), toolName })).not.toBeNull();
  });

  it.each(['readWorkflowDraft', 'validateWorkflowDraft', 'mcp.createWorkflowDraft', 'createWorkflowDraftExtra'])('rejects tool %s', toolName => {
    expect(workflowDraftResultRoutes({ ...envelope(), toolName })).toEqual({});
  });

  it.each(['0', '-1', '01', '1/../../2', 'https://evil.example', '1?x=2', '9007199254740992', 12])('rejects invalid resource id %s', id => {
    const value = envelope();
    expect(parseWorkflowDraftResult({ ...value, result: { ...value.result, resourceRef: { type: 'workflow', id } } })).toBeNull();
  });

  it('rejects strings and client process wrappers instead of parsing them', () => {
    expect(parseWorkflowDraftResult(JSON.stringify(envelope()))).toBeNull();
    expect(parseWorkflowDraftResult({ toolCalls: [envelope()] })).toBeNull();
    expect(parseWorkflowDraftResult({ ...envelope(), schemaVersion: 2 })).toBeNull();
    expect(parseWorkflowDraftResult({ ...envelope(), callId: '' })).toBeNull();
  });

  it.each(['INVALID', 'CONFLICT', 'NOT_FOUND', 'FORBIDDEN', 'FAILED', 'UNKNOWN'])('does not navigate for %s', status => {
    const value = envelope();
    expect(workflowDraftResultRoutes({ ...value, result: { ...value.result, status } })).toEqual({});
  });

  it('does not navigate for validation even when a resource reference is supplied', () => {
    expect(workflowDraftResultRoutes({ ...envelope(), toolName: 'validateWorkflowDefinition' })).toEqual({});
  });

  it('does not invent a version for a workflow-level read', () => {
    const value = envelope();
    expect(workflowDraftResultRoutes({ ...value, toolName: 'readWorkflow',
      result: { ...value.result, code: 'WORKFLOW_READ', resourceRef: { type: 'workflow', id: '12' } } })).toEqual({ edit: '/workflow/editor/12' });
  });

  it('does not link unknown or mismatched success codes', () => {
    const value = envelope();
    expect(workflowDraftResultRoutes({ ...value, result: { ...value.result, code: 'UNKNOWN_SUCCESS' } })).toEqual({});
    expect(workflowDraftResultRoutes({ ...value, toolName: 'saveWorkflowDraft' })).toEqual({});
  });

  it.each(['draftId', 'baseVersion', 'definitionSha256'])('requires create/save token field %s before offering any navigation', field => {
    const value = envelope();
    const result: Record<string, unknown> = { ...value.result };
    delete result[field];
    expect(workflowDraftResultRoutes({ ...value, result })).toEqual({});
  });

  it.each([{ draftId: 35 }, { draftId: '34' }, { baseVersion: -1 }, { definitionSha256: 'A'.repeat(64) }])('rejects inconsistent tokens %s', token => {
    const value = envelope();
    expect(workflowDraftResultRoutes({ ...value, result: { ...value.result, ...token } })).toEqual({});
  });

  it('preserves strict validation booleans only for the validation tool', () => {
    const value = envelope();
    expect(parseWorkflowDraftResult({ ...value, toolName: 'validateWorkflowDefinition',
      result: { ...value.result, validationValid: false } })?.result.validationValid).toBe(false);
    expect(parseWorkflowDraftResult({ ...value, result: { ...value.result, validationValid: true } })?.result.validationValid).toBeUndefined();
    expect(parseWorkflowDraftResult({ ...value, toolName: 'validateWorkflowDefinition',
      result: { ...value.result, validationValid: 'true' } })).toBeNull();
  });

  it('rejects unknown resource types and malformed version ids', () => {
    const value = envelope();
    for (const resourceRef of [{ type: 'host', id: '12' }, { type: 'workflow', id: '12', versionId: '../34' }]) {
      expect(workflowDraftResultRoutes({ ...value, result: { ...value.result, resourceRef } })).toEqual({});
    }
  });
});
