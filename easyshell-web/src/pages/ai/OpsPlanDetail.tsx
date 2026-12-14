import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import { Alert, Button, Popconfirm, Skeleton, Tag } from 'antd';
import {
  AimOutlined, ArrowLeftOutlined, ArrowRightOutlined, ClusterOutlined, EditOutlined,
  FileTextOutlined, RobotOutlined, ThunderboltOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useParams, useSearchParams } from 'react-router-dom';
import dayjs from 'dayjs';
import { getChatRun } from '../../api/ai';
import { getOpsPlan, listOpsPlanMonitors, listOpsRules, type OpsPlan } from '../../api/aiOps';
import { getClusterList } from '../../api/cluster';
import { getHostList } from '../../api/host';
import { getMonitorProbes } from '../../api/monitor';
import MarkdownContent from '../../components/MarkdownContent';
import HelpTip from '../../components/common/HelpTip';
import { useOpsResource } from '../../hooks/useOpsResource';
import PageShell from '../../layouts/PageShell';
import {
  monitorProbePath, opsPlanIncidentsPath, opsPlanPath, opsPlanRulePath, opsPlansPath, opsSetupChatPath, readOpsPlansPage,
} from '../../router/paths';
import { maskChatSecrets } from '../../utils/chatDisplay';
import OpsPlanEditor from './OpsPlanEditor';
import OpsRules from './OpsRules';
import {
  activePlanStates, configurationStatus, hostMonitoringActive, monitoringStatusKey,
  newConfigurationSession, planOwnerId, setupErrorKey, useOpsPlanActions,
} from './opsPlanActions';
import { opsCollectorUnit, opsComparator, opsSetupConclusion } from './opsPresentation';
import { opsNetworkMetricLabels, opsProbeWakeup } from './opsProbeWakeup';
import './ai-ops.css';
import './ops-plan-detail.css';

const sections = [
  { key: 'goal', title: 'aiOps.planView.userGoal', icon: AimOutlined },
  { key: 'summary', title: 'aiOps.planView.aiSummary', icon: RobotOutlined },
  { key: 'scope', title: 'aiOps.targetScope', icon: ClusterOutlined },
  { key: 'rules', title: 'aiOps.planView.wakeRules', icon: ThunderboltOutlined },
] as const;
const networkKinds = new Set(['HTTP', 'TCP', 'PING', 'BANDWIDTH']);
const tcpAddress = /^(?:\[[^\]]+\]|[^:]+):\d+$/;

type PlanResource = { key: string | number; name: string; href?: string; description?: string; note?: ReactNode; status?: ReactNode };

function ResourceList({ items }: { items: PlanResource[] }) {
  return <ul className="ops-plan-resources">{items.map(item => <li key={item.key}>
    <div className="ops-plan-resource-copy">
      {item.href
        ? <Link className="ops-plan-resource-link" to={item.href}>{item.name}<ArrowRightOutlined aria-hidden /></Link>
        : <span className="ops-plan-resource-name">{item.name}</span>}
      {item.description && <span>{item.description}</span>}
      {item.note && <span className="ops-plan-muted">{item.note}</span>}
    </div>
    {item.status}
  </li>)}</ul>;
}

function PlanCard({ title, children, to, hint }: { title: string; children: ReactNode; to: string; hint?: string }) {
  const { t } = useTranslation();
  return <section className="ops-plan-card">
    <div className="ops-plan-card-heading">
      <h4>{title}{hint && <HelpTip interactive title={hint} ariaLabel={t('header.help')} />}</h4>
      <Link className="ops-plan-card-link" to={to} aria-label={`${title} · ${t('aiOps.planView.viewDetail')}`}>
        {t('aiOps.planView.viewDetail')}<ArrowRightOutlined aria-hidden />
      </Link>
    </div>
    <div className="ops-plan-card-content">{children}</div>
  </section>;
}

function DiagnosticCode({ code }: { code: string }) {
  const { t } = useTranslation();
  return <details className="ops-raw">
    <summary>{t('aiOps.planView.diagnostics')}</summary><pre>{maskChatSecrets(code)}</pre>
  </details>;
}

