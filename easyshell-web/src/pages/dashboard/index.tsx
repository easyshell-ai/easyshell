import { useCallback, useEffect, useRef, useState } from 'react';
import type { CSSProperties } from 'react';
import { Alert, Button, Drawer, Empty, Input, Select, Spin, Tag, theme } from 'antd';
import { ArrowRightOutlined, MessageOutlined, ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router-dom';
import { getDashboardStats, getHostList } from '../../api/host';
import { getClusterDetail, getClusterList } from '../../api/cluster';
import { getHostGeo } from '../../api/hostGeo';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';
import type { HostGeo } from '../../types/hostGeo';
import type { Agent, ApiResponse, ClusterDetailVO, ClusterVO, DashboardStats, Task } from '../../types';
import { buildOffice, conversationUrl, hostHeat, hostMetrics, hostState, needsAttention, summarizeOffice } from './officeModel';
import { officeMessages } from './officeMessages';
import './office.css';

type Snapshot = { hosts: Agent[]; clusters: ClusterVO[]; details: Map<number, ClusterDetailVO>; stats: DashboardStats | null; statsError: boolean; updated: number };
type Selection = { kind: 'host'; id: string } | { kind: 'cluster'; id: number };
type HostAddress = Agent & { reportedIp?: string | null; connectionIp?: string | null; ipSource?: string | null };
type OfficeKey = keyof typeof officeMessages['zh-CN'];
const addressSources: Record<string, OfficeKey> = { agent_report: 'sourceAgent', connection: 'sourceConnection', legacy: 'sourceLegacy', unknown: 'unavailable' };
const addressScopes: Record<HostGeo['addressScope'], OfficeKey> = { public: 'scopePublic', private: 'scopePrivate', loopback: 'scopeLoopback', link_local: 'scopeLinkLocal', reserved: 'scopeReserved', invalid: 'scopeInvalid', unknown: 'unavailable' };
const geoReasons: Record<NonNullable<HostGeo['unknownReason']>, OfficeKey> = { NO_ADDRESS: 'geoNoAddress', INVALID_ADDRESS: 'geoInvalidAddress', NON_PUBLIC_ADDRESS: 'geoNonPublic', NO_OFFLINE_DATABASE: 'geoNoDatabase', UNTRUSTED_ADDRESS: 'geoUntrusted' };
const taskStates: Record<number, OfficeKey> = { 0: 'taskPending', 1: 'taskRunning', 2: 'taskSuccess', 3: 'taskPartial', 4: 'taskFailed', 5: 'taskTimeout', 6: 'taskConfirmation' };
const taskTones: Record<number, string> = { 0: 'pending', 1: 'running', 2: 'success', 3: 'partial', 4: 'failed', 5: 'timeout', 6: 'pending' };
const stateTones: Record<string, string> = { online: 'online', offline: 'failed', unstable: 'warning', stale: 'warning', unknown: 'neutral' };
const ringRadius = 52;
const ringCircumference = 2 * Math.PI * ringRadius;
const clampPercent = (value: number) => Math.max(0, Math.min(100, value));

function HostGeography({ host }: { host: HostAddress }) {
  const { t, i18n } = useTranslation();
  const text = (key: OfficeKey) => t(`office.${key}`, { defaultValue: officeMessages[i18n?.language?.startsWith('en') ? 'en-US' : 'zh-CN'][key] });
  const [result, setResult] = useState<{ geo: HostGeo | null; status: 'loading' | 'ready' | 'unavailable' }>({ geo: null, status: 'loading' });
  useEffect(() => {
    let disposed = false;
    const accountEpoch = getSessionEpoch();
    const unsubscribe = subscribeSessionEpoch(() => {
      disposed = true;
      setResult({ geo: null, status: 'unavailable' });
    });
    void getHostGeo(host.id).then(response => {
      if (disposed || accountEpoch !== getSessionEpoch()) return;
      if (response.code !== 200 || !response.data || response.data.agentId !== host.id) throw new Error();
      setResult({ geo: response.data, status: 'ready' });
    }).catch(() => {
      if (!disposed && accountEpoch === getSessionEpoch()) setResult({ geo: null, status: 'unavailable' });
    });
    return () => { disposed = true; unsubscribe(); };
  }, [host.id]);
  const geo = result.geo;
  const located = geo?.source === 'offline_geoip' && geo.unknownReason === null;
  return <section className="office-geo" aria-label={text('location')}>
    <p>{text('reportedIp')}: {typeof host.reportedIp === 'string' && host.reportedIp || text('unavailable')}</p>
    <p>{text('connectionIp')}: {typeof host.connectionIp === 'string' && host.connectionIp || text('unavailable')}</p>
    <p>{text('ipSource')}: {text(addressSources[host.ipSource ?? ''] ?? 'unavailable')}</p>
    {result.status === 'loading' && <p role="status">{text('geoLoading')}</p>}
    {result.status === 'unavailable' && <p role="alert">{text('geoRequestUnavailable')}</p>}
    {geo && <>
      <p>{text('addressSource')}: {text(addressSources[geo.addressSource] ?? 'unavailable')}</p>
      <p>{text('addressScope')}: {text(addressScopes[geo.addressScope] ?? 'unavailable')}</p>
      <p>{text('location')}: {located ? [geo.countryCode, geo.region, geo.city].filter(Boolean).join(' / ') || text('unavailable') : text('unavailable')}</p>
      {!located && <p>{text(geo.unknownReason ? geoReasons[geo.unknownReason] ?? 'geoUnknown' : 'geoUnknown')}</p>}
    </>}
  </section>;
}
function data<T>(response: ApiResponse<T>): T {
  if (response.code !== 200 || response.data == null) throw new Error('Dashboard request failed');
  return response.data;
}
export default function Dashboard() {
  const { token } = theme.useToken();
  const { t, i18n } = useTranslation();
  const navigate = useNavigate();
  const text = (key: OfficeKey, options?: Record<string, unknown>) => t(`office.${key}`, { defaultValue: officeMessages[i18n?.language?.startsWith('en') ? 'en-US' : 'zh-CN'][key], ...options });
  const [snapshot, setSnapshot] = useState<Snapshot | null>(null);
  const [pending, setPending] = useState(true);
  const [error, setError] = useState(false);
  const [now, setNow] = useState(() => Date.now());
  const [query, setQuery] = useState('');
  const [filter, setFilter] = useState('all');
  const [visibleCount, setVisibleCount] = useState(48);
  const [selection, setSelection] = useState<Selection | null>(null);
  const [statsPending, setStatsPending] = useState(false);
  const detailTrigger = useRef<HTMLButtonElement | null>(null);
  const [view, setView] = useState('scene');
  const epoch = useRef(0);
  const active = useRef(false);
  const inFlight = useRef<Promise<void> | null>(null);
  const statsInFlight = useRef<Promise<void> | null>(null);
  const reload = useCallback(() => {
    if (!active.current) return Promise.resolve();
    if (inFlight.current) return inFlight.current;
    const generation = epoch.current;
    setPending(true);
    const job = (async () => {
      try {
        const [hostsResult, clustersResult, statsResult] = await Promise.allSettled([getHostList().then(response => ({ response, observedAt: Date.now() })), getClusterList(), getDashboardStats()]);
        if (hostsResult.status !== 'fulfilled' || clustersResult.status !== 'fulfilled') throw new Error('Fleet unavailable');
        const hosts = data(hostsResult.value.response).map(host => ({ ...host, heartbeatObservedAt: hostsResult.value.observedAt }));
        const clusters = data(clustersResult.value);
        const details = new Map<number, ClusterDetailVO>();
        let cursor = 0;
        await Promise.all(Array.from({ length: Math.min(4, clusters.length) }, async () => {
          while (cursor < clusters.length && active.current && epoch.current === generation) {
            const cluster = clusters[cursor++];
            try { const detail = data(await getClusterDetail(cluster.id)); if (detail.id === cluster.id) details.set(cluster.id, detail); } catch { /* Membership remains unconfirmed. */ }
          }
        }));
        if (!active.current || epoch.current !== generation) return;
        let stats: DashboardStats | null = null;
        let statsError = false;
        try {
          if (statsResult.status === 'fulfilled') stats = data(statsResult.value);
          else statsError = true;
        } catch { statsError = true; }
        setSnapshot({ hosts, clusters, details, stats, statsError, updated: Date.now() });
        setError(false);
      } catch {
        if (active.current && epoch.current === generation) setError(true);
      } finally {
        if (active.current && epoch.current === generation) { setPending(false); setNow(Date.now()); }
      }
    })();
    inFlight.current = job;
    void job.finally(() => { if (inFlight.current === job) inFlight.current = null; });
    return job;
  }, []);
  const retryStats = useCallback(() => {
    if (!active.current || statsInFlight.current) return statsInFlight.current ?? Promise.resolve();
    const generation = epoch.current;
    setStatsPending(true);
    const job = (async () => {
      try {
        const stats = data(await getDashboardStats());
        if (!active.current || epoch.current !== generation) return;
        setSnapshot(current => current ? { ...current, stats, statsError: false, updated: Date.now() } : current);
      } catch {
        if (active.current && epoch.current === generation) setSnapshot(current => current ? { ...current, statsError: true } : current);
      } finally {
        if (active.current && epoch.current === generation) setStatsPending(false);
      }
    })();
    statsInFlight.current = job;
    void job.finally(() => { if (statsInFlight.current === job) statsInFlight.current = null; });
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
      setSnapshot(null); setSelection(null);
      setPending(false); setError(false); setStatsPending(false);
    });
    const poll = async () => { await reload(); if (!disposed && active.current) timer = setTimeout(poll, 10_000); };
    void poll();
    return () => { disposed = true; active.current = false; epoch.current = generation + 1; inFlight.current = null; statsInFlight.current = null; clearTimeout(timer); unsubscribe(); };
  }, [reload]);
  const office = buildOffice(snapshot?.hosts ?? [], snapshot?.clusters ?? [], snapshot?.details ?? new Map());
  const summary = summarizeOffice(office.hosts, now);
  const matches = office.hosts.filter(host => {
    const search = query.trim().toLocaleLowerCase();
    return (!search || [host.id, host.hostname, host.ip, ...(office.memberships.get(host.id) ?? []).map(cluster => cluster.name)].some(value => value?.toLocaleLowerCase().includes(search))) &&
      (filter === 'all' || (filter === 'attention' ? needsAttention(host, now) : filter === 'notOnline' ? hostState(host, now) !== 'online' : hostState(host, now) === filter));
  });
  const visible = new Set(matches.slice(0, visibleCount).map(host => host.id));
  const selectedHost = selection?.kind === 'host' ? office.hosts.find(host => host.id === selection.id) : undefined;
  const selectedZone = selection?.kind === 'cluster' ? office.zones.find(zone => zone.id === selection.id) : undefined;
  const metricNames = [text('cpu'), text('memory'), text('disk')];
  const taskMoment = (value: string) => {
    const parsed = Date.parse(value);
    if (!Number.isFinite(parsed)) return null;
    const elapsed = Math.max(0, now - parsed);
    const relative = elapsed < 60_000 ? text('justNow')
      : elapsed < 3_600_000 ? text('minutesAgo', { count: Math.floor(elapsed / 60_000) })
        : elapsed < 86_400_000 ? text('hoursAgo', { count: Math.floor(elapsed / 3_600_000) })
          : text('daysAgo', { count: Math.floor(elapsed / 86_400_000) });
    return { relative, absolute: new Date(parsed).toLocaleString() };
  };
  const metrics = (host: Agent) => hostMetrics(host, now).map((value, index) => {
    const tone = value === null ? 'unknown' : value >= 80 ? 'hot' : value >= 50 ? 'warm' : 'cool';
    return <span key={index} className="office-meter" data-tone={tone}>
      <span className="office-meter-label">{metricNames[index]}</span>
      <span className="office-meter-track" aria-hidden="true"><i style={{ width: `${value === null ? 0 : value}%` }} /></span>
      <strong className="office-meter-value">{value === null ? text('unavailable') : `${Number(value.toFixed(1))}%`}</strong>
    </span>;
  });
  const missionStats = snapshot && !snapshot.statsError ? snapshot.stats : null;
  const recentTasks: Task[] | null = missionStats?.tasksAvailable === true ? missionStats.recentTasks : null;
  const readiness = snapshot && office.hosts.length ? Math.round(summary.online / office.hosts.length * 100) : null;
  const stateLabel = !snapshot ? text('syncing') : !office.hosts.length ? text('emptyBase') : summary.attention ? text('stateAttention', { count: summary.attention }) : text('stateNominal');
  const styles = {
    '--office-paper': token.colorBgContainer, '--office-elevated': token.colorBgElevated, '--office-floor': token.colorFillQuaternary,
    '--office-ink': token.colorText, '--office-muted': token.colorTextSecondary, '--office-faint': token.colorTextTertiary,
    '--office-line': token.colorBorderSecondary, '--office-primary': token.colorPrimary, '--office-info': token.colorInfo,
    '--office-cool': token.colorSuccess, '--office-warm': token.colorWarning, '--office-hot': token.colorError,
    '--office-cool-bg': token.colorSuccessBg, '--office-cool-border': token.colorSuccessBorder,
    '--office-warm-bg': token.colorWarningBg, '--office-warm-border': token.colorWarningBorder,
    '--office-hot-bg': token.colorErrorBg, '--office-hot-border': token.colorErrorBorder,
    '--office-info-bg': token.colorInfoBg, '--office-info-border': token.colorInfoBorder,
    '--office-mono': token.fontFamilyCode,
  } as CSSProperties;
  return <div className="office" style={styles} data-view={view}>
    <header className="office-header">
      <div className="office-header-main">
        <div className="office-eyebrow"><span className="office-live-dot" />{text('live')}<span className="office-eyebrow-sep">/</span>{snapshot ? text('updated', { time: new Date(snapshot.updated).toLocaleTimeString() }) : text('loadingBase')}</div>
        <h1>{text('baseTitle')}</h1>
        <p>{text('baseSubtitle')}</p>
      </div>
      <div className="office-header-side">
        <div className="office-command-state" data-tone={!snapshot ? 'neutral' : summary.attention ? 'warning' : 'online'}>
          <i aria-hidden="true" />
          <div><span>{text('fleetStatus')}</span><strong>{stateLabel}</strong></div>
        </div>
        <Button className="office-refresh" icon={<ReloadOutlined />} loading={pending} onClick={() => void reload()}>{text('refreshBase')}</Button>
      </div>
    </header>
    {error && <Alert type="warning" showIcon title={text('error')} action={<Button size="small" onClick={() => void reload()}>{text('retry')}</Button>} />}
    {snapshot && snapshot.details.size !== snapshot.clusters.length && <Alert type="warning" showIcon title={text('partial')} />}
    <section className="office-hero" aria-label={text('overview')}>
      <div className="office-readiness office-hud" data-tone={readiness === null ? 'neutral' : summary.attention ? 'warning' : 'online'}>
        <div className="office-ring">
          <svg viewBox="0 0 120 120" aria-hidden="true">
            <circle className="office-ring-track" cx="60" cy="60" r={ringRadius} />
            <circle className="office-ring-ticks" cx="60" cy="60" r="61" />
            <circle className="office-ring-value" cx="60" cy="60" r={ringRadius} style={{ strokeDasharray: `${readiness === null ? 0 : readiness / 100 * ringCircumference} ${ringCircumference}` }} />
          </svg>
          <div className="office-ring-label"><span>{text('readiness')}</span><strong>{readiness === null ? '—' : readiness}<small>{readiness === null ? '' : '%'}</small></strong><em>{snapshot ? `${summary.online} / ${office.hosts.length}` : text('syncing')}</em></div>
        </div>
        <div className="office-readiness-copy"><span className="office-kicker">{text('fleetStatus')}</span><strong>{stateLabel}</strong><span>{text('attention')} · {snapshot ? summary.attention : '—'}</span></div>
      </div>
      <div className="office-fleet-stats">
        <div className="office-fleet-stat office-hud" data-tone="online"><span>{text('fleetOnline')}</span><strong>{snapshot ? summary.online : '—'}<small>{snapshot ? ` / ${office.hosts.length}` : ''}</small></strong><div className="office-mini-bar"><i style={{ width: `${readiness ?? 0}%` }} /></div></div>
        <div className="office-fleet-stat office-hud" data-tone={summary.attention ? 'warning' : 'neutral'}><span>{text('attention')}</span><strong>{snapshot ? summary.attention : '—'}</strong><div className="office-mini-bar"><i style={{ width: `${snapshot && office.hosts.length ? summary.attention / office.hosts.length * 100 : 0}%` }} /></div></div>
        <div className="office-fleet-stat office-hud" data-tone="info"><span>{text('sectors')}</span><strong>{snapshot ? snapshot.clusters.length : '—'}</strong><div className="office-mini-bar"><i style={{ width: snapshot ? '100%' : '0%' }} /></div></div>
      </div>
      <div className="office-resources">
        {summary.averages.map((average, index) => {
          const value = average === null ? null : clampPercent(average);
          const tone = value === null ? 'unknown' : value >= 80 ? 'hot' : value >= 50 ? 'warm' : 'cool';
          return <div key={metricNames[index]} className="office-resource office-hud" data-tone={tone}>
            <span className="office-resource-label">{metricNames[index]}</span>
            <strong>{snapshot && value !== null ? `${Number(value.toFixed(1))}%` : text('unavailable')}</strong>
            <span className="office-bar" aria-hidden="true"><i style={{ width: `${value ?? 0}%` }} /></span>
            <small>{text('samples', { count: summary.counts[index] })}</small>
          </div>;
        })}
      </div>
    </section>
    <div className="office-deck">
      <main className="office-map" aria-busy={pending}>
        <div className="office-toolbar">
          <Input.Search className="office-search" aria-label={text('searchHosts')} placeholder={text('searchHosts')} value={query} onChange={event => { setQuery(event.target.value); setVisibleCount(48); }} />
          <Select id="office-status-filter" className="office-status-filter" aria-label={text('filterStatus')} value={filter} onChange={value => { setFilter(value); setVisibleCount(48); }} options={[
            { value: 'all', label: text('allHosts') }, { value: 'online', label: text('online') }, { value: 'notOnline', label: text('notOnline') }, { value: 'attention', label: text('attention') },
          ]} />
          <span className="office-filter-count">{text('showingHosts', { visible: Math.min(visibleCount, matches.length), total: matches.length })}</span>
          <div className="office-view-toggle" role="group" aria-label={text('viewMode')}>
            <button type="button" aria-pressed={view === 'scene'} onClick={() => setView('scene')}>{text('sceneView')}</button>
            <button type="button" aria-pressed={view === 'list'} onClick={() => setView('list')}>{text('listView')}</button>
          </div>
        </div>
        <div className="office-map-heading"><span>{text('resourceUsage')}</span><div className="office-legend">{(['cool', 'warm', 'hot', 'noMetrics'] as const).map((key, index) => <span key={key}><i data-tone={key} />{text((['usageLow', 'usageMedium', 'usageHigh', 'noMetrics'] as const)[index])}</span>)}</div></div>
        {!snapshot && pending ? <div className="office-loading"><Spin /><p>{text('loadingBase')}</p></div> : null}
        {snapshot && !office.zones.length && <Empty className="office-empty-base" description={text('emptyBase')}><Button href="/host" type="primary">{text('start')}</Button></Empty>}
        <div className="office-sectors">{office.zones.filter(zone => zone.hosts.some(host => visible.has(host.id)) || (!zone.hosts.length && !query.trim() && filter === 'all')).sort((a, b) => Number(b.hosts.length > 0) - Number(a.hosts.length > 0)).map((zone, index) => {
          const zoneLabel = zone.id === null ? text('ungrouped') : zone.name;
          return <section key={zone.id ?? 'ungrouped'} className="office-zone" data-empty={!zone.hosts.length} data-testid={`office-zone-${zone.id ?? 'ungrouped'}`}>
            <header className="office-zone-header">
              <div className="office-sector-id"><span className="office-sector-code">{zone.id === null ? '—' : `${text('sector')} ${String(index + 1).padStart(2, '0')}`}</span><div><h2>{zoneLabel}</h2><small>{text('rackCount', { count: zone.hosts.length })}</small></div></div>
              {zone.id !== null ? <button type="button" className="office-zone-entry" onClick={event => { detailTrigger.current = event.currentTarget; setSelection({ kind: 'cluster', id: zone.id! }); }} aria-label={`${zone.name} · ${text('zoneDetails')}`}><span className="office-zone-number">#{zone.id}</span><ArrowRightOutlined /></button> : <span className="office-zone-number">—</span>}
            </header>
            {!zone.membershipKnown && <Tag className="office-unconfirmed">{text('unconfirmed')}</Tag>}
            <div className="office-fleet-grid">
              {zone.hosts.filter(host => visible.has(host.id)).map(host => {
                const heat = hostHeat(host, now);
                const tone = heat === null ? 'unknown' : heat >= 80 ? 'hot' : heat >= 50 ? 'warm' : 'cool';
                const state = hostState(host, now);
                const memberships = office.memberships.get(host.id) ?? [];
                const others = memberships.slice(1);
                return <button type="button" className="office-host-card" title={`${host.hostname || host.id}\n${text('ip')}: ${host.ip || text('unavailable')}\n${text(state)} · ${zoneLabel}`} data-tone={tone} data-state={state} data-selected={selection?.kind === 'host' && selection.id === host.id} data-testid={`office-host-${host.id}`} key={host.id} onClick={event => { detailTrigger.current = event.currentTarget; setSelection({ kind: 'host', id: host.id }); }}>
                  <span className="office-host-card-head">
                    <span className="office-host-state" data-tone={stateTones[state] ?? 'neutral'}><i />{text(state)}</span>
                    <span className="office-host-heat" data-tone={tone}>{heat === null ? '—' : `${Math.round(heat)}%`}<small>{text('peak')}</small></span>
                  </span>
                  <span className="office-host-identity"><strong className="office-hostname">{host.hostname || host.id}</strong><span className="office-host-ip">{host.ip || text('unavailable')}</span></span>
                  <span className="office-meters">{metrics(host)}</span>
                  <span className="office-host-card-foot"><span className="office-host-sector">{zoneLabel}</span>{others.length > 0 && <span className="office-host-more" title={text('otherClusters', { names: others.map(cluster => cluster.name).join(', ') })}>+{others.length}</span>}<ArrowRightOutlined /></span>
                </button>;
              })}
            </div>
            {!zone.hosts.length && <div className="office-empty-room"><span className="office-empty-reticle" aria-hidden="true" />{text('emptyZone')}</div>}
          </section>;
        })}</div>
        {snapshot && matches.length === 0 && office.hosts.length > 0 && <Empty description={text('noMatches')} />}
        {visibleCount < matches.length && <div className="office-load-more-wrap"><Button className="office-load-more" onClick={() => setVisibleCount(count => count + 48)}>{text('showMore')}</Button></div>}
        <p className="office-metrics-hint">{text('metricsHint')}</p>
      </main>
      <aside className="office-events" data-testid="recent-tasks-card">
        <div className="office-feed-heading">
          <div><span className="office-kicker">{text('eventsHint')}</span><h2>{text('taskActivity')}</h2></div>
          <span className="office-feed-live"><i />{text('live')}</span>
        </div>
        {missionStats && recentTasks ? <>
          <div className="office-feed-stats">
            <div className="office-feed-stat"><span>{text('todayMissions')}</span><strong>{missionStats.todayTasks ?? '—'}</strong></div>
            <div className="office-feed-stat"><span>{text('successRate')}</span><strong>{missionStats.taskSuccessRate == null ? '—' : `${Number(missionStats.taskSuccessRate.toFixed(1))}%`}</strong></div>
          </div>
          {recentTasks.length ? <ol className="office-event-list">{recentTasks.slice(0, 8).map(task => {
            const tone = taskTones[task.status] ?? 'unknown';
            const moment = taskMoment(task.createdAt);
            return <li key={task.id} className="office-event" data-tone={tone} data-failed={task.status === 4} data-testid={`task-event-${task.id}`}>
              <span className="office-event-rail" aria-hidden="true" />
              <div className="office-event-body">
                <div className="office-event-top"><span className="office-event-chip">{text(taskStates[task.status] ?? 'taskUnknown')}</span><time dateTime={task.createdAt} title={moment?.absolute}>{moment?.relative ?? text('unavailable')}</time></div>
                <a href={`/task?taskId=${encodeURIComponent(task.id)}`}>{task.name || task.id}</a>
                <small className="office-event-absolute">{moment?.absolute ?? text('unavailable')}</small>
              </div>
            </li>;
          })}</ol> : <div className="office-feed-empty"><p>{text('noEvents')}</p></div>}
        </> : null}
        {!snapshot && pending ? <div className="office-feed-loading"><Spin size="small" /><p>{text('loadingBase')}</p></div> : null}
        {!snapshot && !pending ? <div className="office-feed-state" data-tone="error" role="status"><strong>{text('eventsUnavailable')}</strong><Button size="small" icon={<ReloadOutlined />} onClick={() => void reload()} data-testid="task-activity-retry">{text('retry')}</Button></div> : null}
        {snapshot?.statsError ? <div className="office-feed-state" data-tone="error" role="status"><strong>{text('eventsFailed')}</strong><Button size="small" icon={<ReloadOutlined />} loading={statsPending} onClick={() => void retryStats()} data-testid="task-activity-retry">{text('retry')}</Button></div> : null}
        {snapshot && !snapshot.statsError && !recentTasks ? <div className="office-feed-state" data-tone="warning" role="status"><strong>{text('eventsUnavailable')}</strong><Button size="small" icon={<ReloadOutlined />} loading={statsPending} onClick={() => void retryStats()} data-testid="task-activity-retry">{text('retry')}</Button></div> : null}
        <a className="office-all-events" href="/task"><span>{text('allEvents')}</span><ArrowRightOutlined /></a>
      </aside>
    </div>
    <Drawer open={Boolean(selectedHost ?? selectedZone)} onClose={() => setSelection(null)} title={selectedHost?.hostname || selectedZone?.name} size={400} closeIcon={<span aria-label={text('close')}>×</span>}
      afterOpenChange={open => { if (!open) detailTrigger.current?.focus(); }}>
      {selectedHost && <div className="office-detail">
        <div className="office-detail-head"><Tag className="office-state-tag" data-tone={stateTones[hostState(selectedHost, now)] ?? 'neutral'}>{text(hostState(selectedHost, now))}</Tag><p>{text('ip')}: {selectedHost.ip || text('unavailable')}</p></div>
        <HostGeography key={selectedHost.id} host={selectedHost} />
        <div className="office-detail-metrics">{metrics(selectedHost)}</div>
        <div className="office-detail-meta"><p>{text('heartbeat')}: {selectedHost.lastHeartbeat || text('unavailable')}</p><p>{text('metricsHint')}</p></div>
        {(office.memberships.get(selectedHost.id)?.length ?? 0) > 1 && <p className="office-detail-other">{text('otherClusters', { names: office.memberships.get(selectedHost.id)!.slice(1).map(cluster => cluster.name).join(', ') })}</p>}
        <p>{text('analysisHint')}</p>
        <div className="office-detail-actions"><Button type="primary" icon={<MessageOutlined />} onClick={() => navigate(conversationUrl('host', selectedHost.id))}>{text('analyzeResource')}</Button><Button href={`/host/${encodeURIComponent(selectedHost.id)}`}>{text('details')}</Button></div>
      </div>}
      {selectedZone && <div className="office-detail">
        <div className="office-detail-head"><span className="office-kicker">{text('sector')} #{selectedZone.id}</span><p>{text('rackCount', { count: selectedZone.hosts.length })}</p></div>
        {!selectedZone.membershipKnown && <Tag>{text('unconfirmed')}</Tag>}
        <p>{text('analysisHint')}</p>
        <div className="office-detail-actions"><Button type="primary" icon={<MessageOutlined />} onClick={() => navigate(conversationUrl('cluster', selectedZone.id!))}>{text('analyzeResource')}</Button><Button href="/cluster">{text('details')}</Button></div>
      </div>}
    </Drawer>
  </div>;
}
