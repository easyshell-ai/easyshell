import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Alert, AutoComplete, Button, Card, Drawer, Dropdown, Empty, Form, Input, InputNumber, Modal,
  Select, Space, Switch, Table, Tag, Typography, message,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  DeleteOutlined, EditOutlined, LineChartOutlined, MoreOutlined, PlusOutlined,
  ReloadOutlined, ThunderboltOutlined, SearchOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { Line } from '@ant-design/charts';
import dayjs from 'dayjs';
import PageShell from '../../layouts/PageShell';
import PageStats from '../../components/common/PageStats';
import HelpTip from '../../components/common/HelpTip';
import { getHostList } from '../../api/host';
import type { Agent } from '../../types';
import './monitor.css';
import {
  createMonitorProbe, deleteMonitorProbe, getMonitorProbes, getMonitorRuns, getMonitorSeries,
  getMonitorSummary, runMonitorProbe, updateMonitorProbe,
  type MonitorKind, type MonitorPoint, type MonitorProbe, type MonitorRun, type MonitorSummary,
} from '../../api/monitor';

const kinds: MonitorKind[] = ['PING', 'TCP', 'HTTP', 'BANDWIDTH', 'SHELL'];
const kindColor: Record<MonitorKind, string> = { PING: 'blue', TCP: 'cyan', HTTP: 'green', BANDWIDTH: 'purple', SHELL: 'magenta' };
const defaultMetrics: Record<Exclude<MonitorKind, 'SHELL'>, Array<{ key: string; labelKey: string; unit: string }>> = {
  PING: [
    { key: 'packet_loss_percent', labelKey: 'monitor.metrics.packetLoss', unit: '%' },
    { key: 'rtt_avg_ms', labelKey: 'monitor.metrics.rttAvg', unit: 'ms' },
    { key: 'rtt_max_ms', labelKey: 'monitor.metrics.rttMax', unit: 'ms' },
  ],
  TCP: [
    { key: 'success_percent', labelKey: 'monitor.metrics.success', unit: '%' },
    { key: 'connect_ms_avg', labelKey: 'monitor.metrics.connectAvg', unit: 'ms' },
    { key: 'connect_ms_max', labelKey: 'monitor.metrics.connectMax', unit: 'ms' },
  ],
  HTTP: [
    { key: 'response_ms', labelKey: 'monitor.metrics.response', unit: 'ms' },
    { key: 'status_code', labelKey: 'monitor.metrics.statusCode', unit: '' },
    { key: 'body_bytes', labelKey: 'monitor.metrics.body', unit: 'bytes' },
  ],
  BANDWIDTH: [
    { key: 'mbps', labelKey: 'monitor.metrics.bandwidth', unit: 'Mbps' },
    { key: 'duration_ms', labelKey: 'monitor.metrics.duration', unit: 'ms' },
    { key: 'bytes', labelKey: 'monitor.metrics.bytes', unit: 'bytes' },
  ],
};
const shellTemplate = `bytes=$(curl -sS --max-time 10 -o /dev/null -w '%{size_download} %{time_total}' https://www.baidu.com)
set -- $bytes
awk -v b="$1" -v s="$2" 'BEGIN { if (s <= 0) exit 2; printf "{\\"download_mbps\\":%.3f}\\n", b*8/1000000/s }'`;

const statusColor: Record<string, string> = {
  HEALTHY: 'success', UNHEALTHY: 'warning', FAILED: 'error', UNKNOWN: 'default', RUNNING: 'processing',
};
const emptySummary: MonitorSummary = { total: 0, enabled: 0, healthy: 0, failing: 0, alerting: 0 };

function parseJson(value: string | null | undefined): Record<string, unknown> {
  if (!value) return {};
  try {
    const parsed = JSON.parse(value);
    return parsed && typeof parsed === 'object' ? parsed as Record<string, unknown> : {};
  } catch { return {}; }
}

