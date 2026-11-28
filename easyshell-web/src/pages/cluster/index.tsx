import { useEffect, useState, useCallback, useMemo, useRef } from 'react';
import {
  Card, Table, Button, Modal, Form, Input, Popconfirm, Tag, Space, message,
  Drawer, Descriptions, Empty, Typography, theme, Alert, Segmented, Row, Col,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  PlusOutlined, EditOutlined, DeleteOutlined, ClusterOutlined,
  TeamOutlined, DesktopOutlined, SearchOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import {
  getClusterList, createCluster, updateCluster, deleteCluster,
  getClusterDetail,
} from '../../api/cluster';
import ClusterCard from './ClusterCard';
import ClusterMemberEditor from './ClusterMemberEditor';
import ClusterCustomFieldDefinitionList from './ClusterCustomFieldDefinitionList';
import PageShell from '../../layouts/PageShell';
import { MiniBars, MiniDonut } from '../../components/common/MiniCharts';
import type { ClusterVO, ClusterDetailVO, ClusterRequest, Agent, ClusterFieldValue } from '../../types';
import './cluster.css';

const { TextArea } = Input;

const ClusterPage: React.FC = () => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const [clusters, setClusters] = useState<ClusterVO[]>([]);
  const [loading, setLoading] = useState(true);
  const [modalOpen, setModalOpen] = useState(false);
  const [editingCluster, setEditingCluster] = useState<ClusterVO | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const mutationPending = useRef(false);
  const deleting = useRef(new Set<number>());
  const [form] = Form.useForm<ClusterRequest>();

  // Drawer for detail/agent management
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [clusterDetail, setClusterDetail] = useState<ClusterDetailVO | null>(null);
  const [detailLoading, setDetailLoading] = useState(false);
  const [detailError, setDetailError] = useState(false);
  const [listError, setListError] = useState(false);
  const [view, setView] = useState<'table' | 'cards'>('cards');
  const [search, setSearch] = useState('');
  const detailRequest = useRef(0);
  const activeId = useRef<number | null>(null);

  // Agent assignment
  const [assignModalOpen, setAssignModalOpen] = useState(false);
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
    return () => { ++listRequest.current; ++detailRequest.current; activeId.current = null; };
  }, [fetchClusters]);

  const handleCreate = () => {
    if (mutationPending.current) return;
    setEditingCluster(null);
    form.resetFields();
    setModalOpen(true);
  };

  const handleEdit = (record: ClusterVO) => {
    if (mutationPending.current) return;
    setEditingCluster(record);
    form.setFieldsValue({ name: record.name, description: record.description });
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

  const handleSubmit = () => {
    if (mutationPending.current) return;
    mutationPending.current = true;
    setSubmitting(true);
    form.validateFields().then((values) => {
      const action = editingCluster
        ? updateCluster(editingCluster.id, values)
        : createCluster(values);

      return action
        .then((res) => {
          if (res.code === 200) {
            message.success(editingCluster ? t('common.updateSuccess') : t('common.createSuccess'));
            setModalOpen(false);
            fetchClusters();
          } else {
            message.error(res.message || t('common.operationFailed'));
          }
        })
        .catch(() => message.error(t('common.operationFailed')));
    }).catch(() => { /* Field validation remains visible in the form. */ }).finally(() => {
      mutationPending.current = false;
      setSubmitting(false);
    });
  };

  const handleViewDetail = (id: number) => {
    const request = ++detailRequest.current;
    activeId.current = id;
    setDrawerOpen(true);
    setAssignModalOpen(false);
    setClusterDetail(null);
    setDetailError(false);
    setDetailLoading(true);
    getClusterDetail(id)
      .then((res) => {
        if (request !== detailRequest.current || activeId.current !== id) return;
        if (res.code !== 200 || res.data?.id !== id || !Array.isArray(res.data.agents)) throw new Error('detail');
        setClusterDetail(res.data);
      })
      .catch(() => { if (request === detailRequest.current) setDetailError(true); })
      .finally(() => { if (request === detailRequest.current) setDetailLoading(false); });
  };
  const reconciled = useCallback((detail: ClusterDetailVO) => {
    if (activeId.current !== detail.id) return;
    setClusterDetail(detail);
    fetchClusters();
  }, [fetchClusters]);

  const detailMetrics = useMemo(() => {
    const agents = clusterDetail?.agents ?? [];
    const onlineAgents = agents.filter(agent => agent.status === 1);
    const online = onlineAgents.length;
    const average = (key: 'cpuUsage' | 'memUsage' | 'diskUsage') => {
      const values = onlineAgents.map(agent => agent[key]).filter((value): value is number => typeof value === 'number' && Number.isFinite(value));
      if (!values.length) return null;
      return Math.round(values.reduce((sum, value) => sum + value, 0) / values.length * 10) / 10;
    };
    return {
      total: agents.length,
      online,
      cpu: average('cpuUsage'),
      mem: average('memUsage'),
      disk: average('diskUsage'),
    };
  }, [clusterDetail]);

  const columns: ColumnsType<ClusterVO> = [
    {
      title: t('cluster.col.name'), dataIndex: 'name', key: 'name', width: 200,
      render: (name: string, record) => (
        <Button type="link" onClick={() => handleViewDetail(record.id)}>
          <ClusterOutlined style={{ marginRight: 6, color: token.colorPrimary }} />{name}
        </Button>
      ),
    },
    { title: t('cluster.col.description'), dataIndex: 'description', key: 'description', ellipsis: true },
    {
      title: t('cluster.col.agentCount'), dataIndex: 'agentCount', key: 'agentCount', width: 100,
      render: (count: number) => (
        <Tag icon={<TeamOutlined />} color="blue">{count}</Tag>
      ),
    },
    {
      title: t('cluster.agent.online'), dataIndex: 'onlineAgentCount', key: 'onlineAgentCount', width: 90,
      render: (count: number | null | undefined) => count == null ? '—' : <Tag color="green">{count}</Tag>,
    },
    {
      title: t('hostDetail.resourceUsage'), key: 'resources', width: 210,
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
      title: t('cluster.col.createdAt'), dataIndex: 'createdAt', key: 'createdAt', width: 170,
      render: (val: string) => val ? dayjs(val).format('YYYY-MM-DD HH:mm:ss') : '-',
    },
    {
      title: t('cluster.col.actions'), key: 'action', width: 200, fixed: 'right',
      render: (_, record) => (
        <Space>
          <Button type="link" size="small" icon={<EditOutlined />} onClick={() => handleEdit(record)}>
            {t('common.edit')}
          </Button>
          <Button type="link" size="small" icon={<TeamOutlined />} onClick={() => handleViewDetail(record.id)}>
            {t('cluster.manage')}
          </Button>
          <Popconfirm title={t('cluster.confirmDelete')} onConfirm={() => handleDelete(record.id)} okText={t('common.confirm')} cancelText={t('common.cancel')}>
            <Button type="link" size="small" danger icon={<DeleteOutlined />}>{t('common.delete')}</Button>
          </Popconfirm>
        </Space>
      ),
    },
  ];

  const customAgentColumns: ColumnsType<Agent> = (clusterDetail?.customFields ?? []).map(field => ({
    title: field.label,
    key: `custom-field-${field.id}`,
    width: 150,
    render: (_, agent) => renderClusterFieldValue(
      clusterDetail?.memberFieldValues?.[agent.id]?.[String(field.id)],
    ),
  }));

  const agentColumns: ColumnsType<Agent> = [
    { title: t('cluster.agent.hostname'), dataIndex: 'hostname', key: 'hostname', width: 140 },
    { title: t('cluster.agent.ip'), dataIndex: 'ip', key: 'ip', width: 130 },
    {
      title: t('cluster.agent.status'), dataIndex: 'status', key: 'status', width: 80,
      render: (s: number) => <Tag color={s === 1 ? 'green' : 'red'}>{s === 1 ? t('cluster.agent.online') : t('cluster.agent.offline')}</Tag>,
    },
    { title: t('cluster.agent.os'), dataIndex: 'os', key: 'os', width: 100 },
    ...customAgentColumns,
  ];

  return (
    <PageShell
      title={<><ClusterOutlined style={{ marginRight: 8, color: token.colorPrimary }} />{t('cluster.title')}</>}
      extra={<Button type="primary" icon={<PlusOutlined />} onClick={handleCreate}>{t('cluster.create')}</Button>}
      filter={<div className="cluster-filter-bar">
        <Input prefix={<SearchOutlined />} placeholder={t('cluster.search')} aria-label={t('cluster.search')} value={search} onChange={event => setSearch(event.target.value)} allowClear style={{ width: 260 }} />
        <Segmented value={view} onChange={value => setView(value as 'table' | 'cards')} options={[{ value: 'table', label: t('cluster.tableView') }, { value: 'cards', label: t('cluster.cardView') }]} />
      </div>}
    >
      {listError ? <Alert type="error" showIcon message={t('cluster.listLoadFailed')} action={<Button onClick={fetchClusters}>{t('common.refresh')}</Button>} /> : view === 'cards' && loading ? <Typography.Paragraph>{t('common.loading')}</Typography.Paragraph> : view === 'cards' ? <Row gutter={[16, 16]}>
        {!loading && !clusters.filter(cluster => `${cluster.name} ${cluster.description}`.toLowerCase().includes(search.toLowerCase())).length && <Col span={24}><Empty /></Col>}
        {clusters.filter(cluster => `${cluster.name} ${cluster.description}`.toLowerCase().includes(search.toLowerCase())).map(cluster => <Col xs={24} md={12} xl={8} key={cluster.id}><ClusterCard cluster={cluster} onOpen={() => handleViewDetail(cluster.id)} onEdit={() => handleEdit(cluster)} onDelete={() => handleDelete(cluster.id)} /></Col>)}
      </Row> : <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
        <Table<ClusterVO>
          className="ops-table"
          columns={columns}
          dataSource={clusters.filter(cluster => `${cluster.name} ${cluster.description}`.toLowerCase().includes(search.toLowerCase()))}
          rowKey="id"
          loading={loading}
          scroll={{ x: 1220 }}
          pagination={{ pageSize: 20 }}
        />
      </Card>}

      {/* Create/Edit Modal */}
      <Modal
        title={editingCluster ? t('cluster.editTitle') : t('cluster.createTitle')}
        open={modalOpen}
        onOk={handleSubmit}
        onCancel={() => { if (!mutationPending.current) setModalOpen(false); }}
        closable={!submitting}
        keyboard={!submitting}
        mask={{ closable: !submitting }}
        cancelButtonProps={{ disabled: submitting }}
        confirmLoading={submitting}
        okText={t('common.confirm')}
        cancelText={t('common.cancel')}
        destroyOnClose
      >
        <Form form={form} disabled={submitting} layout="vertical" style={{ marginTop: 16 }}>
          <Form.Item name="name" label={t('cluster.field.name')} rules={[{ required: true, message: t('cluster.field.nameRequired') }]}>
            <Input placeholder={t('cluster.field.namePlaceholder')} />
          </Form.Item>
          <Form.Item name="description" label={t('cluster.field.description')}>
            <TextArea rows={3} placeholder={t('cluster.field.descriptionPlaceholder')} />
          </Form.Item>
          <ClusterCustomFieldDefinitionList />
        </Form>
      </Modal>

      {/* Detail Drawer */}
      <Drawer
        title={<><ClusterOutlined style={{ marginRight: 8 }} />{clusterDetail?.name || t('cluster.detail')}</>}
        placement="right"
        width={700}
        open={drawerOpen}
        onClose={() => { ++detailRequest.current; activeId.current = null; setDrawerOpen(false); setAssignModalOpen(false); setClusterDetail(null); }}
        destroyOnClose
        extra={
          <Button type="primary" icon={<PlusOutlined />} disabled={!clusterDetail || detailLoading || detailError} onClick={() => setAssignModalOpen(true)}>{t('cluster.assignAgents')}</Button>
        }
      >
        {detailError ? <Alert type="error" showIcon message={t('cluster.detailLoadFailed')} action={<Button onClick={() => { if (activeId.current !== null) handleViewDetail(activeId.current); }}>{t('common.refresh')}</Button>} /> : clusterDetail ? (
          <>
            <Descriptions size="small" column={2}>
              <Descriptions.Item label={t('cluster.field.name')}>{clusterDetail.name}</Descriptions.Item>
              <Descriptions.Item label={t('cluster.col.agentCount')}>{clusterDetail.agents?.length || 0}</Descriptions.Item>
              <Descriptions.Item label={t('cluster.field.description')} span={2}>{clusterDetail.description || '-'}</Descriptions.Item>
              {(clusterDetail.customFields?.length ?? 0) > 0 && <Descriptions.Item label={t('cluster.customFields.title')} span={2}>
                <Space wrap>{clusterDetail.customFields!.map(field => <Tag key={field.id}>
                  {field.label} · {field.type}{field.required ? ' *' : ''}
                </Tag>)}</Space>
              </Descriptions.Item>}
            </Descriptions>
            {detailMetrics.total > 0 && (
              <div className="cluster-detail-metrics" aria-label={t('hostDetail.resourceUsage')}>
                <MiniDonut
                  percent={detailMetrics.total ? (detailMetrics.online / detailMetrics.total) * 100 : 0}
                  label={`${detailMetrics.online}/${detailMetrics.total}`}
                  sublabel={t('cluster.agent.online')}
                  size={66}
                />
                <MiniBars
                  items={[
                    { key: 'cpu', label: 'CPU', value: detailMetrics.cpu, color: 'var(--es-color-primary)' },
                    { key: 'mem', label: t('host.memory'), value: detailMetrics.mem, color: 'var(--es-color-success)' },
                    { key: 'disk', label: t('host.disk'), value: detailMetrics.disk, color: 'var(--es-color-warning)' },
                  ]}
                />
              </div>
            )}
            <div style={{ marginTop: 16 }}>
              <Typography.Title level={5}><DesktopOutlined style={{ marginRight: 8 }} />{t('cluster.clusterAgents')}</Typography.Title>
              {clusterDetail.agents?.length ? (
                <Table<Agent>
                  columns={agentColumns}
                  dataSource={clusterDetail.agents}
                  rowKey="id"
                  size="small"
                  pagination={false}
                />
              ) : (
                <Empty description={t('cluster.noAgentsAssign')} />
              )}
            </div>
          </>
        ) : detailLoading ? (
          <div style={{ textAlign: 'center', padding: 16, color: token.colorTextTertiary }}>{t('common.loading')}</div>
        ) : null}
      </Drawer>

      {/* Agent Assignment Modal */}
      {assignModalOpen && clusterDetail && <ClusterMemberEditor key={clusterDetail.id} clusterId={clusterDetail.id} onClose={() => setAssignModalOpen(false)} onReconciled={reconciled} />}
    </PageShell>
  );
};

function renderClusterFieldValue(value: ClusterFieldValue | undefined) {
  if (value == null || value === '') return '-';
  if (Array.isArray(value)) {
    return value.length ? <Space wrap size={4}>{value.map(item => <Tag key={item}>{item}</Tag>)}</Space> : '-';
  }
  return value;
}

export default ClusterPage;
