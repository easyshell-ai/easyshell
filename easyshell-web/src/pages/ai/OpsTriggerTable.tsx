import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import { Alert, Button, Popconfirm, Space, Table, Tag, message } from 'antd';
import { RightOutlined, WarningOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import { Link, useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import {
  getOpsNativeMonitor, runOpsNativeMonitor, setOpsNativeEnabled, setOpsNativeLocked, setOpsRuleEnabled, type OpsPlan,
} from '../../api/aiOps';
import { setSubscriptionEnabled } from '../../api/monitor';
import { detachSubscription } from '../../api/planRules';
import { useOpsResource } from '../../hooks/useOpsResource';
import { useCompactTable } from '../../hooks/useResponsive';
import { useListTools } from '../../components/common/useListTools';
import { businessErrorCode, operationError } from '../../i18n/visibleError';
import {
  chatSessionPath, monitorProbePath, monitorTriggerPath, opsIncidentPath, selectPlanRule,
} from '../../router/paths';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { Reading } from '../monitor/RuleFacts';
import { eligibilityReason, kindLabel, monitorMetrics, monitorStatusKey, notificationLabel } from '../monitor/probeFields';
import { monitorError } from '../monitor/monitorError';
import MonitorSwitch from '../monitor/MonitorSwitch';
import { opsCollectorUnit, opsComparator } from './opsPresentation';
import { matchesPlanRow, type HostTemplate, type PlanBinding, type PlanTrigger } from './planTriggers';

function Timestamp({ at }: { at?: string | null }) {
  return at ? <time dateTime={at}>{dayjs(at).format('YYYY-MM-DD HH:mm:ss')}</time> : <>—</>;
}

export function Sample({ binding, stale, active }: { binding: PlanBinding; stale: boolean; active?: boolean }) {
  const { t } = useTranslation();
  const { row, rule, sub } = binding;
  const { probe } = row;
  const reason = !stale && active === false && !sub.eligible && eligibilityReason(sub.reason);
  const channels = rule.subscriptions.filter(item => item.destination.startsWith('NOTIFY:'));
  return <dl className="ops-sample">
    <div>
      <dt>{t('aiOps.latestEvidence')}</dt>
      <dd><Reading row={row} metricKey={rule.metric} /></dd>
    </div>
    <div>
      <dt>{t('monitorRules.collection')}</dt>
      <dd>
        <strong>{t(kindLabel(probe.kind))}</strong>
        {probe.enabled && probe.lastStatus && probe.lastStatus !== 'HEALTHY' &&
          <span className="ops-wake-reason">{t(monitorStatusKey(probe.lastStatus), { defaultValue: t('common.unknown') })}</span>}
        <span>{t(probe.enabled ? 'aiOps.planView.frequency' : 'monitorRules.probePaused', { seconds: probe.intervalSeconds })}</span>
        {probe.aggregation && probe.aggregation !== 'HOST' && <span>{t(`monitorRules.${probe.aggregation}`)}</span>}
        {probe.lastRunAt && probe.lastRunAt !== row.sampleAt && <span>{t('monitor.lastRun')}: <Timestamp at={probe.lastRunAt} /></span>}
      </dd>
    </div>
    <div>
      <dt>{t('opsControls.wake')}</dt>
      <dd>
        {reason ? <strong className="ops-wake-reason">{t(reason)}</strong> :
          t(stale || active == null ? 'aiOps.monitoringUnconfirmed' : active ? 'aiOps.status.ACTIVE' : 'aiOps.status.INACTIVE')}
        {sub.incidentId && <Link to={opsIncidentPath(sub.incidentId)}>{t('aiOps.incidentTitle', { id: sub.incidentId })} <RightOutlined aria-hidden /></Link>}
      </dd>
    </div>
    {!!channels.length && <div>
      <dt>{t('monitor.notifyChannels')}</dt>
      {channels.map(item => {
        const channel = item.destination.slice('NOTIFY:'.length);
        return <dd key={item.id ?? item.destination}>
          <strong>{t(notificationLabel(channel), { defaultValue: maskChatSecrets(channel) })}</strong>
          <span className="monitor-eligibility" data-active={stale ? undefined : item.eligible}>
            {t(stale ? 'aiOps.monitoringUnconfirmed' : item.eligible ? 'aiOps.status.ACTIVE' : eligibilityReason(item.reason) ?? 'aiOps.status.INACTIVE')}
          </span>
        </dd>;
      })}
    </div>}
  </dl>;
}

function alertCode(bindings: PlanBinding[]) {
  if (bindings.some(({ rule }) => rule.firing && !rule.recovering)) return 'firing';
  if (bindings.some(({ rule }) => rule.recovering)) return 'recovering';
}

function RuleAlert({ code }: { code: ReturnType<typeof alertCode> }) {
  const { t } = useTranslation();
  return code ? <Tag color={code === 'firing' ? 'error' : 'warning'} icon={<WarningOutlined aria-hidden />}>
    {t(code === 'firing' ? 'monitor.summary.alerting' : 'monitorRules.recovering')}
  </Tag> : null;
}

export function InstanceAlert({ binding }: { binding: PlanBinding }) {
  return <RuleAlert code={alertCode([binding])} />;
}

function InactiveReason({ binding }: { binding: PlanBinding }) {
  const { t } = useTranslation();
  const code = binding.sub.reason;
  return !binding.sub.eligible && code
    ? <span>{t(eligibilityReason(code) ?? 'aiOps.monitoringUnconfirmed')}</span> : null;
}

function NetworkHistory({ planId, binding, disabled, reload }: {
  planId: number; binding: PlanBinding; disabled: boolean; reload: () => void;
}) {
  const { t } = useTranslation();
  const probe = binding.row.probe;
  const load = useCallback(async () => {
    const result = await getOpsNativeMonitor(planId, probe.id);
    if (result.data?.probeVersion !== probe.version || !result.data.monitor.owned) throw new Error();
    return result;
  }, [planId, probe.id, probe.version]);
  const detail = useOpsResource(load);
  const [busy, setBusy] = useState(false);
  const data = detail.data;
  if (detail.loading) return <span>{t('common.loading')}</span>;
  if (!data || detail.stale || data.monitor.probeId !== probe.id || data.retired) {
    return <Alert type="warning" title={t('aiOps.referenceUnavailable')}
      action={<Button onClick={detail.reload}>{t('common.retry')}</Button>} />;
  }
  const change = async (trial: boolean) => {
    if (busy) return;
    setBusy(true);
    try {
      const response = await (trial ? runOpsNativeMonitor(planId, probe.id) : setOpsNativeLocked(planId, probe.id, !data.locked));
      if (response.code !== 200) message.error(operationError(t, response, 'common.operationFailed'));
      else {
        if (trial) message.success(t('aiOps.runAccepted'));
        detail.reload();
        reload();
      }
    } catch {
      message.error(t('common.operationFailed'));
    } finally { setBusy(false); }
  };
  return <>
    <div className="ops-detail-actions">
      {data.locked && <Tag color="gold">{t('aiOps.locked')}</Tag>}
      <Button type="text" disabled={disabled || busy} onClick={() => void change(false)}>
        {t(data.locked ? 'aiOps.unlockRule' : 'aiOps.lockRule')}
      </Button>
      <Button type="text" disabled={disabled || busy || probe.enabled} onClick={() => void change(true)}>
        {t('aiOps.trialRun')}
      </Button>
      {!probe.enabled && <span>{t(data.trialPassed ? 'aiOps.collectorTrial.PASSED' : 'aiOps.planView.trialRequired')}</span>}
      {data.sample && data.sample.observedAt !== binding.row.sampleAt && <span>{t(`monitor.status.${data.sample.status}`, { defaultValue: t('common.unknown') })}
        {' · '}<Timestamp at={data.sample.observedAt} /></span>}
      <Button type="link" onClick={detail.reload}>{t('common.refresh')}</Button>
    </div>
    <details className="ops-raw">
      <summary>{t('aiOps.history')} · {data.changes.length}</summary>
      <ol className="ops-rule-history">{[...data.changes].sort((a, b) => a.version - b.version).map(change =>
        <li key={change.version}>
          <Space wrap>
            <Tag>{t('aiOps.version', { version: change.version })}</Tag>
            {t(`aiOps.ruleAction.${change.action === 'PAUSE' ? 'DISABLE' : change.action}`, { defaultValue: t('common.unknown') })}
            {t('aiOps.changeActor', { id: change.actorId })}<Timestamp at={change.changedAt} />
            {change.sourceSessionId && <Link to={chatSessionPath(change.sourceSessionId)}>{t('aiOps.sourceSession')}</Link>}
          </Space>
          {change.definition && <div>{change.definition.metric} {opsComparator(change.definition.comparator)} {change.definition.threshold}
            {' · '}{t('aiOps.planView.frequency', { seconds: change.definition.intervalSeconds })}</div>}
          {change.trial && <div>{t('aiOps.trialRun')} · {t(`monitor.status.${change.trial.status}`, { defaultValue: t('common.unknown') })}
            {' · '}<Timestamp at={change.trial.observedAt} /></div>}
          {change.reason && <p>{maskChatSecrets(change.reason)}</p>}
        </li>)}</ol>
    </details>
  </>;
}

interface Props {
  planId: number;
  plan?: OpsPlan;
  plansPage: number;
  rows: PlanTrigger[];
  stale: boolean;
  loading: boolean;
  busy: boolean;
  reload: () => void;
  reloadHost: () => void;
  clusterNames?: ReadonlyMap<string, string>;
  edit: (binding: PlanBinding) => void;
  hostLabel: (id: string) => string;
  hostReference: (id: string) => ReactNode;
  hostDetail: (row: HostTemplate) => ReactNode;
}

export default function OpsTriggerTable({ planId, plan, plansPage, rows, stale, loading, busy,
  reload, reloadHost, edit, hostLabel, hostReference, hostDetail, clusterNames }: Props) {
  const { t } = useTranslation();
  const [params, setParams] = useSearchParams();
  const expanded = rows.filter(row => matchesPlanRow(row, params)).map(row => row.key);
  const current = expanded[0];
  const selected = ['probeId', 'rule', 'subscriptionId', 'triggerId'].some(key => params.has(key));
  const table = useRef<HTMLDivElement>(null);
  const compact = useCompactTable(table, 790);
  const probeId = params.get('probeId');
  useEffect(() => {
    if (current) {
      const target = table.current?.querySelector('[data-focused-instance="true"]') ?? table.current?.querySelector('.ops-trigger-focus');
      target?.scrollIntoView?.({ block: 'nearest' });
    }
  }, [current, probeId]);
  const select = (item?: PlanTrigger) => {
    const focus = !item || item.kind === 'missing' || expanded.includes(item.key) ? undefined
      : item.kind === 'host' ? { rule: item.definition.id }
        : item.kind === 'network' ? { probeId: item.binding.row.probe.id }
          : { triggerId: item.binding.rule.id!, subscriptionId: item.binding.sub.id! };
    setParams(selectPlanRule(params, focus), { replace: true });
  };
  const detach = async (binding: PlanBinding) => {
    try {
      const result = await detachSubscription(binding.sub.id!, binding.sub.version);
      if (result.code !== 200) message.error(monitorError(t, result, 'planRules.changed'));
      else {
        select();
        reload();
      }
    } catch { message.error(t('planRules.changed')); }
  };
  const details = (item: PlanTrigger) => {
    if (!expanded.includes(item.key)) return null;
    if (item.kind === 'host') return hostDetail(item);
    if (item.kind === 'missing') return null;
    const { row, rule, sub } = item.binding;
    const bound = plan?.networkProbes?.find(binding => binding.probeId === row.probe.id)?.agentId;
    const shared = item.kind === 'trigger';
    return <div className="ops-stack ops-rule-detail">
      {shared && <Link className="ops-plan-resource-link" to={monitorTriggerPath(rule.id!, sub.id!, planId, plansPage)}>{maskChatSecrets(row.probe.name)}</Link>}
      <Sample binding={item.binding} stale={stale} active={item.active == null ? undefined : !!item.active} />
      {shared ? <>
        <div className="ops-rule-properties">
          <span>{t('aiOps.version', { version: rule.version })}</span>
          <span>{t(rule.enabled ? 'aiOps.ruleSwitchOn' : 'aiOps.ruleSwitchOff')}</span>
          {rule.recoveryThreshold != null && <span>{t('monitorRules.recoveryThreshold')}: {rule.recoveryThreshold}</span>}
          <span>{t('monitorRules.recoveryConsecutive')}: {rule.recoveryConsecutive}</span>
          {row.probe.targetAgentId && <span>{t('aiOps.observationLocation')}: {hostReference(row.probe.targetAgentId)}</span>}
        </div>
        <span className="ops-trigger-scope">{t('aiOps.planView.subscriptionScope')}</span>
        {sub.canEdit && <div className="ops-detail-actions">
          {rule.canEdit && <Button disabled={stale || busy} onClick={() => edit(item.binding)}>{t('planRules.edit')}</Button>}
          <Popconfirm title={t('planRules.detach')} description={t('planRules.keep')}
            okText={t('planRules.detach')} cancelText={t('common.cancel')} okButtonProps={{ danger: true }}
            onConfirm={() => detach(item.binding)}>
            <Button danger type="text" disabled={stale || busy}>{t('planRules.detach')}</Button>
          </Popconfirm>
        </div>}
      </> : <>
        <span className="ops-trigger-scope">{bound ? <>{t('aiOps.executionHost')}: {hostReference(bound)}</> : t('aiOps.planView.observeOnly')}</span>
        {row.probe.managed && <NetworkHistory planId={planId} binding={item.binding} disabled={stale || busy || !plan?.enabled} reload={reload} />}
      </>}
    </div>;
  };
  const name = (item: PlanTrigger) => {
    if (item.kind === 'missing') return maskChatSecrets(item.target ?? t('aiOps.referenceUnavailable'));
    if (item.kind !== 'host') return maskChatSecrets(item.binding.rule.name);
    const { collector, name, threshold, comparator, unit } = item.definition;
    const metric = t(`aiOps.collectors.${collector}`, { defaultValue: collector });
    const automatic = `${metric} ${opsComparator(comparator)} ${threshold}`;
    const suffix = opsCollectorUnit(collector, unit);
    return name === automatic || name === `${automatic}${suffix === '%' ? '%' : ` ${suffix}`}` ? metric : maskChatSecrets(name);
  };
  const measurement = (item: PlanTrigger) => {
    if (item.kind === 'missing') return;
    const host = item.kind === 'host' ? item.definition : undefined;
    const binding = 'binding' in item ? item.binding : undefined;
    const metric = binding && monitorMetrics(binding.row.probe).find(m => m.key === binding.rule.metric);
    const label = host ? t(`aiOps.collectors.${host.collector}`, { defaultValue: host.collector })
      : binding?.row.probe.kind === 'HTTP' && binding.rule.metric === 'status_code' ? t('aiOps.httpStatus')
        : metric?.labelKey ? t(metric.labelKey) : binding?.rule.metric;
    const unit = host ? opsCollectorUnit(host.collector, host.unit) : metric?.unit || binding?.rule.unit;
    const condition = host ?? binding!.rule;
    const count = binding?.rule.consecutive ?? 1;
    const valid = label && condition.comparator && condition.comparator !== 'INVALID' && Number.isFinite(condition.threshold)
      && binding?.sub.reason !== 'INVALID_CONDITION';
    const interval = host?.intervalSeconds ?? binding!.row.probe.intervalSeconds;
    const prefix = label === name(item) ? '' : `${label} `;
    const suffix = unit && !label?.includes(`(${unit})`) ? (unit === '%' ? '%' : ` ${unit}`) : '';
    return <div className="ops-cell">
      <span>{valid ? `${prefix}${opsComparator(condition.comparator)} ${condition.threshold}${suffix}${count > 1 ? ` × ${count}` : ''}`
        : t('aiOps.planView.conditionUnavailable')}</span>
      {(!expanded.includes(item.key) || item.kind === 'host' && !item.instances.size) &&
        <span className="ops-plan-muted">{interval === 60 ? t('aiOps.planView.everyMinute') : t('aiOps.planView.frequency', { seconds: interval })}</span>}
      {binding?.rule.windowSeconds != null && <span>{t('monitorRules.latest', { seconds: binding.rule.windowSeconds })}</span>}
    </div>;
  };
  const desired = (item: PlanTrigger) => {
    if (item.kind === 'missing') return;
    const disabled = stale || busy;
    if (item.kind === 'host') {
      const rule = item.definition;
      if (rule.deleted) return;
      return <div className="ops-trigger-setting">
        <SwitchHostRule planId={planId} rule={rule} disabled={disabled} reload={reloadHost} />
      </div>;
    }
    const { row, sub } = item.binding;
    if (item.kind === 'trigger') return <div className="ops-trigger-setting">
      {sub.canEdit ? <MonitorSwitch label={`${t('monitorRules.subscription')} · ${name(item)}`} enabled={sub.enabled}
        disabled={disabled} change={next => setSubscriptionEnabled(sub.id!, sub.version, next)} saved={reload} />
        : t(sub.enabled ? 'monitor.enabled' : 'aiOps.paused')}
      <span>{t('aiOps.investigateOnly')}</span>
    </div>;
    return row.probe.managed ? <MonitorSwitch label={`${t('monitorRules.collection')} · ${name(item)}`}
      enabled={row.probe.enabled} disabled={disabled || !plan?.enabled}
      change={async next => {
        const result = await setOpsNativeEnabled(planId, row.probe.id, next);
        if (businessErrorCode(result) === 'AI_OPS_NATIVE_MONITOR_TRIAL_REQUIRED' && !expanded.includes(item.key)) select(item);
        return { ...result, data: undefined };
      }} saved={reload} /> : <span>{t(row.probe.enabled ? 'monitor.enabled' : 'monitorRules.probePaused')}</span>;
  };
  const statusCode = (item: PlanTrigger) => {
    if (item.kind === 'missing' || stale) return 'unknown';
    if (item.kind === 'host' && item.definition.deleted) return 'deleted';
    if (item.active == null) return 'unknown';
    return item.active ? 'active' : 'inactive';
  };
  const alert = (item: PlanTrigger) => {
    if (stale || item.kind === 'missing' || item.kind === 'host' && item.definition.deleted) return;
    return alertCode(item.kind === 'host' ? [...item.instances.values()] : [item.binding]);
  };
  const state = (item: PlanTrigger) => {
    if (item.kind === 'missing') return item.target ? <span>{t('aiOps.planView.monitorNotConfigured')}</span> : '—';
    const code = statusCode(item);
    if (code === 'deleted') return <Tag>{t('aiOps.removed')}</Tag>;
    const active = code === 'unknown' ? undefined : item.active;
    const alarm = alert(item);
    if (alarm) return <RuleAlert code={alarm} />;
    return <div className="ops-cell">
      <span className="ops-plan-state" data-tone={active == null ? 'unknown' : active ? 'active' : undefined}>
        {active == null ? t('aiOps.monitoringUnconfirmed')
          : !active ? t('aiOps.status.INACTIVE') : item.kind === 'host' ? t('aiOps.activeInstances', { count: active }) : t('aiOps.status.ACTIVE')}
      </span>
      {code === 'inactive' && item.kind !== 'host' && !expanded.includes(item.key) && <InactiveReason binding={item.binding} />}
    </div>;
  };
  const lastFired = (item: PlanTrigger) => {
    if (item.kind === 'missing') return;
    const bindings = item.kind === 'host' ? [...item.instances.values()] : [item.binding];
    return bindings.flatMap(binding => binding.rule.lastFiredAt ? [binding.rule.lastFiredAt] : []).sort().at(-1);
  };
  const last = (item: PlanTrigger) => {
    const at = lastFired(item);
    return compact && !at ? null : <span className="ops-plan-muted">{compact && `${t('monitorRules.lastFired')}: `}<Timestamp at={at} /></span>;
  };
  const heading = (item: PlanTrigger) => {
    if (item.kind === 'missing') return <span className="ops-plan-muted">{name(item)}</span>;
    const rule = item.kind === 'host' ? item.definition : undefined;
    const open = expanded.includes(item.key);
    const count = rule?.instances.filter(instance => instance.status !== 'RETIRED').length;
    const target = item.kind === 'host' ? (item.definition.agentId ? hostLabel(item.definition.agentId) : t('aiOps.allHosts'))
      : item.binding.row.probe.kind === 'CLUSTER' ? clusterNames?.get(item.target) ?? t('aiOps.referenceUnavailable')
        : item.binding.row.probe.targetAgentId ? hostLabel(item.binding.row.probe.targetAgentId) : maskChatSecrets(item.target);
    const trial = rule?.collectorTrial && (stale ? 'UNKNOWN' : rule.collectorTrial.status);
    return <div className="ops-cell">
      <div className="ops-trigger-name">
        <button type="button" aria-label={name(item)} aria-expanded={open} onClick={() => select(item)}>
          <RightOutlined aria-hidden rotate={open ? 90 : 0} />
          {item.kind !== 'network' && <strong>{name(item)}</strong>}
        </button>
        {item.kind === 'network' && <Link className="ops-plan-resource-link"
          to={monitorProbePath(item.binding.row.probe.id, planId, plansPage, params.get('section') === 'scope' ? 'scope' : 'rules')}>
          {name(item)}
        </Link>}
      </div>
      {target !== name(item) && <span className="ops-plan-muted">{target}{count != null && count > 1 && ` · ${count}`}</span>}
      {rule?.locked && <Tag color="gold">{t('aiOps.locked')}</Tag>}
      {rule && !rule.deleted && !count && <span>{t('planRules.draft')}</span>}
      {rule && !rule.deleted && !stale && !rule.enabled && rule.approvalStatus && <Tag
        color={rule.approvalStatus === 'approved' ? undefined : 'warning'}>{t(`approval.filter.${rule.approvalStatus}`)}</Tag>}
      {!rule?.deleted && trial && <Tag color={['FAILED', 'UNKNOWN', 'SCOPE_CHANGED'].includes(trial) ? 'warning' : undefined}>
        {t(`aiOps.collectorTrial.${trial}`)}
      </Tag>}
      {compact && <>{measurement(item)}{last(item)}</>}
    </div>;
  };
  const tools = useListTools(rows, [
    { key: 'name', label: t('monitorRules.rules'), value: name },
    { key: 'threshold', label: t('monitor.alertThreshold'), value: item => item.kind === 'missing' ? undefined
      : item.kind === 'host' ? item.definition.threshold : item.binding.rule.threshold },
    { key: 'setting', label: t('planRules.setting'), value: item => item.kind === 'missing' ? undefined
      : String(item.kind === 'host' ? item.definition.enabled : item.kind === 'trigger' ? item.binding.sub.enabled : item.binding.row.probe.enabled),
      options: [{ value: 'true', label: t('monitor.enabled') }, { value: 'false', label: t('aiOps.paused') }] },
    { key: 'alert', label: t('monitor.alertFiring'), value: alert, options: [
        { value: 'firing', label: t('monitor.summary.alerting') }, { value: 'recovering', label: t('monitorRules.recovering') },
      ] },
    { key: 'status', label: t('aiOps.statusLabel'), value: statusCode, options: [
        { value: 'active', label: t('aiOps.status.ACTIVE') }, { value: 'inactive', label: t('aiOps.status.INACTIVE') },
        { value: 'unknown', label: t('aiOps.monitoringUnconfirmed') },
        { value: 'deleted', label: t('aiOps.removed') },
      ] },
    { key: 'last', label: t('monitorRules.lastFired'), value: lastFired, date: true },
  ]);
  return <div className="ops-trigger-table" ref={table}>
    {tools.toolbar}
    {!loading && !stale && selected && !current && <Alert showIcon type="warning" title={t('aiOps.referenceUnavailable')}
      action={<Button type="link" onClick={() => select()}>{t('monitorRules.rules')}</Button>} />}
    <Table<PlanTrigger> rowKey="key" dataSource={tools.rows} loading={loading} tableLayout="fixed" pagination={false}
      locale={{ emptyText: stale ? t('aiOps.monitoringUnconfirmed') : t('aiOps.noRules') }}
      rowClassName={item => expanded.includes(item.key) ? 'ops-trigger-focus' : ''}
      expandable={{ expandedRowKeys: expanded, showExpandColumn: false, expandedRowRender: details, rowExpandable: item => item.kind !== 'missing' }}
      showHeader={!compact}
      columns={compact ? [{ key: 'rule', render: (_, item) => <div className="ops-trigger-compact">
        {heading(item)}
        <div className="ops-trigger-controls">{state(item)}{desired(item)}</div>
      </div> }] : [
        { ...tools.column('name'), render: (_, item) => heading(item) },
        { ...tools.column('threshold'), width: '29%', render: (_, item) => measurement(item) },
        { ...tools.column('status'), width: 136, render: (_, item) => state(item) },
        { ...tools.column('last'), width: '20%', render: (_, item) => last(item) },
        { ...tools.column('setting'), width: 122, render: (_, item) => desired(item) },
      ]} />
  </div>;
}

function SwitchHostRule({ planId, rule, disabled, reload }: {
  planId: number; rule: HostTemplate['definition']; disabled: boolean; reload: () => void;
}) {
  const trial = rule.collectorTrial?.status;
  const blocked = !rule.enabled && (rule.approvalStatus === 'pending' || trial === 'TRIAL_REQUIRED' || trial === 'PENDING' || trial === 'RUNNING'
    || rule.collector === 'CUSTOM_SHELL' && trial !== 'PASSED');
  return <MonitorSwitch label={maskChatSecrets(rule.name)} enabled={rule.enabled} disabled={disabled || blocked}
    change={async next => {
      const result = await setOpsRuleEnabled(planId, rule.id, next);
      return { ...result, data: undefined };
    }} saved={reload} />;
}
