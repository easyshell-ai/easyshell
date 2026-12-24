import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Card, Form, Input, Popconfirm, Select, Space, Spin, Tag, Typography, message, theme } from 'antd';
import { EditOutlined, RobotOutlined, SafetyOutlined, ToolOutlined } from '@ant-design/icons';
import HelpTip from '../../components/common/HelpTip';
import FormModal from '../../components/form/FormModal';
import { useTranslation } from 'react-i18next';
import { getAgentDefaults, resetAgentDefault, saveAgentDefault, selectDefaultAgent } from '../../api/agent';
import type { WorkspaceAgentEdit, WorkspaceAgentKey, WorkspaceAgentSettings, WorkspaceAgentSlot } from '../../api/agent';
import { getProviderCatalog } from '../../api/ai';
import type { AiProviderCatalog } from '../../api/ai';
import { useSessionEpoch, useSessionOwner } from '../../hooks/useSessionOwner';

const IDENTITIES = [
  { key: 'expert', icon: <RobotOutlined /> },
  { key: 'operations', icon: <ToolOutlined /> },
  { key: 'security', icon: <SafetyOutlined /> },
] as const;
const PROVIDER_LABELS: Record<string, string> = { openai: 'OpenAI', anthropic: 'Anthropic', gemini: 'Gemini', ollama: 'Ollama', 'github-copilot': 'GitHub Copilot' };

