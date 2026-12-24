import { useRef, useState } from 'react';
import { Alert, AutoComplete, Form, Input, InputNumber, Select, Switch, Typography, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { monitorError } from './monitorError';
import { createMonitorProbe, getMonitorProbe, updateMonitorProbe, type MonitorProbe, type MonitorProbeInput } from '../../api/monitor';
import type { Agent } from '../../types';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { RetentionFields } from './RetentionSettings';
import { activeKinds, readProbeJson } from './probeFields';
import OpsFormField from '../ai/OpsFormField';
import { useOpsDraft } from '../ai/ai-opsDraft';
import FormModal from '../../components/form/FormModal';
import './monitor.css';

interface MonitorProbeEditorProps {
  probe?: MonitorProbe | null;
  networkOnly?: boolean;
  hosts?: Agent[];
  probes?: Pick<MonitorProbe, 'kind' | 'target'>[];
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
  connectionMode?: 'COLD' | 'REUSE';
  metricKey?: string;
  metricUnit?: string;
};

const shellTemplate = `bytes=$(curl -sS --max-time 10 -o /dev/null -w '%{size_download} %{time_total}' https://www.baidu.com)
set -- $bytes
awk -v b="$1" -v s="$2" 'BEGIN { if (s <= 0) exit 2; printf "{\\"download_mbps\\":%.3f}\\n", b*8/1000000/s }'`;
const defaultProbeFields = {
  kind: 'PING', enabled: true, intervalSeconds: 60, timeoutSeconds: 10, retentionEnabled: true, retentionDays: 7,
  count: 4, port: 443, attempts: 3, expectedStatus: 200, maxBytesMb: 10, connectionMode: 'COLD',
  metricKey: 'download_mbps', metricUnit: 'Mbps', scriptContent: shellTemplate,
};

function probeFields(probe?: MonitorProbe | null, networkOnly = false) {
  if (!probe) return { ...defaultProbeFields, kind: networkOnly ? 'HTTP' : defaultProbeFields.kind };
  const config = readProbeJson(probe.configJson);
  const contract = readProbeJson(probe.resultContractJson);
  const firstMetric = Array.isArray(contract.metrics) ? contract.metrics[0] as { key?: string; unit?: string } | undefined : undefined;
  return {
    ...defaultProbeFields,
    name: probe.name, kind: probe.kind, enabled: probe.enabled, target: probe.target,
    retentionEnabled: probe.retentionEnabled ?? false, retentionDays: probe.retentionDays ?? 7,
    targetAgentId: probe.targetAgentId || undefined, scriptContent: probe.scriptContent ?? '',
    intervalSeconds: probe.intervalSeconds, timeoutSeconds: probe.timeoutSeconds,
    count: config.count ?? 4, port: config.port ?? 443, attempts: config.attempts ?? 3,
    expectedStatus: config.expectedStatus ?? 200, maxBytesMb: Math.round(Number(config.maxBytes ?? 10 * 1024 * 1024) / (1024 * 1024)),
    connectionMode: config.connectionMode === 'REUSE' ? 'REUSE' : 'COLD',
    metricKey: firstMetric?.key || 'value', metricUnit: firstMetric?.unit ?? '',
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
  const draft = useOpsDraft(form, initialValues);
  const kind = Form.useWatch('kind', form) ?? initialValues.kind;
  const interval = Form.useWatch('intervalSeconds', form);
  const [saving, setSaving] = useState(false);
  const pending = useRef(false);
  const advanced = useRef<HTMLDetailsElement>(null);
  const allowedKinds = networkOnly ? activeKinds.filter(value => value !== 'SHELL') : activeKinds;
  const unavailable = !!probe && !allowedKinds.includes(probe.kind);
  const contract = readProbeJson(probe?.resultContractJson);
  const fixedMetrics = Array.isArray(contract.metrics) && contract.metrics.length > 1;
  const hostOptions = hosts.map(host => ({
    value: host.id,
    label: `${host.hostname || host.id}${host.ip ? ` · ${host.ip}` : ''}${host.status === 1 ? '' : ` (${t('host.offline')})`}`,
  }));
  const targets = new Map<string, string>();
  hosts.forEach(host => {
    const value = host.ip || host.hostname;
    if (value) targets.set(value, `${host.hostname || host.id}${host.ip ? ` · ${host.ip}` : ''}`);
  });
  if (networkOnly) {
    probes.forEach(item => {
      if (allowedKinds.includes(item.kind) && item.target && !targets.has(item.target)) targets.set(item.target, item.target);
    });
  }
  const targetOptions = Array.from(targets, ([value, label]) => ({ value, label }));

  const submit = async (values: ProbeFields) => {
    if (pending.current || unavailable || !allowedKinds.includes(values.kind)) return;
    pending.current = true;
    setSaving(true);
    const shell = values.kind === 'SHELL';
    const metricKey = values.metricKey || 'value';
    const configChanged = !probe || form.isFieldsTouched(['count', 'port', 'attempts', 'expectedStatus', 'maxBytesMb']);
    const modeChanged = (values.kind === 'HTTP' || values.kind === 'BANDWIDTH')
      && values.connectionMode !== initialValues.connectionMode;
    const config = { ...readProbeJson(probe?.configJson), ...(configChanged && configFor(values)) };
    if (modeChanged && values.connectionMode === 'REUSE') config.connectionMode = 'REUSE';
    else if (modeChanged) delete config.connectionMode;
    const payload: MonitorProbeInput = {
      name: values.name,
      kind: values.kind,
      enabled: probe ? probe.enabled : values.enabled !== false,
      target: shell ? values.targetAgentId ?? '' : values.target,
      configJson: probe && !configChanged && !modeChanged ? probe.configJson : JSON.stringify(config),
      intervalSeconds: values.intervalSeconds,
      timeoutSeconds: values.timeoutSeconds,
      targetAgentId: shell ? values.targetAgentId : null,
      scriptContent: shell ? values.scriptContent : null,
      resultContractJson: !shell ? null : probe?.kind === 'SHELL' && (fixedMetrics ||
        (metricKey === initialValues.metricKey && values.metricUnit === initialValues.metricUnit))
        ? probe.resultContractJson
        : JSON.stringify({ metrics: [{ key: metricKey, jsonPath: `$.${metricKey}`, unit: values.metricUnit || '' }] }),
      alertJson: probe?.alertJson ?? null,
      retentionEnabled: values.retentionEnabled,
      retentionDays: values.retentionDays,
    };
    let saved: MonitorProbe | undefined;
    try {
      if (probe) {
        // The legacy PUT requires enabled and treats omission as true. Never submit a stale switch value.
        const fresh = await getMonitorProbe(probe.id);
        if (fresh.code !== 200 || fresh.data?.id !== probe.id || fresh.data.version !== probe.version
          || fresh.data.enabled !== probe.enabled) {
          message.error(monitorError(t, fresh, 'errors.VERSION_CONFLICT'));
          return;
        }
      }
      const response = probe ? await updateMonitorProbe(probe.id, payload) : await createMonitorProbe(payload);
      if (response.code === 200 && response.data) saved = response.data;
      else message.error(monitorError(t, response, 'monitor.saveFailed'));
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

  return <FormModal open title={t(probe ? 'monitor.edit' : 'monitor.create')} width="min(640px, calc(100vw - 24px))"
    onCancel={() => { if (!pending.current) onClose(); }} onOk={() => form.submit()} busy={saving} dirty={draft.dirty}
    okButtonProps={{ disabled: unavailable }}>
    {unavailable ? <Alert showIcon type="warning" title={t('aiOps.referenceUnavailable')} /> :
      <Form name="monitorProbe" form={form} layout="vertical" initialValues={initialValues} onFinish={submit} disabled={saving}
        onValuesChange={draft.refresh}
        onFinishFailed={({ errorFields }) => {
          const [first] = errorFields;
          if (!first) return;
          if (advanced.current && errorFields.some(({ name }) => advanced.current?.contains(document.getElementById(`monitorProbe_${name.join('_')}`)))) {
            advanced.current.open = true;
          }
          requestAnimationFrame(() => form.scrollToField(first.name, { focus: true }));
        }}>
        <div className="monitor-form-grid">
          <Form.Item name="name" label={t('monitor.name')} rules={[{ required: true, whitespace: true }]}><Input maxLength={128} /></Form.Item>
          <Form.Item name="kind" label={t('monitor.kindLabel')} rules={[{ required: true }]}>
            <Select disabled={saving || !!probe} options={allowedKinds.map(value => ({ value, label: t(`monitor.kind.${value}`) }))} />
          </Form.Item>
        </div>
        {kind === 'SHELL' ? <>
           <OpsFormField name="targetAgentId" fieldId="monitorProbe_targetAgentId" label={t('monitor.agent')}
             rules={[{ required: true }]} hint={t('monitor.agentHint')}>
             <Select showSearch={{ optionFilterProp: 'label' }} options={hostOptions} placeholder={t('monitor.agentPlaceholder')} />
           </OpsFormField>
           <OpsFormField name="scriptContent" fieldId="monitorProbe_scriptContent" label={t('monitor.script')}
             rules={[{ required: true, whitespace: true }]} hint={t('monitor.scriptHint')}>
             <Input.TextArea className="es-form-code" autoSize={{ minRows: 7, maxRows: 14 }}
               spellCheck={false} autoCapitalize="off" autoCorrect="off" />
           </OpsFormField>
          {fixedMetrics ? <Form.Item label={t('monitor.contract')}>
            <pre className="monitor-code">{maskChatSecrets(probe?.resultContractJson ?? '')}</pre>
          </Form.Item> : <div className="monitor-form-grid">
            <Form.Item name="metricKey" label={t('monitor.metricKey')} rules={[{ required: true }]}>
              <Input placeholder="download_mbps" />
            </Form.Item>
            <Form.Item name="metricUnit" label={t('monitor.metricUnit')}><Input placeholder="Mbps" /></Form.Item>
          </div>}
        </> : <>
           <OpsFormField name="target" fieldId="monitorProbe_target" label={t('monitor.target')}
             rules={[{ required: true }]} hint={t('monitor.targetHint')}>
             <AutoComplete options={targetOptions} placeholder="baidu.com / https://www.baidu.com" />
           </OpsFormField>
         </>}
         {!probe && <Form.Item className="es-form-toggle" name="enabled" label={t('monitor.enabled')} valuePropName="checked"><Switch /></Form.Item>}
         <details ref={advanced} className="ops-raw ops-advanced">
           <summary><span>{t('settingsDialog.advanced')}</span>
             {interval > 0 && <> · {t('aiOps.planView.frequency', { seconds: interval })}</>}
           </summary>
           <div className="monitor-form-grid">
             <Form.Item name="intervalSeconds" label={t('monitor.interval')} rules={[{ required: true, type: 'integer', min: 5, max: 86400 }]}>
               <InputNumber min={5} max={86400} suffix="s" style={{ width: '100%' }} />
             </Form.Item>
             <Form.Item name="timeoutSeconds" label={t('monitor.timeout')} rules={[{ required: true, type: 'integer', min: 1, max: 120 }]}>
               <InputNumber min={1} max={120} suffix="s" style={{ width: '100%' }} />
             </Form.Item>
           </div>
           {kind === 'PING' && <Form.Item name="count" label={t('monitor.pingCount')}><InputNumber min={1} max={20} /></Form.Item>}
          {kind === 'TCP' && <div className="monitor-form-grid">
            <Form.Item name="port" label={t('monitor.port')}><InputNumber min={1} max={65535} /></Form.Item>
            <Form.Item name="attempts" label={t('monitor.attempts')}><InputNumber min={1} max={10} /></Form.Item>
          </div>}
          {kind === 'HTTP' && <Form.Item name="expectedStatus" label={t('monitor.expectedStatus')}><InputNumber min={100} max={599} /></Form.Item>}
           {kind === 'BANDWIDTH' && <Form.Item name="maxBytesMb" label={t('monitor.maxBytes')}><InputNumber min={1} max={100} suffix="MB" /></Form.Item>}
           {(kind === 'HTTP' || kind === 'BANDWIDTH') && !probe?.managed && <Form.Item name="connectionMode" label={t('monitorRules.connection')}>
             <Select options={[
               { value: 'COLD', label: t('monitorRules.cold') }, { value: 'REUSE', label: t('monitorRules.reuse') },
             ]} />
           </Form.Item>}
           <Typography.Title level={5}>{t('aiOps.retention')}</Typography.Title>
           <RetentionFields />
         </details>
      </Form>}
  </FormModal>;
}

export default function MonitorProbeEditor(props: MonitorProbeEditorProps) {
  return <ProbeEditorForm key={`${props.probe?.id ?? 'new'}:${props.networkOnly === true}`} {...props} />;
}
