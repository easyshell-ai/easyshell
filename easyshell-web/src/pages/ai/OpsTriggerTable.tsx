import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import { Alert, Button, Popconfirm, Space, Table, Tag, message } from 'antd';
import { RightOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import { Link, useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import {
  getOpsNativeMonitor, runOpsNativeMonitor, setOpsNativeEnabled, setOpsNativeLocked, setOpsRuleEnabled, type OpsPlan,
} from '../../api/aiOps';
import { setSubscriptionEnabled } from '../../api/monitor';
import { detachSubscription } from '../../api/planRules';
import { useOpsResource } from '../../hooks/useOpsResource';
import { useMediaQuery } from '../../hooks/useResponsive';
import { useListTools } from '../../components/common/useListTools';
import { businessErrorCode, operationError } from '../../i18n/visibleError';
import {
  chatSessionPath, monitorProbePath, monitorTriggerPath, opsIncidentPath, selectPlanRule,
} from '../../router/paths';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { kindLabel, monitorMetrics } from '../monitor/probeFields';
import { monitorError } from '../monitor/monitorError';
import MonitorSwitch from '../monitor/MonitorSwitch';
import { opsCollectorUnit, opsComparator } from './opsPresentation';
import { matchesPlanRow, type HostTemplate, type PlanBinding, type PlanTrigger } from './planTriggers';

const reasons: Record<string, string> = {
  PROBE_DISABLED: 'monitorRules.probePaused', RULE_DISABLED: 'aiOps.ruleSwitchOff',
  SUBSCRIPTION_DISABLED: 'monitorRules.subscriptionPaused', PLAN_DISABLED: 'aiOps.paused',
  WAKE_PAUSED: 'monitorRules.wakePaused', INSTANCE_PAUSED: 'monitorRules.probePaused',
  MANAGED: 'aiOps.feedback.managedMonitor', SHADOW: 'monitorRules.shadow',
  INVALID_CONDITION: 'aiOps.planView.conditionUnavailable', APPROVAL_REQUIRED: 'monitorRules.approvalRequired',
  OUT_OF_SCOPE: 'aiOps.feedback.scopeChanged', TARGET_CHANGED: 'aiOps.feedback.targetUnavailable',
  SIGNAL_STALE: 'aiOps.status.STALE', METRIC_NOT_AUTHORIZED: 'monitorRules.metricDenied',
  SHELL_NOT_AUTHORIZED: 'monitorRules.shellRequired', REVISION_CHANGED: 'monitorRules.revisionChanged',
  PROBE_PAUSED: 'monitorRules.probePaused', LEGACY_DESTINATION: 'monitorRules.legacyDestination',
  NO_DESTINATION: 'monitorRules.noDestinations',
};

function Timestamp({ at }: { at?: string | null }) {
  return at ? <time dateTime={at}>{dayjs(at).format('YYYY-MM-DD HH:mm:ss')}</time> : <>—</>;
}

export function Sample({ binding }: { binding: PlanBinding }) {
  const { t } = useTranslation();
  const { row, sub } = binding;
  const { aggregation, lastStatus } = row.probe;
  return <>
    <span>{t(kindLabel(row.probe.kind))} · {t(!row.probe.enabled ? 'monitorRules.probePaused'
      : lastStatus === 'STALE' ? 'aiOps.status.STALE' : `monitor.status.${lastStatus ?? 'UNKNOWN'}`)}</span>
    {aggregation && aggregation !== 'HOST' && <span>{t(`monitorRules.${aggregation}`)}</span>}
    {row.expected != null && row.covered != null && <span>{t('monitorRules.reporting', { covered: row.covered, expected: row.expected })}</span>}
    {row.sampleAt && <span>{t(row.trusted ? 'monitorRules.trusted' : 'monitorRules.unverified')}: <Timestamp at={row.sampleAt} /></span>}
    {row.probe.lastRunAt && row.probe.lastRunAt !== row.sampleAt && <span>{t('monitor.lastRun')}: <Timestamp at={row.probe.lastRunAt} /></span>}
    {row.probe.managed && <span>{t('monitorRules.managed')}</span>}
    {(row.planCount > 1 || row.ruleCount > 1) && <span>{t('monitorRules.shared')}</span>}
    {sub.incidentId && <Link to={opsIncidentPath(sub.incidentId)}>{t('aiOps.incidentTitle', { id: sub.incidentId })}</Link>}
  </>;
}

export function InactiveReason({ binding }: { binding: PlanBinding }) {
  const { t } = useTranslation();
  const code = binding.sub.reason;
  return !binding.sub.eligible && code
    ? <small>{t(Object.hasOwn(reasons, code) ? reasons[code] : 'aiOps.monitoringUnconfirmed')}</small> : null;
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
  const compact = useMediaQuery('(max-width: 991px)');
  const expanded = rows.filter(row => matchesPlanRow(row, params)).map(row => row.key);
  const current = expanded[0];
  const selected = ['probeId', 'rule', 'subscriptionId', 'triggerId'].some(key => params.has(key));
  const table = useRef<HTMLDivElement>(null);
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
      <div className="ops-plan-resource-copy">
        {shared && <Link to={monitorTriggerPath(rule.id!, sub.id!, planId, plansPage)}>{maskChatSecrets(row.probe.name)}</Link>}
        <Sample binding={item.binding} />
      </div>
      {shared ? <>
        <div className="ops-record-meta">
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
    const unit = host ? opsCollectorUnit(host.collector, host.unit) : metric?.unit ?? binding?.rule.unit;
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
      <small>{interval === 60 ? t('aiOps.planView.everyMinute') : t('aiOps.planView.frequency', { seconds: interval })}</small>
      {binding?.rule.windowSeconds != null && <small>{t('monitorRules.latest', { seconds: binding.rule.windowSeconds })}</small>}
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
        {!stale && !item.active && <small>{t(rule.enabled ? 'aiOps.ruleSwitchOn' : 'aiOps.ruleSwitchOff')}</small>}
      </div>;
    }
    const { row, sub } = item.binding;
    if (item.kind === 'trigger') return <div className="ops-trigger-setting">
      {sub.canEdit ? <MonitorSwitch label={`${t('monitorRules.subscription')} · ${name(item)}`} enabled={sub.enabled}
        disabled={disabled} change={next => setSubscriptionEnabled(sub.id!, sub.version, next)} saved={reload} />
        : t(sub.enabled ? 'monitor.enabled' : 'aiOps.paused')}
      <small>{t('aiOps.investigateOnly')}</small>
    </div>;
    return row.probe.managed ? <MonitorSwitch label={`${t('monitorRules.collection')} · ${name(item)}`}
      enabled={row.probe.enabled} disabled={disabled || !plan?.enabled}
      change={async next => {
        const result = await setOpsNativeEnabled(planId, row.probe.id, next);
        if (businessErrorCode(result) === 'AI_OPS_NATIVE_MONITOR_TRIAL_REQUIRED' && !expanded.includes(item.key)) select(item);
        return { ...result, data: undefined };
      }} saved={reload} /> : <small>{t(row.probe.enabled ? 'monitor.enabled' : 'monitorRules.probePaused')}</small>;
  };
  const state = (item: PlanTrigger) => {
    if (item.kind === 'missing') return item.target ? <small>{t('aiOps.planView.monitorNotConfigured')}</small> : '—';
    if (item.kind === 'host' && item.definition.deleted) return <Tag>{t('aiOps.removed')}</Tag>;
    const active = stale ? undefined : item.active;
    const bindings = item.kind === 'host' ? [...item.instances.values()] : [item.binding];
    const firing = bindings.some(binding => binding.rule.firing && !binding.rule.recovering);
    const recovering = bindings.some(binding => binding.rule.recovering);
    return <div className="ops-cell">
      <span className="ops-plan-state" data-tone={active == null ? 'unknown' : active ? 'active' : undefined}>
        {active == null ? t('aiOps.monitoringUnconfirmed')
          : !active ? t('aiOps.status.INACTIVE') : item.kind === 'host' ? t('aiOps.activeInstances', { count: active }) : t('aiOps.status.ACTIVE')}
      </span>
      {!stale && !active && item.kind !== 'host' && <InactiveReason binding={item.binding} />}
      {!stale && (firing || recovering) && <div><Tag color={firing ? 'error' : 'warning'}>
        {t(firing ? 'monitor.alertFiring' : 'monitorRules.recovering')}
      </Tag></div>}
    </div>;
  };
  const lastFired = (item: PlanTrigger) => {
    if (item.kind === 'missing') return;
    const bindings = item.kind === 'host' ? [...item.instances.values()] : [item.binding];
    return bindings.flatMap(binding => binding.rule.lastFiredAt ? [binding.rule.lastFiredAt] : []).sort().at(-1);
  };
  const last = (item: PlanTrigger) => {
    const at = lastFired(item);
    return compact && !at ? null : <small>{compact && `${t('monitorRules.lastFired')}: `}<Timestamp at={at} /></small>;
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
      {target !== name(item) && <small>{target}{count != null && count > 1 && ` · ${count}`}</small>}
      {rule?.locked && <Tag color="gold">{t('aiOps.locked')}</Tag>}
      {rule && !rule.deleted && !count && <small>{t('planRules.draft')}</small>}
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
    { key: 'status', label: t('aiOps.statusLabel'), value: item => item.kind === 'missing' || stale || item.active == null
      ? 'unknown' : item.active ? 'active' : 'inactive', options: [
        { value: 'active', label: t('aiOps.status.ACTIVE') }, { value: 'inactive', label: t('aiOps.status.INACTIVE') },
        { value: 'unknown', label: t('aiOps.monitoringUnconfirmed') },
      ] },
    { key: 'last', label: t('monitorRules.lastFired'), value: lastFired, date: true },
  ]);
  return <div className="ops-trigger-table" ref={table}>
    {tools.toolbar}
    {!loading && !stale && selected && !current && <Alert showIcon type="warning" title={t('aiOps.referenceUnavailable')}
      action={<Button type="link" onClick={() => select()}>{t('monitorRules.rules')}</Button>} />}
    <Table<PlanTrigger> size="small" rowKey="key" dataSource={tools.rows} loading={loading} tableLayout="fixed" pagination={false}
      locale={{ emptyText: stale ? t('aiOps.monitoringUnconfirmed') : t('aiOps.noRules') }}
      rowClassName={item => expanded.includes(item.key) ? 'ops-trigger-focus' : ''}
      expandable={{ expandedRowKeys: expanded, showExpandColumn: false, expandedRowRender: details, rowExpandable: item => item.kind !== 'missing' }}
      columns={[
        { ...tools.column('name'), render: (_, item) => heading(item) },
        { ...tools.column('threshold'), hidden: compact, width: '27%', render: (_, item) => measurement(item) },
        { ...tools.column('setting'), hidden: compact, width: '13%', render: (_, item) => desired(item) },
        { ...tools.column('status'), width: compact ? '38%' : '18%', render: (_, item) =>
          <div className="ops-cell">{compact && desired(item)}{state(item)}</div> },
        { ...tools.column('last'), hidden: compact, width: '15%', render: (_, item) => last(item) },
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
