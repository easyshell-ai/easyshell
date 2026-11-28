import request from './request';
import type { ApiResponse, ClusterVO, ClusterDetailVO, ClusterRequest, ClusterFieldValue } from '../types';

export function getClusterList(): Promise<ApiResponse<ClusterVO[]>> {
  return request.get('/v1/cluster/list');
}

/** Clusters that currently contain one host. */
export function getAgentClusters(agentId: string): Promise<ApiResponse<ClusterVO[]>> {
  return request.get(`/v1/cluster/by-agent/${encodeURIComponent(agentId)}`);
}

export function getClusterDetail(id: number): Promise<ApiResponse<ClusterDetailVO>> {
  return request.get(`/v1/cluster/${id}`);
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

export function addClusterAgents(
  clusterId: number,
  agentIds: string[],
  fieldValues?: Record<string, ClusterFieldValue>,
): Promise<ApiResponse<void>> {
  return request.post(`/v1/cluster/${clusterId}/agents`, { agentIds, fieldValues });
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
