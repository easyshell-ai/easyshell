import request from './request';
import type { ApiResponse } from '../types';

export type AutoApproveMode = 'FRONTEND' | 'BACKEND' | 'OFF';
export type AutoApproveLevel = 'LOW' | 'MEDIUM' | 'HIGH';

export interface AutoApprovePolicyVO {
  mode: AutoApproveMode;
  levels: AutoApproveLevel[];
  updatedAt?: string | null;
}

export function getAutoApprovePolicy(): Promise<ApiResponse<AutoApprovePolicyVO>> {
  return request.get('/v1/ai/auto-approve');
}

export function getMcpAutoApproval(): Promise<ApiResponse<{ enabled: boolean }>> {
  return request.get('/v1/ai/auto-approve/external-mcp');
}

export function saveMcpAutoApproval(enabled: boolean): Promise<ApiResponse<{ enabled: boolean }>> {
  return request.put('/v1/ai/auto-approve/external-mcp', { enabled });
}

export function saveAutoApprovePolicy(
  mode: AutoApproveMode,
  levels: AutoApproveLevel[],
): Promise<ApiResponse<AutoApprovePolicyVO>> {
  return request.put('/v1/ai/auto-approve', { mode, levels });
}
