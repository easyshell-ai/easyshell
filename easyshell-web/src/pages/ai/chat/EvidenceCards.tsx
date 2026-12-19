import { useCallback, useContext, useEffect, useId, useLayoutEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { BookOutlined, DownOutlined, FileSearchOutlined, RightOutlined, WarningOutlined } from '@ant-design/icons';
import { Button } from 'antd';
import {
  evidenceHostCandidates, expiredBlock, getChatEvidence, getSiteRecord, hasOperationBinding, isEvidenceHost,
  readableBlock, readableSiteRecord, scanEvidencePath, siteRecordDomain,
  type ActionEvidence, type BlockReference, type EvidenceItem, type EvidenceLocator, type KnowledgeEvidence,
  type OperationBinding, type SiteQueryResult, type SiteRecord, type ToolTrace,
} from '../../../api/chatEvidence';
import { getSessionEpoch } from '../../../api/request';
import { readFailure } from '../../../api/readFailure';
import DetailDrawer from '../../../components/common/DetailDrawer';
import { useVerifiedSession } from '../../../contexts/verifiedSession';
import { evidenceLabels, useEvidenceLabels } from '../../../i18n/chatEvidence';
import cardReads from '../../../i18n/chatCardReads.json';
import { normalizeLanguage } from '../../../i18n/localeResources';
import { queryLabels, siteBasisLabel, siteDomainLabel } from '../../../locales/siteDomains';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { occurrenceInstant, viewerZone, zoneTime } from '../../../utils/timeZone';
import { explain as explainConnectorFailure, useConnectorLabels } from '../../knowledge/connectors/labels';
import { OpenEvidence, useEvidenceRead } from './evidenceSource';
import { ReadOnlyEvidence } from './evidenceAccess';
import InvestigationReceipt, { type InvestigationProgress } from './InvestigationReceipt';
import BusinessDraftCard from './BusinessDraftCard';
import './chat-evidence.css';

export function EvidenceError({ retry, stale }: { retry: () => void; stale?: boolean }) {
  const { t } = useTranslation();
  const labels = useEvidenceLabels();
  return <div className="chat-evidence-warning" role="alert">
    <WarningOutlined aria-hidden /> {stale ? labels.stale : labels.unavailable}
    <Button size="small" onClick={retry}>{t('common.retry')}</Button>
  </div>;
}

function RecordTime({ value, zone }: { value?: string | null; zone: string }) {
  const labels = useEvidenceLabels();
  const instant = typeof value === 'string' && occurrenceInstant(value);
  return instant ? <time dateTime={instant}>{zoneTime(instant, zone)}</time> : <>{labels.unknown}</>;
}

function Status({ value }: { value?: string | null }) {
  const { t } = useTranslation();
  const labels = useEvidenceLabels();
  return typeof value === 'string' && /^[A-Z_]+$/.test(value)
    ? <span>{t(`aiOps.status.${value}`, { defaultValue: value })}</span> : <>{labels.unknown}</>;
}

function code(value: unknown) {
  return typeof value === 'string' && /^[A-Z][A-Z0-9_]{0,63}$/.test(value) ? value : undefined;
}

const statusKeys: Record<string, string> = {
  ENABLED: 'common.enabled', DISABLED: 'common.disabled', DELETED: 'common.deleted',
  RUNNING: 'status.task.running', PENDING: 'status.task.pending', SUCCESS: 'common.success', FAILED: 'status.task.failed',
  APPROVED: 'status.approval.approved', REJECTED: 'status.approval.rejected', EXPIRED: 'status.task.expired',
  COMPLETED: 'workspace.runStatus.COMPLETED', CANCELLED: 'status.task.cancelled', TIMEOUT: 'status.task.timeout',
  HEALTHY: 'monitor.status.HEALTHY', UNHEALTHY: 'monitor.status.UNHEALTHY', PAUSED: 'ruleCluster.status.PAUSED',
};

function useActivityStatus(domain?: string) {
  const { t, i18n } = useTranslation();
  const locale = normalizeLanguage(i18n?.resolvedLanguage || i18n?.language);
  const { states } = queryLabels[locale];
  return (value: unknown) => {
    const status = code(value);
    if (!status) return undefined;
    if (domain === 'MONITOR_METRIC' && status === 'UNAVAILABLE') return evidenceLabels[locale].metricUnavailable;
    if (Object.hasOwn(states, status)) return states[status as keyof typeof states];
    if (status === 'UNKNOWN') return t('common.unknown');
    const key = domain === 'HOST' ? `status.host.${status.toLowerCase()}`
      : domain === 'SECURITY_SCAN' ? `security.scanStatus.${status}`
        : domain === 'SECURITY_FINDING' ? `security.disposition.${status}`
          : domain === 'SCHEDULE_OCCURRENCE' ? `security.occurrenceState.${status}` : statusKeys[status];
    return key && i18n?.exists?.(key) ? t(key) : status;
  };
}

function label(value: unknown) {
  return typeof value === 'string' && value.trim() && value.length <= 320 ? maskChatSecrets(value) : undefined;
}

function positive(value: unknown): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value > 0;
}

