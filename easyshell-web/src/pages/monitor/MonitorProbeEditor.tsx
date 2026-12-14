import { useRef, useState } from 'react';
import { Alert, AutoComplete, Form, Input, InputNumber, Modal, Select, Space, Switch, Typography, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { operationError } from '../../i18n/visibleError';
import { createMonitorProbe, updateMonitorProbe, type MonitorProbe, type MonitorProbeInput } from '../../api/monitor';
import type { Agent } from '../../types';
import { RetentionFields } from './RetentionSettings';
import { monitorKinds, readProbeJson } from './probeFields';
import OpsFormField from '../ai/OpsFormField';
import './monitor.css';

interface MonitorProbeEditorProps {
  probe?: MonitorProbe | null;
  networkOnly?: boolean;
  hosts?: Agent[];
  probes?: MonitorProbe[];
  onClose: () => void;
  onSaved: (probe: MonitorProbe) => void;
}

type ProbeFields = Pick<MonitorProbeInput, 'name' | 'kind' | 'enabled' | 'target' | 'intervalSeconds' |
  'timeoutSeconds' | 'retentionEnabled' | 'retentionDays'> & {
  targetAgentId?: string;
  scriptContent?: string;
  count?: number;
  port?: number;
  attempts?: number;
  expectedStatus?: number;
  maxBytesMb?: number;
  metricKey?: string;
  metricUnit?: string;
  alertComparator?: string;
  alertThreshold?: number;
  notifyChannels?: string[];
};

const shellTemplate = `bytes=$(curl -sS --max-time 10 -o /dev/null -w '%{size_download} %{time_total}' https://www.baidu.com)
set -- $bytes
awk -v b="$1" -v s="$2" 'BEGIN { if (s <= 0) exit 2; printf "{\\"download_mbps\\":%.3f}\\n", b*8/1000000/s }'`;
const defaultProbeFields = {
  kind: 'PING', enabled: true, intervalSeconds: 60, timeoutSeconds: 10, retentionEnabled: true, retentionDays: 7,
  count: 4, port: 443, attempts: 3, expectedStatus: 200, maxBytesMb: 10,
  metricKey: 'download_mbps', metricUnit: 'Mbps', alertComparator: 'LT', notifyChannels: [], scriptContent: shellTemplate,
};

function probeFields(probe?: MonitorProbe | null, networkOnly = false) {
  if (!probe) return { ...defaultProbeFields, kind: networkOnly ? 'HTTP' : defaultProbeFields.kind };
  const config = readProbeJson(probe.configJson);
  const contract = readProbeJson(probe.resultContractJson);
  const alert = readProbeJson(probe.alertJson);
  const firstMetric = Array.isArray(contract.metrics) ? contract.metrics[0] as { key?: string; unit?: string } | undefined : undefined;
  return {
    ...defaultProbeFields,
    name: probe.name, kind: probe.kind, enabled: probe.enabled, target: probe.target,
    retentionEnabled: probe.retentionEnabled ?? false, retentionDays: probe.retentionDays ?? 7,
    targetAgentId: probe.targetAgentId || undefined, scriptContent: probe.scriptContent || shellTemplate,
    intervalSeconds: probe.intervalSeconds, timeoutSeconds: probe.timeoutSeconds,
    count: config.count ?? 4, port: config.port ?? 443, attempts: config.attempts ?? 3,
    expectedStatus: config.expectedStatus ?? 200, maxBytesMb: Math.round(Number(config.maxBytes ?? 10 * 1024 * 1024) / (1024 * 1024)),
    metricKey: firstMetric?.key || 'download_mbps', metricUnit: firstMetric?.unit || 'Mbps',
    alertComparator: alert.comparator || 'GT', alertThreshold: alert.threshold,
    notifyChannels: Array.isArray(alert.notifyChannels) ? alert.notifyChannels : [],
  };
}

function configFor(values: ProbeFields): Record<string, number> {
  switch (values.kind) {
    case 'PING': return { count: values.count ?? 4 };
    case 'TCP': return { port: values.port ?? 443, attempts: values.attempts ?? 3 };
    case 'HTTP': return { expectedStatus: values.expectedStatus ?? 200 };
    case 'BANDWIDTH': return { maxBytes: Math.max(1, values.maxBytesMb ?? 10) * 1024 * 1024 };
    default: return {};
  }
}

function ProbeEditorForm({ probe, networkOnly = false, hosts = [], probes = [], onClose, onSaved }: MonitorProbeEditorProps) {
  const { t } = useTranslation();
  const [form] = Form.useForm<ProbeFields>();
  const [initialValues] = useState(() => probeFields(probe, networkOnly));
  const kind = Form.useWatch('kind', form) ?? initialValues.kind;
  const [saving, setSaving] = useState(false);
  const pending = useRef(false);
  const advanced = useRef<HTMLDetailsElement>(null);
  const allowedKinds = networkOnly ? monitorKinds.filter(value => value !== 'SHELL') : monitorKinds;
  const unavailable = networkOnly && probe?.kind === 'SHELL';
  const hostOptions = hosts.map(host => ({
    value: host.id,
    label: `${host.hostname || host.id}${host.ip ? ` · ${host.ip}` : ''}${host.status === 1 ? '' : ' (offline)'}`,
  }));
  const targets = new Map<string, string>();
  hosts.forEach(host => {
    const value = host.ip || host.hostname;
    if (value) targets.set(value, `${host.hostname || host.id}${host.ip ? ` · ${host.ip}` : ''}`);
  });
  if (networkOnly) {
    probes.forEach(item => {
      if (item.kind !== 'SHELL' && item.target && !targets.has(item.target)) targets.set(item.target, item.target);
    });
  }
  const targetOptions = Array.from(targets, ([value, label]) => ({ value, label }));

  const submit = async (values: ProbeFields) => {
    if (pending.current || unavailable || !allowedKinds.includes(values.kind)) return;
    pending.current = true;
    setSaving(true);
    const shell = values.kind === 'SHELL';
    const metricKey = values.metricKey || 'value';
    const payload: MonitorProbeInput = {
      name: values.name,
      kind: values.kind,
      enabled: values.enabled !== false,
      target: shell ? values.targetAgentId ?? '' : values.target,
      configJson: JSON.stringify(configFor(values)),
      intervalSeconds: values.intervalSeconds,
      timeoutSeconds: values.timeoutSeconds,
      targetAgentId: shell ? values.targetAgentId : null,
      scriptContent: shell ? values.scriptContent : null,
      resultContractJson: shell
        ? JSON.stringify({ metrics: [{ key: metricKey, jsonPath: `$.${metricKey}`, unit: values.metricUnit || '' }] }) : null,
      alertJson: shell && values.alertThreshold != null
        ? JSON.stringify({ metric: metricKey, comparator: values.alertComparator || 'GT', threshold: values.alertThreshold,
          notifyChannels: values.notifyChannels || [] }) : null,
      retentionEnabled: values.retentionEnabled,
      retentionDays: values.retentionDays,
    };
    let saved: MonitorProbe | undefined;
    try {
      const response = probe ? await updateMonitorProbe(probe.id, payload) : await createMonitorProbe(payload);
      if (response.code === 200 && response.data) saved = response.data;
      else message.error(operationError(t, response, 'monitor.saveFailed'));
    } catch {
      message.error(t('monitor.saveFailed'));
    } finally {
      pending.current = false;
      setSaving(false);
    }
    if (saved) {
      message.success(t('monitor.saved'));
      onSaved(saved);
    }
  };

  return <Modal open title={t(probe ? 'monitor.edit' : 'monitor.create')} width="min(640px, calc(100vw - 24px))"
    onCancel={() => { if (!pending.current) onClose(); }} onOk={() => form.submit()} confirmLoading={saving}
    closable={!saving} keyboard={!saving} mask={{ closable: !saving }} cancelButtonProps={{ disabled: saving }}
    okButtonProps={{ disabled: unavailable }}>
    {unavailable ? <Alert showIcon type="warning" title={t('aiOps.referenceUnavailable')} /> :
      <Form name="monitorProbe" form={form} layout="vertical" initialValues={initialValues} onFinish={submit} disabled={saving}
        onFinishFailed={({ errorFields: [first] }) => {
          if (!first) return;
          if (advanced.current?.querySelector(`[id="monitorProbe_${first.name.join('_')}"]`)) advanced.current.open = true;
          requestAnimationFrame(() => form.scrollToField(first.name, { focus: true }));
        }}>
        <Form.Item name="name" label={t('monitor.name')} rules={[{ required: true }]}><Input maxLength={128} /></Form.Item>
        <div className="monitor-form-grid">
          <Form.Item name="kind" label={t('monitor.kindLabel')} rules={[{ required: true }]}>
            <Select options={allowedKinds.map(value => ({ value, label: t(`monitor.kind.${value}`) }))} />
          </Form.Item>
          <Form.Item name="enabled" label={t('monitor.enabled')} valuePropName="checked"><Switch /></Form.Item>
        </div>
        {kind === 'SHELL' ? <>
           <OpsFormField name="targetAgentId" fieldId="monitorProbe_targetAgentId" label={t('monitor.agent')}
             rules={[{ required: true }]} hint={t('monitor.agentHint')}>
             <Select showSearch optionFilterProp="label" options={hostOptions} placeholder={t('monitor.agentPlaceholder')} />
           </OpsFormField>
           <OpsFormField name="scriptContent" fieldId="monitorProbe_scriptContent" label={t('monitor.script')}
             rules={[{ required: true }]} hint={t('monitor.scriptHint')}>
             <Input.TextArea rows={7} />
           </OpsFormField>
          <Space size={12} wrap>
            <Form.Item name="metricKey" label={t('monitor.metricKey')} rules={[{ required: true }]}>
              <Input placeholder="download_mbps" style={{ width: 180 }} />
            </Form.Item>
            <Form.Item name="metricUnit" label={t('monitor.metricUnit')}><Input placeholder="Mbps" style={{ width: 100 }} /></Form.Item>
          </Space>
          <Space size={12} wrap>
            <Form.Item name="alertComparator" label={t('monitor.alertComparator')}>
              <Select style={{ width: 110 }} options={['GT', 'GTE', 'LT', 'LTE', 'EQ'].map(value => ({ value, label: value }))} />
            </Form.Item>
            <Form.Item name="alertThreshold" label={t('monitor.alertThreshold')}>
              <InputNumber style={{ width: 130 }} />
            </Form.Item>
            <Form.Item name="notifyChannels" label={t('monitor.notifyChannels')} style={{ minWidth: 220 }}>
              <Select mode="multiple" allowClear options={['dingtalk', 'feishu', 'slack', 'wechat-work'].map(value => ({ value, label: t(`aiConfig.channel.${value === 'wechat-work' ? 'wechatWork' : value}`) }))} />
            </Form.Item>
          </Space>
        </> : <>
           <OpsFormField name="target" fieldId="monitorProbe_target" label={t('monitor.target')}
             rules={[{ required: true }]} hint={t('monitor.targetHint')}>
             <AutoComplete options={targetOptions} placeholder="baidu.com / https://www.baidu.com" />
           </OpsFormField>
         </>}
         <details ref={advanced} className="ops-raw ops-advanced">
           <summary>{t('settingsDialog.advanced')}</summary>
           <div className="monitor-form-grid">
             <Form.Item name="intervalSeconds" label={t('monitor.interval')} rules={[{ required: true, type: 'integer', min: 5, max: 86400 }]}>
               <InputNumber min={5} max={86400} suffix="s" style={{ width: '100%' }} />
             </Form.Item>
             <Form.Item name="timeoutSeconds" label={t('monitor.timeout')} rules={[{ required: true, type: 'integer', min: 1, max: 120 }]}>
               <InputNumber min={1} max={120} suffix="s" style={{ width: '100%' }} />
             </Form.Item>
           </div>
           {kind === 'PING' && <Form.Item name="count" label={t('monitor.pingCount')}><InputNumber min={1} max={20} /></Form.Item>}
          {kind === 'TCP' && <Space size={12} wrap>
            <Form.Item name="port" label={t('monitor.port')}><InputNumber min={1} max={65535} /></Form.Item>
            <Form.Item name="attempts" label={t('monitor.attempts')}><InputNumber min={1} max={10} /></Form.Item>
          </Space>}
          {kind === 'HTTP' && <Form.Item name="expectedStatus" label={t('monitor.expectedStatus')}><InputNumber min={100} max={599} /></Form.Item>}
           {kind === 'BANDWIDTH' && <Form.Item name="maxBytesMb" label={t('monitor.maxBytes')}><InputNumber min={1} max={100} suffix="MB" /></Form.Item>}
           <Typography.Title level={5}>{t('aiOps.retention')}</Typography.Title>
           <RetentionFields />
         </details>
      </Form>}
  </Modal>;
}

export default function MonitorProbeEditor(props: MonitorProbeEditorProps) {
  return <ProbeEditorForm key={`${props.probe?.id ?? 'new'}:${props.networkOnly === true}`} {...props} />;
}
