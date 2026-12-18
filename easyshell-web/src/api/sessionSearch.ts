import request from './request';
import type { ApiResponse } from '../types';

export interface ChatSessionSearchResult {
  sessionId: string;
  title: string;
  titlePending?: boolean;
  snippet?: string | null;
  updatedAt?: string | null;
  archived: boolean;
}

export function searchChatSessions(query: string, signal?: AbortSignal): Promise<ApiResponse<ChatSessionSearchResult[]>> {
  return request.get('/v1/ai/chat/session-search', { params: { q: query }, signal });
}
