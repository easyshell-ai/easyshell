import { useCallback, useRef, useState } from 'react';
import { Alert, Button, Empty, Spin, Tag, message } from 'antd';
import dayjs from 'dayjs';
import { useTranslation } from 'react-i18next';
import { acknowledgeDelivery, getUnknownDeliveries, type ProbeSummary, type UnknownDelivery } from '../../api/monitor';
import DetailDrawer from '../../components/common/DetailDrawer';
import { useOpsResource } from '../../hooks/useOpsResource';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { monitorError } from './monitorError';
import { notificationLabel } from './probeFields';

export default function DeliveryReview({ probe, close }: { probe: ProbeSummary; close: () => void }) {
  const { t } = useTranslation();
  const [previous, setPrevious] = useState<UnknownDelivery[]>([]);
  const [reviewed, setReviewed] = useState<Set<number>>(new Set());
  const [saving, setSaving] = useState<number>();
  const pending = useRef(false);
  const afterId = previous.at(-1)?.id ?? 0;
  const load = useCallback(() => getUnknownDeliveries(probe.id, afterId), [probe.id, afterId]);
  const page = useOpsResource(load);
  const all = [...previous, ...(page.data ?? [])];
  const rows = all.filter(item => item.probeId === probe.id && item.status === 'UNKNOWN'
    && item.destination.startsWith('NOTIFY:') && item.destination !== 'NOTIFY:inapp' && !reviewed.has(item.id));
  const more = page.data?.length === 100;
  const acknowledge = async (item: UnknownDelivery) => {
    if (pending.current) return;
    pending.current = true;
    setSaving(item.id);
    try {
      // A later grant can change the live subscription. Use only the delivery's frozen identity.
      const result = await acknowledgeDelivery(item);
      if (result.code === 200) setReviewed(ids => new Set(ids).add(item.id));
      else message.error(monitorError(t, result, 'common.operationFailed'));
    } catch {
      message.error(t('common.operationFailed'));
    } finally {
      setSaving(undefined);
      pending.current = false;
    }
  };
  return <DetailDrawer open onClose={close} title={`${t('monitorRules.deliveries')} · ${maskChatSecrets(probe.name)}`}>
    <Alert type="info" showIcon title={t('monitorRules.reviewHint')} />
    {page.error && <Alert type="error" showIcon title={t('common.requestFailed')}
      action={<Button size="small" onClick={page.reload}>{t('common.retry')}</Button>} />}
    {page.loading && <Spin />}
    {!page.loading && !page.error && !more && !rows.length &&
      <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('monitorRules.noDeliveries')} />}
    <div className="monitor-deliveries">
      {rows.map(item => {
        const key = item.destination.replace(/^NOTIFY:/, '');
        return <article key={item.id} className="monitor-delivery">
          <div>
            <div className="monitor-flex">
              <strong>{t(notificationLabel(key), { defaultValue: maskChatSecrets(key) })}</strong>
              <Tag>{t(item.edge === 'FIRING' ? 'monitor.alertFiring' : 'aiOps.status.RECOVERED')}</Tag>
              <span>{dayjs(item.createdAt).format('YYYY-MM-DD HH:mm:ss')}</span>
            </div>
            <div className="monitor-meta">#{item.id} · {t('monitorRules.rules')} #{item.triggerId} · {t('monitorRules.subscription')} #{item.subscriptionId}</div>
            <span>{t(item.error === 'PARTIAL' ? 'monitorRules.partial' : item.error === 'SEND_INTERRUPTED'
              ? 'monitorRules.interrupted' : 'aiOps.status.UNKNOWN')}</span>
          </div>
          <Button disabled={saving != null || page.stale} loading={saving === item.id}
            onClick={() => void acknowledge(item)}>{t('monitorRules.reviewed')}</Button>
        </article>;
      })}
    </div>
    {more && <Button onClick={() => setPrevious(all)}>{t('inventoryTableExperience.loadMore')}</Button>}
  </DetailDrawer>;
}
