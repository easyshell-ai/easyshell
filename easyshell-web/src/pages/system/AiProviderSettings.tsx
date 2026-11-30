import { useEffect, useState } from 'react';
import { Alert, Card, Space, Switch, Tag, Typography, message } from 'antd';
import HelpTip from '../../components/HelpTip';
import { useTranslation } from 'react-i18next';
import { getAiConfig, saveAiConfig } from '../../api/ai';
import ProviderConnections from './ProviderConnections';

/** Normal settings entry for AI providers. Legacy fixed slots live only on the old route. */
export default function AiProviderSettings({ highlightKey }: { highlightKey?: string }) {
  const { t } = useTranslation();
  const [enabled, setEnabled] = useState<boolean | null>(null);
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    let active = true;
    getAiConfig()
      .then(response => {
        if (!active) return;
        if (response.code === 200 && response.data) setEnabled(Boolean(response.data.enabled));
        else setEnabled(null);
      })
      .catch(() => { if (active) setEnabled(null); });
    return () => { active = false; };
  }, []);

  const toggle = async (next: boolean) => {
    setSaving(true);
    const previous = enabled;
    setEnabled(next);
    try {
      const response = await saveAiConfig({ enabled: next });
      if (response.code !== 200) {
        setEnabled(previous);
        message.error(response.message || t('aiConfig.saveError'));
        return;
      }
      message.success(next ? t('aiConfig.providerEnabled') : t('aiConfig.providerDisabled'));
    } catch {
      setEnabled(previous);
      message.error(t('aiConfig.saveError'));
    } finally {
      setSaving(false);
    }
  };

  return <div>
    <Typography.Title level={4} className="settings-page-title">{t('aiConfig.title')}<HelpTip text={t('aiConfig.pageHint')} /></Typography.Title>
    <Card size="small" style={{ marginBottom: 16 }} data-setting-key="ai.enabled">
      <Space size="middle" wrap>
        <Typography.Text strong>{t('aiConfig.enableAi')}</Typography.Text>
        <Switch
          checked={enabled === true}
          loading={saving}
          disabled={enabled === null}
          onChange={value => void toggle(value)}
          aria-label={t('aiConfig.enableAi')}
        />
        {enabled === true
          ? <Tag color="green">{t('aiConfig.providerEnabled')}</Tag>
          : <Tag>{t('aiConfig.providerDisabled')}</Tag>}
        <Typography.Text type="secondary">{t('aiConfig.masterSwitchHint')}</Typography.Text>
      </Space>
      {enabled === false && <Alert
        style={{ marginTop: 12 }}
        type="warning"
        showIcon
        message={t('aiConfig.masterSwitchHint')}
      />}
    </Card>
    <ProviderConnections highlightKey={highlightKey} />
  </div>;
}
