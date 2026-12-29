import { useEffect, useState } from 'react';
import { Button, Drawer, Tag, Tooltip } from 'antd';
import { CheckSquareOutlined, CodeOutlined, MessageOutlined, SafetyCertificateOutlined } from '@ant-design/icons';
import { getHostGeo } from '../../../api/hostGeo';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import type { HostGeo } from '../../../types/hostGeo';
import type { Agent, ClusterVO, DashboardStats } from '../../../types';
import type { SecurityOverview } from '../../../api/security';
import {
  conversationUrl,
  employeeAppearance,
  employeeLocation,
  employeeMood,
  formatMemoryCompact,
  hostBottleneck,
  hostHeat,
  hostMetrics,
  hostOsBadge,
  hostState,
  summarizeZone,
} from '../officeModel';
import type { BossMood, OfficeSummary, OfficeZone } from '../officeModel';
import type { OfficeKey } from '../officeKeys';
import { BossSceneSprite, EmployeeDeskSprite, SupervisorWalkSprite } from './PixelSprites';
import { MetricSparkline } from './MetricSparkline';

export type HostAddress = Agent & { reportedIp?: string | null; connectionIp?: string | null; ipSource?: string | null };

const ADDRESS_SOURCES: Record<string, OfficeKey> = {
  agent_report: 'sourceAgent',
  connection: 'sourceConnection',
  legacy: 'sourceLegacy',
  unknown: 'unavailable',
};

const ADDRESS_SCOPES: Record<HostGeo['addressScope'], OfficeKey> = {
  public: 'scopePublic',
  private: 'scopePrivate',
  loopback: 'scopeLoopback',
  link_local: 'scopeLinkLocal',
  reserved: 'scopeReserved',
  invalid: 'scopeInvalid',
  unknown: 'unavailable',
};

const GEO_REASONS: Record<NonNullable<HostGeo['unknownReason']>, OfficeKey> = {
  NO_ADDRESS: 'geoNoAddress',
  INVALID_ADDRESS: 'geoInvalidAddress',
  NON_PUBLIC_ADDRESS: 'geoNonPublic',
  NO_OFFLINE_DATABASE: 'geoNoDatabase',
  UNTRUSTED_ADDRESS: 'geoUntrusted',
};

const STATE_TONES: Record<string, string> = {
  online: 'online',
  offline: 'failed',
  unstable: 'warning',
  stale: 'warning',
  unknown: 'neutral',
};

const MOOD_COPY: Record<string, OfficeKey> = {
  relaxed: 'moodRelaxed',
  busy: 'moodBusy',
  overheated: 'moodOverheated',
  puzzled: 'moodPuzzled',
  unstable: 'moodUnstable',
  offline: 'moodOffline',
};

export function HostGeography({
  host,
  text,
}: {
  host: HostAddress;
  text: (key: OfficeKey, options?: Record<string, unknown>) => string;
}) {
  const [result, setResult] = useState<{ geo: HostGeo | null; status: 'loading' | 'ready' | 'unavailable' }>({
    geo: null,
    status: 'loading',
  });

  useEffect(() => {
    let disposed = false;
    const accountEpoch = getSessionEpoch();
    const unsubscribe = subscribeSessionEpoch(() => {
      disposed = true;
      setResult({ geo: null, status: 'unavailable' });
    });
    void getHostGeo(host.id)
      .then(response => {
        if (disposed || accountEpoch !== getSessionEpoch()) return;
        if (response.code !== 200 || !response.data || response.data.agentId !== host.id) throw new Error();
        setResult({ geo: response.data, status: 'ready' });
      })
      .catch(() => {
        if (!disposed && accountEpoch === getSessionEpoch()) setResult({ geo: null, status: 'unavailable' });
      });
    return () => {
      disposed = true;
      unsubscribe();
    };
  }, [host.id]);

  const geo = result.geo;
  const located = geo?.source === 'offline_geoip' && geo.unknownReason === null;

  return (
    <section className="office-geo" aria-label={text('location')}>
      <p>{text('reportedIp')}: {(typeof host.reportedIp === 'string' && host.reportedIp) || text('unavailable')}</p>
      <p>{text('connectionIp')}: {(typeof host.connectionIp === 'string' && host.connectionIp) || text('unavailable')}</p>
      <p>{text('ipSource')}: {text(ADDRESS_SOURCES[host.ipSource ?? ''] ?? 'unavailable')}</p>
      {result.status === 'loading' && <p role="status">{text('geoLoading')}</p>}
      {result.status === 'unavailable' && <p role="alert">{text('geoRequestUnavailable')}</p>}
      {geo && (
        <>
          <p>{text('addressSource')}: {text(ADDRESS_SOURCES[geo.addressSource] ?? 'unavailable')}</p>
          <p>{text('addressScope')}: {text(ADDRESS_SCOPES[geo.addressScope] ?? 'unavailable')}</p>
          <p>
            {text('location')}:{' '}
            {located ? [geo.countryCode, geo.region, geo.city].filter(Boolean).join(' / ') || text('unavailable') : text('unavailable')}
          </p>
          {!located && <p>{text(geo.unknownReason ? GEO_REASONS[geo.unknownReason] ?? 'geoUnknown' : 'geoUnknown')}</p>}
        </>
      )}
    </section>
  );
}