const AgentConfig: React.FC = () => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const text = useCallback((key: string, options?: Record<string, unknown>) => t(`agent.workspace.${key}`, options), [t]);
  const [settings, setSettings] = useState<WorkspaceAgentSettings | null>(null);
  const [catalog, setCatalog] = useState<AiProviderCatalog[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState(false);
  const [editing, setEditing] = useState<WorkspaceAgentSlot | null>(null);
  const [dirty, setDirty] = useState(false);
  const [busy, setBusy] = useState(false);
  const lock = useRef(false);
  const [form] = Form.useForm<WorkspaceAgentEdit>();
  const editingProvider = Form.useWatch('modelProvider', form);
  const editingModel = Form.useWatch('modelName', form);

  const current = useSessionOwner();
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    let active = true;
    getAgentDefaults().then(res => {
      if (!active || !current()) return;
      if (res.code !== 200 || !res.data || IDENTITIES.some(({ key }) => !res.data.slots.some(slot => slot.key === key))) {
        setLoadError(true);
      } else setSettings(res.data);
    }).catch(() => { if (active && current()) setLoadError(true); })
      .finally(() => { if (active && current()) setLoading(false); });
    return () => { active = false; };
  }, [attempt, current]);

  useEffect(() => {
    getProviderCatalog().then(response => {
      if (current() && response.code === 200 && Array.isArray(response.data)) setCatalog(response.data);
    }).catch(() => {});
  }, [current]);

  const providerLabel = useCallback((provider?: string | null) => {
    if (!provider) return '';
    const connection = catalog.find(entry => entry.connection.id === provider)?.connection;
    if (connection) return connection.displayName;
    if (PROVIDER_LABELS[provider]) return PROVIDER_LABELS[provider];
    return provider.startsWith('conn_') ? `${provider} (${text('unavailable')})` : provider;
  }, [catalog, text]);

  const providerOptions = useMemo(() => {
    const options = catalog
      .filter(entry => entry.connection.enabled && !entry.connection.archived)
      .map(entry => ({ value: entry.connection.id, label: entry.connection.displayName }));
    const includeCurrent = (provider?: string | null) => {
      if (!provider || options.some(option => option.value === provider)) return;
      const legacy = PROVIDER_LABELS[provider];
      const unavailable = provider.startsWith('conn_') ? `${provider} (${text('unavailable')})` : provider;
      options.push({ value: provider, label: legacy ? text('legacyProvider', { provider: legacy }) : unavailable });
    };
    settings?.slots.forEach(slot => includeCurrent(slot.modelProvider));
    includeCurrent(editing?.modelProvider);
    return options;
  }, [catalog, settings, editing, text]);

  const activeProvider = editingProvider ?? editing?.modelProvider;
  const activeModel = editingModel ?? editing?.modelName;
  const selectedCatalog = catalog.find(entry => entry.connection.id === activeProvider);
  const modelOptions = useMemo(() => {
    if (!selectedCatalog) return [];
    const options = selectedCatalog.models
      .filter(model => model.enabled && !model.missing)
      .map(model => ({ value: model.modelId, label: model.displayName || model.modelId }));
    if (activeModel && !options.some(option => option.value === activeModel)) {
      options.push({ value: activeModel, label: `${activeModel} (${text('unavailable')})` });
    }
    return options;
  }, [selectedCatalog, activeModel, text]);

  const updateSlot = (slot: WorkspaceAgentSlot) => {
    setSettings(current => current && ({ ...current, slots: current.slots.map(value => value.key === slot.key ? slot : value) }));
  };

  const mutate = async (action: () => Promise<void>) => {
    if (!current() || lock.current) return;
    lock.current = true;
    setBusy(true);
    try {
      await action();
      if (current()) message.success(text('saved'));
    } catch {
      if (current()) message.error(text('saveError'));
    } finally {
      lock.current = false;
      if (current()) setBusy(false);
    }
  };

  const save = (values: WorkspaceAgentEdit) => {
    if (!editing) return;
    void mutate(async () => {
      const res = await saveAgentDefault(editing.key, {
        displayName: values.displayName.trim(), systemPrompt: values.systemPrompt,
        modelProvider: values.modelProvider?.trim() || null, modelName: values.modelName?.trim() || null,
      });
      if (!current()) return;
      if (res.code !== 200 || res.data?.key !== editing.key) throw new Error('Save failed');
      updateSlot(res.data);
      setEditing(null);
    });
  };

  const reset = () => {
    if (!editing) return;
    void mutate(async () => {
      const res = await resetAgentDefault(editing.key);
      if (!current()) return;
      if (res.code !== 200 || res.data?.key !== editing.key) throw new Error('Reset failed');
      updateSlot(res.data);
      setEditing(res.data);
      setDirty(false);
      form.setFieldsValue(res.data);
    });
  };

  const select = (key: WorkspaceAgentKey) => {
    void mutate(async () => {
      const res = await selectDefaultAgent(key);
      if (!current()) return;
      if (res.code !== 200) throw new Error('Selection failed');
      setSettings(current => current && ({ ...current, defaultAgentKey: key }));
    });
  };

  const pairRule = { validator: async () => {
    const provider = form.getFieldValue('modelProvider')?.trim();
    const model = form.getFieldValue('modelName')?.trim();
    if (!!provider !== !!model) throw new Error(text('modelPairRequired'));
  } };

  return (
    <div>
      <Typography.Title level={4} className="settings-page-title">{text('title')}
        <HelpTip interactive title={text('intro')} />
      </Typography.Title>
      {loadError ? <Alert type="error" showIcon title={text('loadError')} action={<Button onClick={() => { setLoading(true); setLoadError(false); setAttempt(value => value + 1); }} disabled={loading}>{text('retry')}</Button>} /> : loading ? <Spin /> : settings && <>
        {!settings.legacyExecutionIntegrated && <Alert style={{ marginBottom: 20 }} type="info" showIcon title={text('pendingIntegration')} />}
        <div className="agent-identity-grid">
          {IDENTITIES.map(identity => {
            const slot = settings.slots.find(value => value.key === identity.key)!;
            const isDefault = settings.defaultAgentKey === slot.key;
            return <Card key={slot.key} title={<Space><span style={{ color: token.colorPrimary }}>{identity.icon}</span>{text(`identity.${slot.key}`)}</Space>} extra={isDefault && <Tag color="blue">{text('default')}</Tag>}>
              <Typography.Title level={5} style={{ marginTop: 0, overflowWrap: 'anywhere' }}>{slot.displayName}</Typography.Title>
              <div className="agent-prompt-preview">{slot.systemPrompt}</div>
              <Typography.Paragraph style={{ overflowWrap: 'anywhere', marginBottom: 12 }}>{slot.modelProvider && slot.modelName ? `${providerLabel(slot.modelProvider)} / ${slot.modelName}` : text('inheritModel')}</Typography.Paragraph>
              <Space wrap>
                <Button aria-label={`${text('edit')} ${slot.displayName}`} icon={<EditOutlined />} disabled={busy} onClick={() => { setDirty(false); setEditing(slot); }}>{text('edit')}</Button>
                <Button disabled={busy || isDefault || !slot.canBePrimary} onClick={() => select(slot.key)}>{text('setDefault')}</Button>
              </Space>
            </Card>;
          })}
        </div>
      </>}
      <FormModal title={text('editTitle')} open={!!editing} destroyOnHidden busy={busy} dirty={dirty}
        okText={text('save')} cancelText={text('cancel')} okButtonProps={{ htmlType: 'submit', form: 'workspace-agent-edit' }}
        onCancel={() => { if (!lock.current) setEditing(null); }}
        footer={actions => <>
          <Popconfirm title={text('resetConfirm')} onConfirm={reset} okText={text('reset')} cancelText={text('cancel')} disabled={busy}>
            <Button style={{ marginInlineEnd: 'auto' }} disabled={busy}>{text('reset')}</Button>
          </Popconfirm>
          {actions}
        </>}>
        <Form form={form} name="workspace-agent-edit" layout="vertical" onFinish={save} disabled={busy}
          initialValues={editing ?? undefined} clearOnDestroy scrollToFirstError={{ focus: true, block: 'center' }}
          onValuesChange={(_, values) => setDirty(values.displayName !== editing?.displayName
            || values.systemPrompt !== editing?.systemPrompt
            || (values.modelProvider || null) !== editing?.modelProvider
            || (values.modelName || null) !== editing?.modelName)}>
          <Form.Item name="displayName" label={text('displayName')} rules={[{ required: true, whitespace: true, message: text('nameRequired') }, { max: 100 }]}><Input maxLength={100} /></Form.Item>
          <Form.Item name="systemPrompt" label={text('systemPrompt')} rules={[{ required: true, whitespace: true, message: text('promptRequired') }, { max: 100000 }]}><Input.TextArea rows={8} maxLength={100000} /></Form.Item>
          <Typography.Paragraph type="secondary">{text('modelHint')}</Typography.Paragraph>
          <div className="es-form-grid">
            <Form.Item name="modelProvider" label={text('provider')} dependencies={['modelName']} rules={[pairRule]}>
              <Select allowClear options={providerOptions}
                placeholder={providerOptions.length ? undefined : t('aiConfig.connections.noConnections')}
                onChange={() => form.setFieldValue('modelName', undefined)} />
            </Form.Item>
            <Form.Item name="modelName" label={text('model')} dependencies={['modelProvider']} rules={[pairRule, { max: 256 }]}>
              {selectedCatalog
                ? <Select allowClear showSearch options={modelOptions}
                  placeholder={modelOptions.length ? undefined : t('aiConfig.connections.noModels')} />
                : <Input maxLength={256} allowClear />}
            </Form.Item>
          </div>
        </Form>
      </FormModal>
    </div>
  );
};

export default function AgentSettings() {
  return <AgentConfig key={useSessionEpoch()} />;
}
