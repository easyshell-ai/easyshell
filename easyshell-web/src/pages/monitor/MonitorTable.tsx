import { useEffect, useRef, useState } from 'react';
import { Button, Card, Dropdown, Empty, Modal, Table, Tag, message } from 'antd';
import { DeleteOutlined, EditOutlined, MoreOutlined, PlusOutlined, RightOutlined, ThunderboltOutlined } from '@ant-design/icons';
import type { ColumnsType } from 'antd/es/table';
import { useTranslation } from 'react-i18next';
import { Link, useSearchParams } from 'react-router-dom';
import dayjs from 'dayjs';
import {
  setMonitorEnabled, withdrawShellConsent, type MonitorPageData, type MonitorQuery, type MonitorRow, type ProbeSummary, type RuleView, type TrendBucket,
} from '../../api/monitor';
import { useMediaQuery } from '../../hooks/useResponsive';
import { monitorError } from './monitorError';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { detailPath, readMonitorFocus } from './monitorLocation';
import { isPassive, kindLabel, monitorMetrics, monitorStatusColors, monitorStatusKey } from './probeFields';
import MonitorOpsRules, { RuleCondition } from './MonitorOpsRules';
import MonitorSwitch from './MonitorSwitch';

function Sparkline({ points }: { points: TrendBucket[] }) {
  const { t } = useTranslation();
  const values = points.map(point => point.value).filter(Number.isFinite);
  if (values.length < 2) return null;
  const min = Math.min(...values);
  const span = Math.max(...values) - min;
  const line = values.map((value, i) => {
    const y = span ? 25 - (value - min) * 22 / span : 14;
    return `${i * 76 / (values.length - 1)},${y}`;
  }).join(' ');
  return <svg className="monitor-spark" width="76" height="28" viewBox="0 0 76 28" role="img" aria-label={t('monitor.trend')}>
    <polyline points={line} fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" />
  </svg>;
}

function Value({ row }: { row: MonitorRow }) {
  const { t } = useTranslation();
  const { expected, covered, probe } = row;
  const coverage = isPassive(probe.kind) && covered != null && expected != null;
  const incomplete = coverage && (covered === 0 || covered < expected);
  // A partial average has no current value. Do not present the last successful window as this one.
  const latest = incomplete && (covered === 0 || probe.aggregation !== 'ANY') ? undefined : row.points.at(-1);
  const metric = latest ? monitorMetrics(probe).find(item => item.key === latest.metricKey)
    : isPassive(probe.kind) ? monitorMetrics(probe)[0] : undefined;
  const metricLabel = metric?.labelKey ? t(metric.labelKey) : latest?.metricKey;
  const unit = metric?.unit ?? latest?.unit;
  const sampleAt = row.sampleAt ?? probe.lastRunAt;
  const sample = sampleAt ? dayjs(sampleAt).format('MM-DD HH:mm:ss') : '—';
  const recorded = latest && latest.recordedAt !== sampleAt ? dayjs(latest.recordedAt).format('MM-DD HH:mm:ss') : undefined;
  return <div className="monitor-value">
    <div className="monitor-inline-trend">
      {latest && probe.aggregation === 'ANY' && <span className="monitor-meta">{t('monitorRules.peak')}</span>}
      <strong title={metricLabel}>{latest && Number.isFinite(latest.value)
        ? `${latest.value.toLocaleString(undefined, { maximumSignificantDigits: 6 })}${unit === '%' ? '%' : unit ? ` ${unit}` : ''}` : '—'}</strong>
      <Sparkline points={row.points} />
    </div>
    <div className="monitor-meta" title={row.sampleAt && row.trusted ? t('monitorRules.trusted') : undefined}>
      {metricLabel && latest?.metricKey !== 'value' && <>{metricLabel} · </>}{recorded ?? sample}
    </div>
    {coverage && <span className="monitor-meta monitor-eligibility" data-active={incomplete ? false : undefined}>
      {t('monitorRules.reporting', { covered, expected })}
    </span>}
    {row.sampleAt && (!row.trusted || recorded) && <span className="monitor-meta">{t(row.trusted ? 'monitorRules.trusted' : 'monitorRules.unverified')}
      {recorded && ` · ${sample}`}</span>}
  </div>;
}

