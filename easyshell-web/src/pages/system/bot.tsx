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
  Spin,
  theme,
  Row,
  Col,
  Divider,
  Collapse,
  Alert,
} from 'antd';
import {
  SaveOutlined,
  ApiOutlined,
  SettingOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { useResponsive } from '../../hooks/useResponsive';
import { getAiConfig, saveAiConfig } from '../../api/ai';
import { getSettingCatalog } from '../../api/system';
import type { SettingDefinitionVO } from '../../types';
import { settingEditable } from './settingMetadata';

const { Title, Text } = Typography;

const CHANNEL_LABELS: Record<string, string> = {
  telegram: 'Telegram',
  discord: 'Discord',
  dingtalk: '钉钉',
  feishu: '飞书',
  slack: 'Slack',
  'wechat-work': '企业微信',
};

// Channel settings metadata - uses i18n key references resolved at render time
type ChannelFieldMeta = {
  key: string;
  labelKey: string;
  sensitive: boolean;
  placeholderKey: string;
  type?: 'input' | 'select';
  optionKeys?: { labelKey: string; value: string }[];
  visibleWhen?: { key: string; value: string };
  extraKey?: string;
};

const CHANNEL_SETTINGS_META: Record<string, ChannelFieldMeta[]> = {
  telegram: [
    { key: 'bot-token', labelKey: 'aiConfig.channel.botToken', sensitive: true, placeholderKey: 'aiConfig.channel.botTokenPlaceholder' },
    { key: 'allowed-chat-ids', labelKey: 'aiConfig.channel.allowedChatIds', sensitive: false, placeholderKey: 'aiConfig.channel.allowedChatIdsPlaceholder' },
  ],
  discord: [
    { key: 'bot-token', labelKey: 'aiConfig.channel.botToken', sensitive: true, placeholderKey: 'aiConfig.channel.botTokenPlaceholder' },
    { key: 'guild-id', labelKey: 'aiConfig.channel.guildId', sensitive: false, placeholderKey: 'aiConfig.channel.guildIdPlaceholder' },
    { key: 'allowed-channel-ids', labelKey: 'aiConfig.channel.allowedChannelIds', sensitive: false, placeholderKey: 'aiConfig.channel.allowedChannelIdsPlaceholder' },
  ],
  dingtalk: [
    { key: 'mode', labelKey: 'aiConfig.channel.mode', sensitive: false, placeholderKey: '', type: 'select', optionKeys: [{ labelKey: 'aiConfig.channel.modeWebhook', value: 'webhook' }, { labelKey: 'aiConfig.channel.modeStream', value: 'stream' }] },
    { key: 'webhook-url', labelKey: 'aiConfig.channel.webhookUrl', sensitive: true, placeholderKey: 'aiConfig.channel.webhookUrlPlaceholder', visibleWhen: { key: 'mode', value: 'webhook' } },
    { key: 'secret', labelKey: 'aiConfig.channel.signingSecret', sensitive: true, placeholderKey: 'aiConfig.channel.signingSecretPlaceholder', visibleWhen: { key: 'mode', value: 'webhook' } },
    { key: 'client-id', labelKey: 'aiConfig.channel.clientId', sensitive: true, placeholderKey: 'aiConfig.channel.clientIdPlaceholder', visibleWhen: { key: 'mode', value: 'stream' } },
    { key: 'client-secret', labelKey: 'aiConfig.channel.clientSecret', sensitive: true, placeholderKey: 'aiConfig.channel.clientSecretPlaceholder', visibleWhen: { key: 'mode', value: 'stream' } },
    { key: 'push-targets', labelKey: 'aiConfig.channel.pushTargets', sensitive: false, placeholderKey: 'aiConfig.channel.pushTargetsPlaceholder', visibleWhen: { key: 'mode', value: 'stream' }, extraKey: 'aiConfig.channel.pushTargetsExtra' },
  ],
  feishu: [
    { key: 'mode', labelKey: 'aiConfig.channel.mode', sensitive: false, placeholderKey: '', type: 'select', optionKeys: [{ labelKey: 'aiConfig.channel.modeWebhook', value: 'webhook' }, { labelKey: 'aiConfig.channel.modeStreamFeishu', value: 'stream' }] },
    { key: 'webhook-url', labelKey: 'aiConfig.channel.webhookUrl', sensitive: true, placeholderKey: 'aiConfig.channel.webhookUrlPlaceholder', visibleWhen: { key: 'mode', value: 'webhook' } },
    { key: 'secret', labelKey: 'aiConfig.channel.signingSecret', sensitive: true, placeholderKey: 'aiConfig.channel.signingSecretPlaceholder', visibleWhen: { key: 'mode', value: 'webhook' } },
    { key: 'app-id', labelKey: 'aiConfig.channel.appId', sensitive: true, placeholderKey: 'aiConfig.channel.appIdPlaceholder', visibleWhen: { key: 'mode', value: 'stream' } },
    { key: 'app-secret', labelKey: 'aiConfig.channel.appSecret', sensitive: true, placeholderKey: 'aiConfig.channel.appSecretPlaceholder', visibleWhen: { key: 'mode', value: 'stream' } },
    { key: 'push-targets', labelKey: 'aiConfig.channel.pushTargets', sensitive: false, placeholderKey: 'aiConfig.channel.pushTargetsPlaceholderFeishu', visibleWhen: { key: 'mode', value: 'stream' }, extraKey: 'aiConfig.channel.pushTargetsExtraFeishu' },
  ],
  slack: [
    { key: 'webhook-url', labelKey: 'aiConfig.channel.webhookUrl', sensitive: true, placeholderKey: 'aiConfig.channel.webhookUrlPlaceholder' },
    { key: 'bot-token', labelKey: 'aiConfig.channel.botToken', sensitive: true, placeholderKey: 'aiConfig.channel.botTokenPlaceholder' },
  ],
  'wechat-work': [
    { key: 'webhook-url', labelKey: 'aiConfig.channel.webhookUrl', sensitive: true, placeholderKey: 'aiConfig.channel.webhookUrlPlaceholder' },
  ],
};

const BotConfig: React.FC = () => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const { isMobile } = useResponsive();
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const savePending = useRef(false);
  const fetchGeneration = useRef(0);
  const dirty = useRef(false);
  const [fetchError, setFetchError] = useState(false);
  const [configReady, setConfigReady] = useState(false);
  const [catalogError, setCatalogError] = useState(false);
  const [catalogLoading, setCatalogLoading] = useState(true);
  const [catalog, setCatalog] = useState<SettingDefinitionVO[]>([]);
  const [catalogAttempt, setCatalogAttempt] = useState(0);
  useEffect(() => { let active = true; setCatalog([]); setCatalogLoading(true); setCatalogError(false); getSettingCatalog().then(response => {
    if (!active) return;
    if (response.code !== 200 || !Array.isArray(response.data)) throw new Error('catalog');
    setCatalog(response.data);
  }).catch(() => { if (active) { setCatalog([]); setCatalogError(true); } }).finally(() => { if (active) setCatalogLoading(false); }); return () => { active = false; }; }, [catalogAttempt]);
  const [channelForms, setChannelForms] = useState<Record<string, { enabled: boolean; settings: Record<string, string> }>>({});
  const [channelContextMode, setChannelContextMode] = useState<string>('persistent');
  const [channelSessionTimeout, setChannelSessionTimeout] = useState<number>(30);
  const [channelDefaultProvider, setChannelDefaultProvider] = useState<string>('');
  const [channelDefaultModel, setChannelDefaultModel] = useState<string>('');
  const [providers, setProviders] = useState<{ key: string; label: string }[]>([]);

  const fetchConfig = useCallback(() => {
    const request = ++fetchGeneration.current;
    setLoading(true);
    setFetchError(false);
    setConfigReady(false);
    getAiConfig()
      .then((res) => {
        if (request !== fetchGeneration.current) return;
        if (res.code === 200 && res.data) {
          const data = res.data;
          setConfigReady(true);
          // Successful reads restore readiness without replacing newer edits.
          if (dirty.current) return;

          const channels: Record<string, { enabled: boolean; settings: Record<string, string> }> = {};
          Object.entries(data.channels || {}).forEach(([key, ch]) => {
            channels[key] = {
              enabled: ch.enabled,
              settings: { ...(ch.settings || {}) },
            };
          });
          setChannelForms(channels);

          if (data.channelContext) {
            setChannelContextMode(data.channelContext.contextMode || 'persistent');
            setChannelSessionTimeout(data.channelContext.sessionTimeout ?? 30);
            setChannelDefaultProvider(data.channelContext.defaultProvider || '');
            setChannelDefaultModel(data.channelContext.defaultModel || '');
          }

          // Build provider list from API data
          const providerList: { key: string; label: string }[] = [];
          Object.entries(data.providers || {}).forEach(([key]) => {
            providerList.push({ key, label: key });
          });
          setProviders(providerList);
        } else throw new Error('config');
      })
      .catch(() => { if (request === fetchGeneration.current) setFetchError(true); })
      .finally(() => { if (request === fetchGeneration.current) setLoading(false); });
  }, []);

  useEffect(() => {
    fetchConfig();
    return () => { ++fetchGeneration.current; };
  }, [fetchConfig]);

  const handleSave = async () => {
    if (savePending.current || !configReady || catalogError || catalogLoading || !catalog.length) return;
    savePending.current = true;
    setSaving(true);
    try {
      // Fetch the full current config first, then overlay channel changes
      const currentRes = await getAiConfig();
      if (currentRes.code !== 200 || !currentRes.data) {
        message.error(t('aiConfig.fetchError'));
        setSaving(false);
        return;
      }
      const current = currentRes.data;

      const res = await saveAiConfig({
        enabled: current.enabled,
        defaultProvider: current.defaultProvider,
        channels: Object.fromEntries(Object.entries(channelForms).map(([channel, form]) => [channel, { ...form, settings: Object.fromEntries(Object.entries(form.settings || {}).filter(([key, value]) => {
          const secret = CHANNEL_SETTINGS_META[channel]?.some(field => field.key === key && field.sensitive);
          return !secret || Boolean(value) && value !== '***';
        })) }])),
        channelContext: current.channelContext,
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

  const updateChannelEnabled = (channel: string, value: boolean) => {
    dirty.current = true;
    setChannelForms((prev) => ({
      ...prev,
      [channel]: { ...prev[channel], enabled: value },
    }));
  };

  const updateChannelSetting = (channel: string, key: string, value: string) => {
    dirty.current = true;
    setChannelForms((prev) => ({
      ...prev,
      [channel]: {
        ...prev[channel],
        settings: { ...(prev[channel]?.settings || {}), [key]: value },
      },
    }));
  };

  const renderStreamConfigTips = (channel: string, mode: string) => {
    if (mode !== 'stream') return null;

    if (channel === 'dingtalk') {
      return (
        <Alert
          type="warning"
          showIcon
          style={{ marginBottom: 16 }}
          message={t('aiConfig.channel.dingtalkStreamTips')}
          description={
            <ul style={{ margin: '8px 0 0 0', paddingLeft: 20 }}>
              <li>{t('aiConfig.channel.dingtalkStreamTip1')}</li>
              <li>{t('aiConfig.channel.dingtalkStreamTip2')}</li>
              <li>{t('aiConfig.channel.dingtalkStreamTip3')}</li>
              <li>{t('aiConfig.channel.dingtalkStreamTip4')}</li>
            </ul>
          }
        />
      );
    }

    if (channel === 'feishu') {
      return (
        <Alert
          type="warning"
          showIcon
          style={{ marginBottom: 16 }}
          message={t('aiConfig.channel.feishuStreamTips')}
          description={
            <ul style={{ margin: '8px 0 0 0', paddingLeft: 20 }}>
              <li>{t('aiConfig.channel.feishuStreamTip1')}</li>
              <li>{t('aiConfig.channel.feishuStreamTip2')}</li>
              <li>{t('aiConfig.channel.feishuStreamTip3')}</li>
              <li>{t('aiConfig.channel.feishuStreamTip4')}</li>
            </ul>
          }
        />
      );
    }

    return null;
  };

  const renderChannelTab = (channel: string) => {
    const form = channelForms[channel] || { enabled: false, settings: {} };
    const meta = CHANNEL_SETTINGS_META[channel] || [];
    const currentMode = form.settings?.['mode'] || '';

    return (
      <div>
        {renderStreamConfigTips(channel, currentMode)}
        <Form disabled={saving} layout="vertical" style={{ maxWidth: 600 }}>
          <Form.Item label={t('aiConfig.channel.enabled')}>
            <Switch disabled={saving || !settingEditable(catalog, `ai.channel.${channel}.enabled`, 'AI_CONFIG')} checked={form.enabled} onChange={(v) => updateChannelEnabled(channel, v)} />
          </Form.Item>
          {meta.map((field) => {
            // Handle visibleWhen conditional display
            if (field.visibleWhen) {
              const depValue = form.settings?.[field.visibleWhen.key] || '';
              if (depValue !== field.visibleWhen.value) return null;
            }
            return (
              <Form.Item key={field.key} label={t(field.labelKey)} extra={field.extraKey ? t(field.extraKey) : undefined}>
                {field.type === 'select' && field.optionKeys ? (
                  <Select
                    disabled={saving || !settingEditable(catalog, `ai.channel.${channel}.${field.key}`, 'AI_CONFIG')}
                    value={form.settings?.[field.key] || (field.optionKeys[0]?.value ?? '')}
                    onChange={(v) => updateChannelSetting(channel, field.key, v)}
                    options={field.optionKeys.map((o) => ({ label: t(o.labelKey), value: o.value }))}
                  />
                ) : field.sensitive ? (
                  <Input.Password
                    disabled={saving || !settingEditable(catalog, `ai.channel.${channel}.${field.key}`, 'AI_CONFIG')}
                    value={form.settings?.[field.key] === '***' ? '' : form.settings?.[field.key] || ''}
                    onChange={(e) => updateChannelSetting(channel, field.key, e.target.value)}
                    placeholder={field.placeholderKey ? t(field.placeholderKey) : ''}
                  />
                ) : (
                  <Input
                    disabled={saving || !settingEditable(catalog, `ai.channel.${channel}.${field.key}`, 'AI_CONFIG')}
                    value={form.settings?.[field.key] || ''}
                    onChange={(e) => updateChannelSetting(channel, field.key, e.target.value)}
                    placeholder={field.placeholderKey ? t(field.placeholderKey) : ''}
                  />
                )}
              </Form.Item>
            );
          })}
          <Divider dashed />
          <Form.Item label={t('aiConfig.channel.channelProvider')} extra={t('aiConfig.channel.channelProviderHint')}>
            <Select
              disabled={!settingEditable(catalog, `ai.channel.${channel}.provider`, 'AI_CONFIG')}
              value={form.settings?.['provider'] || ''}
              onChange={(v) => updateChannelSetting(channel, 'provider', v)}
              allowClear
              placeholder={t('aiConfig.channel.channelProviderPlaceholder')}
              options={[
                { label: t('aiConfig.channel.useDefault'), value: '' },
                ...providers.map(({ key, label }) => ({ label, value: key })),
              ]}
            />
          </Form.Item>
          <Form.Item label={t('aiConfig.channel.channelModel')} extra={t('aiConfig.channel.channelModelHint')}>
            <Input
              disabled={!settingEditable(catalog, `ai.channel.${channel}.model`, 'AI_CONFIG')}
              value={form.settings?.['model'] || ''}
              onChange={(e) => updateChannelSetting(channel, 'model', e.target.value)}
              placeholder={t('aiConfig.channel.channelModelPlaceholder')}
            />
          </Form.Item>
        </Form>
      </div>
    );
  };

  return (
    <div onChangeCapture={() => { dirty.current = true; }} onPointerDownCapture={event => {
      if ((event.target as HTMLElement).closest('.ant-select, .ant-switch')) dirty.current = true;
    }} style={{ padding: isMobile ? 16 : 24 }}>
      {fetchError && <Alert type="error" title={t('aiConfig.fetchError')} action={<Button onClick={() => { fetchConfig(); setCatalogAttempt(value => value + 1); }}>{t('common.retry')}</Button>} />}
      {catalogError && <Alert type="error" title={t('config.catalogFailed')} action={<Button onClick={() => setCatalogAttempt(value => value + 1)}>{t('common.retry')}</Button>} />}
      <Spin spinning={loading}>
        <Space direction="vertical" size="large" style={{ width: '100%' }}>
          <Card
            title={
              <Space>
                <ApiOutlined style={{ fontSize: 20, color: token.colorPrimary }} />
                <Title level={4} style={{ margin: 0, color: token.colorText }}>{t('aiConfig.channel.title')}</Title>
              </Space>
            }
            extra={
              <Button disabled={saving || !configReady || catalogError || catalogLoading || !catalog.length} type="primary" icon={<SaveOutlined />} onClick={handleSave} loading={saving}>
                {t('common.save')}
              </Button>
            }
            style={{ borderRadius: 8 }}
          >
            <Text type="secondary" style={{ display: 'block', marginBottom: 16 }}>
              {t('aiConfig.channel.description')}
            </Text>
            <Collapse
              ghost
              style={{ marginBottom: 16 }}
              items={[
                {
                  key: 'context',
                  label: (
                    <Space>
                      <SettingOutlined />
                      <span>{t('aiConfig.channel.contextTitle')}</span>
                    </Space>
                  ),
                  children: (
                    <Form disabled={saving} layout="vertical" style={{ maxWidth: 600 }}>
                      <Row gutter={16}>
                        <Col xs={24} sm={12}>
                          <Form.Item label={t('aiConfig.channel.contextMode')} extra={t('aiConfig.channel.contextModeHint')}>
                            <Select
                              value={channelContextMode}
                              disabled
                              onChange={value => { dirty.current = true; setChannelContextMode(value); }}
                              options={[
                                { label: t('aiConfig.channel.contextModePersistent'), value: 'persistent' },
                                { label: t('aiConfig.channel.contextModeStateless'), value: 'stateless' },
                              ]}
                            />
                          </Form.Item>
                        </Col>
                        <Col xs={24} sm={12}>
                          <Form.Item label={t('aiConfig.channel.sessionTimeout')} extra={t('aiConfig.channel.sessionTimeoutHint')}>
                            <InputNumber
                              value={channelSessionTimeout}
                              disabled
                              onChange={(v) => setChannelSessionTimeout(v ?? 30)}
                              min={0}
                              max={1440}
                              addonAfter={t('common.minutes')}
                              style={{ width: '100%' }}
                            />
                          </Form.Item>
                        </Col>
                      </Row>
                      <Row gutter={16}>
                        <Col xs={24} sm={12}>
                          <Form.Item label={t('aiConfig.channel.defaultProvider')} extra={t('aiConfig.channel.defaultProviderHint')}>
                            <Select
                              value={channelDefaultProvider}
                              disabled
                              onChange={value => { dirty.current = true; setChannelDefaultProvider(value); }}
                              allowClear
                              placeholder={t('aiConfig.channel.defaultProviderPlaceholder')}
                              options={[
                                { label: t('aiConfig.channel.useSystemDefault'), value: '' },
                                ...providers.map(({ key, label }) => ({ label, value: key })),
                              ]}
                            />
                          </Form.Item>
                        </Col>
                        <Col xs={24} sm={12}>
                          <Form.Item label={t('aiConfig.channel.defaultModel')} extra={t('aiConfig.channel.defaultModelHint')}>
                            <Input
                              value={channelDefaultModel}
                              disabled
                              onChange={(e) => setChannelDefaultModel(e.target.value)}
                              placeholder={t('aiConfig.channel.defaultModelPlaceholder')}
                            />
                          </Form.Item>
                        </Col>
                      </Row>
                      <Alert
                        type="info"
                        showIcon
                        message={t('aiConfig.channel.newCommandHint')}
                        style={{ marginTop: 8 }}
                      />
                    </Form>
                  ),
                },
              ]}
            />
            <Tabs
              items={Object.keys(CHANNEL_LABELS).map((key) => ({
                key,
                label: t(`aiConfig.channel.${key === 'wechat-work' ? 'wechatWork' : key}`),
                children: renderChannelTab(key),
              }))}
            />
          </Card>
        </Space>
      </Spin>
    </div>
  );
};

export default BotConfig;
