import { useCallback, useRef, useState } from 'react';
import { Alert, Button, Checkbox, message, Modal, Skeleton, Switch } from 'antd';
import { useTranslation } from 'react-i18next';
import { switchOpsPlans, type OpsPlan } from '../../api/aiOps';
import { getSessionEpoch } from '../../api/request';
import { setPlanWake } from '../../api/monitor';
import { getPlanImpact, previewPlanRemoval, retirePlan, retirePlans } from '../../api/planRules';
import { useOpsResource } from '../../hooks/useOpsResource';
import { monitorError } from '../monitor/monitorError';
import { maskChatSecrets } from '../../utils/chatDisplay';

export function PlanWake({ plan, disabled, saved }: { plan: OpsPlan; disabled: boolean; saved: () => void }) {
  const { t } = useTranslation();
  const [snapshot, setSnapshot] = useState<OpsPlan>();
  if (!plan.enabled) return null;
  return <>
    <span className="ops-plan-wake">
      <Switch size="small" checked={plan.wakeEnabled} disabled={disabled}
        aria-label={`${t('monitorRules.allowWake')} · ${maskChatSecrets(plan.name)}`}
        onChange={() => setSnapshot(plan)} />
      {t(plan.wakeEnabled ? 'planRules.wake' : 'monitorRules.wakePaused')}
    </span>
    {snapshot && <PlanLifecycleDialog plan={snapshot} close={() => setSnapshot(undefined)} saved={saved} />}
  </>;
}

