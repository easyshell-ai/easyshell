import { useCallback, useEffect, useRef, useState } from 'react';
import { CloudServerOutlined, ReloadOutlined, SearchOutlined } from '@ant-design/icons';
import { Button, Card, Input, Space, Table, Tag, Typography, theme } from 'antd';
import type { ColumnsType } from 'antd/es/table';
import dayjs from 'dayjs';
import { useTranslation } from 'react-i18next';
import { collectHostInventory, getHostInventoryEntries, getHostInventorySnapshot } from '../../api/host';
import type {
  HostInventoryEntry, HostInventoryEntryPage, HostInventoryFilterSource, HostInventoryItem, HostInventoryKind,
  HostInventoryRun, HostInventorySearch, HostInventorySnapshotView, PreviousInventoryObservation,
} from '../../api/host';
import {
  InventoryFilterTags, inventoryFilterTitle, inventorySelectFilter, inventoryTextFilter,
} from '../../components/common/InventoryTableControls';

const pollInterval = 2_000;
const trackingWindow = 135_000;
const inventoryKinds: HostInventoryKind[] = ['OS', 'PACKAGE', 'SERVICE', 'PROCESS', 'CONTAINER', 'SOFTWARE', 'SYSTEM'];
const inventorySources: HostInventoryFilterSource[] = [
  'OS', 'DPKG', 'RPM', 'APK', 'PACMAN', 'SYSTEMD', 'PROCESS', 'DOCKER', 'PODMAN', 'AI', 'HUMAN', 'PREVIOUS',
];
const formatTime = (value?: string | null) => value ? dayjs(value).format('YYYY-MM-DD HH:mm:ss') : '—';
const awaitingResult = (run?: HostInventoryRun | null) => run?.status === 'PENDING' || run?.status === 'UNKNOWN';

type Status = 'loading' | 'ready' | 'starting' | 'watching' | 'readFailed' | 'startFailed' | 'startUnknown' | 'runUnavailable' | 'paused';

type InventoryRow = HostInventoryItem & { id: string; kind: HostInventoryKind } & (
  { entry: HostInventoryEntry; recorded?: never } | { entry?: never; recorded: PreviousInventoryObservation }
);

type SearchResult = {
  view: HostInventorySnapshotView;
  filters: HostInventorySearch;
  page?: HostInventoryEntryPage;
  error?: 'failed' | 'changed';
};

type LoadedPages = Pick<HostInventoryEntryPage, 'entries' | 'previousEntries' | 'nextCursor'> & {
  filters: HostInventorySearch;
};

export interface InventoryOperatingSystem {
  agentId: string;
  generation: number;
  distributionId: string;
  versionId?: string | null;
  historical: boolean;
}

