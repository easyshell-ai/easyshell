import request from './request';
import type { ApiResponse } from '../types';
import { OPS_INCIDENTS_PATH, chatSessionPath, opsIncidentPath, scheduleHistoryPath } from '../router/paths';

export const CHAT_NOTIFICATIONS_CHANGED = 'easyshell-chat-notifications-changed';

export type ChatNotificationKind =
  | 'RUN_COMPLETED'
  | 'RUN_FAILED'
  | 'QUESTION_PENDING'
  | 'APPROVAL_PENDING'
  | 'AI_OPS'
  | 'INSPECTION_DECISION_UNKNOWN'
  | 'SECURITY_ALERT'
  | 'MONITOR_ALERT'
  | 'EXPERIENCE_GENERATION'
  | 'HOST_DEPLOY'
  | 'HOST_ACTION'
  | 'HOST_UNINSTALL';

export interface MonitorNoticeParams {
  name: string;
  metric: string;
  comparator: 'GT' | 'GTE' | 'LT' | 'LTE' | 'EQ' | 'NE';
  threshold: number;
  current: number;
}

export interface ChatNotification {
  id: string;
  sessionId?: string | null;
  groupSessionId?: string | null;
  runId?: string | null;
  requestId?: string | null;
  pendingTaskId?: string | null;
  kind: ChatNotificationKind;
  eventCode?: string | null;
  eventParams?: { taskId: string } | MonitorNoticeParams | null;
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
  nextCursor?: string | null;
}

export function resolveApprovalNotificationPath(item: Pick<ChatNotification, 'kind' | 'pendingTaskId' | 'sessionId'>): string | null {
  if (item.kind !== 'APPROVAL_PENDING') return null;
  if (item.sessionId?.trim()) return chatSessionPath(item.sessionId);
  const taskId = item.pendingTaskId ?? '';
  // An explicit empty scope shows the unavailable review instead of unrelated requests.
  return `/approvals?kind=task&taskId=${/^task_[a-f0-9]{16}$/.test(taskId) ? encodeURIComponent(taskId) : ''}`;
}

export function resolveOpsNotificationPath(item: Pick<ChatNotification, 'kind' | 'requestId' | 'sessionId'>): string | null {
  if (item.kind !== 'AI_OPS') return null;
  const incident = /^ai-ops(-wait)?:([1-9]\d*)$/.exec(item.requestId ?? '');
  if (incident?.[1] && item.sessionId) return chatSessionPath(item.sessionId);
  return incident ? opsIncidentPath(incident[2]) : OPS_INCIDENTS_PATH;
}

function inspectionId(value?: string | null): number | null {
  if (typeof value !== 'string' || !/^[1-9]\d*$/.test(value)) return null;
  const id = Number(value);
  return Number.isSafeInteger(id) ? id : null;
}

export function resolveInspectionNotificationPath(item: Pick<ChatNotification, 'kind' | 'requestId' | 'body'>): string | null {
  if (item.kind !== 'INSPECTION_DECISION_UNKNOWN') return null;
  const scheduleId = inspectionId(item.body);
  const reportId = inspectionId(item.requestId);
  return scheduleId && reportId ? scheduleHistoryPath(scheduleId, { reportId }) : '/ai/inspection?tab=reports';
}

/**
 * Resolves the destination path for a security in-app notification (`SECURITY_ALERT` or
 * `security-scan:<id>` / `security-finding:<id>` requestId). Returns null for regular chat notifications.
 */
export function resolveSecurityNotificationPath(
  item: Pick<ChatNotification, 'kind' | 'requestId' | 'sessionId'>,
): string | null {
  const req = item.requestId?.trim() ?? '';
  const scanMatch = /^security-scan:(\d+)$/.exec(req);
  if (scanMatch) {
    return `/security/scans/${scanMatch[1]}`;
  }
  const findingMatch = /^security-finding:(\d+)$/.exec(req);
  if (findingMatch) {
    return `/security?findingId=${findingMatch[1]}`;
  }
  const monitorMatch = /^monitor-probe:(\d+)$/.exec(req);
  if (monitorMatch) {
    return `/monitor?probeId=${monitorMatch[1]}`;
  }
  if (req.startsWith('host-action:')) {
    const action = /^host-action:([\w.:-]+):([\w-]+)$/.exec(req);
    if (action) return `/host/${encodeURIComponent(action[1])}`;
    return '/host';
  }
  if (req.startsWith('host-provision:') || req.startsWith('hp:')) {
    const attempt = /^(?:host-provision|hp):(\d+)(?::([\w-]+))?$/.exec(req);
    if (attempt) return `/host?credentialId=${attempt[1]}${attempt[2] ? `&attemptId=${encodeURIComponent(attempt[2])}` : ''}`;
    return '/host';
  }
  if (item.kind === 'SECURITY_ALERT') {
    return '/security';
  }
  return null;
}

export type NotificationView = 'unread' | 'all';

export function getChatNotifications(excludeSessionId: string | null, view: NotificationView | null,
  cursor: string | null, signal: AbortSignal): Promise<ApiResponse<ChatNotificationList>> {
  return request.get('/v1/ai/chat/notifications', {
    params: view
      ? { excludeSessionId, limit: 10, unreadOnly: view === 'unread', cursor }
      : { excludeSessionId, summaryOnly: true },
    signal,
  });
}

export function markChatNotificationsRead(ids: string[], excludeSessionId?: string | null): Promise<ApiResponse<{ changed: number; unread: number }>> {
  return request.post('/v1/ai/chat/notifications/read', { ids }, { params: { excludeSessionId } });
}

export function markAllChatNotificationsRead(excludeSessionId?: string | null): Promise<ApiResponse<{ changed: number; unread: number }>> {
  return request.post('/v1/ai/chat/notifications/read-all', {}, { params: { excludeSessionId } });
}

export function markSessionNotificationsRead(sessionId: string): Promise<ApiResponse<{ changed: number; unread: number }>> {
  return request.post(`/v1/ai/chat/notifications/read-session/${encodeURIComponent(sessionId)}`, {});
}
