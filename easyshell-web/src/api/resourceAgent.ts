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

export function getResourceChatSessionDetail(sessionId: string): Promise<ApiResponse<ResourceChatSessionDetailVO>> {
  return request.get(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}`);
}
