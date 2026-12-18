import dayjs from 'dayjs';
import type { TFunction } from 'i18next';
import type { SecurityScanProgress } from '../../api/security';
import { taskStatusEntry } from '../../utils/status';

export function scanStepText(t: TFunction, step: SecurityScanProgress['latestStep']) {
  if (!step || typeof step.summary !== 'string' || !step.summary.trim()) return null;
  switch (step.kind) {
    case 'TASK_EVIDENCE':
    case 'AI_RECORD':
    case 'HOST_TASK': {
      const label = t(`security.invest.progress.${step.kind}`, { summary: step.summary });
      if (step.kind !== 'HOST_TASK' || typeof step.status !== 'number' || !Number.isSafeInteger(step.status)) return label;
      return `${label} · ${t(taskStatusEntry({ status: step.status }).text)}`;
    }
    default: return null;
  }
}

export function scanWaitingText(t: TFunction, waiting: SecurityScanProgress['waiting']) {
  if (!waiting) return null;
  const { kind, expiresAt } = waiting;
  const reason = kind === 'QUESTION' || kind === 'RISK_CONFIRMATION' || kind === 'PLAN_CONFIRMATION' || kind === 'REPEATED_CALL'
    ? t(`security.invest.progress.${kind}`) : t('security.invest.progress.OTHER');
  const expiry = expiresAt && dayjs(expiresAt);
  return expiry && expiry.isValid()
    ? t('security.invest.progress.withExpiry', { reason, time: expiry.format('YYYY-MM-DD HH:mm:ss') })
    : reason;
}
