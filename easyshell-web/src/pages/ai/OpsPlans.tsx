import { lazy, Suspense, useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Checkbox, Dropdown, Modal, Space, Switch, Table, Tooltip } from 'antd';
import dayjs from 'dayjs';
import { useListTools } from '../../components/common/useListTools';
import { DeleteOutlined, EllipsisOutlined, RightOutlined, WarningOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { Link, useNavigate, useSearchParams } from 'react-router-dom';
import { listOpsPlans, type OpsPlan } from '../../api/aiOps';
import OpsListToolbar from './OpsListToolbar';
import OpsStats from './OpsStats';
import { useOpsResource } from '../../hooks/useOpsResource';
import { useCompactTable } from '../../hooks/useResponsive';
import { opsOpenIncidentsPath, opsPlanPath, opsSetupChatPath, readOpsPlansPage } from '../../router/paths';
import PlanLifecycleDialog, { PlanRemovalDialog, PlanSwitchDialog } from './OpsPlanLifecycle';
import OpsCompactList, { opsListPageSize } from './OpsCompactList';
import { activePlanStates, configurationStatus, newConfigurationSession, planOwnerId, useOpsPlanActions, usePlanSwitches } from './opsPlanActions';
import './ops-plan-detail.css';

const OpsPlanEditor = lazy(() => import('./OpsPlanEditor'));

export default function OpsPlans() {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const list = useRef<HTMLDivElement>(null);
  const compact = useCompactTable(list, 960);
  const plans = useOpsResource(listOpsPlans, 5000);
  const { saving, toggle } = usePlanSwitches(plans.reload);
  const [removal, setRemoval] = useState<OpsPlan[]>();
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
  const [selection, select] = useState<React.Key[]>([]);
  const [change, setChange] = useState<{ plans: OpsPlan[]; enabled: boolean }>();
  const [filter, setFilter] = useState(0);
  const all = plans.data ?? [];
  const groups = [all, all.filter(plan => plan.enabled), all.filter(plan => (plan.firingIncidents ?? 0) > 0),
    all.filter(plan => plan.autoConfigure !== false && configurationStatus(plan) === 'FAILED')];
  const requestedPage = readOpsPlansPage(params);
  const setPage = useCallback((nextPage: number, replace = false) => {
    setParams(previous => {
      const next = new URLSearchParams(previous);
      if (nextPage > 1) next.set('plansPage', String(nextPage));
      else next.delete('plansPage');
      return next;
    }, { replace });
  }, [setParams]);
  const resetPage = () => { select([]); if (requestedPage !== 1) setPage(1, true); };
  const tools = useListTools(groups[filter], [
    { key: 'name', label: t('aiOps.plan'), value: plan => plan.name },
    { key: 'objective', label: t('aiOps.objective'), value: plan => plan.objective },
    { key: 'incidents', label: t('aiOps.openIncidents'), value: plan => plan.firingIncidents },
    { key: 'status', label: t('aiOps.statusLabel'), value: plan => plan.enabled ? 'on' : 'off', options: [
      { value: 'on', label: t('security.schedules.enabled') }, { value: 'off', label: t('aiOps.paused') },
    ] },
    { key: 'wake', label: t('opsControls.wake'), value: plan => plan.enabled && plan.wakeEnabled ? 'on' : 'off', options: [
      { value: 'on', label: t('common.enabled') }, { value: 'off', label: t('common.disabled') },
    ] },
    { key: 'updatedAt', label: t('common.updateTime'), value: plan => plan.updatedAt, date: true },
  ], resetPage);
  const visiblePlans = tools.rows;
  const empty = t(tools.filtered || filter ? 'host.noMatchingRecords' : 'aiOps.noPlans');
  const page = plans.data ? Math.min(requestedPage, Math.max(1, Math.ceil(visiblePlans.length / opsListPageSize))) : requestedPage;
  const { run, runningId, setupAction, permissionIssue, error } = useOpsPlanActions(
    plans.data?.some(plan => planOwnerId(plan) != null) ?? false, page);
  useEffect(() => {
    if (!plans.error && page !== requestedPage) setPage(page, true);
  }, [page, plans.error, requestedPage, setPage]);

  const busy = plans.stale || plans.refreshing || !!saving || runningId != null;
  const locked = (plan: OpsPlan) => busy || !!permissionIssue(plan) || plan.version == null;
  const selected = visiblePlans.filter(plan => selection.includes(plan.id) && !locked(plan));
  const batch = (enabled: boolean) => {
    const targets = selected.filter(plan => plan.enabled !== enabled);
    return <Button disabled={!targets.length || targets.length > 50} onClick={() => setChange({ enabled, plans: targets })}>
      {t(enabled ? 'listTools.enableBatch' : 'listTools.pauseBatch')} ({targets.length})
    </Button>;
  };
  const planLink = (plan: OpsPlan) => <Link className="ops-plan-list-link" to={opsPlanPath(plan.id, undefined, page)}>
    <span>{plan.name}</span><RightOutlined aria-hidden />
  </Link>;
  const faultCount = (plan: OpsPlan) => plans.stale || plan.firingIncidents == null ? '—' : plan.firingIncidents === 0 ? '0' :
    <Link className="ops-fault-count" to={opsOpenIncidentsPath(plan.id, page)} aria-label={t('aiOps.firingCount', { count: plan.firingIncidents })}>
      <WarningOutlined aria-hidden />{compact ? t('aiOps.firingCount', { count: plan.firingIncidents }) : plan.firingIncidents}
    </Link>;
  const objective = (plan: OpsPlan) => plan.name.trim() !== plan.objective.trim() &&
    <p className="ops-record-preview" title={plan.objective}>{plan.objective}</p>;
  const setup = (plan: OpsPlan) => {
    if (plans.stale) return null;
    const status = configurationStatus(plan);
    if (status && (activePlanStates.has(status) || ['FAILED', 'UNKNOWN', 'INTERRUPTED'].includes(status))) {
      return <Link className={activePlanStates.has(status) ? undefined : 'ops-setup-failed'} to={opsPlanPath(plan.id, 'summary', page)}>
        {t('ai.config.title')}: {t(`aiOps.status.${status}`)}
      </Link>;
    }
    return plan.autoConfigure === false && <span className="ops-plan-muted">{t('aiOps.manualSetup')}</span>;
  };
  const enabled = (plan: OpsPlan) => <Tooltip title={t(plan.enabled ? 'listTools.pauseNote' : 'listTools.enableNote')}>
    <label className="ops-plan-toggle">
      <Switch checked={plan.enabled} disabled={locked(plan)} loading={saving?.id === plan.id && saving.field === 'plan'}
        aria-label={`${t('opsControls.plan')} · ${plan.name}`} onChange={() => void toggle(plan, 'plan')} />
      {t(plans.stale ? 'common.unknown' : plan.enabled ? 'security.schedules.enabled' : 'aiOps.paused')}
    </label>
  </Tooltip>;
  const wake = (plan: OpsPlan) => <Tooltip title={t(!plan.enabled ? 'aiOps.planView.pausedTriggers' : plan.wakeEnabled ? 'planRules.pauseHint' : 'planRules.resumeHint')}>
    <label className="ops-plan-toggle">
      <Switch checked={plan.enabled && plan.wakeEnabled} disabled={locked(plan) || !plan.enabled}
        loading={saving?.id === plan.id && saving.field === 'wake'}
        aria-label={`${t('monitorRules.allowWake')} · ${plan.name}`} onChange={() => void toggle(plan, 'wake')} />
      {compact && t('opsControls.wake')}
    </label>
  </Tooltip>;
  const actions = (plan: OpsPlan) => {
    const { label, blocked } = setupAction(plan);
    const issue = plans.stale ? 'aiOps.plansUnavailable' : blocked;
    const editIssue = plan.autoApproveLevels?.length ? permissionIssue(plan) : undefined;
    return <Dropdown trigger={['click']} menu={{ items: [
        { key: 'rules', label: <Link to={opsPlanPath(plan.id, 'rules', page)}>{t('aiOps.planView.wakeRules')}</Link> },
        { key: 'setup', label: t(label), title: issue ? t(issue) : undefined, disabled: !!issue || busy, onClick: () => void run(plan) },
        { key: 'edit', label: t('common.edit'), title: editIssue && t(editIssue), disabled: !!editIssue || busy, onClick: () => setEditor({ plan }) },
        { type: 'divider' },
        { key: 'delete', danger: true, icon: <DeleteOutlined />, label: t('common.delete'),
          disabled: locked(plan), onClick: () => setRetiring(plan) },
      ] }}>
        <Button type="text" loading={runningId === plan.id} icon={<EllipsisOutlined />} aria-label={`${t('workspace.moreActions')} · ${plan.name}`} />
      </Dropdown>;
  };
  const scope = (plan: OpsPlan) => [
    plan.targetType == null ? null : plan.targetType === 'cluster' ? `${t('aiOps.clusters')} ${plan.targetIds.length}`
      : t('security.invest.launch.clusterHostCount', { count: plan.targetIds.length }),
    plan.probeIds.length ? `${t('aiOps.planView.networkChecks')} ${plan.probeIds.length}` : null,
  ].filter(Boolean).join(' · ') || t('aiOps.networkOnly');

  return <div className="ops-stack ops-plan-list" ref={list}>
    {change && <PlanSwitchDialog {...change} close={() => setChange(undefined)} saved={() => { select([]); plans.reload(); }} />}
    {removal && <PlanRemovalDialog plans={removal} close={() => setRemoval(undefined)} saved={() => { select([]); plans.reload(); }} />}
    {retiring && <PlanLifecycleDialog retire plan={retiring} close={() => setRetiring(undefined)} saved={() => { select([]); plans.reload(); }} />}
    <OpsStats items={[
      { label: t('aiOps.allPlans') },
      { label: t('security.schedules.enabled'), tone: 'active' as const },
      { label: t('aiOps.affectedPlans'), tone: 'warning' as const },
      { label: t('aiOps.setupFailures'), tone: 'error' as const },
    ].map((item, index) => ({ ...item, value: plans.stale || !plans.data || index === 2 && all.some(plan => plan.firingIncidents == null)
      ? undefined : groups[index].length }))}
    selected={filter} onSelect={index => { setFilter(index); resetPage(); }} />
    <OpsListToolbar search={t('aiOps.searchPlans')} query={tools.query} onSearch={tools.search} filters={tools.button}
      refresh={plans.reload} create={() => setEditor({ plan: null })} label={t('aiOps.newPlan')} />
    {selection.length > 0 && <Space wrap>
      <strong>{t('listTools.selected', { count: selected.length })}</strong>
      {batch(false)}{batch(true)}
      <Button danger icon={<DeleteOutlined />} disabled={!selected.length || selected.length > 50 || selected.length !== selection.length}
        onClick={() => setRemoval(selected)}>{t('opsControls.remove')} ({selected.length})</Button>
      <Button type="text" onClick={() => select([])}>{t('common.cancel')}</Button>
      {selected.length > 50 && <span>{t('listTools.limit')}</span>}
    </Space>}
    {plans.error && <Alert showIcon type="error" title={t('aiOps.plansUnavailable')}
      action={<Button onClick={plans.reload}>{t('common.retry')}</Button>} />}
    {error && <Alert showIcon type="error" title={error} />}
    {compact ? <OpsCompactList items={visiblePlans} loading={plans.loading} empty={empty}
      page={page} onPageChange={setPage}
      itemKey={plan => plan.id} renderItem={plan => <article className="ops-record">
        <div className="ops-record-main"><Checkbox disabled={locked(plan)} aria-label={plan.name} checked={selection.includes(plan.id)}
          onChange={event => select(event.target.checked ? [...selection, plan.id] : selection.filter(id => id !== plan.id))} />
          {planLink(plan)}{!plans.stale && !!plan.firingIncidents && faultCount(plan)}</div>
        {objective(plan)}{setup(plan)}
        <div className="ops-plan-facts">
          <span>{scope(plan)}</span>
          {plan.updatedAt && <time dateTime={plan.updatedAt}>{dayjs(plan.updatedAt).format('YYYY-MM-DD HH:mm')}</time>}
        </div>
        <div className="ops-record-actions">{enabled(plan)}{wake(plan)}{actions(plan)}</div>
      </article>} /> : <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
      <Table<OpsPlan> rowKey="id" loading={plans.loading} dataSource={visiblePlans} tableLayout="fixed"
        rowSelection={{ selectedRowKeys: selection, onChange: select,
          getCheckboxProps: plan => ({ disabled: locked(plan), 'aria-label': plan.name }) }}
        locale={{ emptyText: empty }}
        pagination={{ current: page, pageSize: opsListPageSize, hideOnSinglePage: true, showSizeChanger: false, onChange: nextPage => setPage(nextPage) }} columns={[
          { ...tools.column('name'), render: (_, plan) => <div className="ops-cell">
            {planLink(plan)}{objective(plan)}{setup(plan)}
          </div> },
          { title: t('aiOps.targetScope'), width: '13%', render: (_, plan) => scope(plan) },
          { ...tools.column('incidents'), width: '15%', render: (_, plan) => faultCount(plan) },
          { ...tools.column('status'), width: 146, render: (_, plan) => enabled(plan) },
          { ...tools.column('wake'), align: 'center', width: 128, render: (_, plan) => wake(plan) },
          { ...tools.column('updatedAt'), width: 164, render: (_, plan) => plan.updatedAt ? dayjs(plan.updatedAt).format('YYYY-MM-DD HH:mm') : '—' },
          { title: t('common.actions'), align: 'center', width: 92, render: (_, plan) => actions(plan) },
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
