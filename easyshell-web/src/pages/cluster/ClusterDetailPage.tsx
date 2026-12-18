import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import type { ComponentRef } from 'react';
import {
  Alert, Button, Dropdown, Empty, Grid, Input, Modal, Popconfirm, Select, Space, Tag, Tooltip, Typography, message,
} from 'antd';
import type { ColumnsType, TableRowSelection } from 'antd/es/table/interface';
import {
  ArrowLeftOutlined,
  CalendarOutlined,
  ClusterOutlined,
  CodeOutlined,
  DeleteOutlined,
  EditOutlined,
  FolderOpenOutlined,
  MoreOutlined,
  PlusOutlined,
  SearchOutlined,
  SettingOutlined,
  TagsOutlined,
} from '@ant-design/icons';
import { useNavigate, useParams, useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import {
  deleteCluster, getClusterDetail, removeClusterAgent, removeClusterAgents,
} from '../../api/cluster';
import type { Agent, ClusterDetailVO, ClusterVO } from '../../types';
import PageShell from '../../layouts/PageShell';
import { AssetAppearanceGlyph } from '../../components/common/AssetAppearance';
import { InventoryAssetTable, inventoryPagination, useInventoryTablePreferences } from '../../components/common/InventoryAssetTable';
import { MiniBars } from '../../components/common/MiniCharts';
import ClassificationPreviewPanel from './ClassificationPreviewPanel';
import type { PreviewCandidate } from './ClassificationPreviewPanel';
import ClusterAddHostsModal from './ClusterAddHostsModal';
import ClusterFormModal from './ClusterFormModal';
import ClusterFieldsUpdateModal from './ClusterFieldsUpdateModal';
import RuleClusterDetail from './RuleClusterDetail';
import { MemberCompactMetadata, MemberResourceUsage, MemberSystemAgent } from './RuleClusterMembers';
import { RuleTypeBadge } from './RuleIndicators';
import { connectionOf, HostConnection, RosterConnections, type Connection } from './ClusterConnection';
import ClusterMemberFields from './ClusterMemberFields';
import { useClusterAccountKey, useClusterOwner } from './useClusterOwner';
import '../../styles/ops-table.css';
import './cluster.css';

export default function ClusterDetailPage() {
  const { id } = useParams<{ id: string }>();
  const account = useClusterAccountKey();
  return <ClusterDetail key={`${account}:${id}`} clusterId={Number(id)} />;
}

function ClusterDetail({ clusterId }: { clusterId: number }) {
  const [searchParams, setSearchParams] = useSearchParams();
  const navigate = useNavigate();
  const { t } = useTranslation();
  const [modal, modalContext] = Modal.useModal();
  const [cluster, setCluster] = useState<ClusterDetailVO | null>(null);
  const validId = Number.isSafeInteger(clusterId) && clusterId > 0;
  const current = useClusterOwner();
  const [error, setError] = useState(false);
  const [selected, setSelected] = useState<string[]>([]);
  const [addRequest, setAddHosts] = useState<{ candidates?: PreviewCandidate[]; trigger?: HTMLElement } | null>(null);
  const addHosts: typeof addRequest = addRequest ?? (searchParams.get('action') === 'add' ? {} : null);
  const [previewOpen, setPreviewOpen] = useState(() => searchParams.get('classification') === '1');
  const returnedTemplate = searchParams.get('savedTemplate');
  const initialTemplateId = returnedTemplate && /^[\w-]{1,128}$/.test(returnedTemplate) ? returnedTemplate : undefined;
  const previewButton = useRef<ComponentRef<typeof Button>>(null);
  const [fieldsOpen, setFieldsOpen] = useState(false);
  const [editOpen, setEditOpen] = useState(false);
  const [memberQuery, setMemberQuery] = useState('');
  const [memberStatus, setMemberStatus] = useState<'all' | Connection>('all');
  const [paging, setPaging] = useState({ current: 1, pageSize: 20 });
  const screens = Grid.useBreakpoint();
  const compact = !screens.md;
  const detailRequest = useRef<{ controller: AbortController; quiet: boolean } | null>(null);
  const latest = useRef<ClusterDetailVO | null>(null);
  const writing = useRef(false);

  const load = useCallback(async (quiet = false) => {
    if (!validId || !current() || (quiet && (detailRequest.current || writing.current))) return;
    detailRequest.current?.controller.abort();
    const request = { controller: new AbortController(), quiet };
    detailRequest.current = request;
    return getClusterDetail(clusterId, request.controller.signal).then(response => {
      if (!current() || request.controller.signal.aborted) return;
      const previous = latest.current;
      if (response.code !== 200 || response.data?.id !== clusterId || !Array.isArray(response.data.agents)
        || (previous?.membershipRevision != null && (response.data.membershipRevision ?? -1) < previous.membershipRevision)) {
        throw new Error('detail');
      }
      const detail = response.data;
      latest.current = detail;
      setError(false);
      setCluster(detail);
      const generations = new Map(previous?.agents.map(agent => [agent.id, agent.generation]));
      const retained = new Set(detail.agents.filter(agent => generations.get(agent.id) === agent.generation).map(agent => agent.id));
      setSelected(ids => ids.filter(id => retained.has(id)));
      return detail;
    }).catch(() => {
      if (current() && !request.controller.signal.aborted && !quiet) setError(true);
      return undefined;
    }).finally(() => {
      if (request === detailRequest.current) detailRequest.current = null;
    });
  }, [clusterId, current, validId]);

  useEffect(() => {
    void load();
    return () => detailRequest.current?.controller.abort();
  }, [load]);

  const manual = cluster !== null && cluster.ruleSummary?.type !== 'RULE';
  const editing = !!addHosts || editOpen || fieldsOpen;
  useEffect(() => {
    if (!manual || error || editing) return;
    const timer = window.setInterval(() => { if (!document.hidden) void load(true); }, 15000);
    return () => {
      window.clearInterval(timer);
      if (detailRequest.current?.quiet) {
        detailRequest.current.controller.abort();
        detailRequest.current = null;
      }
    };
  }, [editing, error, load, manual]);

  const agents = useMemo(() => cluster?.agents ?? [], [cluster]);
  const online = useMemo(() => agents.filter(agent => connectionOf(agent) === 'online'), [agents]);

  const stats = useMemo(() => {
    const average = (key: 'cpuUsage' | 'memUsage' | 'diskUsage') => {
      const values = online.map(agent => agent[key]).filter((value): value is number => typeof value === 'number' && Number.isFinite(value));
      return values.length ? Math.round(values.reduce((sum, value) => sum + value, 0) / values.length * 10) / 10 : null;
    };
    return {
      cpu: average('cpuUsage'),
      mem: average('memUsage'),
      disk: average('diskUsage'),
    };
  }, [online]);

  const filteredAgents = useMemo(() => {
    const term = memberQuery.trim().toLowerCase();
    return agents.filter(agent => {
      if (memberStatus !== 'all' && connectionOf(agent) !== memberStatus) return false;
      if (!term) return true;
      return `${agent.hostname || ''} ${agent.ip || ''} ${agent.os || ''} ${agent.agentVersion || ''} ${agent.id}`.toLowerCase().includes(term);
    });
  }, [agents, memberQuery, memberStatus]);

  const currentPage = Math.min(paging.current, Math.max(1, Math.ceil(filteredAgents.length / paging.pageSize)));
  if (currentPage !== paging.current) setPaging({ ...paging, current: currentPage });
  const setFilters = (query: string, status: 'all' | Connection) => {
    setMemberQuery(query);
    setMemberStatus(status);
    setPaging(previous => ({ ...previous, current: 1 }));
  };

  const workspaceHostIds = useMemo(() => {
    const targetPool = selected.length > 0
      ? online.filter(agent => selected.includes(agent.id))
      : online;
    return targetPool.slice(0, 10).map(agent => agent.id);
  }, [online, selected]);

  const removeOne = async (agent: Agent) => {
    if (!current() || writing.current || latest.current?.membershipRevision !== cluster?.membershipRevision
      || !latest.current?.agents.some(item => item.id === agent.id && item.generation === agent.generation)) return;
    writing.current = true;
    try {
      const response = await removeClusterAgent(clusterId, agent.id);
      if (!current()) return;
      if (response.code !== 200) throw new Error(response.message || 'remove');
      message.success(t('cluster.detail.removedOne', { host: agent.hostname || agent.id }));
      await load();
    } catch {
      if (current()) message.error(t('cluster.detail.removeFailed'));
    } finally {
      writing.current = false;
    }
  };

  const removeSelected = async () => {
    if (!current() || writing.current || !selected.length || latest.current !== cluster) return;
    writing.current = true;
    try {
      const response = await removeClusterAgents(clusterId, selected);
      if (!current()) return;
      if (response.code !== 200) throw new Error(response.message || 'remove');
      message.success(t('cluster.detail.removedMany', { count: selected.length }));
      setSelected(ids => ids.filter(id => !selected.includes(id)));
      await load();
    } catch {
      if (current()) message.error(t('cluster.detail.removeFailed'));
    } finally {
      writing.current = false;
    }
  };

  const deleteClusterNow = async () => {
    if (!current() || writing.current || latest.current?.membershipRevision !== cluster?.membershipRevision) return;
    writing.current = true;
    try {
      const response = await deleteCluster(clusterId);
      if (!current()) return;
      if (response.code !== 200) throw new Error(response.message || 'delete');
      message.success(t('common.deleteSuccess'));
      navigate('/cluster');
    } catch {
      if (current()) message.error(t('common.deleteFailed'));
    } finally {
      writing.current = false;
    }
  };

  const columns: ColumnsType<Agent> = [
    {
      title: t('cluster.agent.hostname'),
      dataIndex: 'hostname',
      key: 'hostname',
      fixed: compact ? undefined : 'left',
      ellipsis: true,
      render: (hostname: string, agent) => <div className="cluster-workspace-host">
        <Button
          type="link"
          className="cluster-text-action"
          title={hostname || agent.id}
          onClick={() => navigate(`/host/${encodeURIComponent(agent.id)}`)}
        >
          {hostname || agent.id}
        </Button>
        {!screens.lg && <MemberCompactMetadata host={agent} showAddress={compact} />}
        <ClusterMemberFields fields={cluster?.customFields} values={cluster?.memberFieldValues?.[agent.id]} />
      </div>,
    },
    {
      title: t('cluster.agent.ip'),
      dataIndex: 'ip',
      key: 'ip',
      width: 124,
      responsive: ['md'],
      render: (ip: string) => <span className="cluster-host-ip">{ip || '—'}</span>,
    },
    {
      title: t('cluster.agent.status'),
      key: 'status',
      width: compact ? 78 : 108,
      className: 'cluster-roster-connection-cell',
      render: (_, agent) => <HostConnection host={agent} />,
    },
    {
      title: t('inventoryDetailExperience.systemAgent'),
      key: 'systemAgent',
      width: 156,
      responsive: ['lg'],
      render: (_, agent) => <MemberSystemAgent host={agent} />,
    },
    {
      title: t('cluster.detail.resources'),
      key: 'resources',
      width: 174,
      responsive: ['xl'],
      render: (_, agent) => <MemberResourceUsage host={agent} />,
    },
    {
      title: <span className="cluster-roster-action-heading">{t('common.actions')}</span>,
      key: 'actions',
      fixed: compact ? undefined : 'right',
      width: compact ? 44 : 88,
      className: 'cluster-roster-action-cell',
      align: 'right',
      render: (_, agent) => (
        <div className="cluster-row-actions">
          <Tooltip title={t('host.terminal')}>
            <Button
              type="text"
              size="small"
              className="cluster-row-quick-action"
              icon={<CodeOutlined aria-hidden />}
              aria-label={`${t('host.terminal')} · ${agent.hostname || agent.id}`}
              disabled={connectionOf(agent) !== 'online'}
              onClick={() => navigate(`/terminal/${encodeURIComponent(agent.id)}`)}
            />
          </Tooltip>
          <Dropdown trigger={['click']} menu={{
            items: [
              { key: 'terminal', icon: <CodeOutlined aria-hidden />, label: t('host.terminal'), disabled: connectionOf(agent) !== 'online' },
              { key: 'remove', icon: <DeleteOutlined aria-hidden />, label: t('cluster.remove'), danger: true },
            ],
            onClick: ({ key }) => {
              if (key === 'terminal') navigate(`/terminal/${encodeURIComponent(agent.id)}`);
              if (key === 'remove') void modal.confirm({
                title: t('cluster.detail.confirmRemoveOne', { host: agent.hostname || agent.id }),
                okText: t('common.confirm'), cancelText: t('common.cancel'), okButtonProps: { danger: true },
                onOk: () => removeOne(agent),
              });
            },
          }}>
            <Button type="text" size="small" icon={<MoreOutlined aria-hidden />} aria-haspopup="menu"
              aria-label={`${t('common.actions')} · ${agent.hostname || agent.id}`} />
          </Dropdown>
        </div>
      ),
    },
  ];
  const table = useInventoryTablePreferences<Agent>({
    columns, preferenceKey: 'manual-cluster-members', lockedColumns: ['hostname', 'actions'], compact, size: 'middle',
  });

  const rowSelection: TableRowSelection<Agent> = {
    columnWidth: compact ? 34 : 44,
    fixed: !compact,
    selectedRowKeys: selected,
    preserveSelectedRowKeys: true,
    onChange: keys => setSelected(keys.map(String)),
  };

  if (error || !validId) {
    return (
      <PageShell title={t('cluster.detail.title')} icon={<ClusterOutlined />}>
        <Alert type="error" showIcon title={t('cluster.detailLoadFailed')} action={<Button onClick={() => { setError(false); void load(); }}>{t('common.refresh')}</Button>} />
      </PageShell>
    );
  }

  if (cluster?.ruleSummary?.type === 'RULE') return <RuleClusterDetail initial={cluster} />;

  const editingCluster: ClusterVO | null = cluster ? {
    id: cluster.id,
    name: cluster.name,
    description: cluster.description,
    appearance: cluster.appearance,
    agentCount: cluster.agents.length,
    createdBy: cluster.createdBy,
    createdAt: cluster.createdAt ?? '',
    customFields: cluster.customFields,
  } : null;

  const hasCustomFields = (cluster?.customFields?.length ?? 0) > 0;

  return (
    <PageShell
      title={<span className="cluster-workspace-title">
        <Button
          type="text"
          className="cluster-workspace-back"
          icon={<ArrowLeftOutlined aria-hidden />}
          aria-label={t('cluster.detail.back')}
          onClick={() => navigate('/cluster')}
         />
        {cluster && <AssetAppearanceGlyph kind="cluster" appearance={cluster.appearance} />}
        <span>{cluster?.name || t('cluster.detail.title')}</span>
      </span>}
      description={cluster && <span className="cluster-workspace-meta">
        <RuleTypeBadge rule={false} />
        {cluster.description && <span className="cluster-workspace-meta-desc">{cluster.description}</span>}
      </span>}
      loading={!cluster}
      extra={<Space wrap>
        <Button type="primary" icon={<PlusOutlined />} onClick={() => setAddHosts({})} disabled={!cluster}>
          {t('cluster.detail.addHosts')}
        </Button>
        <Dropdown trigger={['click']} menu={{ items: [
          { key: 'edit', icon: <EditOutlined aria-hidden />, label: t('cluster.edit') },
          { type: 'divider' },
          { key: 'delete', icon: <DeleteOutlined aria-hidden />, label: t('cluster.detail.delete'), danger: true },
        ], onClick: ({ key }) => {
          if (key === 'edit') setEditOpen(true);
          if (key === 'delete') void modal.confirm({
            title: t('cluster.confirmDelete'), onOk: deleteClusterNow,
            okText: t('common.confirm'), cancelText: t('common.cancel'), okButtonProps: { danger: true },
          });
        } }}>
          <Button icon={<MoreOutlined aria-hidden />} aria-haspopup="menu" aria-label={t('common.actions')} disabled={!cluster} />
        </Dropdown>
      </Space>}
    >
      {cluster && <>
        {modalContext}
        <div className="cluster-workspace-grid">
          <section className="cluster-workspace-panel" aria-labelledby="cluster-roster-heading">
            <div className="cluster-workspace-panel-head">
              <div className="cluster-workspace-stack">
                <h4 id="cluster-roster-heading">{t('clusterWorkspace.roster', { count: agents.length })}</h4>
                <RosterConnections agents={agents} />
              </div>
              <Button ref={previewButton} icon={<SearchOutlined aria-hidden />} aria-expanded={previewOpen}
                aria-controls={previewOpen ? 'cluster-classification-preview' : undefined}
                onClick={() => setPreviewOpen(value => !value)}>{t('classification.title')}</Button>
            </div>
            <div className="cluster-workspace-toolbar">
              <Input allowClear className="cluster-workspace-search" prefix={<SearchOutlined aria-hidden />}
                value={memberQuery} onChange={event => setFilters(event.target.value, memberStatus)}
                placeholder={t('cluster.addHosts.search')} aria-label={t('cluster.addHosts.search')} />
              <Select<'all' | Connection> value={memberStatus} onChange={status => setFilters(memberQuery, status)}
                aria-label={t('ruleCluster.memberFilter')} popupMatchSelectWidth={false} options={[
                  { value: 'all', label: t('host.filterAll') },
                  { value: 'online', label: t('cluster.agent.online') },
                  { value: 'offline', label: t('cluster.agent.offline') },
                  { value: 'unknown', label: t('clusterWorkspace.connectionUnknown') },
                ]} />
              {(memberQuery.trim() || memberStatus !== 'all') && <Button onClick={() => setFilters('', 'all')}>
                {t('inventoryDetailExperience.clearFilters')}
              </Button>}
              <div className="cluster-workspace-table-tools">
                {workspaceHostIds.length > 0 && <Dropdown trigger={['click']} menu={{ items: [
                  { key: 'terminal', label: t('cluster.detail.openTerminals'), icon: <CodeOutlined aria-hidden /> },
                  { key: 'files', label: t('cluster.detail.openFiles'), icon: <FolderOpenOutlined aria-hidden /> },
                ], onClick: ({ key }) => navigate(`/${key}?hosts=${workspaceHostIds.map(encodeURIComponent).join(',')}`) }}>
                  <Button aria-haspopup="menu">{t('clusterWorkspace.hostTools')}</Button>
                </Dropdown>}
                {table.settingsTrigger}
              </div>
            </div>

            {previewOpen && <ClassificationPreviewPanel clusterId={clusterId} members={cluster.agents} initialTemplateId={initialTemplateId}
              onReview={(candidates, trigger) => setAddHosts({ candidates, trigger })} />}

            {selected.length > 0 && (
              <div className="cluster-detail-selection-bar">
                <Typography.Text strong>
                  {t('cluster.detail.selected', { count: selected.length })}
                </Typography.Text>
                <div className="cluster-detail-selection-actions">
                  <Tooltip title={hasCustomFields ? undefined : t('cluster.detail.noCustomFieldsHint')}>
                    <span>
                      <Button
                        size="small"
                        icon={<SettingOutlined />}
                        disabled={!hasCustomFields}
                        onClick={() => setFieldsOpen(true)}
                      >
                        {t('cluster.fieldsUpdate.short')}
                      </Button>
                    </span>
                  </Tooltip>
                  <Popconfirm
                    title={t('cluster.detail.confirmRemoveMany', { count: selected.length })}
                    onConfirm={() => void removeSelected()}
                    okText={t('common.confirm')}
                    cancelText={t('common.cancel')}
                    okButtonProps={{ danger: true }}
                  >
                    <Button size="small" danger icon={<DeleteOutlined />}>
                      {t('cluster.detail.removeSelected')}
                    </Button>
                  </Popconfirm>
                  <Button size="small" type="link" onClick={() => setSelected([])}>
                    {t('cluster.detail.clearSelection')}
                  </Button>
                </div>
              </div>
            )}

            <div className="cluster-roster-table-wrap">
              <InventoryAssetTable<Agent>
                {...table.tableProps}
                className="cluster-roster-table"
                tableLayout="fixed"
                rowKey="id"
                dataSource={filteredAgents}
                rowSelection={rowSelection}
                pagination={inventoryPagination({ current: currentPage, pageSize: paging.pageSize, total: filteredAgents.length, compact,
                  onChange: (current, pageSize) => setPaging({ current, pageSize }) })}
                locale={{ emptyText: agents.length ? t('host.noMatchingRecords') : (
                  <Empty description={t('cluster.noAgentsAssign')}>
                    <Button type="primary" icon={<PlusOutlined />} onClick={() => setAddHosts({})}>
                      {t('cluster.detail.addHosts')}
                    </Button>
                  </Empty>
                ) }}
              />
            </div>
          </section>

          <aside className="cluster-workspace-aside-stack">
            <section className="cluster-workspace-panel cluster-workspace-inset" aria-labelledby="cluster-resource-summary">
              <h4 id="cluster-resource-summary">{t('clusterWorkspace.onlineResources')}</h4>
              <MiniBars items={[
                { key: 'cpu', label: 'CPU', value: stats.cpu, color: 'var(--es-color-primary)' },
                { key: 'mem', label: t('host.memory'), value: stats.mem, color: 'var(--es-color-primary)' },
                { key: 'disk', label: t('host.disk'), value: stats.disk, color: 'var(--es-color-primary)' },
              ]} />
              <dl className="cluster-meta-list">
                {cluster.createdAt && (
                  <div className="cluster-meta-item">
                    <span className="cluster-meta-icon" aria-hidden><CalendarOutlined /></span>
                    <div className="cluster-meta-content">
                      <dt>{t('cluster.col.createdAt')}</dt>
                      <dd>{dayjs(cluster.createdAt).format('YYYY-MM-DD HH:mm')}</dd>
                    </div>
                  </div>
                )}
                {hasCustomFields && (
                  <div className="cluster-meta-item">
                    <span className="cluster-meta-icon" aria-hidden><TagsOutlined /></span>
                    <div className="cluster-meta-content">
                      <dt>{t('cluster.customFields.title')}</dt>
                      <dd>
                        <Space wrap size={[4, 4]} style={{ marginTop: 4 }}>
                          {cluster.customFields?.map(field => (
                            <Tag key={field.id} style={{ marginInlineEnd: 0 }}>{field.label}</Tag>
                          ))}
                        </Space>
                      </dd>
                    </div>
                  </div>
                )}
              </dl>
            </section>
          </aside>
        </div>

        {addHosts && (
          <ClusterAddHostsModal
            open
            cluster={cluster}
            previewCandidates={addHosts.candidates}
            onClose={() => {
              const trigger = addHosts.trigger;
              setAddHosts(null);
              if (searchParams.get('action') === 'add') {
                const next = new URLSearchParams(searchParams);
                next.delete('action');
                setSearchParams(next, { replace: true });
              }
              if (trigger) requestAnimationFrame(() => {
                if (trigger.isConnected && !trigger.matches(':disabled')) trigger.focus();
                else previewButton.current?.focus();
              });
            }}
            onChanged={load}
          />
        )}
        <ClusterFieldsUpdateModal
          open={fieldsOpen}
          cluster={cluster}
          agentIds={selected}
          onClose={() => setFieldsOpen(false)}
          onChanged={async () => { await load(); }}
        />
        <ClusterFormModal
          open={editOpen}
          cluster={editingCluster}
          onClose={() => setEditOpen(false)}
          onSaved={() => void load()}
        />
      </>}
    </PageShell>
  );
}
