import { useEffect, useState, useCallback, useMemo, useRef } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  Card, Table, Button, Input, Select, Segmented, message,
  Empty, Alert, Dropdown, Grid, Modal, Skeleton, Space,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  PlusOutlined, EditOutlined, DeleteOutlined, SearchOutlined, EyeOutlined, MoreOutlined,
  ClusterOutlined, ThunderboltOutlined, CloudServerOutlined, CheckCircleOutlined,
  UnorderedListOutlined, AppstoreOutlined, CalendarOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getClusterList, deleteCluster } from '../../api/cluster';
import ClusterCard from './ClusterCard';
import ClusterFormModal from './ClusterFormModal';
import ClassificationGuide from './ClassificationGuide';
import { ClusterConnections } from './ClusterConnection';
import { RuleStatusBadge, RuleTypeBadge } from './RuleIndicators';
import { formatRuleTime } from './rulePresentation';
import PageShell from '../../layouts/PageShell';
import PageStats from '../../components/common/PageStats';
import { MiniBars } from '../../components/common/MiniCharts';
import {
  compareInventoryDates, displayInventoryDate, InventoryColumnPicker, InventoryDateFilter,
  matchesInventoryRange, useInventoryColumns, type InventoryDateRange,
} from '../../components/common/InventoryTableControls';
import type { ClusterVO } from '../../types';
import '../../styles/ops-table.css';
import './cluster.css';