function PlanNames({ plans }: { plans: OpsPlan[] }) {
  return <ul style={{ maxHeight: '35dvh', overflow: 'auto', overflowWrap: 'anywhere' }}>
    {plans.map(plan => <li key={plan.id}>{maskChatSecrets(plan.name)} · #{plan.id}</li>)}
  </ul>;
}

export function PlanRemovalDialog({ plans, close, saved }: {
  plans: OpsPlan[]; close: () => void; saved: () => void;
}) {
  const { t } = useTranslation();
  const [epoch] = useState(getSessionEpoch);
  const [saving, setSaving] = useState(false);
  const pending = useRef(false);
  const load = useCallback(() => previewPlanRemoval(plans), [plans]);
  const impact = useOpsResource(load);
  const preview = impact.data;
  const submit = async () => {
    if (pending.current || !preview?.token || impact.stale || epoch !== getSessionEpoch()) return;
    pending.current = true;
    setSaving(true);
    try {
      const result = await retirePlans(plans, preview.token);
      if (epoch !== getSessionEpoch()) return;
      if (result.code === 200) message.success(t('common.deleteSuccess'));
      else message.error(monitorError(t, result, 'planRules.changed'));
    } catch {
      if (epoch === getSessionEpoch()) message.warning(t('listTools.verify'));
    } finally {
      if (epoch === getSessionEpoch()) { close(); saved(); }
    }
  };
  return <Modal open title={`${t('opsControls.remove')} (${plans.length})`} onOk={submit}
    okText={t('common.delete')} okButtonProps={{ danger: true, disabled: !preview?.token || impact.stale }}
    cancelText={t('common.cancel')} cancelButtonProps={{ autoFocus: true, disabled: saving }}
    confirmLoading={saving} onCancel={() => { if (!pending.current) close(); }}>
    <PlanNames plans={plans} />
    {impact.error ? <Alert type="warning" showIcon title={t('planRules.changed')} /> : preview ? <>
      <p>{t('opsControls.impact', { subscriptions: preview.subscriptions, shared: preview.sharedProbes })}</p>
      <p>{t('planRules.history')}</p>
    </> : <Skeleton active paragraph={{ rows: 2 }} />}
  </Modal>;
}

export function PlanSwitchDialog({ plans, enabled, close, saved }: {
  plans: OpsPlan[]; enabled: boolean; close: () => void; saved: () => void;
}) {
  const { t } = useTranslation();
  const [epoch] = useState(getSessionEpoch);
  const [saving, setSaving] = useState(false);
  const pending = useRef(false);
  const submit = async () => {
    if (pending.current || epoch !== getSessionEpoch()) return;
    pending.current = true;
    setSaving(true);
    try {
      const response = await switchOpsPlans(plans, enabled);
      if (epoch !== getSessionEpoch()) return;
      if (response.code !== 200) message.error(monitorError(t, response, 'aiOps.saveFailed'));
      else if (plans.every(plan => response.data?.some(item => item.id === plan.id && item.enabled === enabled))) {
        message.success(t('common.updateSuccess'));
      } else message.warning(t('listTools.verify'));
    } catch {
      if (epoch === getSessionEpoch()) message.warning(t('listTools.verify'));
    } finally {
      if (epoch === getSessionEpoch()) { close(); saved(); }
    }
  };
  const label = t(enabled ? 'listTools.enable' : 'listTools.pause');
  return <Modal open title={`${label} (${plans.length})`} onCancel={() => { if (!pending.current) close(); }}
    okText={label} cancelText={t('common.cancel')} confirmLoading={saving} cancelButtonProps={{ disabled: saving }} onOk={submit}>
    <p>{t(enabled ? 'listTools.enableNote' : 'listTools.pauseNote')}</p>
    <PlanNames plans={plans} />
  </Modal>;
}

export default function PlanLifecycleDialog({ plan, retire = false, close, saved }: {
  plan: OpsPlan; retire?: boolean; close: () => void; saved: () => void;
}) {
  const { t } = useTranslation();
  const [exclusive, setExclusive] = useState(false);
  const [probes, setProbes] = useState(false);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const pending = useRef(false);
  const load = useCallback(() => getPlanImpact(plan.id), [plan.id]);
  const impact = useOpsResource(load, undefined, retire);
  const preview = impact.data;
  const ready = !retire || !!preview?.token && !impact.stale;
  const submit = async () => {
    if (pending.current || !ready) return;
    pending.current = true;
    setSaving(true);
    setError('');
    try {
      const response = retire ? await retirePlan(plan.id, preview!.token, exclusive, probes)
        : await setPlanWake(plan.id, plan.wakeVersion, !plan.wakeEnabled, exclusive);
      if (response.code === 200) {
        close();
        saved();
      } else setError(monitorError(t, response, 'planRules.changed'));
    } catch {
      setError(t('planRules.changed'));
    } finally {
      pending.current = false;
      setSaving(false);
    }
  };
  const wakeLabel = t(plan.wakeEnabled ? 'planRules.pauseWake' : 'planRules.resumeWake');
  return <Modal open className="ops-editor" title={retire ? t('aiOps.deletePlan') : wakeLabel}
    okText={retire ? t('common.delete') : wakeLabel} cancelText={t('common.cancel')}
    okButtonProps={{ danger: retire, disabled: !ready || !!error }} cancelButtonProps={{ disabled: saving, autoFocus: true }}
    confirmLoading={saving}
    onCancel={() => { if (!pending.current) close(); }} onOk={submit}>
    <div className="ops-stack">
      <strong>{maskChatSecrets(plan.name)}</strong>
      {retire ? impact.error ? <Alert type="error" title={t('common.requestFailed')}
        action={<Button onClick={impact.reload}>{t('common.retry')}</Button>} />
        : preview ? <>
          <span>{t('planRules.impact', { subscriptions: preview.subscriptions, shared: preview.sharedProbes })}</span>
          <Checkbox disabled={saving || !preview.exclusiveRules} checked={exclusive}
            onChange={event => { setExclusive(event.target.checked); setProbes(false); }}>
            {t('planRules.retireRules', { count: preview.exclusiveRules })}
          </Checkbox>
          <Checkbox disabled={saving || !preview.exclusiveProbes || (!!preview.exclusiveRules && !exclusive)} checked={probes}
            onChange={event => setProbes(event.target.checked)}>
            {t('planRules.retireProbes', { count: preview.exclusiveProbes })}
          </Checkbox>
          <span className="ops-plan-muted">{t('planRules.history')}</span>
        </> : <Skeleton active paragraph={{ rows: 2 }} /> : <>
        <span>{t(plan.wakeEnabled ? 'planRules.pauseHint' : 'planRules.resumeHint')}</span>
        {plan.wakeEnabled && <Checkbox disabled={saving} checked={exclusive} onChange={event => setExclusive(event.target.checked)}>
          {t('planRules.pauseExclusive')}
        </Checkbox>}
        {!plan.enabled && <span className="ops-plan-muted">{t('aiOps.planView.pausedTriggers')}</span>}
      </>}
      {error && <Alert showIcon type="warning" title={error} />}
    </div>
  </Modal>;
}
