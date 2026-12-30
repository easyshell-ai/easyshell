import { useCallback, useEffect, useRef } from 'react';
import { Alert, Button, Modal, Pagination, Spin, Tag, message } from 'antd';
import dayjs from 'dayjs';
import { useTranslation } from 'react-i18next';
import { Link, useSearchParams } from 'react-router-dom';
import {
  deleteMonitorTrigger, getMonitorTriggers, setSubscriptionEnabled, setTriggerEnabled,
  type MonitorRow, type RuleView, type SubscriptionView,
} from '../../api/monitor';
import { useOpsResource } from '../../hooks/useOpsResource';
import { monitorError } from './monitorError';
import { monitorTriggerPath, opsIncidentPath } from '../../router/paths';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { opsComparator } from '../ai/opsPresentation';
import { detailPath, matchesRule, planRulePath, readMonitorFocus, rulePreviewSize } from './monitorLocation';
import { monitorMetrics, notificationLabel } from './probeFields';
import MonitorSwitch from './MonitorSwitch';

const reasonKeys: Record<string, string> = {
  PROBE_DISABLED: 'monitorRules.probePaused',
  RULE_DISABLED: 'aiOps.ruleSwitchOff',
  SUBSCRIPTION_DISABLED: 'monitorRules.subscriptionPaused',
  PLAN_DISABLED: 'aiOps.feedback.planPaused',
  WAKE_PAUSED: 'monitorRules.wakePaused',
  INSTANCE_PAUSED: 'monitorRules.probePaused',
  MANAGED: 'aiOps.feedback.managedMonitor',
  SHADOW: 'monitorRules.shadow',
  INVALID_CONDITION: 'aiOps.planView.conditionUnavailable',
  APPROVAL_REQUIRED: 'monitorRules.approvalRequired',
  OUT_OF_SCOPE: 'aiOps.feedback.scopeChanged',
  TARGET_CHANGED: 'aiOps.feedback.targetUnavailable',
  SIGNAL_STALE: 'aiOps.status.STALE',
  METRIC_NOT_AUTHORIZED: 'monitorRules.metricDenied',
  SHELL_NOT_AUTHORIZED: 'monitorRules.shellRequired',
  REVISION_CHANGED: 'monitorRules.revisionChanged',
  NO_DESTINATION: 'monitorRules.noDestinations',
};

function Eligibility({ item }: { item: RuleView | SubscriptionView }) {
  const { t } = useTranslation();
  const reason = item.reason && Object.hasOwn(reasonKeys, item.reason) ? reasonKeys[item.reason] : undefined;
  return <span className="monitor-eligibility" data-active={item.eligible}>
    {t(item.eligible ? 'aiOps.status.ACTIVE' : reason ?? 'aiOps.status.INACTIVE')}
  </span>;
}

interface Props {
  row: MonitorRow;
  stale: boolean;
  edit: (rule: RuleView) => void;
  saved: () => void;
}

export function RuleCondition({ row, rule }: { row: MonitorRow; rule: RuleView }) {
  const { t } = useTranslation();
  const metrics = monitorMetrics(row.probe);
  const metric = metrics.find(item => item.key === rule.metric);
  const label = metric?.labelKey ? t(metric.labelKey) : rule.metric;
  const unit = metric?.unit ?? rule.unit;
  const prefix = metric?.key === 'value' && metrics.length === 1 ? '' : `${label} `;
  if (!label || !rule.comparator || rule.comparator === 'INVALID' || !Number.isFinite(rule.threshold)) {
    return <span>{t('aiOps.planView.conditionUnavailable')}</span>;
  }
  return <span className="monitor-condition">
    {prefix}{opsComparator(rule.comparator)} {rule.threshold}{unit === '%' ? '%' : unit ? ` ${unit}` : ''}
    {rule.consecutive > 1 && ` × ${rule.consecutive}`}
  </span>;
}

