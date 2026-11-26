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
}): Promise<ApiResponse<PageResponse<AuditLog>>> {
  return request.get('/v1/audit/list', { params });
}

export function getAuditStats(): Promise<ApiResponse<AuditLogStats>> {
  return request.get('/v1/audit/stats');
}
