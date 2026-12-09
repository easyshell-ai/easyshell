import { Button, Card, Dropdown, Modal, Typography } from 'antd';
import {
  ClusterOutlined,
  ThunderboltOutlined,
  ClockCircleOutlined,
  MoreOutlined,
  TeamOutlined,
  EditOutlined,
  DeleteOutlined,
  EyeOutlined,
  PlusOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { ClusterVO } from '../../types';
import { RuleStatusBadge, RuleTypeBadge } from './RuleIndicators';
import { formatRuleTime } from './rulePresentation';
import { ClusterConnections } from './ClusterConnection';
import { MiniBars } from '../../components/common/MiniCharts';

export default function ClusterCard({
  cluster,
  onOpen,
  onAddHosts,
  onEdit,
  onDelete,
}: {
  cluster: ClusterVO;
  onOpen: () => void;
  onAddHosts: () => void;
  onEdit: () => void;
  onDelete: () => void;
}) {
  const { t, i18n } = useTranslation();
  const rule = cluster.ruleSummary?.type === 'RULE' ? cluster.ruleSummary : null;
  const addLabel = t(rule ? 'ruleCluster.pin' : 'cluster.detail.addHosts');
  const hasResources = !!cluster.onlineAgentCount;

  return (
    <Card
      className="cluster-card"
      hoverable
      styles={{ body: { padding: 20, display: 'flex', flexDirection: 'column', gap: 16, height: '100%' } }}
      onClick={onOpen}
    >
      <div className="cluster-card-top">
        <div className="cluster-card-identity">
          <span className={`cluster-card-icon${rule ? ' cluster-card-icon--rule' : ''}`} aria-hidden>
            {rule ? <ThunderboltOutlined /> : <ClusterOutlined />}
          </span>
          <div className="cluster-card-text">
            <Button
              type="text"
              className="cluster-card-name"
              title={cluster.name}
              onClick={event => {
                event.stopPropagation();
                onOpen();
              }}
            >
              {cluster.name}
            </Button>
            <div className="cluster-card-badges">
              <RuleTypeBadge rule={!!rule} />
              {rule && <RuleStatusBadge status={rule.status} />}
            </div>
          </div>
        </div>
        <Dropdown
          trigger={['click']}
          menu={{
            items: [
              { key: 'detail', icon: <EyeOutlined />, label: t('cluster.viewDetail') },
              { key: 'addHosts', icon: <PlusOutlined />, label: addLabel },
              { key: 'edit', icon: <EditOutlined />, label: t('cluster.edit') },
              { type: 'divider' as const },
              { key: 'delete', danger: true, icon: <DeleteOutlined />, label: t('common.delete') },
            ],
            onClick: ({ key, domEvent }) => {
              domEvent.stopPropagation();
              if (key === 'detail') onOpen();
              if (key === 'addHosts') onAddHosts();
              if (key === 'edit') onEdit();
              if (key === 'delete') {
                Modal.confirm({
                  title: t('cluster.confirmDelete'),
                  okText: t('common.confirm'),
                  cancelText: t('common.cancel'),
                  okButtonProps: { danger: true },
                  onOk: onDelete,
                });
              }
            },
          }}
        >
          <Button
            type="text"
            size="small"
            icon={<MoreOutlined />}
            aria-label={t('common.actions')}
            onClick={event => event.stopPropagation()}
          />
        </Dropdown>
      </div>

      {cluster.description && (
        <Typography.Paragraph type="secondary" ellipsis={{ rows: 2 }} className="cluster-card-desc">
          {cluster.description}
        </Typography.Paragraph>
      )}

      {(cluster.agentCount > 0 || !!rule?.nextRefreshAt) && (
        <div className="cluster-card-body-metrics">
          <ClusterConnections total={cluster.agentCount} online={cluster.onlineAgentCount} />
          {hasResources && (
            <MiniBars
              compact
              items={[
                { key: 'cpu', label: 'CPU', value: cluster.avgCpuUsage, color: 'var(--es-color-primary)' },
                { key: 'mem', label: t('host.memory'), value: cluster.avgMemUsage, color: 'var(--es-color-primary)' },
                { key: 'disk', label: t('host.disk'), value: cluster.avgDiskUsage, color: 'var(--es-color-primary)' },
              ]}
            />
          )}
          {rule?.nextRefreshAt && (
            <div className="cluster-card-schedule-line">
              <ClockCircleOutlined aria-hidden />
              <span>
                {t('ruleCluster.nextRefresh')} · {formatRuleTime(rule.nextRefreshAt, i18n.language, rule.schedule?.zone)}
              </span>
            </div>
          )}
        </div>
      )}

      <div className="cluster-card-footer">
        <span className="cluster-card-member-pill">
          <TeamOutlined />
          <span>{t('cluster.memberCount', { count: cluster.agentCount })}</span>
        </span>
        <div className="cluster-card-actions">
          <Button
            size="small"
            icon={<PlusOutlined />}
            onClick={event => {
              event.stopPropagation();
              onAddHosts();
            }}
          >
            {addLabel}
          </Button>
          <Button
            size="small"
            type="primary"
            icon={<EyeOutlined />}
            onClick={event => {
              event.stopPropagation();
              onOpen();
            }}
          >
            {t('cluster.viewDetail')}
          </Button>
        </div>
      </div>
    </Card>
  );
}
