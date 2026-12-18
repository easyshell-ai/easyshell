import type { AxiosResponseTransformer } from 'axios';
import request from './request';
import type { ApiResponse } from '../types';
import type {
  CreateResourceChatSessionRequest,
  ResolveResourceAgentRequest,
  ResourceAgentVO,
  ResourceChatSessionDetailVO,
  ResourceChatSessionVO,
} from '../types/resourceAgent';

export function resolveResourceAgent(data: ResolveResourceAgentRequest): Promise<ApiResponse<ResourceAgentVO>> {
  return request.post('/v1/ai/resource-agents/resolve', {
    resourceType: data.resourceType,
    resourceId: data.resourceId,
  });
}

export function getResourceAgent(resourceAgentId: string): Promise<ApiResponse<ResourceAgentVO>> {
  return request.get(`/v1/ai/resource-agents/${encodeURIComponent(resourceAgentId)}`);
}

export function getResourceChatSessions(resourceAgentId: string): Promise<ApiResponse<ResourceChatSessionVO[]>> {
  return request.get(`/v1/ai/resource-agents/${encodeURIComponent(resourceAgentId)}/sessions`);
}

export function createResourceChatSession(
  resourceAgentId: string,
  data: CreateResourceChatSessionRequest,
): Promise<ApiResponse<ResourceChatSessionDetailVO>> {
  return request.post(`/v1/ai/resource-agents/${encodeURIComponent(resourceAgentId)}/sessions`, {
    title: data.title,
  });
}

// The shared interceptor resolves 4xx envelopes. A contradictory success body
// must never turn a rejected session lookup into an authorization grant.
const preserveDetailStatus: AxiosResponseTransformer = (body, _headers, status) => {
  if (!status || status === 200 || !body || typeof body !== 'object' || !('code' in body || 'data' in body)) return body;
  if (status === 401 || status === 403 || body.code === 200 || body.code == null
      || ((status === 404 || status === 410) && body.code !== 401 && body.code !== 403)) {
    return { ...body, code: status, data: null };
  }
  return body;
};

export function getResourceChatSessionDetail(sessionId: string, signal?: AbortSignal): Promise<ApiResponse<ResourceChatSessionDetailVO>> {
  const transforms = request.defaults?.transformResponse ?? [];
  return request.get(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}`, {
    signal,
    transformResponse: [...(Array.isArray(transforms) ? transforms : [transforms]), preserveDetailStatus],
  });
}
