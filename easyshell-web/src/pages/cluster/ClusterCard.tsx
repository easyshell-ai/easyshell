import { Button, Card, Dropdown, Modal, Typography } from 'antd';
import { ClusterOutlined, MoreOutlined, TeamOutlined, EditOutlined, DeleteOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { MiniBars, MiniDonut } from '../../components/common/MiniCharts';
import type { ClusterVO } from '../../types';

export default function ClusterCard({ cluster, onOpen, onEdit, onDelete }: { cluster: ClusterVO; onOpen: () => void; onEdit: () => void; onDelete: () => void }) {
  const { t } = useTranslation();
  return <Card
    className="cluster-card"
    hoverable
    style={{ height: '100%', borderRadius: 12 }}
    styles={{ body: { padding: '18px 20px', display: 'flex', flexDirection: 'column', gap: 15, height: '100%' } }}
    onClick={onOpen}
    role="button"
    tabIndex={0}
    onKeyDown={event => { if (event.key === 'Enter' || event.key === ' ') { event.preventDefault(); onOpen(); } }}
  >
    <div className="cluster-card-top">
      <div className="cluster-card-identity">
        <span className="cluster-card-icon"><ClusterOutlined /></span>
        <div className="cluster-card-text">
          <Button type="text" className="cluster-card-name" onClick={event => { event.stopPropagation(); onOpen(); }}>{cluster.name}</Button>
          <Typography.Paragraph type="secondary" ellipsis={{ rows: 2 }} className="cluster-card-desc">
            {cluster.description || t('cluster.noDescription')}
          </Typography.Paragraph>
        </div>
      </div>
      <Dropdown
        trigger={['click']}
        menu={{
          items: [
            { key: 'edit', icon: <EditOutlined />, label: t('cluster.edit') },
            { key: 'delete', danger: true, icon: <DeleteOutlined />, label: t('common.delete') },
          ],
          onClick: ({ key, domEvent }) => {
            domEvent.stopPropagation();
            if (key === 'edit') onEdit();
            if (key === 'delete') Modal.confirm({
              title: t('cluster.confirmDelete'),
              okText: t('common.confirm'), cancelText: t('common.cancel'), okButtonProps: { danger: true },
              onOk: onDelete,
            });
          },
        }}
      >
        <Button type="text" size="small" icon={<MoreOutlined />} aria-label={t('common.actions')} onClick={event => event.stopPropagation()} />
      </Dropdown>
    </div>
    {cluster.agentCount > 0 && cluster.onlineAgentCount != null && (
      <div className="cluster-card-chart">
        <div className="cluster-card-ring">
          <MiniDonut
            percent={cluster.agentCount ? (cluster.onlineAgentCount / cluster.agentCount) * 100 : 0}
            label={`${cluster.onlineAgentCount}/${cluster.agentCount}`}
            size={54}
          />
          <span>{t('cluster.agent.online')}</span>
        </div>
        <MiniBars
          compact
          items={[
            { key: 'cpu', label: 'CPU', value: cluster.avgCpuUsage, color: 'var(--es-color-primary)' },
            { key: 'mem', label: t('host.memory'), value: cluster.avgMemUsage, color: 'var(--es-color-success)' },
            { key: 'disk', label: t('host.disk'), value: cluster.avgDiskUsage, color: 'var(--es-color-warning)' },
          ]}
        />
      </div>
    )}
    <div className="cluster-card-footer">
      <Button type="primary" icon={<TeamOutlined />} onClick={event => { event.stopPropagation(); onOpen(); }}>
        {t('cluster.memberCount', { count: cluster.agentCount })}
      </Button>
    </div>
  </Card>;
}
