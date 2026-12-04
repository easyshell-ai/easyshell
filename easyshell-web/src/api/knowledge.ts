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

/** Cluster-wide when the session has a cluster, otherwise only this session's entries. */
export async function getSessionProjectKnowledge(sessionId: string, signal?: AbortSignal): Promise<ApiResponse<KnowledgeItem[]>> {
  return request.get(`/v1/ai/knowledge/session/${encodeURIComponent(sessionId)}/entries`, { signal });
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
