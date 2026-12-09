import { useCallback, useEffect, useState } from 'react';
import { Alert, Button, Card, Empty, Space, Table, Tooltip, Typography } from 'antd';
import { HistoryOutlined, ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import type { ColumnsType } from 'antd/es/table';
import type { HostAction } from '../../../types';
import { listHostActions } from '../../../api/agentLifecycle';
import LifecycleStatusTag from './LifecycleStatusTag';
import { visibleError } from '../../../i18n/visibleError';

interface Props {
  agentId: string;
  refreshKey?: number;
}

export default function HostRecentActions({ agentId, refreshKey = 0 }: Props) {
  const { t } = useTranslation();
  const [actions, setActions] = useState<HostAction[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(false);

  const load = useCallback(async () => {
    try {
      const response = await listHostActions(agentId, 20);
      if (response.code === 200) {
        setActions(response.data || []);
        setError(false);
      } else {
        setError(true);
      }
    } catch {
      setError(true);
    } finally {
      setLoading(false);
    }
  }, [agentId]);

  useEffect(() => {
    let active = true;
    const tick = () => { if (active) void load(); };
    tick();
    const timer = window.setInterval(tick, 10000);
    return () => { active = false; window.clearInterval(timer); };
  }, [load, refreshKey]);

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
    {actions.length === 0 && !error && !loading
      ? <Empty description={t('hostLifecycle.hostAction.recentEmpty')} style={{ padding: '12px 0' }} />
      : <Table<HostAction>
        rowKey="id"
        size="small"
        loading={loading}
        dataSource={actions}
        columns={columns}
        pagination={false}
        scroll={{ x: 720 }}
        locale={{ emptyText: <Typography.Text type="secondary">{t('hostLifecycle.hostAction.recentEmpty')}</Typography.Text> }}
      />}
    <Space size={4} style={{ marginTop: 8 }}>
      <Typography.Text type="secondary" style={{ fontSize: 12 }}>{t('hostLifecycle.hostAction.statusHint')}</Typography.Text>
    </Space>
  </Card>;
}
