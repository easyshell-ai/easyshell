import { useState, useEffect, useCallback, useRef } from 'react';
import {
  Card,
  Button,
  Space,
  Switch,
  Select,
  Input,
  InputNumber,
  Form,
  message,
  Typography,
  Tag,
  Spin,
  theme,
  Row,
  Col,
  Divider,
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
  SettingOutlined,
  GithubOutlined,
  ArrowLeftOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { useResponsive } from '../../hooks/useResponsive';
import { getAiConfig, saveAiConfig, testAiConnection, copilotRequestDeviceCode, copilotPollToken, copilotGetStatus, copilotLogout, getCopilotModels, getProviderModels } from '../../api/ai';
import { getSettingCatalog } from '../../api/system';
import type { SettingDefinitionVO } from '../../types';
import type { AiTestResult, AiConfigVO } from '../../types';
import { replacementSecret, settingEditable } from './settingMetadata';
import ProviderConnections from './ProviderConnections';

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

const AiConfig: React.FC<{ highlightKey?: string }> = ({ highlightKey }) => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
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
  const [providerView, setProviderView] = useState<string | null>(null);
  useEffect(() => {
    if (!highlightKey) return;
    const match = /^ai\.([a-z0-9-]+)\./.exec(highlightKey);
    if (match && BUILTIN_PROVIDERS[match[1]]) setProviderView(match[1]);
  }, [highlightKey]);
  const [testStates, setTestStates] = useState<Record<string, TestState>>({});

  // GitHub Copilot OAuth Device Flow state
  const [copilotAuthed, setCopilotAuthed] = useState(false);
  const [copilotLoading, setCopilotLoading] = useState(false);
  const [copilotDeviceInfo, setCopilotDeviceInfo] = useState<{ userCode: string; verificationUri: string; deviceCode: string } | null>(null);
  const [copilotPolling, setCopilotPolling] = useState(false);
  const copilotPollTimer = useRef<ReturnType<typeof setTimeout> | null>(null);
  const [providerModels, setProviderModels] = useState<Record<string, { id: string; name: string }[]>>({});
  const [providerModelsLoading, setProviderModelsLoading] = useState<Record<string, boolean>>({});

  const allProviders = (): { key: string; label: string }[] => {
    return Object.entries(BUILTIN_PROVIDERS).map(([key, cfg]) => ({ key, label: cfg.label }));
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

          const forms: Record<string, ProviderForm> = {};
          Object.entries(data.providers || {}).forEach(([key, p]) => {
            forms[key] = {
              apiKey: p.apiKey || '',
              baseUrl: p.baseUrl || '',
              model: p.model || '',
              temperature: p.temperature,
              topP: p.topP,
              maxTokens: p.maxTokens,
            };
          });
          setProviderForms(forms);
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
    const providerLabel = builtIn ? builtIn.label : providerKey;

    return (
      <div data-setting-key={`ai.${providerKey}.model`}>
        <Form disabled={saving || catalogLoading || catalogError} layout="vertical" style={{ maxWidth: 720 }}>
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
      <Alert style={{ marginBottom: 16 }} type="warning" showIcon
        title={t('aiConfig.legacyPageTitle', { defaultValue: '旧版供应商兼容页面' })}
        description={t('aiConfig.legacyPageHint', { defaultValue: '普通设置页已改为连接实例管理。这里只保留旧配置兼容；自动迁移后请优先在“AI 供应商”页管理连接与默认模型。' })} />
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

      <Card style={{ borderRadius: 8, marginBottom: 16 }} data-setting-key="ai.enabled">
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
              <Text type="secondary">
                {providerForms[defaultProvider]?.model || t('aiConfig.provider.model')}
              </Text>
              {enabled ? <Tag color="green">{t('aiConfig.providerEnabled')}</Tag>
                : <Tag color="default">{t('aiConfig.providerDisabled')}</Tag>}
            </Space>
          </Col>
        </Row>
      </Card>

      {providerView === null ? (
        <Card
          style={{ borderRadius: 8, marginBottom: 16 }}
          title={t('aiConfig.providersTitle', { defaultValue: 'AI 供应商连接' })}
          extra={<Text type="secondary">{t('aiConfig.providersHint', { defaultValue: '选择连接查看详情；模型发现只更新候选，不会自动切换默认模型。' })}</Text>}
        >
          <Row gutter={[12, 12]}>
            {allProviders().map(({ key, label }) => {
              const form = providerForms[key] || { apiKey: '', baseUrl: '', model: '' };
              const builtIn = BUILTIN_PROVIDERS[key];
              const configured = key === 'ollama' ? Boolean(form.baseUrl)
                : key === 'github-copilot' ? copilotAuthed
                  : builtIn?.hasApiKey ? Boolean(form.apiKey) : Boolean(form.baseUrl);
              return <Col xs={24} md={12} key={key}>
                <Card size="small" style={{ height: '100%' }} data-setting-key={`ai.${key}.model`}>
                  <Space direction="vertical" size={8} style={{ width: '100%' }}>
                    <Space wrap>
                      <Text strong>{label}</Text>
                      {defaultProvider === key && <Tag color="blue">{t('aiConfig.defaultProvider')}</Tag>}
                      <Tag color={configured ? 'success' : 'default'}>
                        {configured ? t('aiConfig.configured', { defaultValue: '已配置' })
                          : t('aiConfig.notConfigured', { defaultValue: '未配置' })}
                      </Tag>
                    </Space>
                    <Text type="secondary" ellipsis style={{ display: 'block' }}>
                      {form.model || t('aiConfig.provider.model')} · {form.baseUrl || (key === 'anthropic' ? 'api.anthropic.com' : t('aiConfig.noEndpoint', { defaultValue: '使用默认地址' }))}
                    </Text>
                    <Space wrap>
                      <Button size="small" onClick={() => setProviderView(key)}>
                        {configured ? t('aiConfig.manageConnection', { defaultValue: '管理连接' })
                          : t('aiConfig.configureConnection', { defaultValue: '配置连接' })}
                      </Button>
                      <Button size="small" onClick={() => handleTest(key)} disabled={!enabled}>
                        {t('aiConfig.provider.testConnection')}
                      </Button>
                      <Button size="small" loading={providerModelsLoading[key]} onClick={() => fetchProviderModelsList(key)}
                        disabled={!enabled || (key === 'github-copilot' && !copilotAuthed)}>
                        {t('aiConfig.provider.refreshModels')}
                      </Button>
                    </Space>
                  </Space>
                </Card>
              </Col>;
            })}
          </Row>
          <Alert style={{ marginTop: 16 }} type="info" showIcon
            title={t('aiConfig.multiConnectionComing', { defaultValue: '当前版本每个内置协议保留一个连接；多连接实例与独立凭据将在连接存储阶段开放。' })} />
        </Card>
      ) : (
        <Card style={{ borderRadius: 8, marginBottom: 16 }}>
          <Space direction="vertical" size={12} style={{ width: '100%' }}>
            <Button type="link" icon={<ArrowLeftOutlined />} style={{ padding: 0 }} onClick={() => setProviderView(null)}>
              {t('aiConfig.backToProviders', { defaultValue: '返回供应商列表' })}
            </Button>
            <div>
              <Title level={4} style={{ margin: 0 }}>{BUILTIN_PROVIDERS[providerView]?.label || providerView}</Title>
              <Text type="secondary">{t('aiConfig.connectionDetailHint', { defaultValue: '这里只编辑该连接；Embedding 与编排参数在“高级”页管理。' })}</Text>
            </div>
            {renderProviderTab(providerView)}
          </Space>
        </Card>
      )}

      <ProviderConnections />
    </div>
  );
};

export default AiConfig;
