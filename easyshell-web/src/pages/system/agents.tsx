import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Drawer, Form, Input, Popconfirm, Select, Space, Spin, Tag, Typography, message, theme } from 'antd';
import { EditOutlined, RobotOutlined, SafetyOutlined, ToolOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getAgentDefaults, getAvailableProviders, resetAgentDefault, saveAgentDefault, selectDefaultAgent } from '../../api/agent';
import type { WorkspaceAgentEdit, WorkspaceAgentKey, WorkspaceAgentSettings, WorkspaceAgentSlot } from '../../api/agent';

const IDENTITIES = [
  { key: 'expert', zh: '专家', en: 'Expert', icon: <RobotOutlined /> },
  { key: 'operations', zh: '资源管理员', en: 'Resource administrator', icon: <ToolOutlined /> },
  { key: 'security', zh: '安全员', en: 'Security officer', icon: <SafetyOutlined /> },
] as const;
const PROVIDERS = ['openai', 'anthropic', 'gemini', 'ollama', 'github-copilot'];
const PROVIDER_LABELS: Record<string, string> = { openai: 'OpenAI', anthropic: 'Anthropic', gemini: 'Gemini', ollama: 'Ollama', 'github-copilot': 'GitHub Copilot' };

const AgentConfig: React.FC = () => {
  const { t, i18n } = useTranslation();
  const { token } = theme.useToken();
  const text = useCallback((key: string, zh: string, en: string) =>
    t(`agent.workspace.${key}`, { defaultValue: (i18n.resolvedLanguage || i18n.language || 'zh').startsWith('zh') ? zh : en }), [t, i18n.resolvedLanguage, i18n.language]);
  const [settings, setSettings] = useState<WorkspaceAgentSettings | null>(null);
  const [providerOptions, setProviderOptions] = useState(PROVIDERS.map(value => ({ value, label: PROVIDER_LABELS[value] })));
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState(false);
  const [editing, setEditing] = useState<WorkspaceAgentSlot | null>(null);
  const [busy, setBusy] = useState(false);
  const lock = useRef(false);
  const [form] = Form.useForm<WorkspaceAgentEdit>();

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
    getAvailableProviders().then(response => {
      if (response.code !== 200 || !Array.isArray(response.data) || !response.data.length) return;
      setProviderOptions(response.data.map(item => ({ value: item.key, label: item.label || PROVIDER_LABELS[item.key] || item.key })));
    }).catch(() => {});
  }, []);

  const updateSlot = (slot: WorkspaceAgentSlot) => {
    setSettings(current => current && ({ ...current, slots: current.slots.map(value => value.key === slot.key ? slot : value) }));
  };

  const mutate = async (action: () => Promise<void>) => {
    if (lock.current) return;
    lock.current = true;
    setBusy(true);
    try {
      await action();
      message.success(text('saved', '配置已保存', 'Configuration saved'));
    } catch {
      message.error(text('saveError', '保存失败，草稿已保留，请重试', 'Save failed. Your draft is preserved; please retry.'));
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
    if (!!provider !== !!model) throw new Error(text('modelPairRequired', '供应商和模型需同时填写，或同时留空以继承默认模型', 'Provide both provider and model, or clear both to inherit the default model.'));
  } };

  return (
    <div>
      <Typography.Title level={4}>{text('title', 'Agent 设置', 'Agent settings')}</Typography.Title>
      <Typography.Paragraph type="secondary">
        {text('intro', '三个固定身份均可担任主 Agent 或子 Agent，按任务需要协作。', 'All three identities can act as a primary agent or subagent and collaborate as needed.')}
      </Typography.Paragraph>
      {loadError ? <Alert type="error" showIcon title={text('loadError', '无法加载 Agent 设置', 'Unable to load agent settings')} action={<Button onClick={() => { setLoading(true); setLoadError(false); void load(); }} disabled={loading}>{text('retry', '重试', 'Retry')}</Button>} /> : loading ? <Spin /> : settings && <>
        {!settings.legacyExecutionIntegrated && <Alert style={{ marginBottom: 20 }} type="info" showIcon title={text('pendingIntegration', '当前仅保存配置，执行链路尚未接入这些设置。', 'Configuration is saved only; execution does not yet use these settings.')} />}
        <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(min(100%, 260px), 1fr))', gap: 16 }}>
          {IDENTITIES.map(identity => {
            const slot = settings.slots.find(value => value.key === identity.key)!;
            const isDefault = settings.defaultAgentKey === slot.key;
            return <Card key={slot.key} title={<Space><span style={{ color: token.colorPrimary }}>{identity.icon}</span>{text(`identity.${slot.key}`, identity.zh, identity.en)}</Space>} extra={isDefault && <Tag color="blue">{text('default', '默认角色', 'Default role')}</Tag>}>
              <Typography.Title level={5} style={{ marginTop: 0, overflowWrap: 'anywhere' }}>{slot.displayName}</Typography.Title>
              <Typography.Paragraph type="secondary" ellipsis={{ rows: 3 }} style={{ minHeight: 66, whiteSpace: 'pre-wrap' }}>{slot.systemPrompt}</Typography.Paragraph>
              <Typography.Paragraph style={{ overflowWrap: 'anywhere' }}>{slot.modelProvider && slot.modelName ? `${slot.modelProvider} / ${slot.modelName}` : text('inheritModel', '继承默认模型', 'Inherit default model')}</Typography.Paragraph>
              <Space wrap>
                <Button aria-label={`${text('edit', '编辑', 'Edit')} ${slot.displayName}`} icon={<EditOutlined />} disabled={busy} onClick={() => { form.resetFields(); form.setFieldsValue(slot); setEditing(slot); }}>{text('edit', '编辑', 'Edit')} {slot.displayName}</Button>
                <Button disabled={busy || isDefault || !slot.canBePrimary} onClick={() => select(slot.key)}>{text('setDefault', '设为默认角色', 'Set as default role')}</Button>
              </Space>
            </Card>;
          })}
        </div>
      </>}
      <Drawer title={text('editTitle', '编辑 Agent', 'Edit agent')} open={!!editing} size={560} styles={{ wrapper: { maxWidth: '100vw' } }} closable={!busy} maskClosable={!busy} keyboard={!busy} onClose={() => { if (!lock.current) setEditing(null); }}>
        <Form form={form} layout="vertical" onFinish={save} disabled={busy}>
          <Form.Item name="displayName" label={text('displayName', '名称', 'Name')} rules={[{ required: true, whitespace: true, message: text('nameRequired', '请输入名称', 'Enter a name') }, { max: 100 }]}><Input maxLength={100} /></Form.Item>
          <Form.Item name="systemPrompt" label={text('systemPrompt', '职责提示词', 'Responsibility prompt')} rules={[{ required: true, whitespace: true, message: text('promptRequired', '请输入职责提示词', 'Enter a responsibility prompt') }, { max: 100000 }]}><Input.TextArea rows={10} maxLength={100000} /></Form.Item>
          <Typography.Paragraph type="secondary">{text('modelHint', '供应商和模型同时留空时，继承系统默认模型。', 'Leave both provider and model empty to inherit the system default model.')}</Typography.Paragraph>
          <Form.Item name="modelProvider" label={text('provider', '模型供应商', 'Model provider')} dependencies={['modelName']} rules={[pairRule]}><Select allowClear options={providerOptions} /></Form.Item>
          <Form.Item name="modelName" label={text('model', '模型', 'Model')} dependencies={['modelProvider']} rules={[pairRule, { max: 100 }]}><Input maxLength={100} allowClear /></Form.Item>
          <Space wrap>
            <Button type="primary" htmlType="submit" loading={busy}>{text('save', '保存', 'Save')}</Button>
            <Button onClick={() => setEditing(null)}>{text('cancel', '取消', 'Cancel')}</Button>
            <Popconfirm title={text('resetConfirm', '恢复该身份的默认名称、职责提示词和模型？当前草稿将被替换。', 'Restore this identity’s default name, prompt and model? This replaces the current draft.')} onConfirm={reset} okText={text('reset', '恢复默认', 'Restore defaults')} cancelText={text('cancel', '取消', 'Cancel')} disabled={busy}>
              <Button disabled={busy}>{text('reset', '恢复默认', 'Restore defaults')}</Button>
            </Popconfirm>
          </Space>
        </Form>
      </Drawer>
    </div>
  );
};

export default AgentConfig;
