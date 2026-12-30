import dayjs from 'dayjs';
import { Tooltip } from 'antd';
import { SafetyCertificateOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { MonitorRow, RuleView, TrendBucket } from '../../api/monitor';
import { opsComparator } from '../ai/opsPresentation';
import { isPassive, monitorMetrics } from './probeFields';
import './rule-facts.css';

function Sparkline({ points }: { points: TrendBucket[] }) {
  const { t } = useTranslation();
  const values = points.map(point => point.value).filter(Number.isFinite);
  if (values.length < 3) return null;
  const min = Math.min(...values);
  const span = Math.max(...values) - min;
  if (!span) return null;
  const line = values.map((value, i) => {
    const y = 25 - (value - min) * 22 / span;
    return `${i * 76 / (values.length - 1)},${y}`;
  }).join(' ');
  return <svg className="monitor-spark" width="76" height="28" viewBox="0 0 76 28" role="img" aria-label={t('monitor.trend')}>
    <polyline points={line} fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" />
  </svg>;
}

export function Reading({ row, metricKey }: { row: MonitorRow; metricKey?: string }) {
  const { t } = useTranslation();
  const { expected, covered, probe } = row;
  const coverage = isPassive(probe.kind) && covered != null && expected != null;
  const incomplete = coverage && (covered === 0 || covered < expected);
  // A partial average has no current value. Do not present the last successful window as this one.
  const points = metricKey ? row.points.filter(point => point.metricKey === metricKey) : row.points;
  const reading = points.at(-1) ?? row.ruleReadings?.find(point => point.metricKey === metricKey);
  const latest = incomplete && (covered === 0 || probe.aggregation !== 'ANY') ? undefined : reading;
  const metric = latest ? monitorMetrics(probe).find(item => item.key === latest.metricKey)
    : isPassive(probe.kind) ? monitorMetrics(probe)[0] : undefined;
  const metricLabel = metric?.labelKey ? t(metric.labelKey) : latest?.metricKey;
  const unit = metric?.unit || latest?.unit;
  const sampleAt = row.sampleAt ?? probe.lastRunAt;
  const sample = sampleAt ? dayjs(sampleAt).format('MM-DD HH:mm:ss') : '—';
  const recorded = latest && latest.recordedAt !== sampleAt ? dayjs(latest.recordedAt).format('MM-DD HH:mm:ss') : undefined;
  return <div className="monitor-value">
    <div className="monitor-inline-trend">
      {latest && probe.aggregation === 'ANY' && <span className="monitor-meta">{t('monitorRules.peak')}</span>}
      <strong title={metricLabel}>{latest && Number.isFinite(latest.value)
        ? `${latest.value.toLocaleString(undefined, { maximumSignificantDigits: 6 })}${unit === '%' ? '%' : unit ? ` ${unit}` : ''}` : '—'}</strong>
      {latest && <Sparkline points={points} />}
    </div>
    <div className="monitor-meta">
      {metricLabel && latest?.metricKey !== 'value' && <>{metricLabel} · </>}{recorded ?? sample}
      {latest && row.sampleAt && !recorded && row.trusted && <Tooltip title={t('monitorRules.trusted')} trigger={['hover', 'focus', 'click']}>
        <button className="monitor-trust" type="button" aria-label={t('monitorRules.trusted')}><SafetyCertificateOutlined aria-hidden /></button>
      </Tooltip>}
    </div>
    {coverage && <span className="monitor-meta monitor-eligibility" data-active={incomplete ? false : undefined}>
      {t('monitorRules.reporting', { covered, expected })}
    </span>}
    {row.sampleAt && !row.trusted && !recorded && <span className="monitor-meta">{t('monitorRules.unverified')}</span>}
    {recorded && sampleAt && <span className="monitor-meta">
      {t(!row.sampleAt ? 'monitor.lastRun' : row.trusted ? 'monitorRules.trusted' : 'monitorRules.unverified')}: {sample}
    </span>}
  </div>;
}

export function RuleCondition({ row, rule }: { row: MonitorRow; rule: RuleView }) {
  const { t } = useTranslation();
  const metrics = monitorMetrics(row.probe);
  const metric = metrics.find(item => item.key === rule.metric);
  const label = metric?.labelKey ? t(metric.labelKey) : rule.metric;
  const unit = metric?.unit || rule.unit;
  const prefix = metric?.key === 'value' && metrics.length === 1 ? '' : `${label} `;
  if (!label || !rule.comparator || rule.comparator === 'INVALID' || !Number.isFinite(rule.threshold)) {
    return <span>{t('aiOps.planView.conditionUnavailable')}</span>;
  }
  return <span className="monitor-condition">
    {prefix}{opsComparator(rule.comparator)} {rule.threshold}{unit === '%' ? '%' : unit ? ` ${unit}` : ''}
    {rule.consecutive > 1 && ` × ${rule.consecutive}`}
  </span>;
}
