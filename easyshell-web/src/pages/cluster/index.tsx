import { useEffect, useState, useCallback, useMemo, useRef } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import {
  Card, Button, Input, Select, Segmented, message,
  Empty, Alert, Checkbox, Dropdown, Grid, Skeleton, Space,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  PlusOutlined, EditOutlined, DeleteOutlined, SearchOutlined, EllipsisOutlined,
  ClusterOutlined, ThunderboltOutlined, CloudServerOutlined, CheckCircleOutlined,
  UnorderedListOutlined, AppstoreOutlined, FilterOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getClusterList } from '../../api/cluster';
import ClusterCard from './ClusterCard';
import ClusterFormModal from './ClusterFormModal';
import ClusterScopeModal from './ClusterScopeModal';
import { useClusterAccountKey, useClusterOwner } from './useClusterOwner';
import ClassificationGuide from './ClassificationGuide';
import { ClusterConnections } from './ClusterConnection';
import { RuleStatusBadge, RuleTypeBadge } from './RuleIndicators';
import { formatRuleTime } from './rulePresentation';
import PageShell from '../../layouts/PageShell';
import { AssetAppearanceGlyph } from '../../components/common/AssetAppearance';
import PageStats from '../../components/common/PageStats';
import { downloadInventoryCSV } from '../../components/common/downloadInventoryCSV';
import { MiniBars } from '../../components/common/MiniCharts';
import {
  InventoryFieldButtons, InventoryFilterSelect, InventoryFilterTags, InventoryRangeFilter, inventoryDateFilter, inventoryField,
  inventoryFilterTitle, useInventoryListCopy,
} from '../../components/common/InventoryTableControls';
import {
  compareInventoryDates, compareInventoryNumbers, displayInventoryDate, inventoryDateRange, inventoryNumberRange,
  inventoryRangeSummary, inventorySortOptions, inventorySortOrder, matchesInventoryNumber, matchesInventoryRange,
  useInventoryListWindow, useInventorySession, useInventorySessionValue, validRange,
} from '../../components/common/inventoryListState';
import {
  InventoryAssetTable, InventoryCardFooter, inventoryActionColumn, inventoryPagination, useInventoryTablePreferences,
} from '../../components/common/InventoryAssetTable';
import type { ClusterVO } from '../../types';
import '../../styles/ops-table.css';
import './cluster.css';
import dayjs from 'dayjs';

const clusterModes = ['all', 'manual', 'rule'] as const;
const ruleStatuses = ['', 'ENABLED', 'PAUSED', 'NEEDS_ATTENTION'] as const;
const nextRefresh = (cluster: ClusterVO) => cluster.ruleSummary?.type === 'RULE' ? cluster.ruleSummary.nextRefreshAt : null;

const ClusterPage: React.FC = () => {
  const account = useClusterAccountKey();
  return <ClusterList key={account} />;
};

