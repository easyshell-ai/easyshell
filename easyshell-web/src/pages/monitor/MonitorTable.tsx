import { useEffect, useRef, useState } from 'react';
import { Button, Card, Dropdown, Empty, Modal, Table, Tag, message } from 'antd';
import { DeleteOutlined, EditOutlined, MoreOutlined, PlusOutlined, RightOutlined, ThunderboltOutlined, WarningOutlined } from '@ant-design/icons';
import type { ColumnsType } from 'antd/es/table';
import { useTranslation } from 'react-i18next';
import { Link, useSearchParams } from 'react-router-dom';
import dayjs from 'dayjs';
import {
  setMonitorEnabled, withdrawShellConsent, type MonitorPageData, type MonitorQuery, type MonitorRow, type ProbeSummary, type RuleView,
} from '../../api/monitor';
import { useCompactTable } from '../../hooks/useResponsive';
import { monitorError } from './monitorError';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { detailPath, readMonitorFocus } from './monitorLocation';
import { isPassive, kindLabel, monitorStatusColors, monitorStatusKey } from './probeFields';
import { Reading, RuleCondition } from './RuleFacts';
import MonitorOpsRules from './MonitorOpsRules';
import MonitorSwitch from './MonitorSwitch';

function Status({ row, stale, saved }: { row: MonitorRow; stale: boolean; saved: () => void }) {
  const { t } = useTranslation();
  const { probe } = row;
  const status = row.status ?? (!probe.enabled ? 'PAUSED' : row.firing ? 'FIRING' : probe.lastStatus ?? 'PENDING');
  return <div className="monitor-status">
    <Tag color={monitorStatusColors[status]} icon={status === 'FIRING' && <WarningOutlined aria-hidden />}>
      {t(monitorStatusKey(status), { defaultValue: t('monitor.status.UNKNOWN') })}
    </Tag>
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
  const table = useRef<HTMLDivElement>(null);
  const compact = useCompactTable(table, 940);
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
  const target = ({ probe, targetName }: MonitorRow) =>
    <span className="monitor-target" title={maskChatSecrets(probe.target)}>{maskChatSecrets(targetName || probe.target)}</span>;
  const identity = (row: MonitorRow) => {
    const { probe } = row;
    return <div className="monitor-name-cell">
      <Link to={detailPath(params, probe.id)} className="monitor-name-link">{maskChatSecrets(probe.name)}</Link>
      <span className="monitor-meta">{compact && <>{target(row)} · </>}{t(kindLabel(probe.kind))}
        {probe.kind === 'CLUSTER' && (probe.aggregation === 'ANY' || probe.aggregation === 'AVERAGE')
          && ` · ${t(`monitorRules.${probe.aggregation}`)}`}
        {` · ${t('aiOps.planView.frequency', { seconds: probe.intervalSeconds })}`}
      </span>
      {(probe.managed || row.ruleCount > 1 || row.planCount > 1) && <span className="monitor-ownership">
        {probe.managed && <span>{t('monitorRules.managed')}</span>}
        {(row.ruleCount > 1 || row.planCount > 1) && <span>{t('monitorRules.shared')}</span>}
      </span>}
    </div>;
  };
  const actions = (row: MonitorRow) => {
    const { probe } = row;
    const shadow = row.rules.some(rule => rule.reason === 'SHADOW');
    return <div className="monitor-flex monitor-actions">
      {!probe.managed && row.canAddRule && <Button type="link" disabled={stale} icon={<PlusOutlined />}
        onClick={() => trigger(row)}>{t('monitorRules.add')}</Button>}
      <Link className="monitor-detail-link" to={detailPath(params, probe.id)}>{t('common.detail')}</Link>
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
      <div className="monitor-compact-title">{identity(row)}<Status row={row} stale={stale} saved={saved} /></div>
      <div className="monitor-compact-values">
        <div><span className="monitor-meta">{t('aiOps.latestEvidence')}</span><Reading row={row} /></div>
        <div><span className="monitor-meta">{t('monitorRules.rules')}</span>{counts(row)}</div>
      </div>
      {actions(row)}
    </div>,
  }] : [
    { key: 'probe', render: (_, row) => identity(row) },
    { key: 'target', width: '13%', render: (_, row) => target(row) },
    { key: 'status', width: 138, render: (_, row) => <Status row={row} stale={stale} saved={saved} /> },
    { key: 'value', width: '18%', render: (_, row) => <Reading row={row} /> },
    { key: 'rules', width: '18%', render: (_, row) => counts(row) },
    { title: t('common.actions'), key: 'actions', width: rows.some(row => !row.probe.managed) ? 156 : 104, render: (_, row) => actions(row) },
  ];
  return <div ref={table}>
    {contextHolder}
    <Card className="ops-table-shell monitor-table-shell" styles={{ body: { padding: 0 } }}>
      <Table<MonitorRow> rowKey={row => row.probe.id} className="ops-table" columns={columns.map(item => ({ ...item, ...column(String(item.key)) }))} dataSource={rows}
        showHeader={!compact} tableLayout="fixed" loading={loading}
        rowClassName={row => row.probe.id === focused ? 'monitor-focused' : ''}
        expandable={{
          expandedRowKeys: rows.filter(open).map(row => row.probe.id), columnWidth: compact ? 36 : 48,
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
