import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import type { CSSProperties } from 'react';
import { Alert, Button, Empty, Spin, theme } from 'antd';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router-dom';
import { getDashboardStats, getHostList } from '../../api/host';
import { getClusterDetail, getClusterList } from '../../api/cluster';
import type { SecurityOverview } from '../../api/security';
import request, { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';
import type { Agent, ApiResponse, ClusterDetailVO, ClusterVO, DashboardStats, Task } from '../../types';
import {
  activeTaskHostIds,
  buildOffice,
  computeBossMood,
  conversationUrl,
  hostHeat,
  hostState,
  needsAttention,
  sortHosts,
  summarizeOffice,
  summarizeZone,
} from './officeModel';
import type { HostFilterKey } from './officeModel';
import type { PropKind } from './officeFloorplan';
import { officeMessages } from './officeMessages';
import type { OfficeKey } from './officeMessages';
import { GameHud } from './components/GameHud';
import type { DashboardViewMode } from './components/GameHud';
import { OfficeWorld } from './components/OfficeWorld';
import type { ScreenPoint } from './components/OfficeWorld';
import { CardBoardView } from './components/CardBoardView';
import { EmployeeDesk } from './components/EmployeeDesk';
import { OpsBulletin } from './components/OpsBulletin';
import { AnchoredPopup } from './components/AnchoredPopup';
import type { AnchorPoint, PopupTarget } from './components/AnchoredPopup';
import { InspectorDrawer } from './components/InspectorDrawer';
import type { HostAddress } from './components/InspectorDrawer';
import './office.css';

type Snapshot = {
  hosts: Agent[];
  clusters: ClusterVO[];
  details: Map<number, ClusterDetailVO>;
  stats: DashboardStats | null;
  statsError: boolean;
  updated: number;
};

type Selection = { kind: 'host'; id: string } | { kind: 'cluster'; id: number } | { kind: 'boss' };

const MOTION_STORAGE_KEY = 'easyshell.studio.motion';
const VIEW_STORAGE_KEY = 'easyshell.studio.view';

function readInitialMotion(): boolean {
  try {
    const saved = window.localStorage?.getItem(MOTION_STORAGE_KEY);
    if (saved === 'off') return false;
    if (saved === 'on') return true;
  } catch {
    // Ignore storage errors.
  }
  return true;
}

function readInitialView(): DashboardViewMode {
  try {
    const saved = window.localStorage?.getItem(VIEW_STORAGE_KEY);
    if (saved === 'board' || saved === 'list' || saved === 'scene') return saved;
  } catch {
    // Ignore storage errors.
  }
  return 'scene';
}

function data<T>(response: ApiResponse<T>): T {
  if (response.code !== 200 || response.data == null) throw new Error('Dashboard request failed');
  return response.data;
}

export default function Dashboard() {
  const { token } = theme.useToken();
  const { t, i18n } = useTranslation();
  const navigate = useNavigate();

  const text = useCallback(
    (key: OfficeKey, options?: Record<string, unknown>) =>
      t(`office.${key}`, {
        defaultValue: officeMessages[i18n?.language?.startsWith('en') ? 'en-US' : 'zh-CN'][key],
        ...options,
      }),
    [i18n?.language, t],
  );

  const rootRef = useRef<HTMLDivElement | null>(null);
  const [snapshot, setSnapshot] = useState<Snapshot | null>(null);
  const [pending, setPending] = useState(true);
  const [error, setError] = useState(false);
  const [now, setNow] = useState(() => Date.now());
  const [query, setQuery] = useState('');
  const [filter, setFilter] = useState<HostFilterKey>('all');
  const [visibleCount, setVisibleCount] = useState(48);
  const [selection, setSelection] = useState<Selection | null>(null);
  const [popupTarget, setPopupTarget] = useState<PopupTarget | null>(null);
  const [petCatSeq, setPetCatSeq] = useState(0);
  const [statsPending, setStatsPending] = useState(false);
  const [view, setView] = useState<DashboardViewMode>(readInitialView);
  const [motionEnabled, setMotionEnabled] = useState<boolean>(readInitialMotion);
  const [bulletinOpen, setBulletinOpen] = useState(false);
  const [pendingApprovalsCount, setPendingApprovalsCount] = useState<number | null>(null);
  const [securityOverview, setSecurityOverview] = useState<SecurityOverview | null>(null);
  const [cameraRequest, setCameraRequest] = useState<{
    kind: 'fit' | 'boss' | 'lounge' | 'restroom' | 'zone' | 'host';
    id?: string;
    seq: number;
  } | null>(null);

  const detailTrigger = useRef<HTMLElement | null>(null);
  const popupTrigger = useRef<HTMLElement | null>(null);
  const epoch = useRef(0);
  const active = useRef(false);
  const inFlight = useRef<Promise<void> | null>(null);
  const statsInFlight = useRef<Promise<void> | null>(null);

  const computeAnchor = useCallback((trigger: HTMLElement | null, point?: ScreenPoint): AnchorPoint => {
    const rootRect = rootRef.current?.getBoundingClientRect();
    const containerW = rootRect && rootRect.width > 0 ? rootRect.width : window.innerWidth || 1280;
    const containerH = rootRect && rootRect.height > 0 ? rootRect.height : window.innerHeight || 800;
    if (point && rootRect) {
      return {
        x: point.clientX - rootRect.left,
        y: point.clientY - rootRect.top,
        containerW,
        containerH,
      };
    }
    const btnRect = trigger?.getBoundingClientRect();
    if (!rootRect || !btnRect || (btnRect.width === 0 && btnRect.height === 0)) {
      return { x: containerW / 2, y: containerH / 3, containerW, containerH };
    }
    return {
      x: btnRect.right - rootRect.left,
      y: btnRect.top - rootRect.top + btnRect.height / 2,
      containerW,
      containerH,
    };
  }, []);

  const loadOptionalBossInbox = useCallback((generation: number) => {
    const accountEpoch = getSessionEpoch();
    void Promise.resolve(
      request.get('/v1/ai/chat/pending-approvals', { params: { status: 'pending' } }) as Promise<ApiResponse<Task[]>>,
    )
      .then(res => {
        if (!active.current || epoch.current !== generation || accountEpoch !== getSessionEpoch()) return;
        if (res?.code === 200 && Array.isArray(res.data)) setPendingApprovalsCount(res.data.length);
      })
      .catch(() => {
        // Optional enhancement.
      });
    void Promise.resolve(request.get('/v1/security/overview') as Promise<ApiResponse<SecurityOverview>>)
      .then(res => {
        if (!active.current || epoch.current !== generation || accountEpoch !== getSessionEpoch()) return;
        if (res?.code === 200 && res.data) setSecurityOverview(res.data);
      })
      .catch(() => {
        // Optional enhancement.
      });
  }, []);

  const reload = useCallback(() => {
    if (!active.current) return Promise.resolve();
    if (inFlight.current) return inFlight.current;
    const generation = epoch.current;
    setPending(true);
    const job = (async () => {
      try {
        const [hostsResult, clustersResult, statsResult] = await Promise.allSettled([
          getHostList().then(response => ({ response, observedAt: Date.now() })),
          getClusterList(),
          getDashboardStats(),
        ]);
        if (hostsResult.status !== 'fulfilled' || clustersResult.status !== 'fulfilled') throw new Error('Fleet unavailable');
        const hosts = data(hostsResult.value.response).map(host => ({
          ...host,
          heartbeatObservedAt: hostsResult.value.observedAt,
        }));
        const clusters = data(clustersResult.value);
        const details = new Map<number, ClusterDetailVO>();
        let cursor = 0;
        await Promise.all(
          Array.from({ length: Math.min(4, clusters.length) }, async () => {
            while (cursor < clusters.length && active.current && epoch.current === generation) {
              const cluster = clusters[cursor++];
              try {
                const detail = data(await getClusterDetail(cluster.id));
                if (detail.id === cluster.id) details.set(cluster.id, detail);
              } catch {
                /* Membership remains unconfirmed. */
              }
            }
          }),
        );
        if (!active.current || epoch.current !== generation) return;
        let stats: DashboardStats | null = null;
        let statsError = false;
        try {
          if (statsResult.status === 'fulfilled') stats = data(statsResult.value);
          else statsError = true;
        } catch {
          statsError = true;
        }
        setSnapshot({ hosts, clusters, details, stats, statsError, updated: Date.now() });
        setError(false);
        loadOptionalBossInbox(generation);
      } catch {
        if (active.current && epoch.current === generation) setError(true);
      } finally {
        if (active.current && epoch.current === generation) {
          setPending(false);
          setNow(Date.now());
        }
      }
    })();
    inFlight.current = job;
    void job.finally(() => {
      if (inFlight.current === job) inFlight.current = null;
    });
    return job;
  }, [loadOptionalBossInbox]);

  const retryStats = useCallback(() => {
    if (!active.current || statsInFlight.current) return statsInFlight.current ?? Promise.resolve();
    const generation = epoch.current;
    setStatsPending(true);
    const job = (async () => {
      try {
        const stats = data(await getDashboardStats());
        if (!active.current || epoch.current !== generation) return;
        setSnapshot(current => (current ? { ...current, stats, statsError: false, updated: Date.now() } : current));
      } catch {
        if (active.current && epoch.current === generation) setSnapshot(current => (current ? { ...current, statsError: true } : current));
      } finally {
        if (active.current && epoch.current === generation) setStatsPending(false);
      }
    })();
    statsInFlight.current = job;
    void job.finally(() => {
      if (statsInFlight.current === job) statsInFlight.current = null;
    });
    return job;
  }, []);

  useEffect(() => {
    active.current = true;
    const generation = ++epoch.current;
    let disposed = false;
    let timer: ReturnType<typeof setTimeout>;
    const unsubscribe = subscribeSessionEpoch(() => {
      active.current = false;
      epoch.current += 1;
      clearTimeout(timer);
      inFlight.current = null;
      statsInFlight.current = null;
      detailTrigger.current = null;
      popupTrigger.current = null;
      setSnapshot(null);
      setSelection(null);
      setPopupTarget(null);
      setPending(false);
      setError(false);
      setStatsPending(false);
      setPendingApprovalsCount(null);
      setSecurityOverview(null);
    });
    const poll = async () => {
      await reload();
      if (!disposed && active.current) timer = setTimeout(poll, 10_000);
    };
    void poll();
    return () => {
      disposed = true;
      active.current = false;
      epoch.current = generation + 1;
      inFlight.current = null;
      statsInFlight.current = null;
      clearTimeout(timer);
      unsubscribe();
    };
  }, [reload]);

  const changeView = (next: DashboardViewMode) => {
    setView(next);
    setPopupTarget(null);
    try {
      window.localStorage?.setItem(VIEW_STORAGE_KEY, next);
    } catch {
      // Ignore storage errors.
    }
  };

  const toggleMotion = () => {
    setMotionEnabled(prev => {
      const next = !prev;
      try {
        window.localStorage?.setItem(MOTION_STORAGE_KEY, next ? 'on' : 'off');
      } catch {
        // Ignore storage errors.
      }
      return next;
    });
  };

  const office = useMemo(
    () => buildOffice(snapshot?.hosts ?? [], snapshot?.clusters ?? [], snapshot?.details ?? new Map()),
    [snapshot?.clusters, snapshot?.details, snapshot?.hosts],
  );
  const summary = useMemo(() => summarizeOffice(office.hosts, now), [office.hosts, now]);
  const missionStats = snapshot && !snapshot.statsError ? snapshot.stats : null;
  const recentTasks: Task[] | null = missionStats?.tasksAvailable === true ? missionStats.recentTasks : null;
  const activeTaskHosts = useMemo(() => activeTaskHostIds(recentTasks), [recentTasks]);
  const bossMood = useMemo(() => computeBossMood(office.hosts, summary, recentTasks), [office.hosts, recentTasks, summary]);
  const hotCount = useMemo(
    () => office.hosts.filter(host => (hostHeat(host, now) ?? -1) >= 80).length,
    [office.hosts, now],
  );

  const orderedZones = useMemo(() => {
    const decorated = office.zones.map(zone => ({ zone, summary: summarizeZone(zone, now) }));
    decorated.sort((a, b) => Number(b.zone.hosts.length > 0) - Number(a.zone.hosts.length > 0));
    return decorated;
  }, [office.zones, now]);

  const matches = useMemo(() => {
    const search = query.trim().toLocaleLowerCase();
    const filtered = office.hosts.filter(host => {
      const matchesSearch =
        !search ||
        [host.id, host.hostname, host.ip, ...(office.memberships.get(host.id) ?? []).map(cluster => cluster.name)].some(
          value => value?.toLocaleLowerCase().includes(search),
        );
      if (!matchesSearch) return false;
      if (filter === 'all') return true;
      if (filter === 'attention') return needsAttention(host, now);
      if (filter === 'notOnline') return hostState(host, now) !== 'online';
      if (filter === 'hot') return (hostHeat(host, now) ?? -1) >= 80;
      return hostState(host, now) === filter;
    });
    return sortHosts(filtered, 'attention', now);
  }, [filter, now, office.hosts, office.memberships, query]);

  const visibleSlice = useMemo(() => matches.slice(0, visibleCount), [matches, visibleCount]);
  const visibleSet = useMemo(() => new Set(visibleSlice.map(host => host.id)), [visibleSlice]);

  const visibleZones = useMemo(
    () =>
      orderedZones
        .filter(
          ({ zone }) =>
            zone.hosts.some(host => visibleSet.has(host.id)) ||
            (!zone.hosts.length && !query.trim() && filter === 'all'),
        )
        .map(({ zone, summary: zoneSummary }) => ({
          zone,
          summary: zoneSummary,
          visibleHosts: sortHosts(
            zone.hosts.filter(host => visibleSet.has(host.id)),
            'attention',
            now,
          ),
        })),
    [filter, now, orderedZones, query, visibleSet],
  );

  const selectedHost =
    selection?.kind === 'host' ? (office.hosts.find(host => host.id === selection.id) as HostAddress | undefined) : undefined;
  const selectedZone = selection?.kind === 'cluster' ? office.zones.find(zone => zone.id === selection.id) : undefined;
  const selectedBoss = selection?.kind === 'boss';

  const activeHostId =
    selection?.kind === 'host' ? selection.id : popupTarget?.kind === 'host' ? popupTarget.hostId : null;
  const activeClusterId =
    selection?.kind === 'cluster' ? selection.id : popupTarget?.kind === 'cluster' ? popupTarget.clusterId : null;

  const isDarkSurface = (() => {
    const bg = (token.colorBgContainer || '').trim().toLowerCase();
    return bg.startsWith('#1') || bg.startsWith('#2') || bg.startsWith('#0');
  })();

  const themeTokens = useMemo(
    () => ({
      paper: token.colorBgContainer,
      ink: token.colorText,
      muted: token.colorTextSecondary,
      line: token.colorBorderSecondary,
      primary: token.colorPrimary,
      cool: token.colorSuccess,
      warm: token.colorWarning,
      hot: token.colorError,
      info: token.colorInfo,
    }),
    [token],
  );

  const styles = {
    '--office-paper': token.colorBgContainer,
    '--office-elevated': token.colorBgElevated,
    '--office-floor': token.colorFillQuaternary,
    '--office-ink': token.colorText,
    '--office-muted': token.colorTextSecondary,
    '--office-faint': token.colorTextTertiary,
    '--office-line': token.colorBorderSecondary,
    '--office-primary': token.colorPrimary,
    '--office-info': token.colorInfo,
    '--office-cool': token.colorSuccess,
    '--office-warm': token.colorWarning,
    '--office-hot': token.colorError,
    '--office-cool-bg': token.colorSuccessBg,
    '--office-cool-border': token.colorSuccessBorder,
    '--office-warm-bg': token.colorWarningBg,
    '--office-warm-border': token.colorWarningBorder,
    '--office-hot-bg': token.colorErrorBg,
    '--office-hot-border': token.colorErrorBorder,
    '--office-info-bg': token.colorInfoBg,
    '--office-info-border': token.colorInfoBorder,
    '--office-mono': token.fontFamilyCode,
  } as CSSProperties;

  const triggerJump = (kind: 'fit' | 'boss' | 'lounge' | 'restroom' | 'zone' | 'host', id?: string) => {
    setCameraRequest(prev => ({ kind, id, seq: (prev?.seq ?? 0) + 1 }));
  };

  const openPropPopup = (prop: PropKind, trigger: HTMLElement | null, point?: ScreenPoint) => {
    popupTrigger.current = trigger;
    setSelection(null);
    setPopupTarget({ kind: 'prop', prop, anchor: computeAnchor(trigger, point) });
  };

  const openBossPopup = (trigger: HTMLElement | null, point?: ScreenPoint) => {
    popupTrigger.current = trigger;
    setSelection(null);
    setPopupTarget({ kind: 'boss', anchor: computeAnchor(trigger, point) });
  };

  const openHostPopup = (hostId: string, trigger: HTMLElement | null, point?: ScreenPoint) => {
    popupTrigger.current = trigger;
    setSelection(null);
    setPopupTarget({ kind: 'host', hostId, anchor: computeAnchor(trigger, point) });
  };

  const openClusterPopup = (clusterId: number, trigger: HTMLElement | null, point?: ScreenPoint) => {
    popupTrigger.current = trigger;
    setSelection(null);
    setPopupTarget({ kind: 'cluster', clusterId, anchor: computeAnchor(trigger, point) });
  };

  const closePopup = useCallback(() => {
    const trigger = popupTrigger.current;
    setPopupTarget(null);
    trigger?.focus();
    if (trigger && typeof window !== 'undefined') {
      window.requestAnimationFrame(() => {
        if (!document.activeElement || document.activeElement === document.body) {
          trigger.focus();
        }
      });
    }
  }, []);

  return (
    <div
      ref={rootRef}
      className="office studio floor-app"
      style={styles}
      data-view={view}
      data-motion={motionEnabled ? 'on' : 'off'}
      data-surface={isDarkSurface ? 'dark' : 'light'}
    >
      {/* Minimal Floating Top Game HUD (with Game View / Card Board / Roster switcher) */}
      <GameHud
        hasSnapshot={Boolean(snapshot)}
        updatedAt={snapshot?.updated ?? null}
        pending={pending}
        totalHosts={office.hosts.length}
        visibleCount={visibleCount}
        matchedCount={matches.length}
        summary={summary}
        hotCount={hotCount}
        pendingApprovalsCount={pendingApprovalsCount}
        securityOverview={securityOverview}
        query={query}
        filter={filter}
        view={view}
        motionEnabled={motionEnabled}
        onQueryChange={val => {
          setQuery(val);
          setVisibleCount(48);
        }}
        onFilterChange={next => {
          setFilter(next);
          setVisibleCount(48);
        }}
        onViewChange={changeView}
        onToggleMotion={toggleMotion}
        onRefresh={() => void reload()}
        onJump={kind => triggerJump(kind)}
        onOpenGlobalAi={() => navigate('/ai/chat')}
        text={text}
      />

      {(error || (snapshot && snapshot.details.size !== snapshot.clusters.length)) && (
        <div className="floor-alerts">
          {error && (
            <Alert
              type="warning"
              showIcon
              title={text('error')}
              action={<Button size="small" onClick={() => void reload()}>{text('retry')}</Button>}
            />
          )}
          {snapshot && snapshot.details.size !== snapshot.clusters.length && (
            <Alert type="warning" showIcon title={text('partial')} />
          )}
        </div>
      )}

      {/* Main Stage: Game View (2D Living Floorplan) | Card Board (Metric Big-Screen) | Roster */}
      <main className="office-map floor-main" aria-busy={pending}>
        {!snapshot && pending ? (
          <div className="floor-center-state">
            <Spin />
            <p>{text('loadingBase')}</p>
          </div>
        ) : snapshot && !office.zones.length ? (
          <div className="floor-center-state">
            <Empty description={text('emptyBase')}>
              <Button href="/host" type="primary">{text('start')}</Button>
            </Empty>
          </div>
        ) : view === 'scene' ? (
          <>
            <OfficeWorld
              zones={visibleZones}
              allVisibleHosts={visibleSlice}
              memberships={office.memberships}
              activeTaskHosts={activeTaskHosts}
              bossMood={bossMood}
              summary={summary}
              totalHosts={office.hosts.length}
              stats={missionStats}
              recentTasks={recentTasks}
              pendingApprovalsCount={pendingApprovalsCount}
              securityUnresolved={securityOverview?.unresolvedFindings ?? null}
              selectedHostId={activeHostId}
              selectedClusterId={activeClusterId}
              bossSelected={selectedBoss || popupTarget?.kind === 'boss'}
              petCatSeq={petCatSeq}
              now={now}
              isDark={isDarkSurface}
              motionEnabled={motionEnabled}
              themeTokens={themeTokens}
              cameraRequest={cameraRequest}
              onSelectBoss={openBossPopup}
              onSelectProp={openPropPopup}
              onSelectZone={openClusterPopup}
              onChatZone={clusterId => navigate(conversationUrl('cluster', clusterId))}
              onSelectHost={openHostPopup}
              onDismissPopup={() => {
                if (popupTarget) closePopup();
              }}
              text={text}
            />
            {snapshot && matches.length === 0 && office.hosts.length > 0 && (
              <div className="floor-empty-filter">
                <Empty description={text('noMatches')} />
              </div>
            )}
            {visibleCount < matches.length && (
              <div className="floor-more-dock">
                <Button size="small" onClick={() => setVisibleCount(count => count + 48)}>
                  {text('showMore')} ({Math.min(visibleCount, matches.length)}/{matches.length})
                </Button>
              </div>
            )}
          </>
        ) : view === 'board' ? (
          <CardBoardView
            hasSnapshot={Boolean(snapshot)}
            hosts={office.hosts}
            zones={visibleZones}
            memberships={office.memberships}
            summary={summary}
            stats={missionStats}
            recentTasks={recentTasks}
            pendingApprovalsCount={pendingApprovalsCount}
            securityOverview={securityOverview}
            activeFilter={filter}
            visibleCount={visibleCount}
            matchedCount={matches.length}
            now={now}
            onFilterChange={next => {
              setFilter(next);
              setVisibleCount(48);
            }}
            onSelectHost={(hostId, trigger) => {
              detailTrigger.current = trigger;
              setSelection({ kind: 'host', id: hostId });
            }}
            onSelectCluster={(clusterId, trigger) => {
              detailTrigger.current = trigger;
              setSelection({ kind: 'cluster', id: clusterId });
            }}
            onNavigate={url => navigate(url)}
            onShowMore={() => setVisibleCount(count => count + 48)}
            text={text}
          />
        ) : (
          <div className="floor-roster-view">
            {visibleZones.map(({ zone, visibleHosts }) => {
              const zoneKey = zone.id === null ? 'ungrouped' : String(zone.id);
              const zoneLabel = zone.id === null ? text('ungrouped') : zone.name;
              return (
                <section key={zoneKey} className="floor-roster-group" data-testid={`office-zone-${zoneKey}`}>
                  <header className="floor-roster-head office-zone-header">
                    <h2>{zoneLabel}</h2>
                    {zone.id !== null && (
                      <button
                        type="button"
                        className="floor-sup-btn"
                        aria-label={`${zone.name} · ${text('zoneDetails')}`}
                        onClick={event => {
                          detailTrigger.current = event.currentTarget;
                          setSelection({ kind: 'cluster', id: zone.id! });
                        }}
                      >
                        <span>#{zone.id}</span>
                      </button>
                    )}
                  </header>
                  <div className="office-fleet-grid">
                    {visibleHosts.map(host => (
                      <EmployeeDesk
                        key={host.id}
                        host={host}
                        now={now}
                        zoneLabel={zoneLabel}
                        otherClusters={(office.memberships.get(host.id) ?? []).slice(1)}
                        selected={selection?.kind === 'host' && selection.id === host.id}
                        hasActiveTask={activeTaskHosts.has(host.id)}
                        onSelect={trigger => {
                          detailTrigger.current = trigger;
                          setSelection({ kind: 'host', id: host.id });
                        }}
                        text={text}
                      />
                    ))}
                  </div>
                </section>
              );
            })}
            {snapshot && matches.length === 0 && office.hosts.length > 0 && <Empty description={text('noMatches')} />}
            {visibleCount < matches.length && (
              <div className="office-load-more-wrap">
                <Button className="office-load-more" onClick={() => setVisibleCount(count => count + 48)}>
                  {text('showMore')}
                </Button>
              </div>
            )}
          </div>
        )}
      </main>

      {/* Unified In-Place Anchored Mini-Window right beside clicked Desk / Supervisor / Prop / Boss */}
      <AnchoredPopup
        target={popupTarget}
        hosts={office.hosts}
        zones={orderedZones}
        memberships={office.memberships}
        activeTaskHosts={activeTaskHosts}
        bossMood={bossMood}
        summary={summary}
        stats={missionStats}
        recentTasks={recentTasks}
        pendingApprovalsCount={pendingApprovalsCount}
        securityOverview={securityOverview}
        motionEnabled={motionEnabled}
        now={now}
        onClose={closePopup}
        onNavigate={url => navigate(url)}
        onSelectHost={hostId => {
          setPopupTarget(prev =>
            prev
              ? { kind: 'host', hostId, anchor: prev.anchor }
              : { kind: 'host', hostId, anchor: computeAnchor(null) },
          );
        }}
        onSelectCluster={clusterId => {
          setPopupTarget(prev =>
            prev
              ? { kind: 'cluster', clusterId, anchor: prev.anchor }
              : { kind: 'cluster', clusterId, anchor: computeAnchor(null) },
          );
        }}
        onSwitchToBoard={() => changeView('board')}
        onOpenBulletin={() => setBulletinOpen(true)}
        onToggleMotion={toggleMotion}
        onPetCat={() => setPetCatSeq(seq => seq + 1)}
        onExpandBossDrawer={() => {
          detailTrigger.current = popupTrigger.current;
          setPopupTarget(null);
          setSelection({ kind: 'boss' });
        }}
        onExpandHostDrawer={hostId => {
          detailTrigger.current = popupTrigger.current;
          setPopupTarget(null);
          setSelection({ kind: 'host', id: hostId });
        }}
        onExpandClusterDrawer={clusterId => {
          detailTrigger.current = popupTrigger.current;
          setPopupTarget(null);
          setSelection({ kind: 'cluster', id: clusterId });
        }}
        text={text}
      />

      {/* Floating Compact Bottom-Left Company Bulletin Dock */}
      <div className="floor-bulletin-dock" data-open={bulletinOpen}>
        <OpsBulletin
          hasSnapshot={Boolean(snapshot)}
          pending={pending}
          statsError={Boolean(snapshot?.statsError)}
          statsPending={statsPending}
          missionStats={missionStats}
          recentTasks={recentTasks}
          now={now}
          expanded={bulletinOpen}
          onToggleExpanded={() => setBulletinOpen(prev => !prev)}
          onReload={() => void reload()}
          onRetryStats={() => void retryStats()}
          text={text}
        />
      </div>

      {/* Right Slide-in Full Profile Drawer (Expanded 1h Sparkline / Card Board / Roster Inspector) */}
      <InspectorDrawer
        selectedHost={selectedHost}
        selectedZone={selectedZone}
        selectedBoss={selectedBoss}
        bossMood={bossMood}
        summary={summary}
        totalHosts={office.hosts.length}
        stats={missionStats}
        pendingApprovalsCount={pendingApprovalsCount}
        securityOverview={securityOverview}
        memberships={office.memberships}
        activeTaskHosts={activeTaskHosts}
        now={now}
        onClose={() => setSelection(null)}
        onClosedFocus={() => detailTrigger.current?.focus()}
        onNavigate={url => navigate(url)}
        onSelectHost={hostId => setSelection({ kind: 'host', id: hostId })}
        onSelectCluster={clusterId => setSelection({ kind: 'cluster', id: clusterId })}
        text={text}
      />
    </div>
  );
}