const ClusterList: React.FC = () => {
  const current = useClusterOwner();
  const { t, i18n } = useTranslation();
  const copy = useInventoryListCopy();
  const navigate = useNavigate();
  const [clusters, setClusters] = useState<ClusterVO[]>([]);
  const [loading, setLoading] = useState(true);
  const [modalOpen, setModalOpen] = useState(false);
  const [editingCluster, setEditingCluster] = useState<ClusterVO | null>(null);
  const [listError, setListError] = useState(false);
  const [readAt, setReadAt] = useState<number>();
  const [view, setView] = useInventorySession<'table' | 'cards'>('cluster-view', 'cards', ['cards', 'table']);
  const [search, setSearch] = useInventorySession<string>('cluster-search', '');
  const [nameFilter, setNameFilter] = useInventorySession<string>('cluster-name-filter', '');
  const [descriptionFilter, setDescriptionFilter] = useInventorySession<string>('cluster-description-filter', '');
  const [mode, setMode] = useInventorySession<(typeof clusterModes)[number]>('cluster-mode', 'all', clusterModes);
  const [ruleStatus, setRuleStatus] = useInventorySession<(typeof ruleStatuses)[number]>('cluster-rule-status', '', ruleStatuses);
  const sortOptions = inventorySortOptions({
    name: t('cluster.col.name'), agentCount: t('clusterCustomRule.members'), onlineAgentCount: copy.onlineMembers,
    avgCpuUsage: copy.averageCpu, avgMemUsage: copy.averageMemory, avgDiskUsage: copy.averageDisk,
    updatedAt: t('inventoryTable.updatedAt'), createdAt: t('inventoryTable.createdAt'), nextRefresh: t('clusterCustomRule.nextRefresh'),
  });
  const [sort, setSort] = useInventorySession('cluster-sort', '', ['', ...sortOptions.map(option => option.value)]);
  const screens = Grid.useBreakpoint();
  const [createdRange, setCreatedRange] = useInventorySessionValue('cluster-created', {}, inventoryDateRange);
  const [updatedRange, setUpdatedRange] = useInventorySessionValue('cluster-updated', {}, inventoryDateRange);
  const [refreshRange, setRefreshRange] = useInventorySessionValue('cluster-next-refresh', {}, inventoryDateRange);
  const [memberRange, setMemberRange] = useInventorySessionValue('cluster-members', {}, inventoryNumberRange);
  const [onlineRange, setOnlineRange] = useInventorySessionValue('cluster-online-members', {}, inventoryNumberRange);
  const [cpuRange, setCpuRange] = useInventorySessionValue('cluster-cpu', {}, inventoryNumberRange);
  const [memRange, setMemRange] = useInventorySessionValue('cluster-memory', {}, inventoryNumberRange);
  const [diskRange, setDiskRange] = useInventorySessionValue('cluster-disk', {}, inventoryNumberRange);
  const [advancedFiltersOpen, setAdvancedFiltersOpen] = useState(false);
  const [selectedIds, setSelectedIds] = useState<number[]>([]);
  const [review, setReview] = useState<{ mode: 'delete' | 'members' | 'view'; single?: ClusterVO }>();
  const listRequest = useRef<symbol | null>(null);

  const fetchClusters = useCallback(() => {
    if (!current()) return;
    const request = Symbol();
    listRequest.current = request;
    const ownsRead = () => current() && request === listRequest.current;
    getClusterList()
      .then((res) => {
        if (!ownsRead()) return;
        if (res.code !== 200 || !Array.isArray(res.data)) throw new Error('list');
        setClusters(res.data);
        setReadAt(Date.now());
        const availableIds = new Set(res.data.map(cluster => cluster.id));
        setSelectedIds(previous => previous.filter(id => availableIds.has(id)));
        setListError(false);
      })
      .catch(() => { if (ownsRead()) setListError(true); })
      .finally(() => {
        if (!ownsRead()) return;
        listRequest.current = null;
        setLoading(false);
      });
  }, [current]);

  useEffect(() => {
    fetchClusters();
    const timer = window.setInterval(() => {
      if (!document.hidden && !listRequest.current) fetchClusters();
    }, 15000);
    return () => { window.clearInterval(timer); listRequest.current = null; };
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

  const handleDeleted = (ids: number[]) => {
    if (!current()) return;
    const removed = new Set(ids);
    setSelectedIds(previous => previous.filter(id => !removed.has(id)));
    setClusters(previous => previous.filter(cluster => !removed.has(cluster.id)));
    message.success(t('common.deleteSuccess'));
    fetchClusters();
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
      { key: 'hosts', label: t('inventoryAudit.memberLinks'), value: totalHosts, icon: <CloudServerOutlined />, hint: t('inventoryAudit.memberLinksHint') },
      { key: 'online', label: t('inventoryAudit.onlineLinks'), value: onlineHosts, tone: 'success' as const, icon: <CheckCircleOutlined />, hint: t('inventoryAudit.memberLinksHint') },
    ];
  }, [clusters, t]);

  const filteredClusters = useMemo(
    () => {
      const matches = clusters.filter(cluster => {
        const isRule = cluster.ruleSummary?.type === 'RULE';
        return (mode === 'all' || (mode === 'rule') === isRule)
          && (!ruleStatus || (isRule && cluster.ruleSummary?.status === ruleStatus))
          && matchesInventoryRange(cluster.createdAt, createdRange)
          && matchesInventoryRange(cluster.updatedAt, updatedRange)
          && matchesInventoryRange(nextRefresh(cluster), refreshRange, cluster.ruleSummary?.schedule?.zone)
          && matchesInventoryNumber(cluster.agentCount, memberRange)
          && matchesInventoryNumber(cluster.onlineAgentCount, onlineRange)
          && matchesInventoryNumber(cluster.avgCpuUsage, cpuRange)
          && matchesInventoryNumber(cluster.avgMemUsage, memRange)
          && matchesInventoryNumber(cluster.avgDiskUsage, diskRange)
          && cluster.name.toLowerCase().includes(nameFilter.trim().toLowerCase())
          && (cluster.description ?? '').toLowerCase().includes(descriptionFilter.trim().toLowerCase())
          && `${cluster.name} ${cluster.description || ''}`.toLowerCase().includes(search.trim().toLowerCase());
      });
      const [key, order] = sort.split(':');
      if (!order) return matches;
      const descending = order === 'descend';
      return matches.sort((a, b) => {
        switch (key) {
          case 'name': return descending ? b.name.localeCompare(a.name) : a.name.localeCompare(b.name);
          case 'agentCount': case 'onlineAgentCount': case 'avgCpuUsage': case 'avgMemUsage': case 'avgDiskUsage':
            return compareInventoryNumbers(a[key], b[key], descending);
          case 'nextRefresh': return compareInventoryDates(nextRefresh(a), nextRefresh(b), descending);
          case 'createdAt': case 'updatedAt': return compareInventoryDates(a[key], b[key], descending);
          default: return 0;
        }
      });
    },
    [clusters, mode, search, createdRange, updatedRange, refreshRange, memberRange, onlineRange, cpuRange, memRange, diskRange,
      nameFilter, descriptionFilter, ruleStatus, sort],
  );
  const listing = useInventoryListWindow('cluster', JSON.stringify([search, mode, createdRange, updatedRange, refreshRange,
    memberRange, onlineRange, cpuRange, memRange, diskRange, nameFilter, descriptionFilter, ruleStatus, sort]),
  filteredClusters.length, readAt !== undefined);
  const matchingIds = new Set(filteredClusters.map(cluster => cluster.id));
  const selection = new Set(selectedIds);
  const selected = clusters.filter(cluster => selection.has(cluster.id));
  const selectedHidden = selected.filter(cluster => !matchingIds.has(cluster.id)).length;
  const cardRows = filteredClusters.slice(0, listing.shown);
  const updateSelection = (rows: ClusterVO[], checked: boolean) => {
    const ids = new Set(rows.map(cluster => cluster.id));
    setSelectedIds(previous => checked ? [...new Set([...previous, ...ids])] : previous.filter(id => !ids.has(id)));
  };
  const nameLabel = t('cluster.col.name');
  const descriptionLabel = t('cluster.field.description');
  const modeLabel = t('ruleCluster.type.label');
  const statusLabel = t('inventoryAudit.ruleStatus');
  const modeOptions = [
    { value: 'rule', label: t('ruleCluster.type.RULE') },
    { value: 'manual', label: t('ruleCluster.type.MANUAL') },
  ] as const;
  const statusOptions = ruleStatuses.filter(Boolean).map(value => ({ value, label: t(`ruleCluster.status.${value}`) }));
  const filters = {
    name: inventoryField({
      label: nameLabel, value: { name: nameFilter, description: descriptionFilter }, initial: { name: '', description: '' },
      onApply: ({ name, description }) => { setNameFilter(name); setDescriptionFilter(description); },
      text: true,
      summary: ({ name, description }) => [name.trim(), description.trim() && `${descriptionLabel}: ${description.trim()}`].filter(Boolean).join(' · '),
      chips: ({ name, description }) => [
        { label: nameLabel, summary: name.trim(), clear: () => setNameFilter('') },
        { label: descriptionLabel, summary: description.trim(), clear: () => setDescriptionFilter('') },
      ],
      render: (draft, update) => <>
        <Input aria-label={nameLabel} placeholder={nameLabel} allowClear value={draft.name}
          onChange={event => update({ ...draft, name: event.target.value })} />
        <Input aria-label={descriptionLabel} placeholder={descriptionLabel} allowClear value={draft.description}
          onChange={event => update({ ...draft, description: event.target.value })} />
      </>,
    }),
    mode: inventoryField({
      label: modeLabel, value: { mode, status: ruleStatus }, initial: { mode: 'all' as const, status: '' as const },
      onApply: draft => { setMode(draft.mode); setRuleStatus(draft.status); },
      summary: draft => [modeOptions.find(option => option.value === draft.mode)?.label,
        statusOptions.find(option => option.value === draft.status)?.label].filter(Boolean).join(' · '),
      chips: draft => [
        { label: modeLabel, summary: modeOptions.find(option => option.value === draft.mode)?.label ?? '', clear: () => setMode('all') },
        { label: statusLabel, summary: statusOptions.find(option => option.value === draft.status)?.label ?? '', clear: () => setRuleStatus('') },
      ],
      render: (draft, update) => <>
        <InventoryFilterSelect label={modeLabel} value={draft.mode === 'all' ? undefined : draft.mode}
          onChange={next => update({ ...draft, mode: next ?? 'all', status: next === 'manual' ? '' : draft.status })}
          options={modeOptions} />
        {draft.mode !== 'manual' && <InventoryFilterSelect label={statusLabel}
          value={draft.status || undefined} options={statusOptions}
          onChange={status => update({ ...draft, status: status ?? '' })} />}
      </>,
    }),
    agentCount: inventoryField({
      label: t('clusterCustomRule.members'), value: { total: memberRange, online: onlineRange }, initial: { total: {}, online: {} },
      onApply: ({ total, online }) => { setMemberRange(total); setOnlineRange(online); },
      valid: ({ total, online }) => validRange(total) && validRange(online),
      summary: ({ total, online }) => {
        const onlineSummary = inventoryRangeSummary(online, copy.noData);
        return [inventoryRangeSummary(total, copy.noData), onlineSummary && `${copy.onlineMembers}: ${onlineSummary}`].filter(Boolean).join(' · ');
      },
      chips: ({ total, online }) => [
        { label: t('clusterCustomRule.members'), summary: inventoryRangeSummary(total, copy.noData), clear: () => setMemberRange({}) },
        { label: copy.onlineMembers, summary: inventoryRangeSummary(online, copy.noData), clear: () => setOnlineRange({}) },
      ],
      render: (draft, update) => <>
        <InventoryRangeFilter label={t('clusterCustomRule.members')} integer value={draft.total}
          onChange={total => update({ ...draft, total })} />
        <InventoryRangeFilter label={copy.onlineMembers} integer value={draft.online}
          onChange={online => update({ ...draft, online })} />
      </>,
    }),
    resources: inventoryField({
      label: t('inventoryAudit.onlineAverage'), value: { cpu: cpuRange, memory: memRange, disk: diskRange },
      initial: { cpu: {}, memory: {}, disk: {} },
      onApply: ({ cpu, memory, disk }) => { setCpuRange(cpu); setMemRange(memory); setDiskRange(disk); },
      valid: ranges => Object.values(ranges).every(validRange),
      summary: ranges => ([['cpu', copy.averageCpu], ['memory', copy.averageMemory], ['disk', copy.averageDisk]] as const)
        .flatMap(([key, label]) => {
          const summary = inventoryRangeSummary(ranges[key], copy.noData);
          return summary ? [`${label}: ${summary}`] : [];
        }).join(' · '),
      chips: ({ cpu, memory, disk }) => [
        { label: copy.averageCpu, summary: inventoryRangeSummary(cpu, copy.noData), clear: () => setCpuRange({}) },
        { label: copy.averageMemory, summary: inventoryRangeSummary(memory, copy.noData), clear: () => setMemRange({}) },
        { label: copy.averageDisk, summary: inventoryRangeSummary(disk, copy.noData), clear: () => setDiskRange({}) },
      ],
      render: (draft, update) => ([['cpu', copy.averageCpu], ['memory', copy.averageMemory], ['disk', copy.averageDisk]] as const)
        .map(([key, label]) => <InventoryRangeFilter key={key} label={label} value={draft[key]}
          onChange={value => update({ ...draft, [key]: value })} />),
    }),
    nextRefresh: inventoryDateFilter(t('clusterCustomRule.nextRefresh'), refreshRange, setRefreshRange, copy.unscheduled),
    createdAt: inventoryDateFilter(t('inventoryTable.createdAt'), createdRange, setCreatedRange),
    updatedAt: inventoryDateFilter(t('inventoryTable.updatedAt'), updatedRange, setUpdatedRange),
  };
  const advancedFields = Object.values(filters);
  const activeFilterCount = advancedFields.filter(filter => filter.summary).length;
  const clearFilters = () => {
    setSearch('');
    advancedFields.filter(filter => filter.summary).forEach(filter => filter.clear());
  };
  const selectMode = (next: (typeof clusterModes)[number]) => {
    setMode(next);
    if (next === 'manual') setRuleStatus('');
  };
  const sortOrder = (key: string) => inventorySortOrder(sort, key);

  const columns: ColumnsType<ClusterVO> = [
    {
      title: inventoryFilterTitle(filters.name),
      dataIndex: 'name',
      key: 'name',
      ellipsis: true,
      sorter: true,
      sortOrder: sortOrder('name'),
      render: (name: string, record) => {
        const rule = record.ruleSummary?.type === 'RULE' ? record.ruleSummary : null;
        return (
          <div className="cluster-list-name">
            <AssetAppearanceGlyph kind={rule ? 'ruleCluster' : 'cluster'} appearance={record.appearance} />
            <div className="cluster-list-name-body">
              <Link
                className="cluster-list-link"
                title={name}
                to={`/cluster/${record.id}`}
              >
                {name}
              </Link>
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
      title: inventoryFilterTitle(filters.mode),
      key: 'mode',
      width: 130,
      responsive: ['md'],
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
      title: inventoryFilterTitle(filters.agentCount),
      dataIndex: 'agentCount',
      key: 'agentCount',
      width: screens.md ? 152 : 96,
      sorter: true,
      sortOrder: sortOrder('agentCount'),
      render: (count: number, record) => (
        <div className="cluster-list-count">
          <strong>{count ?? 0}</strong>
          <ClusterConnections total={count ?? 0} online={record.onlineAgentCount} />
        </div>
      ),
    },
    {
      title: inventoryFilterTitle(filters.resources),
      key: 'resources',
      width: 148,
      responsive: ['xl'],
      render: (_, record) => [record.avgCpuUsage, record.avgMemUsage, record.avgDiskUsage].some(value => value != null) ? (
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
      title: inventoryFilterTitle(filters.nextRefresh),
      key: 'nextRefresh',
      width: 144,
      responsive: ['lg'],
      sorter: true,
      sortOrder: sortOrder('nextRefresh'),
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
      title: inventoryFilterTitle(filters[key]), dataIndex: key, key, width: 144,
      responsive: ['lg' as const],
      sorter: true,
      sortOrder: sortOrder(key),
      render: (_: unknown, record: ClusterVO) => displayInventoryDate(record[key]),
    })),
    {
      title: t('common.actions'),
      key: 'action',
      ...inventoryActionColumn(!screens.md),
      fixed: screens.lg ? 'right' : undefined,
      render: (_, record) => {
        const memberAction = t(record.ruleSummary?.type === 'RULE' ? 'ruleCluster.pin' : 'cluster.detail.addHosts');
        return <div className="inventory-row-actions">
          {screens.md && <Button type="text" size="small" className="inventory-row-shortcut"
            title={memberAction} onClick={() => handleAddHosts(record)}>{memberAction}</Button>}
          <Dropdown
            trigger={['click']}
            autoFocus
            menu={{
              items: [
                { key: 'edit', icon: <EditOutlined aria-hidden />, label: t('common.edit') },
                ...(!screens.md ? [{ key: 'addHosts', icon: <PlusOutlined aria-hidden />, label: memberAction }] : []),
                { type: 'divider' as const },
                { key: 'delete', danger: true, disabled: listError, icon: <DeleteOutlined aria-hidden />, label: t('inventoryAudit.clusterDelete') },
              ],
              onClick: ({ key }) => {
                if (key === 'edit') handleEdit(record);
                if (key === 'addHosts') handleAddHosts(record);
                if (key === 'delete') setReview({ mode: 'delete', single: record });
              },
            }}
          >
            <Button
              type="text"
              size="small"
              icon={<EllipsisOutlined aria-hidden />}
              aria-haspopup="menu"
              aria-label={`${t('common.actions')} · ${record.name}`}
            />
          </Dropdown>
        </div>;
      },
    },
  ];
  // Reserve room for the flexible name column without letting the fixed actions absorb the extra width.
  const tableMinWidth = columns.reduce((width, column) => {
    if (column.responsive && !column.responsive.some(breakpoint => screens[breakpoint])) return width;
    return width + (typeof column.width === 'number' ? column.width : 208);
  }, 44);
  const table = useInventoryTablePreferences<ClusterVO>({
    columns, preferenceKey: 'cluster-list', lockedColumns: ['name', 'action'],
    legacyHiddenKey: 'easyshell-cluster-visible-columns', compact: !screens.md,
    columnLabels: Object.fromEntries(Object.entries(filters).map(([key, filter]) => [key, filter.label])),
  });

  return (
    <PageShell
      title={t('cluster.title')}
      icon={<ClusterOutlined />}
      extra={<Space wrap>
        <ClassificationGuide context="list" />
        <Button type="primary" icon={<PlusOutlined />} onClick={handleCreate}>{t('cluster.create')}</Button>
      </Space>}
    >
      {readAt !== undefined && <div className="inventory-overview">
        <span className="inventory-context">{t('inventoryAudit.allVisible')}</span>
        <PageStats items={stats} columns={4} />
      </div>}
      <div className="cluster-list-tools"><div className="cluster-filter-bar">
        <Input
          className="cluster-filter-search"
          prefix={<SearchOutlined />}
          placeholder={t('inventoryAudit.searchClusters')}
          aria-label={t('inventoryAudit.searchClusters')}
          value={search}
          onChange={event => setSearch(event.target.value)}
          allowClear
        />
        <Select
          className="cluster-filter-mode"
          aria-label={t('ruleCluster.type.label')}
          value={mode}
          onChange={selectMode}
          options={[
            { value: 'all' as const, label: t('clusterCustomRule.allTypes') },
            { value: 'rule' as const, label: t('ruleCluster.type.RULE') },
            { value: 'manual' as const, label: t('ruleCluster.type.MANUAL') },
          ]}
        />
        <Button icon={<FilterOutlined aria-hidden />} aria-expanded={advancedFiltersOpen}
          type={activeFilterCount ? 'primary' : 'default'} ghost={!!activeFilterCount}
          onClick={() => setAdvancedFiltersOpen(open => !open)}>
          {t('security.console.filters')}{activeFilterCount ? ` (${activeFilterCount})` : ''}
        </Button>
        {view === 'table' && table.settingsTrigger}
        <Select className="inventory-list-sort" aria-label={t('security.findingUx.filters.sort')}
          value={sort || undefined} placeholder={t('security.findingUx.filters.sort')} allowClear
          onChange={value => setSort(value ?? '')} options={sortOptions} />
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
      {advancedFiltersOpen && <div className="inventory-list-fields">
        <InventoryFieldButtons filters={advancedFields} />
      </div>}
      {(activeFilterCount > 0 || !!search.trim()) && <Space size={4} wrap className="inventory-active-filters">
        <InventoryFilterTags filters={advancedFields} />
        {filteredClusters.length > 0 && <Button size="small" type="link" onClick={clearFilters}>{t('inventoryAudit.clearFilters')}</Button>}
      </Space>}
      </div>

      {listError && (
        <Alert
          type={readAt ? 'warning' : 'error'}
          showIcon
          title={t('cluster.listLoadFailed')}
          description={readAt ? t('inventoryAudit.stale', { time: dayjs(readAt).format('HH:mm') }) : undefined}
          action={<Button onClick={() => { setLoading(true); fetchClusters(); }}>{t('common.refresh')}</Button>}
        />
      )}
      {view === 'cards' && cardRows.length > 0 && <div className="inventory-list-fields">
        <Checkbox checked={cardRows.every(cluster => selection.has(cluster.id))}
          indeterminate={cardRows.some(cluster => selection.has(cluster.id)) && !cardRows.every(cluster => selection.has(cluster.id))}
          onChange={event => updateSelection(cardRows, event.target.checked)}>{copy.selectShown(cardRows.length)}</Checkbox>
      </div>}
      {selected.length > 0 && <div className="host-batch-bar">
        {selected.length > 0 && <>
          <span role="status">{t('inventoryTable.selected', { count: selected.length })}
            {selectedHidden > 0 && ` · ${t('inventoryTable.filteredOut', { count: selectedHidden })}`}
          </span>
          <Button size="small" type="link" onClick={() => setReview({ mode: 'view' })}>{t('inventoryAudit.reviewSelected')}</Button>
          <Dropdown trigger={['click']} menu={{ items: [
            { key: 'members', label: t('inventoryAudit.clusterMembers') },
            { key: 'export', label: t('inventoryAudit.exportSelected', { count: selected.length }) },
            { key: 'delete', danger: true, disabled: listError, label: t('inventoryAudit.clusterDeleteMany', { count: selected.length }) },
          ], onClick: ({ key }) => {
            if (key === 'members' || key === 'delete') setReview({ mode: key });
            if (key === 'export') downloadInventoryCSV('easyshell-clusters',
              ['ID', t('cluster.col.name'), t('ruleCluster.type.label'), t('clusterCustomRule.members'), t('host.summaryOnline')],
              selected.map(cluster => [cluster.id, cluster.name, t(cluster.ruleSummary?.type === 'RULE' ? 'ruleCluster.type.RULE' : 'ruleCluster.type.MANUAL'),
                cluster.agentCount, cluster.onlineAgentCount]));
          } }}><Button aria-haspopup="menu">{t('inventoryTable.batchActions')}</Button></Dropdown>
          <Button size="small" type="link" onClick={() => setSelectedIds([])}>{t('cluster.detail.clearSelection')}</Button>
        </>}
      </div>}
      {loading && readAt === undefined ? (
        <div className="inventory-card-grid">
          {[1, 2, 3].map(item => (
            <Card key={item} style={{ borderRadius: 12 }}><Skeleton active paragraph={{ rows: 3 }} /></Card>
          ))}
        </div>
      ) : readAt === undefined ? null : view === 'cards' && !filteredClusters.length ? (
            <Card className="inventory-card-empty" style={{ borderRadius: 12 }}>
              <Empty description={t(clusters.length ? 'inventoryAudit.noMatchingClusters' : 'inventoryAudit.noClusters')}>
                <Button onClick={clusters.length ? clearFilters : handleCreate}>{t(clusters.length ? 'inventoryAudit.clearFilters' : 'cluster.create')}</Button>
              </Empty>
            </Card>
      ) : view === 'cards' ? <>
        <div className="inventory-card-grid">
           {cardRows.map(cluster => (
              <ClusterCard key={cluster.id}
                cluster={cluster}
                selection={<Checkbox aria-label={t('inventoryAudit.selectCluster', { name: cluster.name })}
                  checked={selection.has(cluster.id)} onChange={event => updateSelection([cluster], event.target.checked)} />}
                onAddHosts={() => handleAddHosts(cluster)}
                onEdit={() => handleEdit(cluster)}
                deleteDisabled={listError}
                onDelete={() => setReview({ mode: 'delete', single: cluster })}
              />
          ))}
        </div>
         <InventoryCardFooter shown={listing.shown} total={filteredClusters.length} onLoadMore={listing.more} />
       </>
       : (
        <Card className="ops-table-shell" styles={{ body: { padding: 0 } }}>
           <InventoryAssetTable<ClusterVO> {...table.tableProps}
            className="ops-table cluster-list-table"
            tableLayout="fixed"
             dataSource={filteredClusters}
            rowKey="id"
            rowSelection={{
              selectedRowKeys: selectedIds, preserveSelectedRowKeys: true, columnWidth: screens.md ? 44 : 32,
              onChange: keys => setSelectedIds(keys.map(Number)),
              getCheckboxProps: record => ({ 'aria-label': t('inventoryAudit.selectCluster', { name: record.name }) }),
              getTitleCheckboxProps: () => ({ 'aria-label': t('inventoryTable.selectPage') }),
            }}
             loading={loading}
             locale={{ emptyText: <Empty description={t(clusters.length ? 'inventoryAudit.noMatchingClusters' : 'inventoryAudit.noClusters')}>
               <Button onClick={clusters.length ? clearFilters : handleCreate}>{t(clusters.length ? 'inventoryAudit.clearFilters' : 'cluster.create')}</Button>
             </Empty> }}
             scroll={screens.lg ? { x: tableMinWidth } : undefined}
             onChange={(_pagination, _filters, sorter, extra) => {
               if (extra.action === 'sort' && !Array.isArray(sorter)) setSort(sorter.order && sorter.columnKey ? `${sorter.columnKey}:${sorter.order}` : '');
             }}
             pagination={inventoryPagination({ current: listing.current, pageSize: listing.pageSize,
               total: filteredClusters.length, onChange: listing.onPageChange, compact: !screens.md })}
          />
        </Card>
      )}

      <ClusterFormModal
        open={modalOpen}
        cluster={editingCluster}
        onClose={() => setModalOpen(false)}
        onSaved={fetchClusters}
        onCreateRule={draft => { setModalOpen(false); navigate('/cluster/rules/new', { state: { draft } }); }}
      />
      {review && <ClusterScopeModal mode={review.mode} matchingIds={review.single ? new Set([review.single.id]) : matchingIds}
        selected={review.single ? [review.single] : selected} onDeleted={handleDeleted} onClose={() => setReview(undefined)}
        onRemove={id => setSelectedIds(previous => previous.filter(key => key !== id))} />}
    </PageShell>
  );
};

export default ClusterPage;
