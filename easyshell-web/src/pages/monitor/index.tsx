import { useCallback, useEffect, useMemo, useState } from 'react';
import { Alert, Button, Card, Dropdown, Empty, Input, Modal, Select, Space, Table, Tag, Typography, message } from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  DeleteOutlined, EditOutlined, LineChartOutlined, MoreOutlined, PlusOutlined,
  ReloadOutlined, ThunderboltOutlined, SearchOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { Link, useSearchParams } from 'react-router-dom';
import dayjs from 'dayjs';
import PageShell from '../../layouts/PageShell';
import PageStats from '../../components/common/PageStats';
import HelpTip from '../../components/common/HelpTip';
import DetailDrawer from '../../components/common/DetailDrawer';
import { getHostList } from '../../api/host';
import type { Agent } from '../../types';
import {
  MONITOR_PATH, MONITOR_RULES_PATH, monitorProbePath, opsPlanPath, opsPlanRulePath, opsPlansPath, readOpsPlanReturn, readOpsPlansPage,
} from '../../router/paths';
import { maskChatSecrets } from '../../utils/chatDisplay';
import './monitor.css';
import MonitorOpsRules from './MonitorOpsRules';
import MonitorProbeEditor from './MonitorProbeEditor';
import MonitorDetails from './MonitorDetails';
import { CleanupSettings, ProbeRetentionSettings } from './RetentionSettings';
import { monitorKinds, monitorMetrics, monitorStatusColors } from './probeFields';
import {
  deleteMonitorProbe, getMonitorProbes, getMonitorSeries, getMonitorSummary, runMonitorProbe,
  type MonitorKind, type MonitorPoint, type MonitorProbe, type MonitorSummary,
} from '../../api/monitor';

const kindColor: Record<MonitorKind, string> = { PING: 'blue', TCP: 'cyan', HTTP: 'green', BANDWIDTH: 'purple', SHELL: 'magenta' };
const emptySummary: MonitorSummary = { total: 0, enabled: 0, healthy: 0, failing: 0, alerting: 0 };

function Sparkline({ points }: { points: MonitorPoint[] }) {
  const values = points.map(point => point.value).filter((value): value is number => typeof value === 'number' && Number.isFinite(value));
  if (values.length < 2) return <span className="monitor-spark-empty">—</span>;
  const min = Math.min(...values);
  const max = Math.max(...values);
  const width = 104;
  const height = 30;
  const span = max - min || 1;
  const line = values.map((value, index) => {
    const x = values.length === 1 ? 0 : index * width / (values.length - 1);
    const y = height - 3 - (value - min) * (height - 6) / span;
    return `${x.toFixed(1)},${y.toFixed(1)}`;
  }).join(' ');
  return <svg className="monitor-spark" width={width} height={height} viewBox={`0 0 ${width} ${height}`} role="img" aria-label="trend">
    <polyline points={line} fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" />
  </svg>;
}