export function HostInventoryPanel({ agentId, generation, canCollect, onInvestigate, onOsRead }: {
  agentId: string;
  generation?: number | null;
  canCollect: boolean;
  onInvestigate: () => void;
  onOsRead: (os: InventoryOperatingSystem | undefined) => void;
}) {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const [view, setView] = useState<HostInventorySnapshotView>();
  const [run, setRun] = useState<HostInventoryRun | null>(null);
  const [status, setStatus] = useState<Status>('loading');
  const [filters, setFilters] = useState<HostInventorySearch>({});
  const [searchResult, setSearchResult] = useState<SearchResult>();
  const [entryPages, setEntryPages] = useState<LoadedPages>();
  const [pageStatus, setPageStatus] = useState<'idle' | 'loading' | 'failed' | 'changed'>('idle');
  const pageRequest = useRef<AbortController | null>(null);
  const active = useRef<AbortController | null>(null);
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);

  const cancelPage = useCallback(() => {
    pageRequest.current?.abort();
    pageRequest.current = null;
  }, []);

  useEffect(() => cancelPage, [cancelPage, filters]);

  const cancel = useCallback(() => {
    active.current?.abort();
    active.current = null;
    cancelPage();
    clearTimeout(timer.current);
  }, [cancelPage]);

  const newRequest = useCallback(() => {
    cancel();
    const controller = new AbortController();
    active.current = controller;
    return controller.signal;
  }, [cancel]);

  const read = useCallback(async (signal: AbortSignal, taskId?: string) => {
    const response = await getHostInventorySnapshot(agentId, signal, taskId);
    if (signal.aborted) return;
    const data = response.data;
    if (response.code !== 200 || data?.agentId !== agentId || (generation != null && data.generation !== generation)
      || (taskId !== undefined && data.run?.taskId !== taskId)) throw new Error('inventory');
    return data;
  }, [agentId, generation]);

  const accept = useCallback((data: HostInventorySnapshotView) => {
    cancelPage();
    setView(data);
    setRun(data.run);
    setEntryPages(undefined);
    setPageStatus('idle');
  }, [cancelPage]);

  const loadLatest = useCallback((failureStatus: Status = 'readFailed') => {
    const signal = newRequest();
    void read(signal).then(data => {
      if (!data || signal.aborted) return;
      accept(data);
      setStatus('ready');
    }, () => {
      if (!signal.aborted) setStatus(failureStatus);
    });
  }, [accept, newRequest, read]);

  useEffect(() => {
    loadLatest();
    return cancel;
  }, [cancel, loadLatest]);

  const filtering = !!(filters.query?.trim() || filters.name || filters.version || filters.kind || filters.source);
  useEffect(() => {
    if (!view || !filtering) return;
    const controller = new AbortController();
    const timer = setTimeout(async () => {
      try {
        const response = await getHostInventoryEntries(agentId, view.generation, undefined, controller.signal, filters);
        if (controller.signal.aborted) return;
        if (response.code !== 200 || !response.data) throw new Error('inventory search');
        setSearchResult(response.data.snapshotTaskId === (view.snapshot?.taskId ?? null)
          ? { view, filters, page: response.data } : { view, filters, error: 'changed' });
      } catch {
        if (!controller.signal.aborted) setSearchResult({ view, filters, error: 'failed' });
      }
    }, 250);
    return () => { clearTimeout(timer); controller.abort(); };
  }, [agentId, filtering, filters, view]);

  const applyFilters = (next: HostInventorySearch) => {
    setEntryPages(undefined);
    setPageStatus('idle');
    setFilters(next);
  };

  const watch = (signal: AbortSignal, taskId: string, immediate = false) => {
    const deadline = Date.now() + trackingWindow;
    const poll = async () => {
      try {
        const data = await read(signal, taskId);
        if (!data || signal.aborted) return;
        accept(data);
        if (!awaitingResult(data.run)) {
          setStatus('ready');
          return;
        }
        setStatus('watching');
      } catch {
        if (signal.aborted) return;
        setStatus('runUnavailable');
      }
      if (Date.now() + pollInterval < deadline) {
        timer.current = setTimeout(() => void poll(), pollInterval);
      } else {
        setStatus('paused');
      }
    };
    if (immediate) void poll();
    else timer.current = setTimeout(() => void poll(), pollInterval);
  };

  const start = async () => {
    const signal = newRequest();
    setStatus('starting');
    setPageStatus('idle');
    try {
      const response = await collectHostInventory(agentId, signal);
      if (signal.aborted) return;
      if (response.code !== 200) {
        setStatus('startFailed');
        return;
      }
      if (!response.data) throw new Error('task receipt');
      setRun({ taskId: response.data, status: 'PENDING' });
      setStatus('watching');
      watch(signal, response.data);
    } catch {
      if (!signal.aborted) setStatus('startUnknown');
    }
  };

  const refresh = () => {
    setStatus('loading');
    setPageStatus('idle');
    loadLatest(status === 'startUnknown' ? 'startUnknown' : 'readFailed');
  };

  const check = () => {
    if (run && status !== 'startUnknown' && (status === 'paused' || awaitingResult(run))) {
      setStatus('watching');
      setPageStatus('idle');
      watch(newRequest(), run.taskId, true);
    } else {
      refresh();
    }
  };

  const watching = status === 'watching' || status === 'runUnavailable';
  const busy = status === 'loading' || status === 'starting' || watching;
  const statusText = status === 'ready' || status === 'watching'
    ? t(run ? `inventoryDetailExperience.run.${run.status}` : 'inventoryDetailExperience.noRun')
    : t(`inventoryDetailExperience.status.${status}`);
  const snapshot = view?.snapshot;
  const stale = !!snapshot && (
    (run != null && run.status !== 'COMPLETED' && run.taskId !== snapshot.taskId)
    || status === 'starting' || status === 'startUnknown' || status === 'readFailed'
  );
  const currentSearch = searchResult?.view === view && searchResult?.filters === filters ? searchResult : undefined;
  const firstPage = filtering ? currentSearch?.page : view;
  const nextReceiptCursor = filtering ? currentSearch?.page?.nextCursor : view?.nextEntryCursor;
  const matchingPages = entryPages?.filters === filters ? entryPages : undefined;
  const nextCursor = matchingPages ? matchingPages.nextCursor : nextReceiptCursor;
  const entriesError = currentSearch?.error ?? (pageStatus === 'changed' || pageStatus === 'failed' ? pageStatus : undefined);
  const searching = filtering && !!view && !currentSearch;
  const loadMoreEntries = async () => {
    if (!view || !nextCursor) return;
    const controller = new AbortController();
    pageRequest.current = controller;
    setPageStatus('loading');
    try {
      const response = await getHostInventoryEntries(agentId, view.generation, nextCursor, controller.signal,
        filtering ? filters : undefined);
      if (controller.signal.aborted) return;
      if (response.code !== 200 || !response.data) throw new Error('inventory entries');
      if (response.data.snapshotTaskId !== (snapshot?.taskId ?? null)) {
        setPageStatus('changed');
        return;
      }
      const { entries, previousEntries, nextCursor: cursor } = response.data;
      setEntryPages({
        filters,
        entries: [...(matchingPages?.entries ?? []), ...entries],
        previousEntries: [...(matchingPages?.previousEntries ?? []), ...(previousEntries ?? [])],
        nextCursor: cursor,
      });
      setPageStatus('idle');
    } catch {
      if (!controller.signal.aborted) setPageStatus('failed');
    }
  };

  useEffect(() => {
    const section = snapshot?.sections.find(item => item.source === 'OS');
    const os = section?.state === 'COMPLETE' || section?.state === 'LIMITED' ? section.items[0] : undefined;
    onOsRead(view && os?.name ? {
      agentId: view.agentId,
      generation: view.generation,
      distributionId: os.name,
      versionId: os.version,
      historical: stale,
    } : undefined);
  }, [onOsRead, snapshot, stale, view]);

  const rows: InventoryRow[] = [
    ...[...(firstPage?.entries ?? []), ...(matchingPages?.entries ?? [])].map(entry => ({ ...entry, entry })),
    ...[...(firstPage?.previousEntries ?? []), ...(matchingPages?.previousEntries ?? [])].map(item => ({
      ...item, id: `previous:${item.id}`,
      detail: (item.kind === 'CONTAINER'
        ? [item.status, item.ports && `${t('hostDetail.portMapping')}: ${item.ports}`]
        : [item.processId != null && `PID: ${item.processId}`,
          item.ports && `${t('hostDetail.listeningPorts')}: ${item.ports}`]
      ).filter(Boolean).join(' · '),
      recorded: item,
    })),
  ];
  const kindLabel = (kind: HostInventoryKind) => t(`inventoryDetailExperience.kind.${kind}`);
  const nameFilter = inventoryTextFilter(t('inventoryDetailExperience.entryName'), filters.name ?? '',
    name => applyFilters({ ...filters, name: name.trim() }));
  const versionFilter = inventoryTextFilter(t('hostDetail.version'), filters.version ?? '',
    version => applyFilters({ ...filters, version: version.trim() }));
  const kindFilter = inventorySelectFilter(t('inventoryDetailExperience.entryKind'), filters.kind, undefined,
    kind => applyFilters({ ...filters, kind }), inventoryKinds.map(value => ({ value, label: kindLabel(value) })));
  const sourceFilter = inventorySelectFilter(t('inventoryDetailExperience.entrySource'), filters.source, undefined,
    source => applyFilters({ ...filters, source }),
    inventorySources.map(value => ({ value, label: t(`inventoryDetailExperience.source.${value}`) })));
  const columnFilters = [nameFilter, versionFilter, kindFilter, sourceFilter];
  const entryColumns: ColumnsType<InventoryRow> = [
    { title: inventoryFilterTitle(nameFilter), dataIndex: 'name', width: 200 },
    { title: inventoryFilterTitle(versionFilter), dataIndex: 'version', width: 160, render: value => value || '—' },
    { title: inventoryFilterTitle(kindFilter), dataIndex: 'kind', width: 140, render: kindLabel },
    { title: t('inventoryDetailExperience.entryDetail'), dataIndex: 'detail', render: value => value || '—' },
    {
      title: inventoryFilterTitle(sourceFilter), key: 'source', width: 190,
      render: (_, { entry, recorded: item }) => item ? <Space size={[0, 4]} wrap>
        <Tag>{t('inventoryDetailExperience.previousObservation')}</Tag>
        <Tag>{item.kind === 'CONTAINER' ? t('inventoryDetailExperience.source.DOCKER')
          : t(`hostDetail.softwareTypes.${item.softwareType === 'container_engine' ? 'containerEngine' : item.softwareType}`,
            { defaultValue: t('hostDetail.softwareTypes.other') })}</Tag>
      </Space> : <Space size={[0, 4]} wrap>
        {entry.observationSource && <Tag>{t(`inventoryDetailExperience.source.${entry.observationSource}`)}</Tag>}
        {entry.createdOrigin === 'AI' && <Tag color="purple">{t('inventoryDetailExperience.source.AI_RECORDED')}</Tag>}
        {entry.updatedOrigin === 'AI' && (entry.createdOrigin !== 'AI' || entry.revision > 1)
          && <Tag color="purple">{t('inventoryDetailExperience.source.AI_EDITED')}</Tag>}
        {entry.createdOrigin === 'HUMAN' && <Tag>{t('inventoryDetailExperience.source.HUMAN_RECORDED')}</Tag>}
        {entry.updatedOrigin === 'HUMAN' && (entry.createdOrigin !== 'HUMAN' || entry.revision > 1)
          && <Tag>{t('inventoryDetailExperience.source.HUMAN_EDITED')}</Tag>}
        {entry.deleted && <Tag>{t('inventoryDetailExperience.entryRemoved')}</Tag>}
        {entry.rediscovered && <Tag color="warning">{t('inventoryDetailExperience.entryRediscovered')}</Tag>}
      </Space>,
    },
    {
      title: t('inventoryDetailExperience.entryObserved'), key: 'observedAt', width: 170,
      render: (_, { entry, recorded: item }) => formatTime(item?.detectedAt ??
        (entry?.observationTaskId === snapshot?.taskId ? snapshot?.observedAt : undefined)),
    },
    { title: t('inventoryDetailExperience.entryUpdated'), dataIndex: 'updatedAt', width: 170, render: formatTime },
    {
      title: t('inventoryDetailExperience.entryEvidence'), key: 'evidence', width: 180,
      render: (_, { entry }) => {
        const { evidence, observationTaskId } = entry ?? {};
        const taskIds = new Set([evidence?.taskId, observationTaskId].filter((id): id is string => !!id));
        if (!evidence && !taskIds.size) return '—';
        return <Space orientation="vertical" size={2} style={{ overflowWrap: 'anywhere' }}>
          {[...taskIds].map(taskId => <Typography.Link key={taskId}
            href={`/task?taskId=${encodeURIComponent(taskId)}`}>{taskId}</Typography.Link>)}
          {evidence?.sessionId && <Typography.Text type="secondary">
            {t('inventoryDetailExperience.entrySession', { id: evidence.sessionId })}
          </Typography.Text>}
        </Space>;
      },
    },
  ];

  return <Card
    id="host-inventory"
    size="small"
    title={<><CloudServerOutlined style={{ marginInlineEnd: 8, color: token.colorPrimary }} />{t('inventoryDetailExperience.inventoryTitle')}</>}
    style={{ marginBottom: 16 }}
  >
    <Space orientation="vertical" size={12} style={{ width: '100%' }}>
      <Typography.Text type="secondary">{t('inventoryDetailExperience.softwareScope')}</Typography.Text>
      <Space wrap>
        <Button type="primary" size="small" icon={<SearchOutlined />} loading={status === 'starting'}
          disabled={!canCollect || busy || status === 'startUnknown' || run?.status === 'PENDING'}
          onClick={() => void start()}>{t('inventoryDetailExperience.collect')}</Button>
        <Button size="small" onClick={onInvestigate}>{t('inventoryDetailExperience.investigate')}</Button>
        <Button type="text" size="small" aria-label={t('common.refresh')} icon={<ReloadOutlined />} onClick={refresh} disabled={busy} />
      </Space>
      <Space wrap>
        <Typography.Text role="status">{statusText}</Typography.Text>
        {stale && <Tag color="warning">{t('inventoryDetailExperience.staleSnapshot')}</Tag>}
        {run && run.taskId !== snapshot?.taskId
          && <Typography.Link href={`/task?taskId=${encodeURIComponent(run.taskId)}`}>{run.taskId}</Typography.Link>}
        {snapshot && <>
          <Typography.Text type="secondary">
            {t('inventoryDetailExperience.snapshotTime', { time: formatTime(snapshot.observedAt) })}
          </Typography.Text>
          <Typography.Link href={`/task?taskId=${encodeURIComponent(snapshot.taskId)}`}>
            {t('inventoryDetailExperience.collectionReceipt')}
          </Typography.Link>
        </>}
        {watching
          ? <Button size="small" onClick={() => { cancel(); setStatus('paused'); }}>{t('hostFacts.stopChecking')}</Button>
          : <Button size="small" onClick={check} disabled={busy}>{t('hostFacts.checkStatus')}</Button>}
      </Space>
      {view && !snapshot && <Typography.Text type="secondary">{t('inventoryDetailExperience.noSnapshot')}</Typography.Text>}
      {view && <>
        <Space wrap>
          <Input allowClear prefix={<SearchOutlined />} value={filters.query ?? ''} maxLength={512}
            aria-label={t('inventoryDetailExperience.searchInventory')}
            placeholder={t('inventoryDetailExperience.searchInventory')}
            onChange={event => applyFilters({ ...filters, query: event.target.value })} style={{ width: 296, maxWidth: '100%' }} />
          <InventoryFilterTags filters={columnFilters} />
          {filtering && <Button type="link" size="small" onClick={() => applyFilters({})}>
            {t('inventoryDetailExperience.clearFilters')}
          </Button>}
        </Space>
        <Table columns={entryColumns} dataSource={rows} loading={searching}
          rowKey="id" size="small" scroll={{ x: 1280 }}
          pagination={{ pageSize: 10, hideOnSinglePage: true, showSizeChanger: false }}
          locale={{ emptyText: entriesError || searching ? null
            : t(filtering ? 'inventoryDetailExperience.noMatches' : 'inventoryDetailExperience.noEntries') }} />
        {nextCursor && entriesError !== 'changed' && <Button size="small"
          disabled={busy || pageStatus === 'loading'} onClick={() => void loadMoreEntries()}>
          {t(pageStatus === 'loading' ? 'inventoryDetailExperience.loadingEntries' : 'inventoryDetailExperience.loadMoreEntries')}
        </Button>}
        {entriesError && <Typography.Text role="status" type="warning">
          {t(entriesError === 'changed' ? 'inventoryDetailExperience.entriesChanged'
            : currentSearch?.error ? 'inventoryDetailExperience.searchFailed' : 'inventoryDetailExperience.entriesReadFailed')}
        </Typography.Text>}
      </>}
    </Space>
  </Card>;
}
