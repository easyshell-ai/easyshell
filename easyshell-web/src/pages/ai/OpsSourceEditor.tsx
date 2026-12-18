import { useRef, useState } from 'react';
import { Alert, Button, Form, Input, InputNumber, Modal, Select, Switch, message } from 'antd';
import { useTranslation } from 'react-i18next';
import type { OpsPlan, OpsRuleInput } from '../../api/aiOps';
import { getMonitorPage, type MonitorRow, type TriggerInput } from '../../api/monitor';
import { changePlanCondition, resolvePlanSource, type PlanSourceInput, type PlanSourceResult } from '../../api/planRules';
import { monitorError } from '../monitor/monitorError';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { newIdempotencyKey } from '../../utils/idempotencyKey';
import { kindLabel, monitorMetrics } from '../monitor/probeFields';
import WindowField from '../monitor/WindowField';
import { positiveId } from '../monitor/monitorLocation';
import { opsComparator, opsComparators } from './opsPresentation';
import { tcpEndpoint, type PlanBinding } from './planTriggers';

type Mode = 'monitor' | 'agent' | 'cluster';
type Fields = Pick<TriggerInput, 'name' | 'metric' | 'comparator' | 'threshold' | 'consecutive' |
  'recoveryThreshold' | 'recoveryConsecutive' | 'windowSeconds' | 'enabled'> & {
  targetId: string; intervalSeconds: number; aggregation?: 'ANY' | 'AVERAGE'; port?: number;
};
const reasons: Record<string, string> = {
  PLAN_DISABLED: 'aiOps.paused', WAKE_DISABLED: 'monitorRules.wakePaused', TRIGGER_DISABLED: 'aiOps.ruleSwitchOff',
  SUBSCRIPTION_DISABLED: 'monitorRules.subscriptionPaused', PROBE_CHANGED: 'monitorRules.revisionChanged',
  PROBE_PAUSED: 'monitorRules.probePaused', LEGACY_DESTINATION: 'monitorRules.legacyDestination',
  TARGET_CHANGED: 'aiOps.feedback.targetUnavailable', SHELL_NOT_AUTHORIZED: 'monitorRules.shellRequired',
};

function SourcePreview({ result, hosts }: { result: PlanSourceResult; hosts?: ReadonlyMap<string, string> }) {
  const { t } = useTranslation();
  return <div className="ops-source-preview" aria-live="polite">
    <strong>{t('planRules.summary', { reused: result.reused, created: result.created, daily: result.additionalTasksPerDay })}</strong>
    <ul>{result.items.map(({ action, agentId, reason, probeId, triggerId, sourceIntervalSeconds }) => <li key={agentId ?? probeId ?? action}>
      {agentId && `${hosts?.get(agentId) ?? t('aiOps.referenceUnavailable')} · `}
      {t(`planRules.${action}`, { defaultValue: t('common.unknown') })}
      {probeId && ` · ${t('monitor.title')} #${probeId}`}
      {sourceIntervalSeconds && ` · ${t('aiOps.planView.frequency', { seconds: sourceIntervalSeconds })}`}
      {triggerId && ` · ${t('monitorRules.rules')} #${triggerId}`}
      {reason && action !== 'TRIAL_REQUIRED' && ` · ${t(Object.hasOwn(reasons, reason) ? reasons[reason] : 'planRules.changed')}`}
    </li>)}</ul>
  </div>;
}

