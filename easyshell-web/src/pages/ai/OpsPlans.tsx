import { lazy, Suspense, useCallback, useEffect, useState } from 'react';
import { Alert, Button, Card, Dropdown, Modal, Table, Tooltip } from 'antd';
import { DeleteOutlined, EllipsisOutlined, RightOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useSearchParams } from 'react-router-dom';
import { listOpsPlans, type OpsPlan } from '../../api/aiOps';
import OpsListToolbar from './OpsListToolbar';
import OpsStats from './OpsStats';
import { useOpsResource } from '../../hooks/useOpsResource';
import { useMediaQuery } from '../../hooks/useResponsive';
import { opsOpenIncidentsPath, opsPlanPath, opsSetupChatPath, readOpsPlansPage } from '../../router/paths';
import PlanLifecycleDialog, { PlanWake } from './OpsPlanLifecycle';
import OpsCompactList, { opsListPageSize } from './OpsCompactList';
import { activePlanStates, configurationStatus, newConfigurationSession, planOwnerId, useOpsPlanActions } from './opsPlanActions';
import './ops-plan-detail.css';

const OpsPlanEditor = lazy(() => import('./OpsPlanEditor'));

export default function OpsPlans() {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const mobile = useMediaQuery('(max-width: 991px)');
  const plans = useOpsResource(listOpsPlans, 5000);
  const [retiring, setRetiring] = useState<OpsPlan>();
  const [pageEditor, setEditor] = useState<{ plan: OpsPlan | null }>();
  const [params, setParams] = useSearchParams();
  const startManual = params.get('create') === 'manual' && params.get('tab') !== 'operations';
  const editor = startManual ? { plan: null } : pageEditor;
  const closeEditor = () => {
    setEditor(undefined);
    if (startManual) {
      const next = new URLSearchParams(params);
      next.delete('create');
      setParams(next, { replace: true });
    }
  };
  const [query, setQuery] = useState('');
  const [filter, setFilter] = useState(0);
  const term = query.trim().toLowerCase();
  const all = plans.data ?? [];
  const groups = [all, all.filter(plan => plan.enabled), all.filter(plan => (plan.firingIncidents ?? 0) > 0),
    all.filter(plan => plan.autoConfigure !== false && configurationStatus(plan) === 'FAILED')];
  const visiblePlans = groups[filter].filter(plan =>
    !term || [plan.name, plan.objective].some(text => text.toLowerCase().includes(term)));
  const empty = t(term || filter ? 'host.noMatchingRecords' : 'aiOps.noPlans');
  const requestedPage = readOpsPlansPage(params);
  const page = plans.data ? Math.min(requestedPage, Math.max(1, Math.ceil(visiblePlans.length / opsListPageSize))) : requestedPage;
  const { run, runningId, setupAction, permissionIssue, error } = useOpsPlanActions(
    plans.data?.some(plan => planOwnerId(plan) != null) ?? false, page);
  const setPage = useCallback((nextPage: number, replace = false) => {
    setParams(previous => {
      const next = new URLSearchParams(previous);
      if (nextPage > 1) next.set('plansPage', String(nextPage));
      else next.delete('plansPage');
      return next;
    }, { replace });
  }, [setParams]);
  useEffect(() => {
    if (!plans.error && page !== requestedPage) setPage(page, true);
  }, [page, plans.error, requestedPage, setPage]);

  const planLink = (plan: OpsPlan) => <Link className="ops-plan-list-link" to={opsPlanPath(plan.id, undefined, page)}>
    <span>{plan.name}</span><RightOutlined aria-hidden />
  </Link>;
  const faultCount = (plan: OpsPlan) => !plans.stale && !!plan.firingIncidents &&
    <Link className="ops-setup-failed" to={opsOpenIncidentsPath(plan.id, page)}>
      {t('aiOps.firingCount', { count: plan.firingIncidents })}
    </Link>;
  const enabledState = (plan: OpsPlan) => <span className="ops-plan-state" data-tone={plans.stale ? 'unknown' : plan.enabled ? 'active' : undefined}>
    {t(plans.stale ? 'common.unknown' : plan.enabled ? 'security.schedules.enabled' : 'aiOps.paused')}
    {!mobile && faultCount(plan)}
  </span>;
  const configuration = (plan: OpsPlan) => {
    const status = configurationStatus(plan);
    if (plan.autoConfigure === false && status !== 'UNKNOWN' && !activePlanStates.has(status ?? '')) return t('aiOps.manualSetup');
    if (!status) return t('ai.config.title');
    return <span className={status === 'FAILED' ? 'ops-setup-failed' : undefined}>
      {t('ai.config.title')} · {t(`aiOps.status.${status}`, { defaultValue: status })}
    </span>;
  };
  const actions = (plan: OpsPlan) => {
    const { label, blocked } = setupAction(plan);
    const issue = plans.stale ? 'aiOps.plansUnavailable' : blocked;
    const editIssue = plan.autoApproveLevels?.length ? permissionIssue(plan) : undefined;
    const status = configurationStatus(plan);
    const showSetup = status === 'UNKNOWN' || activePlanStates.has(status ?? '')
      || (plan.enabled && plan.autoConfigure !== false && (!status || status === 'FAILED'));
    return <div className="ops-row-actions">
      {showSetup ? <Tooltip title={issue ? t(issue) : undefined}>
        <Button type="text" className="ops-row-action" size="small" loading={runningId === plan.id} disabled={!!issue || runningId != null}
          onClick={() => void run(plan)}>{t(label)}</Button>
      </Tooltip> : <Link className="ops-row-action" to={opsPlanPath(plan.id, 'rules', page)}>{t('aiOps.planView.wakeRules')}</Link>}
      <Tooltip title={editIssue && t(editIssue)}>
        <Button type="text" size="small" disabled={!!editIssue} onClick={() => setEditor({ plan })}>{t('common.edit')}</Button>
      </Tooltip>
      <Dropdown trigger={['click']} menu={{ items: [
        showSetup ? { key: 'rules', label: <Link to={opsPlanPath(plan.id, 'rules', page)}>{t('aiOps.planView.wakeRules')}</Link> }
          : { key: 'setup', label: t(label), title: issue ? t(issue) : undefined, disabled: !!issue || runningId != null, onClick: () => void run(plan) },
        { type: 'divider' },
        { key: 'delete', danger: true, icon: <DeleteOutlined />, label: t('common.delete'),
          disabled: plans.stale || !!permissionIssue(plan), onClick: () => setRetiring(plan) },
      ] }}>
        <Button type="text" size="small" icon={<EllipsisOutlined />} aria-label={`${t('common.actions')} · ${plan.name}`} />
      </Dropdown>
      {showSetup && blocked && blocked !== 'common.loading' && !plans.stale &&
        <small className="ops-action-note">{t(blocked)}</small>}
    </div>;
  };
  const scope = (plan: OpsPlan) => [
    plan.targetType == null ? null : plan.targetType === 'cluster' ? `${t('aiOps.clusters')} ${plan.targetIds.length}`
      : t('security.invest.launch.clusterHostCount', { count: plan.targetIds.length }),
    plan.probeIds.length ? `${t('aiOps.planView.networkChecks')} ${plan.probeIds.length}` : null,
  ].filter(Boolean).join(' · ') || t('aiOps.networkOnly');

  return <div className="ops-stack">
    {retiring && <PlanLifecycleDialog retire plan={retiring} close={() => setRetiring(undefined)} saved={plans.reload} />}
    <OpsStats items={[
      { label: t('aiOps.allPlans') },
      { label: t('security.schedules.enabled'), tone: 'active' as const },
      { label: t('aiOps.affectedPlans'), tone: 'warning' as const },
      { label: t('aiOps.setupFailures'), tone: 'error' as const },
    ].map((item, index) => ({ ...item, value: plans.stale || !plans.data || index === 2 && all.some(plan => plan.firingIncidents == null)
      ? undefined : groups[index].length }))}
    selected={filter} onSelect={index => { setFilter(index); if (page !== 1) setPage(1, true); }} />
    <OpsListToolbar search={t('aiOps.searchPlans')} query={query} onSearch={value => {
      setQuery(value);
      if (page !== 1) setPage(1, true);
    }} refresh={plans.reload} create={() => setEditor({ plan: null })} label={t('aiOps.newPlan')} />
    {plans.error && <Alert showIcon type="error" title={t('aiOps.plansUnavailable')}
      action={<Button onClick={plans.reload}>{t('common.retry')}</Button>} />}
    {error && <Alert showIcon type="error" title={error} />}
    {mobile ? <OpsCompactList items={visiblePlans} loading={plans.loading} empty={empty}
      page={page} onPageChange={setPage}
      itemKey={plan => plan.id} renderItem={plan => <article className="ops-record">
        <div className="ops-record-main">{planLink(plan)}{enabledState(plan)}</div>
        <div className="ops-record-meta">
          <PlanWake plan={plan} disabled={plans.stale || !!permissionIssue(plan)} saved={plans.reload} />
          <span>{scope(plan)}</span>
          <span>{configuration(plan)}</span>
          {faultCount(plan)}
        </div>
        {plan.name.trim() !== plan.objective.trim() && <p className="ops-record-preview">{plan.objective}</p>}
        <div className="ops-record-actions">{actions(plan)}</div>
      </article>} /> : <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
      <Table<OpsPlan> rowKey="id" loading={plans.loading} dataSource={visiblePlans} tableLayout="fixed"
        locale={{ emptyText: empty }}
        pagination={{ current: page, pageSize: opsListPageSize, hideOnSinglePage: true, showSizeChanger: false, onChange: nextPage => setPage(nextPage) }} columns={[
          { title: t('aiOps.plan'), width: '28%', render: (_, plan) => <div className="ops-cell">
            {planLink(plan)}<small>{scope(plan)}</small>
          </div> },
          { title: t('aiOps.objective'), render: (_, plan) => <p className="ops-record-preview" title={plan.objective}>
            {plan.name.trim() === plan.objective.trim() ? '—' : plan.objective}
          </p> },
          { title: t('aiOps.statusLabel'), width: '18%', render: (_, plan) => <div className="ops-cell">
            {enabledState(plan)}
            <PlanWake plan={plan} disabled={plans.stale || !!permissionIssue(plan)} saved={plans.reload} />
            <small>{configuration(plan)}</small>
          </div> },
          { title: t('common.actions'), align: 'right', width: 232, render: (_, plan) => actions(plan) },
        ]} />
    </Card>}
    {editor && <Suspense fallback={<Modal open loading title={t('common.loading')} footer={null} onCancel={closeEditor} />}>
      <OpsPlanEditor key={startManual ? 'manual' : editor.plan?.id ?? 'new'} plan={editor.plan} startManual={startManual}
        approvalDisabled={!!editor.plan && (!!permissionIssue(editor.plan) || plans.stale)}
        close={closeEditor} saved={plan => {
          const setupSession = newConfigurationSession(editor.plan, plan);
          setEditor(undefined);
          if (setupSession) navigate(opsSetupChatPath(setupSession, plan.id, page), { replace: startManual });
          else if (!editor.plan || (editor.plan.autoConfigure !== false && plan.autoConfigure === false)) {
            navigate(opsPlanPath(plan.id, plan.autoConfigure === false ? 'rules' : undefined, page), { replace: startManual });
          } else plans.reload();
        }} />
    </Suspense>}
  </div>;
}
