import { useEffect, useState, useCallback, useMemo, useRef } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  Card, Table, Button, Input, Tag, Space, message,
  Empty, Typography, theme, Alert, Segmented, Row, Col, Dropdown, Modal, Tooltip,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  PlusOutlined, EditOutlined, DeleteOutlined, ClusterOutlined,
  TeamOutlined, SearchOutlined, EyeOutlined, MoreOutlined, CheckCircleOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import { getClusterList, deleteCluster } from '../../api/cluster';
import ClusterCard from './ClusterCard';
import ClusterFormModal from './ClusterFormModal';
import PageShell from '../../layouts/PageShell';
import PageStats from '../../components/common/PageStats';
import { MiniBars } from '../../components/common/MiniCharts';
import type { ClusterVO } from '../../types';
import '../../styles/ops-table.css';
import './cluster.css';

const ClusterPage: React.FC = () => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const navigate = useNavigate();
  const [clusters, setClusters] = useState<ClusterVO[]>([]);
  const [loading, setLoading] = useState(true);
  const [modalOpen, setModalOpen] = useState(false);
  const [editingCluster, setEditingCluster] = useState<ClusterVO | null>(null);
  const deleting = useRef(new Set<number>());

  const [listError, setListError] = useState(false);
  const [view, setView] = useState<'table' | 'cards'>('cards');
  const [search, setSearch] = useState('');
  const listRequest = useRef(0);

  const fetchClusters = useCallback(() => {
    const request = ++listRequest.current;
    setLoading(true);
    setListError(false);
    getClusterList()
      .then((res) => {
        if (request !== listRequest.current) return;
        if (res.code !== 200 || !Array.isArray(res.data)) throw new Error('list');
        setClusters(res.data);
      })
      .catch(() => { if (request === listRequest.current) setListError(true); })
      .finally(() => { if (request === listRequest.current) setLoading(false); });
  }, []);

  useEffect(() => {
    fetchClusters();
    return () => { ++listRequest.current; };
  }, [fetchClusters]);

  const handleCreate = () => {
    setEditingCluster(null);
    setModalOpen(true);
  };

  const handleEdit = (record: ClusterVO) => {
    setEditingCluster(record);
    setModalOpen(true);
  };

  const handleDelete = (id: number) => {
    if (deleting.current.has(id)) return;
    deleting.current.add(id);
    deleteCluster(id).then((res) => {
      if (res.code === 200) {
        message.success(t('common.deleteSuccess'));
        fetchClusters();
      } else {
        message.error(res.message || t('common.deleteFailed'));
      }
    }).catch(() => message.error(t('common.deleteFailed'))).finally(() => deleting.current.delete(id));
  };

  const handleViewDetail = (id: number) => {
    navigate(`/cluster/${id}`);
  };

  const handleAddHosts = (id: number) => {
    navigate(`/cluster/${id}?action=add`);
  };

  const summary = useMemo(() => {
    const managedHosts = clusters.reduce((sum, item) => sum + (item.agentCount || 0), 0);
    const hasOnline = clusters.some(item => item.onlineAgentCount != null);
    const onlineHosts = clusters.reduce((sum, item) => sum + (item.onlineAgentCount ?? 0), 0);
    const emptyClusters = clusters.filter(item => !item.agentCount).length;
    return {
      totalClusters: clusters.length,
      managedHosts,
      onlineHosts: hasOnline ? onlineHosts : (clusters.length === 0 ? 0 : '—'),
      emptyClusters,
    };
  }, [clusters]);

  const filteredClusters = useMemo(
    () => clusters.filter(cluster =>
      `${cluster.name} ${cluster.description || ''}`.toLowerCase().includes(search.trim().toLowerCase()),
    ),
    [clusters, search],
  );

  const columns: ColumnsType<ClusterVO> = [
    {
      title: t('cluster.col.name'),
      dataIndex: 'name',
      key: 'name',
      width: 220,
      ellipsis: true,
      render: (name: string, record) => (
        <Tooltip title={name}>
          <Button type="link" className="es-table-cell-link" onClick={() => handleViewDetail(record.id)}>
            <ClusterOutlined style={{ marginRight: 6, color: token.colorPrimary, flexShrink: 0 }} />
            <span>{name}</span>
          </Button>
        </Tooltip>
      ),
    },
    {
      title: t('cluster.col.description'),
      dataIndex: 'description',
      key: 'description',
      ellipsis: true,
      render: (desc: string | undefined) => desc || <Typography.Text type="secondary">—</Typography.Text>,
    },
    {
      title: t('cluster.col.agentCount'),
      dataIndex: 'agentCount',
      key: 'agentCount',
      width: 110,
      render: (count: number) => (
        <Tag icon={<TeamOutlined />} color="blue">{count}</Tag>
      ),
    },
    {
      title: t('cluster.agent.online'),
      dataIndex: 'onlineAgentCount',
      key: 'onlineAgentCount',
      width: 96,
      render: (count: number | null | undefined) => count == null ? '—' : <Tag color="green">{count}</Tag>,
    },
    {
      title: t('hostDetail.resourceUsage'),
      key: 'resources',
      width: 210,
      render: (_, record) => record.onlineAgentCount == null ? '—' : (
        <MiniBars
          compact
          items={[
            { key: 'cpu', label: 'CPU', value: record.avgCpuUsage, color: 'var(--es-color-primary)' },
            { key: 'mem', label: t('host.memory'), value: record.avgMemUsage, color: 'var(--es-color-success)' },
            { key: 'disk', label: t('host.disk'), value: record.avgDiskUsage, color: 'var(--es-color-warning)' },
          ]}
        />
      ),
    },
    {
      title: t('cluster.col.createdAt'),
      dataIndex: 'createdAt',
      key: 'createdAt',
      width: 170,
      render: (val: string) => val ? dayjs(val).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
    {
      title: t('cluster.col.actions'),
      key: 'action',
      width: 268,
      fixed: 'right',
      align: 'right',
      render: (_, record) => (
        <Space size={4} wrap={false} className="es-row-actions">
          <Button type="link" size="small" icon={<EyeOutlined />} onClick={() => handleViewDetail(record.id)}>
            {t('common.detail')}
          </Button>
          <Button type="link" size="small" icon={<EditOutlined />} onClick={() => handleEdit(record)}>
            {t('common.edit')}
          </Button>
          <Dropdown
            trigger={['click']}
            menu={{
              items: [
                { key: 'addHosts', icon: <PlusOutlined />, label: t('cluster.detail.addHosts') },
                { type: 'divider' as const },
                { key: 'delete', danger: true, icon: <DeleteOutlined />, label: t('common.delete') },
              ],
              onClick: ({ key }) => {
                if (key === 'addHosts') handleAddHosts(record.id);
                if (key === 'delete') {
                  Modal.confirm({
                    title: t('cluster.confirmDelete'),
                    okText: t('common.confirm'),
                    cancelText: t('common.cancel'),
                    okButtonProps: { danger: true },
                    onOk: () => handleDelete(record.id),
                  });
                }
              },
            }}
          >
            <Button type="text" size="small" icon={<MoreOutlined />} aria-label={t('common.actions')} />
          </Dropdown>
        </Space>
      ),
    },
  ];

  return (
    <PageShell
      title={<><ClusterOutlined style={{ marginRight: 8, color: token.colorPrimary }} />{t('cluster.title')}</>}
      extra={<Button type="primary" icon={<PlusOutlined />} onClick={handleCreate}>{t('cluster.create')}</Button>}
      filter={<div className="cluster-filter-bar">
        <Input
          className="cluster-filter-search"
          prefix={<SearchOutlined />}
          placeholder={t('cluster.search')}
          aria-label={t('cluster.search')}
          value={search}
          onChange={event => setSearch(event.target.value)}
          allowClear
        />
        <Segmented
          value={view}
          onChange={value => setView(value as 'table' | 'cards')}
          options={[
            { value: 'table', label: t('cluster.tableView') },
            { value: 'cards', label: t('cluster.cardView') },
          ]}
        />
      </div>}
    >
      <PageStats items={[
        { key: 'clusters', label: t('cluster.stats.totalClusters'), value: summary.totalClusters, icon: <ClusterOutlined /> },
        { key: 'hosts', label: t('cluster.stats.managedHosts'), value: summary.managedHosts, icon: <TeamOutlined /> },
        { key: 'online', label: t('cluster.stats.onlineHosts'), value: summary.onlineHosts, tone: 'success', icon: <CheckCircleOutlined /> },
        { key: 'empty', label: t('cluster.stats.emptyClusters'), value: summary.emptyClusters, tone: summary.emptyClusters > 0 ? 'warning' : 'default' },
      ]} />

      {listError ? (
        <Alert type="error" showIcon message={t('cluster.listLoadFailed')} action={<Button onClick={fetchClusters}>{t('common.refresh')}</Button>} />
      ) : view === 'cards' && loading ? (
        <Typography.Paragraph>{t('common.loading')}</Typography.Paragraph>
      ) : view === 'cards' ? (
        <Row gutter={[16, 16]}>
          {!loading && !filteredClusters.length && <Col span={24}><Empty /></Col>}
          {filteredClusters.map(cluster => (
            <Col xs={24} md={12} xl={8} key={cluster.id}>
              <ClusterCard
                cluster={cluster}
                onOpen={() => handleViewDetail(cluster.id)}
                onAddHosts={() => handleAddHosts(cluster.id)}
                onEdit={() => handleEdit(cluster)}
                onDelete={() => handleDelete(cluster.id)}
              />
            </Col>
          ))}
        </Row>
      ) : (
        <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
          <Table<ClusterVO>
            className="ops-table"
            columns={columns}
            dataSource={filteredClusters}
            rowKey="id"
            loading={loading}
            scroll={{ x: 1180 }}
            pagination={{ pageSize: 20 }}
          />
        </Card>
      )}

      <ClusterFormModal
        open={modalOpen}
        cluster={editingCluster}
        onClose={() => setModalOpen(false)}
        onSaved={fetchClusters}
      />
    </PageShell>
  );
};

export default ClusterPage;