export default function OpsSourceEditor({ planId, plan, binding, submitted, hostNames, hostIds, clusterNames, saved, close }: {
  planId: number; plan?: OpsPlan; binding?: PlanBinding; submitted?: OpsRuleInput;
  hostIds?: string[];
  hostNames?: ReadonlyMap<string, string>; clusterNames?: ReadonlyMap<string, string>;
  saved: (focus?: { triggerId?: number; probeId?: number }) => void; close: () => void;
}) {
  const { t } = useTranslation();
  const [form] = Form.useForm<Fields>();
  const [mode, setMode] = useState<Mode>('monitor');
  const [selected, setSelected] = useState<MonitorRow>();
  const [preview, setPreview] = useState<{ input: PlanSourceInput; result: PlanSourceResult }>();
  const [error, setError] = useState('');
  const [saving, setSaving] = useState(false);
  const pending = useRef(false);
  const retry = useRef<{ fingerprint: string; key: string }>(undefined);
  const rule = binding?.rule;
  const row = binding?.row ?? selected;
  const probe = row?.probe;
  const explicit = !binding && !submitted && mode === 'monitor';
  const cluster = mode === 'cluster' || explicit && probe?.kind === 'CLUSTER';
  const metrics = probe ? monitorMetrics(probe) : ['cpu_percent', 'memory_percent'].map(key =>
    ({ key, labelKey: `monitorRules.${key}`, unit: '%' }));
  const metric = Form.useWatch('metric', form) ?? rule?.metric;
  const interval = Form.useWatch('intervalSeconds', form);
  const unit = metrics.find(item => item.key === metric)?.unit;
  const invalidate = () => { setPreview(undefined); setError(''); };
  const requestKey = (input: object) => {
    const fingerprint = JSON.stringify(input);
    if (retry.current?.fingerprint !== fingerprint) retry.current = { fingerprint, key: newIdempotencyKey() };
    return retry.current.key;
  };
  const lookup = async (text: string) => {
    if (pending.current) return;
    invalidate();
    setSelected(undefined);
    const probeId = positiveId(text.trim().replace(/^#/, ''));
    if (!probeId) { setError(t('aiOps.feedback.invalidSettings')); return; }
    pending.current = true;
    setSaving(true);
    try {
      const response = await getMonitorPage({ probeId, page: 1, size: 1 });
      const item = response.data?.items.find(entry => entry.probe.id === probeId);
      if (response.code !== 200) setError(monitorError(t, response, 'common.requestFailed'));
      else if (!item || !item.canAddRule || item.probe.managed) setError(t('aiOps.referenceUnavailable'));
      else if (item.probe.kind === 'SHELL' && !item.shellAllowed) setError(t('monitorRules.shellRequired'));
      else {
        setSelected(item);
        const aggregation = item.probe.aggregation;
        form.setFieldsValue({ metric: monitorMetrics(item.probe)[0]?.key, port: undefined,
          aggregation: aggregation === 'HOST' ? undefined : aggregation });
      }
    } catch { setError(t('common.requestFailed')); }
    finally { pending.current = false; setSaving(false); }
  };
  const decide = async (values: Fields) => {
    if (pending.current || explicit && !probe) return;
    pending.current = true;
    setSaving(true);
    setError('');
    try {
      const condition = {
        name: values.name.trim(), metric: values.metric, comparator: values.comparator, threshold: values.threshold,
        consecutive: values.consecutive, recoveryThreshold: values.recoveryThreshold ?? undefined,
        windowSeconds: values.windowSeconds ?? undefined,
        recoveryConsecutive: values.recoveryConsecutive, enabled: values.enabled,
      };
      if (binding) {
        const body = { ...condition, probeVersion: binding.row.probe.version, version: binding.rule.version,
          planIds: [planId], notifyChannels: [] };
        const response = await changePlanCondition(binding.sub.id!, binding.sub.version, { ...body, requestKey: requestKey(body) });
        if (response.code === 200 && response.data) saved({ triggerId: response.data });
        else setError(monitorError(t, response, 'planRules.changed'));
        return;
      }

      let input: PlanSourceInput;
      if (preview) input = preview.input;
      else {
        const source: Omit<PlanSourceInput, 'requestKey'> = submitted ? {
          ...condition, kind: 'SHELL', targetType: 'agent', targetId: submitted.agentId ?? '*', metric: 'value',
          collector: submitted.collector, intervalSeconds: submitted.intervalSeconds, timeoutSeconds: submitted.timeoutSeconds,
          scriptContent: submitted.scriptContent ?? undefined, unit: submitted.metricUnit ?? undefined,
        } : probe ? {
          ...condition, probeId: probe.id, probeVersion: probe.version, kind: probe.kind,
          targetType: cluster ? 'cluster' : probe.targetAgentId ? 'agent' : 'network',
          targetId: probe.kind === 'TCP' ? tcpEndpoint(probe.target, values.port!) : probe.targetAgentId ?? probe.target,
          intervalSeconds: probe.intervalSeconds, timeoutSeconds: probe.timeoutSeconds,
          aggregation: cluster ? values.aggregation : undefined, unit: unit || undefined,
        } : {
          ...condition, targetType: cluster ? 'cluster' : 'agent', targetId: values.targetId, intervalSeconds: values.intervalSeconds,
          kind: cluster ? 'CLUSTER' : 'HEARTBEAT', aggregation: cluster ? values.aggregation : 'HOST', unit: '%',
        };
        input = { ...source, requestKey: requestKey(source) };
      }
      const response = await resolvePlanSource(planId, preview ? 'apply' : 'preview', input);
      const result = response.data;
      if (response.code !== 200 || !result?.items.length) setError(monitorError(t, response, 'planRules.changed'));
      else if (!preview) setPreview({ result, input });
      else {
        const confirmed = result.items.filter(item => item.triggerId != null);
        if (!confirmed.length) {
          setPreview({ result, input });
          setError(t('planRules.changed'));
          return;
        }
        if (confirmed.length < result.items.length) message.warning(t('planRules.TRIAL_REQUIRED'));
        else message.success(t('common.updateSuccess'));
        saved(confirmed.length === 1 ? { triggerId: confirmed[0].triggerId } : undefined);
      }
    } catch {
      setError(t('planRules.changed'));
    } finally { pending.current = false; setSaving(false); }
  };
  const scope = plan?.targetIds ?? [];
  const disabled = explicit && !probe || !!preview && (preview.result.items.some(item => item.action === 'BLOCKED')
    || !preview.result.items.some(item => ['CREATE', 'REUSE', 'SUBSCRIBED'].includes(item.action)));
  return <Modal open className="ops-editor" title={t(binding ? 'planRules.edit' : 'planRules.add')}
    width="min(600px, calc(100vw - 24px))" okText={t(binding ? 'common.save' : preview ? 'common.confirm' : 'planRules.preview')}
    onOk={() => form.submit()} cancelText={t('common.cancel')} onCancel={() => { if (!pending.current) close(); }}
    confirmLoading={saving} cancelButtonProps={{ disabled: saving }} okButtonProps={{ disabled }}>
    <Form name="planSource" form={form} className="ops-form" layout="vertical" disabled={saving}
      initialValues={{ name: rule?.name ?? submitted?.name, metric: rule?.metric ?? (submitted ? 'value' : undefined),
        comparator: rule?.comparator ?? submitted?.comparator ?? 'GT', threshold: rule?.threshold ?? submitted?.threshold,
        consecutive: rule?.consecutive ?? 1, recoveryThreshold: rule?.recoveryThreshold,
        recoveryConsecutive: rule?.recoveryConsecutive ?? 1, enabled: rule?.enabled ?? submitted?.enabled ?? true,
        windowSeconds: rule?.windowSeconds ?? undefined, intervalSeconds: 60 }} onValuesChange={invalidate} onFinish={decide}>
      {binding ? <Alert type="info" showIcon title={maskChatSecrets(binding.row.probe.name)} description={t('planRules.copy')} />
        : submitted ? <Alert type="info" showIcon title={t('planRules.reusable')}
          description={`${t(`aiOps.collectors.${submitted.collector}`, { defaultValue: submitted.collector })} · ${t('aiOps.planView.frequency', { seconds: submitted.intervalSeconds })}`} />
          : <>
            <Form.Item label={t('aiOps.targetType')}>
              <Select aria-label={t('aiOps.targetType')} value={mode} onChange={(value: Mode) => {
                setMode(value);
                setSelected(undefined);
                invalidate();
                form.setFieldsValue({ targetId: value === 'agent' ? '*' : scope[0], aggregation: value === 'cluster' ? 'ANY' : undefined,
                  metric: value === 'monitor' ? undefined : 'cpu_percent', port: undefined });
              }} options={[
                { label: t('monitor.title'), value: 'monitor' },
                ...(plan?.targetType ? [{ label: t('monitorRules.HEARTBEAT'), value: 'agent' }] : []),
                ...(plan?.targetType === 'cluster' ? [{ label: t('monitorRules.CLUSTER'), value: 'cluster' }] : []),
              ]} />
            </Form.Item>
            {explicit ? <>
              <Form.Item label={t('planRules.probeId')}>
                <Input.Search aria-label={t('planRules.probeId')} inputMode="numeric" enterButton={t('planRules.lookup')}
                  onSearch={value => void lookup(value)} onChange={() => { setSelected(undefined); invalidate(); }} />
              </Form.Item>
              {probe && <p className="ops-plan-muted">{maskChatSecrets(probe.name)} · {t(kindLabel(probe.kind))}
                {' · '}{t('aiOps.planView.frequency', { seconds: probe.intervalSeconds })}</p>}
              {probe?.kind === 'TCP' && <Form.Item name="port" label={t('monitor.port')} rules={[{ required: true, type: 'integer', min: 1, max: 65535 }]}>
                <InputNumber min={1} max={65535} />
              </Form.Item>}
            </> : <div className="ops-fields">
              <Form.Item name="targetId" label={t('monitor.target')} rules={[{ required: true }]}>
                <Select options={cluster ? scope.map(value => ({ value, label: clusterNames?.get(value) ?? t('aiOps.referenceUnavailable') }))
                  : [{ value: '*', label: t('aiOps.allHosts') }, ...[...new Set(hostIds)].filter(id => hostNames?.has(id))
                    .map(value => ({ value, label: hostNames?.get(value) }))]} />
              </Form.Item>
              <Form.Item name="intervalSeconds" label={t('monitor.interval')} rules={[{ required: true, type: 'integer', min: 10, max: 86400 }]}>
                <InputNumber min={10} max={86400} suffix={t('common.seconds')} />
              </Form.Item>
            </div>}
            {cluster && <Form.Item label={t('monitorRules.aggregation')} name="aggregation" rules={[{ required: true }]}>
              <Select disabled={saving || !!probe?.aggregation} options={['ANY', 'AVERAGE'].map(value => ({ value, label: t(`monitorRules.${value}`) }))} />
            </Form.Item>}
          </>}
      {(!explicit || probe) && <>
        <Form.Item name="name" label={t('monitor.name')} rules={[{ required: true, whitespace: true }]}>
          <Input maxLength={128} />
        </Form.Item>
        <div className="ops-fields">
          <Form.Item name="metric" hidden={!!submitted} label={t('aiOps.collector')} rules={[{ required: true }]}>
            <Select options={metrics.map(item => ({ value: item.key, label: item.labelKey ? t(item.labelKey) : item.key }))} />
          </Form.Item>
          <Form.Item name="comparator" label={t('monitor.alertComparator')} rules={[{ required: true }]}>
            <Select options={[...Object.keys(opsComparators), 'NE'].map(value => ({ value, label: opsComparator(value) }))} />
          </Form.Item>
          <Form.Item name="threshold" label={t('monitor.alertThreshold')} rules={[{ required: true, type: 'number' }]}>
            <InputNumber suffix={unit} />
          </Form.Item>
          <Form.Item name="consecutive" label={t('monitorRules.consecutive')} rules={[{ required: true, type: 'integer', min: 1 }]}>
            <InputNumber min={1} />
          </Form.Item>
          <Form.Item name="recoveryThreshold" label={t('monitorRules.recoveryThreshold')}>
            <InputNumber suffix={unit} />
          </Form.Item>
          <Form.Item name="recoveryConsecutive" label={t('monitorRules.recoveryConsecutive')} rules={[{ required: true, type: 'integer', min: 1 }]}>
            <InputNumber min={1} />
          </Form.Item>
        </div>
        <WindowField interval={probe?.intervalSeconds ?? submitted?.intervalSeconds ?? interval ?? 10} />
        <Form.Item name="enabled" label={t('monitor.enabled')} valuePropName="checked"><Switch /></Form.Item>
      </>}
      {preview && <SourcePreview result={preview.result} hosts={hostNames} />}
      {submitted && preview?.result.items.some(item => item.action === 'TRIAL_REQUIRED') &&
        <Button onClick={close}>{t('common.back')} · {t('aiOps.newRule')}</Button>}
      {error && <Alert type="warning" showIcon title={error}
        action={preview && <Button onClick={invalidate}>{t('common.back')}</Button>} />}
    </Form>
  </Modal>;
}
