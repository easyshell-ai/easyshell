import { useCallback, useRef } from 'react';
import { Alert, Button, Drawer, Empty, Pagination, Space, Tag } from 'antd';
import { FileSearchOutlined, RedoOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getClusterRuleBatches, getClusterRuleBatchHosts } from '../../api/clusterRules';
import type { RuleBatch } from '../../types/clusterRules';
import RuleHostResults, { RuleReason } from './RuleHostResults';
import { BatchStatusBadge } from './RuleIndicators';
import { formatRuleTime, ruleErrorText } from './rulePresentation';
import { useRuleQuery } from './useRuleQuery';
import { viewerZone } from '../../utils/timeZone';

const pageSize = 20;

export function BatchCounts({ batch }: { batch: RuleBatch }) {
  const { t } = useTranslation();
  const { counts } = batch;
  if (batch.status !== 'APPLIED' || !counts) return null;
  return <ul className="cluster-batch-counts">
    <li className={`cluster-batch-count-pill${counts.add > 0 ? ' cluster-batch-count-pill--add' : ''}`}>
      <span>{t('ruleCluster.actual.ADD')}</span><strong>{counts.add}</strong>
    </li>
    <li className={`cluster-batch-count-pill${counts.remove > 0 ? ' cluster-batch-count-pill--remove' : ''}`}>
      <span>{t('ruleCluster.actual.REMOVE')}</span><strong>{counts.remove}</strong>
    </li>
    <li className="cluster-batch-count-pill">
      <span>{t('ruleCluster.actual.RETAIN')}</span><strong>{counts.retain}</strong>
    </li>
    <li className={`cluster-batch-count-pill${counts.unknown > 0 ? ' cluster-batch-count-pill--unknown' : ''}`}>
      <span>{t('ruleCluster.actual.UNKNOWN')}</span><strong>{counts.unknown}</strong>
    </li>
  </ul>;
}

function BatchReceiptDrawer({ clusterId, batch, onClose }: {
  clusterId: number;
  batch: RuleBatch;
  onClose: () => void;
}) {
  const { t, i18n } = useTranslation();
  const load = useCallback((page: number, size: number, signal: AbortSignal) =>
    getClusterRuleBatchHosts(clusterId, batch.id, page, size, signal), [batch.id, clusterId]);
  const counts = batch.status === 'APPLIED' ? batch.counts : null;

  return <Drawer
    open
    title={t('ruleCluster.receiptFor', { id: batch.id })}
    width="min(580px, 100vw)"
    onClose={onClose}
    destroyOnHidden
  >
    <div className="cluster-rule-stack">
      <Space wrap size={6}>
        <BatchStatusBadge batch={batch} />
        <Tag style={{ marginInlineEnd: 0 }}>{t(`ruleCluster.trigger.${batch.trigger}`)}</Tag>
        <Tag color="blue" style={{ marginInlineEnd: 0 }}>{t('ruleCluster.version', { version: batch.ruleVersion })}</Tag>
        <span className="cluster-workspace-muted">
          {formatRuleTime(batch.finishedAt ?? batch.queuedAt, i18n.language)} · {viewerZone()}
        </span>
      </Space>

      {counts && (
        <div className="cluster-preview-kpi-grid" style={{ gridTemplateColumns: 'repeat(2, minmax(0, 1fr))' }}>
          <div className={`cluster-preview-kpi${counts.add > 0 ? ' cluster-preview-kpi--add' : ''}`}>
            <span className="cluster-preview-kpi-label">{t('ruleCluster.actual.ADD')}</span>
            <span className="cluster-preview-kpi-value">{counts.add}</span>
          </div>
          <div className={`cluster-preview-kpi${counts.remove > 0 ? ' cluster-preview-kpi--remove' : ''}`}>
            <span className="cluster-preview-kpi-label">{t('ruleCluster.actual.REMOVE')}</span>
            <span className="cluster-preview-kpi-value">{counts.remove}</span>
          </div>
          <div className="cluster-preview-kpi">
            <span className="cluster-preview-kpi-label">{t('ruleCluster.actual.RETAIN')}</span>
            <span className="cluster-preview-kpi-value">{counts.retain}</span>
          </div>
          <div className={`cluster-preview-kpi${counts.unknown > 0 ? ' cluster-preview-kpi--unknown' : ''}`}>
            <span className="cluster-preview-kpi-label">{t('ruleCluster.actual.UNKNOWN')}</span>
            <span className="cluster-preview-kpi-value">{counts.unknown}</span>
          </div>
        </div>
      )}

      {batch.reason && <Alert type={batch.status === 'FAILED' ? 'error' : 'info'} showIcon title={<RuleReason code={batch.reason} />} />}

      {batch.status === 'APPLIED' ? (
        <RuleHostResults load={load} actual />
      ) : (
        <Alert type="info" showIcon title={t('ruleCluster.noCommittedChanges')} />
      )}
    </div>
  </Drawer>;
}