function Status({ row, stale, saved }: { row: MonitorRow; stale: boolean; saved: () => void }) {
  const { t } = useTranslation();
  const { probe } = row;
  const status = row.status ?? (!probe.enabled ? 'PAUSED' : row.firing ? 'FIRING' : probe.lastStatus ?? 'PENDING');
  return <div className="monitor-status">
    <Tag color={monitorStatusColors[status]}>{t(monitorStatusKey(status), { defaultValue: t('monitor.status.UNKNOWN') })}</Tag>
    {!probe.managed && <div className="monitor-flex monitor-meta">
      <MonitorSwitch enabled={probe.enabled} disabled={stale} saved={saved}
        label={`${t('monitorRules.collection')} · ${maskChatSecrets(probe.name)}`}
        change={enabled => setMonitorEnabled(probe.id, probe.version, enabled)} />
      <span>{t('monitorRules.collection')}</span>
    </div>}
    {probe.lastRunAt && probe.lastRunAt !== row.sampleAt && row.sampleAt &&
      <span className="monitor-meta">{t('monitor.lastRun')}: {dayjs(probe.lastRunAt).format('MM-DD HH:mm:ss')}</span>}
  </div>;
}

interface Props {
  column: (key: string) => import('antd').TableColumnType<MonitorRow>;
  data?: MonitorPageData;
  query: MonitorQuery;
  loading: boolean;
  stale: boolean;
  empty: string;
  change: (patch: Partial<MonitorQuery>) => void;
  saved: () => void;
  run: (probe: ProbeSummary) => void;
  deliveries: (probe: ProbeSummary) => void;
  edit: (probe: ProbeSummary) => void;
  retention: (probe: ProbeSummary) => void;
  retire: (probe: ProbeSummary) => void;
  trigger: (row: MonitorRow, rule?: RuleView) => void;
}

