import { useCallback, useState } from 'react';
import { Alert, Button, Card, Popconfirm, Select, Space, Spin, Table, Tag, Typography } from 'antd';
import { AimOutlined, HistoryOutlined, LineChartOutlined, MessageOutlined, PlayCircleOutlined, ReloadOutlined, RightOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { operationError } from '../../i18n/visibleError';
import { Link, useLocation, useNavigate, useSearchParams } from 'react-router-dom';
import dayjs from 'dayjs';
import { getOpsIncident, getOpsRepairDetail, listOpsIncidents, listOpsPlans, revokeOpsAuthorization, type OpsEvidence, type OpsIncident, type OpsRepairVerification } from '../../api/aiOps';
import { getHostList } from '../../api/host';
import { getMonitorProbes } from '../../api/monitor';
import { useOpsResource } from '../../hooks/useOpsResource';
import { useMediaQuery } from '../../hooks/useResponsive';
import { chatSessionPath, monitorProbePath, opsPlanPath, readOpsPlansPage } from '../../router/paths';
import { maskChatSecrets } from '../../utils/chatDisplay';
import DetailDrawer from '../../components/common/DetailDrawer';
import DetailActionLink from '../../components/common/DetailActionLink';
import HelpTip from '../../components/common/HelpTip';
import OpsScriptVersion from './OpsScriptVersion';
import OpsCompactList, { opsListPageSize } from './OpsCompactList';
import { opsComparator } from './opsPresentation';
import './ops-plan-detail.css';

function positiveId(value: string | null): number | undefined {
  if (!value || !/^[1-9]\d*$/.test(value)) return undefined;
  const number = Number(value);
  return Number.isSafeInteger(number) ? number : undefined;
}

function formatTime(value?: string | null): string {
  return value ? dayjs(value).format('YYYY-MM-DD HH:mm:ss') : '—';
}

function IncidentStatus({ status }: { status: string }) {
  const { t } = useTranslation();
  const key = status === 'UNVERIFIED' ? 'NOT_VERIFIED' : status.toUpperCase();
  return <Tag color={key === 'RECOVERED' || key === 'VERIFIED' ? 'success'
    : ['FIRING', 'UNKNOWN', 'NOT_VERIFIED'].includes(key) ? 'warning'
      : key === 'FAILED' ? 'error' : undefined}>
    {t(`aiOps.status.${key}`, { defaultValue: status })}
  </Tag>;
}

function Metric({ value }: { value: Pick<OpsEvidence, 'metric' | 'value' | 'unit'> }) {
  const { t } = useTranslation();
  const label = value.metric === 'status_code' ? t('aiOps.httpStatus') : value.metric;
  const unit = value.unit === 'code' ? '' : value.unit;
  return <Typography.Text className="ops-evidence-number">{`${label}: ${value.value}${unit ? ` ${unit}` : ''}`}</Typography.Text>;
}

function Evidence({ title, value, tone }: { title: string; value: OpsEvidence; tone?: 'trigger' | 'recovery' }) {
  const { t } = useTranslation();
  return <div className="ops-evidence" data-tone={tone}>
    <Typography.Text>{title}</Typography.Text>
    <Metric value={value} />
    <Typography.Text>{t('aiOps.thresholdCondition', {
      comparator: opsComparator(value.comparator), threshold: value.threshold, unit: value.unit === 'code' ? '' : value.unit ?? '',
    })}</Typography.Text>
    <Typography.Text type="secondary">{formatTime(value.observedAt)}</Typography.Text>
    <Typography.Text type="secondary">{t('aiOps.evidenceSource', { ...value })}</Typography.Text>
  </div>;
}

function RawEvidence({ value, label }: { value: unknown; label: string }) {
  return <details className="ops-raw">
    <summary>{label}</summary>
    <pre>{maskChatSecrets(typeof value === 'string' ? value : JSON.stringify(value, null, 2))}</pre>
  </details>;
}

function measurement(value: unknown): value is {
  metric: string; value: number; unit?: string; probeId: number; version: number; runId: number; observedAt: string;
} {
  if (!value || typeof value !== 'object') return false;
  const row = value as Record<string, unknown>;
  return typeof row.metric === 'string' && typeof row.value === 'number'
    && typeof row.probeId === 'number' && typeof row.version === 'number'
    && typeof row.runId === 'number' && typeof row.observedAt === 'string'
    && (row.unit == null || typeof row.unit === 'string');
}

function RetestSamples({ value }: { value: unknown }) {
  const { t } = useTranslation();
  const samples = Array.isArray(value) ? value.filter(measurement) : [];
  return <>
    {!!samples.length && <>
      <Typography.Text strong>{t('aiOps.verificationSample.after')}</Typography.Text>
      <ul className="ops-data-points">
        {samples.map(sample => <li key={`${sample.probeId}:${sample.runId}:${sample.metric}`}>
          <Metric value={sample} />
          <Typography.Text type="secondary">{t('aiOps.evidenceSource', { ...sample, probeVersion: sample.version })}</Typography.Text>
          <Typography.Text type="secondary">{formatTime(sample.observedAt)}</Typography.Text>
        </li>)}
      </ul>
    </>}
    <RawEvidence label={t('aiOps.rawEvidence', { label: t('aiOps.verificationSample.after') })} value={value} />
  </>;
}

function RepairVerification({ result }: { result: OpsRepairVerification }) {
  const { t } = useTranslation();
  return <section className="es-detail-section">
    <h4 className="es-detail-section-title">{t('aiOps.verification')}</h4>
    {result.releaseBasis && <Typography.Text type="secondary">
      {t(`aiOps.releaseBasis.${result.releaseBasis}`, { defaultValue: result.releaseBasis })}
    </Typography.Text>}
    {result.cause && <Typography.Text>{t('aiOps.cause')}: {maskChatSecrets(result.cause)}</Typography.Text>}
    {result.receiptAt && <Typography.Text>{t('aiOps.receiptTime')}: {formatTime(result.receiptAt)}</Typography.Text>}
    {result.after != null && <RetestSamples value={result.after} />}
    {(['before', 'atSend'] as const).map(key => result[key] != null &&
      <RawEvidence key={key} label={t(`aiOps.verificationSample.${key}`)} value={result[key]} />)}
    {result.jobId && <Typography.Text code>{result.jobId}</Typography.Text>}
  </section>;
}

const revocable = new Set(['ACTIVE', 'PENDING', 'PENDING_VERIFICATION', 'PENDING_ACTIVATION', 'STALE']);
const repairFilters = ['UNKNOWN', 'FAILED', 'NOT_VERIFIED', 'VERIFYING', 'VERIFIED', 'PENDING', 'REJECTED'];

function IncidentDetail({ id, planLink }: { id: number; planLink: (planId: number) => string | undefined }) {
  const { t } = useTranslation();
  const load = useCallback(() => getOpsIncident(id), [id]);
  const resource = useOpsResource(load, 15000);
  const loadRepair = useCallback(() => getOpsRepairDetail(id), [id]);
  const repair = useOpsResource(loadRepair, 15000);
  const [revoking, setRevoking] = useState<number>();
  const [error, setError] = useState('');
  const incident = resource.data;
  const triggerProbeId = incident?.trigger?.probeId;
  const probes = useOpsResource(getMonitorProbes, 15000, triggerProbeId != null);
  const triggerProbe = !probes.error && probes.data?.find(probe => probe.id === triggerProbeId);
  const originalPlanPath = incident && planLink(incident.planId);
  const result = repair.data?.verification;
  const unknown = result?.status === 'UNKNOWN';
  const executionLink = result?.taskId && <DetailActionLink icon={<PlayCircleOutlined />}
    to={`/task?taskId=${encodeURIComponent(result.taskId)}`}>{t('aiOps.executionTask')}</DetailActionLink>;
  const latest = incident?.latest;
  const showLatest = latest && latest.runId !== incident?.trigger?.runId && latest.runId !== incident?.recovery?.runId;

  const revoke = async (authorizationId: number) => {
    if (revoking != null) return;
    setRevoking(authorizationId);
    setError('');
    try {
      const response = await revokeOpsAuthorization(authorizationId);
      if (response.code !== 200) {
        setError(operationError(t, response, 'aiOps.revokeFailed'));
        return;
      }
      repair.reload();
    } catch {
      setError(t('aiOps.revokeFailed'));
    } finally {
      setRevoking(undefined);
    }
  };

  return <>
    {resource.error && <Alert type="error" showIcon title={t('aiOps.incidentUnavailable')}
      action={<Button size="small" onClick={resource.reload}>{t('common.retry')}</Button>} />}
    {error && <Alert type="error" showIcon title={error} />}
    {resource.loading && <Spin />}
    {incident && <>
      <div className="es-detail-panel">
        <h3 className="es-detail-heading ops-incident-target">
          {incident.target || incident.hostId || t('aiOps.incidentTitle', { id })}
        </h3>
        <div className="es-detail-meta">
          {result && <Space size={6}><Typography.Text type="secondary">{t('aiOps.repairStatus')}</Typography.Text><IncidentStatus status={result.status} /></Space>}
          <Space size={6}><Typography.Text type="secondary">{t('aiOps.eventStatus')}</Typography.Text><IncidentStatus status={incident.status} /></Space>
        </div>
        {unknown && <Alert type="warning" showIcon title={t('aiOps.unknownHint')} />}
        <div className="es-detail-actions">
          {unknown && executionLink}
          {originalPlanPath && <DetailActionLink icon={<AimOutlined />} to={originalPlanPath}>{t('aiOps.openPlan')}</DetailActionLink>}
          {triggerProbe && <DetailActionLink icon={<LineChartOutlined />} to={monitorProbePath(triggerProbe.id)}>
            {t('aiOps.openTriggerProbe')}
          </DetailActionLink>}
          {incident.sessionId && <DetailActionLink icon={<MessageOutlined />} to={chatSessionPath(incident.sessionId)}>
            {t('aiOps.sourceSession')}
          </DetailActionLink>}
          {!unknown && executionLink}
          {incident.previousSessionId && <DetailActionLink icon={<HistoryOutlined />} to={chatSessionPath(incident.previousSessionId)}>
            {t('aiOps.previousSession')}
          </DetailActionLink>}
          {repair.data?.scriptVersion != null && <OpsScriptVersion detailAction version={repair.data.scriptVersion} />}
        </div>
        {triggerProbeId != null && !triggerProbe && <Typography.Text type="secondary">
          {t(probes.error ? 'monitor.loadFailed' : probes.loading ? 'common.loading' : 'aiOps.triggerProbeUnavailable')}
        </Typography.Text>}
      </div>
      {repair.error && <Alert showIcon type="warning" title={t('aiOps.repairUnavailable')}
        action={<Button size="small" onClick={repair.reload}>{t('common.retry')}</Button>} />}
      {(incident.trigger || incident.recovery || showLatest || incident.summary) && <section className="es-detail-section">
        <div className="es-detail-section-bar">
          <h4 className="es-detail-section-title">{t('aiOps.evidence')}</h4>
          <HelpTip interactive title={t('aiOps.planView.wakeHint')} ariaLabel={t('header.help')} />
        </div>
        {(incident.trigger || incident.recovery || showLatest) && <div className="ops-evidence-grid">
          {incident.trigger && <Evidence title={t('aiOps.trigger')} value={incident.trigger} tone="trigger" />}
          {incident.recovery && <Evidence title={t('aiOps.recoveryEvidence')} value={incident.recovery} tone="recovery" />}
          {showLatest && <Evidence title={t('aiOps.latestEvidence')} value={latest} />}
        </div>}
        {incident.summary && <Typography.Paragraph>{maskChatSecrets(incident.summary)}</Typography.Paragraph>}
      </section>}
      {result && <RepairVerification result={result} />}
      {incident.relatedEvidence?.map(signal => <section key={signal.ruleId} className="es-detail-section">
        <Space>
          <h4 className="es-detail-section-title">{t('aiOps.relatedRule')} #{signal.ruleId}</h4>
          <IncidentStatus status={signal.status} />
        </Space>
        <div className="ops-evidence-grid">
          <Evidence title={t('aiOps.latestEvidence')} value={signal.latest} />
          {signal.recovery && signal.recovery.runId !== signal.latest.runId &&
            <Evidence title={t('aiOps.recoveryEvidence')} value={signal.recovery} tone="recovery" />}
        </div>
      </section>)}
      {incident.trend && <section className="es-detail-section">
        <h4 className="es-detail-section-title">{t('aiOps.trend')}</h4>
        <Typography.Text>{t('aiOps.trendSummary', { ...incident.trend, unit: incident.trigger?.unit ?? '' })}</Typography.Text>
        <Typography.Text type="secondary">{formatTime(incident.trend.from)} — {formatTime(incident.trend.to)}</Typography.Text>
      </section>}
      <section className="es-detail-section">
        <dl className="es-detail-facts">
          <div><dt>{t('aiOps.executionHost')}</dt><dd>{incident.hostId || t('aiOps.investigateOnly')}</dd></div>
          {incident.observationAgentId && <div><dt>{t('aiOps.observationLocation')}</dt><dd>{incident.observationAgentId}</dd></div>}
          <div><dt>{t('aiOps.startedAt')}</dt><dd>{formatTime(incident.startedAt)}</dd></div>
          {incident.recoveredAt && <div><dt>{t('aiOps.recoveredAt')}</dt><dd>{formatTime(incident.recoveredAt)}</dd></div>}
          {repair.data?.approvalStatus && <div><dt>{t('aiOps.approvalStatus')}</dt><dd><IncidentStatus status={repair.data.approvalStatus} /></dd></div>}
        </dl>
        {incident.evidence != null && <RawEvidence label={t('aiOps.rawEvidence', { label: t('aiOps.evidence') })} value={incident.evidence} />}
      </section>
      {!!repair.data?.authorizations.length && <section className="es-detail-section">
        <h4 className="es-detail-section-title">{t('aiOps.authorization')}</h4>
        <Space orientation="vertical">
          {repair.data.authorizations.map(item => <Space key={item.id} wrap>
            <IncidentStatus status={item.status} />
            {item.hostId}
            {item.scriptVersion != null && <Typography.Text>{t('aiOps.scriptVersion')}: {item.scriptVersion}</Typography.Text>}
            {revocable.has(item.status) && <Popconfirm title={t('aiOps.revokeConfirm')} okText={t('aiOps.revoke')}
              cancelText={t('common.cancel')} onConfirm={() => revoke(item.id)}>
              <Button size="small" danger loading={revoking === item.id} disabled={revoking != null}>{t('aiOps.revoke')}</Button>
            </Popconfirm>}
          </Space>)}
        </Space>
      </section>}
    </>}
  </>;
}

export default function OpsIncidents() {
  const { t } = useTranslation();
  const mobile = useMediaQuery('(max-width: 991px)');
  const [params, setParams] = useSearchParams();
  const location = useLocation();
  const navigate = useNavigate();
  const planId = positiveId(params.get('planId'));
  const hostId = params.get('hostId') || undefined;
  const requestedResult = params.get('repairStatus');
  const repairStatus = repairFilters.find(status => status === requestedResult);
  const incidentId = positiveId(params.get('incident'));
  const load = useCallback(() => listOpsIncidents({ planId, hostId, ...(repairStatus ? { repairStatus } : {}) }),
    [planId, hostId, repairStatus]);
  const items = useOpsResource(load, 15000);
  const plans = useOpsResource(listOpsPlans, 15000);
  const hosts = useOpsResource(getHostList);
  const plansPage = readOpsPlansPage(params);
  const returnSection = params.get('section') ?? undefined;
  const planLink = (id: number) => !plans.error && plans.data?.some(plan => plan.id === id)
    ? opsPlanPath(id, id === planId ? returnSection : undefined, plansPage) : undefined;
  const filteredPlanPath = planId != null ? planLink(planId) : undefined;
  const setFilter = (key: string, value?: string | number) => {
    setParams(previous => {
      const next = new URLSearchParams(previous);
      if (value != null) next.set(key, String(value));
      else next.delete(key);
      if (key === 'planId') next.delete('section');
      return next;
    }, { replace: true });
  };
  const open = (id: number) => {
    const next = new URLSearchParams(params);
    next.set('incident', String(id));
    setParams(next, { state: { opsRecordList: true } });
  };
  const close = () => {
    if (location.state?.opsRecordList === true) navigate(-1);
    else setFilter('incident');
  };
  const itemTitle = (item: OpsIncident) => item.target || item.hostId || t('aiOps.incidentTitle', { id: item.id });
  const planName = (item: OpsIncident) => plans.data?.find(plan => plan.id === item.planId)?.name ?? `#${item.planId}`;
  const empty = t('aiOps.noIncidents');
  const recordButton = (item: OpsIncident) => <Button type="text" className="ops-record-title ops-incident-open"
    onClick={() => open(item.id)} aria-label={`${t('aiOps.incidentTitle', { id: item.id })}: ${itemTitle(item)}`}>
    <span className="ops-incident-id">#{item.id}</span>
    <span>{itemTitle(item)}</span>
    <RightOutlined aria-hidden />
  </Button>;

  return <div className="ops-stack">
    <div className="ops-filter-bar">
      <div className="ops-filter-field">
        <span>{t('aiOps.plan')}</span>
        <Select allowClear showSearch={{ optionFilterProp: 'label' }} aria-label={t('aiOps.filterPlan')} placeholder={t('aiOps.allPlans')}
          loading={plans.loading} value={planId} onChange={id => setFilter('planId', id)}
          options={(plans.data ?? []).map(plan => ({ value: plan.id, label: plan.name }))} />
      </div>
      <div className="ops-filter-field">
        <span>{t('aiOps.executionHost')}</span>
        <Select allowClear showSearch={{ optionFilterProp: 'label' }} aria-label={t('aiOps.filterHost')} placeholder={t('aiOps.allHosts')}
          loading={hosts.loading} value={hostId} onChange={id => setFilter('hostId', id)}
          options={(hosts.data ?? []).map(host => ({ value: host.id, label: host.hostname || host.id }))} />
      </div>
      <div className="ops-filter-field">
        <span>{t('aiOps.repairStatus')}</span>
        <Select allowClear aria-label={t('aiOps.repairStatus')} placeholder={t('aiOps.allResults')}
          value={repairStatus} onChange={value => setFilter('repairStatus', value)}
          options={repairFilters.map(value => ({ value, label: t(`aiOps.status.${value}`) }))} />
      </div>
      <Button icon={<ReloadOutlined />} onClick={items.reload}>{t('common.refresh')}</Button>
      {filteredPlanPath && <Link to={filteredPlanPath}>{t('aiOps.openPlan')}</Link>}
    </div>
    {items.error && <Alert showIcon type="error" title={t('aiOps.incidentsUnavailable')}
      action={<Button onClick={items.reload}>{t('common.retry')}</Button>} />}
    {mobile ? <OpsCompactList key={`${planId ?? ''}:${hostId ?? ''}:${repairStatus ?? ''}`} items={items.data ?? []} loading={items.loading}
      empty={empty} itemKey={item => item.id} renderItem={item => <article className="ops-record">
        <div className="ops-record-main">{recordButton(item)}</div>
        <div className="ops-record-meta">
          <span>{planName(item)}</span>
          <time dateTime={item.startedAt}>{formatTime(item.startedAt)}</time>
        </div>
        <div className="ops-record-meta">
          <span className="ops-labeled-status">{t('aiOps.eventStatus')}: <IncidentStatus status={item.status} /></span>
          <span className="ops-labeled-status">{t('aiOps.repairStatus')}: {item.repairStatus
            ? <IncidentStatus status={item.repairStatus} /> : '—'}</span>
        </div>
        {item.trigger && <Metric value={item.trigger} />}
      </article>} /> : <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
      <Table<OpsIncident> rowKey="id" loading={items.loading} dataSource={items.data ?? []} scroll={{ x: 700 }}
        locale={{ emptyText: empty }} pagination={{ pageSize: opsListPageSize }} columns={[
          { title: t('aiOps.observedTarget'), render: (_, item) => recordButton(item) },
          { title: t('aiOps.plan'), render: (_, item) => planName(item) },
          { title: t('aiOps.eventStatus'), width: 120, render: (_, item) => <IncidentStatus status={item.status} /> },
          { title: t('aiOps.repairStatus'), width: 136, render: (_, item) => item.repairStatus ? <IncidentStatus status={item.repairStatus} /> : '—' },
          { title: t('aiOps.startedAt'), render: (_, item) => formatTime(item.startedAt), width: 190 },
        ]} />
    </Card>}
    <DetailDrawer open={incidentId != null} onClose={close}
      title={t('aiOps.incidentTitle', { id: incidentId })}>
      {incidentId != null && <IncidentDetail key={incidentId} id={incidentId} planLink={planLink} />}
    </DetailDrawer>
  </div>;
}
