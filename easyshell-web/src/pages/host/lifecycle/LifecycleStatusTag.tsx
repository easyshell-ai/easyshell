import { Tag } from 'antd';
import { useTranslation } from 'react-i18next';

const COLORS: Record<string, string> = {
  QUEUED: 'blue',
  SENT: 'processing',
  ACCEPTED: 'processing',
  COMPLETED: 'success',
  UNKNOWN: 'warning',
  FAILED: 'error',
  WAITING: 'processing',
  CONSUMED: 'cyan',
  EXPIRED: 'default',
  CANCELLED: 'default',
};

export default function LifecycleStatusTag({ status }: { status: string }) {
  const { t } = useTranslation();
  return <Tag color={COLORS[status] || 'default'}>{t(`hostLifecycle.status.${status}`)}</Tag>;
}
