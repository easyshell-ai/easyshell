import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, ConfigProvider, Dropdown, Skeleton, Tooltip, Typography } from 'antd';
import {
  ArrowLeftOutlined, DeleteOutlined, EditOutlined, EllipsisOutlined, HistoryOutlined, PauseCircleOutlined, PlayCircleOutlined, RightOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useParams, useSearchParams } from 'react-router-dom';
import { getChatRun } from '../../api/ai';
import { getOpsPlan, listOpsPlanHosts, listOpsRules, type OpsPlan } from '../../api/aiOps';
import { getClusterList } from '../../api/cluster';
import { getHostList } from '../../api/host';
import MarkdownContent from '../../components/MarkdownContent';
import HelpTip from '../../components/common/HelpTip';
import { useOpsResource } from '../../hooks/useOpsResource';
import PageShell from '../../layouts/PageShell';
import {
  opsOpenIncidentsPath, opsPlanIncidentsPath, opsPlanPath, opsPlansPath, opsSetupChatPath, readOpsPlansPage,
} from '../../router/paths';
import { maskChatSecrets } from '../../utils/chatDisplay';
import OpsPlanEditor from './OpsPlanEditor';
import PlanLifecycleDialog, { PlanSwitchDialog, PlanWake } from './OpsPlanLifecycle';
import OpsRules from './OpsRules';
import OpsStats from './OpsStats';
import OpsAutoApproval from './OpsAutoApproval';
import OpsHostTable from './OpsHostTable';
import OpsIncidentSummary from './OpsIncidentSummary';
import {
  activePlanStates, configurationStatus,
  newConfigurationSession, planOwnerId, setupErrorKey, useOpsPlanActions,
} from './opsPlanActions';
import { opsHostConnection, opsSetupConclusion } from './opsPresentation';
import { planTriggerRows, usePlanTriggers } from './planTriggers';
import { readMonitorReturn } from '../monitor/monitorLocation';
import './ai-ops.css';
import './ops-plan-detail.css';

