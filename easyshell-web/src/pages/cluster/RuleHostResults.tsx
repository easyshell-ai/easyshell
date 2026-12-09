import { useCallback, useState } from 'react';
import { Alert, Button, Empty, Pagination, Space, Tag } from 'antd';
import { Link } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import type { ApiResponse } from '../../types';
import type { RuleHostResult, RulePage } from '../../types/clusterRules';
import { formatRuleTime, ruleErrorText } from './rulePresentation';
import { useRuleQuery } from './useRuleQuery';

const pageSize = 20;

export function RuleReason({ code }: { code?: string | null }) {
  const { t, i18n } = useTranslation();
  if (!code) return null;
  const keys = [`ruleCluster.error.${code}`, `ruleCluster.reason.${code}`, `classification.reason.${code}`,
    `clusterCustomRule.result.${code}`, `ruleConditions.${code}`];
  const key = keys.find(candidate => i18n.exists(candidate));
  return <span>{key ? t(key) : t('common.unknown')}</span>;
}

export function RuleEvidenceSource({ source }: { source: string }) {
  const { t, i18n } = useTranslation();
  const key = `classification.source.${source}`;
  if (i18n.exists(key)) return <>{t(key)}</>;
  if (source === 'CAPACITY') return <>{t('ruleConditions.capacitySource')}</>;
  const label = source === 'TAG' ? t('ruleCluster.condition.TAG') : source === 'SYSTEMD' ? 'systemd' : source === 'DOCKER' ? 'Docker' : t('common.unknown');
  return <>{t('ruleCluster.evidenceSource', { source: label })}</>;
}

export default function RuleHostResults({ load, actual = false }: {
  load: (page: number, size: number, signal: AbortSignal) => Promise<ApiResponse<RulePage<RuleHostResult>>>;
  actual?: boolean;
}) {
  const { t, i18n } = useTranslation();
  const [page, setPage] = useState(1);
  const readPage = useCallback((signal: AbortSignal) => load(page, pageSize, signal), [load, page]);
  const { result, retry } = useRuleQuery(readPage);
  const data = result?.data;

  return <div className="cluster-rule-host-results">
    {!result && <div role="status" className="cluster-workspace-muted">{t('common.loading')}</div>}
    {result && !data && <Alert type="error" showIcon title={ruleErrorText(t, result.error)}
      action={<Button size="small" onClick={retry}>{t('common.retry')}</Button>} />}
    {data?.items.length === 0 && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('classification.noHosts')} />}
    {!!data?.items.length && <ul className="cluster-result-list">
      {data.items.map(row => <li key={row.agentId} className="cluster-result-card">
        <div className="cluster-result-card-head">
          <Link className="cluster-result-host-link" to={`/host/${encodeURIComponent(row.agentId)}`}>
            {row.hostname || row.agentId}
          </Link>
          <Space size={4} wrap>
            {actual && <Tag color={row.impact === 'ADD' ? 'success' : row.impact === 'REMOVE' ? 'error' : undefined} style={{ marginInlineEnd: 0 }}>
              {t(`ruleCluster.actual.${row.impact}`)}
            </Tag>}
            <Tag color={row.decision === 'UNKNOWN' ? 'warning' : row.decision === 'MATCH' ? 'success' : undefined} style={{ marginInlineEnd: 0 }}>
              {t(`classification.decision.${row.decision}`)}
            </Tag>
            {row.fixed && <Tag color="blue" style={{ marginInlineEnd: 0 }}>{t('ruleCluster.pinned')}</Tag>}
            {row.impact === 'UNKNOWN' && <Tag color="warning" style={{ marginInlineEnd: 0 }}>
              {t(row.member ? 'ruleCluster.unknownRetained' : 'ruleCluster.unknownOutside')}
            </Tag>}
          </Space>
        </div>
        {row.reason && <div className="cluster-result-reason"><RuleReason code={row.reason} /></div>}
        {(row.source || row.observedAt) && <div className="cluster-result-meta">
          {row.source && <RuleEvidenceSource source={row.source} />}
          {row.source && row.observedAt ? ' · ' : ''}
          {row.observedAt && `${t('hostFacts.observed')}: ${formatRuleTime(row.observedAt, i18n.language)}`}
        </div>}
      </li>)}
    </ul>}
    {(data?.total ?? 0) > pageSize && <Pagination size="small" responsive showSizeChanger={false}
      current={page} pageSize={pageSize} total={data?.total} onChange={setPage} />}
    {page > 1 && (!data || data.total <= pageSize) && <Button size="small" onClick={() => setPage(1)}>{t('ruleCluster.firstPage')}</Button>}
  </div>;
}
