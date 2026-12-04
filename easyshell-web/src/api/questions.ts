import request from './request';
import type { ApiResponse } from '../types';

export interface ChatQuestion {
  id: string;
  sessionId: string;
  runId?: string | null;
  question: string;
  requestType?: string;
  automaticallyApproved?: boolean;
  options: string[];
  multiple: boolean;
  allowText: boolean;
  allowSkip: boolean;
  state: 'PENDING' | 'ANSWERED' | 'REJECTED' | 'SKIPPED' | 'EXPIRED' | 'CANCELLED';
  version: number;
  createdAt: string;
  expiresAt: string;
  answerValues?: string[];
  answerText?: string | null;
  resolvedBy?: number | null;
}

export interface ChatQuestionAnswer {
  question: ChatQuestion;
  resumedRunId?: string | null;
  suspended?: boolean;
}

export interface ChatQuestionDecision {
  action: 'ANSWER' | 'SKIP' | 'REJECT';
  values?: string[];
  text?: string;
  expectedVersion: number;
}

export function getChatQuestions(sessionId: string, includeDescendants = true): Promise<ApiResponse<ChatQuestion[]>> {
  return request.get('/v1/ai/chat/questions', { params: { sessionId, includeDescendants } });
}

export function getChatQuestionHistory(sessionId: string, includeDescendants = true): Promise<ApiResponse<ChatQuestion[]>> {
  return request.get('/v1/ai/chat/questions/history', { params: { sessionId, includeDescendants } });
}

export function decideChatQuestion(questionId: string, decision: ChatQuestionDecision): Promise<ApiResponse<ChatQuestionAnswer>> {
  return request.post(`/v1/ai/chat/questions/${encodeURIComponent(questionId)}/answer`, decision);
}
