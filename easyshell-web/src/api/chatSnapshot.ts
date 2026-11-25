import request from './request';
import type { ApiResponse } from '../types';
import type { SessionApproval } from './ai';
import type { ChatQuestion } from './questions';
import type { ChatWorkView } from './work';

/** One polling projection for the chat page and its sidebar. */
export interface ChatSnapshot {
  approvals: SessionApproval[];
  questions: ChatQuestion[];
  history: ChatQuestion[];
  workStates: ChatWorkView[];
  securityInvestigation?: boolean;
}

export function getChatSnapshot(sessionId: string): Promise<ApiResponse<ChatSnapshot>> {
  return request.get(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/snapshot`);
}
