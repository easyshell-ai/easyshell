import request from './request';
import type { ApiResponse, ClusterFieldValue } from '../types';
import type { AssetAppearance } from '../types/inventoryAppearance';
import type {
  ClusterRule, RuleBatch, RuleDraft, RuleHostResult, RuleImpact, RulePage, RulePreview, RulePublication,
  RuleTemplate, ShellCondition, ShellTestResult,
} from '../types/clusterRules';

const clusterRulePath = (id: number) => `/v1/cluster/${id}/rule`;
const templatesPath = '/v1/cluster/rules/templates';
const testsPath = '/v1/cluster/rules/shell-tests';

export function getRuleTemplates(signal?: AbortSignal): Promise<ApiResponse<RuleTemplate[]>> {
  return request.get(templatesPath, { signal });
}

export function saveRuleTemplate(draft: Omit<RuleTemplate, 'id'>, id?: string): Promise<ApiResponse<RuleTemplate>> {
  return id ? request.put(`${templatesPath}/${encodeURIComponent(id)}`, draft) : request.post(templatesPath, draft);
}

export function deleteRuleTemplate(id: string): Promise<ApiResponse<void>> {
  return request.delete(`${templatesPath}/${encodeURIComponent(id)}`);
}

export function startRuleShellTest(
  draft: { requestId: string; agentId: string; generation: number; shell: ShellCondition }, signal?: AbortSignal,
): Promise<ApiResponse<ShellTestResult>> {
  return request.post(testsPath, draft, { signal });
}

export function readRuleShellTest(id: string, agentId: string, signal?: AbortSignal): Promise<ApiResponse<ShellTestResult>> {
  return request.get(`${testsPath}/${encodeURIComponent(id)}`, { params: { agentId }, signal });
}

export function previewClusterRule(id: number | undefined, draft: RuleDraft, signal?: AbortSignal): Promise<ApiResponse<RulePreview>> {
  return request.post(id === undefined ? '/v1/cluster/rules/preview' : `${clusterRulePath(id)}/preview`, draft, { signal });
}

export function getClusterRulePreviewHosts(
  previewId: string, impact: RuleImpact, page: number, size: number, signal?: AbortSignal,
): Promise<ApiResponse<RulePage<RuleHostResult>>> {
  return request.get(`/v1/cluster/rules/previews/${encodeURIComponent(previewId)}/hosts`, { params: { impact, page, size }, signal });
}

export function publishClusterRule(
  id: number | undefined, previewId: string, signal?: AbortSignal, appearance?: AssetAppearance,
): Promise<ApiResponse<RulePublication>> {
  return id === undefined
    ? request.post('/v1/cluster/rules', { previewId, ...(appearance && { appearance }) }, { signal })
    : request.put(clusterRulePath(id), { previewId }, { signal });
}

export function getClusterRule(id: number, signal?: AbortSignal): Promise<ApiResponse<ClusterRule>> {
  return request.get(clusterRulePath(id), { signal });
}

export function getClusterRuleBatches(id: number, page: number, size: number, signal?: AbortSignal): Promise<ApiResponse<RulePage<RuleBatch>>> {
  return request.get(`${clusterRulePath(id)}/batches`, { params: { page, size }, signal });
}

export function getClusterRuleBatchHosts(
  id: number, batchId: number, page: number, size: number, signal?: AbortSignal,
): Promise<ApiResponse<RulePage<RuleHostResult>>> {
  return request.get(`${clusterRulePath(id)}/batches/${batchId}/hosts`, { params: { page, size }, signal });
}

export function refreshClusterRule(id: number, signal?: AbortSignal): Promise<ApiResponse<{ batchId: number }>> {
  return request.post(`${clusterRulePath(id)}/refresh`, undefined, { signal });
}

export function pauseClusterRule(id: number, signal?: AbortSignal): Promise<ApiResponse<unknown>> {
  return request.post(`${clusterRulePath(id)}/pause`, undefined, { signal });
}

export function resumeClusterRule(id: number, signal?: AbortSignal): Promise<ApiResponse<unknown>> {
  return request.post(`${clusterRulePath(id)}/resume`, undefined, { signal });
}

export function retryClusterRule(id: number, batchId: number, signal?: AbortSignal): Promise<ApiResponse<{ batchId: number }>> {
  return request.post(`${clusterRulePath(id)}/batches/${batchId}/retry`, undefined, { signal });
}

export function pinClusterRuleHost(
  id: number, agentId: string, expectedGeneration: number, customFieldValues?: Record<string, ClusterFieldValue>, signal?: AbortSignal,
): Promise<ApiResponse<unknown>> {
  return request.put(`${clusterRulePath(id)}/pins/${encodeURIComponent(agentId)}`, { expectedGeneration, customFieldValues }, { signal });
}

export function unpinClusterRuleHost(id: number, agentId: string, expectedGeneration: number, signal?: AbortSignal): Promise<ApiResponse<unknown>> {
  return request.delete(`${clusterRulePath(id)}/pins/${encodeURIComponent(agentId)}`, { params: { expectedGeneration }, signal });
}
