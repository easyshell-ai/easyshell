import type { ChatNotification } from '../../api/notifications';
import { opsComparator } from '../../pages/ai/opsPresentation';
import { opsNetworkMetricLabels } from '../../pages/ai/opsProbeWakeup';
import { maskChatSecrets } from '../../utils/chatDisplay';

type Translate = (key: string, options?: Record<string, unknown>) => string;

// Persisted notices predate translated rendering. Match only the known server titles;
// the body may contain a user target, a model question, or a reference to a task.
const operationsTitles = [
  [/^AI (?:Ops is awaiting approval|运维等待审批)$/, 'approval'],
  [/^AI (?:Ops needs your answer|运维需要你的回答)$/, 'question'],
  [/^AI (?:Ops investigation could not start|运维调查未能启动)$/, 'startFailed'],
  [/^AI (?:Ops investigation was interrupted|运维调查中断)$/, 'interrupted'],
  [/^AI (?:Ops repair outcome is unknown|运维修复结果未知)$/, 'repairUnknown'],
  [/^AI (?:Ops repair passed verification|运维修复已通过复测)$/, 'repairVerified'],
  [/^AI (?:Ops repair did not pass verification|运维修复未通过复测)$/, 'repairUnverified'],
  [/^AI (?:Ops repair failed|运维修复失败)$/, 'repairFailed'],
] as const;

export function localizeOperationsNotice(item: ChatNotification, t: Translate) {
  const event = operationsTitles.find(([pattern]) => pattern.test(item.title))?.[1];
  const taskRef = event?.startsWith('repair') && /^(?:Task:\s*|任务：)(.+)$/.exec(item.body ?? '');
  return {
    title: event ? t(`notifications.operations.${event}`) : item.title || t('aiOps.incidents'),
    body: taskRef ? t('notifications.operations.task', { id: maskChatSecrets(taskRef[1]) }) : item.body || null,
  };
}

const numericValue = '([-+]?\\d+(?:\\.\\d+)?(?:[eE][-+]?\\d+)?)';
const breachedBody = new RegExp(String.raw`^(.+?)\s+(GT|GTE|LT|LTE|EQ|NE)\s+${numericValue}(?:;\s*current value:\s*|[,，]\s*(?:\u5f53\u524d\s*)?)${numericValue}$`);
const recoveredBody = new RegExp(String.raw`^(.+?)(?: is back within the threshold;\s*current value:\s*|\s+\u5df2\u6062\u590d\u5230\u9608\u503c\u5185\uff0c\u5f53\u524d\s*)${numericValue}$`);

export function localizeMonitorNotice(item: ChatNotification, t: Translate) {
  const recovered = /^(?:Monitor recovered:|监控恢复[:：])\s*(.*)$/.exec(item.title);
  const breached = /^(?:Monitor alert:|监控告警[:：])\s*(.*)$/.exec(item.title);
  const name = recovered?.[1] || breached?.[1];
  const content = (item.body || '').trim();
  const metric = (key: string) => Object.hasOwn(opsNetworkMetricLabels, key)
    ? t(opsNetworkMetricLabels[key][0]) : maskChatSecrets(key);
  if (recovered) {
    const detail = recoveredBody.exec(content);
    return {
      title: name ? t('notifications.monitor.recoveredNamed', { name: maskChatSecrets(name) }) : t('notifications.monitor.recovered'),
      body: detail ? t('notifications.monitor.recoveredBody', { metric: metric(detail[1]), current: detail[2] })
        : t('notifications.monitor.recoveredGeneric'),
    };
  }
  const detail = breachedBody.exec(content);
  return {
    title: name ? t('notifications.monitor.alertNamed', { name: maskChatSecrets(name) }) : t('notifications.monitor.title'),
    body: detail ? t('notifications.monitor.body', {
      metric: metric(detail[1]), comparator: opsComparator(detail[2]), threshold: detail[3], current: detail[4],
    }) : t('notifications.monitor.bodyGeneric'),
  };
}
