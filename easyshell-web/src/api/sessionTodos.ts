import request from './request';
import type { ApiResponse } from '../types';

export type SessionTodoState = 'PENDING' | 'IN_PROGRESS' | 'COMPLETED' | 'CANCELLED';

export interface SessionTodo {
  id: string;
  text: string;
  state: SessionTodoState;
  position: number;
  createdAt: string;
  updatedAt: string;
}

export function getSessionTodos(sessionId: string): Promise<ApiResponse<SessionTodo[]>> {
  return request.get(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/todos`);
}
