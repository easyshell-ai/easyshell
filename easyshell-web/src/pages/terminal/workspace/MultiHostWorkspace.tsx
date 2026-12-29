import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Alert,
  Button,
  Empty,
  Input,
  Select,
  Space,
  Tag,
  Tooltip,
  Typography,
  message,
  theme,
} from 'antd';
import {
  CloseOutlined,
  CodeOutlined,
  CompressOutlined,
  DesktopOutlined,
  ExpandOutlined,
  ExportOutlined,
  FolderOpenOutlined,
  ReloadOutlined,
  SearchOutlined,
  UploadOutlined,
} from '@ant-design/icons';
import { useNavigate, useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import PageShell from '../../../layouts/PageShell';
import { useClusterFilter } from '../../../hooks/useClusterFilter';
import { getHostList } from '../../../api/host';
import type { Agent } from '../../../types';
import TerminalInstance from '../components/TerminalInstance';
import { statusConfig, type ConnectionStatus, type FileTransferSelection } from '../types';
import FileManager from '../components/FileManager';
import BatchUploadModal from '../components/BatchUploadModal';
import TransferModal from '../components/TransferModal';
import '../terminal.css';
import './workspace.css';

export type MultiHostWorkspaceMode = 'terminal' | 'files';
const MAX_OPEN = 10;

function parseHostIds(value: string | null): string[] {
  if (!value) return [];
  return [...new Set(value.split(',').filter(Boolean))].slice(0, MAX_OPEN);
}

function hostLabel(host: Agent): string {
  return host.hostname || host.ip || host.id;
}

export default function MultiHostWorkspace({ mode }: { mode: MultiHostWorkspaceMode }) {
  return <Workspace key={mode} mode={mode} />;
}

function Workspace({ mode }: { mode: MultiHostWorkspaceMode }) {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const navigate = useNavigate();
  const [searchParams, setSearchParams] = useSearchParams();
  const [inventory, setInventory] = useState({
    hosts: [] as Agent[], token: -1, failed: false, removed: new Set<string>(),
  });
  const [search, setSearch] = useState('');
  const [focusedId, setFocusedId] = useState<string | null>(null);
  const [statuses, setStatuses] = useState<Record<string, ConnectionStatus>>({});
  const [reloadToken, setReloadToken] = useState(0);
  const [pathsByAgent, setPathsByAgent] = useState<Record<string, string>>({});
  const [refreshTokens, setRefreshTokens] = useState<Record<string, number>>({});
  const [batchUploadOpen, setBatchUploadOpen] = useState(false);
  const [transferSelection, setTransferSelection] = useState<FileTransferSelection | null>(null);
  const clusterFilter = useClusterFilter();
  const { matches } = clusterFilter;
  const { hosts } = inventory;
  const loading = inventory.token !== reloadToken;
  const loadError = !loading && inventory.failed;
  const hostById = useMemo(() => new Map(hosts.map((host) => [host.id, host])), [hosts]);
  const requested = searchParams.get('hosts');
  const openIds = useMemo(() => {
    const ids = parseHostIds(requested);
    if (inventory.token < 0 || (inventory.failed && !hosts.length)) return ids;
    return ids.filter(id => hostById.has(id) && !inventory.removed.has(id));
  }, [requested, hostById, inventory, hosts.length]);

  if (focusedId !== null && !openIds.includes(focusedId)) setFocusedId(null);
  if (transferSelection && (!openIds.includes(transferSelection.sourceAgentId)
    || hostById.get(transferSelection.sourceAgentId)?.status !== 1)) {
    setTransferSelection(null);
  }

  const isTerminal = mode === 'terminal';
  const title = isTerminal ? t('terminal.workspace.title') : t('terminal.workspace.filesTitle');
  const description = isTerminal
    ? t('terminal.workspace.description')
    : t('terminal.workspace.filesDescription');

  useEffect(() => {
    const controller = new AbortController();
    void getHostList(controller.signal).then(response => {
      if (controller.signal.aborted) return;
      if (response.code !== 200 || !Array.isArray(response.data)) throw new Error('hosts');
      // The workspace URL uses commas as delimiters. Never split one host into other targets.
      const hosts = response.data.filter(host => host.id && !host.id.includes(','));
      const refreshed = new Map(hosts.map(host => [host.id, host]));
      setInventory(previous => {
        const removed = new Set<string>();
        for (const host of previous.hosts) {
          const next = refreshed.get(host.id);
          // A replacement or newly online PTY requires a fresh, explicit selection.
          if (next && (next.generation !== host.generation || (isTerminal && host.status !== 1 && next.status === 1))) {
            removed.add(host.id);
          }
        }
        return { hosts, token: reloadToken, failed: false, removed };
      });
    }).catch(() => {
      if (!controller.signal.aborted) {
        setInventory(previous => ({ ...previous, token: reloadToken, failed: true }));
      }
    });
    return () => controller.abort();
  }, [isTerminal, reloadToken]);

  const setOpenIds = useCallback((ids: string[]) => {
    const next = new URLSearchParams(searchParams);
    if (ids.length === 0) next.delete('hosts');
    else next.set('hosts', ids.join(','));
    if (next.toString() !== searchParams.toString()) {
      setSearchParams(next, { replace: true });
    }
  }, [searchParams, setSearchParams]);

  useEffect(() => {
    if (!loading && !loadError) setOpenIds(openIds);
  }, [loading, loadError, openIds, setOpenIds]);

  const filteredHosts = useMemo(() => {
    const query = search.trim().toLowerCase();
    return hosts.filter((host) => {
      if (!matches(host.id)) return false;
      if (!query) return true;
      return `${host.hostname || ''} ${host.ip || ''} ${host.id}`.toLowerCase().includes(query);
    });
  }, [matches, hosts, search]);

  const openHosts = (ids: string[]) => {
    if (ids.some(id => inventory.removed.has(id))) {
      setInventory(previous => {
        const removed = new Set(previous.removed);
        ids.forEach(id => removed.delete(id));
        return { ...previous, removed };
      });
    }
    setOpenIds([...openIds, ...ids]);
  };

  const addHost = (host: Agent) => {
    if (host.status !== 1) return;
    if (openIds.length >= MAX_OPEN) {
      void message.warning(t('terminal.workspace.maxReached'));
      return;
    }
    openHosts([host.id]);
  };

  const closeHost = (agentId: string) => {
    setOpenIds(openIds.filter((id) => id !== agentId));
    if (focusedId === agentId) setFocusedId(null);
  };

  const closeAll = () => {
    setOpenIds([]);
    setFocusedId(null);
  };

  const handleStatusChange = useCallback((agentId: string, status: ConnectionStatus) => {
    setStatuses((previous) => ({ ...previous, [agentId]: status }));
  }, []);

  const handlePathChange = useCallback((agentId: string, path: string) => {
    setPathsByAgent(previous => previous[agentId] === path ? previous : { ...previous, [agentId]: path });
  }, []);

  const refreshHosts = useCallback((agentIds: string[]) => {
    setRefreshTokens(previous => {
      const next = { ...previous };
      for (const id of agentIds) next[id] = (next[id] ?? 0) + 1;
      return next;
    });
  }, []);

  const batchHosts = useMemo(
    () => openIds.map(id => {
      const host = hostById.get(id);
      return {
        id,
        label: host ? hostLabel(host) : id,
        online: host?.status === 1,
      };
    }),
    [hostById, openIds],
  );

  const batchDefaultDir = useMemo(() => {
    const preferred = focusedId && pathsByAgent[focusedId]
      ? pathsByAgent[focusedId]
      : openIds.map(id => pathsByAgent[id]).find(Boolean);
    return preferred || '/';
  }, [focusedId, openIds, pathsByAgent]);

  const transferTargets = useMemo(() => {
    if (!transferSelection) return [];
    return openIds
      .filter(id => id !== transferSelection.sourceAgentId)
      .map(id => {
        const host = hostById.get(id);
        return {
          id,
          label: host ? hostLabel(host) : id,
          path: pathsByAgent[id] || '/',
          online: host?.status === 1,
        };
      })
      .filter(target => target.online);
  }, [hostById, openIds, pathsByAgent, transferSelection]);

  const canTransfer = openIds.filter(id => hostById.get(id)?.status === 1).length > 1;
  const unopenedFilteredOnline = useMemo(
    () => filteredHosts.filter(host => host.status === 1 && !openIds.includes(host.id)),
    [filteredHosts, openIds],
  );

  const openFilteredOnline = () => {
    const slots = MAX_OPEN - openIds.length;
    if (slots <= 0) {
      void message.warning(t('terminal.workspace.maxReached'));
      return;
    }
    const toAdd = unopenedFilteredOnline.slice(0, slots).map(host => host.id);
    if (toAdd.length > 0) {
      openHosts(toAdd);
    }
  };

  return (
    <PageShell
      title={title}
      icon={isTerminal ? <CodeOutlined /> : <FolderOpenOutlined />}
      description={description}
      extra={
        <Space wrap>
          <Tag color={openIds.length >= MAX_OPEN ? 'warning' : 'default'}>
            {t('terminal.workspace.cardCount', { count: openIds.length, max: MAX_OPEN })}
          </Tag>
          {!isTerminal && (
            <Tooltip title={batchHosts.some(host => host.online) ? undefined : t('terminal.files.batchNoHosts')}>
              <Button
                icon={<UploadOutlined />}
                disabled={!batchHosts.some(host => host.online)}
                onClick={() => setBatchUploadOpen(true)}
              >
                {t('terminal.files.batchUploadAction')}
              </Button>
            </Tooltip>
          )}
          {openIds.length > 0 && (
            <Button onClick={closeAll}>{t('terminal.workspace.closeAll')}</Button>
          )}
          <Button
            icon={<ReloadOutlined />}
            aria-busy={loading}
            loading={loading}
            onClick={() => setReloadToken((value) => value + 1)}
          >
            {t('common.refresh')}
          </Button>
        </Space>
      }
      filter={
        <div className="host-workspace-filter">
          <Input
            allowClear
            prefix={<SearchOutlined />}
            value={search}
            onChange={(event) => setSearch(event.target.value)}
            placeholder={t('terminal.workspace.searchPlaceholder')}
            aria-label={t('terminal.workspace.searchPlaceholder')}
            style={{ width: 320, maxWidth: '100%' }}
          />
          <Select<number>
            allowClear
            value={clusterFilter.clusterId}
            onChange={clusterFilter.setClusterId}
            loading={clusterFilter.loading}
            placeholder={t('host.filterCluster')}
            aria-label={t('host.filterCluster')}
            style={{ width: 190, maxWidth: '100%' }}
            options={clusterFilter.clusters.map(cluster => ({
              value: cluster.id,
              label: cluster.name,
            }))}
          />
          {unopenedFilteredOnline.length > 1 && openIds.length < MAX_OPEN && (
            <Button size="small" onClick={openFilteredOnline}>
              {t('terminal.workspace.openFiltered', {
                count: Math.min(unopenedFilteredOnline.length, MAX_OPEN - openIds.length),
              })}
            </Button>
          )}
        </div>
      }
    >
      {loadError && (
        <Alert
          type="error"
          showIcon
          title={t('host.agentsLoadFailed')}
          action={<Button onClick={() => setReloadToken((value) => value + 1)}>{t('common.retry')}</Button>}
        />
      )}
      {(!loadError || hosts.length > 0) && (
        <>
          <div className="host-workspace-rail" aria-label={t('terminal.workspace.addHost')}>
            {loading && hosts.length === 0 ? (
              <Typography.Text type="secondary">{t('common.loading')}</Typography.Text>
            ) : filteredHosts.length === 0 ? (
              <Typography.Text type="secondary">
                {search ? t('host.noMatchingRecords') : t('commonTools.noHosts')}
              </Typography.Text>
            ) : (
              filteredHosts.map((host) => {
                const selected = openIds.includes(host.id);
                const online = host.status === 1;
                return (
                  <button
                    key={host.id}
                    type="button"
                    className="host-workspace-chip"
                    data-testid={`host-workspace-chip-${host.id}`}
                    data-selected={selected}
                    data-online={online}
                    disabled={!online}
                    title={
                      online
                        ? `${hostLabel(host)}${host.ip ? ` · ${host.ip}` : ''}`
                        : t('terminal.workspace.offline')
                    }
                    onClick={() => {
                      if (selected) setFocusedId(host.id);
                      else addHost(host);
                    }}
                  >
                    <span className="host-workspace-chip-dot" aria-hidden="true" />
                    <span className="host-workspace-chip-name">{hostLabel(host)}</span>
                    {host.ip && <span className="host-workspace-chip-ip">{host.ip}</span>}
                    {selected && <Tag color="success">{t('terminal.workspace.selected')}</Tag>}
                  </button>
                );
              })
            )}
          </div>

          {openIds.length === 0 ? (
            <div className="host-workspace-empty">
              <Empty
                image={Empty.PRESENTED_IMAGE_SIMPLE}
                description={
                  <Space orientation="vertical" size={4}>
                    <strong>{t('terminal.workspace.emptyTitle')}</strong>
                    <Typography.Text type="secondary">
                      {isTerminal
                        ? t('terminal.workspace.terminalEmptyDesc')
                        : t('terminal.workspace.filesEmptyDesc')}
                    </Typography.Text>
                  </Space>
                }
              />
            </div>
          ) : (
            <div className="host-workspace-grid" data-focused={focusedId != null}>
              {openIds.map((agentId) => {
                const host = hostById.get(agentId);
                const online = host?.status === 1;
                const session = isTerminal && online ? statusConfig[statuses[agentId] ?? 'connecting'] : null;
                const focused = focusedId === agentId;
                return (
                  <section
                    key={agentId}
                    className="host-workspace-card"
                    data-testid={`host-workspace-card-${agentId}`}
                    data-focused={focused}
                    style={{ color: token.colorText }}
                  >
                    <header className="host-workspace-card-head">
                      <span className="host-workspace-card-icon">
                        {isTerminal ? <DesktopOutlined /> : <FolderOpenOutlined />}
                      </span>
                      <div className="host-workspace-card-copy">
                        <strong>{host ? hostLabel(host) : t('terminal.workspace.notFound')}</strong>
                        <span>
                          {host
                            ? [host.ip, host.os, host.arch].filter(Boolean).join(' · ')
                            : agentId}
                        </span>
                      </div>
                      <Tag color={session?.color ?? (!host ? 'default' : online ? 'success' : 'error')}>
                        {!host
                          ? t('terminal.workspace.notFound')
                          : t(session?.textKey ?? (online ? 'host.online' : 'terminal.workspace.offline'))}
                      </Tag>
                      {isTerminal && online && (
                        <span
                          className="host-workspace-conn"
                          data-status={statuses[agentId] ?? 'connecting'}
                          aria-hidden="true"
                        />
                      )}
                      <Space size={2} className="host-workspace-card-actions">
                        <Tooltip title={focused ? t('terminal.workspace.restore') : t('terminal.workspace.focus')}>
                          <Button
                            type="text"
                            size="small"
                            aria-label={focused ? t('terminal.workspace.restore') : t('terminal.workspace.focus')}
                            icon={focused ? <CompressOutlined /> : <ExpandOutlined />}
                            onClick={() => setFocusedId(focused ? null : agentId)}
                          />
                        </Tooltip>
                        <Tooltip title={t('terminal.workspace.openFullPage')}>
                          <Button
                            type="text"
                            size="small"
                            aria-label={t('terminal.workspace.openFullPage')}
                            icon={<ExportOutlined />}
                            onClick={() =>
                              navigate(
                                `/${isTerminal ? 'terminal' : 'files'}/${encodeURIComponent(agentId)}`,
                              )
                            }
                          />
                        </Tooltip>
                        <Tooltip title={t('terminal.workspace.close')}>
                          <Button
                            type="text"
                            size="small"
                            aria-label={t('terminal.workspace.close')}
                            icon={<CloseOutlined />}
                            onClick={() => closeHost(agentId)}
                          />
                        </Tooltip>
                      </Space>
                    </header>
                    <div className="host-workspace-card-body">
                      {!online ? (
                        <Alert
                          type="warning"
                          showIcon
                          title={t('terminal.workspace.offline')}
                          description={agentId}
                        />
                      ) : isTerminal ? (
                        <TerminalInstance
                          tabId={agentId}
                          agentId={agentId}
                          isActive={focusedId == null || focused}
                          onStatusChange={handleStatusChange}
                        />
                      ) : (
                        <FileManager
                          agentId={agentId}
                          visible
                          variant="card"
                          hostLabel={host ? `${hostLabel(host)}${host.ip ? ` · ${host.ip}` : ''}` : undefined}
                          canTransfer={canTransfer}
                          onTransferRequest={setTransferSelection}
                          onPathChange={handlePathChange}
                          refreshToken={refreshTokens[agentId] ?? 0}
                        />
                      )}
                    </div>
                  </section>
                );
              })}
            </div>
          )}
        </>
      )}

      {batchUploadOpen && (
        <BatchUploadModal
          key={JSON.stringify(batchHosts.map(host => [host.id, host.online]))}
          open
          onClose={() => setBatchUploadOpen(false)}
          hosts={batchHosts}
          defaultDir={batchDefaultDir}
          onCompleted={refreshHosts}
        />
      )}
      {transferSelection && (
        <TransferModal
          key={JSON.stringify(transferTargets.map(host => host.id))}
          open
          source={transferSelection}
          targets={transferTargets}
          onClose={() => setTransferSelection(null)}
          onCompleted={(targetAgentId) => refreshHosts([targetAgentId])}
        />
      )}
    </PageShell>
  );
}
