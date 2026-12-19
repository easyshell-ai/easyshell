import { useCallback } from 'react';
import { useOpsResource } from '../../../hooks/useOpsResource';
import { Alert, Button, Card, Empty, Space, Table, Tooltip, Typography } from 'antd';
import { HistoryOutlined, ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import type { ColumnsType } from 'antd/es/table';
import type { HostAction } from '../../../types';
import { listHostActions } from '../../../api/agentLifecycle';
import LifecycleStatusTag from './LifecycleStatusTag';
import { visibleError } from '../../../i18n/visibleError';
import { useListTools } from '../../../components/common/useListTools';

interface Props {
  agentId: string;
}

export default function HostRecentActions({ agentId }: Props) {
  const { t } = useTranslation();
  const read = useCallback(() => listHostActions(agentId, 20), [agentId]);
  const { data, loading, error, reload: load } = useOpsResource(read, 10000);
  const actions = (data ?? []).filter(action => action.agentId === agentId);
  const tools = useListTools(actions, [
    { key: 'action', label: t('hostLifecycle.hostAction.action'), value: row => t(`hostLifecycle.actionNames.${row.action}`) },
    { key: 'status', label: t('hostLifecycle.common.status'), value: row => t(`hostLifecycle.status.${row.status}`) },
    { key: 'createdAt', label: t('hostLifecycle.hostAction.createdAt'), value: row => row.createdAt, date: true },
    { key: 'completedAt', label: t('hostLifecycle.hostAction.completedAt'), value: row => row.completedAt, date: true },
    { key: 'error', label: t('hostLifecycle.hostAction.error'), value: row => row.error ? visibleError(t, row.error, t('common.operationFailed')) : '' },
  ]);

  const columns: ColumnsType<HostAction> = [
    {
      title: t('hostLifecycle.hostAction.action'),
      dataIndex: 'action',
      key: 'action',
      render: (value: HostAction['action']) => t(`hostLifecycle.actionNames.${value}`),
    },
    {
      title: t('hostLifecycle.common.status'),
      dataIndex: 'status',
      key: 'status',
      render: (_value: string, record) => <Tooltip title={record.status === 'UNKNOWN' ? t('hostLifecycle.hostAction.unknownHint') : undefined}>
        <span><LifecycleStatusTag status={record.status} /></span>
      </Tooltip>,
    },
    {
      title: t('hostLifecycle.hostAction.createdAt'),
      dataIndex: 'createdAt',
      key: 'createdAt',
      render: (value: string) => value ? dayjs(value).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
    {
      title: t('hostLifecycle.hostAction.completedAt'),
      dataIndex: 'completedAt',
      key: 'completedAt',
      render: (value: string | null | undefined) => value ? dayjs(value).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
    {
      title: t('hostLifecycle.hostAction.error'),
      dataIndex: 'error',
      key: 'error',
      ellipsis: true,
      render: (value: string | null | undefined, record) => {
        const fallback = record.status === 'UNKNOWN' ? t('hostLifecycle.hostAction.neverRetry') : '-';
        return value ? visibleError(t, value, t('common.operationFailed')) : fallback;
      },
    },
  ];

  const hasUnknown = actions.some(action => action.status === 'UNKNOWN');

  return <Card
    size="small"
    title={<span style={{ color: 'inherit' }}><HistoryOutlined style={{ marginRight: 8 }} />{t('hostLifecycle.hostAction.recentTitle')}</span>}
    extra={<Button type="text" icon={<ReloadOutlined />} loading={loading} onClick={() => void load()} aria-label={t('hostLifecycle.hostAction.refresh')} />}
  >
    {error && <Alert type="warning" showIcon title={t('hostLifecycle.hostAction.recentFailed')} action={<Button size="small" onClick={() => void load()}>{t('hostLifecycle.common.retry')}</Button>} style={{ marginBottom: 12 }} />}
    {hasUnknown && <Alert type="warning" showIcon title={t('hostLifecycle.hostAction.neverRetry')} description={t('hostLifecycle.hostAction.unknownHint')} style={{ marginBottom: 12 }} />}
    {actions.length > 0 && tools.toolbar}
    {actions.length === 0 && !error && !loading
      ? <Empty description={t('hostLifecycle.hostAction.recentEmpty')} style={{ padding: '12px 0' }} />
      : <Table<HostAction>
        rowKey="id"
        size="small"
        loading={loading}
        dataSource={tools.rows}
        columns={columns.map(item => ({ ...item, ...tools.column(String(item.key)) }))}
        pagination={false}
        scroll={{ x: 720 }}
        locale={{ emptyText: <Typography.Text type="secondary">{t('hostLifecycle.hostAction.recentEmpty')}</Typography.Text> }}
      />}
    <Space size={4} style={{ marginTop: 8 }}>
      <Typography.Text type="secondary" style={{ fontSize: 12 }}>{t('hostLifecycle.hostAction.statusHint')}</Typography.Text>
    </Space>
  </Card>;
}
