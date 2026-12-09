import { Button, Card, Dropdown, Typography } from 'antd';
import {
  ClockCircleOutlined,
  MoreOutlined,
  TeamOutlined,
  EditOutlined,
  DeleteOutlined,
  PlusOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import type { ReactNode } from 'react';
import type { ClusterVO } from '../../types';
import { RuleStatusBadge, RuleTypeBadge } from './RuleIndicators';
import { formatRuleTime } from './rulePresentation';
import { ClusterConnections } from './ClusterConnection';
import { MiniBars } from '../../components/common/MiniCharts';
import { AssetAppearanceGlyph } from '../../components/common/AssetAppearance';

export default function ClusterCard({
  cluster,
  selection,
  deleteDisabled,
  onAddHosts,
  onEdit,
  onDelete,
}: {
  cluster: ClusterVO;
  selection?: ReactNode;
  deleteDisabled?: boolean;
  onAddHosts: () => void;
  onEdit: () => void;
  onDelete: () => void;
}) {
  const { t, i18n } = useTranslation();
  const rule = cluster.ruleSummary?.type === 'RULE' ? cluster.ruleSummary : null;
  const addLabel = t(rule ? 'ruleCluster.pin' : 'cluster.detail.addHosts');
  const hasResources = [cluster.avgCpuUsage, cluster.avgMemUsage, cluster.avgDiskUsage].some(value => value != null);

  return (
    <Card
      className="cluster-card"
      styles={{ body: { padding: 20, display: 'flex', flexDirection: 'column', gap: 16, height: '100%' } }}
    >
      <div className="cluster-card-top">
        <div className="cluster-card-identity">
          {selection}
          <AssetAppearanceGlyph kind={rule ? 'ruleCluster' : 'cluster'} appearance={cluster.appearance} size={38} />
          <div className="cluster-card-text">
            <Link className="cluster-card-name" title={cluster.name} to={`/cluster/${cluster.id}`}>{cluster.name}</Link>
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
              { key: 'edit', icon: <EditOutlined aria-hidden />, label: t('cluster.edit') },
              { type: 'divider' as const },
              { key: 'delete', danger: true, disabled: deleteDisabled, icon: <DeleteOutlined aria-hidden />, label: t('inventoryAudit.clusterDelete') },
            ],
            onClick: ({ key }) => {
              if (key === 'edit') onEdit();
              if (key === 'delete') onDelete();
            },
          }}
        >
          <Button
            type="text"
            size="small"
            icon={<MoreOutlined />}
            aria-label={`${t('common.actions')} · ${cluster.name}`}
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
          {hasResources && <div>
            <span className="inventory-context">{t('inventoryAudit.onlineAverage')}</span>
            <MiniBars
              compact
              items={[
                { key: 'cpu', label: 'CPU', value: cluster.avgCpuUsage, color: 'var(--es-color-primary)' },
                { key: 'mem', label: t('host.memory'), value: cluster.avgMemUsage, color: 'var(--es-color-primary)' },
                { key: 'disk', label: t('host.disk'), value: cluster.avgDiskUsage, color: 'var(--es-color-primary)' },
              ]}
            />
          </div>}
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
            onClick={onAddHosts}
          >
            {addLabel}
          </Button>
        </div>
      </div>
    </Card>
  );
}
