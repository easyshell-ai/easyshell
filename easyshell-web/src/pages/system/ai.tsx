import { useState, useEffect, useCallback, useRef } from 'react';
import {
  Card,
  Button,
  Space,
  Switch,
  Select,
  Input,
  InputNumber,
  Tabs,
  Form,
  message,
  Typography,
  Tag,
  Spin,
  theme,
  Row,
  Col,
  Divider,
  Modal,
  AutoComplete,
  Popconfirm,
  Slider,
  Collapse,
  Alert,
} from 'antd';
import {
  SaveOutlined,
  ApiOutlined,
  CheckCircleOutlined,
  CloseCircleOutlined,
  LoadingOutlined,
  PlusOutlined,
  DeleteOutlined,
  SettingOutlined,
  DatabaseOutlined,
  RobotOutlined,
  GithubOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router-dom';
import { useResponsive } from '../../hooks/useResponsive';
import { getAiConfig, saveAiConfig, testAiConnection, copilotRequestDeviceCode, copilotPollToken, copilotGetStatus, copilotLogout, getCopilotModels, getProviderModels } from '../../api/ai';
import { getSettingCatalog } from '../../api/system';
import type { SettingDefinitionVO } from '../../types';
import type { AiTestResult, AiConfigVO } from '../../types';
import { replacementSecret, settingEditable } from './settingMetadata';

const { Title, Text } = Typography;

const BUILTIN_PROVIDERS: Record<string, { label: string; hasApiKey: boolean; hasBaseUrl: boolean; models: string[] }> = {
  openai: {
    label: 'OpenAI',
    hasApiKey: true,
    hasBaseUrl: true,
    models: ['gpt-4o', 'gpt-4o-mini', 'gpt-4-turbo', 'gpt-3.5-turbo', 'o1', 'o1-mini', 'o3-mini'],
  },
  anthropic: {
    label: 'Claude',
    hasApiKey: true,
    hasBaseUrl: false,
    models: ['claude-sonnet-4-20250514', 'claude-opus-4-20250514', 'claude-3-5-haiku-20241022'],
  },
  gemini: {
    label: 'Gemini',
    hasApiKey: true,
    hasBaseUrl: true,
    models: ['gemini-2.0-flash', 'gemini-2.0-flash-lite', 'gemini-1.5-pro'],
  },
  ollama: {
    label: 'Ollama',
    hasApiKey: false,
    hasBaseUrl: true,
    models: [],
  },
  'github-copilot': {
    label: 'GitHub Copilot',
    hasApiKey: false,
    hasBaseUrl: true,
    models: ['gpt-4o', 'gpt-4o-mini', 'claude-sonnet-4-20250514', 'o3-mini'],
  },
};

const EMBEDDING_PROVIDERS: Record<string, { label: string; models: string[] }> = {
  openai: {
    label: 'OpenAI',
    models: ['text-embedding-3-small', 'text-embedding-3-large', 'text-embedding-ada-002'],
  },
  dashscope: {
    label: 'DashScope (阿里云)',
    models: ['text-embedding-v3', 'text-embedding-v2', 'text-embedding-v1'],
  },
  ollama: {
    label: 'Ollama',
    models: ['nomic-embed-text', 'mxbai-embed-large', 'all-minilm'],
  },
  gemini: {
    label: 'Gemini',
    models: ['text-embedding-004'],
  },
};


interface TestState {
  loading: boolean;
  result: AiTestResult | null;
}

interface ProviderForm {
  apiKey: string;
  baseUrl: string;
  model: string;
  temperature?: number;
  topP?: number;
  maxTokens?: number;
}

interface EmbeddingForm {
  provider: string;
  model: string;
  apiKey: string;
  baseUrl: string;
}

interface OrchestratorForm {
  maxIterations: number;
  maxToolCalls: number;
  maxConsecutiveErrors: number;
  sopEnabled: boolean;
  memoryEnabled: boolean;
  systemPromptOverride: string;
}

const AiConfig: React.FC = () => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const navigate = useNavigate();
  const { isMobile } = useResponsive();
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const savePending = useRef(false);
  const [catalog, setCatalog] = useState<SettingDefinitionVO[]>([]);
  const [catalogError, setCatalogError] = useState(false);
  const [catalogLoading, setCatalogLoading] = useState(true);
  const [catalogAttempt, setCatalogAttempt] = useState(0);
  const [fetchError, setFetchError] = useState(false);
  const [configReady, setConfigReady] = useState(false);
  const fetchGeneration = useRef(0);
  const dirty = useRef(false);
  const originalConfig = useRef<AiConfigVO | null>(null);
  useEffect(() => { let active = true; setCatalog([]); setCatalogLoading(true); setCatalogError(false); getSettingCatalog().then(response => {
    if (!active) return;
    if (response.code !== 200 || !Array.isArray(response.data)) throw new Error('catalog');
    setCatalog(response.data);
  }).catch(() => { if (active) { setCatalog([]); setCatalogError(true); } }).finally(() => { if (active) setCatalogLoading(false); }); return () => { active = false; }; }, [catalogAttempt]);
  const editable = (key: string, model?: string) => {
    return !catalogLoading && !catalogError && settingEditable(catalog, key, 'AI_CONFIG', model);
  };
  const [enabled, setEnabled] = useState(false);
  const [defaultProvider, setDefaultProvider] = useState('openai');
  const [providerForms, setProviderForms] = useState<Record<string, ProviderForm>>({});
  const [dailyLimit, setDailyLimit] = useState(100);
  const [maxTokens, setMaxTokens] = useState(4096);
  const [chatTimeout, setChatTimeout] = useState(120);
  const [testStates, setTestStates] = useState<Record<string, TestState>>({});
  const [customProviders, setCustomProviders] = useState<Record<string, string>>({});
  const [addProviderModalVisible, setAddProviderModalVisible] = useState(false);
  const [newProviderKey, setNewProviderKey] = useState('');
  const [newProviderLabel, setNewProviderLabel] = useState('');

  // GitHub Copilot OAuth Device Flow state
  const [copilotAuthed, setCopilotAuthed] = useState(false);
  const [copilotLoading, setCopilotLoading] = useState(false);
  const [copilotDeviceInfo, setCopilotDeviceInfo] = useState<{ userCode: string; verificationUri: string; deviceCode: string } | null>(null);
  const [copilotPolling, setCopilotPolling] = useState(false);
  const copilotPollTimer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const [providerModels, setProviderModels] = useState<Record<string, { id: string; name: string }[]>>({});
  const [providerModelsLoading, setProviderModelsLoading] = useState<Record<string, boolean>>({});

  // Embedding config state
  const [embeddingForm, setEmbeddingForm] = useState<EmbeddingForm>({
    provider: 'dashscope',
    model: 'text-embedding-v3',
    apiKey: '',
    baseUrl: '',
  });

  // Orchestrator config state
  const [orchestratorForm, setOrchestratorForm] = useState<OrchestratorForm>({
    maxIterations: 10,
    maxToolCalls: 50,
    maxConsecutiveErrors: 3,
    sopEnabled: true,
    memoryEnabled: true,
    systemPromptOverride: '',
  });

  const allProviders = (): { key: string; label: string }[] => {
    const result: { key: string; label: string }[] = [];
    Object.entries(BUILTIN_PROVIDERS).forEach(([key, cfg]) => {
      result.push({ key, label: cfg.label });
    });
    Object.entries(customProviders).forEach(([key, label]) => {
      if (!BUILTIN_PROVIDERS[key]) {
        result.push({ key, label });
      }
    });
    return result;
  };

  const fetchConfig = useCallback(() => {
    const request = ++fetchGeneration.current;
    setLoading(true);
    setFetchError(false);
    setConfigReady(false);
    getAiConfig()
      .then((res) => {
        if (request !== fetchGeneration.current || dirty.current) return;
        if (res.code === 200 && res.data) {
          const data = res.data;
          originalConfig.current = data;
          setConfigReady(true);
          setEnabled(data.enabled);
          setDefaultProvider(data.defaultProvider || 'openai');
          setDailyLimit(data.quota?.dailyLimit ?? 100);
          setMaxTokens(data.quota?.maxTokens ?? 4096);
          setChatTimeout(data.quota?.chatTimeout ?? 120);

          const forms: Record<string, ProviderForm> = {};
          const customs: Record<string, string> = {};
          Object.entries(data.providers || {}).forEach(([key, p]) => {
            forms[key] = {
              apiKey: p.apiKey || '',
              baseUrl: p.baseUrl || '',
              model: p.model || '',
              temperature: p.temperature,
              topP: p.topP,
              maxTokens: p.maxTokens,
            };
            if (!BUILTIN_PROVIDERS[key]) {
              customs[key] = key;
            }
          });
          setProviderForms(forms);
          setCustomProviders(customs);


          if (data.embedding) {
            setEmbeddingForm({
              provider: data.embedding.provider || 'dashscope',
              model: data.embedding.model || 'text-embedding-v3',
              apiKey: data.embedding.apiKey || '',
              baseUrl: data.embedding.baseUrl || '',
            });
          }

          if (data.orchestrator) {
            setOrchestratorForm({
              maxIterations: data.orchestrator.maxIterations ?? 10,
              maxToolCalls: data.orchestrator.maxToolCalls ?? 50,
              maxConsecutiveErrors: data.orchestrator.maxConsecutiveErrors ?? 3,
              sopEnabled: data.orchestrator.sopEnabled ?? true,
              memoryEnabled: data.orchestrator.memoryEnabled ?? true,
              systemPromptOverride: data.orchestrator.systemPromptOverride || '',
            });
          }
        } else throw new Error('config');
      })
      .catch(() => { if (request === fetchGeneration.current) setFetchError(true); })
      .finally(() => { if (request === fetchGeneration.current) setLoading(false); });
  }, []);

  useEffect(() => {
    fetchConfig();
  }, [fetchConfig]);

  useEffect(() => {
    copilotGetStatus()
      .then((res) => {
        if (res.code === 200 && res.data) {
          setCopilotAuthed(res.data.authenticated);
        }
      })
      .catch(() => {});
  }, []);

  const fetchProviderModelsList = useCallback((provider: string) => {
    setProviderModelsLoading((prev) => ({ ...prev, [provider]: true }));
    const apiFn = provider === 'github-copilot' ? getCopilotModels() : getProviderModels(provider);
    apiFn
      .then((res) => {
        if (res.code === 200 && res.data) {
          const models = res.data.map((m: { id: string; name?: string }) => ({ id: m.id, name: m.name || m.id }));
          setProviderModels((prev) => ({ ...prev, [provider]: models }));
          message.success(t('aiConfig.provider.refreshModelsSuccess', { count: models.length }));
        } else {
          message.error(res.message || t('aiConfig.provider.refreshModelsError'));
        }
      })
      .catch(() => message.error(t('aiConfig.provider.refreshModelsError')))
      .finally(() => setProviderModelsLoading((prev) => ({ ...prev, [provider]: false })));
  }, [t]);

  useEffect(() => {
    if (copilotAuthed) {
      fetchProviderModelsList('github-copilot');
    }
  // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [copilotAuthed]);

  useEffect(() => {
    return () => {
      ++fetchGeneration.current;
      if (copilotPollTimer.current) {
        clearTimeout(copilotPollTimer.current);
      }
    };
  }, []);

  const handleSave = async () => {
    if (savePending.current || !configReady || catalogLoading || catalogError || !catalog.length) return;
    savePending.current = true;
    setSaving(true);
    try {
      const providers: Record<string, { apiKey?: string; baseUrl?: string; model?: string; temperature?: number; topP?: number; maxTokens?: number }> = {};
      Object.entries(providerForms).forEach(([key, form]) => {
        providers[key] = {};
        if (form.apiKey && form.apiKey !== '***') {
          providers[key].apiKey = form.apiKey;
        }
        providers[key].baseUrl = editable(`ai.${key}.base-url`) ? form.baseUrl : originalConfig.current?.providers[key]?.baseUrl;
        providers[key].model = form.model;
        if (form.temperature !== undefined) providers[key].temperature = editable(`ai.${key}.temperature`, form.model) ? form.temperature : originalConfig.current?.providers[key]?.temperature;
        if (form.topP !== undefined) providers[key].topP = editable(`ai.${key}.top-p`, form.model) ? form.topP : originalConfig.current?.providers[key]?.topP;
        if (form.maxTokens !== undefined) providers[key].maxTokens = form.maxTokens;
      });

      const res = await saveAiConfig({
        enabled,
        defaultProvider,
        providers,
        quota: { dailyLimit, maxTokens: editable('ai.quota.max-tokens') ? maxTokens : originalConfig.current?.quota.maxTokens ?? maxTokens, chatTimeout: editable('ai.chat.timeout') ? chatTimeout : originalConfig.current?.quota.chatTimeout ?? chatTimeout },
        embedding: {
          provider: embeddingForm.provider,
          model: embeddingForm.model,
          apiKey: editable('ai.memory.embedding-api-key') ? replacementSecret(embeddingForm.apiKey) : undefined,
          baseUrl: editable('ai.memory.embedding-base-url') ? embeddingForm.baseUrl : originalConfig.current?.embedding?.baseUrl,
        },
        orchestrator: {
          maxIterations: orchestratorForm.maxIterations,
          maxToolCalls: orchestratorForm.maxToolCalls,
          maxConsecutiveErrors: orchestratorForm.maxConsecutiveErrors,
          sopEnabled: editable('ai.memory.sop-enabled') ? orchestratorForm.sopEnabled : originalConfig.current?.orchestrator?.sopEnabled,
          memoryEnabled: orchestratorForm.memoryEnabled,
          systemPromptOverride: editable('ai.orchestrator.system-prompt-override') ? orchestratorForm.systemPromptOverride : originalConfig.current?.orchestrator?.systemPromptOverride,
        },
      });

      if (res.code === 200) {
        dirty.current = false;
        message.success(t('aiConfig.saveSuccess'));
        fetchConfig();
      } else {
        message.error(res.message || t('aiConfig.saveError'));
      }
    } catch {
      message.error(t('aiConfig.saveError'));
    } finally {
      savePending.current = false;
      setSaving(false);
    }
  };

  const handleTest = async (provider: string) => {
    setTestStates((prev) => ({ ...prev, [provider]: { loading: true, result: null } }));

    const form = providerForms[provider];
    try {
      const res = await testAiConnection({
        provider,
        apiKey: replacementSecret(form?.apiKey),
        baseUrl: form?.baseUrl || undefined,
        model: form?.model || undefined,
      });

      if (res.code === 200) {
        setTestStates((prev) => ({ ...prev, [provider]: { loading: false, result: res.data } }));
      } else {
        setTestStates((prev) => ({
          ...prev,
          [provider]: {
            loading: false,
            result: { success: false, message: res.message || t('aiConfig.testError'), responseTimeMs: 0, modelInfo: '' },
          },
        }));
      }
    } catch {
      setTestStates((prev) => ({
        ...prev,
        [provider]: {
          loading: false,
          result: { success: false, message: t('aiConfig.testError'), responseTimeMs: 0, modelInfo: '' },
        },
      }));
    }
  };

  const updateProviderForm = (provider: string, field: string, value: string | number | undefined) => {
    dirty.current = true;
    setProviderForms((prev) => ({
      ...prev,
      [provider]: { ...(prev[provider] || { apiKey: '', baseUrl: '', model: '' }), [field]: value },
    }));
  };

  const handleAddProvider = () => {
    const key = newProviderKey.trim().toLowerCase().replace(/[^a-z0-9-_]/g, '');
    const label = newProviderLabel.trim();
    if (!key) { message.warning(t('aiConfig.providerKeyRequired')); return; }
    if (!label) { message.warning(t('aiConfig.providerLabelRequired')); return; }
    if (BUILTIN_PROVIDERS[key] || customProviders[key]) { message.warning(t('aiConfig.providerExists')); return; }
    setCustomProviders((prev) => ({ ...prev, [key]: label }));
    setProviderForms((prev) => ({ ...prev, [key]: { apiKey: '', baseUrl: '', model: '' } }));
    setNewProviderKey('');
    setNewProviderLabel('');
    setAddProviderModalVisible(false);
    message.success(t('aiConfig.providerAdded', { name: label }));
  };

  const handleRemoveProvider = (key: string) => {
    setCustomProviders((prev) => { const next = { ...prev }; delete next[key]; return next; });
    setProviderForms((prev) => { const next = { ...prev }; delete next[key]; return next; });
    if (defaultProvider === key) setDefaultProvider('openai');
    message.success(t('aiConfig.providerRemoved'));
  };


  const handleCopilotLogin = async () => {
    setCopilotLoading(true);
    try {
      const res = await copilotRequestDeviceCode();
      if (res.code === 200 && res.data) {
        const { deviceCode, userCode, verificationUri, interval } = res.data;
        setCopilotDeviceInfo({ userCode, verificationUri, deviceCode });
        window.open(verificationUri, '_blank', 'noopener,noreferrer');
        setCopilotPolling(true);
        let currentInterval = Math.max((interval || 8) * 1000, 8000);
        const poll = async () => {
          try {
            const pollRes = await copilotPollToken(deviceCode);
            if (pollRes.code === 200 && pollRes.data) {
              if (pollRes.data.status === 'success') {
                copilotPollTimer.current = null;
                setCopilotPolling(false);
                setCopilotDeviceInfo(null);
                setCopilotAuthed(true);
                message.success(t('aiConfig.provider.copilotAuthSuccess'));
                return;
              } else if (pollRes.data.status === 'expired_token' || pollRes.data.status === 'access_denied') {
                copilotPollTimer.current = null;
                setCopilotPolling(false);
                setCopilotDeviceInfo(null);
                message.error(pollRes.data.message || t('aiConfig.provider.copilotAuthFailed'));
                return;
              } else if (pollRes.data.status === 'slow_down') {
                currentInterval += 5000;
              }
            }
          } catch {
            // ignore poll errors
          }
          copilotPollTimer.current = setTimeout(poll, currentInterval);
        };
        copilotPollTimer.current = setTimeout(poll, currentInterval);
      } else {
        message.error(res.message || t('aiConfig.provider.copilotDeviceCodeError'));
      }
    } catch {
      message.error(t('aiConfig.provider.copilotDeviceCodeError'));
    } finally {
      setCopilotLoading(false);
    }
  };

  const handleCopilotLogout = async () => {
    try {
      await copilotLogout();
      setCopilotAuthed(false);
      message.success(t('aiConfig.provider.copilotLogoutSuccess'));
    } catch {
      message.error(t('aiConfig.provider.copilotLogoutError'));
    }
  };

  const renderProviderTab = (providerKey: string) => {
    const form = providerForms[providerKey] || { apiKey: '', baseUrl: '', model: '' };
    const testState = testStates[providerKey];
    const builtIn = BUILTIN_PROVIDERS[providerKey];
    const hasApiKey = builtIn ? builtIn.hasApiKey : true;
    const hasBaseUrl = builtIn ? builtIn.hasBaseUrl : true;
    const fetchedModels = providerModels[providerKey] || [];
    const modelSuggestions = fetchedModels.length > 0 ? fetchedModels.map((m) => m.id) : (builtIn ? builtIn.models : []);
    const providerLabel = builtIn ? builtIn.label : customProviders[providerKey] || providerKey;
    const isCustom = !builtIn;

    return (
      <div style={{ opacity: enabled ? 1 : 0.5, pointerEvents: enabled ? 'auto' : 'none' }}>
        {isCustom && (
          <div style={{ marginBottom: 16 }}>
            <Popconfirm title={t('aiConfig.removeProviderConfirm')} onConfirm={() => handleRemoveProvider(providerKey)} okText={t('common.confirm')} cancelText={t('common.cancel')}>
              <Button danger size="small" icon={<DeleteOutlined />}>{t('aiConfig.removeProvider')}</Button>
            </Popconfirm>
          </div>
        )}
        <Form disabled={saving || catalogLoading || catalogError} layout="vertical" style={{ maxWidth: 600 }}>
          {hasApiKey && (
            <Form.Item label={t('aiConfig.provider.apiKey')} extra={form.apiKey === '***' ? t('config.secretConfigured') : undefined}>
              <Space.Compact style={{ width: '100%' }}>
                <Input.Password
                  value={form.apiKey === '***' ? '' : form.apiKey}
                  onChange={(e) => updateProviderForm(providerKey, 'apiKey', e.target.value)}
                  placeholder={t('aiConfig.provider.apiKeyPlaceholder', { provider: providerLabel })}
                  style={{ flex: 1 }}
                />
                <Button
                  icon={testState?.loading ? <LoadingOutlined /> : <ApiOutlined />}
                  loading={testState?.loading}
                  onClick={() => handleTest(providerKey)}
                >
                  {t('aiConfig.provider.testConnection')}
                </Button>
              </Space.Compact>
            </Form.Item>
          )}

          {!hasApiKey && providerKey !== 'github-copilot' && (
            <Form.Item label={t('aiConfig.provider.connectionStatus')}>
              <Button
                icon={testState?.loading ? <LoadingOutlined /> : <ApiOutlined />}
                loading={testState?.loading}
                onClick={() => handleTest(providerKey)}
              >
                {t('aiConfig.provider.testConnection')}
              </Button>
            </Form.Item>
          )}

          {providerKey === 'github-copilot' && (
            <Form.Item label={t('aiConfig.provider.copilotAuth')}>
              {copilotAuthed ? (
                <Space>
                  <Tag icon={<CheckCircleOutlined />} color="success">{t('aiConfig.provider.copilotAuthed')}</Tag>
                  <Popconfirm title={t('aiConfig.provider.copilotLogoutConfirm')} onConfirm={handleCopilotLogout} okText={t('common.confirm')} cancelText={t('common.cancel')}>
                    <Button size="small" danger>{t('aiConfig.provider.copilotLogout')}</Button>
                  </Popconfirm>
                  <Button
                    icon={testState?.loading ? <LoadingOutlined /> : <ApiOutlined />}
                    loading={testState?.loading}
                    onClick={() => handleTest(providerKey)}
                    size="small"
                  >
                    {t('aiConfig.provider.testConnection')}
                  </Button>
                </Space>
              ) : (
                <Space direction="vertical" style={{ width: '100%' }}>
                  <Button
                    type="primary"
                    icon={<GithubOutlined />}
                    loading={copilotLoading}
                    onClick={handleCopilotLogin}
                  >
                    {t('aiConfig.provider.copilotLogin')}
                  </Button>
                  {copilotDeviceInfo && (
                    <Alert
                      type="info"
                      showIcon
                      message={
                        <Space direction="vertical" size={4}>
                          <Text>{t('aiConfig.provider.copilotDeviceCodeHint')}</Text>
                          <Text
                            copyable
                            strong
                            style={{ fontSize: 24, letterSpacing: 4, fontFamily: 'monospace' }}
                          >
                            {copilotDeviceInfo.userCode}
                          </Text>
                          {copilotPolling && (
                            <Space>
                              <LoadingOutlined />
                              <Text type="secondary">{t('aiConfig.provider.copilotPolling')}</Text>
                            </Space>
                          )}
                          <Button
                            type="link"
                            style={{ padding: 0 }}
                            onClick={() => window.open(copilotDeviceInfo.verificationUri, '_blank', 'noopener,noreferrer')}
                          >
                            {t('aiConfig.provider.copilotReopenGithub')}
                          </Button>
                        </Space>
                      }
                    />
                  )}
                </Space>
              )}
            </Form.Item>
          )}

          {hasBaseUrl && (
            <Form.Item label={t('aiConfig.provider.baseUrl')}>
              <Input
                disabled={saving || !editable(`ai.${providerKey}.base-url`)}
                value={form.baseUrl}
                onChange={(e) => updateProviderForm(providerKey, 'baseUrl', e.target.value)}
                placeholder={t('aiConfig.provider.baseUrlPlaceholder')}
              />
            </Form.Item>
          )}

          <Form.Item label={t('aiConfig.provider.model')} extra={t('aiConfig.provider.modelHint')}>
            <Space.Compact style={{ width: '100%' }}>
              <AutoComplete
                value={form.model}
                onChange={(v) => updateProviderForm(providerKey, 'model', v)}
                options={modelSuggestions.map((m) => ({ label: m, value: m }))}
                placeholder={modelSuggestions.length > 0 ? t('aiConfig.provider.modelPlaceholder') : t('aiConfig.provider.modelPlaceholder')}
                filterOption={(input, option) =>
                  (option?.value as string)?.toLowerCase().includes(input.toLowerCase()) ?? false
                }
                style={{ flex: 1 }}
              />
              {(providerKey !== 'github-copilot' || copilotAuthed) && (
                <Button
                  icon={providerModelsLoading[providerKey] ? <LoadingOutlined /> : <ApiOutlined />}
                  loading={providerModelsLoading[providerKey]}
                  onClick={() => fetchProviderModelsList(providerKey)}
                >
                  {t('aiConfig.provider.refreshModels')}
                </Button>
              )}
            </Space.Compact>
          </Form.Item>

          <Collapse
            ghost
            items={[
              {
                key: 'advanced',
                label: (
                  <Space>
                    <SettingOutlined />
                    <span>{t('aiConfig.provider.advancedSettings')}</span>
                  </Space>
                ),
                children: (
                  <>
                    <Form.Item label={t('aiConfig.provider.temperature')} extra={!editable(`ai.${providerKey}.temperature`, form.model) ? t('config.unsupportedControl') : t('aiConfig.provider.temperatureHint')}>
                      <Row gutter={16}>
                        <Col span={16}>
                          <Slider
                            disabled={saving || !editable(`ai.${providerKey}.temperature`, form.model)}
                            min={0}
                            max={catalog.find(item => item.key === `ai.${providerKey}.temperature`)?.maximum ?? 2}
                            step={0.1}
                            value={form.temperature ?? 0.7}
                            onChange={(v) => updateProviderForm(providerKey, 'temperature', v)}
                          />
                        </Col>
                        <Col span={8}>
                          <InputNumber
                            disabled={saving || !editable(`ai.${providerKey}.temperature`, form.model)}
                            min={0}
                            max={catalog.find(item => item.key === `ai.${providerKey}.temperature`)?.maximum ?? 2}
                            step={0.1}
                            value={form.temperature ?? 0.7}
                            onChange={(v) => updateProviderForm(providerKey, 'temperature', v ?? undefined)}
                            style={{ width: '100%' }}
                          />
                        </Col>
                      </Row>
                    </Form.Item>

                    <Form.Item label={t('aiConfig.provider.topP')} extra={!editable(`ai.${providerKey}.top-p`, form.model) ? t('config.unsupportedControl') : t('aiConfig.provider.topPHint')}>
                      <Row gutter={16}>
                        <Col span={16}>
                          <Slider
                            disabled={saving || !editable(`ai.${providerKey}.top-p`, form.model)}
                            min={0}
                            max={1}
                            step={0.05}
                            value={form.topP ?? 0.9}
                            onChange={(v) => updateProviderForm(providerKey, 'topP', v)}
                          />
                        </Col>
                        <Col span={8}>
                          <InputNumber
                            disabled={saving || !editable(`ai.${providerKey}.top-p`, form.model)}
                            min={0}
                            max={1}
                            step={0.05}
                            value={form.topP ?? 0.9}
                            onChange={(v) => updateProviderForm(providerKey, 'topP', v ?? undefined)}
                            style={{ width: '100%' }}
                          />
                        </Col>
                      </Row>
                    </Form.Item>

                    <Form.Item label={t('aiConfig.provider.providerMaxTokens')} extra={t('aiConfig.provider.providerMaxTokensHint')}>
                      <InputNumber
                        min={256}
                        max={128000}
                        value={form.maxTokens}
                        onChange={(v) => updateProviderForm(providerKey, 'maxTokens', v ?? undefined)}
                        placeholder={t('aiConfig.provider.providerMaxTokensPlaceholder')}
                        style={{ width: '100%' }}
                      />
                    </Form.Item>
                  </>
                ),
              },
            ]}
          />

          {testState?.result && (
            <Form.Item label={t('aiConfig.provider.connectionStatus')}>
              <div
                style={{
                  padding: '12px 16px',
                  borderRadius: 8,
                  background: testState.result.success
                    ? token.colorSuccessBg
                    : token.colorErrorBg,
                  border: `1px solid ${testState.result.success ? token.colorSuccessBorder : token.colorErrorBorder}`,
                }}
              >
                <Space>
                  {testState.result.success ? (
                    <CheckCircleOutlined style={{ color: token.colorSuccess, fontSize: 16 }} />
                  ) : (
                    <CloseCircleOutlined style={{ color: token.colorError, fontSize: 16 }} />
                  )}
                  <Text strong style={{ color: testState.result.success ? token.colorSuccess : token.colorError }}>
                    {testState.result.message}
                  </Text>
                  {testState.result.success && testState.result.responseTimeMs > 0 && (
                    <Tag color="blue">{testState.result.responseTimeMs}ms</Tag>
                  )}
                </Space>
                {testState.result.success && testState.result.modelInfo && (
                  <div style={{ marginTop: 8 }}>
                    <Text type="secondary" style={{ fontSize: 12 }}>
                      {testState.result.modelInfo}
                    </Text>
                  </div>
                )}
              </div>
            </Form.Item>
          )}
        </Form>
      </div>
    );
  };


  const renderEmbeddingConfig = () => {
    const embeddingModels = EMBEDDING_PROVIDERS[embeddingForm.provider]?.models || [];

    return (
      <Card
        style={{ borderRadius: 8, marginBottom: 16, opacity: enabled ? 1 : 0.5, pointerEvents: enabled ? 'auto' : 'none' }}
      >
        <Space style={{ marginBottom: 16 }}>
          <DatabaseOutlined style={{ fontSize: 18, color: token.colorPrimary }} />
          <Title level={5} style={{ margin: 0, color: token.colorText }}>{t('aiConfig.embedding.title')}</Title>
        </Space>
        <Text type="secondary" style={{ display: 'block', marginBottom: 16 }}>
          {t('aiConfig.embedding.description')}
        </Text>
        <Form disabled={saving || catalogLoading || catalogError} layout="vertical" style={{ maxWidth: 600 }}>
          <Form.Item label={t('aiConfig.embedding.provider')}>
            <Select
              value={embeddingForm.provider}
              onChange={(v) => {
                setEmbeddingForm((prev) => ({
                  ...prev,
                  provider: v,
                  model: EMBEDDING_PROVIDERS[v]?.models[0] || '',
                }));
              }}
              options={Object.entries(EMBEDDING_PROVIDERS).map(([key, cfg]) => ({
                label: cfg.label,
                value: key,
              }))}
            />
          </Form.Item>

          <Form.Item label={t('aiConfig.embedding.model')}>
            <AutoComplete
              value={embeddingForm.model}
              onChange={(v) => setEmbeddingForm((prev) => ({ ...prev, model: v }))}
              options={embeddingModels.map((m) => ({ label: m, value: m }))}
              placeholder={t('aiConfig.embedding.modelPlaceholder')}
              filterOption={(input, option) =>
                (option?.value as string)?.toLowerCase().includes(input.toLowerCase()) ?? false
              }
            />
          </Form.Item>

          <Form.Item label={t('aiConfig.embedding.apiKey')}>
            <Input.Password
              disabled={!editable('ai.memory.embedding-api-key')}
              value={embeddingForm.apiKey === '***' ? '' : embeddingForm.apiKey}
              onChange={(e) => setEmbeddingForm((prev) => ({ ...prev, apiKey: e.target.value }))}
              placeholder={t('aiConfig.embedding.apiKeyPlaceholder')}
            />
          </Form.Item>

          <Form.Item label={t('aiConfig.embedding.baseUrl')} extra={t('aiConfig.embedding.baseUrlHint')}>
            <Input
              disabled={!editable('ai.memory.embedding-base-url')}
              value={embeddingForm.baseUrl}
              onChange={(e) => setEmbeddingForm((prev) => ({ ...prev, baseUrl: e.target.value }))}
              placeholder={t('aiConfig.embedding.baseUrlPlaceholder')}
            />
          </Form.Item>
        </Form>
      </Card>
    );
  };

  const renderOrchestratorConfig = () => {
    return (
      <Card
        style={{ borderRadius: 8, marginBottom: 16, opacity: enabled ? 1 : 0.5, pointerEvents: enabled ? 'auto' : 'none' }}
      >
        <Space style={{ marginBottom: 16 }}>
          <RobotOutlined style={{ fontSize: isMobile ? 16 : 18, color: token.colorPrimary }} />
          <Title level={5} style={{ margin: 0, color: token.colorText }}>{t('aiConfig.orchestrator.title')}</Title>
        </Space>
        <Text type="secondary" style={{ display: 'block', marginBottom: 16, fontSize: isMobile ? 12 : 14 }}>
          {t('aiConfig.orchestrator.description')}
        </Text>
        <Form disabled={saving || catalogLoading || catalogError} layout="vertical" style={{ maxWidth: isMobile ? '100%' : 600 }}>
          <Row gutter={[16, 0]}>
            <Col xs={24} sm={8}>
              <Form.Item label={t('aiConfig.orchestrator.maxIterations')} extra={!isMobile && t('aiConfig.orchestrator.maxIterationsHint')}>
                <InputNumber
                  value={orchestratorForm.maxIterations}
                  onChange={(v) => setOrchestratorForm((prev) => ({ ...prev, maxIterations: v ?? 10 }))}
                  min={1}
                  max={100}
                  style={{ width: '100%' }}
                />
              </Form.Item>
            </Col>
            <Col xs={24} sm={8}>
              <Form.Item label={t('aiConfig.orchestrator.maxToolCalls')} extra={!isMobile && t('aiConfig.orchestrator.maxToolCallsHint')}>
                <InputNumber
                  value={orchestratorForm.maxToolCalls}
                  onChange={(v) => setOrchestratorForm((prev) => ({ ...prev, maxToolCalls: v ?? 50 }))}
                  min={1}
                  max={500}
                  style={{ width: '100%' }}
                />
              </Form.Item>
            </Col>
            <Col xs={24} sm={8}>
              <Form.Item label={t('aiConfig.orchestrator.maxConsecutiveErrors')} extra={!isMobile && t('aiConfig.orchestrator.maxConsecutiveErrorsHint')}>
                <InputNumber
                  value={orchestratorForm.maxConsecutiveErrors}
                  onChange={(v) => setOrchestratorForm((prev) => ({ ...prev, maxConsecutiveErrors: v ?? 3 }))}
                  min={1}
                  max={10}
                  style={{ width: '100%' }}
                />
              </Form.Item>
            </Col>
          </Row>

          <Divider />

          <Row gutter={[16, 0]}>
            <Col xs={24} sm={12}>
              <Form.Item label={t('aiConfig.orchestrator.sopEnabled')}>
                <Space wrap>
                  <Switch
                    disabled={!editable('ai.memory.sop-enabled')}
                    checked={orchestratorForm.sopEnabled}
                    onChange={(v) => setOrchestratorForm((prev) => ({ ...prev, sopEnabled: v }))}
                  />
                  {!isMobile && <Text type="secondary">{t('aiConfig.orchestrator.sopEnabledHint')}</Text>}
                </Space>
              </Form.Item>
            </Col>
            <Col xs={24} sm={12}>
              <Form.Item label={t('aiConfig.orchestrator.memoryEnabled')}>
                <Space wrap>
                  <Switch
                    checked={orchestratorForm.memoryEnabled}
                    onChange={(v) => setOrchestratorForm((prev) => ({ ...prev, memoryEnabled: v }))}
                  />
                  {!isMobile && <Text type="secondary">{t('aiConfig.orchestrator.memoryEnabledHint')}</Text>}
                </Space>
              </Form.Item>
            </Col>
          </Row>

          <Form.Item>
            <Button type="link" onClick={() => navigate('/system/risk')} style={{ padding: 0 }}>
              {t('aiConfig.orchestrator.riskControlLink')}
            </Button>
          </Form.Item>

          <Form.Item
            label={t('aiConfig.orchestrator.systemPromptOverride')}
            extra={t('aiConfig.orchestrator.systemPromptOverrideHint')}
          >
            <Input.TextArea
              disabled={!editable('ai.orchestrator.system-prompt-override')}
              value={orchestratorForm.systemPromptOverride}
              onChange={(e) => setOrchestratorForm((prev) => ({ ...prev, systemPromptOverride: e.target.value }))}
              placeholder={t('aiConfig.orchestrator.systemPromptOverridePlaceholder')}
              rows={4}
            />
          </Form.Item>
        </Form>
      </Card>
    );
  };

  if (loading) {
    return (
      <div style={{ display: 'flex', justifyContent: 'center', paddingTop: 120 }}>
        <Spin size="large" />
      </div>
    );
  }

  return (
    <div onChangeCapture={() => { dirty.current = true; }} onPointerDownCapture={event => {
      if ((event.target as HTMLElement).closest('.ant-select, .ant-switch, .ant-slider')) dirty.current = true;
    }}>
      {fetchError && <Alert type="error" title={t('aiConfig.fetchError')} action={<Button onClick={() => fetchConfig()}>{t('common.retry')}</Button>} />}
      {catalogError && <Alert type="error" title={t('config.catalogFailed')} action={<Button onClick={() => setCatalogAttempt(value => value + 1)}>{t('common.retry')}</Button>} />}
      <div style={{ 
        marginBottom: 16, 
        display: 'flex', 
        justifyContent: 'space-between', 
        alignItems: 'center',
        flexWrap: isMobile ? 'wrap' : 'nowrap',
        gap: 8,
      }}>
        <Title level={isMobile ? 5 : 4} style={{ margin: 0, color: token.colorText }}>
          {t('aiConfig.title')}
        </Title>
        <Button
          type="primary"
          icon={<SaveOutlined />}
          loading={saving}
          disabled={saving || !configReady || catalogLoading || catalogError || !catalog.length}
          onClick={handleSave}
          size={isMobile ? 'small' : 'middle'}
        >
          {t('aiConfig.saveConfig')}
        </Button>
      </div>

      <Card style={{ borderRadius: 8, marginBottom: 16 }}>
        <Row gutter={[16, 16]} align="middle">
          <Col xs={24} sm={12} md={8}>
            <Space size="middle" wrap>
              <Text strong style={{ color: token.colorText }}>{t('aiConfig.enableAi')}</Text>
              <Switch disabled={saving || !configReady || catalogLoading || catalogError} checked={enabled} onChange={value => { dirty.current = true; setEnabled(value); }} />
              <Text type="secondary">{t('aiConfig.admissionHint')}</Text>
            </Space>
          </Col>
          {!isMobile && (
            <Col>
              <Divider type="vertical" style={{ height: 24 }} />
            </Col>
          )}
          <Col xs={24} sm={12} md={14}>
            <Space size="middle" wrap>
              <Text strong style={{ color: token.colorText }}>{t('aiConfig.defaultProvider')}</Text>
              <Select
                value={defaultProvider}
                onChange={value => { dirty.current = true; setDefaultProvider(value); }}
                style={{ width: isMobile ? 140 : 160 }}
                disabled={saving || !enabled || !configReady || catalogLoading || catalogError}
                options={allProviders().map(({ key, label }) => ({ label, value: key }))}
              />
              {enabled && (
                <Tag color="green">{t('aiConfig.providerEnabled')}</Tag>
              )}
              {!enabled && (
                <Tag color="default">{t('aiConfig.providerDisabled')}</Tag>
              )}
            </Space>
          </Col>
        </Row>
      </Card>

      <Card style={{ borderRadius: 8, marginBottom: 16 }}>
        <Tabs
          items={allProviders().map(({ key, label }) => ({
            key,
            label,
            children: renderProviderTab(key),
          }))}
          tabBarExtraContent={
            <Button
              type="dashed"
              size="small"
              icon={<PlusOutlined />}
              onClick={() => setAddProviderModalVisible(true)}
              disabled
            >
              {t('aiConfig.addProvider')}
            </Button>
          }
        />
      </Card>

      {renderEmbeddingConfig()}

      {renderOrchestratorConfig()}

      <Card
        style={{ borderRadius: 8, marginBottom: 16, opacity: enabled ? 1 : 0.5, pointerEvents: enabled ? 'auto' : 'none' }}
      >
        <Title level={5} style={{ marginTop: 0, color: token.colorText }}>{t('aiConfig.quota.title')}</Title>
        <Form disabled={saving || catalogLoading || catalogError} layout="vertical" style={{ maxWidth: 400 }}>
          <Form.Item label={t('aiConfig.quota.dailyLimit')}>
            <InputNumber
              value={dailyLimit}
              onChange={(v) => setDailyLimit(v ?? 100)}
              min={1}
              max={10000}
              addonAfter={t('common.times')}
              style={{ width: '100%' }}
            />
          </Form.Item>
          <Form.Item label={t('aiConfig.quota.maxTokens')}>
            <InputNumber
              disabled={!editable('ai.quota.max-tokens')}
              value={maxTokens}
              onChange={(v) => setMaxTokens(v ?? 4096)}
              min={256}
              max={128000}
              style={{ width: '100%' }}
            />
          </Form.Item>
          <Form.Item label={t('aiConfig.quota.chatTimeout')} extra={t('aiConfig.quota.chatTimeoutHint')}>
            <InputNumber
              disabled={!editable('ai.chat.timeout')}
              value={chatTimeout}
              onChange={(v) => setChatTimeout(v ?? 120)}
              min={10}
              max={600}
              addonAfter={t('common.seconds')}
              style={{ width: '100%' }}
            />
          </Form.Item>
        </Form>
      </Card>


      <Modal
        title={t('aiConfig.addProviderModal.title')}
        open={addProviderModalVisible}
        onCancel={() => { setAddProviderModalVisible(false); setNewProviderKey(''); setNewProviderLabel(''); }}
        onOk={handleAddProvider}
        okText={t('common.add')}
        cancelText={t('common.cancel')}
        destroyOnClose
      >
        <Form layout="vertical" style={{ marginTop: 16 }}>
          <Form.Item label={t('aiConfig.addProviderModal.key')} extra={t('aiConfig.addProviderModal.keyHint')}>
            <Input
              value={newProviderKey}
              onChange={(e) => setNewProviderKey(e.target.value)}
              placeholder={t('aiConfig.addProviderModal.keyPlaceholder')}
            />
          </Form.Item>
          <Form.Item label={t('aiConfig.addProviderModal.label')}>
            <Input
              value={newProviderLabel}
              onChange={(e) => setNewProviderLabel(e.target.value)}
              placeholder={t('aiConfig.addProviderModal.labelPlaceholder')}
            />
          </Form.Item>
        </Form>
      </Modal>
    </div>
  );
};

export default AiConfig;
