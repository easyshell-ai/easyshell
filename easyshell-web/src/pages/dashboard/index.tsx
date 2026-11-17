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
import type { Agent, ApiResponse, ClusterDetailVO, ClusterVO, DashboardStats } from '../../types';
import { buildOffice, conversationUrl, hostHeat, hostMetrics, hostState, needsAttention, summarizeOffice } from './officeModel';
import { officeMessages } from './officeMessages';
import './office.css';

type Snapshot = { hosts: Agent[]; clusters: ClusterVO[]; details: Map<number, ClusterDetailVO>; stats: DashboardStats | null; updated: number };
type Selection = { kind: 'host'; id: string } | { kind: 'cluster'; id: number };
type HostAddress = Agent & { reportedIp?: string | null; connectionIp?: string | null; ipSource?: string | null };
type OfficeKey = keyof typeof officeMessages['zh-CN'];
const addressSources: Record<string, OfficeKey> = { agent_report: 'sourceAgent', connection: 'sourceConnection', legacy: 'sourceLegacy', unknown: 'unavailable' };
const addressScopes: Record<HostGeo['addressScope'], OfficeKey> = { public: 'scopePublic', private: 'scopePrivate', loopback: 'scopeLoopback', link_local: 'scopeLinkLocal', reserved: 'scopeReserved', invalid: 'scopeInvalid', unknown: 'unavailable' };
const geoReasons: Record<NonNullable<HostGeo['unknownReason']>, OfficeKey> = { NO_ADDRESS: 'geoNoAddress', INVALID_ADDRESS: 'geoInvalidAddress', NON_PUBLIC_ADDRESS: 'geoNonPublic', NO_OFFLINE_DATABASE: 'geoNoDatabase', UNTRUSTED_ADDRESS: 'geoUntrusted' };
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
  return <section aria-label={text('location')}>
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
  if (response.code !== 200 || response.data == null) throw new Error('Office request failed');
  return response.data;
}
export default function Dashboard() {
  const { token } = theme.useToken();
  const { t, i18n } = useTranslation();
  const navigate = useNavigate();
  const text = (key: keyof typeof officeMessages['zh-CN'], options?: Record<string, unknown>) => t(`office.${key}`, { defaultValue: officeMessages[i18n?.language?.startsWith('en') ? 'en-US' : 'zh-CN'][key], ...options });
  const [snapshot, setSnapshot] = useState<Snapshot | null>(null);
  const [pending, setPending] = useState(true);
  const [error, setError] = useState(false);
  const [now, setNow] = useState(() => Date.now());
  const [query, setQuery] = useState('');
  const [filter, setFilter] = useState('all');
  const [visibleCount, setVisibleCount] = useState(48);
  const [selection, setSelection] = useState<Selection | null>(null);
  const detailTrigger = useRef<HTMLButtonElement | null>(null);
  const [view, setView] = useState('scene');
  const epoch = useRef(0);
  const active = useRef(false);
  const inFlight = useRef<Promise<void> | null>(null);
  const reload = useCallback(() => {
    if (!active.current) return Promise.resolve();
    if (inFlight.current) return inFlight.current;
    const generation = epoch.current;
    setPending(true);
    const job = (async () => {
      try {
        const [hostsResult, clustersResult, statsResult] = await Promise.allSettled([getHostList().then(response => ({ response, observedAt: Date.now() })), getClusterList(), getDashboardStats()]);
        if (hostsResult.status !== 'fulfilled' || clustersResult.status !== 'fulfilled') throw new Error('Office unavailable');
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
        try { if (statsResult.status === 'fulfilled') stats = data(statsResult.value); } catch { /* Events unavailable. */ }
        setSnapshot({ hosts, clusters, details, stats, updated: Date.now() });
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
      detailTrigger.current = null;
      setSnapshot(null); setSelection(null);
      setPending(false); setError(false);
    });
    const poll = async () => { await reload(); if (!disposed && active.current) timer = setTimeout(poll, 10_000); };
    void poll();
    return () => { disposed = true; active.current = false; epoch.current = generation + 1; inFlight.current = null; clearTimeout(timer); unsubscribe(); };
  }, [reload]);
  const office = buildOffice(snapshot?.hosts ?? [], snapshot?.clusters ?? [], snapshot?.details ?? new Map());
  const summary = summarizeOffice(office.hosts, now);
  const matches = office.hosts.filter(host => {
    const search = query.trim().toLocaleLowerCase();
    return (!search || [host.id, host.hostname, host.ip, ...(office.memberships.get(host.id) ?? []).map(cluster => cluster.name)].some(value => value?.toLocaleLowerCase().includes(search))) &&
      (filter === 'all' || (filter === 'attention' ? needsAttention(host, now) : filter === 'notOnline' ? hostState(host, now) !== 'online' : hostState(host, now) === filter));
  });
  const visible = new Set(matches.slice(0, visibleCount).map(host => host.id));
  const extraText = (key: OfficeKey, defaultValue: string, options?: Record<string, unknown>) => text(key, { defaultValue: officeMessages[i18n?.language?.startsWith('en') ? 'en-US' : 'zh-CN'][key] ?? defaultValue, ...options });
  const selectedHost = selection?.kind === 'host' ? office.hosts.find(host => host.id === selection.id) : undefined;
  const selectedZone = selection?.kind === 'cluster' ? office.zones.find(zone => zone.id === selection.id) : undefined;
  const metricNames = [text('cpu'), text('memory'), text('disk')];
  const metrics = (host: Agent) => hostMetrics(host, now).map((value, index) => <span key={index}>{metricNames[index]} <strong>{value === null ? text('unavailable') : `${Number(value.toFixed(1))}%`}</strong></span>);
  const taskStates = ['taskPending', 'taskRunning', 'taskSuccess', 'taskPartial', 'taskFailed', 'taskTimeout'] as const;
  const styles = {
    '--office-paper': token.colorBgContainer, '--office-floor': token.colorFillQuaternary,
    '--office-ink': token.colorText, '--office-muted': token.colorTextSecondary,
    '--office-line': token.colorBorderSecondary, '--office-primary': token.colorPrimary,
    '--office-cool': token.colorSuccess, '--office-warm': token.colorWarning, '--office-hot': token.colorError,
    '--office-skin': token.colorWarningBg,
  } as CSSProperties;
  return <div className="office" style={styles} data-view={view}>
    <header className="office-header"><div><div className="office-eyebrow"><span className="office-live-dot" />{text('live')}</div><h1>{text('baseTitle')}</h1><p>{text('baseSubtitle')}</p></div>
      <Button icon={<ReloadOutlined />} loading={pending} onClick={() => void reload()}>{text('refreshBase')}</Button>
    </header>
    {error && <Alert type="warning" showIcon title={text('error')} />}
    {snapshot && snapshot.details.size !== snapshot.clusters.length && <Alert type="warning" showIcon title={text('partial')} />}
    <section className="office-overview" aria-label={extraText('overview', '运行总览')}><div className="office-control-heading"><strong>{extraText('overview', '运行总览')}</strong><span>{snapshot ? text('updated', { time: new Date(snapshot.updated).toLocaleTimeString() }) : text('loadingBase')}</span></div><div className="office-summary">
      <div><strong>{snapshot ? office.hosts.length : '—'}</strong><span>{text('racks')}</span></div>
      <div><strong>{snapshot ? summary.online : '—'}</strong><span>{text('online')}</span></div>
      <div><strong>{snapshot ? summary.notOnline : '—'}</strong><span>{extraText('notOnline', '非在线')}</span></div>
      <div><strong>{snapshot ? snapshot.clusters.length : '—'}</strong><span>{text('zones')}</span></div>
      <div><strong>{snapshot ? summary.attention : '—'}</strong><span>{text('attention')}</span></div>
      {summary.averages.map((average, index) => <div className="office-summary-metric" key={metricNames[index]}><strong>{snapshot && average !== null ? `${average.toFixed(1)}%` : text('unavailable')}</strong><span>{metricNames[index]} · {extraText('arithmeticAverageSamples', '算术均值 · 有效样本 {{count}}', { count: summary.counts[index] })}</span></div>)}
    </div></section>
    <div className="office-content"><main className="office-map" aria-busy={pending}>
      <div className="office-filters">
        <Button aria-pressed={view === 'list'} onClick={() => setView(value => value === 'scene' ? 'list' : 'scene')}>{text(view === 'scene' ? 'listView' : 'sceneView')}</Button>
        <Input.Search className="office-search" aria-label={extraText('searchHosts', '搜索主机或集群')} placeholder={extraText('searchHosts', '搜索主机或集群')} value={query} onChange={event => { setQuery(event.target.value); setVisibleCount(48); }} />
        <Select id="office-status-filter" className="office-status-filter" aria-label={extraText('filterStatus', '筛选状态')} value={filter} onChange={value => { setFilter(value); setVisibleCount(48); }} options={[
          { value: 'all', label: extraText('allHosts', '全部主机') }, { value: 'online', label: text('online') }, { value: 'notOnline', label: extraText('notOnline', '非在线') }, { value: 'attention', label: text('attention') },
        ]} />
        <span className="office-filter-count">{extraText('showingHosts', '显示 {{visible}} / {{total}} 台主机', { visible: Math.min(visibleCount, matches.length), total: matches.length })}</span>
      </div>
      <div className="office-map-heading"><span>{text('resourceUsage')}</span><div className="office-legend">{(['cool', 'warm', 'hot', 'noMetrics'] as const).map((key, index) => <span key={key}><i data-tone={key} />{text((['usageLow', 'usageMedium', 'usageHigh', 'noMetrics'] as const)[index])}</span>)}</div></div>
      {!snapshot && pending ? <div className="office-loading"><Spin /><p>{text('loadingBase')}</p></div> : null}
      {snapshot && !office.zones.length && <Empty description={text('emptyBase')}><Button href="/host" type="primary">{text('start')}</Button></Empty>}
      <div className="office-zones">{office.zones.filter(zone => zone.hosts.some(host => visible.has(host.id)) || (!zone.hosts.length && !query.trim() && filter === 'all')).sort((a, b) => Number(b.hosts.length > 0) - Number(a.hosts.length > 0)).map(zone => <section key={zone.id ?? 'ungrouped'} className="office-zone" data-empty={!zone.hosts.length} style={{ '--zone-racks': Math.min(3, Math.max(2, zone.hosts.filter(host => visible.has(host.id)).length)) } as CSSProperties} data-testid={`office-zone-${zone.id ?? 'ungrouped'}`}>
        <header className="office-zone-header"><div><h2>{zone.id === null ? text('ungrouped') : zone.name}</h2><span>{text('rackCount', { count: zone.hosts.length })}</span></div>{zone.id !== null ? <button type="button" className="office-zone-entry" onClick={event => { detailTrigger.current = event.currentTarget; setSelection({ kind: 'cluster', id: zone.id! }); }} aria-label={`${zone.name} · ${text('zoneDetails')}`}><span className="office-zone-number">#{zone.id}</span><ArrowRightOutlined /></button> : <span className="office-zone-number">○</span>}</header>
        {!zone.membershipKnown && <Tag>{text('unconfirmed')}</Tag>}
        <div className="office-room">
          <div className="office-desks">{zone.hosts.filter(host => visible.has(host.id)).map(host => {
            const heat = hostHeat(host, now);
            const tone = heat === null ? 'unknown' : heat >= 80 ? 'hot' : heat >= 50 ? 'warm' : 'cool';
            const state = hostState(host, now);
            const others = (office.memberships.get(host.id) ?? []).slice(1);
            return <button type="button" className="office-workstation" title={`${host.hostname || host.id}\n${text('ip')}: ${host.ip || text('unavailable')}\n${text('location')}: ${text('unavailable')}`} data-tone={tone} data-state={state} data-testid={`office-host-${host.id}`} key={host.id} onClick={event => { detailTrigger.current = event.currentTarget; setSelection({ kind: 'host', id: host.id }); }}>
              <div className="office-desk-scene" aria-hidden="true"><span className="office-floor-shadow" /><div className="office-rack"><div className="office-monitor"><span>{heat === null ? '?' : `${Math.round(heat)}%`}</span></div><span className="office-rack-slot" /><span className="office-rack-slot" /><span className="office-rack-slot" /></div>{tone === 'hot' && <span className="office-steam">!</span>}</div>
              <strong className="office-hostname">{host.hostname || host.id}</strong><span className="office-host-state"><i />{text(state)}</span>
              <div className="office-desk-metrics">{metrics(host)}</div>
              {others.length > 0 && <small className="office-other-clusters">{text('otherClusters', { names: others.map(cluster => cluster.name).join(', ') })}</small>}
            </button>;
          })}</div>
          {!zone.hosts.length && <p className="office-empty-room">{text('emptyZone')}</p>}
        </div>
      </section>)}</div>
      {snapshot && matches.length === 0 && office.hosts.length > 0 && <Empty description={extraText('noMatches', '没有匹配的主机')} />}
      {visibleCount < matches.length && <Button className="office-load-more" onClick={() => setVisibleCount(count => count + 48)}>{extraText('showMore', '显示更多')}</Button>}
      <p className="office-metrics-hint">{text('metricsHint')}</p>
    </main><aside className="office-events" data-testid="recent-tasks-card"><div className="office-events-heading"><span className="office-eyebrow">{text('eventsHint')}</span><h2>{text('taskActivity')}</h2></div>
      {snapshot?.stats?.tasksAvailable === true && snapshot.stats.recentTasks != null ? (snapshot.stats.recentTasks.length ? <ol>{snapshot.stats.recentTasks.slice(0, 8).map(task => <li key={task.id}><span className="office-event-dot" data-failed={task.status === 4} /><div><a href={`/task?taskId=${encodeURIComponent(task.id)}`}>{task.name || task.id}</a><span>{text(taskStates[task.status] ?? 'taskUnknown')}</span><time dateTime={task.createdAt}>{Number.isNaN(Date.parse(task.createdAt)) ? text('unavailable') : new Date(task.createdAt).toLocaleString()}</time></div></li>)}</ol> : <p>{text('noEvents')}</p>) : <p>{text('eventsUnavailable')}</p>}
      <a className="office-all-events" href="/task">{text('allEvents')} <ArrowRightOutlined /></a>
    </aside></div>
    <Drawer open={Boolean(selectedHost ?? selectedZone)} onClose={() => setSelection(null)} title={selectedHost?.hostname || selectedZone?.name} size={400} closeIcon={<span aria-label={text('close')}>×</span>}
      afterOpenChange={open => { if (!open) detailTrigger.current?.focus(); }}>
      {selectedHost && <div className="office-detail"><Tag>{text(hostState(selectedHost, now))}</Tag><p>{text('ip')}: {selectedHost.ip || text('unavailable')}</p><HostGeography key={selectedHost.id} host={selectedHost} /><div className="office-detail-metrics">{metrics(selectedHost)}</div><p>{text('heartbeat')}: {selectedHost.lastHeartbeat || text('unavailable')}</p><p>{text('metricsHint')}</p>
        {(office.memberships.get(selectedHost.id)?.length ?? 0) > 1 && <p>{text('otherClusters', { names: office.memberships.get(selectedHost.id)!.slice(1).map(cluster => cluster.name).join(', ') })}</p>}
        <p>{text('analysisHint')}</p><Button type="primary" icon={<MessageOutlined />} onClick={() => navigate(conversationUrl('host', selectedHost.id))}>{text('analyzeResource')}</Button><Button href={`/host/${encodeURIComponent(selectedHost.id)}`}>{text('details')}</Button></div>}
      {selectedZone && <div className="office-detail"><p>{text('analysisHint')}</p><p>{text('rackCount', { count: selectedZone.hosts.length })}</p>{!selectedZone.membershipKnown && <Tag>{text('unconfirmed')}</Tag>}<Button type="primary" icon={<MessageOutlined />} onClick={() => navigate(conversationUrl('cluster', selectedZone.id!))}>{text('analyzeResource')}</Button><Button href="/cluster">{text('details')}</Button></div>}
    </Drawer>
  </div>;
}
