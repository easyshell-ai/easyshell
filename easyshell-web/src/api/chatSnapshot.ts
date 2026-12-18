import request from './request';
import type { ApiResponse, OpsSession } from '../types';
import type { SessionApproval } from './ai';
import type { ChatQuestion } from './questions';
import type { ChatWorkView } from './work';

/** Personal work is read separately. Older servers may still include it. */
export interface ChatSnapshot {
  approvals: SessionApproval[];
  questions: ChatQuestion[];
  history: ChatQuestion[];
  workStates?: ChatWorkView[] | null;
  securityInvestigation?: boolean;
  findingGeneration?: boolean;
  opsSession?: OpsSession | null;
}

export function getChatSnapshot(sessionId: string): Promise<ApiResponse<ChatSnapshot>> {
  return request.get(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/snapshot`, {
    params: { includeWork: false },
  });
}