export default function MonitorTable({ data, query, loading, stale, empty, change, saved, run, deliveries, edit, retention, retire, trigger, column }: Props) {
  const { t } = useTranslation();
  const compact = useMediaQuery('(max-width: 991px)');
  const [params] = useSearchParams();
  const focus = readMonitorFocus(params);
  const focused = focus.probeId;
  const [overrides, setOverrides] = useState<Record<number, boolean>>({});
  const [modal, contextHolder] = Modal.useModal();
  const byDefault = !!(query.rules === 'with' || query.rules === 'inactive' || query.status === 'firing'
    || query.planId || query.triggerId || query.subscriptionId || query.q);
  const rows = data?.items ?? [];
  const open = (row: MonitorRow) => overrides[row.probe.id] ?? (row.ruleCount > 0 && (byDefault || row.probe.id === focused));
  const expand = (row: MonitorRow, expanded: boolean) => setOverrides(state => ({ ...state, [row.probe.id]: expanded }));
  const table = useRef<HTMLDivElement>(null);
  const loaded = !!data;
  useEffect(() => {
    if (loaded && focused && !focus.triggerId && !focus.subscriptionId && !focus.rule) {
      table.current?.querySelector(`[data-row-key="${focused}"]`)?.scrollIntoView?.({ block: 'nearest' });
    }
  }, [loaded, focused, focus.triggerId, focus.subscriptionId, focus.rule]);

  const withdraw = ({ probe, ruleCount, planCount }: MonitorRow) => {
    modal.confirm({
      title: `${t('monitorRules.withdraw')} · ${maskChatSecrets(probe.name)}`,
      content: <div className="monitor-consent-scope">
        <p>{t('monitorRules.withdrawScope', { revision: probe.collectionRevision })}</p>
        {t('monitorRules.counts', { rules: ruleCount, plans: planCount })}
      </div>,
      okText: t('aiOps.revoke'), cancelText: t('common.cancel'), okButtonProps: { danger: true },
      focusable: { autoFocusButton: 'cancel' },
      onOk: async () => {
        try {
          const result = await withdrawShellConsent(probe.id, probe.version);
          if (result.code === 200) message.success(t('aiOps.status.REVOKED'));
          else message.error(monitorError(t, result, 'aiOps.revokeFailed'));
        } catch {
          message.error(t('aiOps.revokeFailed'));
        } finally {
          saved();
        }
      },
    });
  };
  const counts = (row: MonitorRow) => row.ruleCount ? <div className="monitor-rule-preview">
    {row.ruleCount === 1 && row.rules[0] && <RuleCondition row={row} rule={row.rules[0]} />}
    <button className="monitor-counts" type="button"
      aria-expanded={open(row)} onClick={() => expand(row, !open(row))}>
      {t('monitorRules.counts', { rules: row.ruleCount, plans: row.planCount })}
    </button>
  </div> : <span className="monitor-meta">{t('monitorRules.without')}</span>;
  const identity = ({ probe, ruleCount, planCount, targetName }: MonitorRow) => <div className="monitor-name-cell">
    <Link to={detailPath(params, probe.id)} className="monitor-name-link">{maskChatSecrets(probe.name)}</Link>
    <span className="monitor-meta"><span className="monitor-target" title={maskChatSecrets(probe.target)}>{maskChatSecrets(targetName || probe.target)}</span>
      {' · '}{t(kindLabel(probe.kind))} · {probe.intervalSeconds} s
      {probe.kind === 'CLUSTER' && (probe.aggregation === 'ANY' || probe.aggregation === 'AVERAGE')
        && ` · ${t(`monitorRules.${probe.aggregation}`)}`}
      {probe.managed && ` · ${t('monitorRules.managed')}`}
      {(ruleCount > 1 || planCount > 1) && ` · ${t('monitorRules.shared')}`}
    </span>
  </div>;
  const actions = (row: MonitorRow) => {
    const { probe } = row;
    const shadow = row.rules.some(rule => rule.reason === 'SHADOW');
    return <div className="monitor-flex monitor-actions">
      {!probe.managed && row.canAddRule && <Button size="small" type="link" disabled={stale} icon={<PlusOutlined />}
        onClick={() => trigger(row)}>{t('monitorRules.add')}</Button>}
      <Link to={detailPath(params, probe.id)}>{t('common.detail')}</Link>
      {!probe.managed && <Dropdown trigger={['click']} classNames={{ root: 'monitor-action-menu' }} menu={{ items: [
        { key: 'retention', label: t('aiOps.retention'), onClick: () => retention(probe) },
        !isPassive(probe.kind) && (row.canRun || !probe.enabled) ? {
          key: 'run', label: t('monitor.runNow'), icon: <ThunderboltOutlined aria-hidden />,
          disabled: !probe.enabled || !row.canRun || shadow,
          onClick: () => run(probe),
        } : null,
        row.canEdit && !isPassive(probe.kind) ? {
          key: 'edit', label: t('common.edit'), icon: <EditOutlined />, onClick: () => edit(probe),
        } : null,
        { key: 'deliveries', label: t('monitorRules.deliveries'), onClick: () => deliveries(probe) },
        probe.kind === 'SHELL' && row.shellAllowed ? {
          key: 'withdraw', label: t('monitorRules.withdraw'), danger: true, onClick: () => withdraw(row),
        } : null,
        row.canRetire ? {
          key: 'retire', label: t('monitorRules.retire'), icon: <DeleteOutlined />, danger: true, onClick: () => retire(probe),
        } : null,
      ] }}>
        <Button size="small" type="text" icon={<MoreOutlined />} disabled={stale}
          aria-label={`${t('common.actions')} · ${maskChatSecrets(probe.name)}`} />
      </Dropdown>}
    </div>;
  };

  const columns: ColumnsType<MonitorRow> = compact ? [{
    key: 'summary', render: (_, row) => <div className="monitor-compact">
      {identity(row)}
      <div className="monitor-compact-values"><Value row={row} /><Status row={row} stale={stale} saved={saved} /></div>
      {counts(row)}
      {actions(row)}
    </div>,
  }] : [
    { title: t('monitor.name'), key: 'probe', width: '28%', render: (_, row) => identity(row) },
    { title: t('monitor.statusLabel'), key: 'status', width: '14%', render: (_, row) => <Status row={row} stale={stale} saved={saved} /> },
    { title: t('aiOps.latestEvidence'), key: 'value', width: '19%', render: (_, row) => <Value row={row} /> },
    { title: t('monitorRules.rules'), key: 'rules', width: '20%', render: (_, row) => counts(row) },
    { title: t('common.actions'), key: 'actions', render: (_, row) => actions(row) },
  ];
  return <div ref={table}>
    {contextHolder}
    <Card className="ops-table-shell monitor-table-shell" styles={{ body: { padding: 0 } }}>
      <Table<MonitorRow> rowKey={row => row.probe.id} className="ops-table" columns={columns.map(item => ({ ...item, ...column(String(item.key)) }))} dataSource={rows}
        showHeader={!compact} tableLayout="fixed" loading={loading} size="small"
        rowClassName={row => row.probe.id === focused ? 'monitor-focused' : ''}
        expandable={{
          expandedRowKeys: rows.filter(open).map(row => row.probe.id), columnWidth: 38,
          onExpand: (expanded, row) => expand(row, expanded), rowExpandable: row => row.ruleCount > 0,
          expandIcon: ({ expanded, expandable, record, onExpand }) => expandable &&
            <Button type="text" size="small" aria-expanded={expanded}
              aria-label={`${t('monitorRules.rules')} · ${maskChatSecrets(record.probe.name)}`}
              icon={<RightOutlined rotate={expanded ? 90 : 0} />} onClick={event => onExpand(record, event)} />,
          expandedRowRender: (row, _index, _indent, expanded) => expanded &&
            <MonitorOpsRules row={row} stale={stale} edit={rule => trigger(row, rule)} saved={saved} />,
        }}
        pagination={{ current: query.page, pageSize: query.size, total: data?.total, simple: compact,
          showSizeChanger: !compact, showTotal: total => t('inventoryTableExperience.paginationTotal', { total }),
          onChange: (page, size) => change({ page: size === query.size ? page : 1, size }) }}
        locale={{ emptyText: loading || stale ? null : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={empty} /> }} />
    </Card>
  </div>;
}
