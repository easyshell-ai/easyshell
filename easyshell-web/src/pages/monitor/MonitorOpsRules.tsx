import { useCallback, useEffect, useRef } from 'react';
import { Alert, Button, Modal, Pagination, Spin, Tag, message } from 'antd';
import { BellOutlined, CheckCircleOutlined, PauseCircleOutlined, ScheduleOutlined } from '@ant-design/icons';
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
import { RuleCondition } from './RuleFacts';
import { detailPath, matchesRule, planRulePath, readMonitorFocus, rulePreviewSize } from './monitorLocation';
import { eligibilityReason, notificationLabel } from './probeFields';
import MonitorSwitch from './MonitorSwitch';

function Eligibility({ item }: { item: RuleView | SubscriptionView }) {
  const { t } = useTranslation();
  const reason = eligibilityReason(item.reason);
  return <span className="monitor-eligibility" data-active={item.eligible}>
    {item.eligible ? <CheckCircleOutlined aria-hidden /> : <PauseCircleOutlined aria-hidden />}
    {t(item.eligible ? 'aiOps.status.ACTIVE' : reason ?? 'aiOps.status.INACTIVE')}
  </span>;
}

interface Props {
  row: MonitorRow;
  stale: boolean;
  edit: (rule: RuleView) => void;
  saved: () => void;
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
  const single = row.ruleCount === 1;
  const hasTitle = !single || rule.id != null || name !== row.probe.name;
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
    {hasTitle && <header className="monitor-flex monitor-rule-head">
      {editable && <MonitorSwitch label={name} enabled={rule.enabled} disabled={stale}
        change={next => setTriggerEnabled(rule.id!, rule.version, next)} saved={saved} />}
      <h3>{rule.id && !current ? <Link to={monitorTriggerPath(rule.id)}>{name}</Link> : name}</h3>
      {editable && <div className="monitor-flex monitor-rule-actions">
        <Button disabled={stale} onClick={() => edit(rule)}>{t('aiOps.editRule')}</Button>
        <Button danger disabled={stale} onClick={remove}>{t('common.delete')}</Button>
      </div>}
    </header>}
    <section className="monitor-rule-condition">
      <h4>{rule.source === 'ALERT' ? <Link to={detailPath(params, rule.legacyProbeId ?? row.probe.id)}>{t('monitorRules.ALERT')}</Link>
        : t(rule.source === 'TRIGGER' ? 'monitorRules.rules' : `monitorRules.${rule.source}`)}</h4>
      <dl>
        <div><dt>{t('monitor.alertThreshold')}</dt><dd>{condition}</dd></div>
        {rule.windowSeconds != null && <div><dt>{t('monitor.interval')}</dt>
          <dd>{t('monitorRules.latest', { seconds: rule.windowSeconds })}</dd></div>}
        {(rule.recoveryThreshold != null || rule.recoveryConsecutive > 1) && <div>
          <dt>{t('monitorRules.recoveryThreshold')}</dt><dd>{rule.recoveryThreshold ?? '—'} × {rule.recoveryConsecutive}</dd>
        </div>}
        <div><dt>{t('monitorRules.lastFired')}</dt><dd>{rule.lastFiredAt
          ? <time dateTime={rule.lastFiredAt}>{dayjs(rule.lastFiredAt).format('MM-DD HH:mm:ss')}</time> : '—'}</dd></div>
      </dl>
      <div className="monitor-flex monitor-rule-state">
        {rule.recovering ? <Tag color="warning">{t('monitorRules.recovering')}</Tag>
          : rule.firing && (!single || !row.firing) && <Tag color="error">{t('monitor.summary.alerting')}</Tag>}
        {(!rule.eligible || (!rule.firing && !rule.recovering)) && <Eligibility item={rule} />}
      </div>
    </section>
    <section className="monitor-destinations">
      <h4>{notificationOnly ? t('monitorRules.notifyOnly') : t('monitorRules.coverage', {
        active: rule.subscriptions.filter(sub => sub.eligible).length, total: rule.subscriptions.length,
      })}</h4>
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
            {sub.planId ? <><ScheduleOutlined aria-hidden /><span>{t('aiOps.plan')}</span>
              <Link to={planRulePath(params, sub.planId, row.probe.id, rule, sub)}>{destination}</Link></> :
              <span className="monitor-channel"><BellOutlined aria-hidden />{destination}</span>}
          </div>
          <Eligibility item={sub} />
          {sub.incidentId && <Link to={opsIncidentPath(sub.incidentId)}>{t('aiOps.incidentTitle', { id: sub.incidentId })}</Link>}
        </div>;
      })}
    </section>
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