const sections = ['goal', 'summary', 'scope', 'rules'];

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
  const [retiring, setRetiring] = useState<OpsPlan>();
  const [switching, setSwitching] = useState<OpsPlan>();
  const [rulesRevision, setRulesRevision] = useState(0);
  const plansPage = readOpsPlansPage(params);
  const monitorReturn = readMonitorReturn(params);
  const sectionPath = (section?: string) => opsPlanPath(plan.id, section, plansPage);
  const [editingPlan, setEditingPlan] = useState<OpsPlan>();
  const [startManual, setStartManual] = useState(false);
  const editPlan = (manual = false) => {
    setStartManual(manual);
    setEditingPlan(plan);
  };
  const { run, setupAction, openSetupSession, permissionIssue, runningId, error } = useOpsPlanActions(
    planOwnerId(plan) != null, plansPage, active);
  const setup = setupAction(plan);
  const setupBlocked = stale ? 'aiOps.plansUnavailable' : setup.blocked;
  const sessionBlocked = permissionIssue(plan);
  const editIssue = plan.autoApproveLevels?.length ? sessionBlocked : undefined;
  const hasTargets = plan.targetType != null;
  const hosts = useOpsResource(getHostList, 30000, hasTargets);
  const clusters = useOpsResource(getClusterList, undefined, plan.targetType === 'cluster');
  const loadMembers = useCallback(() => listOpsPlanHosts(plan.id), [plan.id]);
  const members = useOpsResource(loadMembers, 30000, plan.targetType === 'cluster');
  const hasSelectedRule = ['rule', 'triggerId', 'subscriptionId', 'probeId'].some(key => params.has(key));
  const sources = usePlanTriggers(plan);
  const config = plan.configuration;
  const configStatus = configurationStatus(plan);
  const setupInProgress = activePlanStates.has(configStatus ?? '');
  const loadRules = useCallback(() => listOpsRules(plan.id), [plan.id]);
  const rules = useOpsResource(loadRules, setupInProgress ? 15000 : undefined, hasTargets);
  const { reload: reloadRules } = rules;
  const revision = sources.plan && sources.bindings.filter(item => item.rule.source === 'HOST')
    .map(({ rule, row, sub }) => `${rule.legacyRuleId}:${rule.version}:${row.probe.id}:${sub.reason ?? ''}`).sort().join(',');
  const previousRevision = useRef<string>(undefined);
  useEffect(() => {
    if (revision == null || !hasTargets) return;
    if (previousRevision.current != null && previousRevision.current !== revision) reloadRules();
    previousRevision.current = revision;
  }, [hasTargets, reloadRules, revision]);
  const definitions = !rules.stale && !stale ? rules.data?.filter(rule => !rule.deleted) : undefined;
  const manual = plan.autoConfigure === false;
  const configureWebsiteManually = !manual && plan.targetType == null;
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
  const setupProblem = setupError && configStatus !== 'UNKNOWN' ? t(setupErrorKey(setupError)) : '';
  const hostNames = new Map(hosts.data?.map(host => [host.id,
    maskChatSecrets(host.hostname?.trim() || host.ip?.trim() || t('aiOps.hosts'))]));
  const hostById = new Map(hosts.data?.map(host => [host.id, host]));
  const clusterById = new Map(clusters.data?.map(cluster => [String(cluster.id), cluster]));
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
  const resourceError = hasTargets && hosts.error || (clusterScope && (clusters.error || members.error));
  const summaryState = summary.loading && runId ? t('common.loading')
    : summary.error ? t('aiOps.planView.summaryUnavailable') : t(manual && !config ? 'aiOps.manualSetup' : 'aiOps.planView.noSummary');
  const pageRef = useRef<HTMLDivElement>(null);
  const rows = planTriggerRows(hasTargets ? rules.data ?? [] : [], plan.enabled, plan, sources);
  const current = rows.filter(row => row.kind !== 'missing' && !(row.kind === 'host' && row.definition.deleted));
  const known = !stale && !sources.stale && !sources.loading && !sources.overflow && (!hasTargets || !!definitions);
  const activeCount = known && current.every(row => 'active' in row && row.active != null)
    ? current.filter(row => 'active' in row && row.active).length : undefined;
  const monitorCount = new Set(sources.bindings.map(binding => binding.row.probe.id)).size;
  const setupWithoutRules = known && configStatus === 'COMPLETED' && current.length === 0 && !manual;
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
    sources.reload();
  };

  const hasHistory = !!(sourceSession || configStatus || setupError);
  const objective = maskChatSecrets(plan.objective.trim());
  const name = maskChatSecrets(plan.name.trim());
  const showSetupError = setupError && !manual && configStatus === 'FAILED';
  return <div className="ops-plan-page" ref={pageRef}>
    {switching && <PlanSwitchDialog plans={[switching]} enabled={!switching.enabled} close={() => setSwitching(undefined)}
      saved={() => { reload(); sources.reload(); }} />}
    {retiring && <PlanLifecycleDialog retire plan={retiring} close={() => setRetiring(undefined)}
      saved={() => navigate(opsPlansPath(plansPage), { replace: true })} />}
    <PageShell
      icon={<Link className="ops-plan-back" to={opsPlansPath(plansPage)} aria-label={t('aiOps.plans')} title={t('aiOps.plans')}>
        <ArrowLeftOutlined aria-hidden />
      </Link>}
      title={<><span>{name}</span>
        <span className="ops-plan-state" data-tone={stale ? 'unknown' : plan.enabled ? 'active' : undefined}>
          {t(stale ? 'common.unknown' : plan.enabled ? 'security.schedules.enabled' : 'aiOps.paused')}
        </span></>}
      extra={<div className="ops-plan-toolbar-actions">
        {monitorReturn && <Link to={monitorReturn}><ArrowLeftOutlined aria-hidden /> {t('monitor.title')}</Link>}
        <PlanWake plan={plan} disabled={stale || !!sessionBlocked} saved={() => { reload(); sources.reload(); }} />
        <Button icon={plan.enabled ? <PauseCircleOutlined /> : <PlayCircleOutlined />}
          disabled={stale || !!sessionBlocked || plan.version == null} onClick={() => setSwitching(plan)}>
          {t(plan.enabled ? 'listTools.pause' : 'listTools.enable')}
        </Button>
        <Link to={opsPlanIncidentsPath(plan.id, plansPage, active)}><HistoryOutlined aria-hidden />{t('aiOps.incidents')}</Link>
        <Tooltip title={editIssue && t(editIssue)}>
          <Button icon={<EditOutlined />} disabled={!!editIssue} onClick={() => editPlan()}>{t('aiOps.editPlan')}</Button>
        </Tooltip>
        <Dropdown trigger={['click']} menu={{ items: [
          { key: 'delete', danger: true, icon: <DeleteOutlined />, label: t('common.delete'),
            disabled: stale || !!sessionBlocked, onClick: () => setRetiring(plan) },
        ] }}>
          <Button icon={<EllipsisOutlined />} aria-label={t('workspace.moreActions')} />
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
          settings={{ version: plan.version, approvalRevision: plan.approvalRevision,
            levels: plan.autoApproveLevels ?? [], incidentScriptLevels: plan.incidentScriptLevels }} />}
      </div>
      <OpsStats items={[
        ...(hasTargets ? [
          { label: t('aiOps.targetHosts'), value: scopeKnown ? hostRows.length : undefined },
          { label: t('cluster.stats.onlineHosts'), value: online, tone: 'active' as const },
        ] : [
          { label: t('monitor.summary.total'), value: known ? monitorCount : undefined },
          { label: t('aiOps.missingMonitors'), value: known ? rows.filter(row => row.kind === 'missing' && row.target).length : undefined },
        ]),
        { label: t('aiOps.activeRules'), value: activeCount, total: known ? current.length : undefined },
        { label: t('aiOps.openIncidents'), value: stale ? undefined : plan.firingIncidents, tone: 'warning',
          to: opsOpenIncidentsPath(plan.id, plansPage, active) },
      ]} />
      {!stale && plan.latestIncident?.planId === plan.id && <OpsIncidentSummary incident={plan.latestIncident} />}
      <section className="ops-plan-sheet ops-plan-triggers" data-section="rules">
          {!stale && !plan.enabled && <p className="ops-plan-muted">{t('aiOps.planView.pausedTriggers')}</p>}
          <OpsRules key={rulesRevision} planId={plan.id} plansPage={plansPage} plan={plan}
            planEnabled={plan.enabled} planStale={stale} hostNames={hostNames} hostIds={scopeKnown ? ids : undefined}
            rows={rows} sources={sources}
            clusterNames={new Map([...clusterById].map(([id, cluster]) => [id, maskChatSecrets(cluster.name)]))}
            resource={rules} networkAction={(configureWebsiteManually || plan.probeIds.length > 0
              || manual && (!hasTargets || !!plan.networkTargets?.length)) &&
              <Button disabled={!!editIssue} onClick={() => editPlan(configureWebsiteManually)}>
                {t(configureWebsiteManually ? 'aiOps.manualSetup' : 'aiOps.linkNetworkMonitors')}
              </Button>} />
      </section>
      {hasTargets && <OpsHostTable rows={hostRows} rules={known ? current : undefined} loading={hosts.loading || clusterScope && members.loading}
        reload={() => { reloadResources(); rules.reload(); }}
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
              {manual && !setupInProgress && configStatus !== 'UNKNOWN' && <span>{t('aiOps.manualSetup')}</span>}
              {(summaryOpen || !manual || setupInProgress || configStatus === 'UNKNOWN') && configStatus &&
                <span className={configStatus === 'FAILED' || setupWithoutRules ? 'ops-setup-failed' : undefined}>
                  {setupWithoutRules ? t('opsPlanForm.noTriggers') : t(`aiOps.status.${configStatus}`, { defaultValue: configStatus })}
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
            {sourceSession && !setupInProgress && configStatus !== 'UNKNOWN' && !sessionBlocked &&
              <Button type="link" disabled={runningId != null} onClick={() => void openSetupSession(plan, sourceSession)}>
                {t('aiOps.initializationSession')}
              </Button>}
          </div>}
      </section>
    </PageShell>
    {editingPlan && <OpsPlanEditor plan={editingPlan} startManual={startManual} approvalDisabled={!!sessionBlocked || stale}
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
  const plan = useOpsResource(load, 15000);
  const monitorReturn = readMonitorReturn(params);
  if (plan.data) return <PlanWorkspace plan={plan.data} reload={plan.reload} stale={plan.stale} loadError={plan.error} />;
  return <PageShell title={t('aiOps.planView.title')}
    extra={<Link className="ops-plan-back" to={monitorReturn ?? opsPlansPath(readOpsPlansPage(params))}>
      <ArrowLeftOutlined aria-hidden />{t(monitorReturn ? 'monitor.title' : 'aiOps.plans')}</Link>}>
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
