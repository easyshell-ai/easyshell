import { Alert, Card, Space, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';

const sections = [
  { key: 'hosts', items: ['listHosts', 'filterHosts', 'hostTags'] },
  { key: 'clusters', items: ['listClusters', 'clusterDetail', 'clusterMembers', 'clusterLifecycle'] },
  { key: 'execution', items: ['tasks', 'scripts', 'riskConfirm'] },
  { key: 'monitoring', items: ['metrics', 'scheduledInspections'] },
  { key: 'operations', items: ['hostProvisioning', 'sshKey', 'audit', 'notifications'] },
  { key: 'assistant', items: ['knowledge', 'web', 'dataTools', 'workflows'] },
];

export default function AiCapabilities() {
  const { t } = useTranslation();
  return <div style={{ maxWidth: 920, margin: '0 auto', padding: 24 }}>
    <Typography.Title level={2}>{t('aiCapabilities.title', 'AI 能力清单')}</Typography.Title>
    <Typography.Paragraph type="secondary">{t('aiCapabilities.intro', '列出 AI 对话当前接入的平台能力。实际可用工具还会随对话模式和资源范围变化。')}</Typography.Paragraph>
    <Alert type="info" showIcon style={{ marginBottom: 16 }} message={t('aiCapabilities.modeNote', '只读能力可用于查询；写操作需通过确认卡核对目标、变更和风险后执行。Shell 执行仍使用独立的命令风险确认。')} />
    <Space direction="vertical" size="middle" style={{ width: '100%' }}>
      {sections.map(section => <Card key={section.key} size="small" title={t(`aiCapabilities.modules.${section.key}.title`)}>
        <Space wrap>{section.items.map(item => <Tag key={item} color={item === 'clusterMembers' || item === 'clusterLifecycle' ? 'warning' : 'blue'}>{t(`aiCapabilities.items.${item}`)}</Tag>)}</Space>
        <Typography.Paragraph type="secondary" style={{ marginTop: 10, marginBottom: 0 }}>{t(`aiCapabilities.modules.${section.key}.desc`)}</Typography.Paragraph>
      </Card>)}
    </Space>
    <Typography.Paragraph type="secondary" style={{ marginTop: 16 }}>{t('aiCapabilities.scopeNote', '资源绑定对话只提供绑定资源范围内的能力；Plan 模式限制为查询与准备，不执行变更。')}</Typography.Paragraph>
  </div>;
}
