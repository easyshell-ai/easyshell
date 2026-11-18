import { Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import ProviderConnections from './ProviderConnections';

/** Normal settings entry for AI providers. Legacy fixed slots live only on the old route. */
export default function AiProviderSettings({ highlightKey }: { highlightKey?: string }) {
  const { t } = useTranslation();
  return <div>
    <Typography.Title level={4}>{t('aiConfig.title')}</Typography.Title>
    <Typography.Paragraph type="secondary">
      {t('aiConfig.pageHint', {
        defaultValue: '以连接实例管理供应商：同一协议可以添加多个地址和凭据；模型同步后选择默认聊天或 Embedding 模型。旧版固定供应商页面仅保留为兼容入口。',
      })}
    </Typography.Paragraph>
    <ProviderConnections highlightKey={highlightKey} />
  </div>;
}
