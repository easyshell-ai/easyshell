import { useEffect, useState, useCallback, useRef } from 'react';
import {
  Card, Table, Button, Modal, Form, Input, Popconfirm, Tag, Space, message,
  Drawer, Descriptions, Empty, Typography, theme, Alert, Segmented, Row, Col,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  PlusOutlined, EditOutlined, DeleteOutlined, ClusterOutlined,
  TeamOutlined, DesktopOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import {
  getClusterList, createCluster, updateCluster, deleteCluster,
  getClusterDetail,
} from '../../api/cluster';
import ClusterCard from './ClusterCard';
import ClusterMemberEditor from './ClusterMemberEditor';
import type { ClusterVO, ClusterDetailVO, ClusterRequest, Agent } from '../../types';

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

  const agentColumns: ColumnsType<Agent> = [
    { title: t('cluster.agent.hostname'), dataIndex: 'hostname', key: 'hostname', width: 140 },
    { title: t('cluster.agent.ip'), dataIndex: 'ip', key: 'ip', width: 130 },
    {
      title: t('cluster.agent.status'), dataIndex: 'status', key: 'status', width: 80,
      render: (s: number) => <Tag color={s === 1 ? 'green' : 'red'}>{s === 1 ? t('cluster.agent.online') : t('cluster.agent.offline')}</Tag>,
    },
    { title: t('cluster.agent.os'), dataIndex: 'os', key: 'os', width: 100 },
  ];

  return (
    <>
      <div style={{ marginBottom: 24, display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 16, flexWrap: 'wrap' }}>
        <Typography.Title level={4} style={{ margin: 0, color: token.colorText }}>
          <ClusterOutlined style={{ marginRight: 8, color: token.colorPrimary }} />{t('cluster.title')}
        </Typography.Title>
        <Button type="primary" icon={<PlusOutlined />} onClick={handleCreate}>{t('cluster.create')}</Button>
      </div>

      <Space wrap style={{ marginBottom: 16 }}>
        <Input placeholder={t('cluster.search')} aria-label={t('cluster.search')} value={search} onChange={event => setSearch(event.target.value)} allowClear />
        <Segmented value={view} onChange={value => setView(value as 'table' | 'cards')} options={[{ value: 'table', label: t('cluster.tableView') }, { value: 'cards', label: t('cluster.cardView') }]} />
      </Space>
      {listError ? <Alert type="error" showIcon message={t('cluster.listLoadFailed')} action={<Button onClick={fetchClusters}>{t('common.refresh')}</Button>} /> : view === 'cards' && loading ? <Typography.Paragraph>{t('common.loading')}</Typography.Paragraph> : view === 'cards' ? <Row gutter={[16, 16]}>
        {!loading && !clusters.filter(cluster => `${cluster.name} ${cluster.description}`.toLowerCase().includes(search.toLowerCase())).length && <Col span={24}><Empty /></Col>}
        {clusters.filter(cluster => `${cluster.name} ${cluster.description}`.toLowerCase().includes(search.toLowerCase())).map(cluster => <Col xs={24} md={12} xl={8} key={cluster.id}><ClusterCard cluster={cluster} onOpen={() => handleViewDetail(cluster.id)} onEdit={() => handleEdit(cluster)} onDelete={() => handleDelete(cluster.id)} /></Col>)}
      </Row> : <Card styles={{ body: { padding: 0 } }}>
        <Table<ClusterVO>
          columns={columns}
          dataSource={clusters.filter(cluster => `${cluster.name} ${cluster.description}`.toLowerCase().includes(search.toLowerCase()))}
          rowKey="id"
          loading={loading}
          scroll={{ x: 900 }}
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
            <Descriptions bordered size="small" column={2}>
              <Descriptions.Item label={t('cluster.field.name')}>{clusterDetail.name}</Descriptions.Item>
              <Descriptions.Item label={t('cluster.col.agentCount')}>{clusterDetail.agents?.length || 0}</Descriptions.Item>
              <Descriptions.Item label={t('cluster.field.description')} span={2}>{clusterDetail.description || '-'}</Descriptions.Item>
            </Descriptions>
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
    </>
  );
};

export default ClusterPage;
