import { useState } from 'react';
import { Alert, Button, Form, Input, InputNumber, Modal, Spin, Switch } from 'antd';
import { useTranslation } from 'react-i18next';
import { operationError } from '../../i18n/visibleError';
import { getMonitorCleanupSettings, saveMonitorCleanupSettings, saveMonitorProbeRetention, type MonitorProbe, type MonitorRetention } from '../../api/monitor';
import { useOpsResource } from '../../hooks/useOpsResource';

export function RetentionFields() {
  const { t } = useTranslation();
  return <>
    <Form.Item name="retentionEnabled" label={t('aiOps.retentionEnabled')} valuePropName="checked" extra={t('aiOps.retentionHint')}>
      <Switch />
    </Form.Item>
    <Form.Item name="retentionDays" label={t('aiOps.retentionDays')} rules={[{ required: true, type: 'integer', min: 1, max: 365 }]}>
      <InputNumber min={1} max={365} />
    </Form.Item>
  </>;
}

export function ProbeRetentionSettings({ probe, close, saved }: {
  probe: Pick<MonitorProbe, 'id' | 'name' | 'retentionEnabled' | 'retentionDays'>; close: () => void; saved: () => void;
}) {
  const { t } = useTranslation();
  const [form] = Form.useForm<MonitorRetention>();
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const submit = async (values: MonitorRetention) => {
    if (saving) return;
    setSaving(true);
    setError('');
    try {
      const response = await saveMonitorProbeRetention(probe.id, values);
      if (response.code === 200) saved();
      else setError(operationError(t, response, 'aiOps.retentionSaveFailed'));
    } catch {
      setError(t('aiOps.retentionSaveFailed'));
    } finally {
      setSaving(false);
    }
  };
  return <Modal open title={`${t('aiOps.retention')} · ${probe.name}`} onCancel={() => { if (!saving) close(); }} onOk={() => form.submit()}
    okText={t('common.save')} confirmLoading={saving} cancelButtonProps={{ disabled: saving }}>
    {error && <Alert type="error" showIcon title={error} />}
    <Form form={form} layout="vertical" onFinish={submit}
      initialValues={{ retentionEnabled: probe.retentionEnabled ?? false, retentionDays: probe.retentionDays ?? 7 }}>
      <RetentionFields />
    </Form>
  </Modal>;
}

export function CleanupSettings({ close }: { close: () => void }) {
  const { t } = useTranslation();
  const settings = useOpsResource(getMonitorCleanupSettings);
  const [form] = Form.useForm<{ time: string }>();
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const submit = async ({ time }: { time: string }) => {
    if (saving) return;
    setSaving(true);
    setError('');
    try {
      const response = await saveMonitorCleanupSettings(time);
      if (response.code === 200) close();
      else setError(operationError(t, response, 'aiOps.retentionSaveFailed'));
    } catch {
      setError(t('aiOps.retentionSaveFailed'));
    } finally {
      setSaving(false);
    }
  };
  return <Modal open title={t('aiOps.cleanupSettings')} confirmLoading={saving} onCancel={() => { if (!saving) close(); }} onOk={() => form.submit()}
    okText={t('common.save')} okButtonProps={{ disabled: !settings.data || settings.error }} cancelButtonProps={{ disabled: saving }}>
    {settings.loading && <Spin />}
    {(error || settings.error) && <Alert type="error" showIcon title={error || t('aiOps.retentionUnavailable')}
      action={<Button size="small" onClick={settings.reload}>{t('common.retry')}</Button>} />}
    {settings.data && <Form form={form} layout="vertical" onFinish={submit} initialValues={{ time: settings.data.cleanupTime.slice(0, 5) }}>
      <Form.Item name="time" label={t('aiOps.cleanupTime')} extra={t('aiOps.cleanupHint')}
        rules={[{ required: true, pattern: /^([01]\d|2[0-3]):[0-5]\d$/ }]}>
        <Input type="time" />
      </Form.Item>
    </Form>}
  </Modal>;
}
