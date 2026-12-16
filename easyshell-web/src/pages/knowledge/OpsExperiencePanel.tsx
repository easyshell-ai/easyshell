import { useState } from 'react';
import { Alert, Button, Card, Empty, Segmented, Space, Spin, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { listOpsExperiences, type OpsExperienceScope } from '../../api/aiOps';
import { useOpsResource } from '../../hooks/useOpsResource';
import { opsIncidentPath } from '../../router/paths';
import { maskChatSecrets } from '../../utils/chatDisplay';
import OpsScriptVersion from '../ai/OpsScriptVersion';

const scopes: OpsExperienceScope[] = ['HOST', 'CLUSTER', 'GENERAL'];

export default function OpsExperiencePanel() {
  const { t } = useTranslation();
  const { data, loading, error, reload } = useOpsResource(listOpsExperiences);
  const [scope, setScope] = useState<OpsExperienceScope>('HOST');
  const items = data?.filter(item => item.scope === scope);
  return <Space className="knowledge-repairs" orientation="vertical" size={12} style={{ width: '100%' }}>
    <Space wrap>
      <Segmented aria-label={t('aiOps.experience')} value={scope} onChange={setScope}
        options={scopes.map(value => ({ value, label: t(`aiOps.scope.${value}`) }))} />
      <Button size="small" onClick={reload}>{t('common.refresh')}</Button>
    </Space>
    <Typography.Text type="secondary">{t('aiOps.experienceHint')}</Typography.Text>
    {error && <Alert type="error" showIcon title={t('aiOps.experienceUnavailable')} />}
    {loading && <Spin />}
    {items?.length === 0 && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('aiOps.noExperience')} />}
    {items?.map(item => <Card size="small" key={item.id} title={maskChatSecrets(item.title)}>
      <Space orientation="vertical" size={8}>
        {item.summary && <Typography.Paragraph>{maskChatSecrets(item.summary)}</Typography.Paragraph>}
        {item.cause && <Typography.Text>{t('aiOps.cause')}: {maskChatSecrets(item.cause)}</Typography.Text>}
        {item.conditions && <details className="ops-raw">
          <summary>{t('aiOps.conditions')}</summary>
          <pre>{maskChatSecrets(item.conditions)}</pre>
        </details>}
        <Space wrap>
          {item.hostId && <Tag>{item.hostId}</Tag>}
          {item.clusterId != null && <Tag>{t('aiOps.clusterRef', { id: item.clusterId })}</Tag>}
          {item.scriptVersion != null && <OpsScriptVersion version={item.scriptVersion} />}
          {item.scriptId != null && <Link to={`/script/edit/${encodeURIComponent(item.scriptId)}`}>{t('aiOps.libraryScript')}</Link>}
          {item.incidentId != null && Number.isSafeInteger(item.incidentId) && item.incidentId > 0 &&
            <Link to={opsIncidentPath(item.incidentId)}>{t('aiOps.incidentTitle', { id: item.incidentId })}</Link>}
        </Space>
        {!!item.verifiedHostIds?.length && <Space wrap>
          <Typography.Text type="secondary">{t('aiOps.verifiedHosts')}</Typography.Text>
          {item.verifiedHostIds.map(id => <Tag key={id}>{id}</Tag>)}
        </Space>}
      </Space>
    </Card>)}
  </Space>;
}
