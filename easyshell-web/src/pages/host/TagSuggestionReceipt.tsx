import { Button, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import type { TagApplication, TagApplicationItem } from '../../api/tagSuggestions';
import { canRetryTagItem } from './useTagSuggestionApplication';

const { Text } = Typography;
const statusColor = { PENDING: 'processing', APPLIED: 'success', ALREADY_PRESENT: 'default', FAILED: 'error' };
const readableStatusText = { color: 'var(--es-color-text)' };

export default function TagSuggestionReceipt({ receipt, busy, onRetry }: {
  receipt: TagApplication;
  busy: boolean;
  onRetry: (item: TagApplicationItem) => void;
}) {
  const { t } = useTranslation();
  return <>
    <ul className="host-tag-totals" aria-label={t('hostTagSuggestions.results')}>
      <li><Tag color="success" style={readableStatusText}>{t('hostTagSuggestions.totals.applied', { count: receipt.counts.applied })}</Tag></li>
      <li><Tag style={readableStatusText}>{t('hostTagSuggestions.totals.alreadyPresent', { count: receipt.counts.alreadyPresent })}</Tag></li>
      <li><Tag color="error" style={readableStatusText}>{t('hostTagSuggestions.totals.failed', { count: receipt.counts.failed })}</Tag></li>
      <li><Tag color="processing" style={readableStatusText}>{t('hostTagSuggestions.totals.pending', { count: receipt.counts.pending })}</Tag></li>
    </ul>
    <ul className="host-tag-hosts">
      {receipt.items.map(item => {
        const host = item.hostname || item.agentId || t('hostTagSuggestions.hiddenHost');
        return <li key={item.itemId} className="host-tag-receipt-item">
          <div>
            <strong>{host}</strong>
            <div><Text type="secondary">{item.tagName}</Text></div>
          </div>
          <Tag color={statusColor[item.status]} style={readableStatusText}>{t(`hostTagSuggestions.status.${item.status}`)}</Tag>
          {item.reason && <Text type={item.status === 'FAILED' ? 'danger' : 'secondary'}>
            {t(`hostTagSuggestions.reason.${item.reason}`, {
              defaultValue: t(item.status === 'FAILED' ? 'common.operationFailed' : 'common.unknown'),
            })}
          </Text>}
          {canRetryTagItem(item) && <Button disabled={busy} onClick={() => onRetry(item)}
            aria-label={t('hostTagSuggestions.retryHost', { host })}>{t('common.retry')}</Button>}
        </li>;
      })}
    </ul>
  </>;
}
