import request from './request';
import type { ApiResponse } from '../types';

export type GoalState = 'ACTIVE' | 'PAUSED' | 'COMPLETED' | 'BLOCKED';

export interface SessionGoal {
  id: string;
  sessionId: string;
  objective: string;
  state: GoalState;
  reason?: string | null;
  version: number;
  lastAuditedRunId?: string | null;
  autoContinue: boolean;
  createdAt: string;
  updatedAt: string;
  latestRunId?: string | null;
  latestRunStatus?: string | null;
  latestRunFinalized: boolean;
  nextAction?: string | null;
}

export interface GoalAction {
  action: 'PAUSE' | 'RESUME' | 'COMPLETE' | 'BLOCK' | 'CONTINUE' | 'CONFIG';
  reason?: string;
  autoContinue?: boolean;
  expectedVersion: number;
}

export interface ReviewEvidence { kind: string; ref: string; state: string; summary: string; }
export interface ReviewHostResult { agentId: string; status: string; exitCode?: number | null; output?: string | null; }
export interface ReviewTask {
  taskId: string;
  name?: string | null;
  state: string;
  total: number;
  success: number;
  failed: number;
  scriptPreview?: string | null;
  hosts: ReviewHostResult[];
}
export interface ChatReview {
  sessionId: string;
  manifestHash: string;
  evidence: ReviewEvidence[];
  reviewState?: string | null;
  note?: string | null;
  reviewer?: number | null;
  reviewedAt?: string | null;
  outdated: boolean;
  latestRunId?: string | null;
  latestRunStatus?: string | null;
  runContent?: string | null;
  tasks?: ReviewTask[];
}

export interface MultiRunLane {
  id: string;
  index: number;
  provider?: string | null;
  model?: string | null;
  agentKey?: string | null;
  sessionId?: string | null;
  runId?: string | null;
  state: string;
  status: string;
  error?: string | null;
  finalized: boolean;
  content?: string | null;
}

export interface MultiRunGroup {
  id: string;
  message: string;
  executionMode: string;
  state: string;
  fusionSessionId?: string | null;
  fusionRunId?: string | null;
  createdAt: string;
  lanes: MultiRunLane[];
}

export function getSessionGoal(sessionId: string): Promise<ApiResponse<SessionGoal | null>> {
  return request.get(`/v1/ai/workspace/sessions/${encodeURIComponent(sessionId)}/goal`);
}

export function createSessionGoal(sessionId: string, objective: string, autoContinue: boolean): Promise<ApiResponse<SessionGoal>> {
  return request.post(`/v1/ai/workspace/sessions/${encodeURIComponent(sessionId)}/goal`, { objective, autoContinue });
}

export function actOnSessionGoal(sessionId: string, action: GoalAction): Promise<ApiResponse<SessionGoal>> {
  return request.post(`/v1/ai/workspace/sessions/${encodeURIComponent(sessionId)}/goal/action`, action);
}

export function getChatReview(sessionId: string): Promise<ApiResponse<ChatReview>> {
  return request.get(`/v1/ai/workspace/sessions/${encodeURIComponent(sessionId)}/review`);
}

export function decideChatReview(sessionId: string, manifestHash: string, state: 'ACCEPTED' | 'NEEDS_ACTION', note: string): Promise<ApiResponse<ChatReview>> {
  return request.post(`/v1/ai/workspace/sessions/${encodeURIComponent(sessionId)}/review`, { manifestHash, state, note });
}

export function listMultiRuns(): Promise<ApiResponse<MultiRunGroup[]>> {
  return request.get('/v1/ai/workspace/multirun');
}

export function startMultiRun(message: string, workspaceClusterId: number | null, lanes: { provider?: string; model?: string; agentKey?: string }[]): Promise<ApiResponse<MultiRunGroup>> {
  return request.post('/v1/ai/workspace/multirun', { message, workspaceClusterId, lanes });
}

export function getMultiRun(id: string): Promise<ApiResponse<MultiRunGroup>> {
  return request.get(`/v1/ai/workspace/multirun/${encodeURIComponent(id)}`);
}

export function stopMultiRun(id: string): Promise<ApiResponse<MultiRunGroup>> {
  return request.post(`/v1/ai/workspace/multirun/${encodeURIComponent(id)}/stop`, {});
}

export function fuseMultiRun(id: string): Promise<ApiResponse<MultiRunGroup>> {
  return request.post(`/v1/ai/workspace/multirun/${encodeURIComponent(id)}/fusion`, {});
}
