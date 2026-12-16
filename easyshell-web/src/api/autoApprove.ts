import request from './request';
import type { ApiResponse } from '../types';

export type AutoApproveMode = 'FRONTEND' | 'BACKEND' | 'OFF';
export type AutoApproveLevel = 'LOW' | 'MEDIUM' | 'HIGH';

export interface AutoApproveRequest {
  mode: AutoApproveMode;
  levels: AutoApproveLevel[];
}

export interface AutoApprovePolicyVO extends AutoApproveRequest {
  version: number;
  updatedAt?: string | null;
}

export interface McpAutoApproval {
  enabled: boolean;
  version: number;
}

const path = '/v1/ai/auto-approve';

export function getAutoApprovePolicy(sessionId: string): Promise<ApiResponse<AutoApprovePolicyVO>> {
  return request.get(path, { params: { sessionId } });
}

export function getMcpAutoApproval(sessionId: string): Promise<ApiResponse<McpAutoApproval>> {
  return request.get(`${path}/external-mcp`, { params: { sessionId } });
}

export function saveMcpAutoApproval(sessionId: string, policy: McpAutoApproval): Promise<ApiResponse<McpAutoApproval>> {
  return request.put(`${path}/external-mcp`, policy, { params: { sessionId } });
}

export function saveAutoApprovePolicy(
  sessionId: string,
  policy: AutoApproveRequest & { version: number },
): Promise<ApiResponse<AutoApprovePolicyVO>> {
  return request.put(path, policy, { params: { sessionId } });
}

export function confirmAutoApproval(sessionId: string, taskId: string, version: number): Promise<ApiResponse<void>> {
  return request.post(`${path}/confirm`, { sessionId, taskId, version });
}