function contractMetric(probe: MonitorProbe): { key: string; unit: string } {
  if (probe.kind !== 'SHELL') return defaultMetrics[probe.kind][0];
  const contract = parseJson(probe.resultContractJson);
  const metrics = Array.isArray(contract.metrics) ? contract.metrics : [];
  const first = metrics.find((item): item is { key: string; unit?: string } => Boolean(item) && typeof (item as { key?: unknown }).key === 'string');
  return first ? { key: first.key, unit: first.unit || '' } : { key: 'value', unit: '' };
}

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
  const [probes, setProbes] = useState<MonitorProbe[]>([]);
  const [hosts, setHosts] = useState<Agent[]>([]);
  const [summary, setSummary] = useState(emptySummary);
  const [seriesByProbe, setSeriesByProbe] = useState<Record<number, MonitorPoint[]>>({});
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(false);
  const [modalOpen, setModalOpen] = useState(false);
  const [editing, setEditing] = useState<MonitorProbe | null>(null);
  const [saving, setSaving] = useState(false);
  const [query, setQuery] = useState('');
  const [kindFilter, setKindFilter] = useState<MonitorKind | 'all'>('all');
  const [statusFilter, setStatusFilter] = useState<'all' | 'healthy' | 'unhealthy' | 'firing'>('all');
  const [form] = Form.useForm();
  const kind = Form.useWatch('kind', form) as MonitorKind | undefined;
  const [detail, setDetail] = useState<MonitorProbe | null>(null);
  const [runs, setRuns] = useState<MonitorRun[]>([]);
  const [points, setPoints] = useState<MonitorPoint[]>([]);
  const [metric, setMetric] = useState('');
  const [detailLoading, setDetailLoading] = useState(false);

  const load = useCallback(async () => {
    setLoading(true);
    setError(false);
    try {
      const [probeResponse, summaryResponse, hostResponse] = await Promise.all([
        getMonitorProbes(), getMonitorSummary(), getHostList(),
      ]);
      if (probeResponse.code !== 200 || summaryResponse.code !== 200) throw new Error('monitor');
      setProbes(probeResponse.data ?? []);
      setSummary(summaryResponse.data ?? emptySummary);
      setHosts(hostResponse.code === 200 ? (hostResponse.data ?? []) : []);
    } catch {
      setError(true);
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => { void load(); const timer = window.setInterval(load, 15000); return () => window.clearInterval(timer); }, [load]);

  useEffect(() => {
    if (!probes.length) { setSeriesByProbe({}); return; }
    let cancelled = false;
    const from = dayjs().subtract(6, 'hour').toISOString();
    const to = dayjs().toISOString();
    void Promise.all(probes.slice(0, 40).map(probe => {
      const current = contractMetric(probe);
      return getMonitorSeries(probe.id, current.key, from, to)
        .then(response => [probe.id, response.code === 200 ? (response.data ?? []) : []] as const)
        .catch(() => [probe.id, []] as const);
    })).then(entries => {
      if (!cancelled) setSeriesByProbe(Object.fromEntries(entries));
    });
    return () => { cancelled = true; };
  }, [probes]);



  const openCreate = () => {
    setEditing(null);
    form.resetFields();
    form.setFieldsValue({
      kind: 'PING', enabled: true, intervalSeconds: 60, timeoutSeconds: 10,
      count: 4, port: 443, attempts: 3, expectedStatus: 200, maxBytesMb: 10,
      metricKey: 'download_mbps', metricUnit: 'Mbps', alertComparator: 'LT', alertThreshold: undefined,
      notifyChannels: [], scriptContent: shellTemplate,
    });
    setModalOpen(true);
  };

  const openEdit = (probe: MonitorProbe) => {
    const config = parseJson(probe.configJson);
    const contract = parseJson(probe.resultContractJson);
    const alert = parseJson(probe.alertJson);
    const firstMetric = Array.isArray(contract.metrics) ? contract.metrics[0] as { key?: string; unit?: string } | undefined : undefined;
    setEditing(probe);
    form.setFieldsValue({
      name: probe.name, kind: probe.kind, enabled: probe.enabled, target: probe.target,
      targetAgentId: probe.targetAgentId || undefined, scriptContent: probe.scriptContent || shellTemplate,
      intervalSeconds: probe.intervalSeconds, timeoutSeconds: probe.timeoutSeconds,
      count: config.count ?? 4, port: config.port ?? 443, attempts: config.attempts ?? 3,
      expectedStatus: config.expectedStatus ?? 200, maxBytesMb: Math.round(Number(config.maxBytes ?? 10 * 1024 * 1024) / (1024 * 1024)),
      metricKey: firstMetric?.key || 'download_mbps', metricUnit: firstMetric?.unit || 'Mbps',
      alertComparator: alert.comparator || 'GT', alertThreshold: alert.threshold,
      notifyChannels: Array.isArray(alert.notifyChannels) ? alert.notifyChannels : [],
    });
    setModalOpen(true);
  };

  const submit = async () => {
    const values = await form.validateFields();
    setSaving(true);
    try {
      const selectedKind = values.kind as MonitorKind;
      const configJson = JSON.stringify(selectedKind === 'PING' ? { count: values.count ?? 4 }
        : selectedKind === 'TCP' ? { port: values.port ?? 443, attempts: values.attempts ?? 3 }
          : selectedKind === 'HTTP' ? { expectedStatus: values.expectedStatus ?? 200 }
            : selectedKind === 'BANDWIDTH' ? { maxBytes: Math.max(1, values.maxBytesMb ?? 10) * 1024 * 1024 }
              : {});
      const metricKey = values.metricKey || 'value';
      const resultContractJson = selectedKind === 'SHELL'
        ? JSON.stringify({ metrics: [{ key: metricKey, jsonPath: `$.${metricKey}`, unit: values.metricUnit || '' }] })
        : null;
      const alertJson = selectedKind === 'SHELL' && values.alertThreshold != null
        ? JSON.stringify({ metric: metricKey, comparator: values.alertComparator || 'GT', threshold: values.alertThreshold,
          notifyChannels: values.notifyChannels || [] })
        : null;
      const payload = {
        name: values.name,
        kind: selectedKind,
        enabled: values.enabled !== false,
        target: selectedKind === 'SHELL' ? values.targetAgentId : values.target,
        configJson,
        intervalSeconds: values.intervalSeconds,
        timeoutSeconds: values.timeoutSeconds,
        targetAgentId: selectedKind === 'SHELL' ? values.targetAgentId : null,
        scriptContent: selectedKind === 'SHELL' ? values.scriptContent : null,
        resultContractJson,
        alertJson,
      };
      const response = editing ? await updateMonitorProbe(editing.id, payload) : await createMonitorProbe(payload);
      if (response.code !== 200) throw new Error(response.message);
      message.success(t('monitor.saved'));
      setModalOpen(false);
      await load();
    } catch (failure) {
      if ((failure as { errorFields?: unknown }).errorFields) return;
      message.error((failure as Error).message || t('monitor.saveFailed'));
    } finally {
      setSaving(false);
    }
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

  const openDetail = async (probe: MonitorProbe) => {
    setDetail(probe);
    setRuns([]);
    setPoints([]);
    setMetric(contractMetric(probe).key);
    setDetailLoading(true);
    try {
      const response = await getMonitorRuns(probe.id, 30);
      if (response.code === 200) setRuns(response.data ?? []);
    } finally {
      setDetailLoading(false);
    }
  };

  useEffect(() => {
    if (!detail || !metric) return;
    let cancelled = false;
    void getMonitorSeries(detail.id, metric, dayjs().subtract(24, 'hour').toISOString(), dayjs().toISOString())
      .then(response => { if (!cancelled && response.code === 200) setPoints(response.data ?? []); })
      .catch(() => { if (!cancelled) setPoints([]); });
    return () => { cancelled = true; };
  }, [detail, metric]);

  const hostOptions = useMemo(() => hosts.map(host => ({
    value: host.id,
    label: `${host.hostname || host.id}${host.ip ? ` · ${host.ip}` : ''}${host.status === 1 ? '' : ' (offline)'}`,
  })), [hosts]);
  const targetOptions = useMemo(() => hosts.flatMap(host => {
    const value = host.ip || host.hostname;
    return value ? [{ value, label: `${host.hostname || host.id}${host.ip ? ` · ${host.ip}` : ''}` }] : [];
  }), [hosts]);
  const metricOptions = useMemo(() => {
    if (!detail) return [];
    if (detail.kind !== 'SHELL') return defaultMetrics[detail.kind].map(item => ({ ...item, label: t(item.labelKey) }));
    const contract = parseJson(detail.resultContractJson);
    const declared = Array.isArray(contract.metrics) ? contract.metrics
      .filter((item): item is { key: string; unit?: string } => Boolean(item) && typeof (item as { key?: unknown }).key === 'string')
      .map(item => ({ key: item.key, label: item.key, unit: item.unit || '' })) : [];
    return declared.length ? declared : [{ key: 'value', label: 'value', unit: '' }];
  }, [detail]);
  const chartData = points.filter(point => point.value != null).map(point => ({
    time: point.recordedAt || '', value: point.value as number,
  }));
  const metricInfo = metricOptions.find(item => item.key === metric);

  const columns: ColumnsType<MonitorProbe> = [
    {
      title: t('monitor.name'), dataIndex: 'name', key: 'name', ellipsis: true,
      render: (name: string, probe) => <Space direction="vertical" size={2} style={{ maxWidth: '100%' }}>
        <Typography.Text strong ellipsis={{ tooltip: name }} style={{ maxWidth: '100%', display: 'block' }}>{name}</Typography.Text>
        <Typography.Text type="secondary" ellipsis={{ tooltip: probe.target }} style={{ fontSize: 12, maxWidth: '100%', display: 'block' }}>{probe.target}</Typography.Text>
      </Space>,
    },
    {
      title: t('monitor.kindLabel'), dataIndex: 'kind', width: 110,
      render: (value: MonitorKind) => <Tag color={kindColor[value]}>{t(`monitor.kind.${value}`)}</Tag>,
    },
    {
      title: t('monitor.statusLabel'), dataIndex: 'lastStatus', width: 140,
      render: (status: string | null, probe) => <Space size={4} wrap>
        {status ? <Tag color={statusColor[status] || 'default'}>{t(`monitor.status.${status}`)}</Tag> : '—'}
        {probe.alertState === 'FIRING' && <Tag color="error">{t('monitor.alertFiring')}</Tag>}
      </Space>,
    },
    {
      title: t('monitor.trend'), key: 'trend', width: 160,
      render: (_, probe) => {
        const current = contractMetric(probe);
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
        <Button size="small" type="link" onClick={() => void openDetail(probe)}>{t('monitor.detail')}</Button>
        <Dropdown trigger={['click']} menu={{ items: [
          { key: 'run', label: t('monitor.runNow'), icon: <ThunderboltOutlined />, onClick: () => void run(probe) },
          { key: 'edit', label: t('common.edit'), icon: <EditOutlined />, onClick: () => openEdit(probe) },
          { type: 'divider' },
          { key: 'delete', label: t('common.delete'), icon: <DeleteOutlined />, danger: true, onClick: () => remove(probe) },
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
    description={t('monitor.subtitle')}
    extra={<Space wrap>
      <HelpTip title={t('monitor.help')} />
      <Button type="primary" icon={<PlusOutlined />} onClick={openCreate}>{t('monitor.create')}</Button>
      <Button icon={<ReloadOutlined />} onClick={() => void load()} loading={loading}>{t('common.refresh')}</Button>
    </Space>}
  >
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
        options={[{ value: 'all', label: t('host.filterAll') }, ...kinds.map(kind => ({ value: kind, label: t(`monitor.kind.${kind}`) }))]} />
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
    <Card className="ops-table-shell monitor-table-shell" styles={{ body: { padding: 0 } }}>
      <Table<MonitorProbe> rowKey="id" className="ops-table" columns={columns} dataSource={filteredProbes} loading={loading}
        pagination={{ pageSize: 20, showSizeChanger: true }}
        locale={{ emptyText: <Empty description={t('monitor.empty')} /> }} scroll={{ x: 1100 }} />
    </Card>

    <Modal open={modalOpen} title={editing ? t('monitor.edit') : t('monitor.create')}
      onCancel={() => setModalOpen(false)} onOk={() => void submit()} confirmLoading={saving} destroyOnHidden width="min(640px, calc(100vw - 24px))">
      <Form form={form} layout="vertical" initialValues={{ kind: 'PING', enabled: true, intervalSeconds: 60, timeoutSeconds: 10, count: 4, port: 443, attempts: 3, expectedStatus: 200, maxBytesMb: 10 }}>
        <Form.Item name="name" label={t('monitor.name')} rules={[{ required: true }]}><Input maxLength={128} /></Form.Item>
        <div className="monitor-form-grid">
          <Form.Item name="kind" label={t('monitor.kindLabel')} rules={[{ required: true }]}>
            <Select options={kinds.map(value => ({ value, label: t(`monitor.kind.${value}`) }))} />
          </Form.Item>
          <Form.Item name="enabled" label={t('monitor.enabled')} valuePropName="checked"><Switch /></Form.Item>
          <Form.Item name="intervalSeconds" label={t('monitor.interval')} rules={[{ required: true }]}>
            <InputNumber min={5} max={86400} addonAfter="s" style={{ width: '100%' }} />
          </Form.Item>
          <Form.Item name="timeoutSeconds" label={t('monitor.timeout')} rules={[{ required: true }]}>
            <InputNumber min={1} max={120} addonAfter="s" style={{ width: '100%' }} />
          </Form.Item>
        </div>
        {kind === 'SHELL' ? <>
          <Form.Item name="targetAgentId" label={t('monitor.agent')} rules={[{ required: true }]} extra={t('monitor.agentHint')}>
            <Select showSearch optionFilterProp="label" options={hostOptions} placeholder={t('monitor.agentPlaceholder')} />
          </Form.Item>
          <Form.Item name="scriptContent" label={t('monitor.script')} rules={[{ required: true }]} extra={t('monitor.scriptHint')}>
            <Input.TextArea rows={7} />
          </Form.Item>
          <Space size={12} wrap>
            <Form.Item name="metricKey" label={t('monitor.metricKey')} rules={[{ required: true }]}>
              <Input placeholder="download_mbps" style={{ width: 180 }} />
            </Form.Item>
            <Form.Item name="metricUnit" label={t('monitor.metricUnit')}><Input placeholder="Mbps" style={{ width: 100 }} /></Form.Item>
          </Space>
          <Space size={12} wrap>
            <Form.Item name="alertComparator" label={t('monitor.alertComparator')}>
              <Select style={{ width: 110 }} options={['GT', 'GTE', 'LT', 'LTE', 'EQ'].map(value => ({ value, label: value }))} />
            </Form.Item>
            <Form.Item name="alertThreshold" label={t('monitor.alertThreshold')}>
              <InputNumber style={{ width: 130 }} />
            </Form.Item>
            <Form.Item name="notifyChannels" label={t('monitor.notifyChannels')} style={{ minWidth: 220 }}>
              <Select mode="multiple" allowClear options={['dingtalk', 'feishu', 'slack', 'wechat-work'].map(value => ({ value, label: t(`aiConfig.channel.${value === 'wechat-work' ? 'wechatWork' : value}`) }))} />
            </Form.Item>
          </Space>
        </> : <>
          <Form.Item name="target" label={t('monitor.target')} rules={[{ required: true }]} extra={t('monitor.targetHint')}>
            <AutoComplete options={targetOptions} placeholder="baidu.com / https://www.baidu.com" />
          </Form.Item>
          {kind === 'PING' && <Form.Item name="count" label={t('monitor.pingCount')}><InputNumber min={1} max={20} /></Form.Item>}
          {kind === 'TCP' && <Space size={12} wrap>
            <Form.Item name="port" label={t('monitor.port')}><InputNumber min={1} max={65535} /></Form.Item>
            <Form.Item name="attempts" label={t('monitor.attempts')}><InputNumber min={1} max={10} /></Form.Item>
          </Space>}
          {kind === 'HTTP' && <Form.Item name="expectedStatus" label={t('monitor.expectedStatus')}><InputNumber min={100} max={599} /></Form.Item>}
          {kind === 'BANDWIDTH' && <Form.Item name="maxBytesMb" label={t('monitor.maxBytes')}><InputNumber min={1} max={100} addonAfter="MB" /></Form.Item>}
        </>}
      </Form>
    </Modal>

    <Drawer open={Boolean(detail)} onClose={() => setDetail(null)} width="min(760px, 100vw)"
      title={detail ? `${detail.name} · ${detail.target}` : ''}>
      {detail && <>
        <Space wrap style={{ marginBottom: 12 }}>
          <Tag color={kindColor[detail.kind]}>{t(`monitor.kind.${detail.kind}`)}</Tag>
          <Select value={metric} onChange={setMetric} style={{ width: 200 }}
            options={metricOptions.map(item => ({ value: item.key, label: item.label }))} />
          <Typography.Text type="secondary">{t('monitor.last24h')}</Typography.Text>
        </Space>
        {chartData.length ? <Line data={chartData} xField={(d: { time: string }) => new Date(d.time)} yField="value"
          smooth height={220} axis={{ y: { title: metricInfo?.label } }} /> : <Empty description={t('monitor.noSeries')} />}
        <Typography.Title level={5} style={{ marginTop: 20 }}>{t('monitor.recentRuns')}</Typography.Title>
        <Table<MonitorRun> rowKey="id" size="small" loading={detailLoading} dataSource={runs}
          columns={[
            { title: t('monitor.started'), dataIndex: 'startedAt', render: value => value ? dayjs(value).format('MM-DD HH:mm:ss') : '—' },
            { title: t('monitor.statusLabel'), dataIndex: 'status', render: value => <Tag color={statusColor[value] || 'default'}>{t(`monitor.status.${value}`)}</Tag> },
            { title: t('monitor.duration'), dataIndex: 'durationMs', render: value => value == null ? '—' : `${value}ms` },
            { title: t('monitor.message'), dataIndex: 'message', ellipsis: true },
          ]} pagination={{ pageSize: 10 }} />
      </>}
    </Drawer>
  </PageShell>;
}
