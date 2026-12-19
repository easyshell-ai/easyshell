import { useCallback, useState } from 'react';
import { usePagedList } from '../../components/common/useListTools';
import { Alert, Button, Card, Pagination, Popconfirm, Select, Space, Spin, Table, Typography } from 'antd';
import { AimOutlined, HistoryOutlined, LineChartOutlined, MessageOutlined, PlayCircleOutlined, ReloadOutlined, RightOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { operationError } from '../../i18n/visibleError';
import { Link, useLocation, useNavigate, useSearchParams } from 'react-router-dom';
import dayjs from 'dayjs';
import { getOpsIncident, getOpsRepairDetail, listOpsIncidents, listOpsPlans, revokeOpsAuthorization, type OpsEvidence, type OpsIncident, type OpsPassiveEvidence, type OpsRepairVerification } from '../../api/aiOps';
import { getHostList } from '../../api/host';
import { getMonitorPage } from '../../api/monitor';
import { useOpsResource } from '../../hooks/useOpsResource';
import { useMediaQuery } from '../../hooks/useResponsive';
import { chatSessionPath, monitorProbePath, opsPlanPath, readOpsPlansPage } from '../../router/paths';
import { maskChatSecrets } from '../../utils/chatDisplay';
import DetailDrawer from '../../components/common/DetailDrawer';
import DetailActionLink from '../../components/common/DetailActionLink';
import HelpTip from '../../components/common/HelpTip';
import OpsScriptVersion from './OpsScriptVersion';
import OpsCompactList, { opsListPageSize } from './OpsCompactList';
import OpsStats from './OpsStats';
import EvidenceLayer, { ReviewButton, SharedIncident } from './chat/EvidenceLayer';
import { opsComparator } from './opsPresentation';
import { opsNetworkMetricLabels } from './opsProbeWakeup';
import './ops-plan-detail.css';

function positiveId(value: string | null): number | undefined {
  if (!value || !/^[1-9]\d*$/.test(value)) return undefined;
  const number = Number(value);
  return Number.isSafeInteger(number) ? number : undefined;
}

function formatTime(value?: string | null): string {
  const date = value && dayjs(value);
  return date && date.isValid() ? date.format('YYYY-MM-DD HH:mm:ss') : '—';
}

function displayId(value: string): string {
  const text = typeof value === 'string' ? maskChatSecrets(value.slice(0, 256)).replace(/\s+/g, ' ').trim() : '';
  if (!text) return '—';
  return text.length > 96 ? `${text.slice(0, 95)}…` : text;
}

function IncidentStatus({ status }: { status: string }) {
  const { t } = useTranslation();
  const key = status === 'UNVERIFIED' ? 'NOT_VERIFIED' : status.toUpperCase();
  return <span className="ops-plan-state" data-tone={['RECOVERED', 'VERIFIED', 'ACTIVE', 'APPROVED'].includes(key) ? 'active'
    : ['FIRING', 'UNKNOWN', 'NOT_VERIFIED', 'PENDING_VERIFICATION'].includes(key) ? 'warning'
      : key === 'FAILED' ? 'error' : ['VERIFYING', 'DISPATCHED', 'RUNNING', 'STARTING'].includes(key) ? 'processing' : undefined}>
    {t(`aiOps.status.${key}`, { defaultValue: status })}
  </span>;
}

function Metric({ value }: { value: Pick<OpsEvidence, 'metric' | 'value' | 'unit'> }) {
  const { t } = useTranslation();
  const label = value.metric === 'cpu_percent' ? t('hostDetail.cpuUsage')
    : value.metric === 'memory_percent' ? t('hostDetail.memoryUsage')
      : Object.hasOwn(opsNetworkMetricLabels, value.metric) ? t(opsNetworkMetricLabels[value.metric][0]) : value.metric;
  const unit = value.unit === 'code' ? '' : value.unit;
  return <span className="ops-evidence-number">{`${label} ${value.value}${unit === '%' ? '%' : unit ? ` ${unit}` : ''}`}</span>;
}

const samplesPerPage = 5;

function PassiveEvidence({ proof }: { proof: OpsPassiveEvidence }) {
  const { t } = useTranslation();
  const [page, setPage] = useState(1);
  const { aggregation, covered, expected } = proof;
  // ANY can carry just the matching samples, not every reporting host.
  const members = Array.isArray(proof.members) ? proof.members : [];
  const start = (page - 1) * samplesPerPage;
  return <>
    <div className="ops-record-meta">
      {aggregation === 'HOST' && <span>{t('monitorRules.HEARTBEAT')}</span>}
      {aggregation === 'ANY' && <span>{t('monitorRules.ANY')}</span>}
      {aggregation === 'AVERAGE' && <span>{t('monitorRules.AVERAGE')}</span>}
      <span>{t('monitorRules.reporting', { covered, expected })}</span>
    </div>
    {!!members.length && <details className="ops-raw" open={members.length === 1}>
      <summary>{t('planRules.hostSamples', { count: members.length })}</summary>
      <ul className="ops-data-points">
        {members.slice(start, start + samplesPerPage).map(member => <li key={member.agentId}>
          <div className="ops-work-toolbar">
            <bdi>{displayId(member.agentId)}</bdi>
            <strong>{Number.isFinite(member.value) ? `${member.value}%` : '—'}</strong>
          </div>
          <small className="ops-record-meta">
            <time>{formatTime(member.sampledAt)}</time>
            <span>{t('approval.targetGeneration', { generation: member.generation })}</span>
            <span>{t('planRules.sampleId', { id: displayId(member.sampleId) })}</span>
          </small>
        </li>)}
      </ul>
      {members.length > samplesPerPage && <Pagination simple size="small" current={page}
        total={members.length} pageSize={samplesPerPage} showSizeChanger={false} onChange={setPage} />}
    </details>}
  </>;
}

function Evidence({ title, value, tone }: { title: string; value: OpsEvidence; tone?: 'trigger' | 'recovery' }) {
  const { t } = useTranslation();
  return <div className="ops-evidence" data-tone={tone}>
    <div className="ops-work-toolbar">
      <span>{title}</span>
      <time className="ops-record-meta" dateTime={value.observedAt}>{formatTime(value.observedAt)}</time>
    </div>
    <Metric value={value} />
    <Typography.Text type="secondary">{t('aiOps.thresholdCondition', {
      comparator: opsComparator(value.comparator), threshold: value.unit === '%' ? `${value.threshold}%` : value.threshold,
      unit: value.unit === 'code' || value.unit === '%' ? '' : value.unit ?? '',
    })}</Typography.Text>
    <small className="ops-record-meta">{t('aiOps.evidenceSource', {
      probeId: value.probeId, probeVersion: value.probeVersion, runId: value.runId,
    })}</small>
    {value.passive && <PassiveEvidence key={value.runId} proof={value.passive} />}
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
const eventFilters = [undefined, 'FIRING', 'RECOVERED', 'RETIRED'];

function IncidentDetail({ id, planLink, hostLabel, targetLabel }: {
  id: number; planLink: (planId: number) => string | undefined;
  hostLabel: (id: string, generation?: number | null) => string;
  targetLabel: (incident: OpsIncident) => string | undefined;
}) {
  const { t } = useTranslation();
  const load = useCallback(() => getOpsIncident(id), [id]);
  const resource = useOpsResource(load, 15000);
  const incident = resource.data;
  const investigation = incident?.start;
  const available = incident?.availableSessionIds;
  const currentSession = incident?.sessionId;
  const previousSession = incident?.previousSessionId;
  const canOpenSession = currentSession && (available?.includes(currentSession)
    ?? (investigation === undefined || (investigation?.sessionId === currentSession && !!investigation.runId)));
  const subscribed = incident?.subscriptionId != null;
  const loadRepair = useCallback(() => getOpsRepairDetail(id), [id]);
  const repair = useOpsResource(loadRepair, 15000, !!incident && !subscribed);
  const [revoking, setRevoking] = useState<number>();
  const [error, setError] = useState('');
  const triggerProbeId = incident?.trigger?.probeId;
  const loadProbe = useCallback(() => getMonitorPage({ probeId: triggerProbeId, page: 1, size: 1 }), [triggerProbeId]);
  const probes = useOpsResource(loadProbe, undefined, triggerProbeId != null);
  const triggerProbe = !probes.error && probes.data?.items.find(row => row.probe.id === triggerProbeId)?.probe;
  const originalPlanPath = incident && planLink(incident.planId);
  const repairDetail = subscribed ? undefined : repair.data;
  const result = repairDetail?.verification;
  const repairStatus = subscribed ? null : result?.status || incident?.repairStatus;
  const unknown = repairStatus === 'UNKNOWN';
  // A subscription pins the source host for observation, never for execution.
  const executionHost = !subscribed && incident?.hostId && hostLabel(incident.hostId, incident.generation);
  const observer = incident?.observationAgentId || (subscribed && incident?.hostId);
  const observationHost = observer && hostLabel(observer, incident?.observationGeneration ?? (subscribed ? incident?.generation : null));
  const target = incident && targetLabel(incident);
  const executionLink = result?.taskId && <DetailActionLink icon={<PlayCircleOutlined />}
    to={`/task?taskId=${encodeURIComponent(result.taskId)}`}>{t('aiOps.executionTask')}</DetailActionLink>;
  const latest = incident?.latest;
  const showLatest = latest && latest.runId !== incident?.trigger?.runId && latest.runId !== incident?.recovery?.runId;
  const legacyEvidence = subscribed ? undefined : incident?.evidence;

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

  if (!incident && resource.error) return <SharedIncident source={{ incidentRef: `ops:${id}` }} review={{}} />;
  return <>
    {resource.error && <Alert type="error" showIcon title={t('aiOps.incidentUnavailable')}
      action={<Button size="small" onClick={resource.reload}>{t('common.retry')}</Button>} />}
    {error && <Alert type="error" showIcon title={error} />}
    {resource.loading && <Spin />}
    {incident && <>
      <section className="es-detail-section">
        {target && <h3 className="es-detail-heading ops-incident-target">{target}</h3>}
        <div className="es-detail-meta">
          <IncidentStatus status={incident.status} />
          {subscribed && <span>{t('aiOps.investigateOnly')}</span>}
          {repairStatus && <Space size={8}>{t('aiOps.repairStatus')} <IncidentStatus status={repairStatus} /></Space>}
        </div>
        {incident.summary && <Typography.Paragraph>{maskChatSecrets(incident.summary)}</Typography.Paragraph>}
        <dl className="es-detail-facts">
          <div><dt>{t('aiOps.startedAt')}</dt><dd>{formatTime(incident.startedAt)}</dd></div>
          {incident.recoveredAt && <div><dt>{t('aiOps.recoveredAt')}</dt><dd>{formatTime(incident.recoveredAt)}</dd></div>}
          {(investigation !== undefined || available) && <div><dt>{t('aiOps.investigation')}</dt><dd>
            {investigation ? <IncidentStatus status={investigation.status} /> : t('aiOps.notStarted')}
          </dd></div>}
          {!subscribed && (!executionHost || executionHost !== target) && <div><dt>{t('aiOps.executionHost')}</dt>
            <dd>{executionHost || t('aiOps.investigateOnly')}</dd></div>}
          {observationHost && <div><dt>{t('aiOps.observationLocation')}</dt><dd>{observationHost}</dd></div>}
          {repairDetail?.approvalStatus && <div><dt>{t('aiOps.approvalStatus')}</dt><dd><IncidentStatus status={repairDetail.approvalStatus} /></dd></div>}
        </dl>
        {unknown && <Alert type="warning" showIcon title={t('aiOps.unknownHint')} />}
        {investigation?.error && <Alert type="warning" showIcon
          title={operationError(t, { message: investigation.error }, 'aiOps.referenceUnavailable')} />}
        <div className="es-detail-actions ops-incident-actions">
          <EvidenceLayer review={{}}>
            <ReviewButton source={{ incidentRef: `ops:${id}`,
              reviewSessionId: incident.id === id && canOpenSession ? currentSession : undefined }} />
          </EvidenceLayer>
          {unknown && executionLink}
          {originalPlanPath && <DetailActionLink icon={<AimOutlined />} to={originalPlanPath}>{t('aiOps.openPlan')}</DetailActionLink>}
          {triggerProbe && <DetailActionLink icon={<LineChartOutlined />} to={monitorProbePath(triggerProbe.id)}>
            {t('aiOps.openTriggerProbe')}
          </DetailActionLink>}
          {canOpenSession && <DetailActionLink icon={<MessageOutlined />} to={chatSessionPath(currentSession)}>
            {t('aiOps.sourceSession')}
          </DetailActionLink>}
          {!unknown && executionLink}
          {previousSession && (available == null || available.includes(previousSession)) && <DetailActionLink icon={<HistoryOutlined />} to={chatSessionPath(previousSession)}>
            {t('aiOps.previousSession')}
          </DetailActionLink>}
          {repairDetail?.scriptVersion != null && <OpsScriptVersion detailAction version={repairDetail.scriptVersion} />}
        </div>
        {triggerProbeId != null && !triggerProbe && <Typography.Text type="secondary">
          {t(probes.error ? 'monitor.loadFailed' : probes.loading ? 'common.loading' : 'aiOps.triggerProbeUnavailable')}
        </Typography.Text>}
      </section>
      {!subscribed && repair.error && <Alert showIcon type="warning" title={t('aiOps.repairUnavailable')}
        action={<Button size="small" onClick={repair.reload}>{t('common.retry')}</Button>} />}
      {(incident.trigger || incident.recovery || showLatest || legacyEvidence != null) && <section className="es-detail-section">
        <div className="es-detail-section-bar">
          <h4 className="es-detail-section-title">{t('aiOps.evidence')}</h4>
          <HelpTip interactive title={t('aiOps.planView.wakeHint')} ariaLabel={t('header.help')} />
        </div>
        {(incident.trigger || incident.recovery || showLatest) && <div className="ops-evidence-grid">
          {incident.trigger && <Evidence title={t('aiOps.trigger')} value={incident.trigger} tone="trigger" />}
          {showLatest && <Evidence title={t('aiOps.latestEvidence')} value={latest} />}
          {incident.recovery && <Evidence title={t('aiOps.recoveryEvidence')} value={incident.recovery} tone="recovery" />}
        </div>}
        {legacyEvidence != null && <RawEvidence label={t('aiOps.rawEvidence', { label: t('aiOps.evidence') })} value={legacyEvidence} />}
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
      {!!repairDetail?.authorizations.length && <section className="es-detail-section">
        <h4 className="es-detail-section-title">{t('aiOps.authorization')}</h4>
        <Space orientation="vertical">
          {repairDetail.authorizations.map(item => <Space key={item.id} wrap>
            <IncidentStatus status={item.status} />
            {item.hostId && hostLabel(item.hostId)}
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
  const eventStatus = eventFilters.find(status => status === params.get('eventStatus'));
  const page = positiveId(params.get('eventsPage')) ?? 1;
  const { grid, column, toolbar } = usePagedList<OpsIncident>([
    { key: 'target', label: t('aiOps.observedTarget') }, { key: 'plan', label: t('aiOps.plan') },
    { key: 'event', label: t('aiOps.eventStatus'), options: eventFilters.flatMap(value => value ? [{ value, label: t(`aiOps.status.${value}`) }] : []) },
    { key: 'repair', label: t('aiOps.repairStatus'), options: repairFilters.map(value => ({ value, label: t(`aiOps.status.${value}`) })) },
    { key: 'startedAt', label: t('aiOps.startedAt'), date: true },
  ], () => {
    if (page === 1) return;
    const next = new URLSearchParams(params);
    next.delete('eventsPage');
    setParams(next, { replace: true });
  });
  const load = useCallback(() => listOpsIncidents({ planId, hostId, repairStatus, eventStatus, page, size: opsListPageSize, ...grid }),
    [planId, hostId, repairStatus, eventStatus, page, grid]);
  const items = useOpsResource(load, 15000);
  const counts = items.data?.counts;
  const count = (status?: string) => counts && (status ? counts[status] ?? 0
    : Object.values(counts).reduce((sum, value) => sum + value, 0));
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
      if (key !== 'eventsPage' && key !== 'incident') next.delete('eventsPage');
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
  const hostsById = new Map(hosts.data?.map(host => [host.id, host]));
  const hostLabel = (id: string, generation?: number | null) => {
    const host = hostsById.get(id);
    return displayId(host && (generation == null || generation === host.generation) ? host.hostname || host.ip || id : id);
  };
  const targetLabel = (item: OpsIncident) => {
    const clusterId = item.trigger?.passive?.clusterId;
    if (clusterId != null) return t('aiOps.clusterRef', { id: clusterId });
    if (item.target) return maskChatSecrets(item.target);
    return item.hostId ? hostLabel(item.hostId, item.generation) : undefined;
  };
  const planName = (item: OpsIncident) => plans.data?.find(plan => plan.id === item.planId)?.name ?? `#${item.planId}`;
  const empty = t('aiOps.noIncidents');
  const recordButton = (item: OpsIncident) => {
    const name = targetLabel(item);
    const title = t('aiOps.incidentTitle', { id: item.id });
    return <div className="ops-cell">
      <Button type="text" className="ops-record-title" onClick={() => open(item.id)}
        aria-label={name ? `${title}: ${name}` : title}>
        <span>{name || title}</span><RightOutlined aria-hidden />
      </Button>
      {(name || item.trigger) && <small>
        {name && `#${item.id}`}{name && item.trigger && ' · '}{item.trigger && <Metric value={item.trigger} />}
      </small>}
    </div>;
  };

  return <div className="ops-stack">
    <OpsStats items={[
      { label: t('aiOps.allIncidents') },
      { label: t('aiOps.openIncidents'), tone: 'warning' as const },
      { label: t('aiOps.status.RECOVERED'), tone: 'active' as const },
      { label: t('aiOps.status.RETIRED'), tone: 'neutral' as const },
    ].map((metric, index) => ({ ...metric, value: items.stale ? undefined : count(eventFilters[index]) }))}
      selected={eventFilters.indexOf(eventStatus)} onSelect={index => setFilter('eventStatus', eventFilters[index])} />
    <div className="ops-filter-bar">
      <div className="ops-incident-search">
        {toolbar}
        <Button type="text" icon={<ReloadOutlined aria-hidden />} aria-label={t('common.refresh')}
          title={t('common.refresh')} onClick={items.reload} />
      </div>
      <div className="ops-filter-field">
        <span>{t('aiOps.plan')}</span>
        <Select allowClear showSearch={{ optionFilterProp: 'label' }} aria-label={t('aiOps.filterPlan')} placeholder={t('aiOps.allPlans')}
          loading={plans.loading} value={planId} onChange={id => setFilter('planId', id)}
          options={(plans.data ?? []).map(plan => ({ value: plan.id, label: plan.name }))} />
      </div>
      <div className="ops-filter-field">
        <span>{t('aiOps.hosts')}</span>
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
      {filteredPlanPath && <Link to={filteredPlanPath}>{t('aiOps.openPlan')}</Link>}
    </div>
    {items.error && <Alert showIcon type="error" title={t('aiOps.incidentsUnavailable')}
      action={<Button onClick={items.reload}>{t('common.retry')}</Button>} />}
    {mobile ? <OpsCompactList items={items.data?.items ?? []} loading={items.loading}
      empty={empty} itemKey={item => item.id} renderItem={item => <article className="ops-record">
        <div className="ops-record-main">{recordButton(item)}<IncidentStatus status={item.status} /></div>
        <div className="ops-record-meta">
          <span>{planName(item)}</span>
          <time dateTime={item.startedAt}>{formatTime(item.startedAt)}</time>
        </div>
        {item.subscriptionId != null ? <div className="ops-record-meta">{t('aiOps.investigateOnly')}</div>
          : item.repairStatus && <div className="ops-record-meta">{t('aiOps.repairStatus')}
          <IncidentStatus status={item.repairStatus} /></div>}
      </article>} /> : <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
      <Table<OpsIncident> rowKey="id" loading={items.loading} dataSource={items.data?.items ?? []} tableLayout="fixed"
        locale={{ emptyText: empty }} pagination={false} columns={[
          { ...column('target'), render: (_, item) => recordButton(item) },
          { ...column('plan'), render: (_, item) => planName(item) },
          { ...column('event'), width: '15%', render: (_, item) => <IncidentStatus status={item.status} /> },
          { ...column('repair'), width: '16%', render: (_, item) => item.subscriptionId != null
            ? t('aiOps.investigateOnly') : item.repairStatus ? <IncidentStatus status={item.repairStatus} /> : '—' },
          { ...column('startedAt'), render: (_, item) =>
            <time className="ops-record-meta" dateTime={item.startedAt}>{formatTime(item.startedAt)}</time>, width: 184 },
        ]} />
    </Card>}
    <Pagination className="ops-record-pagination" simple={mobile} hideOnSinglePage showSizeChanger={false}
      current={items.data?.page ?? page} pageSize={opsListPageSize} total={count(eventStatus) ?? 0}
      onChange={next => setFilter('eventsPage', next > 1 ? next : undefined)} />
    <DetailDrawer open={incidentId != null} onClose={close}
      title={t('aiOps.incidentTitle', { id: incidentId })}>
      {incidentId != null && <IncidentDetail key={incidentId} id={incidentId} planLink={planLink}
        hostLabel={hostLabel} targetLabel={targetLabel} />}
    </DetailDrawer>
  </div>;
}
