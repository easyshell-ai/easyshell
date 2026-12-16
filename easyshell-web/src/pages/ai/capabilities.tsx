import { useCallback, useEffect, useId, useRef, useState, useSyncExternalStore, type CSSProperties } from 'react';
import { Alert, Button, Card, Flex, Tag, Typography, theme } from 'antd';
import {
  ArrowRightOutlined, AuditOutlined, BookOutlined, CheckCircleOutlined, ClockCircleOutlined,
  CloudServerOutlined, ClusterOutlined, CodeOutlined, DatabaseOutlined, DownOutlined, GlobalOutlined, LinkOutlined,
  MessageOutlined, MonitorOutlined, ProfileOutlined, RadarChartOutlined, ReloadOutlined, SafetyCertificateOutlined, ScanOutlined, ScheduleOutlined,
  UpOutlined, WarningOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { Link, useSearchParams } from 'react-router-dom';
import { getChatSessions } from '../../api/ai';
import {
  getActivityDomains, getCapabilityEvidence, getCapabilityPreview, type CapabilityEvidence, type CapabilityGroup,
  type CapabilityPreview, type EvidenceLocator,
} from '../../api/aiCapabilities';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';
import { normalizeLanguage, type SupportedLanguage } from '../../i18n/localeResources';
import labels from '../../i18n/capabilityPreview.json';
import { queryLabels, siteBasisLabel, siteDomainLabel } from '../../locales/siteDomains';
import { chatSessionPath, MONITOR_PATH, OPS_INCIDENTS_PATH, OPS_PLANS_PATH } from '../../router/paths';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { securityCenterPath } from '../security/securityNavigation';
import './capabilities.css';

function useLabels() {
  const { i18n } = useTranslation();
  return labels[normalizeLanguage(i18n.resolvedLanguage || i18n.language)];
}

type Topic = keyof typeof labels['en-US']['examples'];

async function loadSessions() {
  const response = await getChatSessions();
  if (response.code !== 200 || !Array.isArray(response.data)) throw new Error('Sessions unavailable');
  return response.data;
}

function useRead<T>(read: (signal: AbortSignal) => Promise<T>, revision = 0) {
  const [result, setResult] = useState<{ read: typeof read; revision: number; data?: T; error?: boolean }>();
  useEffect(() => {
    const controller = new AbortController();
    read(controller.signal).then(
      data => { if (!controller.signal.aborted) setResult({ read, revision, data }); },
      () => { if (!controller.signal.aborted) setResult({ read, revision, error: true }); },
    );
    return () => controller.abort();
  }, [read, revision]);
  return result?.read === read && result.revision === revision ? result : undefined;
}

const flow: CSSProperties = { display: 'grid', gap: 12, gridTemplateColumns: 'minmax(0, 1fr)' };
const wrap: CSSProperties = { minWidth: 0, overflowWrap: 'anywhere' };

function Facts({ entries }: { entries: [string, string | number][] }) {
  const { token } = theme.useToken();
  return <dl style={{ ...flow, margin: 0, gridTemplateColumns: 'repeat(auto-fit, minmax(min(152px, 100%), 1fr))' }}>
    {entries.map(([label, value]) => <div key={label} style={wrap}>
      <dt style={{ color: token.colorTextSecondary }}>{label}</dt>
      <dd style={{ margin: 0, fontWeight: token.fontWeightStrong, fontVariantNumeric: 'tabular-nums' }}>{value}</dd>
    </div>)}
  </dl>;
}

const statusKeys: Record<string, string> = {
  ENABLED: 'common.enabled', DISABLED: 'common.disabled', PAUSED: 'aiOps.paused',
  UNKNOWN: 'common.unknown', SUCCESS: 'common.success', SUCCEEDED: 'workspace.shellStatus.success',
  WAITING: 'security.scanStatus.WAITING', PARTIAL: 'status.report.partial', TIMEOUT: 'status.task.timeout',
  ONLINE: 'status.host.online', OFFLINE: 'status.host.offline', UNSTABLE: 'status.host.unstable',
  HEALTHY: 'monitor.status.HEALTHY', UNHEALTHY: 'monitor.status.UNHEALTHY',
  CREATE: 'aiOps.ruleAction.CREATE', UPDATE: 'aiOps.ruleAction.UPDATE', DELETE: 'aiOps.ruleAction.DELETE',
  SENDING: 'workspace.queue.sending', SENT: 'hostLifecycle.status.SENT', DONE: 'workspace.done',
  RECORDED: 'workspace.shellStatus.recorded', SKIPPED: 'security.occurrenceState.SKIPPED',
  PENDING_CONFIRMATION: 'office.taskConfirmation', RENDERING: 'security.reports.status.RENDERING',
  CONFIGURED: 'aiConfig.configured', UNCONFIGURED: 'aiConfig.notConfigured', MISSING: 'aiConfig.connections.missingModel',
  CONFIRMED: 'security.confidence.CONFIRMED', DELETED: 'common.deleted', FIRING: 'monitor.summary.alerting',
  ADD: 'ruleCluster.actual.ADD', REMOVE: 'ruleCluster.actual.REMOVE',
  MANUAL: 'ruleCluster.type.MANUAL', NEEDS_ATTENTION: 'ruleCluster.status.NEEDS_ATTENTION',
};

function QueryDatasets({ language, cancel, retry }: {
  language: SupportedLanguage; cancel: () => void; retry: () => void;
}) {
  const { t, i18n } = useTranslation();
  const { token } = theme.useToken();
  const text = queryLabels[language];
  const result = useRead(getActivityDomains);
  if (!result) return <Flex align="center" gap="small" wrap>
    <span role="status">{t('common.loading')}</span>
    <Button onClick={cancel}>{t('common.cancel')}</Button>
  </Flex>;
  if (!result.data) return <Flex align="center" gap="small" wrap>
    <span role="alert" style={{ color: token.colorErrorText }}>{text.failed}</span>
    <Button onClick={retry}>{t('common.retry')}</Button>
  </Flex>;
  if (!result.data.length) return <span role="status">{text.empty}</span>;

  function statusLabel(domain: string, status: string) {
    if (Object.hasOwn(text.states, status)) return text.states[status as keyof typeof text.states];
    const key = domain === 'SCHEDULE_OCCURRENCE' ? `security.occurrenceState.${status}`
      : domain === 'SECURITY_FINDING' ? `security.disposition.${status}`
      : statusKeys[status] ?? `aiOps.status.${status}`;
    return i18n.exists(key) ? t(key) : status;
  }

  const fields = new Intl.ListFormat(language);
  const choices = new Intl.ListFormat(language, { type: 'disjunction' });
  return <>
    <div>
      <div role="status" style={{ fontWeight: token.fontWeightStrong }}>{text.datasets}: {result.data.length}</div>
      <div style={{ color: token.colorTextSecondary }}>{text.note}</div>
    </div>
    <ul aria-label={text.datasets} style={{
      ...flow, gridTemplateColumns: 'repeat(auto-fit, minmax(min(390px, 100%), 1fr))',
      margin: 0, padding: 0, listStyle: 'none', rowGap: 0,
    }}>
      {result.data.map(({ domain, bases, filters, statuses }) => <li key={domain} style={{
        ...wrap, borderTop: `1px solid ${token.colorSplit}`,
      }}>
        <details>
          <summary style={{
            paddingBlock: token.paddingXS, cursor: 'pointer', minHeight: token.controlHeightLG,
          }} onKeyDown={event => {
            const details = event.currentTarget.closest('details');
            if (event.key === 'Escape' && details?.open) {
              event.stopPropagation();
              details.open = false;
            }
          }}>
            <strong>{siteDomainLabel(domain, language)}</strong>
            {!Object.hasOwn(text.domains, domain) && <> <code>{domain}</code></>}
            <span style={{ color: token.colorTextSecondary }}>
              {' · '}{choices.format(bases.map(basis => siteBasisLabel(basis, language))) || text.otherBasis}
            </span>
          </summary>
          <dl style={{
            ...flow, gap: token.marginXS, margin: 0, marginBottom: token.marginXS,
            padding: token.paddingSM, background: token.colorFillQuaternary, borderRadius: token.borderRadius,
          }}>
            <div>
              <dt style={{ color: token.colorTextSecondary }}>{text.filters}</dt>
              <dd style={{ margin: 0 }}>{fields.format(filters.map(filter => Object.hasOwn(text.filter, filter)
                ? text.filter[filter as keyof typeof text.filter] : filter)) || text.none}</dd>
            </div>
            <div>
              <dt style={{ color: token.colorTextSecondary }}>{text.statuses}</dt>
              <dd style={{ margin: 0 }}>{choices.format(statuses.map(status => statusLabel(domain, status))) || text.none}</dd>
            </div>
          </dl>
        </details>
      </li>)}
    </ul>
  </>;
}

function QueryCoverage() {
  const { i18n } = useTranslation();
  const { token } = theme.useToken();
  const language = normalizeLanguage(i18n.resolvedLanguage || i18n.language);
  const [open, setOpen] = useState(false);
  const [revision, setRevision] = useState(0);
  const trigger = useRef<HTMLButtonElement>(null);
  const panel = useId();
  function close() {
    setOpen(false);
    trigger.current?.focus();
  }
  return <div style={{ ...wrap, borderTop: `1px solid ${token.colorSplit}` }} onKeyDown={event => {
    if (open && event.key === 'Escape') close();
  }}>
    <Button type="text" block ref={trigger} aria-controls={panel} aria-expanded={open}
      onClick={() => setOpen(value => !value)}
      style={{ height: 'auto', minHeight: token.controlHeightLG, whiteSpace: 'normal', paddingInline: token.paddingXXS }}>
      <DatabaseOutlined aria-hidden />
      <span style={{ ...wrap, flex: 1, textAlign: 'start' }}>{queryLabels[language].title}</span>
      {open ? <UpOutlined aria-hidden /> : <DownOutlined aria-hidden />}
    </Button>
    <div id={panel} hidden={!open}>
      {open && <div style={{ ...flow, paddingBlockStart: token.paddingXS }}>
        <QueryDatasets key={revision} language={language} cancel={close} retry={() => {
          trigger.current?.focus();
          setRevision(value => value + 1);
        }} />
      </div>}
    </div>
  </div>;
}

function Example({ id, children }: { id: Topic | 'ADD_HOST'; children: string }) {
  const { token } = theme.useToken();
  return <Link className="capability-example" to={`/ai/chat?example=${id}`} style={{
    '--example-ink': token.colorText, '--example-accent': token.colorPrimaryText,
    '--example-idle': token.colorFillQuaternary, '--example-active': token.colorPrimaryBg,
    borderRadius: token.borderRadius, padding: token.paddingSM,
  } as CSSProperties}>
    <MessageOutlined aria-hidden />
    <span>{children}</span>
    <ArrowRightOutlined aria-hidden />
  </Link>;
}

function GroupList({ preview }: { preview: CapabilityPreview }) {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const text = useLabels();
  // Presentation only. The server selects the groups, their order and their conditions.
  const destinations = {
    SITE: [t('aiOps.incidents'), OPS_INCIDENTS_PATH, WarningOutlined],
    HOSTS: [t('nav.host'), '/host', CloudServerOutlined],
    CLUSTERS: [t('nav.cluster'), '/cluster', ClusterOutlined],
    MONITORING: [t('nav.monitor'), MONITOR_PATH, MonitorOutlined],
    OPS_PLAN: [t('aiOps.plans'), OPS_PLANS_PATH, RadarChartOutlined],
    SECURITY: [t('nav.security'), '/security', SafetyCertificateOutlined],
    INVESTIGATION: [text.investigation, securityCenterPath({ tab: 'scans' }), ScanOutlined],
    TASKS: [t('nav.task'), '/task', ProfileOutlined],
    INSPECTIONS: [t('nav.ai_reports'), '/ai/inspection?tab=reports', ScheduleOutlined],
    AUDIT: [t('nav.audit'), '/audit', AuditOutlined],
    KNOWLEDGE: [t('nav.knowledge'), '/knowledge', BookOutlined],
    EXTERNAL: [text.external, '/knowledge', GlobalOutlined],
    SHELL: [text.shell, '/task', CodeOutlined],
    MCP: [t('nav.rail.mcp'), '/knowledge?section=mcp', LinkOutlined],
  } satisfies Record<Topic, [string, string, typeof LinkOutlined]>;
  const reasons = {
    DISABLED: t('workspace.aiDisabledDescription'), MODEL: t('workspace.aiNotConfiguredDescription'),
    TOOLS: text.tools, SETTINGS: text.settings, HISTORY: text.history, TARGET: text.target,
    GLOBAL: text.other, BUILD_HOST: text.build, BUILD_FORM: text.other,
    EXTENSION: t('aiCapabilities.mcpAvailability'), REVIEW: text.review,
  } satisfies Record<NonNullable<CapabilityGroup['reason']>, string>;
  function reasonFor({ key, reason }: CapabilityGroup) {
    if (key === 'OPS_PLAN' && reason === 'BUILD_FORM') return text.planRequirement;
    if (key === 'INVESTIGATION' && reason === 'BUILD_FORM') return text.investigationRequirement;
    if (key === 'EXTERNAL' && reason === 'EXTENSION') return text.externalRequirement;
    return reason ? reasons[reason] : null;
  }
  const common = preview.groups.length ? reasonFor(preview.groups[0]) : null;
  const sharedReason = common && preview.groups.every(group => reasonFor(group) === common) ? common : null;
  return <section style={flow}>
    <Typography.Title level={3} style={{ margin: 0 }}>{text.preview}</Typography.Title>
    <div style={{ color: token.colorTextSecondary }}>{text.tryExample}</div>
    {sharedReason && <Alert type="info" showIcon title={sharedReason} />}
    {!preview.groups.length && <span role="status">{t('common.noData')}</span>}
    <div style={{ ...flow, gridTemplateColumns: 'repeat(auto-fit, minmax(min(300px, 100%), 1fr))' }}>
      {preview.groups.map(group => {
        if (!Object.hasOwn(destinations, group.key)) return <Alert key={group.key} type="warning" title={text.partial} />;
        const key = group.key as Topic;
        const [name, path, Icon] = destinations[key];
        const expected = group.state === 'EXPECTED' && !group.reason;
        return <Card size="small" key={key} style={wrap} styles={{ body: { height: '100%' } }}>
          <div style={{ ...flow, gap: token.marginXS, alignContent: 'start' }}>
            <Flex align="center" justify="space-between" gap="small" wrap>
              <Link to={path} style={{ ...wrap, fontWeight: token.fontWeightStrong }}>
                <Icon aria-hidden /> {name} <ArrowRightOutlined aria-hidden />
              </Link>
              <Tag color={expected ? 'success' : 'default'} style={{ ...wrap, maxWidth: '100%', whiteSpace: 'normal' }}
                icon={expected ? <CheckCircleOutlined aria-hidden /> : <ClockCircleOutlined aria-hidden />}>
                {expected ? text.expected : text.conditional}
              </Tag>
            </Flex>
            <Example id={key}>{text.examples[key]}</Example>
            {key === 'HOSTS' && <Example id="ADD_HOST">{text.addHost}</Example>}
            {!expected && !sharedReason && <div style={{ color: token.colorTextSecondary }}>
              {reasonFor(group) ?? text.other}
            </div>}
            {key === 'KNOWLEDGE' && expected && preview.embeddingConfigured === false
              && <div style={{ color: token.colorTextSecondary }}>{text.keyword}</div>}
          </div>
        </Card>;
      })}
    </div>
  </section>;
}

function traceNames(value: unknown) {
  if (!Array.isArray(value) || !value.every(name => typeof name === 'string' && /^[\w-]{1,128}$/.test(name))) return;
  return value.map(name => maskChatSecrets(name));
}

function RecordedActivity({ items }: { items: CapabilityEvidence[] }) {
  const text = useLabels();
  const { token } = theme.useToken();
  if (!items.length) return <span role="status">{text.empty}</span>;
  const traces = [];
  const totals: { records?: number; matches?: number; read?: number } = {};
  let partial = false;
  for (const item of items) {
    const value = item?.value;
    if (!value || typeof value !== 'object') { partial = true; continue; }
    if ((value.coverage && value.coverage !== 'COMPLETE') || value.hasMore || value.nextCursor) partial = true;
    switch (item.kind) {
      case 'TRACE': {
        const provided = traceNames(value.provided);
        const called = traceNames(value.called);
        if (!provided || !called || !Number.isSafeInteger(value.iteration)) partial = true;
        traces.push({ iteration: value.iteration, provided, called });
        break;
      }
      case 'SITE':
      case 'KNOWLEDGE': {
        const key = item.kind === 'SITE' ? 'records' : 'matches';
        const identity = item.kind === 'SITE' ? 'ref' : 'blockRef';
        if (!Array.isArray(value.items) || (value.status && value.status !== 'OK')) { partial = true; break; }
        const visible = value.items.filter(row => row?.[identity]).length;
        if (visible !== value.items.length) partial = true;
        if (visible || (!value.items.length && value.coverage === 'COMPLETE')) totals[key] = (totals[key] ?? 0) + visible;
        else partial = true;
        break;
      }
      case 'DETAIL':
      case 'BLOCK':
        if (item.kind === 'DETAIL' ? value.ref : value.blockRef) totals.read = (totals.read ?? 0) + 1;
        else partial = true;
        break;
      default: partial = true;
    }
  }
  return <div style={flow} aria-live="polite">
    {partial && <Alert type="warning" showIcon title={text.partial} />}
    <Facts entries={[
      [text.records, totals.records ?? text.unknown], [text.matches, totals.matches ?? text.unknown],
      [text.read, totals.read ?? text.unknown], [text.cited, text.unknown],
    ]} />
    {traces.map(({ iteration, provided, called }, index) => <details key={index}
      style={{ ...wrap, padding: token.paddingXS, background: token.colorFillQuaternary, borderRadius: token.borderRadius }}>
      <summary style={{ cursor: 'pointer', minHeight: token.controlHeight }} onKeyDown={event => {
        if (event.key === 'Escape') event.currentTarget.closest('details')?.removeAttribute('open');
      }}>
        {text.step} {Number.isSafeInteger(iteration) ? iteration : text.unknown}
        {' · '}{text.provided}: {provided?.length ?? text.unknown}
        {' · '}{text.called}: {called?.length ?? text.unknown}
      </summary>
      <dl style={{ marginBlock: token.marginXS }}>
        <dt>{text.provided}</dt>
        <dd style={{ margin: 0 }}><code>{provided ? provided.join(' · ') || '0' : text.unknown}</code></dd>
        <dt>{text.called}</dt>
        <dd style={{ margin: 0 }}><code>{called ? called.join(' · ') || '0' : text.unknown}</code></dd>
      </dl>
    </details>)}
  </div>;
}

function Evidence({ sessionId, locator }: { sessionId: string; locator: EvidenceLocator }) {
  const { t } = useTranslation();
  const { messageId, runId } = locator;
  const read = useCallback((signal: AbortSignal) => getCapabilityEvidence(sessionId,
    messageId !== undefined ? { messageId } : { runId }, signal), [sessionId, messageId, runId]);
  const result = useRead(read);
  if (!result) return <span role="status">{t('common.loading')}</span>;
  if (!result.data) return <Alert type="warning" showIcon title={t('common.requestFailed')} />;
  return <RecordedActivity items={result.data} />;
}

function Preview({ data, selectStyle }: { data: CapabilityPreview; selectStyle: CSSProperties }) {
  const { t } = useTranslation();
  const text = useLabels();
  const [params, setParams] = useSearchParams();
  const { sessionId, attempts } = data;
  const scope = {
    NEW: text.platform, GLOBAL: text.global, HOST: t('nav.host'), CLUSTER: t('nav.cluster'),
    SELECTION: text.selection, OPERATIONS: t('nav.ai_ops'), INVESTIGATION: t('nav.security'),
    REVIEW: text.review, HISTORY: text.history, UNAVAILABLE: text.unavailable,
  }[data.scope];
  const requested = params.get('runId');
  const messageId = params.get('messageId');
  const attempt = requested == null ? attempts.at(-1) : attempts.find(row => row.runId === requested);
  function evidence() {
    if (!sessionId) return t('workspace.processNoSession');
    if (messageId !== null) {
      if (!/^[1-9]\d{0,18}$/.test(messageId) || requested !== null) return text.unavailable;
      return <Evidence sessionId={sessionId} locator={{ messageId }} />;
    }
    if (!attempt) return requested === null ? text.empty : text.unavailable;
    return <Evidence sessionId={sessionId} locator={{ runId: attempt.runId }} />;
  }
  const status = {
    FAILED: t('workspace.failed'), COMPLETED: t('workspace.childCompleted'), CANCELLED: t('questions.cancelled'),
    RUNNING: t('workspace.toolRunning'), INTERRUPTED: t('workspace.childInterrupted'), WAITING_INPUT: t('workspace.waitingForYou'),
  } as Record<string, string>;
  return <>
    <Card size="small">
      <div style={flow}>
        <Facts entries={sessionId ? [
          [t('monitor.target'), scope ?? text.unknown], [text.mode, data.mode ?? text.unknown],
          [t('chat.tools'), data.toolsEnabled == null ? text.unknown : t(data.toolsEnabled ? 'common.enabled' : 'common.disabled')],
          [data.mode ? t('workspace.model') : t('chat.defaultModel'), data.model ? maskChatSecrets(data.model) : text.unknown],
        ] : [[t('chat.defaultModel'), data.model ? maskChatSecrets(data.model) : text.unknown]]} />
        <Typography.Text type="secondary">{text.note}</Typography.Text>
        <QueryCoverage />
      </div>
    </Card>
    {sessionId && <section style={flow}>
      <Flex align="center" gap="small" justify="space-between" wrap>
        <Typography.Title level={3} style={{ margin: 0 }}>{text.actual}</Typography.Title>
        {sessionId && <Link to={chatSessionPath(sessionId)}>{t('aiOps.sourceSession')} <ArrowRightOutlined aria-hidden /></Link>}
      </Flex>
      <Card size="small">
        <div style={flow}>
          {sessionId && !messageId && attempts.length > 0 && <select aria-label={text.attempt}
            value={attempt?.runId ?? ''} style={selectStyle}
            onChange={event => setParams({ session: sessionId, runId: event.target.value })}>
            {!attempt && <option value="" disabled>{text.unavailable}</option>}
            {attempts.map(row => <option key={row.runId} value={row.runId}>
              {text.attempt} {row.number} · {status[row.status] ?? t('common.unknown')}
            </option>)}
          </select>}
          {evidence()}
        </div>
      </Card>
    </section>}
    <GroupList preview={data} />
  </>;
}

function Catalog() {
  const [params, setParams] = useSearchParams();
  const sessionId = params.get('session') ?? params.get('sessionId');
  const [revision, setRevision] = useState(0);
  const { t } = useTranslation();
  const text = useLabels();
  const { token } = theme.useToken();
  const sessions = useRead(loadSessions, revision);
  const read = useCallback((signal: AbortSignal) => getCapabilityPreview(sessionId, signal), [sessionId]);
  const result = useRead(read, revision);
  const selectStyle: CSSProperties = {
    minWidth: 0, width: '100%', maxWidth: 420, minHeight: 36, color: token.colorText, background: token.colorBgContainer,
    paddingInline: token.paddingXS, font: 'inherit', border: `1px solid ${token.colorBorder}`, borderRadius: token.borderRadius,
    textOverflow: 'ellipsis',
  };
  return <div style={{ ...flow, ...wrap, maxWidth: 1080, margin: '0 auto', padding: 'clamp(8px, 2vw, 24px)', gap: token.marginLG }}>
    <Flex align="center" wrap gap="middle" justify="space-between">
      <Typography.Title level={2} style={{ margin: 0 }}>{t('aiCapabilities.title')}</Typography.Title>
      <Button icon={<ReloadOutlined aria-hidden />} onClick={() => setRevision(value => value + 1)}>
        {t('common.refresh')}
      </Button>
    </Flex>
    <Flex align="center" gap="small" wrap>
      <label htmlFor="ai-capability-session">{t('resourceChat.conversation')}</label>
      <select id="ai-capability-session" style={selectStyle} value={sessionId ?? ''}
        onChange={event => setParams(event.target.value ? { session: event.target.value } : {})}>
        <option value="">{text.platform}</option>
        {sessionId && !sessions?.data?.some(session => session.id === sessionId)
          && <option value={sessionId}>{sessions ? text.unavailable : t('common.loading')}</option>}
        {sessions?.data?.map(session => <option key={session.id} value={session.id}>
          {maskChatSecrets(session.title || t('resourceChat.conversation'))}
        </option>)}
      </select>
      {sessions?.error && <Alert type="warning" showIcon title={t('common.requestFailed')} />}
    </Flex>
    {!result ? <span role="status">{t('common.loading')}</span>
      : result.data ? <Preview data={result.data} selectStyle={selectStyle} />
        : <Alert type="error" showIcon title={t('common.requestFailed')} />}
  </div>;
}

export default function AiCapabilities() {
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  return <Catalog key={epoch} />;
}