const ClusterPage: React.FC = () => {
  const { t, i18n } = useTranslation();
  const navigate = useNavigate();
  const [clusters, setClusters] = useState<ClusterVO[]>([]);
  const [loading, setLoading] = useState(true);
  const [modalOpen, setModalOpen] = useState(false);
  const [editingCluster, setEditingCluster] = useState<ClusterVO | null>(null);
  const deleting = useRef(new Set<number>());

  const [listError, setListError] = useState(false);
  const [view, setView] = useState<'table' | 'cards'>('cards');
  const [search, setSearch] = useState('');
  const [mode, setMode] = useState<'all' | 'manual' | 'rule'>('all');
  const [tablePage, setTablePage] = useState(1);
  const screens = Grid.useBreakpoint();
  const [createdRange, setCreatedRange] = useState<InventoryDateRange>(null);
  const [updatedRange, setUpdatedRange] = useState<InventoryDateRange>(null);
  const [dateFiltersOpen, setDateFiltersOpen] = useState(false);
  const [hiddenColumns, setHiddenColumns] = useInventoryColumns('easyshell-cluster-visible-columns');
  const listRequest = useRef(0);

  const fetchClusters = useCallback((quiet = false) => {
    const request = ++listRequest.current;
    if (!quiet) {
      setLoading(true);
      setListError(false);
    }
    getClusterList()
      .then((res) => {
        if (request !== listRequest.current) return;
        if (res.code !== 200 || !Array.isArray(res.data)) throw new Error('list');
        setClusters(res.data);
        setListError(false);
      })
      .catch(() => { if (request === listRequest.current && !quiet) setListError(true); })
      .finally(() => { if (request === listRequest.current) setLoading(false); });
  }, []);

  useEffect(() => {
    fetchClusters();
    const timer = window.setInterval(() => {
      if (!document.hidden) fetchClusters(true);
    }, 15000);
    return () => { window.clearInterval(timer); ++listRequest.current; };
  }, [fetchClusters]);

  const handleCreate = () => {
    setEditingCluster(null);
    setModalOpen(true);
  };

  const handleEdit = (record: ClusterVO) => {
    if (record.ruleSummary?.type === 'RULE') {
      navigate(`/cluster/${record.id}/rule/edit`);
      return;
    }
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

  const handleAddHosts = (record: ClusterVO) => {
    navigate(`/cluster/${record.id}${record.ruleSummary?.type === 'RULE' ? '?tab=members&action=pin' : '?action=add'}`);
  };

  const stats = useMemo(() => {
    let ruleCount = 0;
    let totalHosts = 0;
    let onlineHosts = 0;
    for (const item of clusters) {
      if (item.ruleSummary?.type === 'RULE') ruleCount++;
      totalHosts += item.agentCount ?? 0;
      onlineHosts += item.onlineAgentCount ?? 0;
    }
    return [
      { key: 'total', label: t('cluster.stats.totalClusters'), value: clusters.length, icon: <ClusterOutlined /> },
      { key: 'rule', label: t('ruleCluster.type.RULE'), value: ruleCount, tone: 'info' as const, icon: <ThunderboltOutlined /> },
      { key: 'hosts', label: t('cluster.stats.managedHosts'), value: totalHosts, icon: <CloudServerOutlined /> },
      { key: 'online', label: t('cluster.stats.onlineHosts'), value: onlineHosts, tone: 'success' as const, icon: <CheckCircleOutlined /> },
    ];
  }, [clusters, t]);

  const filteredClusters = useMemo(
    () => clusters.filter(cluster => {
      const isRule = cluster.ruleSummary?.type === 'RULE';
      return (mode === 'all' || (mode === 'rule') === isRule)
        && matchesInventoryRange(cluster.createdAt, createdRange)
        && matchesInventoryRange(cluster.updatedAt, updatedRange)
        && `${cluster.name} ${cluster.description || ''}`.toLowerCase().includes(search.trim().toLowerCase());
    }),
    [clusters, mode, search, createdRange, updatedRange],
  );
  useEffect(() => { setTablePage(1); }, [search, mode, createdRange, updatedRange]);

  const columns: ColumnsType<ClusterVO> = [
    {
      title: t('cluster.col.name'),
      dataIndex: 'name',
      key: 'name',
      ellipsis: true,
      sorter: (a, b) => a.name.localeCompare(b.name),
      render: (name: string, record) => {
        const rule = record.ruleSummary?.type === 'RULE' ? record.ruleSummary : null;
        return (
          <div className="cluster-list-name">
            <span className={`cluster-list-avatar${rule ? ' cluster-list-avatar--rule' : ''}`} aria-hidden>
              {rule ? <ThunderboltOutlined /> : <ClusterOutlined />}
            </span>
            <div className="cluster-list-name-body">
              <Button
                type="link"
                className="cluster-list-link"
                title={name}
                onClick={() => handleViewDetail(record.id)}
              >
                {name}
              </Button>
              {record.description && (
                <span className="cluster-list-desc" title={record.description}>
                  {record.description}
                </span>
              )}
              <div className="cluster-list-mobile-mode">
                <RuleTypeBadge rule={!!rule} />
                {rule && <RuleStatusBadge status={rule.status} />}
              </div>
            </div>
          </div>
        );
      },
    },
    {
      title: t('ruleCluster.type.label'),
      key: 'mode',
      width: 130,
      responsive: ['md'],
      filters: [{ text: t('ruleCluster.type.RULE'), value: 'rule' }, { text: t('ruleCluster.type.MANUAL'), value: 'manual' }],
      filterMultiple: false,
      filteredValue: mode === 'all' ? null : [mode],
      render: (_, record) => {
        const rule = record.ruleSummary?.type === 'RULE' ? record.ruleSummary : null;
        return (
          <div className="cluster-list-badges">
            <RuleTypeBadge rule={!!rule} />
            {rule && <RuleStatusBadge status={rule.status} />}
          </div>
        );
      },
    },
    {
      title: t('clusterCustomRule.members'),
      dataIndex: 'agentCount',
      key: 'agentCount',
      width: 152,
      sorter: (a, b) => a.agentCount - b.agentCount,
      render: (count: number, record) => (
        <div className="cluster-list-count">
          <strong>{count ?? 0}</strong>
          <ClusterConnections total={count ?? 0} online={record.onlineAgentCount} />
        </div>
      ),
    },
    {
      title: t('cluster.detail.resources'),
      key: 'resources',
      width: 128,
      responsive: ['xl'],
      render: (_, record) => record.onlineAgentCount ? (
        <MiniBars
          compact
          items={[
            { key: 'cpu', label: 'CPU', value: record.avgCpuUsage, color: 'var(--es-color-primary)' },
            { key: 'mem', label: t('host.memory'), value: record.avgMemUsage, color: 'var(--es-color-primary)' },
            { key: 'disk', label: t('host.disk'), value: record.avgDiskUsage, color: 'var(--es-color-primary)' },
          ]}
        />
      ) : <span className="cluster-workspace-muted">—</span>,
    },
    {
      title: t('clusterCustomRule.nextRefresh'),
      key: 'nextRefresh',
      width: 144,
      responsive: ['lg'],
      sorter: (a, b) => compareInventoryDates(a.ruleSummary?.nextRefreshAt, b.ruleSummary?.nextRefreshAt),
      render: (_, record) => {
        const rule = record.ruleSummary?.type === 'RULE' ? record.ruleSummary : null;
        if (!rule?.nextRefreshAt) return <span className="cluster-workspace-muted">—</span>;
        return (
          <div className="cluster-list-schedule">
            <span className="cluster-list-schedule-time">
              {formatRuleTime(rule.nextRefreshAt, i18n.language, rule.schedule?.zone)}
            </span>
            {rule.schedule?.zone && <span className="cluster-list-schedule-meta">{rule.schedule.zone}</span>}
          </div>
        );
      },
    },
    ...(['createdAt', 'updatedAt'] as const).map(key => ({
      title: t(`inventoryTable.${key}`), dataIndex: key, key, width: 144,
      responsive: ['lg' as const],
      sorter: (a: ClusterVO, b: ClusterVO) => compareInventoryDates(a[key], b[key]),
      render: (_: unknown, record: ClusterVO) => displayInventoryDate(record[key]),
    })),
    {
      key: 'action',
      width: 136,
      align: 'right',
      render: (_, record) => (
        <div className="cluster-row-actions">
          <Button
            type="link"
            size="small"
            className="cluster-row-detail-btn"
            onClick={() => handleViewDetail(record.id)}
          >
            {t('common.detail')}
          </Button>
          <Dropdown
            trigger={['click']}
            menu={{
              items: [
                { key: 'open', icon: <EyeOutlined aria-hidden />, label: t('common.detail') },
                { key: 'edit', icon: <EditOutlined aria-hidden />, label: t('common.edit') },
                { key: 'addHosts', icon: <PlusOutlined aria-hidden />, label: t(record.ruleSummary?.type === 'RULE' ? 'ruleCluster.pin' : 'cluster.detail.addHosts') },
                { type: 'divider' as const },
                { key: 'delete', danger: true, icon: <DeleteOutlined aria-hidden />, label: t('common.delete') },
              ],
              onClick: ({ key }) => {
                if (key === 'open') handleViewDetail(record.id);
                if (key === 'edit') handleEdit(record);
                if (key === 'addHosts') handleAddHosts(record);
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
            <Button
              type="text"
              size="small"
              icon={<MoreOutlined aria-hidden />}
              aria-haspopup="menu"
              aria-label={`${t('common.actions')} · ${record.name}`}
            />
          </Dropdown>
        </div>
      ),
    },
  ];
  const columnChoices = columns.flatMap(column => typeof column.key === 'string' && typeof column.title === 'string'
    && column.key !== 'name' ? [{ key: column.key, label: column.title }] : []);
  const dateFilterCount = Number(!!createdRange) + Number(!!updatedRange);

  return (
    <PageShell
      title={t('cluster.title')}
      icon={<ClusterOutlined />}
      extra={<Space wrap>
        <ClassificationGuide context="list" />
        <Button type="primary" icon={<PlusOutlined />} onClick={handleCreate}>{t('cluster.create')}</Button>
      </Space>}
      filter={<div><div className="cluster-filter-bar">
        <Input
          className="cluster-filter-search"
          prefix={<SearchOutlined />}
          placeholder={t('cluster.search')}
          aria-label={t('cluster.search')}
          value={search}
          onChange={event => setSearch(event.target.value)}
          allowClear
        />
        <Select
          className="cluster-filter-mode"
          aria-label={t('ruleCluster.type.label')}
          value={mode}
          onChange={setMode}
          options={[
            { value: 'all' as const, label: t('clusterCustomRule.allTypes') },
            { value: 'rule' as const, label: t('ruleCluster.type.RULE') },
            { value: 'manual' as const, label: t('ruleCluster.type.MANUAL') },
          ]}
        />
        <Button icon={<CalendarOutlined aria-hidden />} aria-expanded={dateFiltersOpen}
          type={dateFilterCount ? 'primary' : 'default'} ghost={!!dateFilterCount}
          onClick={() => setDateFiltersOpen(open => !open)}>
          {t('inventoryTable.dateFilters')}{dateFilterCount ? ` (${dateFilterCount})` : ''}
        </Button>
        {view === 'table' && <InventoryColumnPicker columns={columnChoices} hidden={hiddenColumns} onChange={setHiddenColumns} />}
        <Segmented<'table' | 'cards'>
          className="cluster-filter-view"
          aria-label={t('clusterCustomRule.view')}
          value={view}
          onChange={setView}
          options={[
            { value: 'cards', icon: <AppstoreOutlined />, label: t('cluster.cardView') },
            { value: 'table', icon: <UnorderedListOutlined />, label: t('cluster.tableView') },
          ]}
        />
      </div>
      {dateFiltersOpen && <div className="cluster-date-filters">
        <InventoryDateFilter label={t('inventoryTable.createdAt')} value={createdRange} onChange={setCreatedRange} />
        <InventoryDateFilter label={t('inventoryTable.updatedAt')} value={updatedRange} onChange={setUpdatedRange} />
        {dateFilterCount > 0 && <Button onClick={() => { setCreatedRange(null); setUpdatedRange(null); }}>{t('common.reset')}</Button>}
      </div>}</div>}
    >
      {!listError && <PageStats items={stats} columns={4} />}

      {listError ? (
        <Alert
          type="error"
          showIcon
          message={t('cluster.listLoadFailed')}
          action={<Button onClick={() => fetchClusters()}>{t('common.refresh')}</Button>}
        />
      ) : view === 'cards' && loading ? (
        <div className="inventory-card-grid">
          {[1, 2, 3].map(item => (
            <Card key={item} style={{ borderRadius: 12 }}><Skeleton active paragraph={{ rows: 3 }} /></Card>
          ))}
        </div>
      ) : view === 'cards' ? (
        <div className="inventory-card-grid">
          {!loading && !filteredClusters.length && (
            <Card className="inventory-card-empty" style={{ borderRadius: 12 }}>
              <Empty description={t('cluster.emptyHint')} />
            </Card>
          )}
          {filteredClusters.map(cluster => (
              <ClusterCard key={cluster.id}
                cluster={cluster}
                onOpen={() => handleViewDetail(cluster.id)}
                onAddHosts={() => handleAddHosts(cluster)}
                onEdit={() => handleEdit(cluster)}
                onDelete={() => handleDelete(cluster.id)}
              />
          ))}
        </div>
      ) : (
        <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
          <Table<ClusterVO>
            className="ops-table cluster-list-table"
            tableLayout="fixed"
            columns={columns.filter(column => !hiddenColumns.includes(String(column.key)))}
            dataSource={filteredClusters}
            rowKey="id"
            loading={loading}
            scroll={screens.lg ? { x: 1160 } : undefined}
            onChange={(_pagination, filters, _sorter, extra) => {
              if (extra.action !== 'filter' || !('mode' in filters)) return;
              const value = filters.mode?.[0];
              setMode(value === 'rule' || value === 'manual' ? value : 'all');
            }}
            pagination={{ current: tablePage, onChange: setTablePage, pageSize: 20, hideOnSinglePage: true }}
          />
        </Card>
      )}

      <ClusterFormModal
        open={modalOpen}
        cluster={editingCluster}
        onClose={() => setModalOpen(false)}
        onSaved={fetchClusters}
        onCreateRule={() => { setModalOpen(false); navigate('/cluster/rules/new'); }}
      />
    </PageShell>
  );
};

export default ClusterPage;
