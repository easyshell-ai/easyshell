import { useState } from 'react';
import { Alert, Button, Card, Empty, Segmented, Space, Spin, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import dayjs, { type Dayjs } from 'dayjs';
import { listOpsExperiences, type OpsExperience, type OpsExperienceScope } from '../../api/aiOps';
import type { ExperienceFacts } from '../../api/knowledge';
import { useOpsResource } from '../../hooks/useOpsResource';
import { opsIncidentPath } from '../../router/paths';
import { maskChatSecrets } from '../../utils/chatDisplay';
import OpsScriptVersion from '../ai/OpsScriptVersion';
import { useDocumentLabels } from './documentTools';
import ExperienceDetails from './ExperienceDetails';

const scopes: OpsExperienceScope[] = ['HOST', 'CLUSTER', 'GENERAL'];
type Experience = OpsExperience & Pick<ExperienceFacts,
  'createdAt' | 'verifiedAt' | 'operatedBy' | 'invalidationReason' | 'generation' | 'receiptAt' | 'sampleRunIds'>;

export default function OpsExperiencePanel({ date }: { date?: Dayjs | null }) {
  const { t } = useTranslation();
  const labels = useDocumentLabels();
  const { data, loading, error, reload } = useOpsResource(listOpsExperiences);
  const [scope, setScope] = useState<OpsExperienceScope>('HOST');
  const items = data?.filter((item: Experience) =>
    item.scope === scope && (!date || (item.createdAt && dayjs(item.createdAt).isSame(date, 'day'))));
  return <Space className="knowledge-repairs" orientation="vertical" size={12} style={{ width: '100%' }}>
    <Space wrap>
      <Segmented aria-label={t('aiOps.experience')} value={scope} onChange={setScope}
        options={scopes.map(value => ({ value, label: t(`aiOps.scope.${value}`) }))} />
      <Button size="small" onClick={reload}>{t('common.refresh')}</Button>
    </Space>
    <Typography.Text type="secondary">{t('aiOps.experienceHint')}</Typography.Text>
    {error && <Alert type="error" showIcon title={t('aiOps.experienceUnavailable')} />}
    {loading && <Spin />}
    {!error && !loading && items?.length === 0 && <Empty image={Empty.PRESENTED_IMAGE_SIMPLE}
      description={date ? labels.filtered : t('aiOps.noExperience')} />}
    {items?.map(item => <Card size="small" key={item.id} title={maskChatSecrets(item.title)}>
      <Space orientation="vertical" size={8}>
        <ExperienceDetails facts={{ ...item, experienceKind: 'repair', repairStatus: 'VERIFIED', verification: 'ORIGINAL_HOST_ONLY',
          hostId: item.hostId ?? undefined, recommendationScopes: [item.scope], scriptVersion: undefined }} />
        {item.summary && <Typography.Paragraph>{maskChatSecrets(item.summary)}</Typography.Paragraph>}
        {item.cause && <Typography.Text>{t('aiOps.cause')}: {maskChatSecrets(item.cause)}</Typography.Text>}
        {item.conditions && <details className="ops-raw">
          <summary>{t('aiOps.conditions')}</summary>
          <pre>{maskChatSecrets(item.conditions)}</pre>
        </details>}
        <Space wrap>
          {item.clusterId != null && <Tag>{t('aiOps.clusterRef', { id: item.clusterId })}</Tag>}
          {item.scriptVersion != null && <span>{labels.historical} · <OpsScriptVersion version={item.scriptVersion} /></span>}
          {item.scriptId != null && <span>{labels.current} · <Link to={`/script/edit/${encodeURIComponent(item.scriptId)}`}>{t('aiOps.libraryScript')}</Link></span>}
          {item.incidentId != null && Number.isSafeInteger(item.incidentId) && item.incidentId > 0 &&
            <Link to={opsIncidentPath(item.incidentId)}>{t('aiOps.incidentTitle', { id: item.incidentId })}</Link>}
        </Space>
      </Space>
    </Card>)}
  </Space>;
}
