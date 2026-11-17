import request from './request';
import type { ApiResponse } from '../types';

export type ChatNotificationKind =
  | 'RUN_COMPLETED'
  | 'RUN_FAILED'
  | 'QUESTION_PENDING'
  | 'APPROVAL_PENDING';

export interface ChatNotification {
  id: string;
  sessionId?: string | null;
  groupSessionId?: string | null;
  runId?: string | null;
  requestId?: string | null;
  kind: ChatNotificationKind;
  title: string;
  body?: string | null;
  state: 'UNREAD' | 'READ';
  createdAt: string;
  readAt?: string | null;
  requestState?: string | null;
  createdAtEpochMs?: number | null;
}

export interface ChatNotificationList {
  items: ChatNotification[];
  unread: number;
}

export function getChatNotifications(excludeSessionId?: string | null): Promise<ApiResponse<ChatNotificationList>> {
  return request.get('/v1/ai/chat/notifications', {
    params: { limit: 50, ...(excludeSessionId ? { excludeSessionId } : {}) },
  });
}

export function markChatNotificationsRead(ids: string[]): Promise<ApiResponse<{ changed: number; unread: number }>> {
  return request.post('/v1/ai/chat/notifications/read', { ids });
}

export function markAllChatNotificationsRead(): Promise<ApiResponse<{ changed: number; unread: number }>> {
  return request.post('/v1/ai/chat/notifications/read-all', {});
}

export function markSessionNotificationsRead(sessionId: string): Promise<ApiResponse<{ changed: number; unread: number }>> {
  return request.post(`/v1/ai/chat/notifications/read-session/${encodeURIComponent(sessionId)}`, {});
}
