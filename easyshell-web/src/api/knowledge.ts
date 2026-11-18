import request from './request';
import type { ApiResponse } from '../types';

export type KnowledgeKind = 'NOTE' | 'PLAN' | 'TODO';

export interface KnowledgeItem {
  id: string;
  workspaceClusterId: number;
  kind: KnowledgeKind;
  title: string;
  body?: string | null;
  planId?: string | null;
  completed: boolean;
  dependsOn: string[];
  ready: boolean;
  originSessionId?: string | null;
  linkedSessionId?: string | null;
  version: number;
  createdAt: string;
  updatedAt: string;
  createdAtEpochMs?: number | null;
  updatedAtEpochMs?: number | null;
}

export interface KnowledgeCreate {
  workspaceClusterId: number;
  kind: KnowledgeKind;
  title: string;
  body?: string;
  planId?: string | null;
  dependsOn?: string[];
  originSessionId?: string | null;
  linkedSessionId?: string | null;
}

export interface KnowledgeUpdate {
  title?: string;
  body?: string;
  completed?: boolean;
  planId?: string | null;
  dependsOn?: string[];
  linkedSessionId?: string | null;
  expectedVersion: number;
}

export function getProjectKnowledge(workspaceClusterId: number): Promise<ApiResponse<KnowledgeItem[]>> {
  return request.get('/v1/ai/knowledge', { params: { workspaceClusterId } });
}

/** Cluster-wide when the session has a cluster, otherwise only this session's entries. */
export function getSessionProjectKnowledge(sessionId: string): Promise<ApiResponse<KnowledgeItem[]>> {
  return request.get(`/v1/ai/knowledge/session/${encodeURIComponent(sessionId)}/entries`);
}

export function createProjectKnowledge(data: KnowledgeCreate): Promise<ApiResponse<KnowledgeItem>> {
  return request.post('/v1/ai/knowledge', data);
}

export function updateProjectKnowledge(id: string, data: KnowledgeUpdate): Promise<ApiResponse<KnowledgeItem>> {
  return request.patch(`/v1/ai/knowledge/${encodeURIComponent(id)}`, data);
}

export function deleteProjectKnowledge(id: string, expectedVersion: number): Promise<ApiResponse<null>> {
  return request.delete(`/v1/ai/knowledge/${encodeURIComponent(id)}`, { params: { expectedVersion } });
}

export interface SourceContext {
  id: string;
  sessionId: string;
  kind: 'ISSUE' | 'ALERT' | 'DASHBOARD' | 'TASK_LOG' | 'URL' | 'NOTE';
  title: string;
  reference?: string | null;
  content?: string | null;
  contentDigest: string;
  version: number;
  createdAt: string;
  createdAtEpochMs?: number | null;
}

export function getSessionSources(sessionId: string): Promise<ApiResponse<SourceContext[]>> {
  return request.get(`/v1/ai/knowledge/session/${encodeURIComponent(sessionId)}/sources`);
}

export function addSessionSource(sessionId: string, data: { kind: SourceContext['kind']; title: string; reference?: string; content?: string }): Promise<ApiResponse<SourceContext>> {
  return request.post(`/v1/ai/knowledge/session/${encodeURIComponent(sessionId)}/sources`, data);
}

export function deleteSessionSource(sessionId: string, sourceId: string): Promise<ApiResponse<null>> {
  return request.delete(`/v1/ai/knowledge/session/${encodeURIComponent(sessionId)}/sources/${encodeURIComponent(sourceId)}`);
}

export function getSessionKnowledgePins(sessionId: string): Promise<ApiResponse<KnowledgeItem[]>> {
  return request.get(`/v1/ai/knowledge/session/${encodeURIComponent(sessionId)}`);
}

export function pinSessionKnowledge(sessionId: string, knowledgeId: string): Promise<ApiResponse<null>> {
  return request.post(`/v1/ai/knowledge/session/${encodeURIComponent(sessionId)}/pins`, { knowledgeId });
}

export function unpinSessionKnowledge(sessionId: string, knowledgeId: string): Promise<ApiResponse<null>> {
  return request.delete(`/v1/ai/knowledge/session/${encodeURIComponent(sessionId)}/pins/${encodeURIComponent(knowledgeId)}`);
}
