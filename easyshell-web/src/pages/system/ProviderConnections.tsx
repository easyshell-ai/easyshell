import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Alert, Button, Card, Empty, Form, Input, Modal, Popconfirm, Select, Space,
  Spin, Switch, Table, Tag, Typography, message,
} from 'antd';
import {
  ApiOutlined, DeleteOutlined, PlusOutlined, ReloadOutlined, SettingOutlined, StarOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import {
  archiveProviderConnection, createProviderConnection, deleteProviderModel, getConnectionModels,
  getModelDefaults, getProviderConnections, importLegacyConnections, patchProviderModel, saveModelDefaults,
  syncProviderModels, testProviderConnection, updateProviderConnection,
} from '../../api/ai';
import type {
  AiModelDefaults, AiProviderConnection, AiProviderDraft, AiProviderModel,
} from '../../api/ai';

const PROTOCOLS = [
  { value: 'OPENAI_CHAT_COMPATIBLE', label: 'OpenAI 兼容', auth: 'API_KEY', base: 'https://api.openai.com/v1' },
  { value: 'ANTHROPIC_MESSAGES', label: 'Anthropic Messages', auth: 'API_KEY', base: 'https://api.anthropic.com' },
  { value: 'GEMINI_COMPATIBLE', label: 'Gemini 兼容', auth: 'API_KEY', base: 'https://generativelanguage.googleapis.com/v1beta/openai' },
  { value: 'OLLAMA', label: 'Ollama', auth: 'NONE', base: 'http://localhost:11434' },
  { value: 'GITHUB_COPILOT', label: 'GitHub Copilot', auth: 'COPILOT_OAUTH', base: '' },
];

const protocolLabel = (value: string) => PROTOCOLS.find(item => item.value === value)?.label || value;

export default function ProviderConnections({ highlightKey }: { highlightKey?: string } = {}) {
  const { t } = useTranslation();
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(false);
  const [connections, setConnections] = useState<AiProviderConnection[]>([]);
  const [defaults, setDefaults] = useState<AiModelDefaults>({ chat: '', embedding: '' });
  const [addOpen, setAddOpen] = useState(false);
  const [editing, setEditing] = useState<AiProviderConnection | null>(null);
  const [models, setModels] = useState<Record<string, AiProviderModel[]>>({});
  const [busy, setBusy] = useState<string | null>(null);
  const [addForm] = Form.useForm<AiProviderDraft>();
  const [editForm] = Form.useForm();

  const load = useCallback(async () => {
    setLoading(true);
    setError(false);
    try {
      const [connectionResponse, defaultResponse] = await Promise.all([
        getProviderConnections(true), getModelDefaults(),
      ]);
      if (connectionResponse.code !== 200 || !Array.isArray(connectionResponse.data)) throw new Error('connections');
      setConnections(connectionResponse.data || []);
      if (defaultResponse.code === 200 && defaultResponse.data) setDefaults(defaultResponse.data);
      const loaded: Record<string, AiProviderModel[]> = {};
      await Promise.all((connectionResponse.data || []).filter(item => !item.archived).map(async connection => {
        const response = await getConnectionModels(connection.id, true).catch(() => null);
        if (response?.code === 200 && Array.isArray(response.data)) loaded[connection.id] = response.data;
      }));
      setModels(loaded);
    } catch {
      setError(true);
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => { void load(); }, [load]);

  useEffect(() => {
    if (!highlightKey) return;
    const node = document.querySelector<HTMLElement>(`[data-connection-id="${highlightKey.replace(/["\\]/g, '')}"]`);
    if (!node) return;
    node.scrollIntoView({ block: 'center', behavior: 'smooth' });
    node.classList.add('settings-row-focus');
    const timer = window.setTimeout(() => node.classList.remove('settings-row-focus'), 2400);
    return () => { window.clearTimeout(timer); node.classList.remove('settings-row-focus'); };
  }, [highlightKey]);

  const openAdd = () => {
    addForm.resetFields();
    addForm.setFieldsValue({
      protocol: 'OPENAI_CHAT_COMPATIBLE', authType: 'API_KEY',
      baseUrl: PROTOCOLS[0].base, enabled: true,
    });
    setAddOpen(true);
  };

  const submitAdd = async () => {
    const values = await addForm.validateFields();
    setBusy('create');
    try {
      const response = await createProviderConnection(values);
      if (response.code !== 200) {
        message.error(response.message || t('aiConfig.connections.createFailed', { defaultValue: '添加连接失败' }));
        return;
      }
      message.success(t('aiConfig.connections.created', { defaultValue: '连接已添加，正在同步模型' }));
      setAddOpen(false);
      await load();
    } catch {
      message.error(t('aiConfig.connections.createFailed', { defaultValue: '添加连接失败' }));
    } finally {
      setBusy(null);
    }
  };

  const submitEdit = async () => {
    if (!editing) return;
    const values = await editForm.validateFields();
    setBusy('edit');
    try {
      const response = await updateProviderConnection(editing.id, {
        displayName: values.displayName,
        baseUrl: values.baseUrl,
        enabled: values.enabled,
        revision: editing.revision,
        replaceApiKey: Boolean(values.apiKey),
        apiKey: values.apiKey || undefined,
        clearCredential: Boolean(values.clearCredential),
      });
      if (response.code !== 200) {
        message.error(response.message || t('aiConfig.connections.updateFailed', { defaultValue: '更新连接失败' }));
        return;
      }
      message.success(t('aiConfig.connections.updated', { defaultValue: '连接已更新' }));
      setEditing(null);
      await load();
    } catch {
      message.error(t('aiConfig.connections.updateFailed', { defaultValue: '更新连接失败' }));
    } finally {
      setBusy(null);
    }
  };

  const sync = async (connection: AiProviderConnection) => {
    setBusy(`sync-${connection.id}`);
    try {
      const response = await syncProviderModels(connection.id);
      if (response.code !== 200) message.error(response.message || t('aiConfig.connections.syncFailed', { defaultValue: '同步模型失败' }));
      else message.success(t('aiConfig.connections.synced', { defaultValue: '模型列表已同步' }));
      await load();
    } catch {
      message.error(t('aiConfig.connections.syncFailed', { defaultValue: '同步模型失败' }));
    } finally {
      setBusy(null);
    }
  };

  const test = async (connection: AiProviderConnection) => {
    setBusy(`test-${connection.id}`);
    try {
      const response = await testProviderConnection(connection.id);
      if (response.data?.success) message.success(response.data.message || t('aiConfig.connections.testOk', { defaultValue: '连接成功' }));
      else message.error(response.data?.message || t('aiConfig.connections.testFailed', { defaultValue: '连接失败' }));
    } catch {
      message.error(t('aiConfig.connections.testFailed', { defaultValue: '连接失败' }));
    } finally {
      setBusy(null);
    }
  };

  const archive = async (connection: AiProviderConnection) => {
    const response = await archiveProviderConnection(connection.id, connection.revision);
    if (response.code !== 200) message.error(response.message || t('aiConfig.connections.archiveFailed', { defaultValue: '归档失败' }));
    else { message.success(t('aiConfig.connections.archived', { defaultValue: '连接已归档' })); await load(); }
  };

  const setDefault = async (connection: AiProviderConnection, model: AiProviderModel, kind: 'chat' | 'embedding') => {
    const value = `${connection.id}|${model.modelId}`;
    const response = await saveModelDefaults(kind === 'chat' ? { chat: value } : { embedding: value });
    if (response.code !== 200) message.error(response.message || t('aiConfig.connections.defaultFailed', { defaultValue: '保存默认模型失败' }));
    else { setDefaults(response.data || defaults); message.success(t('aiConfig.connections.defaultSaved', { defaultValue: '默认模型已保存' })); }
  };

  const toggleModel = async (connection: AiProviderConnection, model: AiProviderModel, enabled: boolean) => {
    const response = await patchProviderModel(connection.id, model.id, { enabled });
    if (response.code !== 200) message.error(response.message || t('aiConfig.connections.modelUpdateFailed', { defaultValue: '更新模型失败' }));
    else setModels(previous => ({ ...previous, [connection.id]: (previous[connection.id] || []).map(item => item.id === model.id ? response.data! : item) }));
  };

  const removeModel = async (connection: AiProviderConnection, model: AiProviderModel) => {
    const response = await deleteProviderModel(connection.id, model.id);
    if (response.code !== 200) message.error(response.message || t('aiConfig.connections.modelDeleteFailed', { defaultValue: '删除模型失败' }));
    else setModels(previous => ({ ...previous, [connection.id]: (previous[connection.id] || []).filter(item => item.id !== model.id) }));
  };

  const activeConnections = connections.filter(item => !item.archived);
  const archivedConnections = connections.filter(item => item.archived);
  const defaultChat = useMemo(() => parseRef(defaults.chat), [defaults.chat]);
  const defaultEmbedding = useMemo(() => parseRef(defaults.embedding), [defaults.embedding]);

  return <Card
    style={{ borderRadius: 8, marginBottom: 16 }}
    title={<Space><ApiOutlined />{t('aiConfig.connections.title', { defaultValue: '额外模型连接' })}</Space>}
    extra={<Space>
      <Typography.Text type="secondary">{t('aiConfig.connections.hint', { defaultValue: '同一协议可添加多个地址与凭据；旧版五个供应商仍保留。' })}</Typography.Text>
      <Button onClick={async () => {
        try {
          const response = await importLegacyConnections();
          if (response.code !== 200) message.error(response.message || t('aiConfig.connections.importFailed', { defaultValue: '导入旧配置失败' }));
          else { message.success(t('aiConfig.connections.imported', { defaultValue: '旧版供应商已导入为连接' })); await load(); }
        } catch {
          message.error(t('aiConfig.connections.importFailed', { defaultValue: '导入旧配置失败' }));
        }
      }}>{t('aiConfig.connections.importLegacy', { defaultValue: '导入旧版供应商' })}</Button>
      <Button icon={<PlusOutlined />} onClick={openAdd}>{t('aiConfig.connections.add', { defaultValue: '添加连接' })}</Button>
    </Space>}
  >
    {loading ? <Spin /> : error ? <Alert type="error" showIcon
      title={t('aiConfig.connections.loadFailed', { defaultValue: '连接列表加载失败' })}
      action={<Button onClick={load}>{t('common.retry', { defaultValue: '重试' })}</Button>} /> : <>
      {!activeConnections.length && <Empty description={t('aiConfig.connections.empty', { defaultValue: '还没有额外连接' })} />}
      <div style={{ display: 'grid', gap: 12 }}>
        {activeConnections.map(connection => {
          const modelList = models[connection.id] || [];
          return <Card key={connection.id} size="small" data-connection-id={connection.id}>
            <Space direction="vertical" size={10} style={{ width: '100%' }}>
              <Space wrap>
                <Typography.Text strong>{connection.displayName}</Typography.Text>
                <Tag>{protocolLabel(connection.protocol)}</Tag>
                <Tag color={connection.enabled ? 'success' : 'default'}>
                  {connection.enabled ? t('aiConfig.connections.enabled', { defaultValue: '启用' }) : t('aiConfig.connections.disabled', { defaultValue: '禁用' })}
                </Tag>
                {connection.credentialPresent && <Tag color="blue">{t('aiConfig.connections.credential', { defaultValue: '已存凭据' })}</Tag>}
                {connection.discoveryStatus === 'FAILED' && <Tag color="error">{t('aiConfig.connections.discoveryFailed', { defaultValue: '同步失败' })}</Tag>}
                <Typography.Text type="secondary">{connection.baseUrl || ''}</Typography.Text>
              </Space>
              {connection.discoveryError && <Alert type="warning" showIcon title={connection.discoveryError} />}
              <Space wrap>
                <Button size="small" icon={<SettingOutlined />} onClick={() => {
                  setEditing(connection);
                  editForm.setFieldsValue({ displayName: connection.displayName, baseUrl: connection.baseUrl, enabled: connection.enabled, apiKey: '' });
                }}>{t('aiConfig.connections.manage', { defaultValue: '管理' })}</Button>
                <Button size="small" icon={<ReloadOutlined />} loading={busy === `sync-${connection.id}`} onClick={() => sync(connection)}>
                  {t('aiConfig.connections.sync', { defaultValue: '同步模型' })}
                </Button>
                <Button size="small" icon={<ApiOutlined />} loading={busy === `test-${connection.id}`} onClick={() => test(connection)}>
                  {t('aiConfig.connections.test', { defaultValue: '测试连接' })}
                </Button>
                <Popconfirm title={t('aiConfig.connections.archiveConfirm', { defaultValue: '归档该连接？默认模型需先切换。' })}
                  onConfirm={() => archive(connection)} okText={t('common.confirm', { defaultValue: '确认' })}
                  cancelText={t('common.cancel', { defaultValue: '取消' })}>
                  <Button size="small" danger>{t('aiConfig.connections.archive', { defaultValue: '归档' })}</Button>
                </Popconfirm>
              </Space>
              <Table
                size="small" rowKey="id" pagination={false}
                dataSource={modelList}
                locale={{ emptyText: t('aiConfig.connections.noModels', { defaultValue: '尚无模型，请先同步' }) }}
                columns={[
                  { title: t('aiConfig.connections.modelId', { defaultValue: '模型 ID' }), dataIndex: 'modelId',
                    render: (value: string, row: AiProviderModel) => <Space>
                      <Typography.Text code>{value}</Typography.Text>
                      {row.missing && <Tag color="warning">missing</Tag>}
                      {row.source === 'MANUAL' && <Tag>manual</Tag>}
                    </Space> },
                  { title: t('aiConfig.connections.enabledColumn', { defaultValue: '选择器' }), width: 90,
                    render: (_: unknown, row: AiProviderModel) =>
                      <Switch size="small" checked={row.enabled} onChange={checked => toggleModel(connection, row, checked)} /> },
                  { title: t('aiConfig.connections.defaults', { defaultValue: '默认' }), width: 260,
                    render: (_: unknown, row: AiProviderModel) => <Space wrap>
                      <Button size="small" type={defaultChat?.connectionId === connection.id && defaultChat.modelId === row.modelId ? 'primary' : 'default'}
                        icon={<StarOutlined />} onClick={() => setDefault(connection, row, 'chat')}>
                        {t('aiConfig.connections.chatDefault', { defaultValue: '聊天' })}
                      </Button>
                      <Button size="small" type={defaultEmbedding?.connectionId === connection.id && defaultEmbedding.modelId === row.modelId ? 'primary' : 'default'}
                        onClick={() => setDefault(connection, row, 'embedding')}>
                        {t('aiConfig.connections.embeddingDefault', { defaultValue: 'Embedding' })}
                      </Button>
                    </Space> },
                  { title: '', width: 50, render: (_: unknown, row: AiProviderModel) =>
                    <Popconfirm title={t('aiConfig.connections.modelDeleteConfirm', { defaultValue: '从目录删除该模型？' })}
                      onConfirm={() => removeModel(connection, row)} okText={t('common.confirm', { defaultValue: '确认' })}
                      cancelText={t('common.cancel', { defaultValue: '取消' })}>
                      <Button size="small" type="text" danger icon={<DeleteOutlined />} />
                    </Popconfirm> },
                ]}
                scroll={{ x: 720 }}
              />
            </Space>
          </Card>;
        })}
      </div>
      {!!archivedConnections.length && <Typography.Paragraph type="secondary" style={{ marginTop: 12, marginBottom: 0 }}>
        {t('aiConfig.connections.archivedHint', { defaultValue: '已归档连接：{{count}} 个（历史引用保留，不再参与调用）。', count: archivedConnections.length })}
      </Typography.Paragraph>}
      <Typography.Paragraph type="secondary" style={{ marginTop: 12, marginBottom: 0 }}>
        {t('aiConfig.connections.defaultsHint', { defaultValue: '默认聊天：{{chat}}；默认 Embedding：{{embedding}}。留空时继续使用旧版 ai.default.provider / embedding 配置。',
          chat: defaults.chat || '-', embedding: defaults.embedding || '-' })}
      </Typography.Paragraph>
    </>}

    <Modal open={addOpen} title={t('aiConfig.connections.add', { defaultValue: '添加连接' })}
      onCancel={() => setAddOpen(false)} onOk={submitAdd} confirmLoading={busy === 'create'} destroyOnHidden>
      <Form form={addForm} layout="vertical">
        <Form.Item name="displayName" label={t('aiConfig.connections.name', { defaultValue: '连接名称' })} rules={[{ required: true, whitespace: true }]}>
          <Input maxLength={128} placeholder={t('aiConfig.connections.namePlaceholder', { defaultValue: '例如：公司 OpenAI 网关' })} />
        </Form.Item>
        <Form.Item name="protocol" label={t('aiConfig.connections.protocol', { defaultValue: '协议' })} rules={[{ required: true }]}>
          <Select options={PROTOCOLS.map(item => ({ label: item.label, value: item.value }))}
            onChange={value => {
              const protocol = PROTOCOLS.find(item => item.value === value);
              addForm.setFieldsValue({ authType: protocol?.auth, baseUrl: protocol?.base });
            }} />
        </Form.Item>
        <Form.Item name="authType" hidden><Input /></Form.Item>
        <Form.Item name="baseUrl" label={t('aiConfig.connections.baseUrl', { defaultValue: 'Base URL' })}>
          <Input placeholder="https://..." />
        </Form.Item>
        <Form.Item name="apiKey" label={t('aiConfig.connections.apiKey', { defaultValue: 'API Key' })}>
          <Input.Password placeholder={t('aiConfig.connections.apiKeyPlaceholder', { defaultValue: '仅保存在服务端加密存储' })} />
        </Form.Item>
        <Form.Item name="modelId" label={t('aiConfig.connections.manualModel', { defaultValue: '手动模型 ID（可选）' })}>
          <Input placeholder={t('aiConfig.connections.manualModelPlaceholder', { defaultValue: '保存后仍可同步模型目录' })} />
        </Form.Item>
        <Form.Item name="enabled" label={t('aiConfig.connections.enabledLabel', { defaultValue: '启用' })} valuePropName="checked">
          <Switch />
        </Form.Item>
      </Form>
    </Modal>

    <Modal open={!!editing} title={editing?.displayName} onCancel={() => setEditing(null)}
      onOk={submitEdit} confirmLoading={busy === 'edit'} destroyOnHidden>
      <Form form={editForm} layout="vertical">
        <Form.Item name="displayName" label={t('aiConfig.connections.name', { defaultValue: '连接名称' })} rules={[{ required: true, whitespace: true }]}>
          <Input maxLength={128} />
        </Form.Item>
        <Form.Item name="baseUrl" label={t('aiConfig.connections.baseUrl', { defaultValue: 'Base URL' })}><Input /></Form.Item>
        <Form.Item name="apiKey" label={t('aiConfig.connections.replaceKey', { defaultValue: '替换 API Key（留空保留）' })}>
          <Input.Password autoComplete="new-password" />
        </Form.Item>
        <Form.Item name="clearCredential" label={t('aiConfig.connections.clearKey', { defaultValue: '清除已存凭据' })} valuePropName="checked">
          <Switch />
        </Form.Item>
        <Form.Item name="enabled" label={t('aiConfig.connections.enabledLabel', { defaultValue: '启用' })} valuePropName="checked">
          <Switch />
        </Form.Item>
        <Typography.Text type="secondary">
          {t('aiConfig.connections.requiredModelHint', { defaultValue: '需要至少一个启用模型才能作为默认模型；同步失败不会删除旧目录。' })}
        </Typography.Text>
      </Form>
    </Modal>
  </Card>;
}

function parseRef(value: string | undefined): { connectionId: string; modelId: string } | null {
  if (!value) return null;
  const index = value.indexOf('|');
  if (index <= 0) return null;
  return { connectionId: value.slice(0, index), modelId: value.slice(index + 1) };
}