export default function RuleRefreshHistory({
  clusterId, page, batchId, latest, active, successful, canRetry, busy, onOpen, onClose, onPage, onRetry,
}: {
  clusterId: number;
  page: number;
  batchId?: number;
  latest: RuleBatch | null;
  active: RuleBatch | null;
  successful: RuleBatch | null;
  canRetry: (batch: RuleBatch) => boolean;
  busy: boolean;
  onOpen: (batch: RuleBatch) => void;
  onClose: () => void;
  onPage: (page: number) => void;
  onRetry: (batch: RuleBatch) => void;
}) {
  const { t, i18n } = useTranslation();
  const trigger = useRef<HTMLElement>(null);
  const heading = useRef<HTMLSpanElement>(null);
  const fingerprint = `${latest?.id}:${latest?.status}:${latest?.finishedAt}:${active?.id}:${active?.status}`;
  const load = useCallback((signal: AbortSignal) =>
    getClusterRuleBatches(clusterId, page, pageSize, signal), [clusterId, page]);
  const { result, retry } = useRuleQuery(load, fingerprint);
  const data = result?.data;
  const rows = data?.items ?? [];
  const receipt = [...rows, latest, active, successful].find(batch => batch && batch.id === batchId);
  const closeReceipt = () => {
    onClose();
    requestAnimationFrame(() => (trigger.current?.isConnected ? trigger.current : heading.current)?.focus());
  };

  return <div className="cluster-rule-stack">
    <section className="cluster-workspace-panel cluster-workspace-inset" aria-labelledby="cluster-history-title">
      <div className="cluster-workspace-panel-head">
        <h4 id="cluster-history-title"><span tabIndex={-1} ref={heading}>{t('ruleCluster.history')}</span></h4>
      </div>
      {!result && <div role="status" className="cluster-workspace-muted">{t('common.loading')}</div>}
      {result && !data && <Alert type="error" showIcon title={ruleErrorText(t, result.error)}
        action={<Button size="small" onClick={retry}>{t('common.retry')}</Button>} />}
      {data && rows.length === 0 && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('ruleCluster.noHistory')} />}
      {!!rows.length && <ol className="cluster-rule-history">
        {rows.map(batch => {
          const isOpen = receipt?.id === batch.id;
          return <li key={batch.id} className={`cluster-rule-history-item${isOpen ? ' is-selected' : ''}`}>
            <div className="cluster-rule-history-main">
              <div className="cluster-rule-history-head">
                <span className="cluster-rule-history-title">
                  #{batch.id} · {formatRuleTime(batch.finishedAt ?? batch.queuedAt, i18n.language)} · {viewerZone()} · {t('ruleCluster.version', { version: batch.ruleVersion })}
                </span>
                <Tag style={{ marginInlineEnd: 0 }}>{t(`ruleCluster.trigger.${batch.trigger}`)}</Tag>
                <BatchStatusBadge batch={batch} />
              </div>
              {batch.retryOfBatchId && (
                <span className="cluster-workspace-muted">
                  {t('ruleCluster.retryOfBatch', { id: batch.retryOfBatchId })}
                </span>
              )}
              {batch.reason && <div className="cluster-result-reason"><RuleReason code={batch.reason} /></div>}
              <BatchCounts batch={batch} />
            </div>
            <div className="cluster-rule-history-actions">
              <Button
                size="small"
                icon={<FileSearchOutlined aria-hidden />}
                type={isOpen ? 'primary' : 'default'}
                aria-expanded={isOpen}
                onClick={event => {
                  if (isOpen) closeReceipt();
                  else { trigger.current = event.currentTarget; onOpen(batch); }
                }}
              >
                {t(batch.status === 'APPLIED' ? 'ruleCluster.actualReceipt' : 'ruleCluster.refreshReceipt')}
              </Button>
              {canRetry(batch) && !rows.some(row => row.retryOfBatchId === batch.id) && (
                <Button size="small" icon={<RedoOutlined aria-hidden />} disabled={busy} onClick={() => onRetry(batch)}>
                  {t('ruleCluster.retryRefresh')}
                </Button>
              )}
            </div>
          </li>;
        })}
      </ol>}
      {(data?.total ?? 0) > pageSize && <Pagination size="small" responsive showSizeChanger={false}
        current={page} pageSize={pageSize} total={data?.total} onChange={onPage} />}
      {page > 1 && (!data || data.total <= pageSize) && (
        <Button size="small" onClick={() => onPage(1)}>{t('ruleCluster.firstPage')}</Button>
      )}
    </section>

    {receipt && <BatchReceiptDrawer key={receipt.id} clusterId={clusterId} batch={receipt} onClose={closeReceipt} />}
  </div>;
}
