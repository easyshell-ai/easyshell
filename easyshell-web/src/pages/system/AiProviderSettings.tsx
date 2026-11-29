import { Typography } from 'antd';
import HelpTip from '../../components/HelpTip';
import { useTranslation } from 'react-i18next';
import ProviderConnections from './ProviderConnections';

/** Normal settings entry for AI providers. Legacy fixed slots live only on the old route. */
export default function AiProviderSettings({ highlightKey }: { highlightKey?: string }) {
  const { t } = useTranslation();
  return <div>
    <Typography.Title level={4} className="settings-page-title">{t('aiConfig.title')}<HelpTip text={t('aiConfig.pageHint')} /></Typography.Title>
    <ProviderConnections highlightKey={highlightKey} />
  </div>;
}
