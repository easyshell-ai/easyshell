import { Button, Card, Space, Typography, theme, Popconfirm } from 'antd';
import { ClusterOutlined, TeamOutlined, DeleteOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { ClusterVO } from '../../types';

export default function ClusterCard({ cluster, onOpen, onEdit, onDelete }: { cluster: ClusterVO; onOpen: () => void; onEdit: () => void; onDelete: () => void }) {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  return <Card style={{ height: '100%', borderRadius: 12 }} styles={{ body: { padding: 24 } }}>
    <div style={{ display: 'flex', gap: 12, alignItems: 'center', marginBottom: 16 }}>
      <ClusterOutlined style={{ color: token.colorPrimary, background: token.colorFillTertiary, padding: 12, borderRadius: 8, fontSize: 20 }} />
      <Button type="link" onClick={onOpen} style={{ padding: 0, whiteSpace: 'normal', height: 'auto', textAlign: 'start', fontSize: 18, fontWeight: 600, overflowWrap: 'anywhere' }}>{cluster.name}</Button>
    </div>
    <Typography.Paragraph type="secondary" style={{ minHeight: 44 }}>{cluster.description || t('cluster.noDescription')}</Typography.Paragraph>
    <Typography.Paragraph style={{ padding: '16px 0', borderTop: `1px solid ${token.colorBorderSecondary}` }}><TeamOutlined style={{ marginRight: 8, color: token.colorTextSecondary }} />{t('cluster.memberCount', { count: cluster.agentCount })}</Typography.Paragraph>
    <Space wrap><Button onClick={onOpen}>{t('cluster.manage')}</Button><Button onClick={onEdit}>{t('common.edit')}</Button><Popconfirm title={t('cluster.confirmDelete')} onConfirm={onDelete} okText={t('common.confirm')} cancelText={t('common.cancel')}><Button danger type="text" icon={<DeleteOutlined />} aria-label={t('common.delete')} /></Popconfirm></Space>
  </Card>;
}
