import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Card, Form, Input, Modal, Popconfirm, Select, Space, Spin, Tag, Typography, message, theme } from 'antd';
import { EditOutlined, RobotOutlined, SafetyOutlined, ToolOutlined } from '@ant-design/icons';
import HelpTip from '../../components/HelpTip';
import { useTranslation } from 'react-i18next';
import { getAgentDefaults, resetAgentDefault, saveAgentDefault, selectDefaultAgent } from '../../api/agent';
import type { WorkspaceAgentEdit, WorkspaceAgentKey, WorkspaceAgentSettings, WorkspaceAgentSlot } from '../../api/agent';
import { getProviderCatalog } from '../../api/ai';
import type { AiProviderCatalog } from '../../api/ai';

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
  const [busy, setBusy] = useState(false);
  const lock = useRef(false);
  const [form] = Form.useForm<WorkspaceAgentEdit>();
  const editingProvider = Form.useWatch('modelProvider', form);
  const editingModel = Form.useWatch('modelName', form);

  const load = useCallback(async () => {
    try {
      const res = await getAgentDefaults();
      if (res.code !== 200 || !res.data || IDENTITIES.some(({ key }) => !res.data.slots.some(slot => slot.key === key))) throw new Error('Invalid agent settings');
      setSettings(res.data);
    } catch {
      setLoadError(true);
    } finally {
      setLoading(false);
    }
  }, []);

  // Loading only updates state after the settings request settles.
  // eslint-disable-next-line react-hooks/set-state-in-effect
  useEffect(() => { void load(); }, [load]);

  useEffect(() => {
    getProviderCatalog().then(response => {
      if (response.code === 200 && Array.isArray(response.data)) setCatalog(response.data);
    }).catch(() => {});
  }, []);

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
    if (lock.current) return;
    lock.current = true;
    setBusy(true);
    try {
      await action();
      message.success(text('saved'));
    } catch {
      message.error(text('saveError'));
    } finally {
      lock.current = false;
      setBusy(false);
    }
  };

  const save = (values: WorkspaceAgentEdit) => {
    if (!editing) return;
    void mutate(async () => {
      const res = await saveAgentDefault(editing.key, {
        displayName: values.displayName.trim(), systemPrompt: values.systemPrompt,
        modelProvider: values.modelProvider?.trim() || null, modelName: values.modelName?.trim() || null,
      });
      if (res.code !== 200 || !res.data) throw new Error('Save failed');
      updateSlot(res.data);
      setEditing(null);
    });
  };

  const reset = () => {
    if (!editing) return;
    void mutate(async () => {
      const res = await resetAgentDefault(editing.key);
      if (res.code !== 200 || !res.data) throw new Error('Reset failed');
      updateSlot(res.data);
      setEditing(res.data);
      form.setFieldsValue(res.data);
    });
  };

  const select = (key: WorkspaceAgentKey) => {
    void mutate(async () => {
      const res = await selectDefaultAgent(key);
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
        <HelpTip text={text('intro')} />
      </Typography.Title>
      {loadError ? <Alert type="error" showIcon title={text('loadError')} action={<Button onClick={() => { setLoading(true); setLoadError(false); void load(); }} disabled={loading}>{text('retry')}</Button>} /> : loading ? <Spin /> : settings && <>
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
                <Button aria-label={`${text('edit')} ${slot.displayName}`} icon={<EditOutlined />} disabled={busy} onClick={() => { form.resetFields(); form.setFieldsValue(slot); setEditing(slot); }}>{text('edit')}</Button>
                <Button disabled={busy || isDefault || !slot.canBePrimary} onClick={() => select(slot.key)}>{text('setDefault')}</Button>
              </Space>
            </Card>;
          })}
        </div>
      </>}
      <Modal title={text('editTitle')} open={!!editing} width="min(600px, calc(100vw - 24px))" centered destroyOnHidden
        closable={!busy} maskClosable={!busy} keyboard={!busy}
        onCancel={() => { if (!lock.current) setEditing(null); }} footer={null}>
        <Form form={form} layout="vertical" onFinish={save} disabled={busy}>
          <Form.Item name="displayName" label={text('displayName')} rules={[{ required: true, whitespace: true, message: text('nameRequired') }, { max: 100 }]}><Input maxLength={100} /></Form.Item>
          <Form.Item name="systemPrompt" label={text('systemPrompt')} rules={[{ required: true, whitespace: true, message: text('promptRequired') }, { max: 100000 }]}><Input.TextArea rows={8} maxLength={100000} /></Form.Item>
          <Typography.Paragraph type="secondary">{text('modelHint')}</Typography.Paragraph>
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
          <Space wrap>
            <Button type="primary" htmlType="submit" loading={busy}>{text('save')}</Button>
            <Button onClick={() => setEditing(null)}>{text('cancel')}</Button>
            <Popconfirm title={text('resetConfirm')} onConfirm={reset} okText={text('reset')} cancelText={text('cancel')} disabled={busy}>
              <Button disabled={busy}>{text('reset')}</Button>
            </Popconfirm>
          </Space>
        </Form>
      </Modal>
    </div>
  );
};

export default AgentConfig;