function countText(count?: number | null, minimum?: number | null) {
  if (count === 0 || positive(count)) return String(count);
  if (minimum === 0 || positive(minimum)) return `≥ ${minimum}`;
}

function RepairHistory({ record, zone }: { record: SiteRecord; zone: string }) {
  const { t } = useTranslation();
  const labels = useEvidenceLabels();
  const [more, setMore] = useState(false);
  const load = useCallback((signal: AbortSignal) => getSiteRecord(record.ref, signal, record.nextRef),
    [record.ref, record.nextRef]);
  const { data, error, reload } = useEvidenceRead(load, more);
  return <>
    {Array.isArray(record.repairAttempts) && record.repairAttempts.map((attempt, index) =>
      !Number.isSafeInteger(attempt?.id) ? <span key={`missing-${index}`}>{labels.unavailable}</span>
      : <details key={attempt.id} className="es-detail-entry">
      <summary>
        <span className="es-detail-entry-label">
          <b>#{attempt.id} · <Status value={attempt.status ?? attempt.state} /></b>
          <span><RecordTime value={attempt.createdAt} zone={zone} />
            {typeof attempt.operatedBy === 'string' && ` · ${maskChatSecrets(attempt.operatedBy)}`}</span>
        </span>
        <RightOutlined className="es-detail-entry-arrow" aria-hidden />
      </summary>
      <dl className="es-detail-entry-body es-detail-facts">
        <div><dt>{t('aiOps.approvalStatus')}</dt><dd><Status value={attempt.approvalStatus} />
          {typeof attempt.decidedBy === 'string' && ` · ${maskChatSecrets(attempt.decidedBy)}`}</dd></div>
        <div><dt>{t('aiOps.receiptTime')}</dt><dd><RecordTime value={attempt.receiptAt} zone={zone} /></dd></div>
        <div><dt>{t('aiOps.verification')}</dt><dd><RecordTime value={attempt.verifiedAt} zone={zone} /></dd></div>
      </dl>
    </details>)}
    {record.nextRef && (!more ? <Button onClick={() => setMore(true)}>{labels.continue}</Button>
      : error || data?.nextRef === record.nextRef ? <EvidenceError retry={reload} />
        : !data ? <span role="status">{t('common.loading')}</span> : <RepairHistory record={data} zone={zone} />)}
  </>;
}

export function RecordFacts({ record, zone = viewerZone() }: { record: SiteRecord; zone?: string }) {
  const { t } = useTranslation();
  const labels = useEvidenceLabels();
  return <section className="es-detail-panel chat-evidence-record">
    <h3 className="es-detail-heading">{typeof record.title === 'string' && maskChatSecrets(record.title)}</h3>
    <div className="es-detail-meta">{t('aiOps.incidentTitle', { id: record.ref.slice(4) })} · {zone}
      {record.asOf && <span>{labels.asOf} <RecordTime value={record.asOf} zone={zone} /></span>}
    </div>
    {record.coverage === 'PARTIAL' && <div className="chat-evidence-warning"><WarningOutlined aria-hidden /> {labels.partial}</div>}
    <dl className="es-detail-facts">
      <div><dt>{t('aiOps.eventStatus')}</dt><dd><Status value={record.status} /></dd></div>
      <div><dt>{t('aiOps.investigation')}</dt><dd><Status value={record.investigationStatus} /></dd></div>
      <div><dt>{t('aiOps.startedAt')}</dt><dd><RecordTime value={record.startedAt} zone={zone} /></dd></div>
      <div><dt>{t('aiOps.recoveredAt')}</dt><dd><RecordTime value={record.recoveredAt} zone={zone} /></dd></div>
      <div><dt>{labels.attempts}</dt><dd>{Array.isArray(record.repairAttempts)
        ? `${record.nextRef ? '≥ ' : ''}${record.repairAttempts.length}`
        : Number.isSafeInteger(record.repairAttempts) ? record.repairAttempts : labels.unknown}</dd></div>
    </dl>
    <RepairHistory record={record} zone={zone} />
  </section>;
}

// Only the revalidated record identity can determine a destination, never a title or URL from evidence.
function activityPath(ref: string) {
  const [prefix, id] = ref.split(':');
  if (prefix === 'security_scan') return scanEvidencePath(id);
  if (prefix === 'workflow_run' && /^[\w-][\w.-]{0,127}$/.test(id)) return `/workflow/run/${encodeURIComponent(id)}`;
  if (!/^[1-9]\d*$/.test(id) || !positive(Number(id))) return undefined;
  if (prefix === 'ops_plan') return `/ai/ops/plans/${id}`;
  if (prefix === 'cluster') return `/cluster/${id}`;
}

