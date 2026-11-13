import { Button, Card, Space, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import type { ClusterVO } from '../../types';

export default function ClusterCard({ cluster, onOpen, onEdit }: { cluster: ClusterVO; onOpen: () => void; onEdit: () => void }) {
  const { t } = useTranslation();
  return <Card title={<Button type="link" onClick={onOpen} style={{ padding: 0, whiteSpace: 'normal', height: 'auto', textAlign: 'start' }}>{cluster.name}</Button>}>
    <Typography.Paragraph type="secondary">{cluster.description || t('cluster.noDescription')}</Typography.Paragraph>
    <Typography.Paragraph>{t('cluster.memberCount', { count: cluster.agentCount })}</Typography.Paragraph>
    <Space wrap><Button onClick={onOpen}>{t('cluster.manage')}</Button><Button onClick={onEdit}>{t('common.edit')}</Button></Space>
  </Card>;
}
