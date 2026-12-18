import request from './request';
import type { ApiResponse } from '../types';

export interface TurnStats {
  runId: string;
  sessionId: string;
  status: string;
  startedAt: string;
  finishedAt?: string | null;
  elapsedMs?: number | null;
  firstTokenMs?: number | null;
  modelTimeMs?: number | null;
  toolTimeMs?: number | null;
  steps: number;
  inputTokens?: number | null;
  outputTokens?: number | null;
  cachedTokens?: number | null;
  costMicrousd?: number | null;
}

export function getTurnStats(sessionId: string, signal?: AbortSignal): Promise<ApiResponse<TurnStats | null>> {
  return request.get(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/turn-stats`, { signal });
}
