import request from './request';
import type { ApiResponse } from '../types';

export interface SkillExecution {
  skillId: string;
  name: string;
  revision: number;
  path: string;
  language: string;
  digest: string;
  inputJson: string;
}

export interface ChatQuestion {
  id: string;
  sessionId: string;
  runId?: string | null;
  question: string;
  requestType?: string;
  skillExecution?: SkillExecution | null;
  automaticallyApproved?: boolean;
  canReplaceWithMessage?: boolean;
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

export function earlierQuestions(sessionId: string, before: Pick<ChatQuestion, 'id' | 'createdAt'>): Promise<ApiResponse<ChatQuestion[]>> {
  return request.get('/v1/ai/chat/questions/history', {
    params: { sessionId, includeDescendants: true, beforeCreatedAt: before.createdAt, beforeId: before.id },
  });
}

export function decideChatQuestion(questionId: string, decision: ChatQuestionDecision): Promise<ApiResponse<ChatQuestionAnswer>> {
  return request.post(`/v1/ai/chat/questions/${encodeURIComponent(questionId)}/answer`, decision);
}
