import request from './request';
import type { ApiResponse } from '../types';

export type ChatWorkState = 'IDLE' | 'IN_WORK' | 'DONE';
export type ChatWorkAction = 'VIEW' | 'DONE' | 'REOPEN';

export interface ChatWorkView {
  sessionId: string;
  state: ChatWorkState;
  startedAt?: string | null;
  doneAt?: string | null;
  viewedAt?: string | null;
  unreadCount: number;
  failedRunCount: number;
  aggregateUnreadCount: number;
  aggregateFailedRunCount: number;
  activeDescendantCount: number;
  startedAtEpochMs?: number | null;
}

export function getChatWork(): Promise<ApiResponse<ChatWorkView[]>> {
  return request.get('/v1/ai/chat/work');
}

export function actOnChatWork(sessionId: string, action: ChatWorkAction): Promise<ApiResponse<null>> {
  return request.post(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/work`, { action });
}
