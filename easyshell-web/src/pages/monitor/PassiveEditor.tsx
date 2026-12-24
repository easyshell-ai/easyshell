import { useRef, useState } from 'react';
import { Alert, Button, Form, Input, InputNumber, Select } from 'antd';
import { useTranslation } from 'react-i18next';
import { createPassiveMonitor, getPassiveTargets, type PassiveInput } from '../../api/monitor';
import { useOpsResource } from '../../hooks/useOpsResource';
import { monitorError } from './monitorError';
import { maskChatSecrets } from '../../utils/chatDisplay';
import FormModal from '../../components/form/FormModal';
import { useOpsDraft } from '../ai/ai-opsDraft';

const initial = { targetType: 'agent', metric: 'cpu_percent', intervalSeconds: 60, aggregation: 'ANY' };

export default function PassiveEditor({ close, saved }: { close: () => void; saved: (id: number) => void }) {
  const { t } = useTranslation();
  const targets = useOpsResource(getPassiveTargets);
  const [form] = Form.useForm<PassiveInput>();
  const draft = useOpsDraft(form, initial);
  const cluster = Form.useWatch('targetType', form) === 'cluster';
  const options = cluster ? targets.data?.clusters : targets.data?.agents;
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const pending = useRef(false);
  const submit = async (values: PassiveInput) => {
    if (pending.current || !options?.some(target => target.id === values.targetId)) return;
    pending.current = true;
    setSaving(true);
    setError('');
    try {
      const response = await createPassiveMonitor({
        ...values, name: values.name.trim(), aggregation: values.targetType === 'agent' ? 'HOST' : values.aggregation,
      });
      if (response.code === 200 && response.data) saved(response.data);
      else setError(monitorError(t, response, 'monitor.saveFailed'));
    } catch {
      setError(t('monitor.saveFailed'));
    } finally {
      pending.current = false;
      setSaving(false);
    }
  };
  return <FormModal open title={t('monitorRules.createPassive')} onCancel={() => { if (!pending.current) close(); }}
    okText={t('common.create')} busy={saving} dirty={draft.dirty} onOk={() => form.submit()}
    okButtonProps={{ disabled: !options?.length || targets.error }}>
    <Form name="passive" layout="vertical" form={form} onFinish={submit} disabled={saving}
      initialValues={initial} scrollToFirstError={{ focus: true }} onValuesChange={changed => {
        if ('targetType' in changed) form.resetFields(['targetId']);
        draft.refresh();
        setError('');
      }}>
      <Form.Item name="name" label={t('monitor.name')} rules={[{ required: true, whitespace: true }]}>
        <Input maxLength={128} />
      </Form.Item>
      <div className="monitor-form-grid">
        <Form.Item name="targetType" label={t('aiOps.targetType')}>
          <Select options={[
            { value: 'agent', label: t('aiOps.scope.HOST') }, { value: 'cluster', label: t('aiOps.scope.CLUSTER') },
          ]} />
        </Form.Item>
        <Form.Item name="targetId" label={t('monitor.target')} rules={[{ required: true }]}>
          <Select loading={targets.loading} showSearch={{ optionFilterProp: 'label' }} options={options?.map(target => ({
            value: target.id, label: maskChatSecrets(target.name),
          }))} />
        </Form.Item>
        <Form.Item name="metric" label={t('aiOps.collector')}>
          <Select options={['cpu_percent', 'memory_percent'].map(value => ({ value, label: t(`monitorRules.${value}`) }))} />
        </Form.Item>
        <Form.Item name="intervalSeconds" label={t('monitor.interval')} rules={[{ required: true, type: 'integer', min: 10, max: 86400 }]}>
          <InputNumber min={10} max={86400} suffix="s" />
        </Form.Item>
      </div>
      {cluster && <Form.Item name="aggregation" label={t('monitorRules.aggregation')} rules={[{ required: true }]}>
        <Select options={['ANY', 'AVERAGE'].map(value => ({ value, label: t(`monitorRules.${value}`) }))} />
      </Form.Item>}
      {targets.error && <Alert type="error" showIcon title={t('aiOps.optionsUnavailable')}
        action={<Button size="small" onClick={targets.reload}>{t('common.retry')}</Button>} />}
      {options?.length === 0 && <Alert showIcon type="info" title={t('aiOps.noResources')} />}
      {error && <Alert type="error" showIcon title={error} />}
    </Form>
  </FormModal>;
}