export interface InspectorDrawerProps {
  selectedHost?: HostAddress;
  selectedZone?: OfficeZone;
  selectedBoss: boolean;
  bossMood: BossMood;
  summary: OfficeSummary;
  totalHosts: number;
  stats: DashboardStats | null;
  pendingApprovalsCount: number | null;
  securityOverview: SecurityOverview | null;
  memberships: Map<string, ClusterVO[]>;
  activeTaskHosts: Set<string>;
  now: number;
  onClose: () => void;
  onClosedFocus: () => void;
  onNavigate: (url: string) => void;
  onSelectHost: (hostId: string) => void;
  onSelectCluster: (clusterId: number) => void;
  text: (key: OfficeKey, options?: Record<string, unknown>) => string;
}

export function InspectorDrawer({
  selectedHost,
  selectedZone,
  selectedBoss,
  bossMood,
  summary,
  totalHosts,
  stats,
  pendingApprovalsCount,
  securityOverview,
  memberships,
  activeTaskHosts,
  now,
  onClose,
  onClosedFocus,
  onNavigate,
  onSelectHost,
  onSelectCluster,
  text,
}: InspectorDrawerProps) {
  const metricNames = [text('cpu'), text('memory'), text('disk')];

  const renderMeters = (host: Agent) =>
    hostMetrics(host, now).map((value, index) => {
      const tone = value === null ? 'unknown' : value >= 80 ? 'hot' : value >= 50 ? 'warm' : 'cool';
      return (
        <span key={metricNames[index]} className="office-meter" data-tone={tone}>
          <span className="office-meter-label">{metricNames[index]}</span>
          <span className="office-meter-track" aria-hidden="true">
            <i style={{ width: `${value === null ? 0 : value}%` }} />
          </span>
          <strong className="office-meter-value">
            {value === null ? text('unavailable') : `${Number(value.toFixed(1))}%`}
          </strong>
        </span>
      );
    });

  const zoneSummary = selectedZone ? summarizeZone(selectedZone, now) : null;
  const hostClusters = selectedHost ? memberships.get(selectedHost.id) ?? [] : [];
  const hostMood = selectedHost ? employeeMood(selectedHost, now) : null;
  const hostLoc = selectedHost ? employeeLocation(selectedHost, now, activeTaskHosts.has(selectedHost.id)) : null;
  const hostOnline = selectedHost ? hostState(selectedHost, now) === 'online' : false;
  const memText = selectedHost ? formatMemoryCompact(selectedHost.memTotal) : null;

  const drawerTitle = selectedHost
    ? selectedHost.hostname || selectedHost.id
    : selectedZone
      ? selectedZone.name
      : selectedBoss
        ? text('bossOverviewTitle')
        : '';

  const bossLine =
    bossMood === 'empty'
      ? text('bossEmpty')
      : bossMood === 'alert'
        ? text('bossAlert', { count: Math.max(summary.notOnline, summary.attention, 1) })
        : bossMood === 'focused'
          ? text('bossFocused', { count: summary.attention })
          : text('bossRelaxed');

  return (
    <Drawer
      open={Boolean(selectedHost ?? selectedZone ?? (selectedBoss ? true : null))}
      onClose={onClose}
      title={drawerTitle}
      size={440}
      closeIcon={<span aria-label={text('close')}>×</span>}
      afterOpenChange={open => {
        if (!open) onClosedFocus();
      }}
    >
      {selectedBoss && (
        <div className="office-detail">
          <div className="studio-drawer-hero" data-mood={bossMood}>
            <div className="studio-drawer-portrait">
              <BossSceneSprite mood={bossMood} />
            </div>
            <div className="studio-drawer-hero-copy">
              <span className="office-kicker">{text('bossTitle')}</span>
              <p className="studio-drawer-mood-line">{bossLine}</p>
            </div>
          </div>

          <div className="office-detail-actions">
            <Button type="primary" icon={<MessageOutlined />} onClick={() => onNavigate('/ai/chat')}>
              {text('globalAi')}
            </Button>
            <Button href="/host">{text('hosts')}</Button>
            <Button href="/cluster">{text('clusters')}</Button>
          </div>

          <div className="studio-zone-stats-grid">
            <div>
              <span>{text('fleetOnline')}</span>
              <strong>{summary.online} / {totalHosts}</strong>
            </div>
            <div>
              <span>{text('attention')}</span>
              <strong>{summary.attention}</strong>
            </div>
            <div>
              <span>{text('notOnline')}</span>
              <strong>{summary.notOnline}</strong>
            </div>
          </div>

          <div className="office-detail-metrics">
            {summary.averages.map((val, index) => {
              const tone = val === null ? 'unknown' : val >= 80 ? 'hot' : val >= 50 ? 'warm' : 'cool';
              return (
                <span key={metricNames[index]} className="office-meter" data-tone={tone}>
                  <span className="office-meter-label">{metricNames[index]}</span>
                  <span className="office-meter-track" aria-hidden="true">
                    <i style={{ width: `${val ?? 0}%` }} />
                  </span>
                  <strong className="office-meter-value">
                    {val === null ? text('unavailable') : `${Number(val.toFixed(1))}%`}
                  </strong>
                </span>
              );
            })}
          </div>

          {stats?.tasksAvailable && (
            <div className="studio-zone-stats-grid">
              <div>
                <span>{text('todayMissions')}</span>
                <strong>{stats.todayTasks ?? '—'}</strong>
              </div>
              <div>
                <span>{text('successRate')}</span>
                <strong>{stats.todayTaskSuccessRate == null ? '—' : `${Number(stats.todayTaskSuccessRate.toFixed(1))}%`}</strong>
              </div>
              <div>
                <span>{text('scriptsCount')}</span>
                <strong>{stats.scriptsAvailable && stats.totalScripts != null ? stats.totalScripts : '—'}</strong>
              </div>
            </div>
          )}

          {(pendingApprovalsCount !== null || securityOverview !== null) && (
            <div className="studio-boss-inbox">
              {pendingApprovalsCount !== null && (
                <a className="studio-inbox-badge" data-alert={pendingApprovalsCount > 0} href="/approvals">
                  <CheckSquareOutlined />
                  <span>{text('pendingApprovals')}</span>
                  <strong>{pendingApprovalsCount}</strong>
                </a>
              )}
              {securityOverview !== null && (
                <a className="studio-inbox-badge" data-alert={securityOverview.unresolvedFindings > 0} href="/security">
                  <SafetyCertificateOutlined />
                  <span>{text('securityFindings')}</span>
                  <strong>{securityOverview.unresolvedFindings}</strong>
                </a>
              )}
            </div>
          )}
        </div>
      )}

      {selectedHost && hostMood && (
        <div className="office-detail">
          <div className="studio-drawer-hero" data-mood={hostMood}>
            <div className="studio-drawer-portrait">
              <EmployeeDeskSprite
                mood={hostMood}
                appearance={employeeAppearance(selectedHost.id)}
                bottleneck={hostBottleneck(selectedHost, now)}
                hasActiveTask={activeTaskHosts.has(selectedHost.id)}
                osBadge={hostOsBadge(selectedHost.os)}
              />
            </div>
            <div className="studio-drawer-hero-copy">
              <div className="office-detail-head">
                <Tag className="office-state-tag" data-tone={STATE_TONES[hostState(selectedHost, now)] ?? 'neutral'}>
                  {text(hostState(selectedHost, now))}
                </Tag>
                <p>{text('ip')}: {selectedHost.ip || text('unavailable')}</p>
              </div>
              <p className="studio-drawer-mood-line">
                {hostLoc === 'lounge'
                  ? text('inLoungeHint')
                  : hostLoc === 'restroom'
                    ? text('inRestroomHint')
                    : text(MOOD_COPY[hostMood] ?? 'moodRelaxed')}
              </p>
            </div>
          </div>

          <div className="office-detail-actions">
            <Button type="primary" icon={<MessageOutlined />} onClick={() => onNavigate(conversationUrl('host', selectedHost.id))}>
              {text('analyzeResource')}
            </Button>
            <Tooltip title={!hostOnline ? text('terminalOfflineHint') : undefined}>
              <Button
                icon={<CodeOutlined />}
                disabled={!hostOnline}
                onClick={() => onNavigate(`/terminal/${encodeURIComponent(selectedHost.id)}`)}
              >
                {text('openTerminal')}
              </Button>
            </Tooltip>
            <Button href={`/host/${encodeURIComponent(selectedHost.id)}`}>{text('details')}</Button>
          </div>

          <div className="office-detail-metrics">{renderMeters(selectedHost)}</div>

          <MetricSparkline key={`spark-${selectedHost.id}`} agentId={selectedHost.id} text={text} />

          <section className="studio-spec-grid" aria-label={text('hardwareSpecs')}>
            <div>
              <span>{text('osArch')}</span>
              <strong>{[selectedHost.os, selectedHost.arch].filter(Boolean).join(' / ') || text('unavailable')}</strong>
            </div>
            <div>
              <span>{text('cpuSpec')}</span>
              <strong>
                {selectedHost.cpuCores
                  ? `${selectedHost.cpuCores}C${selectedHost.cpuModel ? ` · ${selectedHost.cpuModel}` : ''}`
                  : selectedHost.cpuModel || text('unavailable')}
              </strong>
            </div>
            <div>
              <span>{text('memSpec')}</span>
              <strong>{memText || text('unavailable')}</strong>
            </div>
            <div>
              <span>{text('agentVer')}</span>
              <strong>{selectedHost.agentVersion || text('unavailable')}</strong>
            </div>
            <div className="studio-spec-full">
              <span>{text('hostId')}</span>
              <strong className="studio-mono">{selectedHost.id}</strong>
            </div>
          </section>

          <HostGeography key={selectedHost.id} host={selectedHost} text={text} />

          <div className="office-detail-meta">
            <p>{text('heartbeat')}: {selectedHost.lastHeartbeat || text('unavailable')}</p>
            <p>{text('metricsHint')}</p>
          </div>

          {hostClusters.length > 0 && (
            <div className="studio-drawer-clusters">
              {hostClusters.length > 1 && (
                <p className="office-detail-other">
                  {text('otherClusters', { names: hostClusters.slice(1).map(cluster => cluster.name).join(', ') })}
                </p>
              )}
              <div className="studio-cluster-chips">
                {hostClusters.map(cluster => (
                  <button
                    key={cluster.id}
                    type="button"
                    className="studio-cluster-chip"
                    onClick={() => onSelectCluster(cluster.id)}
                  >
                    #{cluster.id} {cluster.name}
                  </button>
                ))}
              </div>
            </div>
          )}

          <p>{text('analysisHint')}</p>
        </div>
      )}

      {selectedZone && zoneSummary && (
        <div className="office-detail">
          <div className="studio-drawer-hero" data-mood={zoneSummary.mood}>
            <div className="studio-drawer-portrait studio-drawer-portrait-sup">
              <SupervisorWalkSprite mood={zoneSummary.mood} walking={false} />
            </div>
            <div className="studio-drawer-hero-copy">
              <div className="office-detail-head">
                <span className="office-kicker">{text('sector')} #{selectedZone.id}</span>
                <p>{text('rackCount', { count: zoneSummary.total })}</p>
              </div>
              {selectedZone.description && <p className="studio-drawer-mood-line">{selectedZone.description}</p>}
            </div>
          </div>

          {!selectedZone.membershipKnown && <Tag>{text('unconfirmed')}</Tag>}

          <div className="office-detail-actions">
            <Button type="primary" icon={<MessageOutlined />} onClick={() => onNavigate(conversationUrl('cluster', selectedZone.id!))}>
              {text('analyzeResource')}
            </Button>
            <Button href="/cluster">{text('details')}</Button>
          </div>

          <div className="studio-zone-stats-grid">
            <div>
              <span>{text('online')}</span>
              <strong>{zoneSummary.online} / {zoneSummary.total}</strong>
            </div>
            <div>
              <span>{text('attention')}</span>
              <strong>{zoneSummary.attention}</strong>
            </div>
            <div>
              <span>{text('peak')}</span>
              <strong>{zoneSummary.maxHeat === null ? '—' : `${Math.round(zoneSummary.maxHeat)}%`}</strong>
            </div>
          </div>

          {zoneSummary.averages.some(val => val !== null) && (
            <div className="office-detail-metrics">
              {zoneSummary.averages.map((val, index) => {
                const tone = val === null ? 'unknown' : val >= 80 ? 'hot' : val >= 50 ? 'warm' : 'cool';
                return (
                  <span key={metricNames[index]} className="office-meter" data-tone={tone}>
                    <span className="office-meter-label">{metricNames[index]}</span>
                    <span className="office-meter-track" aria-hidden="true">
                      <i style={{ width: `${val ?? 0}%` }} />
                    </span>
                    <strong className="office-meter-value">
                      {val === null ? text('unavailable') : `${Number(val.toFixed(1))}%`}
                    </strong>
                  </span>
                );
              })}
            </div>
          )}

          <section className="studio-roster-section" aria-label={text('departmentRoster')}>
            <span className="office-kicker">{text('departmentRoster')}</span>
            {(selectedZone.allMembers ?? selectedZone.hosts).length > 0 ? (
              <ul className="studio-roster-list">
                {(selectedZone.allMembers ?? selectedZone.hosts).map(member => {
                  const state = hostState(member, now);
                  const heat = hostHeat(member, now);
                  const primaryCluster = memberships.get(member.id)?.[0];
                  const isElsewhere = primaryCluster && primaryCluster.id !== selectedZone.id;
                  return (
                    <li key={member.id}>
                      <button
                        type="button"
                        className="studio-roster-item"
                        onClick={() => onSelectHost(member.id)}
                      >
                        <span className="office-host-state" data-tone={STATE_TONES[state] ?? 'neutral'}>
                          <i aria-hidden="true" />
                        </span>
                        <span className="studio-roster-name">
                          <strong>{member.hostname || member.id}</strong>
                          <small>
                            {member.ip || text('unavailable')}
                            {isElsewhere ? ` · ${text('primaryElsewhere', { name: primaryCluster.name })}` : ''}
                          </small>
                        </span>
                        <span className="studio-roster-heat">
                          {heat === null ? text('unavailable') : `${Math.round(heat)}%`}
                        </span>
                      </button>
                    </li>
                  );
                })}
              </ul>
            ) : (
              <p className="studio-sparkline-note">{text('emptyZone')}</p>
            )}
          </section>

          <p>{text('analysisHint')}</p>
        </div>
      )}
    </Drawer>
  );
}