export default function MonitorPage() {
  const { t } = useTranslation();
  const [params, setParams] = useSearchParams();
  const rulesTab = params.get('tab') === 'rules';
  const linkedProbeId = params.get('probeId');
  const returnPlan = Number(params.get('returnPlan'));
  const planReturn = linkedProbeId && Number.isSafeInteger(returnPlan) && returnPlan > 0
    ? readOpsPlanReturn(returnPlan, params) : undefined;
  const returnRule = Number(params.get('rule'));
  const returnPath = planReturn && (planReturn.section === 'rules' && Number.isSafeInteger(returnRule) && returnRule > 0
    ? opsPlanRulePath(returnPlan, returnRule, planReturn.page) : opsPlanPath(returnPlan, planReturn.section, planReturn.page));
  const creatingNetworkProbe = params.get('create') === 'network';
  const [probes, setProbes] = useState<MonitorProbe[]>([]);
  const [hosts, setHosts] = useState<Agent[]>([]);
  const [summary, setSummary] = useState(emptySummary);
  const [seriesByProbe, setSeriesByProbe] = useState<Record<number, MonitorPoint[]>>({});
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(false);
  const [editor, setEditor] = useState<{ probe: MonitorProbe | null }>();
  const [cleanupOpen, setCleanupOpen] = useState(false);
  const [retentionProbe, setRetentionProbe] = useState<MonitorProbe | null>(null);
  const [query, setQuery] = useState('');
  const [kindFilter, setKindFilter] = useState<MonitorKind | 'all'>('all');
  const [statusFilter, setStatusFilter] = useState<'all' | 'healthy' | 'unhealthy' | 'firing'>('all');
  const detail = linkedProbeId ? probes.find(probe => String(probe.id) === linkedProbeId) : undefined;

  const load = useCallback(async () => {
    setLoading(true);
    setError(false);
    const [probeResponse, summaryResponse, hostResponse] = await Promise.allSettled([
      getMonitorProbes(), getMonitorSummary(), getHostList(),
    ]);
    if (probeResponse.status === 'fulfilled' && probeResponse.value.code === 200) setProbes(probeResponse.value.data ?? []);
    else setError(true);
    if (summaryResponse.status === 'fulfilled' && summaryResponse.value.code === 200) setSummary(summaryResponse.value.data ?? emptySummary);
    if (hostResponse.status === 'fulfilled' && hostResponse.value.code === 200) setHosts(hostResponse.value.data ?? []);
    setLoading(false);
  }, []);

  useEffect(() => {
    if (rulesTab) return;
    void load();
    const timer = window.setInterval(load, 15000);
    return () => window.clearInterval(timer);
  }, [load, rulesTab]);

  useEffect(() => {
    if (!probes.length) { setSeriesByProbe({}); return; }
    let cancelled = false;
    const from = dayjs().subtract(6, 'hour').toISOString();
    const to = dayjs().toISOString();
    void Promise.all(probes.slice(0, 40).map(probe => {
      const current = monitorMetrics(probe)[0];
      return getMonitorSeries(probe.id, current.key, from, to)
        .then(response => [probe.id, response.code === 200 ? (response.data ?? []) : []] as const)
        .catch(() => [probe.id, []] as const);
    })).then(entries => {
      if (!cancelled) setSeriesByProbe(Object.fromEntries(entries));
    });
    return () => { cancelled = true; };
  }, [probes]);
  const closeEditor = () => {
    setEditor(undefined);
    if (!creatingNetworkProbe) return;
    const next = new URLSearchParams(params);
    next.delete('create');
    setParams(next, { replace: true });
  };

  const run = async (probe: MonitorProbe) => {
    const response = await runMonitorProbe(probe.id);
    if (response.code === 200) {
      message.success(t('monitor.runAccepted'));
      window.setTimeout(() => void load(), 1200);
    } else message.error(response.message || t('monitor.runFailed'));
  };

  const remove = (probe: MonitorProbe) => {
    Modal.confirm({
      title: t('monitor.deleteConfirm'),
      okText: t('common.delete'),
      okButtonProps: { danger: true },
      cancelText: t('common.cancel'),
      onOk: async () => {
        const response = await deleteMonitorProbe(probe.id);
        if (response.code === 200) { message.success(t('monitor.deleted')); await load(); }
        else message.error(response.message || t('monitor.deleteFailed'));
      },
    });
  };

  const closeDetail = () => {
    const next = new URLSearchParams(params);
    ['probeId', 'returnPlan', 'section', 'rule'].forEach(key => next.delete(key));
    setParams(next, { replace: true });
  };

  const columns: ColumnsType<MonitorProbe> = [
    {
      title: t('monitor.name'), dataIndex: 'name', key: 'name', ellipsis: true,
      render: (name: string, probe) => <div className="monitor-name-cell">
        <Link to={monitorProbePath(probe.id)} className="monitor-name-link">{maskChatSecrets(name)}</Link>
        <Typography.Text type="secondary" ellipsis={{ tooltip: maskChatSecrets(probe.target) }}>
          {maskChatSecrets(probe.target)}
        </Typography.Text>
      </div>,
    },
    {
      title: t('monitor.kindLabel'), dataIndex: 'kind', width: 110,
      render: (value: MonitorKind) => <Tag color={kindColor[value]}>{t(`monitor.kind.${value}`)}</Tag>,
    },
    {
      title: t('monitor.statusLabel'), dataIndex: 'lastStatus', width: 140,
      render: (status: string | null, probe) => <Space size={4} wrap>
        {status ? <Tag color={monitorStatusColors[status] || 'default'}>{t(`monitor.status.${status}`)}</Tag> : '—'}
        {probe.alertState === 'FIRING' && <Tag color="error">{t('monitor.alertFiring')}</Tag>}
      </Space>,
    },
    {
      title: t('monitor.trend'), key: 'trend', width: 160,
      render: (_, probe) => {
        const current = monitorMetrics(probe)[0];
        const pointsForProbe = seriesByProbe[probe.id] ?? [];
        const last = pointsForProbe.filter(point => point.value != null).at(-1);
        return <div className="monitor-inline-trend">
          <Sparkline points={pointsForProbe} />
          {last?.value != null && <small>{Number(last.value).toFixed(last.value >= 100 ? 0 : 2)}{current.unit ? ` ${current.unit}` : ''}</small>}
        </div>;
      },
    },
    { title: t('monitor.interval'), dataIndex: 'intervalSeconds', width: 96, render: value => `${value}s` },
    {
      title: t('monitor.lastRun'), dataIndex: 'lastRunAt', width: 165,
      render: value => value ? dayjs(value).format('MM-DD HH:mm:ss') : '—',
    },
    {
      title: t('common.actions'), key: 'actions', width: 120,
      render: (_, probe) => <Space size={4}>
        <Link to={monitorProbePath(probe.id)}>{t('aiOps.planView.viewDetail')}</Link>
        <Dropdown trigger={['click']} menu={{ items: [
          { key: 'retention', label: t('aiOps.retention'), onClick: () => setRetentionProbe(probe) },
          ...(probe.managed ? [] : [
            { key: 'run', label: t('monitor.runNow'), icon: <ThunderboltOutlined />, onClick: () => void run(probe) },
            { key: 'edit', label: t('common.edit'), icon: <EditOutlined />, onClick: () => setEditor({ probe }) },
            { key: 'delete', label: t('common.delete'), icon: <DeleteOutlined />, danger: true, onClick: () => remove(probe) },
          ]),
        ] }}>
          <Button size="small" icon={<MoreOutlined />} aria-label={t('common.actions')} />
        </Dropdown>
      </Space>,
    },
  ];

  const filteredProbes = useMemo(() => {
    const term = query.trim().toLowerCase();
    return probes.filter(probe => {
      if (kindFilter !== 'all' && probe.kind !== kindFilter) return false;
      if (statusFilter === 'healthy' && probe.lastStatus !== 'HEALTHY') return false;
      if (statusFilter === 'unhealthy' && probe.lastStatus !== 'UNHEALTHY' && probe.lastStatus !== 'FAILED') return false;
      if (statusFilter === 'firing' && probe.alertState !== 'FIRING') return false;
      if (!term) return true;
      return `${probe.name} ${probe.target}`.toLowerCase().includes(term);
    });
  }, [probes, query, kindFilter, statusFilter]);

  return <PageShell
    title={<><LineChartOutlined style={{ marginRight: 8 }} />{t('monitor.title')}</>}
    extra={<Space wrap>
      <HelpTip interactive title={t('aiOps.planView.networkHint')} ariaLabel={t('header.help')} />
      {returnPath ? <Link to={returnPath}>{t('aiOps.openPlan')}</Link>
        : <Link to={opsPlansPath(readOpsPlansPage(params))}>{t('aiOps.plans')}</Link>}
      <Link to={rulesTab ? MONITOR_PATH : MONITOR_RULES_PATH}>{t(rulesTab ? 'nav.monitor' : 'aiOps.planView.wakeRules')}</Link>
      {!rulesTab && <>
        <Button type="primary" icon={<PlusOutlined />} onClick={() => setEditor({ probe: null })}>{t('monitor.create')}</Button>
        <Button icon={<ReloadOutlined />} onClick={() => void load()} loading={loading}>{t('common.refresh')}</Button>
        <Button onClick={() => setCleanupOpen(true)}>{t('aiOps.cleanupSettings')}</Button>
      </>}
    </Space>}
  >
    {cleanupOpen && <CleanupSettings close={() => setCleanupOpen(false)} />}
    {retentionProbe && <ProbeRetentionSettings probe={retentionProbe} close={() => setRetentionProbe(null)}
      saved={() => { setRetentionProbe(null); void load(); }} />}
    {rulesTab ? <MonitorOpsRules /> : <>
    <PageStats items={[
      { key: 'total', label: t('monitor.summary.total'), value: summary.total },
      { key: 'enabled', label: t('monitor.summary.enabled'), value: summary.enabled, tone: 'info' },
      { key: 'healthy', label: t('monitor.summary.healthy'), value: summary.healthy, tone: 'success' },
      { key: 'failing', label: t('monitor.summary.failing'), value: summary.failing, tone: 'error' },
      { key: 'alerting', label: t('monitor.summary.alerting'), value: summary.alerting, tone: 'warning' },
    ]} />
    <div className="monitor-filter-bar">
      <Input allowClear prefix={<SearchOutlined />} value={query} onChange={event => setQuery(event.target.value)} placeholder={t('monitor.search')} aria-label={t('monitor.search')} style={{ width: 260 }} />
      <Select value={kindFilter} onChange={value => setKindFilter(value)} style={{ width: 140 }}
        options={[{ value: 'all', label: t('host.filterAll') }, ...monitorKinds.map(kind => ({ value: kind, label: t(`monitor.kind.${kind}`) }))]} />
      <Select value={statusFilter} onChange={value => setStatusFilter(value)} style={{ width: 150 }}
        options={[
          { value: 'all', label: t('host.filterAll') },
          { value: 'healthy', label: t('monitor.summary.healthy') },
          { value: 'unhealthy', label: t('monitor.status.UNHEALTHY') },
          { value: 'firing', label: t('monitor.summary.alerting') },
        ]} />
      <span className="monitor-filter-count">{filteredProbes.length} / {probes.length}</span>
    </div>
    {error && <Alert type="error" showIcon title={t('monitor.loadFailed')} action={<Button size="small" onClick={() => void load()}>{t('common.retry')}</Button>} />}
    {linkedProbeId && !loading && !error && !detail && <Alert type="warning" showIcon title={t('aiOps.triggerProbeUnavailable')} />}
    <Card className="ops-table-shell monitor-table-shell" styles={{ body: { padding: 0 } }}>
      <Table<MonitorProbe> rowKey="id" className="ops-table" columns={columns} dataSource={filteredProbes} loading={loading}
        pagination={{ pageSize: 20, showSizeChanger: true }}
        locale={{ emptyText: <Empty description={t('monitor.empty')} /> }} scroll={{ x: 1100 }} />
    </Card>

    {(editor || creatingNetworkProbe) && <MonitorProbeEditor probe={creatingNetworkProbe ? null : editor?.probe}
      networkOnly={creatingNetworkProbe} hosts={hosts} probes={probes} onClose={closeEditor}
      onSaved={() => { closeEditor(); void load(); }} />}

    <DetailDrawer open={!!detail} onClose={closeDetail} title={detail && maskChatSecrets(detail.name)}>
      {detail && <MonitorDetails key={detail.id} probe={detail} host={hosts.find(host => host.id === detail.targetAgentId)}
        returnPath={returnPath}
        onRetention={() => setRetentionProbe(detail)} />}
    </DetailDrawer>
    </>}
  </PageShell>;
}
