import { useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Dropdown, Input, Select, Tag, message } from 'antd';
import { DownOutlined, LineChartOutlined, PlusOutlined, ReloadOutlined, SettingOutlined } from '@ant-design/icons';
import { Link, useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { runMonitorProbe, setPlanWake, type MonitorQuery, type MonitorRow, type ProbeSummary, type RuleView } from '../../api/monitor';
import PageStats from '../../components/common/PageStats';
import { usePagedList } from '../../components/common/useListTools';
import PageShell from '../../layouts/PageShell';
import { opsPlansPath, readOpsPlansPage } from '../../router/paths';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { newIdempotencyKey } from '../../utils/idempotencyKey';
import { monitorError } from './monitorError';
import {
  matchesFocus, planReturnPath, planRulePath, positiveId, queryParams, readMonitorFocus, readMonitorQuery,
} from './monitorLocation';
import { kindLabel, monitorKinds, monitorStatusKey } from './probeFields';
import { useMonitorPage } from './useMonitorPage';
import MonitorSwitch from './MonitorSwitch';
import MonitorTable from './MonitorTable';
import PassiveEditor from './PassiveEditor';
import ProbePanel from './ProbePanel';
import { CleanupSettings, ProbeRetentionSettings } from './RetentionSettings';
import RetireProbe from './RetireProbe';
import TriggerEditor from './TriggerEditor';
import DeliveryReview from './DeliveryReview';
import './monitor.css';

type Dialog = { mode: 'create' | 'passive' | 'cleanup' }
  | { mode: 'edit' | 'retention' | 'retire' | 'deliveries'; probe: ProbeSummary }
  | { mode: 'trigger'; row: MonitorRow; rule?: RuleView };

export default function MonitorPage() {
  const { t } = useTranslation();
  const [params, setParams] = useSearchParams();
  const key = queryParams(readMonitorQuery(params)).toString();
  const query = useMemo(() => readMonitorQuery(new URLSearchParams(key)), [key]);
  const { grid, column, button, reset: resetGrid } = usePagedList<MonitorRow>([
    { key: 'probe', label: t('monitor.name') }, { key: 'target', label: t('monitor.target') },
    { key: 'status', label: t('monitor.statusLabel'), options: ['FIRING', 'HEALTHY', 'UNHEALTHY', 'FAILED', 'UNKNOWN', 'STALE', 'PENDING', 'PAUSED', 'RUNNING']
      .map(value => ({ value, label: t(monitorStatusKey(value)) })) },
    { key: 'rules', label: t('monitorRules.rules') }, { key: 'value', label: t('aiOps.latestEvidence'), date: true },
    { key: 'lastRunAt', label: t('monitor.lastRun'), date: true },
  ], () => {
    if (query.page === 1) return;
    const next = new URLSearchParams(params);
    next.delete('page');
    setParams(next, { replace: true });
  });
  const request = useMemo(() => ({ ...query, ...grid }), [query, grid]);
  const { data, loading, refreshing, error, reload, invalidate } = useMonitorPage(request);
  const [dialog, setDialog] = useState<Dialog>();
  const runs = useRef(new Map<number, { key: string; pending: boolean }>());
  const summary = data?.summary;
  const plans = data?.plans ?? [];
  const plan = plans.find(item => item.id === query.planId);
  const detailId = params.get('view') === 'table' ? undefined : positiveId(params.get('probeId'));
  const network = params.get('create') === 'network';
  const returnPath = planReturnPath(params);
  const focus = readMonitorFocus(params);
  const hasFocus = !!(focus.probeId || focus.triggerId || focus.subscriptionId || focus.rule);
  const filtered = !!(query.q || query.kind || query.rules || query.status || query.planId || hasFocus || Object.keys(grid).length);
  const missing = data && !error && ((query.planId && !plan) || (hasFocus && !data.items.some(row => matchesFocus(row, focus))));

  const change = (patch: Partial<MonitorQuery>, reset = false) => {
    if (reset) resetGrid();
    const next = queryParams({ ...(reset ? { size: query.size } : query), page: 1, ...patch });
    const page = readOpsPlansPage(params);
    if (page > 1) next.set('plansPage', String(page));
    setParams(next);
  };
  useEffect(() => {
    if (!data || error) return;
    const last = Math.max(1, Math.ceil(data.total / query.size));
    if (query.page > last) {
      const next = new URLSearchParams(params);
      next.set('page', String(last));
      setParams(next, { replace: true });
    }
  }, [data, error, params, query, setParams]);

  const close = () => {
    setDialog(undefined);
    if (network) {
      const next = new URLSearchParams(params);
      next.delete('create');
      setParams(next, { replace: true });
    }
  };
  const saved = () => { close(); invalidate(); };
  const run = async (probe: ProbeSummary) => {
    const current = runs.current.get(probe.id);
    if (current?.pending || !probe.enabled || probe.managed || error) return;
    // Keep the same intent across page and filter changes until admission is known.
    const intent = current ?? { key: newIdempotencyKey(), pending: false };
    intent.pending = true;
    runs.current.set(probe.id, intent);
    try {
      const result = await runMonitorProbe(probe.id, intent.key);
      if (result.code === 200) {
        runs.current.delete(probe.id);
        message.success(t('monitor.runAccepted'));
        invalidate();
      } else {
        if (result.code >= 400 && result.code < 500 && result.code !== 408 && result.code !== 429) runs.current.delete(probe.id);
        message.error(monitorError(t, result, result.code >= 500 ? 'monitorRules.runUnknown' : 'monitor.runFailed'));
      }
    } catch {
      message.warning(t('monitorRules.runUnknown'));
    } finally {
      intent.pending = false;
    }
  };
  const closeDetail = () => {
    const next = new URLSearchParams(params);
    if (params.get('view') === 'detail') {
      next.delete('view');
      next.delete('probeId');
    } else next.set('view', 'table');
    setParams(next, { replace: true });
  };
  const term = query.probeId ? `#${query.probeId}` : query.q ?? '';
  const heading = returnPath ? <Link to={returnPath}>{t('aiOps.openPlan')}</Link>
    : <Link to={opsPlansPath(readOpsPlansPage(params))}>{t('aiOps.plans')}</Link>;
  return <PageShell title={t('monitor.title')} icon={<LineChartOutlined />} extra={<>
    {heading}
    <Button icon={<SettingOutlined />} aria-label={t('aiOps.cleanupSettings')} title={t('aiOps.cleanupSettings')}
      onClick={() => setDialog({ mode: 'cleanup' })} />
    <Button icon={<ReloadOutlined />} aria-label={t('common.refresh')} title={t('common.refresh')} loading={refreshing} onClick={reload} />
    <Dropdown trigger={['click']} menu={{ items: [
      { key: 'active', label: t('monitorRules.createActive'), onClick: () => setDialog({ mode: 'create' }) },
      { key: 'passive', label: t('monitorRules.createPassive'), onClick: () => setDialog({ mode: 'passive' }) },
    ] }}>
      <Button type="primary" icon={<PlusOutlined />}>{t('monitor.create')} <DownOutlined /></Button>
    </Dropdown>
  </>}>
    <PageStats items={[
      { key: 'total', label: t('monitor.summary.total'), value: summary?.total ?? '—' },
      { key: 'enabled', label: t('monitor.summary.enabled'), value: summary?.enabled ?? '—', tone: 'info' },
      { key: 'healthy', label: t('monitor.summary.healthy'), value: summary?.healthy ?? '—', tone: 'success' },
      { key: 'failing', label: t('monitor.summary.failing'), value: summary?.failing ?? '—', tone: 'error' },
      { key: 'alerting', label: t('monitor.summary.alerting'), value: summary?.alerting ?? '—', tone: 'warning' },
    ]} />
    <div className="monitor-filter-bar">
      {button}
      <Input.Search key={term} defaultValue={term} allowClear className="monitor-search" placeholder={t('monitorRules.search')}
        aria-label={t('monitorRules.search')} onSearch={raw => {
          const value = raw.trim();
          const probeId = value.startsWith('#') ? positiveId(value.slice(1)) : undefined;
          change({ q: probeId ? undefined : value, probeId });
        }} />
      <Select allowClear aria-label={t('monitor.kindLabel')} placeholder={t('monitor.kindLabel')} value={query.kind}
        options={monitorKinds.map(value => ({ value, label: t(kindLabel(value)) }))} onChange={kind => change({ kind })} />
      <Select allowClear aria-label={t('monitor.statusLabel')} placeholder={t('monitor.statusLabel')} value={query.status}
        onChange={status => change({ status })} options={[
          { value: 'healthy', label: t('monitor.summary.healthy') },
          { value: 'unhealthy', label: t('monitor.summary.failing') },
          { value: 'firing', label: t('monitor.summary.alerting') },
        ]} />
      <Select allowClear aria-label={t('monitorRules.rules')} placeholder={t('monitorRules.rules')} value={query.rules}
        onChange={rules => change({ rules })} options={[
          { value: 'with', label: t('monitorRules.with') }, { value: 'without', label: t('monitorRules.without') },
          { value: 'inactive', label: t('aiOps.status.INACTIVE') },
        ]} />
      <Select allowClear showSearch={{ optionFilterProp: 'label' }} value={query.planId} loading={loading}
        className="monitor-plan-filter" aria-label={t('aiOps.filterPlan')} placeholder={t('aiOps.filterPlan')}
        options={plans.map(item => ({ value: item.id, label: maskChatSecrets(item.name) }))}
        onChange={planId => change({ planId })} />
      {filtered && <Button type="text" onClick={() => change({}, true)}>{t('common.reset')}</Button>}
    </div>
    {(focus.triggerId || focus.subscriptionId || focus.rule || plan) && <div className="monitor-flex monitor-context">
      {(focus.triggerId || focus.rule) && <Tag closable onClose={() => change({ triggerId: undefined, subscriptionId: undefined })}>
        {t('monitorRules.rules')} #{focus.triggerId ?? focus.rule}</Tag>}
      {focus.subscriptionId && <Tag closable onClose={() => change({ subscriptionId: undefined })}>
        {t('monitorRules.subscription')} #{focus.subscriptionId}</Tag>}
      {plan && <>
        <Link to={planRulePath(params, plan.id)}>{t('aiOps.openPlan')} · {maskChatSecrets(plan.name)}</Link>
        {!plan.enabled && <Tag>{t('aiOps.paused')}</Tag>}
        <MonitorSwitch label={t('monitorRules.allowWake')} enabled={plan.wakeEnabled} disabled={!!error}
          change={next => setPlanWake(plan.id, plan.wakeVersion, next)} saved={invalidate} />
        <span>{t('monitorRules.allowWake')}</span>
      </>}
    </div>}
    {error && <Alert type={data ? 'warning' : 'error'} showIcon className="monitor-notice"
      title={t(data ? 'monitorRules.stale' : error)} action={<Button size="small" onClick={reload}>{t('common.retry')}</Button>} />}
    {missing && <Alert type="warning" showIcon className="monitor-notice" title={t('aiOps.referenceUnavailable')}
      action={<Button size="small" onClick={() => change({}, true)}>{t('nav.monitor')}</Button>} />}
    <MonitorTable key={`${key}:${focus.triggerId ?? ''}`} column={column} query={query} data={data} loading={loading} stale={!!error} change={change} saved={invalidate}
      empty={t(filtered ? 'host.noMatchingRecords' : 'monitor.empty')}
      run={run} deliveries={probe => setDialog({ mode: 'deliveries', probe })}
      edit={probe => setDialog({ mode: 'edit', probe })} retire={probe => setDialog({ mode: 'retire', probe })}
      retention={probe => setDialog({ mode: 'retention', probe })}
      trigger={(row, rule) => setDialog({ mode: 'trigger', row, rule })} />
    {dialog?.mode === 'cleanup' && <CleanupSettings close={close} />}
    {dialog?.mode === 'deliveries' && <DeliveryReview probe={dialog.probe} close={close} />}
    {dialog?.mode === 'retention' && <ProbeRetentionSettings probe={dialog.probe} close={close} saved={saved} />}
    {dialog?.mode === 'retire' && <RetireProbe probe={dialog.probe} close={close} saved={saved} />}
    {dialog?.mode === 'trigger' && <TriggerEditor row={dialog.row} rule={dialog.rule} plans={plans} planId={query.planId}
      close={close} saved={id => {
        if (!dialog.rule) {
          close();
          change({ triggerId: id }, true);
          return;
        }
        const next = new URLSearchParams(params);
        next.set('focusProbe', String(dialog.row.probe.id));
        next.set('focusTrigger', String(id));
        next.delete('focusSubscription');
        next.delete('rule');
        setParams(next, { replace: true });
        saved();
      }} />}
    {dialog?.mode === 'passive' && <PassiveEditor close={close} saved={id => {
      close();
      message.success(t('monitor.saved'));
      change({ probeId: id }, true);
    }} />}
    {(network || dialog?.mode === 'create' || dialog?.mode === 'edit') && <ProbePanel
      mode={network ? 'network' : dialog?.mode === 'edit' ? 'edit' : 'create'}
      id={dialog?.mode === 'edit' ? dialog.probe.id : undefined}
      probes={data?.items.map(row => row.probe) ?? []} close={close} saved={saved} />}
    {detailId && !network && <ProbePanel key={detailId} id={detailId} mode="detail" probes={[]}
      row={!error ? data?.items.find(row => row.probe.id === detailId) : undefined}
      returnPath={returnPath} close={closeDetail} saved={invalidate} />}
  </PageShell>;
}
