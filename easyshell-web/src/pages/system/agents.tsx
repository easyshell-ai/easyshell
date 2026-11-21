import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, Card, Drawer, Form, Input, Popconfirm, Select, Space, Spin, Tag, Typography, message, theme } from 'antd';
import { EditOutlined, RobotOutlined, SafetyOutlined, ToolOutlined } from '@ant-design/icons';
import HelpTip from '../../components/HelpTip';
import { useTranslation } from 'react-i18next';
import { getAgentDefaults, getAvailableProviders, resetAgentDefault, saveAgentDefault, selectDefaultAgent } from '../../api/agent';
import type { WorkspaceAgentEdit, WorkspaceAgentKey, WorkspaceAgentSettings, WorkspaceAgentSlot } from '../../api/agent';

const IDENTITIES = [
  { key: 'expert', icon: <RobotOutlined /> },
  { key: 'operations', icon: <ToolOutlined /> },
  { key: 'security', icon: <SafetyOutlined /> },
] as const;
const PROVIDERS = ['openai', 'anthropic', 'gemini', 'ollama', 'github-copilot'];
const PROVIDER_LABELS: Record<string, string> = { openai: 'OpenAI', anthropic: 'Anthropic', gemini: 'Gemini', ollama: 'Ollama', 'github-copilot': 'GitHub Copilot' };

const AgentConfig: React.FC = () => {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const text = useCallback((key: string) => t(`agent.workspace.${key}`), [t]);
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
      <Typography.Title level={4}>{text('title')}
        <HelpTip text={text('intro')} />
      </Typography.Title>
      {loadError ? <Alert type="error" showIcon title={text('loadError')} action={<Button onClick={() => { setLoading(true); setLoadError(false); void load(); }} disabled={loading}>{text('retry')}</Button>} /> : loading ? <Spin /> : settings && <>
        {!settings.legacyExecutionIntegrated && <Alert style={{ marginBottom: 20 }} type="info" showIcon title={text('pendingIntegration')} />}
        <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(min(100%, 260px), 1fr))', gap: 16 }}>
          {IDENTITIES.map(identity => {
            const slot = settings.slots.find(value => value.key === identity.key)!;
            const isDefault = settings.defaultAgentKey === slot.key;
            return <Card key={slot.key} title={<Space><span style={{ color: token.colorPrimary }}>{identity.icon}</span>{text(`identity.${slot.key}`)}</Space>} extra={isDefault && <Tag color="blue">{text('default')}</Tag>}>
              <Typography.Title level={5} style={{ marginTop: 0, overflowWrap: 'anywhere' }}>{slot.displayName}</Typography.Title>
              <Typography.Paragraph type="secondary" ellipsis={{ rows: 3 }} style={{ minHeight: 66, whiteSpace: 'pre-wrap' }}>{slot.systemPrompt}</Typography.Paragraph>
              <Typography.Paragraph style={{ overflowWrap: 'anywhere' }}>{slot.modelProvider && slot.modelName ? `${slot.modelProvider} / ${slot.modelName}` : text('inheritModel')}</Typography.Paragraph>
              <Space wrap>
                <Button aria-label={`${text('edit')} ${slot.displayName}`} icon={<EditOutlined />} disabled={busy} onClick={() => { form.resetFields(); form.setFieldsValue(slot); setEditing(slot); }}>{text('edit')} {slot.displayName}</Button>
                <Button disabled={busy || isDefault || !slot.canBePrimary} onClick={() => select(slot.key)}>{text('setDefault')}</Button>
              </Space>
            </Card>;
          })}
        </div>
      </>}
      <Drawer title={text('editTitle')} open={!!editing} size={560} styles={{ wrapper: { maxWidth: '100vw' } }} closable={!busy} maskClosable={!busy} keyboard={!busy} onClose={() => { if (!lock.current) setEditing(null); }}>
        <Form form={form} layout="vertical" onFinish={save} disabled={busy}>
          <Form.Item name="displayName" label={text('displayName')} rules={[{ required: true, whitespace: true, message: text('nameRequired') }, { max: 100 }]}><Input maxLength={100} /></Form.Item>
          <Form.Item name="systemPrompt" label={text('systemPrompt')} rules={[{ required: true, whitespace: true, message: text('promptRequired') }, { max: 100000 }]}><Input.TextArea rows={10} maxLength={100000} /></Form.Item>
          <Typography.Paragraph type="secondary">{text('modelHint')}</Typography.Paragraph>
          <Form.Item name="modelProvider" label={text('provider')} dependencies={['modelName']} rules={[pairRule]}><Select allowClear options={providerOptions} /></Form.Item>
          <Form.Item name="modelName" label={text('model')} dependencies={['modelProvider']} rules={[pairRule, { max: 256 }]}><Input maxLength={256} allowClear /></Form.Item>
          <Space wrap>
            <Button type="primary" htmlType="submit" loading={busy}>{text('save')}</Button>
            <Button onClick={() => setEditing(null)}>{text('cancel')}</Button>
            <Popconfirm title={text('resetConfirm')} onConfirm={reset} okText={text('reset')} cancelText={text('cancel')} disabled={busy}>
              <Button disabled={busy}>{text('reset')}</Button>
            </Popconfirm>
          </Space>
        </Form>
      </Drawer>
    </div>
  );
};

export default AgentConfig;
