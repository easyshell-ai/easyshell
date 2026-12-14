import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import { Alert, Button, ConfigProvider, Dropdown, Modal, Skeleton, Tooltip, Typography } from 'antd';
import {
  ArrowLeftOutlined, DeleteOutlined, EllipsisOutlined, ReloadOutlined, RightOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useParams, useSearchParams } from 'react-router-dom';
import { getChatRun } from '../../api/ai';
import { getOpsPlan, listOpsPlanHosts, listOpsPlanMonitors, listOpsRules, type OpsPlan } from '../../api/aiOps';
import { getClusterList } from '../../api/cluster';
import { getHostList } from '../../api/host';
import { getMonitorProbes } from '../../api/monitor';
import MarkdownContent from '../../components/MarkdownContent';
import HelpTip from '../../components/common/HelpTip';
import { useOpsResource } from '../../hooks/useOpsResource';
import PageShell from '../../layouts/PageShell';
import {
  monitorProbePath, opsOpenIncidentsPath, opsPlanIncidentsPath, opsPlanPath, opsPlansPath, opsSetupChatPath, readOpsPlansPage,
} from '../../router/paths';
import { maskChatSecrets } from '../../utils/chatDisplay';
import OpsPlanEditor from './OpsPlanEditor';
import OpsRules from './OpsRules';
import OpsStats from './OpsStats';
import OpsAutoApproval from './OpsAutoApproval';
import OpsHostTable from './OpsHostTable';
import {
  activePlanStates, configurationStatus,
  newConfigurationSession, planOwnerId, setupErrorKey, useOpsPlanActions,
} from './opsPlanActions';
import { opsComparator, opsHostConnection, opsSetupConclusion } from './opsPresentation';
import { opsNetworkMetricLabels, opsProbeWakeup } from './opsProbeWakeup';
import './ai-ops.css';
import './ops-plan-detail.css';

const sections = ['goal', 'summary', 'scope', 'rules'];
const networkKinds = new Set(['HTTP', 'TCP', 'PING', 'BANDWIDTH']);
const tcpAddress = /^(?:\[[^\]]+\]|[^:]+):\d+$/;

type PlanResource = { key: string | number; name: string; href?: string; description?: string; note?: ReactNode; status?: ReactNode };

