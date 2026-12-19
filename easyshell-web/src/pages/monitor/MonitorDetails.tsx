import { useCallback, useState, type ReactNode } from 'react';
import { Alert, Button, Empty, Select, Spin, Table, Tag } from 'antd';
import { Line } from '@ant-design/charts';
import dayjs from 'dayjs';
import { Link } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { useListTools } from '../../components/common/useListTools';
import { getHostDetail } from '../../api/host';
import { getMonitorRuns, getMonitorSeries, type MonitorProbe, type MonitorRun } from '../../api/monitor';
import { useOpsResource } from '../../hooks/useOpsResource';
import { monitorError } from './monitorError';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { isPassive, kindLabel, monitorMetrics, monitorStatusColors, readProbeJson } from './probeFields';

function SavedSettings({ title, value }: { title: string; value: string }) {
  let formatted = value;
  try {
    formatted = JSON.stringify(JSON.parse(value), null, 2);
  } catch {
    // Keep the saved text visible even when it is not valid JSON.
  }
  return <details className="monitor-raw-settings">
    <summary>{title}</summary>
    <pre className="monitor-code"><code>{maskChatSecrets(formatted)}</code></pre>
  </details>;
}

export default function MonitorDetails({ probe, returnPath, onRetention, children }: {
  probe: MonitorProbe; returnPath?: string; onRetention: () => void; children?: ReactNode;
}) {
  const { t } = useTranslation();
  const metrics = monitorMetrics(probe);
  const [metric, setMetric] = useState(metrics[0].key);
  const currentMetric = metrics.find(item => item.key === metric) ?? metrics[0];
  const probeId = probe.id;
  const metricKey = String(currentMetric.key);
  const loadRuns = useCallback(() => getMonitorRuns(probeId, 30), [probeId]);
  const loadSeries = useCallback(() => getMonitorSeries(probeId, metricKey,
    dayjs().subtract(24, 'hour').toISOString(), dayjs().toISOString()), [probeId, metricKey]);
  const runs = useOpsResource(loadRuns);
  const series = useOpsResource(loadSeries);
  const agentId = probe.targetAgentId;
  const loadHost = useCallback(() => getHostDetail(encodeURIComponent(agentId!)), [agentId]);
  const agent = useOpsResource(loadHost, undefined, !!agentId);
  const host = agent.data?.id === agentId && (probe.targetGeneration == null || agent.data?.generation === probe.targetGeneration)
    ? agent.data : undefined;
  const chartData = (series.data ?? []).flatMap(point => {
    if (!point.recordedAt || point.value == null || !Number.isFinite(point.value)) return [];
    const time = new Date(point.recordedAt);
    return Number.isFinite(time.getTime()) ? [{ time, value: point.value }] : [];
  });
  const metricLabel = (item: typeof currentMetric) => item.labelKey ? t(item.labelKey) : item.key;
  const localTime = (date?: string | null) => date ? dayjs(date).format('YYYY-MM-DD HH:mm:ss') : '—';
  const safe = (value?: string | null) => value ? maskChatSecrets(value) : '—';
  const config = readProbeJson(probe.configJson);
  const value = (entry: unknown, fallback: string | number = '—') =>
    typeof entry === 'number' && Number.isFinite(entry) ? entry : fallback;
  const settings: [string, ReactNode][] = [
    [t(probe.kind === 'SHELL' ? 'monitor.agent' : 'monitor.target'),
      host ? <Link to={`/host/${encodeURIComponent(host.id)}`}>{safe(host.hostname || host.ip || host.id)}</Link>
        : safe(probe.targetAgentId || probe.target)],
    [t('monitor.interval'), `${probe.intervalSeconds} s`],
  ];
  if (!isPassive(probe.kind)) settings.push([t('monitor.timeout'), `${probe.timeoutSeconds} s`]);
  if (probe.retentionEnabled) settings.push([t('aiOps.retentionDays'), probe.retentionDays ?? '—']);
  else settings.push([t('aiOps.retention'), probe.retentionEnabled === false ? t('aiOps.paused') : '—']);
  if (probe.kind === 'HTTP') {
    const expectedStatus = Number(config.expectedStatus);
    settings.push([t('monitor.expectedStatus'), expectedStatus > 0 ? expectedStatus : '200–399']);
  }
  if (!probe.managed && (probe.kind === 'HTTP' || probe.kind === 'BANDWIDTH')) {
    settings.push([t('monitorRules.connection'), t(config.connectionMode === 'REUSE' ? 'monitorRules.reuse' : 'monitorRules.cold')]);
  }
  if (probe.kind === 'CLUSTER' && (config.aggregation === 'ANY' || config.aggregation === 'AVERAGE')) {
    settings.push([t('monitorRules.aggregation'), t(`monitorRules.${config.aggregation}`)]);
  }
  if (probe.kind === 'TCP') settings.push([t('monitor.port'), value(config.port)], [t('monitor.attempts'), value(config.attempts, 3)]);
  if (probe.kind === 'PING') settings.push([t('monitor.pingCount'), value(config.count, 5)]);
  const stateLabel = (state: string) => t(state === 'STALE' ? 'aiOps.status.STALE' : `monitor.status.${state}`, { defaultValue: t('monitor.status.UNKNOWN') });
  const tools = useListTools(runs.data ?? [], [
    { key: 'startedAt', label: t('monitor.started'), value: run => run.startedAt, date: true },
    { key: 'status', label: t('monitor.statusLabel'), value: run => stateLabel(run.status) },
    { key: 'durationMs', label: t('monitor.duration'), value: run => run.durationMs },
  ]);
  const status = (state: string) => <Tag color={monitorStatusColors[state] || 'default'}>
    {stateLabel(state)}
  </Tag>;
  return <>
    <div className="monitor-detail-intro">
      <div className="es-detail-meta">
        <span>{t(kindLabel(probe.kind))}</span>
        <span>{t('aiOps.version', { version: probe.version })}</span>
        {probe.targetGeneration != null && <span>{t('approval.targetGeneration', { generation: probe.targetGeneration })}</span>}
        <Tag>{t(probe.enabled ? 'monitor.enabled' : 'aiOps.paused')}</Tag>
        {probe.lastStatus && status(probe.lastStatus)}
      </div>
      <div className="es-detail-actions">
        {returnPath && <Link to={returnPath}>{t('aiOps.openPlan')}</Link>}
        {!probe.managed && <Button size="small" onClick={onRetention}>{t('aiOps.retention')}</Button>}
      </div>
    </div>
    <section className="es-detail-section" aria-label={t('monitor.configuration')}>
      <h3 className="es-detail-section-title">{t('monitor.configuration')}</h3>
      <dl className="monitor-settings">{settings.map(([label, content]) => <div key={label}>
        <dt>{label}</dt><dd>{content}</dd>
      </div>)}</dl>
      {probe.kind === 'SHELL' && <div className="monitor-script">
        <h4 className="es-detail-section-title">{t('monitor.script')}</h4>
        {probe.scriptContent ? <pre className="monitor-code"><code>{safe(probe.scriptContent)}</code></pre> : <p>—</p>}
      </div>}
      {probe.configJson && <SavedSettings title={t('monitor.config')} value={probe.configJson} />}
      {probe.resultContractJson && <SavedSettings title={t('monitor.contract')} value={probe.resultContractJson} />}
      {probe.alertJson && <SavedSettings title={t('monitor.alert')} value={probe.alertJson} />}
    </section>
    {children}
    <section className="es-detail-section">
      <div className="es-detail-section-bar">
        <h3 className="es-detail-section-title">{t('monitor.last24h')}</h3>
        <Select aria-label={t('monitor.metricKey')} value={currentMetric.key} onChange={setMetric} style={{ width: 'min(192px, 100%)' }}
          options={metrics.map(item => ({ value: item.key, label: metricLabel(item) }))} />
      </div>
      {series.error ? <Alert type="warning" title={t('monitor.loadFailed')} action={<Button size="small" onClick={series.reload}>{t('common.retry')}</Button>} />
        : series.loading ? <Spin /> : chartData.length
          ? <Line data={chartData} xField="time" yField="value" scale={{ x: { type: 'time' } }}
            point={{ size: 3 }} tooltip={{ items: [{ field: 'value', name: metricLabel(currentMetric) }] }}
            height={220} axis={{ y: { title: metricLabel(currentMetric) } }} />
          : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('monitor.noSeries')} />}
    </section>
    <section className="es-detail-section">
      <h3 className="es-detail-section-title">{t('monitor.recentRuns')}</h3>
      {runs.error && <Alert type="warning" title={t('monitor.loadFailed')} action={<Button size="small" onClick={runs.reload}>{t('common.retry')}</Button>} />}
      {tools.toolbar}
      <Table<MonitorRun> rowKey="id" size="small" loading={runs.loading} dataSource={tools.rows}
        expandable={{
          rowExpandable: run => Boolean(run.resultJson || run.errorCode || run.message),
          expandedRowRender: run => <div className="monitor-run-result">
            {run.errorCode && <p>{monitorError(t, run, 'aiOps.feedback.monitorRunDetail')}</p>}
            {(run.errorCode || run.message) && <details>
              <summary>{t('aiOps.feedback.diagnostic')}</summary>
              {run.errorCode && <code>{safe(run.errorCode)}</code>}
              {run.message && <p>{safe(run.message)}</p>}
            </details>}
            {run.resultJson && <pre className="monitor-code"><code>{safe(run.resultJson)}</code></pre>}
          </div>,
        }}
        scroll={{ x: 480 }} columns={[
          { ...tools.column('startedAt'), dataIndex: 'startedAt', render: localTime },
          { ...tools.column('status'), dataIndex: 'status', render: status },
          { ...tools.column('durationMs'), dataIndex: 'durationMs', render: ms => ms == null ? '—' : `${ms} ms` },
        ]} pagination={{ pageSize: 10, hideOnSinglePage: true }} />
    </section>
  </>;
}
