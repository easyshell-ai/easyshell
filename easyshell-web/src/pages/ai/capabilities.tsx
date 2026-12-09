import { Alert, Card, Space, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { useAiReadiness } from '../../hooks/useAiReadiness';
import { KNOWLEDGE_EXPERIENCE_PATH } from '../../router/paths';

const sections = [
  { key: 'hosts', items: ['listHosts', 'filterHosts', 'hostTags'] },
  { key: 'clusters', items: ['listClusters', 'clusterDetail', 'clusterMembers', 'clusterLifecycle'] },
  { key: 'execution', items: ['tasks', 'scripts', 'riskConfirm'] },
  { key: 'monitoring', items: ['metrics', 'scheduledInspections'] },
  { key: 'operations', items: ['hostProvisioning', 'sshKey', 'audit', 'notifications'] },
  { key: 'assistant', items: ['knowledge', 'web', 'dataTools', 'workflows'] },
];

const resources = [
  { label: 'knowledge.sectionExperience', hint: 'aiCapabilities.experienceAvailability', to: KNOWLEDGE_EXPERIENCE_PATH },
  { label: 'knowledge.sectionSkills', hint: 'aiCapabilities.skillAvailability', to: '/knowledge?section=skills' },
  { label: 'MCP', hint: 'aiCapabilities.mcpAvailability', to: '/knowledge?section=mcp' },
];

export default function AiCapabilities() {
  const { t } = useTranslation();
  const { readiness, loading, error } = useAiReadiness();
  return <div style={{ maxWidth: 920, margin: '0 auto', padding: 24 }}>
    <Typography.Title level={2}>{t('aiCapabilities.title')}</Typography.Title>
    <Typography.Paragraph type="secondary">{t('aiCapabilities.intro')}</Typography.Paragraph>
    <Space orientation="vertical" size="middle" style={{ width: '100%' }}>
      {!loading && (error || !readiness ? (
        <Alert type="warning" showIcon title={t('aiCapabilities.readinessUnknown')} />
      ) : !readiness.aiEnabled || !readiness.chatReady ? (
        <Alert type="warning" showIcon title={t(readiness.aiEnabled ? 'workspace.aiNotConfiguredDescription' : 'workspace.aiDisabledDescription')} />
      ) : null)}
      <Alert type="info" showIcon title={t('aiCapabilities.availabilityNote')} description={t('aiCapabilities.modeNote')} />
      {sections.map(section => <Card key={section.key} size="small" title={t(`aiCapabilities.modules.${section.key}.title`)}>
        <Space wrap>{section.items.map(item => <Tag key={item} color={item === 'clusterMembers' || item === 'clusterLifecycle' ? 'warning' : 'blue'}>{t(`aiCapabilities.items.${item}`)}</Tag>)}</Space>
        <Typography.Paragraph type="secondary" style={{ marginTop: 10, marginBottom: 0 }}>{t(`aiCapabilities.modules.${section.key}.desc`)}</Typography.Paragraph>
      </Card>)}
      <Card size="small" title={t('knowledge.title')}>
        <Space orientation="vertical">
          {resources.map(resource => <div key={resource.to}>
            <Link to={resource.to}>{resource.label === 'MCP' ? 'MCP' : t(resource.label)}</Link>
            <Typography.Paragraph type="secondary" style={{ marginBottom: 0 }}>{t(resource.hint)}</Typography.Paragraph>
          </div>)}
        </Space>
      </Card>
    </Space>
    <Typography.Paragraph type="secondary" style={{ marginTop: 16 }}>{t('aiCapabilities.scopeNote')}</Typography.Paragraph>
  </div>;
}