function ResourceList({ items }: { items: PlanResource[] }) {
  return <ul className="ops-plan-resources">{items.map(item => <li key={item.key}>
    <div className="ops-plan-resource-copy">
      {item.href
        ? <Link className="ops-plan-resource-link" to={item.href}>{item.name}</Link>
        : <span className="ops-plan-resource-name">{item.name}</span>}
      {item.description && <span>{item.description}</span>}
      {item.note && <span className="ops-plan-muted">{item.note}</span>}
    </div>
    {item.status}
  </li>)}</ul>;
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
  const active = sections.find(key => key === params.get('section'));
  const [modal, contextHolder] = Modal.useModal();
  const [rulesRevision, setRulesRevision] = useState(0);
  const plansPage = readOpsPlansPage(params);
  const sectionPath = (section?: string) => opsPlanPath(plan.id, section, plansPage);
  const [editingPlan, setEditingPlan] = useState<OpsPlan>();
  const [startManual, setStartManual] = useState(false);
  const editPlan = (manual = false) => {
    setStartManual(manual);
    setEditingPlan(plan);
  };
  const { run, remove, setupAction, openSetupSession, permissionIssue, runningId, error } = useOpsPlanActions(reload,
    planOwnerId(plan) != null, () => navigate(opsPlansPath(plansPage), { replace: true }), plansPage, active);
  const setup = setupAction(plan);
  const setupBlocked = stale ? 'aiOps.plansUnavailable' : setup.blocked;
  const sessionBlocked = permissionIssue(plan);
  const editIssue = plan.autoApproveLevels?.length ? sessionBlocked : undefined;
  const hosts = useOpsResource(getHostList, 30000);
  const clusters = useOpsResource(getClusterList, undefined, plan.targetType === 'cluster');
  const loadMembers = useCallback(() => listOpsPlanHosts(plan.id), [plan.id]);
  const members = useOpsResource(loadMembers, 30000, plan.targetType === 'cluster');
  const hasSelectedRule = params.has('rule');
  const probes = useOpsResource(getMonitorProbes, hasSelectedRule && plan.enabled ? 15000 : undefined);
  const config = plan.configuration;
  const configStatus = configurationStatus(plan);
  const refreshInterval = plan.enabled ? 5000 : undefined;
  const loadRules = useCallback(() => listOpsRules(plan.id), [plan.id]);
  const rules = useOpsResource(loadRules, refreshInterval, plan.targetType != null);
  const definitions = !rules.stale && !stale ? rules.data?.filter(rule => !rule.deleted) : undefined;
  const loadMonitors = useCallback(() => listOpsPlanMonitors(plan.id), [plan.id]);
  const monitors = useOpsResource(loadMonitors, refreshInterval);
  const manual = plan.autoConfigure === false;
  const configureWebsiteManually = !manual && plan.targetType == null;
  const setupInProgress = activePlanStates.has(configStatus ?? '');
  const runId = config?.status === 'COMPLETED' ? config.runId : undefined;
  const loadSummary = useCallback(async () => {
    if (!runId) return { code: 200, message: '', data: '' };
    const response = await getChatRun(runId);
    const snapshot = response.data;
    return { ...response, data: snapshot?.sessionId === config?.sessionId && snapshot?.runId === runId
      && snapshot.status === 'COMPLETED' ? maskChatSecrets(opsSetupConclusion(snapshot)) : '' };
  }, [config?.sessionId, runId]);
  const sourceSession = config?.sessionId || plan.initializationSessionId;
  const summaryOpen = active === 'summary';
  const summary = useOpsResource(loadSummary, undefined, summaryOpen && !!runId);
  const setupError = config?.error;
  const scopeError = plan.lastError && plan.lastError !== setupError ? plan.lastError : undefined;
  const setupProblem = setupError ? t(setupErrorKey(setupError)) : '';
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
  const unavailable = t('aiOps.referenceUnavailable');
  const undisclosed = (loading: boolean, error: boolean) => loading
    ? t('common.loading') : error ? t('common.requestFailed') : unavailable;
  const clusterScope = plan.targetType === 'cluster';
  const ids = clusterScope ? members.data : plan.targetIds;
  const hostRows = [...new Set(ids)].map(id => ({
    id, name: hostNames.get(id) ?? undisclosed(hosts.loading, hosts.error), host: hostById.get(id),
  }));
  const scopeKnown = !stale && (!clusterScope || !!members.data && !members.stale);
  const online = scopeKnown && !hosts.stale && hostRows.every(row => opsHostConnection(row.host) != null)
    ? hostRows.filter(row => opsHostConnection(row.host) === 1).length : undefined;
  const probeResources: PlanResource[] = configuredProbes.map(id => {
    const probe = monitorById.get(id) ?? probeById.get(id);
    if (!probe) return { key: id, name: undisclosed(probes.loading, probes.error) };
    const bound = bindings.get(id);
    return { key: id, name: maskChatSecrets(probe.name), href: monitorProbePath(id, plan.id, plansPage, active === 'scope' ? 'scope' : 'rules'),
      description: probe.target !== probe.name ? maskChatSecrets(probe.target) : undefined, note: bound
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
    const unit = metric?.[1];
    const threshold = condition
      ? `${metric ? t(metric[0]) : condition.metric} ${opsComparator(condition.comparator)} ${condition.threshold}${unit === '%' ? '%' : unit ? ` ${unit}` : ''}`
      : t('aiOps.planView.conditionUnavailable');
    const protocol = probe.kind === 'HTTP' && condition?.metric === 'status_code' ? undefined
      : t(`monitor.kind.${probe.kind}`, { defaultValue: probe.kind });
    const switchLabel = plan.enabled && !stale && !monitors.stale && monitorById.has(id) && !networkActivity(id)
      ? t(probe.enabled ? 'aiOps.ruleSwitchOn' : 'aiOps.ruleSwitchOff') : undefined;
    return { ...item,
      note: <><span className="ops-network-condition">{[protocol, threshold, switchLabel,
        probe.intervalSeconds === 60 ? t('aiOps.planView.everyMinute') : t('aiOps.planView.frequency', { seconds: probe.intervalSeconds })]
        .filter(Boolean).join(' · ')}</span>
        {item.note && <span>{item.note}</span>}</>,
      status: activityState(networkActivity(id)) };
  });
  const resourceError = hosts.error || (clusterScope && (clusters.error || members.error))
    || probes.error || monitors.error;
  const summaryState = summary.loading && runId ? t('common.loading')
    : summary.error ? t('aiOps.planView.summaryUnavailable') : t(manual && !config ? 'aiOps.manualSetup' : 'aiOps.planView.noSummary');
  const monitoredAddresses = new Set(monitors.data?.filter(monitor => networkKinds.has(monitor.kind)
    // An existing TCP monitor can report a host alone; that does not cover a host-only ping target.
    && (monitor.kind !== 'TCP' || tcpAddress.test(monitor.target))).map(monitor => monitor.target));
  const missingMonitorStatus = stale || monitors.stale ? 'aiOps.monitoringUnconfirmed'
    : !monitors.data ? 'common.loading' : 'aiOps.planView.monitorNotConfigured';
  const networkScope = [...networkRules, ...(plan.networkTargets ?? [])
    .filter(address => !monitoredAddresses.has(address))
    .map(address => ({ key: address, name: maskChatSecrets(address), note: t(missingMonitorStatus) }))];
  const pageRef = useRef<HTMLDivElement>(null);
  const hasTargets = plan.targetType != null;
  const activeRules = definitions && (!plan.enabled || definitions.every(rule => rule.activeInstanceCount != null))
    ? definitions.filter(rule => plan.enabled && rule.enabled && !!rule.activeInstanceCount).length : undefined;
  const networkKnown = !stale && !monitors.stale && !!monitors.data;
  const activeMonitors = networkKnown && configuredProbes.every(id => networkActivity(id) != null)
    ? configuredProbes.filter(networkActivity).length : undefined;
  useEffect(() => {
    // Existing links from the list, conversations and monitoring still address individual sections.
    if (active === 'rules' && hasSelectedRule) return;
    const section = active === 'scope' && !hasTargets ? 'rules' : active;
    if (!section || section === 'goal') pageRef.current?.closest('main')?.scrollTo?.({ top: 0 });
    else pageRef.current?.querySelector(`[data-section="${section}"]`)?.scrollIntoView?.({ block: 'nearest' });
  }, [active, hasSelectedRule, hasTargets]);

  const reloadResources = () => {
    hosts.reload();
    members.reload();
    clusters.reload();
    probes.reload();
    monitors.reload();
  };

  const hasHistory = !!(sourceSession || configStatus || setupError);
  const objective = maskChatSecrets(plan.objective.trim());
  const name = maskChatSecrets(plan.name.trim());
  const showSetupError = setupError && !manual && configStatus === 'FAILED';
  return <div className="ops-plan-page" ref={pageRef}>
    {contextHolder}
    <PageShell
      icon={<Link className="ops-plan-back" to={opsPlansPath(plansPage)} aria-label={t('aiOps.plans')} title={t('aiOps.plans')}>
        <ArrowLeftOutlined aria-hidden />
      </Link>}
      title={<><span>{name}</span>
        <span className="ops-plan-state" data-tone={stale ? 'unknown' : plan.enabled ? 'active' : undefined}>
          {t(stale ? 'common.unknown' : plan.enabled ? 'security.schedules.enabled' : 'aiOps.paused')}
        </span></>}
      extra={<div className="ops-plan-toolbar-actions">
        <Link to={opsPlanIncidentsPath(plan.id, plansPage, active)}>{t('aiOps.incidents')}</Link>
        <Tooltip title={editIssue && t(editIssue)}>
          <Button type="primary" disabled={!!editIssue} onClick={() => editPlan()}>{t('aiOps.editPlan')}</Button>
        </Tooltip>
        <Dropdown trigger={['click']} menu={{ items: [
          { key: 'delete', danger: true, icon: <DeleteOutlined />, label: t('common.delete'), onClick: () => {
            modal.confirm({ title: t('aiOps.deletePlan'), content: name, okText: t('common.delete'),
              cancelText: t('common.cancel'), okButtonProps: { danger: true }, focusable: { autoFocusButton: 'cancel' },
              onOk: () => remove(plan.id) });
          } },
        ] }}>
          <Button type="text" icon={<EllipsisOutlined />} aria-label={t('workspace.moreActions')} />
        </Dropdown>
      </div>}>
      {error && <Alert showIcon type="error" title={error} />}
      {loadError && <Alert showIcon type="warning" title={t('aiOps.plansUnavailable')}
        action={<Button onClick={reload}>{t('common.retry')}</Button>} />}
      {scopeError && <>
        <Alert showIcon type="warning" title={t('aiOps.planView.scopeSyncFailed')} />
        <DiagnosticCode code={scopeError} />
      </>}
      {resourceError && <Alert showIcon type="warning" title={t('aiOps.optionsUnavailable')}
        action={<Button onClick={reloadResources}>{t('common.retry')}</Button>} />}
      <div className="ops-plan-intro">
        {objective && name !== objective && <Typography.Paragraph className="ops-plan-objective"
          ellipsis={active === 'goal' ? false : { rows: 3, expandable: 'collapsible' }}>{objective}</Typography.Paragraph>}
        {plan.version != null && <OpsAutoApproval planId={plan.id} disabled={!!sessionBlocked || stale} reload={reload}
          settings={{ version: plan.version, levels: plan.autoApproveLevels ?? [] }} />}
      </div>
      <OpsStats items={[
        ...(hasTargets ? [
          { label: t('aiOps.targetHosts'), value: scopeKnown ? hostRows.length : undefined },
          { label: t('cluster.stats.onlineHosts'), value: online, tone: 'active' as const },
          { label: t('aiOps.activeRules'), value: activeRules, total: definitions?.length },
        ] : [
          { label: t('monitor.summary.total'), value: networkKnown ? configuredProbes.length : undefined },
          { label: t('aiOps.activeMonitors'), value: activeMonitors, tone: 'active' as const },
          { label: t('aiOps.missingMonitors'), value: networkKnown ? networkScope.length - networkRules.length : undefined },
        ]),
        { label: t('aiOps.openIncidents'), value: stale ? undefined : plan.firingIncidents, tone: 'warning',
          to: opsOpenIncidentsPath(plan.id, plansPage, active) },
      ]} />
      <section className="ops-plan-sheet ops-plan-triggers" data-section="rules">
          {!stale && !plan.enabled && <p className="ops-plan-muted">{t('aiOps.planView.pausedTriggers')}</p>}
          {plan.targetType != null && <OpsRules key={rulesRevision} planId={plan.id} plansPage={plansPage}
            planEnabled={plan.enabled} planStale={stale} hostNames={hostNames} probeNames={probeNames}
            probeTimes={!probes.stale ? new Map(probes.data?.map(probe => [probe.id, probe.lastRunAt])) : undefined}
            resource={rules} />}
          {hasNetwork && <section className="ops-trigger-source">
            <div className="ops-work-toolbar">
              <h4>{t('aiOps.planView.networkChecks')} <HelpTip interactive title={t('aiOps.planView.networkHint')} ariaLabel={t('header.help')} /></h4>
              <div className="ops-toolbar-actions">
                <Button type="text" aria-label={t('common.refresh')} title={t('common.refresh')} icon={<ReloadOutlined />}
                  onClick={() => { monitors.reload(); probes.reload(); }} />
                {(configureWebsiteManually || manual || plan.probeIds.length > 0) && <Button disabled={!!editIssue} onClick={() => editPlan(configureWebsiteManually)}>
                  {t(configureWebsiteManually ? 'aiOps.manualSetup' : 'aiOps.linkNetworkMonitors')}
                </Button>}
              </div>
            </div>
            {networkScope.length ? <ResourceList items={networkScope} />
              : !monitors.stale && <p className="ops-plan-muted">{t(monitors.loading ? 'common.loading' : 'aiOps.planView.noNetworkChecks')}</p>}
          </section>}
      </section>
      {hasTargets && <OpsHostTable rows={hostRows} rules={definitions} loading={hosts.loading || clusterScope && members.loading}
        reload={() => { hosts.reload(); members.reload(); clusters.reload(); rules.reload(); }}
        clusters={clusterScope && <div className="ops-plan-clusters">
          {t('aiOps.clusters')}<HelpTip interactive title={t('aiOps.planView.scopeHint')} ariaLabel={t('header.help')} />
          {plan.targetIds.map(id => {
            const cluster = clusterById.get(id);
            return cluster ? <Link key={id} to={`/cluster/${cluster.id}`}>{maskChatSecrets(cluster.name)}</Link>
              : <span key={id}>{undisclosed(clusters.loading, clusters.error)}</span>;
          })}
        </div>} />}
      <section className="ops-plan-sheet ops-plan-setup" data-section="summary">
          <div className="ops-work-toolbar">
            <div className="ops-plan-setup-label">
              {hasHistory ? <Link to={sectionPath(summaryOpen ? undefined : 'summary')} aria-expanded={summaryOpen}>
                <RightOutlined aria-hidden rotate={summaryOpen ? 90 : 0} />{t('aiOps.planView.aiSummary')}
              </Link> : <span>{t('aiOps.setupMethod')}</span>}
              {manual && !setupInProgress && <span>{t('aiOps.manualSetup')}</span>}
              {(summaryOpen || !manual || setupInProgress) && configStatus &&
                <span className={configStatus === 'FAILED' ? 'ops-setup-failed' : undefined}>
                  {t(`aiOps.status.${configStatus}`, { defaultValue: configStatus })}
                </span>}
            </div>
            <Tooltip title={setupBlocked ? t(setupBlocked) : undefined}>
              <Button type="text" disabled={!!setupBlocked || runningId != null} loading={runningId === plan.id}
                onClick={() => void run(plan)}>{t(setup.label)}</Button>
            </Tooltip>
          </div>
          {setupBlocked && plan.enabled && setupBlocked !== 'common.loading' && !stale &&
            <p className="ops-plan-muted">{t(setupBlocked)}</p>}
          {(summaryOpen || showSetupError) && setupProblem && <p>{setupProblem}</p>}
          {summaryOpen && hasHistory && <div className="ops-plan-summary">
            {setupError ? <DiagnosticCode code={setupError} />
              : summary.data ? <MarkdownContent content={summary.data} hideImages />
                : !setupInProgress && <p className="ops-plan-muted">{summaryState}</p>}
            {summary.error && <Button onClick={summary.reload}>{t('common.retry')}</Button>}
            {sourceSession && !setupInProgress && !sessionBlocked &&
              <Button type="link" disabled={runningId != null} onClick={() => void openSetupSession(plan, sourceSession)}>
                {t('aiOps.initializationSession')}
              </Button>}
          </div>}
      </section>
    </PageShell>
    {editingPlan && <OpsPlanEditor plan={editingPlan} startManual={startManual} approvalDisabled={!!sessionBlocked}
      close={() => setEditingPlan(undefined)} saved={updated => {
      setEditingPlan(undefined);
      const setupSession = newConfigurationSession(editingPlan, updated);
      if (setupSession) {
        navigate(opsSetupChatPath(setupSession, updated.id, plansPage, active));
        return;
      }
      if (editingPlan.autoConfigure !== false && updated.autoConfigure === false) navigate(sectionPath('rules'));
      reload();
      reloadResources();
      rules.reload();
      setRulesRevision(value => value + 1);
    }} />}
  </div>;
}

function PlanLoader({ id }: { id: number }) {
  const { t } = useTranslation();
  const [params] = useSearchParams();
  const load = useCallback(() => getOpsPlan(id), [id]);
  const plan = useOpsResource(load, 5000);
  if (plan.data) return <PlanWorkspace plan={plan.data} reload={plan.reload} stale={plan.stale} loadError={plan.error} />;
  return <PageShell title={t('aiOps.planView.title')}
    extra={<Link className="ops-plan-back" to={opsPlansPath(readOpsPlansPage(params))}><ArrowLeftOutlined aria-hidden />{t('aiOps.plans')}</Link>}>
    {plan.loading ? <Skeleton active /> : <Alert type="error" showIcon title={t('aiOps.plansUnavailable')}
        action={<Button onClick={plan.reload}>{t('common.retry')}</Button>} />}
  </PageShell>;
}

export default function OpsPlanDetail() {
  const { t } = useTranslation();
  const [params] = useSearchParams();
  const { planId } = useParams();
  const id = Number(planId);
  if (planId && /^[1-9]\d*$/.test(planId) && Number.isSafeInteger(id)) {
    return <ConfigProvider button={{ autoInsertSpace: false }}><PlanLoader key={id} id={id} /></ConfigProvider>;
  }
  return <PageShell title={t('aiOps.planView.title')}>
    <Alert type="warning" showIcon title={t('aiOps.referenceUnavailable')}
      action={<Link to={opsPlansPath(readOpsPlansPage(params))}>{t('aiOps.plans')}</Link>} />
  </PageShell>;
}
