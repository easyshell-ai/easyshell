import { useRef, useState } from 'react';
import { Alert, Checkbox, Form, Input, InputNumber, Modal, Select, Switch, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { getAiConfig } from '../../api/ai';
import {
  createMonitorTrigger, updateMonitorTrigger, type MonitorRow, type PlanChoice, type RuleView, type TriggerInput,
} from '../../api/monitor';
import { useOpsResource } from '../../hooks/useOpsResource';
import { monitorError } from './monitorError';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { newIdempotencyKey } from '../../utils/idempotencyKey';
import { opsComparator, opsComparators } from '../ai/opsPresentation';
import { monitorMetrics, notificationLabel } from './probeFields';
import WindowField from './WindowField';

type Fields = Omit<TriggerInput, 'requestKey' | 'probeVersion' | 'version'>;

export default function TriggerEditor({ row, rule, plans, planId, close, saved }: {
  row: MonitorRow; rule?: RuleView; plans: PlanChoice[]; planId?: number; close: () => void; saved: (id: number) => void;
}) {
  const { t } = useTranslation();
  const [form] = Form.useForm<Fields>();
  const config = useOpsResource(getAiConfig);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const pending = useRef(false);
  const retry = useRef<{ fingerprint: string; key: string } | null>(null);
  const metrics = monitorMetrics(row.probe);
  const optIn = row.probe.kind === 'SHELL' && !row.shellAllowed;
  const selectedPlans = rule ? rule.subscriptions.flatMap(sub => sub.planId ? [sub.planId] : [])
    : plans.some(plan => plan.id === planId) ? [planId!] : [];
  const selectedChannels = rule ? rule.subscriptions.flatMap(sub => sub.destination.startsWith('NOTIFY:')
    ? [sub.destination.slice(7)] : []) : selectedPlans.length ? [] : ['inapp'];
  const channels = new Set(['inapp', ...selectedChannels, ...Object.entries(config.data?.channels ?? {})
    .filter(([, channel]) => channel.enabled).map(([key]) => key)]);
  const initial: Partial<Fields> = {
    name: rule?.name, enabled: rule?.enabled ?? true, metric: rule?.metric ?? metrics[0].key,
    comparator: rule?.comparator ?? 'GT', threshold: rule?.threshold, consecutive: rule?.consecutive ?? 1,
    recoveryThreshold: rule?.recoveryThreshold, recoveryConsecutive: rule?.recoveryConsecutive ?? 1,
    windowSeconds: rule?.windowSeconds ?? undefined,
    planIds: selectedPlans, notifyChannels: selectedChannels,
  };
  const metric = Form.useWatch('metric', form) ?? initial.metric;
  const unit = metrics.find(item => item.key === metric)?.unit;
  const submit = async (values: Fields) => {
    if (pending.current) return;
    if (!values.planIds?.length && !values.notifyChannels?.length) {
      setError(t('monitorRules.chooseDestination'));
      return;
    }
    const input = {
      ...values, name: values.name.trim(), planIds: values.planIds ?? [], notifyChannels: values.notifyChannels ?? [],
      recoveryThreshold: values.recoveryThreshold ?? undefined, windowSeconds: values.windowSeconds ?? undefined,
      probeVersion: row.probe.version,
      ...(rule && { version: rule.version }),
    };
    const fingerprint = JSON.stringify(input);
    if (retry.current?.fingerprint !== fingerprint) retry.current = { fingerprint, key: newIdempotencyKey() };
    const body = { ...input, requestKey: retry.current.key };
    pending.current = true;
    setSaving(true);
    setError('');
    try {
      const response = rule?.id ? await updateMonitorTrigger(rule.id, body) : await createMonitorTrigger(row.probe.id, body);
      if (response.code === 200 && response.data) {
        message.success(t(rule ? 'common.updateSuccess' : 'common.createSuccess'));
        saved(response.data);
      } else setError(monitorError(t, response, 'aiOps.ruleSaveFailed'));
    } catch {
      setError(t('aiOps.ruleSaveFailed'));
    } finally {
      pending.current = false;
      setSaving(false);
    }
  };
  return <Modal open title={`${t(rule ? 'aiOps.editRule' : 'monitorRules.add')} · ${maskChatSecrets(row.probe.name)}`}
    width="min(600px, calc(100vw - 24px))" okText={t('common.save')} onOk={() => form.submit()}
    onCancel={() => { if (!pending.current) close(); }} confirmLoading={saving} cancelButtonProps={{ disabled: saving }}>
    <Form name="trigger" form={form} initialValues={initial} layout="vertical" onFinish={submit} disabled={saving}>
      <Form.Item name="name" label={t('monitor.name')} rules={[{ required: true, whitespace: true }]}>
        <Input maxLength={128} />
      </Form.Item>
      <div className="monitor-form-grid">
        <Form.Item name="metric" label={t('aiOps.collector')} rules={[{ required: true }]}>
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
      <WindowField interval={row.probe.intervalSeconds} />
      <Form.Item name="planIds" label={t('aiOps.plans')}>
        <Select mode="multiple" allowClear showSearch={{ optionFilterProp: 'label' }}
          options={plans.map(plan => ({ value: plan.id, label: [maskChatSecrets(plan.name),
            !plan.enabled ? t('aiOps.paused') : !plan.wakeEnabled ? t('monitorRules.wakePaused') : null].filter(Boolean).join(' · ') }))} />
      </Form.Item>
      <Form.Item name="notifyChannels" label={t('monitor.notifyChannels')} extra={config.error && t('aiOps.optionsUnavailable')}>
        <Select mode="multiple" allowClear loading={config.loading}
          options={Array.from(channels, value => ({ value, label: t(notificationLabel(value), { defaultValue: value }) }))} />
      </Form.Item>
      {optIn && <Form.Item name="allowShell" valuePropName="checked" rules={[{
        validator: (_, value) => value ? Promise.resolve() : Promise.reject(new Error(t('monitorRules.shellRequired'))),
      }]}>
        <Checkbox>{t('monitorRules.allowShell', { revision: row.probe.collectionRevision })}</Checkbox>
      </Form.Item>}
      <Form.Item name="enabled" label={t('monitor.enabled')} valuePropName="checked"><Switch /></Form.Item>
      {error && <Alert type="error" showIcon title={error} />}
    </Form>
  </Modal>;
}
