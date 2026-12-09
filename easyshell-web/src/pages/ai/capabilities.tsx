import { Alert, Card, Space, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { useAiReadiness } from '../../hooks/useAiReadiness';
import { KNOWLEDGE_EXPERIENCE_PATH } from '../../router/paths';
import { ruleEditorPath } from '../cluster/officialRuleTemplates';
import HelpTip from '../../components/common/HelpTip';

const sections = [
  { key: 'hosts', items: ['listHosts', 'filterHosts', 'hostTags'],
    inventory: ['softwareProbe'], detail: 'tagScope', link: ['/host', 'openHosts'] },
  { key: 'operations', items: ['audit', 'notifications'],
    inventory: ['addHost', 'provisionStatus', 'takeover', 'removeHost'], detail: 'provision' },
  { key: 'clusters', items: ['listClusters', 'clusterDetail', 'clusterMembers', 'clusterLifecycle'],
    inventory: ['ruleRead', 'ruleWrite'], detail: 'ruleScope', link: [ruleEditorPath, 'openRuleEditor'] },
  { key: 'execution', items: ['tasks', 'scripts'], inventory: ['shellExecution', 'scopedTaskOutput'] },
  { key: 'monitoring', items: ['metrics', 'scheduledInspections'] },
  { key: 'assistant', items: ['knowledge', 'web', 'dataTools', 'workflows'], inventory: ['timeAndEncoding'] },
  { key: 'security', title: 'securityTitle', items: [],
    inventory: ['securityFindings', 'securityInvestigation', 'securityFindingScripts'], detail: 'securityScope' },
  { key: 'collaboration', title: 'collaborationTitle', items: [],
    inventory: ['delegateAndAsk', 'projectNotes', 'sessionTodos'], detail: 'collaborationScope' },
];

const confirmed = new Set(['addHost', 'takeover', 'removeHost', 'ruleWrite']);

const resources = [
  { label: 'knowledge.sectionExperience', hint: 'aiCapabilities.experienceAvailability', to: KNOWLEDGE_EXPERIENCE_PATH },
  { label: 'knowledge.sectionSkills', hint: 'aiCapabilities.skillAvailability', to: '/knowledge?section=skills' },
  { label: 'MCP', hint: 'aiInventoryCapabilities.remoteMcpScope', to: '/knowledge?section=mcp' },
];

export default function AiCapabilities() {
  const { t } = useTranslation();
  const { readiness, loading, error } = useAiReadiness();
  const scopeNote = 'aiInventoryCapabilities.planScope';
  const confirmation = 'aiInventoryCapabilities.approval';
  return <div style={{ maxWidth: 920, margin: '0 auto', padding: 24 }}>
    <Typography.Title level={2}>{t('aiCapabilities.title')}
      <HelpTip ariaLabel={t('aiCapabilities.title')} title={
        <Space orientation="vertical" size={6}>
          {t('aiCapabilities.availabilityNote')}
          {t('aiCapabilities.modeNote')}
          {t(scopeNote)}
        </Space>
      } />
    </Typography.Title>
    <Space orientation="vertical" size="middle" style={{ width: '100%' }}>
      {!loading && (error || !readiness ? (
        <Alert type="warning" showIcon title={t('aiCapabilities.readinessUnknown')} />
      ) : !readiness.aiEnabled || !readiness.chatReady ? (
        <Alert type="warning" showIcon title={t(readiness.aiEnabled ? 'workspace.aiNotConfiguredDescription' : 'workspace.aiDisabledDescription')} />
      ) : null)}
      {sections.map(section => {
        const title = t(section.title ? `aiInventoryCapabilities.${section.title}` : `aiCapabilities.modules.${section.key}.title`);
        return <Card key={section.key} size="small" title={<>
          {title}
          <HelpTip popoverTitle={title} title={<Space orientation="vertical" size={6} style={{ maxWidth: 340 }}>
            {!section.title && section.key !== 'operations' && t(`aiCapabilities.modules.${section.key}.desc`)}
            {section.detail && t(`aiInventoryCapabilities.${section.detail}`)}
          </Space>} />
        </>}>
          <Space wrap>
            {section.items.map(item => <Tag key={item} color={item === 'clusterMembers' || item === 'clusterLifecycle' ? 'warning' : 'blue'}>{t(`aiCapabilities.items.${item}`)}</Tag>)}
            {section.inventory?.map(item => <Tag key={item} color={confirmed.has(item) ? 'warning' : 'blue'}>
              {t(`aiInventoryCapabilities.${item}`)}{confirmed.has(item) && ` · ${t(confirmation)}`}
            </Tag>)}
          </Space>
          {section.link && <Link to={section.link[0]}>{t(`aiInventoryCapabilities.${section.link[1]}`)}</Link>}
        </Card>;
      })}
      <Card size="small" title={t('knowledge.title')}>
        <Space wrap size="middle">
          {resources.map(resource => <div key={resource.to}>
            <Link to={resource.to}>{resource.label === 'MCP' ? 'MCP' : t(resource.label)}</Link>
            <HelpTip title={<Space orientation="vertical" size={6}>
              {t(resource.hint)}
              {resource.to === KNOWLEDGE_EXPERIENCE_PATH && t('knowledge.pinInChatGuide')}
            </Space>} />
          </div>)}
        </Space>
      </Card>
    </Space>
  </div>;
}