function RuleLine({ row, rule, stale, edit, saved }: Props & { rule: RuleView }) {
  const { t } = useTranslation();
  const [params] = useSearchParams();
  const [modal, contextHolder] = Modal.useModal();
  const focus = readMonitorFocus(params);
  const current = (!focus.probeId || focus.probeId === row.probe.id) && matchesRule(rule, focus);
  const element = useRef<HTMLElement>(null);
  useEffect(() => {
    if (current) element.current?.scrollIntoView?.({ block: 'nearest' });
  }, [current]);
  const name = maskChatSecrets(rule.name);
  const editable = rule.source === 'TRIGGER' && rule.id != null && rule.canEdit && rule.reason !== 'SHADOW';
  const condition = <RuleCondition row={row} rule={rule} />;
  const notificationOnly = rule.subscriptions.length > 0 && rule.subscriptions.every(item => !item.planId);
  const remove = () => modal.confirm({
    title: t('aiOps.deleteRule'), content: <>{name} · {condition}</>, okText: t('common.delete'),
    okButtonProps: { danger: true }, cancelText: t('common.cancel'), focusable: { autoFocusButton: 'cancel' },
    onOk: async () => {
      try {
        const response = await deleteMonitorTrigger(rule.id!, rule.version);
        if (response.code === 200) saved();
        else message.error(monitorError(t, response, 'common.deleteFailed'));
      } catch {
        message.error(t('common.deleteFailed'));
      }
    },
  });
  return <article ref={element} className="monitor-rule" aria-current={current || undefined} aria-label={name}>
    {contextHolder}
    <div className="monitor-rule-condition">
      <div className="monitor-flex">
        {editable && <MonitorSwitch label={name} enabled={rule.enabled} disabled={stale}
          change={next => setTriggerEnabled(rule.id!, rule.version, next)} saved={saved} />}
        <strong>{rule.id && !current ? <Link to={monitorTriggerPath(rule.id)}>{name}</Link> : name}</strong>
      </div>
      {condition}
      {rule.windowSeconds != null && <span className="monitor-meta">
        {t('monitorRules.latest', { seconds: rule.windowSeconds })}
      </span>}
      {(rule.recoveryThreshold != null || rule.recoveryConsecutive > 1) && <span className="monitor-meta">
        {t('monitorRules.recoveryThreshold')}: {rule.recoveryThreshold ?? '—'} × {rule.recoveryConsecutive}
      </span>}
      {rule.source === 'ALERT' ? <Link to={detailPath(params, rule.legacyProbeId ?? row.probe.id)}>{t('monitorRules.ALERT')}</Link>
        : rule.source !== 'TRIGGER' && <span className="monitor-meta">{t(`monitorRules.${rule.source}`)}</span>}
    </div>
    <div className="monitor-rule-state">
      <div className="monitor-flex">
        {rule.recovering ? <Tag color="warning">{t('monitorRules.recovering')}</Tag>
          : rule.firing && <Tag color="error">{t('monitor.summary.alerting')}</Tag>}
        {(!rule.eligible || (!rule.firing && !rule.recovering)) && <Eligibility item={rule} />}
      </div>
      <span className="monitor-meta">{t('monitorRules.lastFired')}: {rule.lastFiredAt ? dayjs(rule.lastFiredAt).format('MM-DD HH:mm:ss') : '—'}</span>
    </div>
    <div className="monitor-destinations">
      {!!rule.subscriptions.length && <span className="monitor-meta">{notificationOnly ? t('monitorRules.notifyOnly') : t('monitorRules.coverage', {
        active: rule.subscriptions.filter(sub => sub.eligible).length, total: rule.subscriptions.length,
      })}</span>}
      {!rule.subscriptions.length && <span className="monitor-meta">{t('monitorRules.noDestinations')}</span>}
      {rule.subscriptions.map(sub => {
        const channel = sub.destination.replace(/^NOTIFY:/, '');
        const destination = sub.planId ? maskChatSecrets(sub.planName || t('aiOps.referenceUnavailable'))
          : t(notificationLabel(channel), { defaultValue: channel });
        const highlighted = current && !!focus.subscriptionId && focus.subscriptionId === sub.id;
        return <div key={sub.id ?? sub.destination} className="monitor-flex monitor-subscription" aria-current={highlighted || undefined}>
          <div className="monitor-flex">
            {sub.canEdit && sub.id != null && rule.source === 'TRIGGER' && rule.reason !== 'SHADOW' &&
              <MonitorSwitch label={`${name} · ${destination}`} enabled={sub.enabled} disabled={stale}
                change={next => setSubscriptionEnabled(sub.id!, sub.version, next)} saved={saved} />}
            {sub.planId ? <><span className="monitor-meta">{t('aiOps.plan')}</span>
              <Link to={planRulePath(params, sub.planId, row.probe.id, rule, sub)}>{destination}</Link></> : destination}
          </div>
          <Eligibility item={sub} />
          {sub.incidentId && <Link to={opsIncidentPath(sub.incidentId)}>{t('aiOps.incidentTitle', { id: sub.incidentId })}</Link>}
        </div>;
      })}
    </div>
    {editable && <div className="monitor-flex monitor-rule-actions">
      <Button type="link" size="small" disabled={stale} onClick={() => edit(rule)}>{t('aiOps.editRule')}</Button>
      <Button type="text" danger size="small" disabled={stale} onClick={remove}>{t('common.delete')}</Button>
    </div>}
  </article>;
}

