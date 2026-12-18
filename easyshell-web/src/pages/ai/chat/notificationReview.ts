import { NOTIFY_CHANNELS } from '../../workflow/editor/nodeConfig';
import type { PlatformOperationRequest } from './types';

type NotificationRequest = PlatformOperationRequest & {
  action: 'SEND_NOTIFICATION';
  risk: 'EXTERNAL_DELIVERY';
  notificationMessage: string;
  expiresAt: string;
};

export function isNotificationReview(op: Partial<PlatformOperationRequest>) {
  return op.action === 'SEND_NOTIFICATION' || op.risk === 'EXTERNAL_DELIVERY' || 'notificationMessage' in op;
}

export function completeNotification(op: PlatformOperationRequest): op is NotificationRequest {
  const { operationId, target, notificationMessage, expiresAt } = op;
  if (op.action !== 'SEND_NOTIFICATION' || op.risk !== 'EXTERNAL_DELIVERY'
    || typeof operationId !== 'string' || !operationId.trim() || !NOTIFY_CHANNELS.includes(target)
    || typeof notificationMessage !== 'string' || notificationMessage.length > 4096 || !notificationMessage.trim()
    || typeof expiresAt !== 'string' || !/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z$/.test(expiresAt)) return false;
  // Date.parse also accepts rollover dates and local times. Only accept a UTC Instant.
  const deadline = Date.parse(expiresAt);
  return Number.isFinite(deadline) && new Date(deadline).toISOString().slice(0, 19) === expiresAt.slice(0, 19);
}

/** One immutable preview per operation ID, across live events and both snapshot formats. */
export function platformOperationReader() {
  const notifications = new Map<string, PlatformOperationRequest>();
  return (raw?: Record<string, unknown>): PlatformOperationRequest | undefined => {
    if (typeof raw?.operationId !== 'string' || !raw.operationId.trim()) return;
    const { operationId, action, target, notificationMessage, expiresAt, risk } = raw;
    const previous = notifications.get(operationId);
    if (!previous && !isNotificationReview(raw)) {
      if (typeof action !== 'string' || !action.trim()) return;
      return { ...raw, operationId, action, target: typeof target === 'string' ? target : '' };
    }
    const request: PlatformOperationRequest = {
      operationId, action: 'SEND_NOTIFICATION', target: typeof target === 'string' ? target : '',
      notificationMessage: typeof notificationMessage === 'string' ? notificationMessage : undefined,
      expiresAt: typeof expiresAt === 'string' ? expiresAt : undefined,
      risk: typeof risk === 'string' ? risk : undefined,
    };
    if (action !== request.action || !completeNotification(request) || (previous && (
      previous.target !== target || previous.notificationMessage !== notificationMessage || previous.expiresAt !== expiresAt
    ))) {
      const unavailable = { operationId, action: request.action, target: '' };
      notifications.set(operationId, unavailable);
      return unavailable;
    }
    notifications.set(operationId, request);
    return request;
  };
}
