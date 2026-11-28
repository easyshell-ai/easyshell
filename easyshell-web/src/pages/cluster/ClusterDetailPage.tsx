import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Alert, Button, Card, Descriptions, Empty, Popconfirm, Space, Table, Tag, Typography, message,
} from 'antd';
import type { ColumnsType, TableRowSelection } from 'antd/es/table/interface';
import {
  ArrowLeftOutlined, ClusterOutlined, DeleteOutlined, EditOutlined, PlusOutlined, SettingOutlined, TeamOutlined,
} from '@ant-design/icons';
import { useNavigate, useParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import {
  deleteCluster, getClusterDetail, removeClusterAgent, removeClusterAgents,
} from '../../api/cluster';
import type { Agent, ClusterDetailVO, ClusterFieldValue, ClusterVO } from '../../types';
import PageShell from '../../layouts/PageShell';
import PageStats from '../../components/common/PageStats';
import { MiniBars, MiniDonut } from '../../components/common/MiniCharts';
import ClusterAddHostsModal from './ClusterAddHostsModal';
import ClusterFormModal from './ClusterFormModal';
import ClusterFieldsUpdateModal from './ClusterFieldsUpdateModal';
import './cluster.css';

function fieldValue(value: ClusterFieldValue | undefined) {
  if (value == null || value === '') return <Typography.Text type="secondary">-</Typography.Text>;
  if (Array.isArray(value)) {
    return value.length
      ? <Space wrap size={4}>{value.map(item => <Tag key={item}>{item}</Tag>)}</Space>
      : <Typography.Text type="secondary">-</Typography.Text>;
  }
  return value;
}

export default function ClusterDetailPage() {
  const { id } = useParams<{ id: string }>();
  const navigate = useNavigate();
  const { t } = useTranslation();
  const clusterId = Number(id);
  const [cluster, setCluster] = useState<ClusterDetailVO | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(false);
  const [selected, setSelected] = useState<string[]>([]);
  const [addMode, setAddMode] = useState<'single' | 'batch' | null>(null);
  const [fieldsOpen, setFieldsOpen] = useState(false);
  const [editOpen, setEditOpen] = useState(false);

  const load = useCallback(async () => {
    if (!Number.isInteger(clusterId) || clusterId <= 0) {
      setError(true);
      setLoading(false);
      return;
    }
    setLoading(true);
    setError(false);
    try {
      const response = await getClusterDetail(clusterId);
      if (response.code !== 200 || !response.data || response.data.id !== clusterId) throw new Error('detail');
      setCluster(response.data);
      setSelected(current => current.filter(idValue => response.data!.agents.some(agent => agent.id === idValue)));
    } catch {
      setError(true);
    } finally {
      setLoading(false);
    }
  }, [clusterId]);

  useEffect(() => { void load(); }, [load]);

  const agents = cluster?.agents ?? [];
  const online = agents.filter(agent => agent.status === 1);
  const average = (key: 'cpuUsage' | 'memUsage' | 'diskUsage') => {
    const values = online.map(agent => agent[key]).filter((value): value is number => typeof value === 'number' && Number.isFinite(value));
    return values.length ? Math.round(values.reduce((sum, value) => sum + value, 0) / values.length * 10) / 10 : null;
  };
  const stats = useMemo(() => ({
    total: agents.length,
    online: online.length,
    offline: agents.length - online.length,
    cpu: average('cpuUsage'),
    mem: average('memUsage'),
    disk: average('diskUsage'),
  }), [agents, online]);

  const removeOne = async (agent: Agent) => {
    try {
      const response = await removeClusterAgent(clusterId, agent.id);
      if (response.code !== 200) throw new Error(response.message || 'remove');
      message.success(t('cluster.detail.removedOne', { host: agent.hostname || agent.id }));
      await load();
    } catch {
      message.error(t('cluster.detail.removeFailed'));
    }
  };

  const removeSelected = async () => {
    if (!selected.length) return;
    try {
      const response = await removeClusterAgents(clusterId, selected);
      if (response.code !== 200) throw new Error(response.message || 'remove');
      message.success(t('cluster.detail.removedMany', { count: selected.length }));
      setSelected([]);
      await load();
    } catch {
      message.error(t('cluster.detail.removeFailed'));
    }
  };

  const deleteClusterNow = async () => {
    try {
      const response = await deleteCluster(clusterId);
      if (response.code !== 200) throw new Error(response.message || 'delete');
      message.success(t('common.deleteSuccess'));
      navigate('/cluster');
    } catch {
      message.error(t('common.deleteFailed'));
    }
  };

  const customColumns: ColumnsType<Agent> = (cluster?.customFields ?? []).map(field => ({
    title: field.label,
    key: `custom-${field.id}`,
    width: 150,
    render: (_, agent) => fieldValue(cluster?.memberFieldValues?.[agent.id]?.[String(field.id)]),
  }));

  const columns: ColumnsType<Agent> = [
    {
      title: t('cluster.agent.hostname'), dataIndex: 'hostname', key: 'hostname', width: 190,
      render: (hostname: string, agent) => <Button type="link" onClick={() => navigate(`/host/${agent.id}`)}>
        {hostname || agent.id}
      </Button>,
    },
    { title: t('cluster.agent.ip'), dataIndex: 'ip', key: 'ip', width: 145 },
    {
      title: t('cluster.agent.status'), dataIndex: 'status', key: 'status', width: 90,
      render: (status: number) => <Tag color={status === 1 ? 'green' : 'red'}>
        {status === 1 ? t('cluster.agent.online') : t('cluster.agent.offline')}
      </Tag>,
    },
    { title: t('cluster.detail.version'), dataIndex: 'agentVersion', key: 'agentVersion', width: 150, ellipsis: true },
    { title: t('cluster.agent.os'), dataIndex: 'os', key: 'os', width: 100 },
    {
      title: t('cluster.detail.resources'), key: 'resources', width: 230,
      render: (_, agent) => <MiniBars compact items={[
        { key: 'cpu', label: 'CPU', value: agent.cpuUsage, color: 'var(--es-color-primary)' },
        { key: 'mem', label: t('host.memory'), value: agent.memUsage, color: 'var(--es-color-success)' },
        { key: 'disk', label: t('host.disk'), value: agent.diskUsage, color: 'var(--es-color-warning)' },
      ]} />,
    },
    ...customColumns,
    {
      title: t('cluster.col.actions'), key: 'actions', width: 110, fixed: 'right',
      render: (_, agent) => <Popconfirm
        title={t('cluster.detail.confirmRemoveOne', { host: agent.hostname || agent.id })}
        onConfirm={() => void removeOne(agent)}
        okText={t('common.confirm')}
        cancelText={t('common.cancel')}
        okButtonProps={{ danger: true }}
      >
        <Button danger type="link" size="small" icon={<DeleteOutlined />}>{t('cluster.remove')}</Button>
      </Popconfirm>,
    },
  ];

  const rowSelection: TableRowSelection<Agent> = {
    selectedRowKeys: selected,
    onChange: keys => setSelected(keys.map(String)),
  };

  if (error) return <PageShell title={t('cluster.detail.title')} icon={<ClusterOutlined />}>
    <Alert type="error" showIcon title={t('cluster.detailLoadFailed')} action={<Button onClick={() => void load()}>{t('common.refresh')}</Button>} />
  </PageShell>;

  const editingCluster: ClusterVO | null = cluster ? {
    id: cluster.id,
    name: cluster.name,
    description: cluster.description,
    agentCount: cluster.agents.length,
    createdBy: cluster.createdBy,
    createdAt: cluster.createdAt ?? '',
    customFields: cluster.customFields,
  } : null;

  return <PageShell
    title={cluster?.name || t('cluster.detail.title')}
    icon={<ClusterOutlined />}
    description={cluster ? `${t('cluster.detail.description')} · ID ${cluster.id}` : undefined}
    loading={loading}
    extra={<Space wrap>
      <Button icon={<ArrowLeftOutlined />} onClick={() => navigate('/cluster')}>{t('cluster.detail.back')}</Button>
      <Button icon={<EditOutlined />} onClick={() => setEditOpen(true)} disabled={!cluster}>{t('cluster.edit')}</Button>
      <Button icon={<PlusOutlined />} onClick={() => setAddMode('single')} disabled={!cluster}>{t('cluster.detail.addOne')}</Button>
      <Button type="primary" icon={<TeamOutlined />} onClick={() => setAddMode('batch')} disabled={!cluster}>{t('cluster.addHosts.batchTitle')}</Button>
      <Button icon={<SettingOutlined />} disabled={!selected.length} onClick={() => setFieldsOpen(true)}>{t('cluster.fieldsUpdate.short')}</Button>
      <Popconfirm
        title={t('cluster.detail.confirmRemoveMany', { count: selected.length })}
        onConfirm={() => void removeSelected()}
        okText={t('common.confirm')}
        cancelText={t('common.cancel')}
        okButtonProps={{ danger: true }}
        disabled={!selected.length}
      >
        <Button danger icon={<DeleteOutlined />} disabled={!selected.length}>{t('cluster.detail.removeSelected')}</Button>
      </Popconfirm>
      <Popconfirm
        title={t('cluster.confirmDelete')}
        onConfirm={() => void deleteClusterNow()}
        okText={t('common.confirm')}
        cancelText={t('common.cancel')}
        okButtonProps={{ danger: true }}
      >
        <Button danger icon={<DeleteOutlined />}>{t('cluster.detail.delete')}</Button>
      </Popconfirm>
    </Space>}
  >
    {cluster && <>
      <PageStats columns={6} items={[
        { key: 'total', label: t('cluster.detail.total'), value: stats.total, icon: <ClusterOutlined /> },
        { key: 'online', label: t('cluster.agent.online'), value: stats.online, tone: 'success' },
        { key: 'offline', label: t('cluster.agent.offline'), value: stats.offline, tone: stats.offline ? 'error' : 'default' },
        { key: 'cpu', label: 'CPU', value: stats.cpu == null ? '—' : `${stats.cpu}%` },
        { key: 'mem', label: t('host.memory'), value: stats.mem == null ? '—' : `${stats.mem}%` },
        { key: 'disk', label: t('host.disk'), value: stats.disk == null ? '—' : `${stats.disk}%` },
      ]} />

      <Card className="cluster-detail-summary" styles={{ body: { padding: 18 } }}>
        <div className="cluster-detail-summary-grid">
          <div>
            <Typography.Title level={5}>{t('cluster.detail.summary')}</Typography.Title>
            <Descriptions size="small" column={1}>
              <Descriptions.Item label={t('cluster.field.name')}>{cluster.name}</Descriptions.Item>
              <Descriptions.Item label={t('cluster.field.description')}>{cluster.description || '-'}</Descriptions.Item>
              <Descriptions.Item label={t('cluster.col.createdAt')}>
                {cluster.createdAt ? dayjs(cluster.createdAt).format('YYYY-MM-DD HH:mm:ss') : '-'}
              </Descriptions.Item>
            </Descriptions>
            <Space wrap size={6} style={{ marginTop: 6 }}>
              {(cluster.customFields ?? []).map(field => <Tag key={field.id}>
                {field.label} · {field.type}{field.required ? ' *' : ''}
              </Tag>)}
            </Space>
          </div>
          <div className="cluster-detail-health">
            <MiniDonut percent={stats.total ? stats.online / stats.total * 100 : 0}
              label={`${stats.online}/${stats.total}`} sublabel={t('cluster.agent.online')} size={78} />
            <MiniBars items={[
              { key: 'cpu', label: 'CPU', value: stats.cpu, color: 'var(--es-color-primary)' },
              { key: 'mem', label: t('host.memory'), value: stats.mem, color: 'var(--es-color-success)' },
              { key: 'disk', label: t('host.disk'), value: stats.disk, color: 'var(--es-color-warning)' },
            ]} />
          </div>
        </div>
      </Card>

      <Card className="cluster-detail-hosts" styles={{ body: { padding: 0 } }}>
        <div className="cluster-detail-hosts-head">
          <Typography.Title level={5}>{t('cluster.clusterAgents')}</Typography.Title>
          <Typography.Text type="secondary">{t('cluster.detail.selected', { count: selected.length })}</Typography.Text>
        </div>
        {agents.length ? <Table<Agent>
          className="ops-table"
          rowKey="id"
          columns={columns}
          dataSource={agents}
          rowSelection={rowSelection}
          pagination={{ pageSize: 20 }}
          scroll={{ x: 1280 }}
          size="middle"
        /> : <Empty description={t('cluster.noAgentsAssign')} />}
      </Card>

      {addMode && <ClusterAddHostsModal
        open
        cluster={cluster}
        single={addMode === 'single'}
        onClose={() => setAddMode(null)}
        onChanged={load}
      />}
      <ClusterFieldsUpdateModal
        open={fieldsOpen}
        cluster={cluster}
        agentIds={selected}
        onClose={() => setFieldsOpen(false)}
        onChanged={load}
      />
      <ClusterFormModal
        open={editOpen}
        cluster={editingCluster}
        onClose={() => setEditOpen(false)}
        onSaved={() => void load()}
      />
    </>}
  </PageShell>;
}
