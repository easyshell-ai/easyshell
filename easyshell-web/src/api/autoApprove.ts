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

export function saveAutoApprovePolicy(
  mode: AutoApproveMode,
  levels: AutoApproveLevel[],
): Promise<ApiResponse<AutoApprovePolicyVO>> {
  return request.put('/v1/ai/auto-approve', { mode, levels });
}
