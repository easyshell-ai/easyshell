import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useSessionEpoch, useSessionOwner } from '../../hooks/useSessionOwner';
import {
  Alert, Button, Empty, Form, Input, Popconfirm, Select, Space,
  Spin, Switch, Table, Tag, Typography, message,
} from 'antd';
import {
  ApiOutlined, DeleteOutlined, PlusOutlined, ReloadOutlined, SettingOutlined, StarOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import HelpTip from '../../components/common/HelpTip';
import FormModal from '../../components/form/FormModal';
import {
  archiveProviderConnection, createProviderConnection, deleteProviderModel, getConnectionModels,
  getModelDefaults, getProviderConnections, importLegacyConnections, patchProviderModel, saveModelDefaults,
  syncProviderModels, testProviderConnection, updateProviderConnection,
} from '../../api/ai';
import type {
  AiModelDefaults, AiProviderConnection, AiProviderDraft, AiProviderModel,
} from '../../api/ai';
import { notifyAiReadinessChanged } from '../../utils/settingsNavigation';

const PROTOCOLS = [
  { value: 'OPENAI_CHAT_COMPATIBLE', labelKey: 'aiConfig.protocol.openaiCompatible', auth: 'API_KEY', base: 'https://api.openai.com/v1' },
  { value: 'ANTHROPIC_MESSAGES', label: 'Anthropic Messages', auth: 'API_KEY', base: 'https://api.anthropic.com' },
  { value: 'GEMINI_COMPATIBLE', labelKey: 'aiConfig.protocol.geminiCompatible', auth: 'API_KEY', base: 'https://generativelanguage.googleapis.com/v1beta/openai' },
  { value: 'OLLAMA', label: 'Ollama', auth: 'NONE', base: 'http://localhost:11434' },
  { value: 'GITHUB_COPILOT', label: 'GitHub Copilot', auth: 'COPILOT_OAUTH', base: '' },
];

const protocolLabel = (value: string, t: (key: string) => string) => {
  const protocol = PROTOCOLS.find(item => item.value === value);
  if (!protocol) return value;
  return protocol.labelKey ? t(protocol.labelKey) : protocol.label;
};

export default function ProviderConnections(props: { highlightKey?: string } = {}) {
  return <ConnectionsPanel key={useSessionEpoch()} {...props} />;
}

function ConnectionsPanel({ highlightKey }: { highlightKey?: string }) {
  const { t } = useTranslation();
  const current = useSessionOwner();
  const latest = useRef<symbol | null>(null);
  const pendingDefaults = useRef<symbol | null>(null);
  const importing = useRef(false);
  const [importBusy, setImportBusy] = useState(false);
  const [editor, setEditor] = useState<{ connection?: AiProviderConnection } | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(false);
  const [connections, setConnections] = useState<AiProviderConnection[]>([]);
  const [defaults, setDefaults] = useState<AiModelDefaults>({ chat: '', embedding: '' });
  const [models, setModels] = useState<Record<string, AiProviderModel[]>>({});
  const [busy, setBusy] = useState<string | null>(null);

  const fetchConnections = useCallback(() => {
    const request = Symbol();
    latest.current = request;
    const valid = () => current() && latest.current === request;
    return Promise.all([getProviderConnections(true), getModelDefaults()]).then(async ([response, defaultResponse]) => {
      if (!valid()) return;
      if (response.code !== 200 || !Array.isArray(response.data) || defaultResponse.code !== 200 || !defaultResponse.data) {
        throw new Error('connections');
      }
      const active = response.data.filter(item => !item.archived);
      setEditor(previous => {
        const target = previous?.connection;
        return target && !active.some(item => item.id === target.id && item.revision === target.revision) ? null : previous;
      });
      const loaded: Record<string, AiProviderModel[]> = {};
      await Promise.all(active.map(async connection => {
        const result = await getConnectionModels(connection.id, true);
        if (result.code !== 200 || !Array.isArray(result.data)) throw new Error('models');
        loaded[connection.id] = result.data;
      }));
      if (!valid()) return;
      setConnections(response.data);
      setDefaults(defaultResponse.data);
      setModels(loaded);
    }).catch(() => { if (valid()) setError(true); }).finally(() => { if (valid()) setLoading(false); });
  }, [current]);

  useEffect(() => { void fetchConnections(); }, [fetchConnections]);

  const load = () => {
    setLoading(true);
    setError(false);
    return fetchConnections();
  };

  useEffect(() => {
    if (!highlightKey) return;
    const node = document.querySelector<HTMLElement>(`[data-connection-id="${highlightKey.replace(/["\\]/g, '')}"]`);
    if (!node) return;
    node.scrollIntoView?.({ block: 'center', behavior: 'smooth' });
    node.classList.add('settings-row-focus');
    const timer = window.setTimeout(() => node.classList.remove('settings-row-focus'), 2400);
    return () => { window.clearTimeout(timer); node.classList.remove('settings-row-focus'); };
  }, [highlightKey, connections]);

  const sync = async (connection: AiProviderConnection) => {
    setBusy(`sync-${connection.id}`);
    try {
      const response = await syncProviderModels(connection.id);
      if (!current()) return;
      if (response.code !== 200) message.error(response.message || t('aiConfig.connections.syncFailed'));
      else { message.success(t('aiConfig.connections.synced')); notifyAiReadinessChanged(); }
      await load();
    } catch {
      if (current()) message.error(t('aiConfig.connections.syncFailed'));
    } finally {
      if (current()) setBusy(null);
    }
  };

  const test = async (connection: AiProviderConnection) => {
    setBusy(`test-${connection.id}`);
    try {
      const response = await testProviderConnection(connection.id);
      if (!current()) return;
      if (response.data?.success) message.success(response.data.message || t('aiConfig.connections.testOk'));
      else message.error(response.data?.message || t('aiConfig.connections.testFailed'));
    } catch {
      if (current()) message.error(t('aiConfig.connections.testFailed'));
    } finally {
      if (current()) setBusy(null);
    }
  };

  const archive = async (connection: AiProviderConnection) => {
    const response = await archiveProviderConnection(connection.id, connection.revision);
    if (!current()) return;
    if (response.code !== 200) message.error(response.message || t('aiConfig.connections.archiveFailed'));
    else { message.success(t('aiConfig.connections.archived')); notifyAiReadinessChanged(); await load(); }
  };

  const setDefault = async (connection: AiProviderConnection, model: AiProviderModel, kind: 'chat' | 'embedding') => {
    const value = `${connection.id}|${model.modelId}`;
    const response = await saveModelDefaults(kind === 'chat' ? { chat: value } : { embedding: value });
    if (!current()) return;
    if (response.code !== 200) message.error(response.message || t('aiConfig.connections.defaultFailed'));
    else {
      pendingDefaults.current = null;
      setDefaults(response.data || defaults);
      message.success(t('aiConfig.connections.defaultSaved'));
      notifyAiReadinessChanged();
    }
  };

  const refreshModelDefaults = async () => {
    notifyAiReadinessChanged();
    const request = Symbol();
    pendingDefaults.current = request;
    const catalog = latest.current;
    const result = await getModelDefaults().catch(() => null);
    if (!current() || latest.current !== catalog || pendingDefaults.current !== request) return;
    if (result?.code === 200 && result.data) setDefaults(result.data);
    else setError(true);
  };

  const toggleModel = async (connection: AiProviderConnection, model: AiProviderModel, enabled: boolean) => {
    const response = await patchProviderModel(connection.id, model.id, { enabled });
    if (!current()) return;
    if (response.code !== 200) message.error(response.message || t('aiConfig.connections.modelUpdateFailed'));
    else { setModels(previous => ({ ...previous, [connection.id]: (previous[connection.id] || []).map(item => item.id === model.id ? response.data! : item) })); await refreshModelDefaults(); }
  };

  const toggleAllModels = async (connection: AiProviderConnection, enabled: boolean) => {
    const candidates = (models[connection.id] || []).filter(model => !model.missing && model.enabled !== enabled);
    if (!candidates.length) return;
    setBusy(`bulk-${connection.id}`);
    try {
      // A network/5xx failure for one model must not discard successful updates already
      // committed by the server. Apply every fulfilled 200 result, then report the rest.
      const results = await Promise.allSettled(candidates.map(model =>
        patchProviderModel(connection.id, model.id, { enabled })));
      if (!current()) return;
      const updated = new Map<number, AiProviderModel>();
      for (const result of results) {
        if (result.status === 'fulfilled' && result.value.code === 200 && result.value.data) {
          updated.set(result.value.data.id, result.value.data);
        }
      }
      if (updated.size) {
        setModels(previous => ({
          ...previous,
          [connection.id]: (previous[connection.id] || []).map(item => updated.get(item.id) ?? item),
        }));
        await refreshModelDefaults();
      }
      if (updated.size !== candidates.length) {
        message.error(t('aiConfig.connections.modelBulkFailed'));
      }
    } catch {
      if (current()) message.error(t('aiConfig.connections.modelBulkFailed'));
    } finally {
      if (current()) setBusy(null);
    }
  };

  const removeModel = async (connection: AiProviderConnection, model: AiProviderModel) => {
    const response = await deleteProviderModel(connection.id, model.id);
    if (!current()) return;
    if (response.code !== 200) message.error(response.message || t('aiConfig.connections.modelDeleteFailed'));
    else { setModels(previous => ({ ...previous, [connection.id]: (previous[connection.id] || []).filter(item => item.id !== model.id) })); await refreshModelDefaults(); }
  };

  const activeConnections = connections.filter(item => !item.archived);
  const archivedConnections = connections.filter(item => item.archived);
  const defaultChat = useMemo(() => parseRef(defaults.chat), [defaults.chat]);
  const defaultEmbedding = useMemo(() => parseRef(defaults.embedding), [defaults.embedding]);

  const [setDefaultBusy, setSetDefaultBusy] = useState(false);
  const modelOptions = useMemo(() => activeConnections.filter(connection => connection.enabled).flatMap(connection =>
    (models[connection.id] || []).filter(model => model.enabled && !model.missing).map(model => ({
      value: `${connection.id}|${model.modelId}`,
      label: `${model.modelId} · ${connection.displayName}`,
      chat: model.capabilities?.chat,
    }))), [activeConnections, models]);
  const chatOptions = useMemo(() => modelOptions.filter(option => option.chat !== false), [modelOptions]);
  const chatDefaultValue = chatOptions.some(option => option.value === defaults.chat) ? defaults.chat : undefined;
  const automaticChat = !defaults.chat && chatOptions.find(option => option.value === defaults.automaticChat);
  const embeddingDefaultValue = modelOptions.some(option => option.value === defaults.embedding) ? defaults.embedding : undefined;
  const invalidChatDefault = !!defaults.chat && !chatDefaultValue;
  const invalidEmbeddingDefault = !!defaults.embedding && !embeddingDefaultValue;
  const hasInvalidDefault = invalidChatDefault || invalidEmbeddingDefault;

  const clearInvalidDefaults = async () => {
    const patch: { chat?: string; embedding?: string } = {};
    if (invalidChatDefault) patch.chat = '';
    if (invalidEmbeddingDefault) patch.embedding = '';
    setSetDefaultBusy(true);
    try {
      const response = await saveModelDefaults(patch);
      if (!current()) return;
      if (response.code !== 200) message.error(response.message || t('aiConfig.connections.defaultFailed'));
      else {
        pendingDefaults.current = null;
        setDefaults(response.data || defaults);
        message.success(t('aiConfig.connections.invalidDefaultCleared'));
        notifyAiReadinessChanged();
      }
    } catch {
      if (current()) message.error(t('aiConfig.connections.defaultFailed'));
    } finally {
      if (current()) setSetDefaultBusy(false);
    }
  };

  const saveDefaultRef = async (value: string | undefined, kind: 'chat' | 'embedding') => {
    const ref = parseRef(value);
    const connection = ref && activeConnections.find(item => item.id === ref.connectionId);
    const model = ref && (models[ref.connectionId] || []).find(item => item.modelId === ref.modelId);
    if (!connection || !model) {
      const response = await saveModelDefaults(kind === 'chat' ? { chat: '' } : { embedding: '' });
      if (!current()) return;
      if (response.code === 200) {
        pendingDefaults.current = null;
        setDefaults(response.data || { ...defaults, [kind]: '' });
        notifyAiReadinessChanged();
      }
      return;
    }
    setSetDefaultBusy(true);
    try { await setDefault(connection, model, kind); } finally { if (current()) setSetDefaultBusy(false); }
  };

  return <section className="provider-connections" aria-label={t('aiConfig.connections.title')}>
    <header>
      <div className="provider-connections-head">
        <h3 className="settings-section-title"><ApiOutlined /> {t('aiConfig.connections.title')}<HelpTip interactive title={t('aiConfig.connections.hint')} /></h3>
        <Space wrap>
          <Button loading={importBusy} onClick={async () => {
            if (!current() || importing.current) return;
            importing.current = true;
            setImportBusy(true);
            try {
              const response = await importLegacyConnections();
              if (!current()) return;
              if (response.code !== 200) message.error(response.message || t('aiConfig.connections.importFailed'));
              else { message.success(t('aiConfig.connections.imported')); notifyAiReadinessChanged(); await load(); }
            } catch {
              if (current()) message.error(t('aiConfig.connections.importFailed'));
            } finally {
              importing.current = false;
              if (current()) setImportBusy(false);
            }
          }}>{t('aiConfig.connections.importLegacy')}</Button>
          <Button type="primary" icon={<PlusOutlined />} onClick={() => setEditor({})}>{t('aiConfig.connections.add')}</Button>
        </Space>
      </div>
      <div className="provider-defaults">
          <div>
            <label htmlFor="provider-chat-default">{t('aiConfig.connections.chatDefault')}</label>
            <Select
              id="provider-chat-default"
              size="small"
              allowClear
              loading={setDefaultBusy}
              value={chatDefaultValue}
              placeholder={automaticChat ? `${t('workspaceModels.automatic')} · ${automaticChat.label}`
                : chatOptions.length ? t('aiConfig.connections.chooseDefault') : !activeConnections.length ? t('aiConfig.connections.noConnections') : t('aiConfig.connections.noModels')}
              options={chatOptions}
              style={{ width: '100%' }}
              onChange={value => void saveDefaultRef(value, 'chat')}
            />
          </div>
          <div>
            <Space size={4}>
              <label htmlFor="provider-embedding-default">{t('aiConfig.connections.embeddingDefault')}</label>
              <HelpTip interactive title={t('aiConfig.connections.embeddingHint')} ariaLabel={`${t('aiConfig.connections.embeddingDefault')} · ${t('header.help')}`} />
            </Space>
            <Select
              id="provider-embedding-default"
              size="small"
              allowClear
              loading={setDefaultBusy}
              value={embeddingDefaultValue}
              placeholder={modelOptions.length ? t('aiConfig.connections.chooseDefault') : !activeConnections.length ? t('aiConfig.connections.noConnections') : t('aiConfig.connections.noModels')}
              options={modelOptions}
              style={{ width: '100%' }}
              onChange={value => void saveDefaultRef(value, 'embedding')}
            />
          </div>
      </div>
    </header>
    {loading ? <Spin /> : error ? <Alert type="error" showIcon
      title={t('aiConfig.connections.loadFailed')}
      action={<Button onClick={load}>{t('common.retry')}</Button>} /> : <>
      {hasInvalidDefault && <Alert
        type="warning"
        showIcon
        title={t('aiConfig.connections.invalidDefaultTitle')}
        description={t('aiConfig.connections.invalidDefaultDescription')}
        action={<Button size="small" loading={setDefaultBusy} onClick={() => void clearInvalidDefaults()}>
          {t('aiConfig.connections.clearInvalidDefault')}
        </Button>}
      />}
      {!activeConnections.length && <Empty description={t('aiConfig.connections.empty')} />}
      <div className="provider-connection-list">
        {activeConnections.map(connection => {
          const modelList = models[connection.id] || [];
          return <article key={connection.id} className="provider-connection-card" data-connection-id={connection.id} style={{ minWidth: 0 }}>
            <header className="provider-connection-head">
              <div className="provider-connection-identity">
                <Typography.Text strong style={{ overflowWrap: 'anywhere' }}>{connection.displayName}</Typography.Text>
                <Tag>{protocolLabel(connection.protocol, t)}</Tag>
                <Tag color={connection.enabled ? 'success' : 'default'}>
                  {connection.enabled ? t('aiConfig.connections.enabled') : t('aiConfig.connections.disabled')}
                </Tag>
                {connection.credentialPresent && <Tag color="blue">{t('aiConfig.connections.credential')}</Tag>}
                {connection.discoveryStatus === 'FAILED' && <Tag color="error">{t('aiConfig.connections.discoveryFailed')}</Tag>}
                {connection.baseUrl && <Typography.Text type="secondary" className="provider-base-url">{connection.baseUrl}</Typography.Text>}
              </div>
              <Space wrap size={4}>
                <Button size="small" type="text" icon={<SettingOutlined />} onClick={() => setEditor({ connection })}>{t('aiConfig.connections.manage')}</Button>
                <Button size="small" type="text" icon={<ReloadOutlined />} loading={busy === `sync-${connection.id}`} onClick={() => sync(connection)}>
                  {t('aiConfig.connections.sync')}
                </Button>
                <Button size="small" type="text" icon={<ApiOutlined />} loading={busy === `test-${connection.id}`} onClick={() => test(connection)}>
                  {t('aiConfig.connections.test')}
                </Button>
                <Popconfirm title={t('aiConfig.connections.archiveConfirm')}
                  onConfirm={() => archive(connection)} okText={t('common.confirm')}
                  cancelText={t('common.cancel')}>
                  <Button size="small" type="text" danger>{t('aiConfig.connections.archive')}</Button>
                </Popconfirm>
              </Space>
            </header>
            {connection.discoveryError && <Alert type="warning" showIcon title={connection.discoveryError} />}
            {modelList.length > 1 && <div className="provider-model-bulk">
              <Space size={4} wrap>
                <Button size="small" type="link" loading={busy === `bulk-${connection.id}`}
                  onClick={() => void toggleAllModels(connection, true)}>
                  {t('aiConfig.connections.enableAllModels')}
                </Button>
                <Button size="small" type="link" loading={busy === `bulk-${connection.id}`}
                  onClick={() => void toggleAllModels(connection, false)}>
                  {t('aiConfig.connections.disableAllModels')}
                </Button>
              </Space>
            </div>}
            <Table
              className="provider-models-table"
              scroll={{ x: 560 }}
              size="small" rowKey="id" pagination={false}
              dataSource={modelList}
              rowClassName="provider-model-row"
              locale={{ emptyText: t('aiConfig.connections.noModels') }}
              columns={[
                { title: t('aiConfig.connections.modelId'), dataIndex: 'modelId',
                  render: (value: string, row: AiProviderModel) => <Space>
                    <Typography.Text code>{value}</Typography.Text>
                    {row.missing && <Tag color="warning">{t('aiConfig.connections.missingModel')}</Tag>}
                    {row.source === 'MANUAL' && <Tag>manual</Tag>}
                  </Space> },
                { title: t('aiConfig.connections.enabledColumn'), width: 76,
                  render: (_: unknown, row: AiProviderModel) =>
                    <Switch size="small" aria-label={`${t('aiConfig.connections.enabledLabel')} · ${row.modelId}`}
                      checked={row.enabled} onChange={checked => toggleModel(connection, row, checked)} /> },
                { title: t('aiConfig.connections.defaults'), width: 220,
                  render: (_: unknown, row: AiProviderModel) => {
                    const isChat = defaultChat?.connectionId === connection.id && defaultChat.modelId === row.modelId;
                    const isEmbedding = defaultEmbedding?.connectionId === connection.id && defaultEmbedding.modelId === row.modelId;
                    return <div className="provider-model-defaults">
                      {isChat && <Tag color="processing"><StarOutlined /> {t('aiConfig.connections.chatDefault')}</Tag>}
                      {isEmbedding && <Tag color="processing"><StarOutlined /> {t('aiConfig.connections.embeddingDefault')}</Tag>}
                      <Space size={2} wrap className="provider-model-actions">
                        {!isChat && <Button size="small" type="text" disabled={!connection.enabled || row.missing || row.capabilities?.chat === false}
                          onClick={() => setDefault(connection, row, 'chat')}>{t('aiConfig.connections.chatDefault')}</Button>}
                        {!isEmbedding && <Button size="small" type="text" disabled={!connection.enabled || row.missing}
                          onClick={() => setDefault(connection, row, 'embedding')}>{t('aiConfig.connections.embeddingDefault')}</Button>}
                      </Space>
                    </div>;
                  } },
                { title: '', width: 42, render: (_: unknown, row: AiProviderModel) =>
                  <Popconfirm title={t('aiConfig.connections.modelDeleteConfirm')}
                    onConfirm={() => removeModel(connection, row)} okText={t('common.confirm')}
                    cancelText={t('common.cancel')}>
                    <Button size="small" type="text" danger icon={<DeleteOutlined />} aria-label={`${t('common.delete')} · ${row.modelId}`} />
                  </Popconfirm> },
              ]}
            />
          </article>;
        })}
      </div>
      {!!archivedConnections.length && <Typography.Paragraph type="secondary" style={{ marginTop: 12, marginBottom: 0 }}>
        {t('aiConfig.connections.archivedHint', { count: archivedConnections.length })}
      </Typography.Paragraph>}
    </>}

    {editor && <ConnectionEditor key={editor.connection?.id ?? 'create'} connection={editor.connection}
      onCancel={() => setEditor(null)} onSaved={() => {
        setEditor(null);
        notifyAiReadinessChanged();
        void load();
      }} />}
  </section>;
}

type ConnectionForm = AiProviderDraft & { clearCredential?: boolean };

function ConnectionEditor({ connection, onCancel, onSaved }: {
  connection?: AiProviderConnection;
  onCancel: () => void;
  onSaved: () => void;
}) {
  const { t } = useTranslation();
  const current = useSessionOwner();
  const [form] = Form.useForm<ConnectionForm>();
  const clearCredential = Form.useWatch('clearCredential', form);
  const [dirty, setDirty] = useState(false);
  const [saving, setSaving] = useState(false);
  const lock = useRef(false);
  const initialValues = connection ? {
    displayName: connection.displayName, baseUrl: connection.baseUrl ?? '', enabled: connection.enabled,
    apiKey: '', clearCredential: false,
  } : {
    protocol: PROTOCOLS[0].value, authType: PROTOCOLS[0].auth, baseUrl: PROTOCOLS[0].base, enabled: true,
  };

  const save = async (values: ConnectionForm) => {
    if (!current() || lock.current) return;
    lock.current = true;
    setSaving(true);
    const failure = t(connection ? 'aiConfig.connections.updateFailed' : 'aiConfig.connections.createFailed');
    try {
      const apiKey = !values.clearCredential && values.apiKey?.trim() ? values.apiKey : undefined;
      const response = connection ? await updateProviderConnection(connection.id, {
        displayName: values.displayName, baseUrl: values.baseUrl, enabled: values.enabled,
        revision: connection.revision, replaceApiKey: !!apiKey, apiKey,
        clearCredential: !!values.clearCredential,
      }) : await createProviderConnection(values);
      if (!current()) return;
      if (response.code !== 200) {
        message.error(response.message || failure);
        return;
      }
      message.success(t(connection ? 'aiConfig.connections.updated' : 'aiConfig.connections.created'));
      onSaved();
    } catch {
      if (current()) message.error(failure);
    } finally {
      lock.current = false;
      if (current()) setSaving(false);
    }
  };

  return <FormModal open title={connection?.displayName ?? t('aiConfig.connections.add')}
    busy={saving} dirty={dirty} onCancel={onCancel} onOk={() => form.submit()}>
    <Form form={form} layout="vertical" className="es-form-grid" disabled={saving}
      initialValues={initialValues} clearOnDestroy scrollToFirstError={{ focus: true, block: 'center' }}
      onFinish={save} onValuesChange={(_, values) => {
        // Allow immediate dismissal of credential-only edits.
        setDirty(!connection || values.displayName !== connection.displayName
          || values.baseUrl !== (connection.baseUrl ?? '') || values.enabled !== connection.enabled);
      }}>
      <Form.Item name="displayName" className={connection ? 'es-form-wide' : undefined}
        label={t('aiConfig.connections.name')} rules={[{ required: true, whitespace: true, message: t('aiConfig.providerLabelRequired') }]}>
        <Input maxLength={128} placeholder={t('aiConfig.connections.namePlaceholder')} />
      </Form.Item>
      {!connection && <>
        <Form.Item name="protocol" label={t('aiConfig.connections.protocol')} rules={[{ required: true }]}>
          <Select options={PROTOCOLS.map(item => ({ label: protocolLabel(item.value, t), value: item.value }))}
            onChange={value => {
              const protocol = PROTOCOLS.find(item => item.value === value);
              form.setFieldsValue({ authType: protocol?.auth, baseUrl: protocol?.base });
            }} />
        </Form.Item>
        <Form.Item name="authType" hidden><Input /></Form.Item>
      </>}
      <Form.Item name="baseUrl" className="es-form-wide" label={t('aiConfig.connections.baseUrl')}>
        <Input placeholder={t('aiConfig.provider.baseUrlPlaceholder')} spellCheck={false} autoCapitalize="none" />
      </Form.Item>
      <Form.Item name="apiKey" className="es-form-wide"
        label={t(connection ? 'aiConfig.connections.replaceKey' : 'aiConfig.connections.apiKey')}
        extra={connection ? undefined : t('aiConfig.connections.apiKeyPlaceholder')}>
        <Input.Password autoComplete="new-password" disabled={saving || !!clearCredential} />
      </Form.Item>
      {connection
        ? <Form.Item name="clearCredential" layout="horizontal" className="es-form-toggle es-form-wide"
          label={t('aiConfig.connections.clearKey')} valuePropName="checked">
          <Switch />
        </Form.Item>
        : <Form.Item name="modelId" className="es-form-wide" label={t('aiConfig.connections.manualModel')}
          extra={t('aiConfig.connections.manualModelPlaceholder')}>
          <Input maxLength={256} spellCheck={false} autoCapitalize="none" />
        </Form.Item>}
      <Form.Item name="enabled" layout="horizontal" className="es-form-toggle es-form-wide"
        label={t('aiConfig.connections.enabledLabel')} valuePropName="checked"
        extra={connection ? t('aiConfig.connections.requiredModelHint') : undefined}>
        <Switch />
      </Form.Item>
    </Form>
  </FormModal>;
}

function parseRef(value: string | undefined): { connectionId: string; modelId: string } | null {
  if (!value) return null;
  const index = value.indexOf('|');
  if (index <= 0) return null;
  return { connectionId: value.slice(0, index), modelId: value.slice(index + 1) };
}
