import { useCallback, useEffect, useRef, useState } from 'react';
import { useSessionEpoch, useSessionOwner } from '../../hooks/useSessionOwner';
import { Alert, Button, Card, Space, Switch, Tag, Typography, message } from 'antd';
import HelpTip from '../../components/HelpTip';
import { useTranslation } from 'react-i18next';
import { getAiConfig, getAiReadiness, isAiReadiness, saveAiConfig } from '../../api/ai';
import type { AiReadiness } from '../../api/ai';
import { AI_READINESS_CHANGED_EVENT, notifyAiReadinessChanged } from '../../utils/settingsNavigation';
import BuiltInPromptCatalog from './BuiltInPromptCatalog';
import ProviderConnections from './ProviderConnections';

/** Normal settings entry for AI providers. Legacy fixed slots live only on the old route. */
export default function AiProviderSettings(props: { highlightKey?: string }) {
  return <ProviderPanel key={useSessionEpoch()} {...props} />;
}

function ProviderPanel({ highlightKey }: { highlightKey?: string }) {
  const { t } = useTranslation();
  const current = useSessionOwner();
  const [enabled, setEnabled] = useState<boolean | null>(null);
  const [saving, setSaving] = useState(false);
  const [loadError, setLoadError] = useState(false);
  const [loading, setLoading] = useState(true);
  const [readiness, setReadiness] = useState<AiReadiness | null>(null);
  const [readinessError, setReadinessError] = useState(false);
  const [attempt, setAttempt] = useState(0);
  const latest = useRef<symbol | null>(null);

  const loadConfig = () => {
    setLoading(true);
    setLoadError(false);
    setAttempt(value => value + 1);
  };
  useEffect(() => {
    let active = true;
    getAiConfig()
      .then(response => {
        if (!active || !current()) return;
        if (response.code === 200 && response.data) setEnabled(Boolean(response.data.enabled));
        else { setEnabled(null); setLoadError(true); }
      })
      .catch(() => { if (active && current()) { setEnabled(null); setLoadError(true); } })
      .finally(() => { if (active && current()) setLoading(false); });
    return () => { active = false; };
  }, [attempt, current]);

  const loadReadiness = useCallback(() => {
    if (!current()) return;
    const request = Symbol();
    latest.current = request;
    getAiReadiness()
      .then(response => {
        if (!current() || latest.current !== request) return;
        if (response.code === 200 && isAiReadiness(response.data)) {
          setReadiness(response.data);
          setReadinessError(false);
        } else {
          setReadinessError(true);
        }
      })
      .catch(() => { if (current() && latest.current === request) setReadinessError(true); });
  }, [current]);

  useEffect(() => {
    loadReadiness();
    const refresh = () => loadReadiness();
    window.addEventListener(AI_READINESS_CHANGED_EVENT, refresh);
    return () => window.removeEventListener(AI_READINESS_CHANGED_EVENT, refresh);
  }, [loadReadiness]);

  const toggle = async (next: boolean) => {
    if (!current() || saving || loading || enabled === null) return;
    setSaving(true);
    const previous = enabled;
    setEnabled(next);
    try {
      const response = await saveAiConfig({ enabled: next });
      if (!current()) return;
      if (response.code !== 200) {
        setEnabled(previous);
        message.error(response.message || t('aiConfig.saveError'));
        return;
      }
      message.success(next ? t('aiConfig.providerEnabled') : t('aiConfig.providerDisabled'));
      notifyAiReadinessChanged();
    } catch {
      if (!current()) return;
      setEnabled(previous);
      message.error(t('aiConfig.saveError'));
    } finally {
      if (current()) setSaving(false);
    }
  };

  const chatUnavailable = enabled === true && readiness !== null && !readiness.chatReady;

  return <div>
    <Typography.Title level={4} className="settings-page-title">{t('aiConfig.title')}<HelpTip text={t('aiConfig.pageHint')} /></Typography.Title>
    {loadError && <Alert
      type="error"
      showIcon
      style={{ marginBottom: 16 }}
      title={t('aiConfig.fetchError')}
      action={<Button onClick={loadConfig}>{t('common.retry')}</Button>}
    />}
    <Card size="small" style={{ marginBottom: 16 }} data-setting-key="ai.enabled">
      <Space size="middle" wrap>
        <Typography.Text strong>{t('aiConfig.enableAi')}</Typography.Text>
        <Switch
          checked={enabled === true}
          loading={saving || loading}
          disabled={enabled === null || loadError}
          onChange={value => void toggle(value)}
          aria-label={t('aiConfig.enableAi')}
        />
        {enabled !== null && (enabled
          ? <Tag color="green">{t('aiConfig.providerEnabled')}</Tag>
          : <Tag>{t('aiConfig.providerDisabled')}</Tag>)}
        <Typography.Text type="secondary">{t('aiConfig.masterSwitchHint')}</Typography.Text>
      </Space>
      {enabled === false && <Alert
        style={{ marginTop: 12 }}
        type="warning"
        showIcon
        title={t('aiConfig.masterSwitchHint')}
      />}
    </Card>
    {enabled === true && readinessError && <Alert
      style={{ marginBottom: 16 }}
      type="info"
      showIcon
      title={t('aiConfig.connections.readinessUnavailable')}
      action={<Button onClick={loadReadiness}>{t('common.retry')}</Button>}
    />}
    {enabled === true && !loadError && !readinessError && chatUnavailable && <Alert
      style={{ marginBottom: 16 }}
      type="warning"
      showIcon
      title={t('aiConfig.connections.chatUnavailableTitle')}
      description={readinessError
        ? t('aiConfig.connections.readinessUnavailable')
        : t('aiConfig.connections.chatUnavailableDescription')}
    />}
    <BuiltInPromptCatalog />
    <ProviderConnections highlightKey={highlightKey} />
  </div>;
}
