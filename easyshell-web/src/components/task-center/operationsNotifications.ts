import type { ChatNotification, MonitorNoticeParams } from '../../api/notifications';
import { opsComparator } from '../../pages/ai/opsPresentation';
import { opsNetworkMetricLabels } from '../../pages/ai/opsProbeWakeup';
import { maskChatSecrets } from '../../utils/chatDisplay';

type Translate = (key: string, options?: Record<string, unknown>) => string;

const operations = new Map<string, string>([
  ['OPS_APPROVAL_PENDING', 'approval'],
  ['OPS_QUESTION_PENDING', 'question'],
  ['OPS_START_FAILED', 'startFailed'],
  ['OPS_INVESTIGATION_INTERRUPTED', 'interrupted'],
]);

const repairs = new Map<string, string>([
  ['OPS_REPAIR_UNKNOWN', 'repairUnknown'],
  ['OPS_REPAIR_VERIFIED', 'repairVerified'],
  ['OPS_REPAIR_NOT_VERIFIED', 'repairUnverified'],
  ['OPS_REPAIR_FAILED', 'repairFailed'],
]);

function opaque(item: ChatNotification, fallback: string) {
  return { title: maskChatSecrets(item.title || fallback), body: item.body ? maskChatSecrets(item.body) : null };
}

export function localizeOperationsNotice(item: ChatNotification, t: Translate) {
  const code = item.kind === 'AI_OPS' ? item.eventCode ?? '' : '';
  const repair = repairs.get(code);
  if (repair) {
    const params = item.eventParams;
    const id = params && typeof params === 'object' && 'taskId' in params && Object.keys(params).length === 1
      ? params.taskId : null;
    return {
      title: t(`notifications.operations.${repair}`),
      body: typeof id === 'string' && /^[A-Za-z0-9_-]{1,64}$/.test(id)
        ? t('notifications.operations.task', { id: maskChatSecrets(id) }) : null,
    };
  }
  const event = operations.get(code);
  if (!event) return opaque(item, t('aiOps.incidents'));
  return { title: t(`notifications.operations.${event}`), body: item.body ? maskChatSecrets(item.body) : null };
}

function bounded(value: unknown, limit: number): value is string {
  return typeof value === 'string' && value.length <= limit && !!value.trim()
    && !Array.from(value).some(char => char.charCodeAt(0) < 32 || (char.charCodeAt(0) >= 127 && char.charCodeAt(0) <= 159));
}

function measurement(params: ChatNotification['eventParams']): params is MonitorNoticeParams {
  return !!params && typeof params === 'object' && 'metric' in params && Object.keys(params).length === 5
    && bounded(params.name, 200) && bounded(params.metric, 128)
    && ['GT', 'GTE', 'LT', 'LTE', 'EQ', 'NE'].includes(params.comparator)
    && Number.isFinite(params.threshold) && Number.isFinite(params.current);
}

export function localizeMonitorNotice(item: ChatNotification, t: Translate) {
  const recovered = item.eventCode === 'MONITOR_RECOVERED';
  if (item.kind !== 'MONITOR_ALERT' || (!recovered && item.eventCode !== 'MONITOR_FIRING')) {
    return opaque(item, t('nav.monitor'));
  }
  const detail = measurement(item.eventParams) ? item.eventParams : null;
  const name = detail && maskChatSecrets(detail.name);
  const metric = detail && (Object.hasOwn(opsNetworkMetricLabels, detail.metric)
    ? t(opsNetworkMetricLabels[detail.metric][0]) : maskChatSecrets(detail.metric));
  if (recovered) {
    return {
      title: name ? t('notifications.monitor.recoveredNamed', { name }) : t('notifications.monitor.recovered'),
      body: detail ? t('notifications.monitor.recoveredBody', { metric, current: detail.current })
        : t('notifications.monitor.recoveredGeneric'),
    };
  }
  return {
    title: name ? t('notifications.monitor.alertNamed', { name }) : t('notifications.monitor.title'),
    body: detail ? t('notifications.monitor.body', {
      metric, comparator: opsComparator(detail.comparator), threshold: detail.threshold, current: detail.current,
    }) : t('notifications.monitor.bodyGeneric'),
  };
}
