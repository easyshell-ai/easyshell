import { useCallback, useEffect, useRef, useState } from 'react';
import type { CSSProperties } from 'react';
import { Alert, Button, Drawer, Empty, Spin, Tag, theme } from 'antd';
import { ArrowRightOutlined, MessageOutlined, ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router-dom';
import { getDashboardStats, getHostList } from '../../api/host';
import { getClusterDetail, getClusterList } from '../../api/cluster';
import { getHostGeo } from '../../api/hostGeo';
import { resolveResourceAgent } from '../../api/resourceAgent';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';
import type { HostGeo } from '../../types/hostGeo';
import type { Agent, ApiResponse, ClusterDetailVO, ClusterVO, DashboardStats } from '../../types';
import { buildOffice, hostHeat, hostMetrics, hostState } from './officeModel';
import ResourceConversationPicker from '../../components/resource-chat/ResourceConversationPicker';
import type { ResourceLocator } from '../../components/resource-chat/useResourceConversations';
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
  const { t } = useTranslation();
  const text = (key: OfficeKey) => t(`office.${key}`, { defaultValue: officeMessages['zh-CN'][key] });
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
function Person({ supervisor = false }: { supervisor?: boolean }) {
  return <svg className="office-person" viewBox="0 0 100 110" aria-hidden="true">
    <ellipse cx="50" cy="101" rx="30" ry="5" fill="currentColor" opacity=".1" />
    <path d="M35 81 32 99M65 81 68 99" stroke="var(--office-ink)" strokeWidth="7" strokeLinecap="round" />
    <path d="M27 76Q24 48 50 48T73 76Z" fill="currentColor" />
    <path d="m29 58-9 20m51-20 9 20" stroke="currentColor" strokeWidth="9" strokeLinecap="round" />
    <circle cx="50" cy="31" r="19" fill="var(--office-skin)" />
    <path d="M31 29Q26 6 50 9T69 30L61 21Q44 30 35 21Z" fill="var(--office-ink)" />
    <circle cx="44" cy="32" r="1.6" fill="var(--office-ink)" /><circle cx="57" cy="32" r="1.6" fill="var(--office-ink)" />
    <path d="M46 40q5 4 10-1" fill="none" stroke="var(--office-ink)" strokeWidth="1.5" strokeLinecap="round" />
    {supervisor && <><path d="m47 52 3 6 4-6-2 17h-4Z" fill="var(--office-paper)" /><rect x="37" y="28" width="12" height="9" rx="3" fill="none" stroke="var(--office-ink)" /><rect x="52" y="28" width="12" height="9" rx="3" fill="none" stroke="var(--office-ink)" /></>}
  </svg>;
}
export default function Dashboard() {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const navigate = useNavigate();
  const text = (key: keyof typeof officeMessages['zh-CN'], options?: Record<string, unknown>) => t(`office.${key}`, { defaultValue: officeMessages['zh-CN'][key], ...options });
  const [snapshot, setSnapshot] = useState<Snapshot | null>(null);
  const [pending, setPending] = useState(true);
  const [error, setError] = useState(false);
  const [now, setNow] = useState(() => Date.now());
  const [selection, setSelection] = useState<Selection | null>(null);
  const [conversationLocator, setConversationLocator] = useState<ResourceLocator | null>(null);
  const [conversationOpen, setConversationOpen] = useState(false);
  const [groupPending, setGroupPending] = useState(false);
  const [groupError, setGroupError] = useState(false);
  const groupRequest = useRef(0);
  useEffect(() => () => { groupRequest.current += 1; }, []);
  const openGroup = async (locator: ResourceLocator) => {
    const requestId = ++groupRequest.current;
    const accountEpoch = getSessionEpoch();
    setGroupPending(true); setGroupError(false);
    try {
      const response = await resolveResourceAgent({ resourceType: locator.type, resourceId: locator.id });
      if (requestId !== groupRequest.current || accountEpoch !== getSessionEpoch()) return;
      const resource = data(response);
      if (resource.resourceType !== locator.type || resource.resourceId !== locator.id || !resource.id || resource.id.length > 64 || resource.id.trim() !== resource.id) throw new Error();
      navigate(`/ai/team?${new URLSearchParams({ resourceAgentId: resource.id, from: 'office' })}`);
    } catch {
      if (requestId === groupRequest.current && accountEpoch === getSessionEpoch()) setGroupError(true);
    } finally {
      if (requestId === groupRequest.current) setGroupPending(false);
    }
  };
  const detailTrigger = useRef<HTMLButtonElement | null>(null);
  const nextConversation = useRef<ResourceLocator | null>(null);
  const openConversation = (locator: ResourceLocator) => {
    nextConversation.current = locator;
    setSelection(null);
  };
  const epoch = useRef(0);
  const active = useRef(false);
  const inFlight = useRef<Promise<void> | null>(null);
  const reload = useCallback(() => {
    if (inFlight.current) return inFlight.current;
    const generation = epoch.current;
    setPending(true);
    const job = (async () => {
      try {
        const [hostsResult, clustersResult, statsResult] = await Promise.allSettled([getHostList(), getClusterList(), getDashboardStats()]);
        if (hostsResult.status !== 'fulfilled' || clustersResult.status !== 'fulfilled') throw new Error('Office unavailable');
        const hosts = data(hostsResult.value);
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
    const poll = async () => { await reload(); if (!disposed) timer = setTimeout(poll, 10_000); };
    void poll();
    return () => { disposed = true; active.current = false; epoch.current = generation + 1; inFlight.current = null; clearTimeout(timer); };
  }, [reload]);
  const office = buildOffice(snapshot?.hosts ?? [], snapshot?.clusters ?? [], snapshot?.details ?? new Map());
  const selectedHost = selection?.kind === 'host' ? office.hosts.find(host => host.id === selection.id) : undefined;
  const selectedZone = selection?.kind === 'cluster' ? office.zones.find(zone => zone.id === selection.id) : undefined;
  const metricNames = [text('cpu'), text('memory'), text('disk')];
  const metrics = (host: Agent) => hostMetrics(host, now).map((value, index) => <span key={index}>{metricNames[index]} <strong>{value === null ? text('unavailable') : `${value.toFixed(1)}%`}</strong></span>);
  const taskStates = ['taskPending', 'taskRunning', 'taskSuccess', 'taskPartial', 'taskFailed', 'taskTimeout'] as const;
  const styles = {
    '--office-paper': token.colorBgContainer, '--office-floor': token.colorFillQuaternary,
    '--office-ink': token.colorText, '--office-muted': token.colorTextSecondary,
    '--office-line': token.colorBorderSecondary, '--office-primary': token.colorPrimary,
    '--office-cool': token.colorSuccess, '--office-warm': token.colorWarning, '--office-hot': token.colorError,
    '--office-skin': token.colorWarningBg,
  } as CSSProperties;
  return <div className="office" style={styles}>
    <header className="office-header"><div><div className="office-eyebrow"><span className="office-live-dot" />{text('live')}</div><h1>{text('title')}</h1><p>{text('subtitle')}</p></div>
      <Button icon={<ReloadOutlined />} loading={pending} onClick={() => void reload()}>{text('refresh')}</Button>
    </header>
    {error && <Alert type="warning" showIcon title={text('error')} />}
    {snapshot && snapshot.details.size !== snapshot.clusters.length && <Alert type="warning" showIcon title={text('partial')} />}
    <div className="office-summary">
      <div><strong>{snapshot ? office.hosts.length : '—'}</strong><span>{text('hosts')}</span></div>
      <div><strong>{snapshot ? snapshot.clusters.length : '—'}</strong><span>{text('clusters')}</span></div>
      <div><strong>{snapshot ? office.hosts.filter(host => hostState(host, now) !== 'online' || hostMetrics(host, now).some(value => value === null) || (hostHeat(host, now) ?? 0) >= 80).length : '—'}</strong><span>{text('attention')}</span></div>
      <p>{snapshot ? text('updated', { time: new Date(snapshot.updated).toLocaleTimeString() }) : text('loading')}</p>
    </div>
    <div className="office-content"><main className="office-map" aria-busy={pending}>
      <div className="office-map-heading"><span>{text('legend')}</span><div className="office-legend">{(['cool', 'warm', 'hot', 'noMetrics'] as const).map(key => <span key={key}><i data-tone={key} />{text(key)}</span>)}</div></div>
      {!snapshot && pending ? <div className="office-loading"><Spin /><p>{text('loading')}</p></div> : null}
      {snapshot && !office.zones.length && <Empty description={text('empty')}><Button href="/host" type="primary">{text('start')}</Button></Empty>}
      <div className="office-zones">{office.zones.map(zone => <section key={zone.id ?? 'ungrouped'} className="office-zone" data-testid={`office-zone-${zone.id ?? 'ungrouped'}`}>
        <header className="office-zone-header"><div><h2>{zone.id === null ? text('ungrouped') : zone.name}</h2><span>{text('members', { count: zone.hosts.length })}</span></div><span className="office-zone-number">{zone.id === null ? '○' : `#${zone.id}`}</span></header>
        {!zone.membershipKnown && <Tag>{text('unconfirmed')}</Tag>}
        <div className="office-room">
          {zone.id !== null && <button type="button" className="office-supervisor" onClick={event => { detailTrigger.current = event.currentTarget; setSelection({ kind: 'cluster', id: zone.id! }); }} aria-label={`${zone.name} · ${text('supervisor')}`}><Person supervisor /><span><strong>{text('supervisor')}</strong><small>{zone.name}</small></span><MessageOutlined /></button>}
          <div className="office-desks">{zone.hosts.map(host => {
            const heat = hostHeat(host, now);
            const tone = heat === null ? 'unknown' : heat >= 80 ? 'hot' : heat >= 50 ? 'warm' : 'cool';
            const state = hostState(host, now);
            const others = (office.memberships.get(host.id) ?? []).slice(1);
            return <button type="button" className="office-workstation" title={`${host.hostname || host.id}\n${text('ip')}: ${host.ip || text('unavailable')}\n${text('location')}: ${text('unavailable')}`} data-tone={tone} data-testid={`office-host-${host.id}`} key={host.id} onClick={event => { detailTrigger.current = event.currentTarget; setSelection({ kind: 'host', id: host.id }); }}>
              <div className="office-desk-scene"><Person /><div className="office-monitor"><span>{heat === null ? '?' : `${Math.round(heat)}%`}</span><i /></div><div className="office-desk-top" /><span className="office-mug" />{tone === 'hot' && <span className="office-steam" aria-hidden="true">〰</span>}</div>
              <strong className="office-hostname">{host.hostname || host.id}</strong><span className="office-host-state"><i />{text(state)}</span>
              <div className="office-desk-metrics">{metrics(host)}</div>
              {others.length > 0 && <small className="office-other-clusters">{text('otherClusters', { names: others.map(cluster => cluster.name).join(', ') })}</small>}
            </button>;
          })}</div>
          {!zone.hosts.length && <p className="office-empty-room">{text('emptyCluster')}</p>}
        </div>
      </section>)}</div>
      <p className="office-metrics-hint">{text('metricsHint')}</p>
    </main><aside className="office-events" data-testid="recent-tasks-card"><div className="office-events-heading"><span className="office-eyebrow">{text('eventsHint')}</span><h2>{text('events')}</h2></div>
      {snapshot?.stats?.tasksAvailable === true && snapshot.stats.recentTasks != null ? (snapshot.stats.recentTasks.length ? <ol>{snapshot.stats.recentTasks.map(task => <li key={task.id}><span className="office-event-dot" data-failed={task.status === 3} /><div><a href={`/task?taskId=${encodeURIComponent(task.id)}`}>{task.name || task.id}</a><span>{text(taskStates[task.status] ?? 'taskUnknown')}</span><time dateTime={task.createdAt}>{Number.isNaN(Date.parse(task.createdAt)) ? text('unavailable') : new Date(task.createdAt).toLocaleString()}</time></div></li>)}</ol> : <p>{text('noEvents')}</p>) : <p>{text('eventsUnavailable')}</p>}
      <a className="office-all-events" href="/task">{text('allEvents')} <ArrowRightOutlined /></a>
    </aside></div>
    <Drawer open={Boolean(selectedHost ?? selectedZone)} onClose={() => { groupRequest.current += 1; setGroupPending(false); setGroupError(false); setSelection(null); }} title={selectedHost?.hostname || selectedZone?.name} size={400} closeIcon={<span aria-label={text('close')}>×</span>}
      afterOpenChange={open => {
        if (!open && nextConversation.current) {
          setConversationLocator(nextConversation.current);
          setConversationOpen(true);
          nextConversation.current = null;
        }
      }}>
      {groupError && <Alert type="error" title={t('teamPage.resourceUnavailable', { defaultValue: '无法验证资源，请返回办公室重试。' })} />}
      {selectedHost && <div className="office-detail"><Tag>{text(hostState(selectedHost, now))}</Tag><p>{text('ip')}: {selectedHost.ip || text('unavailable')}</p><HostGeography key={selectedHost.id} host={selectedHost} /><div className="office-detail-metrics">{metrics(selectedHost)}</div><p>{text('heartbeat')}: {selectedHost.lastHeartbeat || text('unavailable')}</p><p>{text('metricsHint')}</p>
        {(office.memberships.get(selectedHost.id)?.length ?? 0) > 1 && <p>{text('otherClusters', { names: office.memberships.get(selectedHost.id)!.slice(1).map(cluster => cluster.name).join(', ') })}</p>}
        <Button type="primary" icon={<MessageOutlined />} onClick={() => openConversation({ type: 'HOST', id: selectedHost.id })}>{text('chatHost')}</Button><Button loading={groupPending} onClick={() => void openGroup({ type: 'HOST', id: selectedHost.id })}>{t('teamPage.createBound', { defaultValue: '创建资源协作群' })}</Button><Button href={`/host/${encodeURIComponent(selectedHost.id)}`}>{text('details')}</Button></div>}
      {selectedZone && <div className="office-detail"><p>{text('supervisorHint')}</p><p>{text('members', { count: selectedZone.hosts.length })}</p>{!selectedZone.membershipKnown && <Tag>{text('unconfirmed')}</Tag>}<Button type="primary" icon={<MessageOutlined />} onClick={() => openConversation({ type: 'CLUSTER', id: String(selectedZone.id) })}>{text('chatCluster')}</Button><Button loading={groupPending} onClick={() => void openGroup({ type: 'CLUSTER', id: String(selectedZone.id) })}>{t('teamPage.createBound', { defaultValue: '创建资源协作群' })}</Button><Button href="/cluster">{text('details')}</Button></div>}
    </Drawer>
    {conversationLocator && <ResourceConversationPicker open={conversationOpen} onClose={() => setConversationOpen(false)} locator={conversationLocator}
      onAfterClose={() => { setConversationLocator(null); detailTrigger.current?.focus(); }}
      onSelect={sessionId => {
        setConversationOpen(false);
        navigate(`/ai/chat?${new URLSearchParams({ session: sessionId, from: 'office' })}`);
      }} />}
  </div>;
}