function ActivityFacts({ record, zone }: { record: SiteRecord; zone: string }) {
  const { t, i18n } = useTranslation();
  const labels = useEvidenceLabels();
  const domain = siteRecordDomain(record.ref);
  const status = useActivityStatus(domain);
  const scan = domain === 'SECURITY_SCAN';
  const cluster = domain === 'CLUSTER';
  const version = positive(record.version) || (domain === 'SOFTWARE' && typeof record.version === 'string'
    && /^[vV]?\d{1,6}(?:\.\d{1,6}){0,2}$/.test(record.version)) ? record.version : undefined;
  const operator = label(record.operatedBy) ?? (positive(record.operatedBy) ? `#${record.operatedBy}`
    : positive(record.operatedById) ? `#${record.operatedById}` : undefined);
  const targets = cluster ? record.currentMembers : record.targets;
  const href = activityPath(record.ref);
  return <section className="es-detail-panel chat-evidence-record">
    <h3 className="es-detail-heading"><bdi>{label(record.title) || maskChatSecrets(record.ref)}</bdi></h3>
    <div className="es-detail-meta">
      <span>{siteDomainLabel(domain, i18n?.resolvedLanguage || i18n?.language)}</span>
      {record.asOf && <span>{labels.asOf} <RecordTime value={record.asOf} zone={zone} /> {zone}</span>}
    </div>
    {record.coverage === 'PARTIAL' && <div className="chat-evidence-warning"><WarningOutlined aria-hidden /> {labels.partial}</div>}
    <dl className="es-detail-facts">
      <div><dt>{labels.status}</dt><dd>{status(record.status) ?? labels.unknown}</dd></div>
      {operator && <div><dt>{labels.operator}</dt><dd><bdi>{operator}</bdi></dd></div>}
      {version !== undefined && <div><dt>{labels.version}</dt><dd>{version}</dd></div>}
      {positive(record.planId) && <div><dt>{labels.plan}</dt><dd>#{record.planId}</dd></div>}
      {positive(record.probeId) && <div><dt>{labels.probe}</dt><dd>#{record.probeId}</dd></div>}
      {(record.startedAt || (scan && record.admittedAt)) && <div><dt>{scan ? labels.admitted : labels.recordTime}</dt>
        <dd><RecordTime value={scan ? record.admittedAt ?? record.startedAt : record.startedAt} zone={zone} /></dd></div>}
      {record.executionStartedAt && <div><dt>{labels.execution}</dt><dd><RecordTime value={record.executionStartedAt} zone={zone} /></dd></div>}
      {record.finishedAt && <div><dt>{labels.finished}</dt><dd><RecordTime value={record.finishedAt} zone={zone} /></dd></div>}
      {label(record.hostId) && <div><dt>{labels.host}</dt><dd><bdi>{label(record.hostId)}</bdi></dd></div>}
      {record.generation !== undefined && <div><dt>{labels.generation}</dt><dd>{positive(record.generation) ? record.generation : labels.unknown}</dd></div>}
      {code(record.targetType) && <div><dt>{labels.targetType}</dt><dd>{code(record.targetType)}</dd></div>}
      {code(record.targetScope) && <div><dt>{labels.targetScope}</dt><dd>{code(record.targetScope)}</dd></div>}
      {record.targetCount !== undefined && <div><dt>{labels.targets}</dt><dd>{countText(record.targetCount) ?? labels.unknown}</dd></div>}
      {cluster && record.memberCount !== undefined && <div><dt>{t('classification.members')}</dt><dd>{countText(record.memberCount) ?? labels.unknown}</dd></div>}
      {scan && (record.targetsWithSuccessfulReceipt !== undefined || record.minimumTargetsWithSuccessfulReceipt !== undefined) &&
        <div><dt>{labels.receipts}</dt><dd>{countText(record.targetsWithSuccessfulReceipt, record.minimumTargetsWithSuccessfulReceipt) ?? labels.unknown}</dd></div>}
    </dl>
    {Array.isArray(targets) && targets.length > 0 && <section className="es-detail-section">
      <h4 className="es-detail-section-title">{cluster ? t('classification.members') : labels.targetScope}</h4>
      <ul className="chat-evidence-targets">
        {targets.map((target, index) => <li key={index}>
          <bdi>{label(target?.hostId) ?? labels.unknown}</bdi>
          <span>{labels.generation}: {positive(target?.generation) ? target.generation : labels.unknown}</span>
          {!cluster && <span>{status(record.targets?.[index]?.state ?? record.targets?.[index]?.status)}</span>}
        </li>)}
      </ul>
    </section>}
    {href && <div className="es-detail-actions"><a className="es-detail-action" href={href}>
      {labels.viewRecord}<RightOutlined aria-hidden />
    </a></div>}
  </section>;
}

type ActivitySelection = { ref: string; zone: string };
type OpenActivity = (selection: ActivitySelection, trigger: HTMLElement) => void;

function ActivityReader({ selection }: { selection: ActivitySelection }) {
  const { t } = useTranslation();
  const load = useCallback((signal: AbortSignal) => getSiteRecord(selection.ref, signal), [selection.ref]);
  const { data, loading, reload } = useEvidenceRead(load);
  if (loading) return <span role="status">{t('common.loading')}</span>;
  if (!data) return <EvidenceError retry={reload} />;
  return <ActivityFacts record={data} zone={selection.zone} />;
}

function ScopeContrast({ binding, host, generation, siteWide }: {
  binding: OperationBinding; host?: string; generation?: number | null; siteWide?: boolean;
}) {
  const labels = useEvidenceLabels();
  const { operationTargets, operationTargetCount } = binding;
  const remaining = operationTargetCount - operationTargets.length;
  const identity = (id: string, hostGeneration?: number | null) => <>
    <bdi>{maskChatSecrets(id)}</bdi>{positive(hostGeneration) && ` (${labels.generation} ${hostGeneration})`}
  </>;
  return <>
    <dl className="chat-evidence-scope">
      <div><dt>{labels.scope}</dt><dd>{host ? identity(host, generation)
        : siteWide ? labels.site : labels.unknown}</dd></div>
      <div><dt>{labels.operationTargets}</dt><dd>
        {operationTargets.map((target, index) => <span key={target.hostId}>
          {index > 0 && ', '}{identity(target.hostId, target.generation)}
        </span>)}
        {remaining > 0 && ` +${remaining}`}
      </dd></div>
    </dl>
    <span className="chat-evidence-meta">{labels.bindingNote}</span>
  </>;
}

function RecordLink({ record, zone = viewerZone(), domain, onActivity, detail = false }: {
  record: SiteRecord | null; zone?: string; domain?: string; onActivity: OpenActivity; detail?: boolean;
}) {
  const { t } = useTranslation();
  const labels = useEvidenceLabels();
  const open = useContext(OpenEvidence);
  const reader = siteRecordDomain(record?.ref);
  const status = useActivityStatus(reader);
  if (!record || !reader || (domain != null && domain !== reader)
    || !readableSiteRecord(record, reader, detail)) return <span>{labels.unavailable}</span>;
  const incident = reader === 'OPS_INCIDENT';
  const title = label(record.title) || (incident ? t('aiOps.incidentTitle', { id: record.ref.slice(4) }) : maskChatSecrets(record.ref));
  const binding = detail && hasOperationBinding(record) ? record : undefined;
  const host = isEvidenceHost(record.hostId) ? record.hostId : undefined;
  const link = <button type="button" className="chat-evidence-link" aria-haspopup="dialog"
    onClick={event => incident ? open?.({ incidentRef: record.ref, zone }, event.currentTarget)
      : onActivity({ ref: record.ref, zone }, event.currentTarget)}>
    <span>
      <bdi>{title}</bdi>
      <small>
        {incident ? <Status value={record.status} /> : status(record.status) ?? labels.unknown}
        {detail && record.coverage === 'PARTIAL' && ` · ${labels.partial}`}
        {record.startedAt && <> · <RecordTime value={record.startedAt} zone={zone} /></>}
        {(!binding || !host) && positive(record.generation) && <> · {labels.generation}: {record.generation}</>}
      </small>
    </span>
    <RightOutlined aria-hidden />
  </button>;
  return binding ? <>
    <ScopeContrast binding={binding} host={host} generation={record.generation} />
    {link}
  </> : link;
}

function connectorLabel({ connectorName, connectorId, blockRef }: BlockReference) {
  if (!connectorId || typeof connectorName !== 'string' || connectorName.length > 80
    || /[\p{Cc}\p{Cf}\p{Zl}\p{Zp}<>]|:\/\//u.test(connectorName)) return undefined;
  const name = connectorName.trim();
  if (!name || name.includes(connectorId) || name === connectorId.split(':')[0] || name === blockRef
    || maskChatSecrets(name) !== name) return undefined;
  return name;
}

function externalFailure(value: Pick<KnowledgeEvidence, 'reason' | 'sources' | 'status'>) {
  const source = Array.isArray(value.sources)
    ? value.sources.find(item => item?.source === 'external') : undefined;
  return [value.reason, source?.reason, value.status].find(reason =>
    typeof reason === 'string' && reason.startsWith('EXTERNAL_'));
}

// Only approved search failures get a localized explanation. Never echo provider details.
const publicFailures = new Set([
  'EXTERNAL_TIMEOUT', 'EXTERNAL_RATE_LIMITED', 'EXTERNAL_AUTH_FAILED', 'EXTERNAL_FORBIDDEN',
  'EXTERNAL_INVALID_RESPONSE', 'EXTERNAL_UNSUPPORTED_ENCODING', 'EXTERNAL_RESPONSE_TOO_LARGE',
]);

function KnowledgeWarning({ text, reason }: { text: string; reason?: string }) {
  const connectors = useConnectorLabels();
  return <div className="chat-evidence-warning">
    <WarningOutlined aria-hidden />
    <span>{text}{reason && publicFailures.has(reason) &&
      <span className="chat-evidence-meta">{explainConnectorFailure(connectors, reason)}</span>}</span>
  </div>;
}

function BlockLink({ block }: { block: BlockReference | null }) {
  const labels = useEvidenceLabels();
  const open = useContext(OpenEvidence);
  if (block && expiredBlock(block)) return <span>{labels.stale}</span>;
  const reason = block && externalFailure(block);
  if (reason) return <KnowledgeWarning text={labels.externalUnavailable} reason={reason} />;
  if (!readableBlock(block)) return <span>{labels.unavailable}</span>;
  const name = connectorLabel(block);
  const title = label(block.title) ?? name;
  const source = block.connectorId ? title && labels.cachedExternal : label(block.source);
  return <button type="button" className="chat-evidence-link" aria-haspopup="dialog"
    onClick={event => open?.({ block }, event.currentTarget)}>
    <BookOutlined aria-hidden />
    <span>
      <bdi>{title ?? (block.connectorId ? labels.cachedExternal : labels.unknown)}</bdi>
      <small>{source && `${source} · `}{name && name !== title && <><bdi>{name}</bdi> · </>}
        {labels.version} {maskChatSecrets(String(block.revision))}
        {block.complete === false && ` · ${labels.excerpt}`}</small>
    </span>
    <RightOutlined aria-hidden />
  </button>;
}

const incidentCounts = {
  total: 'total',
  started: 'started',
  recoveredInPeriodAmongStarted: 'newRecovered',
  recoveredInPeriod: 'recovered',
  affectedInPeriod: 'affected',
  crossDayAffected: 'crossDay',
  openAtPeriodEnd: 'openEnd',
  initialInvestigationFailedAsOf: 'failed',
  initialInvestigationInterruptedAsOf: 'interrupted',
  repairAttemptsInPeriod: 'periodAttempts',
  linkedRepairAttemptsAsOf: 'attempts',
  linkedTasksAsOf: 'tasks',
  verifiedIncidentsAsOf: 'verified',
} as const;

function ScopeFilters({ query, showHost }: { query: SiteQueryResult; showHost: boolean }) {
  const labels = useEvidenceLabels();
  const status = useActivityStatus(query.domain);
  const filters = [
    [labels.host, showHost && isEvidenceHost(query.host, 128) ? query.host : undefined],
    [labels.generation, showHost && positive(query.generation) ? query.generation : undefined],
    [labels.plan, positive(query.planId) ? `#${query.planId}` : undefined],
    [labels.probe, positive(query.probeId) ? `#${query.probeId}` : undefined],
    [labels.operator, query.operatorFilter === 'ME' ? labels.author : positive(query.operatorId) ? `#${query.operatorId}` : undefined],
    [labels.status, status(query.statusFilter)],
  ];
  return <dl className="chat-evidence-scope">
    {filters.map(([key, value]) => value != null &&
      <div key={key}><dt>{key}</dt><dd><bdi>{value}</bdi></dd></div>)}
  </dl>;
}

function HostClarification({ query }: { query: SiteQueryResult }) {
  const labels = useEvidenceLabels();
  const id = useId();
  const candidates = evidenceHostCandidates(query);
  if (!candidates) return null;
  return <>
    <span id={id}>{labels.hostCandidates}</span>
    <ul className="chat-evidence-targets" aria-labelledby={id}>
      {candidates.map(host => <li key={host.id}>
        <bdi>{host.id}</bdi>
        <span>{labels.generation}: {host.generation}</span>
      </li>)}
    </ul>
  </>;
}

function SiteCard({ query, onActivity }: { query: SiteQueryResult; onActivity: OpenActivity }) {
  const { t, i18n } = useTranslation();
  const labels = useEvidenceLabels();
  const language = i18n?.resolvedLanguage || i18n?.language;
  const zone = typeof query.zone === 'string' && query.zone ? query.zone : viewerZone();
  const incident = query.domain === 'OPS_INCIDENT';
  const current = query.basis === 'CURRENT' || query.periodKind === 'CURRENT';
  const domain = incident ? t('aiOps.incidents') : siteDomainLabel(query.domain, language);
  const basis = !current && query.basis === 'STARTED_IN_PERIOD' ? (incident ? labels.started : labels.dated)
    : siteBasisLabel(current ? 'CURRENT' : query.basis, language);
  const ambiguous = query.missing?.total === 'AMBIGUOUS_HOST';
  const unavailable = ambiguous || query.coverage === 'UNAVAILABLE'
    || ['HOST_NOT_RESOLVED', 'QUERY_TIMEOUT'].includes(query.missing?.total ?? '');
  const binding = !unavailable && hasOperationBinding(query) ? query : undefined;
  const siteWide = !unavailable && query.scope === 'SITE' && (query.coverage === 'COMPLETE' || query.coverage === 'PARTIAL')
    && query.host === undefined && query.generation == null && !query.missing?.host && !query.missing?.scope;
  const items = !ambiguous && Array.isArray(query.items) ? query.items : [];
  const partial = ambiguous || query.coverage !== 'COMPLETE' || !Array.isArray(query.items);
  const hasMore = !ambiguous && (query.hasMore === true || !!query.nextCursor);
  const counts = ambiguous ? undefined : query.counts;
  const metrics: Record<string, Exclude<keyof typeof labels, 'reasons'>> = incident ? incidentCounts : { total: 'recordTotal' };
  return <section className="chat-evidence-card">
    {binding ? <>
      <strong>{domain} · {basis}</strong>
      <ScopeContrast binding={binding} host={isEvidenceHost(query.host, 128) ? query.host : undefined}
        generation={query.generation} siteWide={siteWide} />
    </> : <>
      <strong>{labels.scope}</strong>
      <div>{[siteWide && labels.site, domain, basis].filter(Boolean).join(' · ')}</div>
    </>}
    {!ambiguous && <ScopeFilters query={query} showHost={!binding} />}
    <div className="chat-evidence-meta">
      {!current && <div><bdi>[<RecordTime value={query.from} zone={zone} />, <RecordTime value={query.toExclusive} zone={zone} />)</bdi> {zone}</div>}
      <div>{labels.asOf} <RecordTime value={query.asOf} zone={zone} />{current && ` ${zone}`}</div>
    </div>
    {partial && <div className="chat-evidence-warning"><WarningOutlined aria-hidden /> {labels.partial}</div>}
    {ambiguous && <HostClarification query={query} />}
    {counts && <dl className="chat-evidence-counts">
      {Object.entries(metrics).map(([key, label]) => {
        const lower = counts[`${key}AtLeast`];
        if (!Object.hasOwn(counts, key) && lower == null) return null;
        return <div key={key}><dt>{labels[label]}</dt><dd>{countText(counts[key], lower) ?? labels.unknown}</dd></div>;
      })}
    </dl>}
    {items.length ? <ol className="chat-evidence-list">
      {items.map((row, index) => <li key={index}>
        <RecordLink record={row} zone={zone} domain={query.domain} onActivity={onActivity} />
      </li>)}
    </ol> : !partial && !hasMore && <div>{incident ? t('aiOps.noIncidents')
      : counts?.total === 0 ? labels.noRecords : labels.unavailable}</div>}
    {hasMore && <span className="chat-evidence-meta">{labels.more}</span>}
  </section>;
}

function TraceDetails({ trace }: { trace: ToolTrace }) {
  const { i18n } = useTranslation();
  const labels = useEvidenceLabels();
  const locale = normalizeLanguage(i18n?.resolvedLanguage || i18n?.language);
  const metric = (value?: number) => value != null && Number.isSafeInteger(value) && value >= 0
    ? value.toLocaleString(locale) : undefined;
  const elapsed = metric(trace.elapsedMs);
  const bytes = metric(trace.schemaBytes);
  const tools = (names: string[], reasons?: ToolTrace['reasons']) => {
    if (!Array.isArray(names)) return labels.unknown;
    if (!names.length) return labels.none;
    const rows = names.map(name => {
      const reason = reasons && Object.hasOwn(reasons, name) ? reasons[name] : undefined;
      return {
        name: typeof name === 'string' ? maskChatSecrets(name) : labels.unknown,
        reason: typeof reason === 'string' && Object.hasOwn(labels.reasons, reason)
          ? labels.reasons[reason as keyof typeof labels.reasons] : undefined,
      };
    });
    if (!rows.some(row => row.reason)) return rows.map(row => row.name).join(' · ');
    return <ul className="chat-evidence-tools">
      {rows.map(({ name, reason }, index) => <li key={index}>
        <bdi>{name}</bdi>{reason && <span className="chat-evidence-meta">{reason}</span>}
      </li>)}
    </ul>;
  };
  return <>
    {(elapsed || bytes) && <dl className="chat-evidence-metrics">
      {elapsed && <div><dt>{labels.inference}</dt><dd>{elapsed}</dd></div>}
      {bytes && <div><dt>{labels.schemas}</dt><dd>{bytes}</dd></div>}
    </dl>}
    <dl>
      <dt>{labels.provided}</dt><dd>{tools(trace.provided, trace.reasons)}</dd>
      <dt>{labels.called}</dt><dd>{tools(trace.called)}
        {Array.isArray(trace.called) && trace.called.length > 0 && <span className="chat-evidence-meta">{labels.requestNote}</span>}
      </dd>
    </dl>
  </>;
}

function TraceCard({ trace }: { trace: ToolTrace }) {
  const labels = useEvidenceLabels();
  const [expanded, setExpanded] = useState(false);
  return <details className="chat-evidence-trace" onToggle={event => setExpanded(event.currentTarget.open)}>
    <summary>{labels.step} {Number.isSafeInteger(trace.iteration) ? trace.iteration : '—'}
      {Array.isArray(trace.called) && ` · ${labels.called}: ${trace.called.length}`}</summary>
    {expanded && <TraceDetails trace={trace} />}
  </details>;
}

function knowledgeWarning(value: KnowledgeEvidence, labels: ReturnType<typeof useEvidenceLabels>) {
  if (expiredBlock(value)) return { text: labels.stale };
  const reason = externalFailure(value);
  if (reason) return { text: labels.externalUnavailable, reason };
  if (value.coverage === 'UNAVAILABLE' || value.status === 'UNAVAILABLE') return { text: labels.unavailable };
  if (!Array.isArray(value.items) || (value.coverage && value.coverage !== 'COMPLETE')) return { text: labels.partial };
}

type ReceiptUpdates = {
  current?: ReadonlyMap<ActionEvidence, InvestigationProgress>;
  update: (action: ActionEvidence, progress: InvestigationProgress) => void;
};

function EvidenceCard({ item, onActivity, receipts }: {
  item: EvidenceItem | null; onActivity: OpenActivity; receipts: ReceiptUpdates;
}) {
  const { i18n } = useTranslation();
  const labels = useEvidenceLabels();
  if (!item?.value || typeof item.value !== 'object') return <span>{labels.unavailable}</span>;
  switch (item.kind) {
    case 'ACTION': return <InvestigationReceipt key={item.value.ref} value={item.value}
      progress={receipts.current?.get(item.value)} onProgress={next => receipts.update(item.value, next)} />;
    case 'SITE': return <SiteCard query={item.value} onActivity={onActivity} />;
    case 'DETAIL': {
      const domain = siteRecordDomain(item.value.ref);
      return <section className="chat-evidence-card">
        <strong>{labels.read}{domain && ` · ${siteDomainLabel(domain, i18n?.resolvedLanguage || i18n?.language)}`}</strong>
        <RecordLink record={item.value} detail onActivity={onActivity} />
      </section>;
    }
    case 'KNOWLEDGE': {
      const { items } = item.value;
      const warning = knowledgeWarning(item.value, labels);
      return <section className="chat-evidence-card">
        <strong>{labels.matches}</strong>
        {warning && <KnowledgeWarning {...warning} />}
        {Array.isArray(items) && items.map((block, index) => <BlockLink key={index} block={block} />)}
        {!warning && !items?.length && <span>{labels.noMatches}</span>}
      </section>;
    }
    case 'BLOCK': return <section className="chat-evidence-card">
      <strong>{labels.read}</strong>
      <BlockLink block={item.value} />
    </section>;
    case 'TRACE': return <TraceCard trace={item.value} />;
    default: return <span>{labels.unavailable}</span>;
  }
}

function ExpandedEvidence({ items, receipts }: { items: (EvidenceItem | null)[]; receipts: ReceiptUpdates }) {
  const labels = useEvidenceLabels();
  const [selection, setSelection] = useState<ActivitySelection>();
  const opener = useRef<HTMLElement | null>(null);
  const open: OpenActivity = (next, trigger) => {
    opener.current = trigger;
    setSelection(next);
  };
  useEffect(() => {
    if (selection) return;
    // An interrupted opening motion can skip the drawer's normal focus return.
    if (opener.current?.isConnected && document.activeElement === document.body) opener.current.focus({ preventScroll: true });
    opener.current = null;
  }, [selection]);
  return <>
    {items.map((item, index) => <EvidenceCard key={index} item={item} onActivity={open} receipts={receipts} />)}
    <DetailDrawer open={!!selection} title={labels.sources} onClose={() => setSelection(undefined)}>
      {selection && <ActivityReader selection={selection} />}
    </DetailDrawer>
  </>;
}

type EvidenceProps = EvidenceLocator & {
  sessionId: string;
  latest?: boolean;
  /** Inherited messages, review drawers and live previews never own an editable form. */
  readOnly?: boolean;
  /** A persisted question can have an admission receipt even if no answer was saved. */
  actionsOnly?: boolean;
  onExpand?: () => void;
};

export default function EvidenceCards({ sessionId, messageId, runId, latest, actionsOnly, readOnly, onExpand }: EvidenceProps) {
  const { t, i18n } = useTranslation();
  const labels = useEvidenceLabels();
  const copy = cardReads[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
  const scanStatus = useActivityStatus('SECURITY_SCAN');
  const id = useId();
  const [expanded, setExpanded] = useState(false);
  const actor = useVerifiedSession();
  const [epoch] = useState(getSessionEpoch);
  const sameEpoch = epoch === getSessionEpoch();
  const access = useContext(ReadOnlyEvidence);
  const passive = access === true || !!readOnly;
  const owner = !passive && !actionsOnly && sessionId && (positive(messageId) || runId) ? actor?.userId : undefined;
  const viewer = useRef(owner);
  useLayoutEffect(() => { viewer.current = access === 'checking' ? undefined : owner; }, [access, owner]);
  const sameOwner = useCallback(() => !!owner && viewer.current === owner, [owner]);
  const load = useCallback(async (signal: AbortSignal) => {
    const items = await getChatEvidence(sessionId, messageId != null ? { messageId } : { runId: runId! }, signal, actionsOnly);
    if (items.length && items.every(item => item == null)) throw new Error('Invalid evidence cards');
    const visible = owner ? items : items.filter(item => item?.kind !== 'FORM');
    const cards: (EvidenceItem | null)[] = passive ? visible.map(item => item?.kind === 'ACTION'
      ? { ...item, value: { ...item.value, canStop: false } } : item) : visible;
    return { cards, empty: items.length === 0 };
  }, [messageId, runId, sessionId, actionsOnly, owner, passive]);
  // Check older replies as they enter the viewport instead of probing the whole transcript.
  const row = useRef<HTMLDivElement>(null);
  const [seen, setSeen] = useState(() => !!owner && !!latest);
  useEffect(() => {
    if (!owner || !messageId || latest || seen || !row.current || typeof IntersectionObserver === 'undefined') return;
    const observer = new IntersectionObserver(([entry]) => {
      if (entry.isIntersecting) setSeen(true);
    });
    observer.observe(row.current);
    return () => observer.disconnect();
  }, [owner, messageId, latest, seen]);
  // Each response creates fresh ACTION objects. Never carry progress or stop state by scan ID alone.
  const [receipts, setReceipts] = useState<{
    load: typeof load; epoch: number; byAction: ReadonlyMap<ActionEvidence, InvestigationProgress>;
  }>();
  const current = receipts?.load === load && receipts.epoch === getSessionEpoch() ? receipts.byAction : undefined;
  // Keep the same evidence response on reopen. The live reader still unmounts on collapse.
  const enabled = sameEpoch && (expanded || !!latest || !!actionsOnly || !!current || (!!owner && seen));
  const { data, loading, error, cause, reload } = useEvidenceRead(load, enabled,
    result => result.cards.some(item => item?.kind === 'FORM'));
  const update = (action: ActionEvidence, progress: InvestigationProgress) => {
    if (progress.ref !== action.ref || progress.epoch !== getSessionEpoch()) return;
    setReceipts(previous => {
      const entries = previous?.load === load && previous.epoch === progress.epoch ? previous.byAction : undefined;
      return { load, epoch: progress.epoch, byAction: new Map(entries).set(action, progress) };
    });
  };
  if (!sameEpoch || (actionsOnly && !data?.cards.length && !error)) return null;
  const summaries = data?.cards.flatMap(item => {
    if (item?.kind === 'ACTION') {
      const { domain, ref } = item.value;
      const { status, coverage } = current?.get(item.value) ?? item.value;
      const name = siteDomainLabel(domain, i18n?.resolvedLanguage || i18n?.language);
      const summary = [`${name}${ref ? ` #${ref.slice('security_scan:'.length)}` : ''}: ${scanStatus(status)}`];
      if (coverage === 'PARTIAL') summary.push(labels.partial);
      return summary;
    }
    if (item?.kind === 'SITE' && item.value) {
      const { domain, basis, counts, coverage, items } = item.value;
      const incident = domain === 'OPS_INCIDENT';
      const started = incident && basis === 'STARTED_IN_PERIOD';
      const key = started ? 'started' : 'total';
      const count = countText(counts?.[key], counts?.[`${key}AtLeast`]);
      const name = incident ? (started ? labels.started : labels.total) : siteDomainLabel(domain, i18n?.resolvedLanguage || i18n?.language);
      if (item.value.missing?.total === 'AMBIGUOUS_HOST') return [name, labels.partial];
      const summary = count ? [`${name}: ${count}`] : [name];
      if (coverage !== 'COMPLETE' || !Array.isArray(items)) summary.push(labels.partial);
      return summary;
    }
    if (item?.kind === 'KNOWLEDGE' && item.value) {
      const warning = knowledgeWarning(item.value, labels);
      return [`${labels.matches}: ${warning?.text ?? item.value.items?.length}`];
    }
    return [];
  });
  const sources = data?.cards.filter(item => item?.kind !== 'FORM');
  const forms = data?.cards.filter(item => item?.kind === 'FORM');
  const failure = enabled && error && readFailure(cause);
  return <div className="chat-evidence" ref={row} inert={access === 'checking'}>
    {access !== 'checking' && owner && actor && forms?.map(({ value }) =>
      <BusinessDraftCard key={`${actor.epoch}:${owner}:${value.id}`} draft={value} actor={actor}
        sameOwner={sameOwner} onInteract={onExpand} />)}
    {(!forms?.length || !!sources?.length) && <>
    <button type="button" className="chat-evidence-toggle" aria-expanded={expanded} aria-controls={id}
      onClick={() => { if (!expanded) onExpand?.(); setExpanded(value => !value); }}>
      <FileSearchOutlined aria-hidden />
      <span>{labels.sources}{!!summaries?.length && ` · ${summaries.join(' · ')}`}</span>
      {expanded ? <DownOutlined aria-hidden /> : <RightOutlined aria-hidden />}
    </button>
    {loading && <span className="chat-evidence-meta" role="status">{copy.evidenceLoading}</span>}
    {failure && <div className="chat-evidence-warning" role="alert">
      <WarningOutlined aria-hidden />
      <span>{failure === 'denied' ? copy.evidenceDenied : failure === 'missing' ? labels.unavailable : copy.evidenceFailed}</span>
      {(failure === 'temporary' || failure === 'invalid') && <Button size="small" onClick={reload}>{t('common.retry')}</Button>}
    </div>}
    {!expanded && latest && data?.empty && <span className="chat-evidence-meta" role="status">{copy.empty}</span>}
    <div id={id} hidden={!expanded} aria-busy={loading}>
      {expanded && sources && <div className="chat-evidence-body">
        {sources.length ? <ExpandedEvidence items={sources} receipts={{ current, update }} />
          : <span role="status">{labels.empty}</span>}
      </div>}
    </div>
    </>}
  </div>;
}
