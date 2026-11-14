import request from './request';
import type { ApiResponse } from '../types';
import type { HostGeo } from '../types/hostGeo';

/** Looks up stored host display facts only; no caller-supplied IP query is supported. */
export function getHostGeo(agentId: string): Promise<ApiResponse<HostGeo>> {
  return request.get(`/v1/host/${encodeURIComponent(agentId)}/geo`);
}
