import request from './request';
import type { ApiResponse, AuditLog, AuditLogStats, PageResponse } from '../types';

export function getAuditLogList(params: {
  userId?: number;
  resourceType?: string;
  action?: string;
  result?: string;
  keyword?: string;
  from?: string;
  to?: string;
  page?: number;
  size?: number;
}, signal?: AbortSignal): Promise<ApiResponse<PageResponse<AuditLog>>> {
  return request.get('/v1/audit/list', { params, signal });
}

export function getAuditStats(signal?: AbortSignal): Promise<ApiResponse<AuditLogStats>> {
  return request.get('/v1/audit/stats', { signal });
}
