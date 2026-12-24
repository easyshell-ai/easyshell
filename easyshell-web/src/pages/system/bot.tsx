import { useState, useEffect, useRef } from 'react';
import {
  Button,
  Space,
  Switch,
  Select,
  Input,
  Tabs,
  Form,
  message,
  Typography,
  Spin,
  theme,
  Alert,
} from 'antd';
import {
  SaveOutlined,
  ApiOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import HelpTip from '../../components/common/HelpTip';
import '../../components/form/FormModal.css';
import { useSessionEpoch, useSessionOwner } from '../../hooks/useSessionOwner';
import { getAiConfig, saveAiConfig } from '../../api/ai';
import { getSettingCatalog } from '../../api/system';
import type { AiChannelConfig, AiConfigSaveRequest, SettingDefinitionVO } from '../../types';
import { replacementSecret, settingEditable } from './settingMetadata';

const { Title } = Typography;

const CHANNEL_KEYS: Record<string, string> = {
  telegram: 'aiConfig.channel.telegram',
  discord: 'aiConfig.channel.discord',
  dingtalk: 'aiConfig.channel.dingtalk',
  feishu: 'aiConfig.channel.feishu',
  slack: 'aiConfig.channel.slack',
  'wechat-work': 'aiConfig.channel.wechatWork',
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
    { key: 'allowed-channel-ids', labelKey: 'aiConfig.channel.allowedChannelIds', sensitive: false, placeholderKey: 'aiConfig.channel.allowedChannelIdsPlaceholder' },
  ],
  dingtalk: [
    { key: 'mode', labelKey: 'aiConfig.channel.mode', sensitive: false, placeholderKey: '', type: 'select', optionKeys: [{ labelKey: 'aiConfig.channel.modeWebhook', value: 'webhook' }, { labelKey: 'aiConfig.channel.modeDirect', value: 'stream' }] },
    { key: 'webhook-url', labelKey: 'aiConfig.channel.webhookUrl', sensitive: true, placeholderKey: 'aiConfig.channel.webhookUrlPlaceholder', visibleWhen: { key: 'mode', value: 'webhook' } },
    { key: 'secret', labelKey: 'aiConfig.channel.signingSecret', sensitive: true, placeholderKey: 'aiConfig.channel.signingSecretPlaceholder', visibleWhen: { key: 'mode', value: 'webhook' } },
    { key: 'client-id', labelKey: 'aiConfig.channel.clientId', sensitive: true, placeholderKey: 'aiConfig.channel.clientIdPlaceholder', visibleWhen: { key: 'mode', value: 'stream' } },
    { key: 'client-secret', labelKey: 'aiConfig.channel.clientSecret', sensitive: true, placeholderKey: 'aiConfig.channel.clientSecretPlaceholder', visibleWhen: { key: 'mode', value: 'stream' } },
    { key: 'push-targets', labelKey: 'aiConfig.channel.pushTargets', sensitive: false, placeholderKey: 'aiConfig.channel.pushTargetsPlaceholder', visibleWhen: { key: 'mode', value: 'stream' }, extraKey: 'aiConfig.channel.pushTargetsExtra' },
  ],
  feishu: [
    { key: 'mode', labelKey: 'aiConfig.channel.mode', sensitive: false, placeholderKey: '', type: 'select', optionKeys: [{ labelKey: 'aiConfig.channel.modeWebhook', value: 'webhook' }, { labelKey: 'aiConfig.channel.modeDirect', value: 'stream' }] },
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

type ChannelForms = Record<string, Pick<AiChannelConfig, 'enabled' | 'settings'>>;

function writableChannels(forms: ChannelForms, catalog: SettingDefinitionVO[]) {
  const channels: NonNullable<AiConfigSaveRequest['channels']> = {};
  for (const [channel, fields] of Object.entries(CHANNEL_SETTINGS_META)) {
    const form = forms[channel];
    if (!form) continue;
    const writable = (key: string) => settingEditable(catalog, `ai.channel.${channel}.${key}`, 'AI_CONFIG');
    const settings: Record<string, string> = {};
    for (const field of fields) {
      const value = form.settings?.[field.key];
      if (typeof value !== 'string' || !writable(field.key)) continue;
      if (field.optionKeys && !field.optionKeys.some(option => option.value === value)) continue;
      if (field.sensitive && !replacementSecret(value.trim())) continue;
      settings[field.key] = value;
    }
    const enabled = typeof form.enabled === 'boolean' && writable('enabled') ? form.enabled : undefined;
    if (enabled !== undefined || Object.keys(settings).length) {
      channels[channel] = enabled === undefined ? { settings } : { enabled, settings };
    }
  }
  return channels;
}

const BotConfig: React.FC = () => {
  const current = useSessionOwner();
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const savePending = useRef(false);
  const [configAttempt, setConfigAttempt] = useState(0);
  const dirty = useRef(false);
  const [fetchError, setFetchError] = useState(false);
  const [configReady, setConfigReady] = useState(false);
  const [catalogError, setCatalogError] = useState(false);
  const [catalogLoading, setCatalogLoading] = useState(true);
  const [catalog, setCatalog] = useState<SettingDefinitionVO[]>([]);
  const [catalogAttempt, setCatalogAttempt] = useState(0);
  const [channelForms, setChannelForms] = useState<ChannelForms>({});

  const retryCatalog = () => {
    setCatalog([]);
    setCatalogLoading(true);
    setCatalogError(false);
    setCatalogAttempt(value => value + 1);
  };

  useEffect(() => {
    let active = true;
    getSettingCatalog().then(response => {
      if (response.code !== 200 || !Array.isArray(response.data)) throw new Error('catalog');
      if (active) setCatalog(response.data);
    }).catch(() => {
      if (active) setCatalogError(true);
    }).finally(() => {
      if (active) setCatalogLoading(false);
    });
    return () => { active = false; };
  }, [catalogAttempt]);

  const fetchConfig = () => {
    setLoading(true);
    setFetchError(false);
    setConfigReady(false);
    setConfigAttempt(value => value + 1);
  };

  useEffect(() => {
    let active = true;
    getAiConfig()
      .then((res) => {
        if (!active) return;
        if (res.code === 200 && res.data) {
          const data = res.data;
          setConfigReady(true);
          // Successful reads restore readiness without replacing newer edits.
          if (dirty.current) return;

          setChannelForms(data.channels || {});
        } else throw new Error('config');
      })
      .catch(() => { if (active) setFetchError(true); })
      .finally(() => { if (active) setLoading(false); });
    return () => { active = false; };
  }, [configAttempt]);

  const handleSave = async () => {
    if (!current() || savePending.current || !configReady || catalogError || catalogLoading || !catalog.length) return;
    savePending.current = true;
    setSaving(true);
    try {
      // The save endpoint requires the current global enable flag.
      const currentRes = await getAiConfig();
      if (!current()) return;
      if (currentRes.code !== 200 || typeof currentRes.data?.enabled !== 'boolean') {
        message.error(t('aiConfig.fetchError'));
        return;
      }

      const res = await saveAiConfig({
        enabled: currentRes.data.enabled,
        channels: writableChannels(channelForms, catalog),
      });
      if (!current()) return;
      if (res.code === 200) {
        dirty.current = false;
        message.success(t('aiConfig.saveSuccess'));
        fetchConfig();
      } else {
        message.error(res.message || t('aiConfig.saveError'));
      }
    } catch {
      if (current()) message.error(t('aiConfig.saveError'));
    } finally {
      savePending.current = false;
      if (current()) setSaving(false);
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

  const renderDirectApiTips = (channel: string, mode: string) => {
    if (mode !== 'stream' || (channel !== 'dingtalk' && channel !== 'feishu')) return null;
    const tips = channel === 'dingtalk'
      ? [t('aiConfig.channel.dingtalkStreamTip1'), t('aiConfig.channel.dingtalkStreamTip2')]
      : [t('aiConfig.channel.feishuStreamTip1'), t('aiConfig.channel.feishuStreamTip2')];
    return (
      <Alert
        type="warning"
        showIcon
        style={{ marginBottom: 16 }}
        title={channel === 'dingtalk' ? t('aiConfig.channel.dingtalkApiTips') : t('aiConfig.channel.feishuApiTips')}
        description={
          <ul style={{ margin: '8px 0 0 0', paddingLeft: 20 }}>
            <li>{tips[0]}</li>
            <li>{tips[1]}</li>
          </ul>
        }
      />
    );
  };

  const renderChannelTab = (channel: string) => {
    const form = channelForms[channel] || { enabled: false, settings: {} };
    const meta = CHANNEL_SETTINGS_META[channel] || [];
    const currentMode = form.settings?.mode || 'webhook';
    const enabledId = `channel-${channel}-enabled`;

    return (
      <div>
        {renderDirectApiTips(channel, currentMode)}
        <Form disabled={saving} layout="vertical" style={{ maxWidth: 600 }}>
          <Form.Item layout="horizontal" className="es-form-toggle" htmlFor={enabledId} label={t('aiConfig.channel.enabled')}>
            <Switch id={enabledId} disabled={saving || !settingEditable(catalog, `ai.channel.${channel}.enabled`, 'AI_CONFIG')} checked={form.enabled} onChange={(v) => updateChannelEnabled(channel, v)} />
          </Form.Item>
          {meta.map((field) => {
            // Handle visibleWhen conditional display
            if (field.visibleWhen) {
              const depValue = field.visibleWhen.key === 'mode' ? currentMode : form.settings?.[field.visibleWhen.key];
              if (depValue !== field.visibleWhen.value) return null;
            }
            const id = `channel-${channel}-${field.key}`;
            const storedSecret = field.sensitive && form.settings?.[field.key] === '***';
            const hint = field.extraKey ? t(field.extraKey) : storedSecret ? t('config.secretConfigured') : undefined;
            const control = {
              id, 'aria-describedby': hint ? `${id}-hint` : undefined,
              disabled: saving || !settingEditable(catalog, `ai.channel.${channel}.${field.key}`, 'AI_CONFIG'),
            };
            return (
              <Form.Item key={field.key} htmlFor={id} label={t(field.labelKey)} extra={hint && <span id={`${id}-hint`}>{hint}</span>}>
                {field.type === 'select' && field.optionKeys ? (
                  <Select
                    {...control}
                    value={form.settings?.[field.key] || (field.optionKeys[0]?.value ?? '')}
                    onChange={(v) => updateChannelSetting(channel, field.key, v)}
                    options={field.optionKeys.map((o) => ({ label: t(o.labelKey), value: o.value }))}
                  />
                ) : field.sensitive ? (
                  <Input.Password
                    {...control}
                    autoComplete="new-password"
                    value={storedSecret ? '' : form.settings?.[field.key] || ''}
                    onChange={(e) => updateChannelSetting(channel, field.key, e.target.value)}
                    placeholder={field.placeholderKey ? t(field.placeholderKey) : ''}
                  />
                ) : (
                  <Input
                    {...control}
                    value={form.settings?.[field.key] || ''}
                    onChange={(e) => updateChannelSetting(channel, field.key, e.target.value)}
                    placeholder={field.placeholderKey ? t(field.placeholderKey) : ''}
                  />
                )}
              </Form.Item>
            );
          })}
        </Form>
      </div>
    );
  };

  return (
    <div onChangeCapture={() => { dirty.current = true; }} onPointerDownCapture={event => {
      if ((event.target as HTMLElement).closest('.ant-select, .ant-switch')) dirty.current = true;
    }}>
      {fetchError && <Alert type="error" title={t('aiConfig.fetchError')} action={<Button onClick={() => { fetchConfig(); retryCatalog(); }}>{t('common.retry')}</Button>} />}
      {catalogError && <Alert type="error" title={t('config.catalogFailed')} action={<Button onClick={retryCatalog}>{t('common.retry')}</Button>} />}
      <Spin spinning={loading}>
        <div className="settings-inline-head">
          <Space>
            <ApiOutlined style={{ fontSize: 18, color: token.colorPrimary }} />
            <Title level={4} className="settings-page-title" style={{ margin: 0, color: token.colorText }}>{t('aiConfig.channel.title')}
              <HelpTip title={t('aiConfig.channel.description')} ariaLabel={t('header.help')} />
            </Title>
          </Space>
          <Button disabled={saving || !configReady || catalogError || catalogLoading || !catalog.length} type="primary" icon={<SaveOutlined />} onClick={handleSave} loading={saving}>
            {t('common.save')}
          </Button>
        </div>
        <Tabs
          items={Object.keys(CHANNEL_KEYS).map((key) => ({
            key,
            label: <span className="es-channel-tab"><span className={channelForms[key]?.enabled ? 'es-dot-online' : 'es-dot-muted'} aria-hidden="true" />{t(CHANNEL_KEYS[key])}</span>,
            children: renderChannelTab(key),
          }))}
        />
      </Spin>
    </div>
  );
};

export default function ChannelSettings() {
  return <BotConfig key={useSessionEpoch()} />;
}
