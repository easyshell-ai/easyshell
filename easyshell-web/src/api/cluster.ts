import request from './request';
import type { ApiResponse, ClusterVO, ClusterDetailVO, ClusterRequest, ClusterFieldValue } from '../types';

export function getClusterList(): Promise<ApiResponse<ClusterVO[]>> {
  return request.get('/v1/cluster/list');
}

export interface ChatClusterTarget {
  id: number;
  name: string;
  description?: string | null;
  membershipRevision: number;
  agentIds: string[];
}

export function getChatClusterTargets(signal?: AbortSignal): Promise<ApiResponse<ChatClusterTarget[]>> {
  return request.get('/v1/cluster/chat-targets', { signal });
}

/** Clusters that currently contain one host. */
export function getAgentClusters(agentId: string): Promise<ApiResponse<ClusterVO[]>> {
  return request.get(`/v1/cluster/by-agent/${encodeURIComponent(agentId)}`);
}

export function getClusterDetail(id: number, signal?: AbortSignal): Promise<ApiResponse<ClusterDetailVO>> {
  const path = `/v1/cluster/${id}`;
  return signal ? request.get(path, { signal }) : request.get(path);
}

export type ClassificationTemplate = 'UBUNTU' | 'MYSQL_SYSTEM_PACKAGE' | `custom:${string}`;
export type ClassificationDecision = 'MATCH' | 'MISS' | 'UNKNOWN';

export interface ClassificationPreviewItem {
  agentId: string;
  hostname: string | null;
  generation: number;
  member: boolean;
  decision: ClassificationDecision;
  reason: string;
  source?: string | null;
  observedAt?: string | null;
}

export interface ClassificationPreview {
  template: ClassificationTemplate;
  evaluatedAt: string;
  membershipRevision: number;
  counts: { match: number; miss: number; unknown: number; members: number };
  items: ClassificationPreviewItem[];
  page: number;
  size: number;
  total: number;
}

export function getClassificationPreview(
  id: number,
  template: ClassificationTemplate,
  page: number,
  size: number,
  signal: AbortSignal,
): Promise<ApiResponse<ClassificationPreview>> {
  return request.get(`/v1/cluster/${id}/classification-preview`, { signal, params: { template, page, size } });
}

export function createCluster(data: ClusterRequest): Promise<ApiResponse<ClusterVO>> {
  return request.post('/v1/cluster', data);
}

export function updateCluster(id: number, data: ClusterRequest): Promise<ApiResponse<ClusterVO>> {
  return request.put(`/v1/cluster/${id}`, data);
}

export function deleteCluster(id: number): Promise<ApiResponse<void>> {
  return request.delete(`/v1/cluster/${id}`);
}

export interface ClusterDeletePreview {
  clusterId: number;
  name: string;
  rule: boolean;
  visibleMemberCount: number;
  customFieldCount: number;
  confirmation: string;
}

export function getClusterDeletePreview(id: number): Promise<ApiResponse<ClusterDeletePreview>> {
  return request.get(`/v1/cluster/${id}/delete-preview`);
}

export function confirmClusterDelete(id: number, confirmation: string): Promise<ApiResponse<void>> {
  return request.post(`/v1/cluster/${id}/delete-confirmed`, { confirmation });
}

export function changeReviewedClusterMembership(id: number, data: {
  operation: 'ADD' | 'REMOVE';
  membershipRevision: number;
  generations: Record<string, number>;
  fieldValues?: Record<string, ClusterFieldValue>;
}): Promise<ApiResponse<void>> {
  return request.post(`/v1/cluster/${id}/membership-change`, data);
}

export function addClusterAgents(
  clusterId: number,
  agentIds: string[],
  fieldValues?: Record<string, ClusterFieldValue>,
  expectedGenerations?: Record<string, number>,
): Promise<ApiResponse<void>> {
  return request.post(`/v1/cluster/${clusterId}/agents`, { agentIds, fieldValues, expectedGenerations });
}

export function removeClusterAgent(clusterId: number, agentId: string): Promise<ApiResponse<void>> {
  return request.delete(`/v1/cluster/${clusterId}/agents/${agentId}`);
}

export function removeClusterAgents(clusterId: number, agentIds: string[]): Promise<ApiResponse<void>> {
  return request.post(`/v1/cluster/${clusterId}/agents/batch-remove`, { agentIds });
}

export function updateClusterAgentFields(
  clusterId: number,
  agentIds: string[],
  fieldValues: Record<string, ClusterFieldValue>,
): Promise<ApiResponse<void>> {
  return request.put(`/v1/cluster/${clusterId}/agents/field-values`, { agentIds, fieldValues });
}