function PlanWorkspace({ plan, reload, stale, loadError }: { plan: OpsPlan; reload: () => void; stale: boolean; loadError: boolean }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const [params] = useSearchParams();
  const active = sections.find(item => item.key === params.get('section'));
  const plansPage = readOpsPlansPage(params);
  const sectionPath = (section?: string) => opsPlanPath(plan.id, section, plansPage);
  const [editingPlan, setEditingPlan] = useState<OpsPlan>();
  const [startManual, setStartManual] = useState(false);
  const editPlan = (manual = false) => {
    setStartManual(manual);
    setEditingPlan(plan);
  };
  const pageRef = useRef<HTMLDivElement>(null);
  useEffect(() => {
    pageRef.current?.closest('main')?.scrollTo?.({ top: 0 });
  }, [active?.key]);
  const { run, remove, setupAction, openSetupSession, permissionIssue, runningId, error } = useOpsPlanActions(reload,
    planOwnerId(plan) != null, () => navigate(opsPlansPath(plansPage), { replace: true }), plansPage, active?.key);
  const setup = setupAction(plan);
  const setupBlocked = stale ? 'aiOps.plansUnavailable' : setup.blocked;
  const sessionBlocked = permissionIssue(plan);
  const hosts = useOpsResource(getHostList);
  const clusters = useOpsResource(getClusterList);
  const probes = useOpsResource(getMonitorProbes);
  const config = plan.configuration;
  const configStatus = configurationStatus(plan);
  const refreshInterval = plan.enabled && (!active || active.key === 'rules') ? 5000 : undefined;
  const loadRules = useCallback(() => listOpsRules(plan.id), [plan.id]);
  const rules = useOpsResource(loadRules, refreshInterval, plan.targetType != null);
  const loadMonitors = useCallback(() => listOpsPlanMonitors(plan.id), [plan.id]);
  const monitors = useOpsResource(loadMonitors, plan.enabled && active?.key === 'scope' ? 5000 : refreshInterval);
  const manual = plan.autoConfigure === false;
  const configureWebsiteManually = !manual && plan.targetType == null;
  const showCurrentSetup = !manual || activePlanStates.has(configStatus ?? '');
  const runId = config?.status === 'COMPLETED' ? config.runId : undefined;
  const loadSummary = useCallback(async () => {
    if (!runId) return { code: 200, message: '', data: '' };
    const response = await getChatRun(runId);
    const snapshot = response.data;
    return { ...response, data: snapshot?.sessionId === config?.sessionId && snapshot?.runId === runId
      && snapshot.status === 'COMPLETED' ? maskChatSecrets(opsSetupConclusion(snapshot)) : '' };
  }, [config?.sessionId, runId]);
  const summary = useOpsResource(loadSummary);
  const sourceSession = config?.sessionId || plan.initializationSessionId;
  const setupError = config?.error;
  const scopeError = plan.lastError && plan.lastError !== setupError ? plan.lastError : undefined;
  const setupProblem = setupError ? t(setupErrorKey(setupError)) : '';
  const setupStatus = configStatus && <Tag color={activePlanStates.has(configStatus) ? 'processing'
    : configStatus === 'FAILED' ? 'error' : undefined}>
    {t(`aiOps.status.${configStatus}`, { defaultValue: configStatus })}
  </Tag>;
  const monitoringTag = (active: boolean | undefined) =>
    <Tag color={active === true ? 'success' : active === undefined ? 'warning' : undefined}>{t(monitoringStatusKey(active))}</Tag>;
  const activityState = (active: boolean | undefined) => <span className="ops-plan-state"
    data-tone={active === true ? 'active' : active === undefined ? 'unknown' : undefined}>
    {t(active === true ? 'aiOps.status.ACTIVE' : active === false ? 'aiOps.status.INACTIVE' : 'aiOps.monitoringUnconfirmed')}
  </span>;

  const hostNames = new Map(hosts.data?.map(host => [host.id,
    maskChatSecrets(host.hostname?.trim() || host.ip?.trim() || t('aiOps.hosts'))]));
  const hostById = new Map(hosts.data?.map(host => [host.id, host]));
  const clusterById = new Map(clusters.data?.map(cluster => [String(cluster.id), cluster]));
  const monitorById = new Map(monitors.data?.map(probe => [probe.probeId, probe]));
  const probeById = new Map(probes.data?.map(probe => [probe.id, probe]));
  const probeNames = new Map(probes.data?.map(probe => [probe.id, maskChatSecrets(probe.name)]));
  const configuredProbes = [...new Set([...plan.probeIds, ...monitorById.keys()])];
  const hasNetwork = plan.targetType == null || Boolean(plan.networkTargets?.length) || configuredProbes.length > 0;
  const bindings = new Map(plan.networkProbes?.map(binding => [binding.probeId, binding.agentId]));
  const targetLabel = t(plan.targetType === 'cluster' ? 'aiOps.clusters' : 'aiOps.hosts');
  const unavailable = t('aiOps.referenceUnavailable');
  const undisclosed = (loading: boolean, error: boolean) => loading
    ? t('common.loading') : error ? t('common.requestFailed') : unavailable;
  const targetResources: PlanResource[] = plan.targetIds.map(id => {
    if (plan.targetType === 'cluster') {
      const cluster = clusterById.get(id);
      return cluster ? { key: id, name: maskChatSecrets(cluster.name), href: `/cluster/${cluster.id}`,
        description: `${t('aiOps.hosts')} · ${cluster.agentCount}` }
        : { key: id, name: undisclosed(clusters.loading, clusters.error) };
    }
    const host = hostById.get(id);
    return host ? { key: id, name: hostNames.get(id) ?? targetLabel, href: `/host/${encodeURIComponent(id)}`,
      description: host.ip && host.ip !== hostNames.get(id) ? host.ip : undefined }
      : { key: id, name: undisclosed(hosts.loading, hosts.error) };
  });
  const probeResources: PlanResource[] = configuredProbes.map(id => {
    const probe = monitorById.get(id) ?? probeById.get(id);
    if (!probe) return { key: id, name: undisclosed(probes.loading, probes.error) };
    const bound = bindings.get(id);
    return { key: id, name: maskChatSecrets(probe.name), href: monitorProbePath(id, plan.id, plansPage, active?.key),
      description: maskChatSecrets(probe.target), note: bound
        ? <>{t('aiOps.planView.linkedHost')}: {hostNames.has(bound)
          ? <Link to={`/host/${encodeURIComponent(bound)}`}>{hostNames.get(bound)}</Link> : undisclosed(hosts.loading, hosts.error)}</>
        : t('aiOps.planView.observeOnly') };
  });
  const networkActivity = (id: number): boolean | undefined => {
    if (stale) return;
    if (!plan.enabled) return false;
    if (monitors.stale || !monitors.data) return;
    const linked = monitorById.get(id);
    if (!linked?.enabled || !networkKinds.has(linked.kind)) return false;
    // An enabled probe can still lack a current binding or authorization for this plan.
    return linked.triggerEligible;
  };
  const networkRules = probeResources.map(item => {
    const id = Number(item.key);
    const probe = monitorById.get(id) ?? probeById.get(id);
    if (!probe) return { ...item, status: activityState(networkActivity(id)) };
    const condition = networkKinds.has(probe.kind) ? opsProbeWakeup(probe) : undefined;
    const metric = condition && Object.hasOwn(opsNetworkMetricLabels, condition.metric) ? opsNetworkMetricLabels[condition.metric] : undefined;
    const threshold = condition
      ? `${metric ? t(metric[0]) : condition.metric} ${opsComparator(condition.comparator)} ${condition.threshold}${metric?.[1] ? ` ${metric[1]}` : ''}`
      : t('aiOps.planView.conditionUnavailable');
    const switchLabel = plan.enabled && !stale && !monitors.stale && monitorById.has(id)
      ? t(probe.enabled ? 'aiOps.ruleSwitchOn' : 'aiOps.ruleSwitchOff') : undefined;
    return { ...item, description: `${t(`monitor.kind.${probe.kind}`, { defaultValue: probe.kind })} · ${threshold}`,
      note: <>{[switchLabel, t('aiOps.planView.frequency', { seconds: probe.intervalSeconds })].filter(Boolean).join(' · ')}
        {bindings.has(id) && <>{' · '}{item.note}</>}</>,
      status: activityState(networkActivity(id)) };
  });
  const hostRules = rules.data?.filter(rule => !rule.deleted);
  const hostActive = stale ? undefined : !plan.enabled || plan.targetType == null ? false
    : hostMonitoringActive(rules.stale ? undefined : hostRules);
  const hostRulePreviews: PlanResource[] = (hostRules ?? []).map(rule => {
    const liveProbes = rule.instances.filter(instance => instance.status !== 'RETIRED')
      .flatMap(instance => {
        const probe = probeById.get(instance.probeId);
        return probe ? [probe] : [];
      });
    return {
      key: rule.id, name: maskChatSecrets(rule.name), href: opsPlanRulePath(plan.id, rule.id, plansPage),
      description: [
        t(`aiOps.collectors.${rule.collector}`, { defaultValue: rule.collector }),
        opsComparator(rule.comparator), `${rule.threshold}${opsCollectorUnit(rule.collector, rule.unit)}`,
        '·', t('aiOps.planView.frequency', { seconds: rule.intervalSeconds }),
      ].join(' '),
      note: !probes.stale && liveProbes.length > 0 && <span className="ops-plan-monitor-links">
        {liveProbes.slice(0, 2).map(probe => <Link key={probe.id} to={monitorProbePath(probe.id, plan.id, plansPage, 'rules', rule.id)}
          aria-label={`${t('nav.monitor')} · ${maskChatSecrets(probe.name)}`}>{t('nav.monitor')} · {maskChatSecrets(probe.name)}</Link>)}
        {liveProbes.length === 1 && liveProbes[0].lastRunAt &&
          <span>{t('monitor.lastRun')} {dayjs(liveProbes[0].lastRunAt).format('MM-DD HH:mm:ss')}</span>}
      </span>,
      status: activityState(stale || rules.stale || rule.activeInstanceCount == null ? undefined
        : plan.enabled && rule.activeInstanceCount > 0),
    };
  });
  const networkStates = monitors.stale ? undefined : monitors.data?.map(probe => networkActivity(probe.probeId));
  const networkActive = stale ? undefined : !plan.enabled ? false
    : networkStates?.includes(true) ? true : !networkStates || networkStates.includes(undefined) ? undefined : false;
  const states = [...(plan.targetType != null ? [hostActive] : []), ...(hasNetwork ? [networkActive] : [])];
  const anyMonitoring = states.includes(true) ? true : states.includes(undefined) ? undefined : false;
  const resourceError = hosts.error || (plan.targetType === 'cluster' && clusters.error)
    || (!!plan.probeIds.length && probes.error) || (hasNetwork && monitors.error);
  const summaryState = summary.loading && runId ? t('common.loading')
    : summary.error ? t('aiOps.planView.summaryUnavailable') : t(manual && !config ? 'aiOps.manualSetup' : 'aiOps.planView.noSummary');
  const monitoredAddresses = new Set(monitors.data?.filter(monitor => networkKinds.has(monitor.kind)
    // An existing TCP monitor can report a host alone; that does not cover a host-only ping target.
    && (monitor.kind !== 'TCP' || tcpAddress.test(monitor.target))).map(monitor => monitor.target));
  const missingMonitorStatus = stale || monitors.stale ? 'aiOps.monitoringUnconfirmed'
    : !monitors.data ? 'common.loading' : 'aiOps.planView.monitorNotConfigured';
  const networkScope = [...probeResources, ...(plan.networkTargets ?? [])
    .filter(address => !monitoredAddresses.has(address))
    .map(address => ({ key: address, name: maskChatSecrets(address), note: t(missingMonitorStatus) }))];
  const scopeGroups = [
    { label: targetLabel, entries: targetResources },
    { label: t('aiOps.planView.networkChecks'), entries: networkScope },
  ].filter(group => group.entries.length > 0);
  const summaryPreview = summary.data?.split(/\r?\n\s*\r?\n/, 1)[0]
    .replace(/^#{1,6}\s+/gm, '').replace(/\*\*([^*]+)\*\*/g, '$1');
  const hints = {
    goal: undefined,
    summary: t(manual && !config ? 'aiOps.manualSetupHint' : 'aiOps.planView.summaryHint'),
    scope: t(plan.targetType == null ? 'aiOps.planView.observeOnly' : 'aiOps.planView.scopeHint'),
    rules: t('aiOps.planView.wakeHint'),
  };

  const reloadResources = () => {
    hosts.reload();
    clusters.reload();
    probes.reload();
    monitors.reload();
  };

  return <>
    <div className="ops-plan-page" ref={pageRef}>
      <div className="ops-plan-header">
        <div className="ops-plan-header-context">
          <Tag>{t('aiOps.plan')}: {t(stale ? 'common.unknown' : plan.enabled ? 'monitor.enabled' : 'aiOps.paused')}</Tag>
          {manual && <Tag>{t('aiOps.manualSetup')}</Tag>}
        </div>
        <div className="ops-plan-toolbar-actions">
          <Link className="ops-plan-back" to={opsPlanIncidentsPath(plan.id, plansPage, active?.key)}>
            <FileTextOutlined aria-hidden />{t('aiOps.incidents')}
          </Link>
          <span title={setupBlocked ? t(setupBlocked) : undefined}>
            <Button icon={<ThunderboltOutlined />} disabled={!!setupBlocked || runningId != null}
              loading={runningId === plan.id} onClick={() => void run(plan)}>{t(setup.label)}</Button>
          </span>
          <Button type="primary" icon={<EditOutlined />} onClick={() => editPlan()}>{t('aiOps.editPlan')}</Button>
        </div>
      </div>
      <nav className="ops-plan-nav" aria-label={t('aiOps.planView.title')}>
        <Link to={sectionPath()} aria-current={!active ? 'page' : undefined}>{t('aiOps.planView.overview')}</Link>
        {sections.map(section => <Link key={section.key} to={sectionPath(section.key)}
          aria-current={active?.key === section.key ? 'page' : undefined}>{t(section.title)}</Link>)}
      </nav>

      {error && <Alert showIcon type="error" title={error} />}
      {showCurrentSetup && setupBlocked && plan.enabled && setupBlocked !== 'common.loading' && !stale &&
        <p className="ops-plan-action-note">{t(setupBlocked)}</p>}
      {loadError && <Alert showIcon type="warning" title={t('aiOps.plansUnavailable')}
        action={<Button onClick={reload}>{t('common.retry')}</Button>} />}
      {!active ? <div className="ops-plan-grid">
        <div className="ops-plan-primary">
          <PlanCard title={t(sections[3].title)} to={sectionPath('rules')} hint={hints.rules}>
            {(!hostRulePreviews.length && !networkRules.length || anyMonitoring === undefined) && monitoringTag(anyMonitoring)}
            {!!hostRulePreviews.length && <ResourceList items={hostRulePreviews.slice(0, 4)} />}
            {!!networkRules.length && <ResourceList items={networkRules.slice(0, 4)} />}
          </PlanCard>
          {plan.name.trim() !== plan.objective.trim() && <PlanCard title={t(sections[0].title)} to={sectionPath('goal')}>
            <p className="ops-plan-preview">{maskChatSecrets(plan.objective)}</p>
          </PlanCard>}
        </div>
        <aside className="ops-plan-secondary">
          <PlanCard title={t(sections[2].title)} to={sectionPath('scope')} hint={hints.scope}>
            {scopeError && <Tag color="warning">{t('aiOps.planView.scopeSyncFailed')}</Tag>}
            {scopeGroups.map(group => <section className="ops-plan-overview-group" key={group.label}>
              <h5>{group.label}</h5>
              <ResourceList items={group.entries.slice(0, 3)} />
            </section>)}
          </PlanCard>
          <PlanCard title={t(sections[1].title)} to={sectionPath('summary')} hint={hints.summary}>
            {showCurrentSetup && setupStatus}
            <p className="ops-plan-preview">{showCurrentSetup
              ? setupProblem || summaryPreview || summaryState : t('aiOps.manualSetup')}</p>
          </PlanCard>
        </aside>
      </div> : <section className="ops-plan-card ops-plan-section" aria-label={t(active.title)}>
        <h4><active.icon aria-hidden />{t(active.title)}{hints[active.key] &&
          <HelpTip interactive title={hints[active.key]} ariaLabel={t('header.help')} />}</h4>
        {active.key === 'goal' && <p className="ops-plan-text">{maskChatSecrets(plan.objective)}</p>}
        {active.key === 'summary' && <>
          {setupStatus && <div>{setupStatus}</div>}
          {setupError ? <>
            <Alert showIcon type={configStatus === 'CANCELLED' ? 'info' : 'warning'} title={setupProblem} />
            <DiagnosticCode code={setupError} />
          </> : summary.data ? <MarkdownContent content={summary.data} hideImages /> : <p>{summaryState}</p>}
          {summary.error && <Button onClick={summary.reload}>{t('common.retry')}</Button>}
          {sourceSession && !activePlanStates.has(configStatus ?? '') && !sessionBlocked &&
            <Button className="ops-plan-card-link" type="link" disabled={runningId != null}
              onClick={() => void openSetupSession(plan, sourceSession)}>
              {t('aiOps.initializationSession')}<ArrowRightOutlined aria-hidden />
            </Button>}
        </>}
        {active.key === 'scope' && <>
          {scopeError && <>
            <Alert showIcon type="warning" title={t('aiOps.planView.scopeSyncFailed')} />
            <DiagnosticCode code={scopeError} />
          </>}
          {resourceError && <Alert showIcon type="warning" title={t('aiOps.optionsUnavailable')}
            action={<Button onClick={reloadResources}>{t('common.retry')}</Button>} />}
          {scopeGroups.map(group => <section key={group.label}>
            <h5>{group.label}</h5>
            <ResourceList items={group.entries} />
          </section>)}
        </>}
        {active.key === 'rules' && <>
          {!stale && !plan.enabled && <Alert type="info" showIcon title={t('aiOps.planView.pausedTriggers')} />}
          {plan.targetType != null && <section>
            <div>{monitoringTag(hostActive)}</div>
            <OpsRules planId={plan.id} plansPage={plansPage} planEnabled={plan.enabled} hostNames={hostNames} probeNames={probeNames}
              refreshInterval={refreshInterval} onChanged={rules.reload} />
          </section>}
          {hasNetwork && <section className="ops-trigger-source">
            <div className="ops-work-toolbar">
              <h5>{t('aiOps.planView.networkChecks')} <HelpTip interactive title={t('aiOps.planView.networkHint')} ariaLabel={t('header.help')} /></h5>
              <div className="ops-toolbar-actions">
                {(configureWebsiteManually || manual || plan.probeIds.length > 0) && <Button onClick={() => editPlan(configureWebsiteManually)}>
                  {t(configureWebsiteManually ? 'aiOps.manualSetup' : 'aiOps.linkNetworkMonitors')}
                </Button>}
                <Button onClick={() => { monitors.reload(); probes.reload(); }}>{t('common.refresh')}</Button>
              </div>
            </div>
            {monitors.error && <Alert showIcon type="warning" title={t('aiOps.optionsUnavailable')}
              action={<Button onClick={monitors.reload}>{t('common.retry')}</Button>} />}
            {networkRules.length ? <>
              <div>{monitoringTag(networkActive)}</div>
              <ResourceList items={networkRules} />
            </>
              : <div className="ops-stack">
                <div>{monitoringTag(networkActive)}</div>
                {!monitors.stale && <p>{t(monitors.loading ? 'common.loading' : 'aiOps.planView.noNetworkChecks')}</p>}
              </div>}
            {probes.error && networkRules.length > 0 && <Button onClick={probes.reload}>{t('common.retry')}</Button>}
          </section>}
        </>}
      </section>}
      <details className="ops-plan-footer">
        <summary>{t('workspace.moreActions')}</summary>
        <Popconfirm title={t('aiOps.deletePlan')} okText={t('common.delete')} cancelText={t('common.cancel')} onConfirm={() => remove(plan.id)}>
          <Button type="text" danger>{t('common.delete')}</Button>
        </Popconfirm>
      </details>
    </div>
    {editingPlan && <OpsPlanEditor plan={editingPlan} startManual={startManual} close={() => setEditingPlan(undefined)} saved={updated => {
      setEditingPlan(undefined);
      const setupSession = newConfigurationSession(editingPlan, updated);
      if (setupSession) {
        navigate(opsSetupChatPath(setupSession, updated.id, plansPage, active?.key));
        return;
      }
      if (editingPlan.autoConfigure !== false && updated.autoConfigure === false) navigate(sectionPath('rules'));
      reload();
      reloadResources();
      rules.reload();
    }} />}
  </>;
}

function PlanLoader({ id }: { id: number }) {
  const { t } = useTranslation();
  const [params] = useSearchParams();
  const load = useCallback(() => getOpsPlan(id), [id]);
  const plan = useOpsResource(load, 5000);
  return <PageShell title={plan.data ? maskChatSecrets(plan.data.name) : t('aiOps.planView.title')} icon={<AimOutlined />}
    extra={<Link className="ops-plan-back" to={opsPlansPath(readOpsPlansPage(params))}><ArrowLeftOutlined aria-hidden />{t('aiOps.plans')}</Link>}>
    {plan.data ? <PlanWorkspace plan={plan.data} reload={plan.reload} stale={plan.stale} loadError={plan.error} />
      : plan.loading ? <Skeleton active /> : <Alert type="error" showIcon title={t('aiOps.plansUnavailable')}
        action={<Button onClick={plan.reload}>{t('common.retry')}</Button>} />}
  </PageShell>;
}

export default function OpsPlanDetail() {
  const { t } = useTranslation();
  const [params] = useSearchParams();
  const { planId } = useParams();
  const id = Number(planId);
  if (planId && /^[1-9]\d*$/.test(planId) && Number.isSafeInteger(id)) return <PlanLoader key={id} id={id} />;
  return <PageShell title={t('aiOps.planView.title')}>
    <Alert type="warning" showIcon title={t('aiOps.referenceUnavailable')}
      action={<Link to={opsPlansPath(readOpsPlansPage(params))}>{t('aiOps.plans')}</Link>} />
  </PageShell>;
}