export default function MonitorOpsRules(props: Props) {
  const { t } = useTranslation();
  const { row } = props;
  const [params, setParams] = useSearchParams();
  const focus = readMonitorFocus(params);
  const page = focus.probeId === row.probe.id ? focus.childPage : undefined;
  const current = Math.max(1, Math.min(page ?? 1, Math.ceil(row.ruleCount / rulePreviewSize)));
  const paged = !!page && row.ruleCount > rulePreviewSize;
  // Only the selected overflow page requests children. All other expanded rows use the batch preview.
  const load = useCallback(() => getMonitorTriggers(row.probe.id, current, rulePreviewSize), [current, row.probe.id]);
  const children = useOpsResource(load, 15000, paged);
  const rules = paged ? children.data?.items : row.rules;
  const total = paged && children.data ? children.data.total : row.ruleCount;
  const changePage = (nextPage: number) => {
    const next = new URLSearchParams(params);
    next.set('focusProbe', String(row.probe.id));
    next.set('childPage', String(nextPage));
    next.delete('focusTrigger');
    next.delete('focusSubscription');
    setParams(next);
  };
  const saved = () => {
    if (paged) children.reload();
    props.saved();
  };
  const missing = paged && children.data && !children.error && (focus.triggerId || focus.subscriptionId || focus.rule)
    && !children.data.items.some(rule => matchesRule(rule, focus));
  return <div className="monitor-rules">
    {paged && children.error && <Alert showIcon type="warning" title={t(children.data ? 'monitorRules.stale' : 'aiOps.rulesUnavailable')}
      action={<Button onClick={children.reload}>{t('common.retry')}</Button>} />}
    {paged && children.loading && <Spin />}
    {missing && <Alert showIcon type="warning" title={t('aiOps.referenceUnavailable')} />}
    {rules?.length === 0 && <span className="monitor-meta">{t('monitorRules.without')}</span>}
    {rules?.map(rule => <RuleLine {...props} key={rule.id ?? `${rule.source}-${rule.legacyRuleId}-${rule.subscriptions[0]?.destination}`}
      stale={props.stale || (paged && children.stale)} rule={rule} saved={saved} />)}
    {row.ruleCount > rulePreviewSize && <Pagination size="small" simple current={current} total={total}
      pageSize={rulePreviewSize} showSizeChanger={false} onChange={changePage} />}
  </div>;
}
