import request from './request';
import type { AiChatMessage, ApiResponse } from '../types';

export type ChatBranchBoundary = 'BEFORE' | 'THROUGH';
export type ChatContextMessage = AiChatMessage & { sourceSessionId?: string };
export interface ChatContextView {
  sessionId: string;
  revision: number;
  appendBaseRevision?: number | null;
  hasMore: boolean;
  nextBeforeId?: number | null;
  assistantId?: number | null;
  assistantState?: 'ACTIVE' | 'REVERTED' | 'ABSENT' | null;
  branchSourceSessionId: string | null;
  branchFromMessageId: number | null;
  branchBoundary: ChatBranchBoundary | null;
  canRestore: boolean;
  activeMessages: ChatContextMessage[];
  revertedMessages: ChatContextMessage[];
  externalOperationsReverted: false;
}
export type ChatForkView = Pick<ChatContextView, 'sessionId' | 'revision' | 'branchSourceSessionId' | 'branchFromMessageId' | 'branchBoundary' | 'externalOperationsReverted'>;
const contextPath = (sessionId: string) => `/v1/ai/chat/context/${encodeURIComponent(sessionId)}`;

export function getChatContext(sessionId: string, signal?: AbortSignal, assistantId?: number): Promise<ApiResponse<ChatContextView>> {
  return request.get(contextPath(sessionId), {
    signal, reject4xxEnvelope: true, ...(assistantId != null ? { params: { assistantId } } : {}),
  });
}
export function revertChatContext(sessionId: string, messageId: number, expectedRevision: number): Promise<ApiResponse<ChatContextView>> {
  return request.post(`${contextPath(sessionId)}/revert`, { messageId, expectedRevision });
}
export function restoreChatContext(sessionId: string, expectedRevision: number): Promise<ApiResponse<ChatContextView>> {
  return request.post(`${contextPath(sessionId)}/restore`, { expectedRevision });
}
/** Finalize a revert: keep the active cutoff and make restore unavailable. */
export function commitChatContext(sessionId: string, expectedRevision: number): Promise<ApiResponse<ChatContextView>> {
  return request.post(`${contextPath(sessionId)}/commit`, { expectedRevision });
}
export function forkChatContext(sessionId: string, messageId: number, boundary: ChatBranchBoundary,
  expectedRevision: number, idempotencyKey: string): Promise<ApiResponse<ChatForkView>> {
  return request.post(`${contextPath(sessionId)}/fork`, { messageId, boundary, expectedRevision }, {
    headers: { 'Idempotency-Key': idempotencyKey },
  });
}
