import { useEffect, useRef } from 'react';
import type { CSSProperties } from 'react';
import { Button, Tag, Tooltip } from 'antd';
import {
  ArrowRightOutlined,
  CheckSquareOutlined,
  CodeOutlined,
  ExpandOutlined,
  HeartOutlined,
  MessageOutlined,
  SafetyCertificateOutlined,
} from '@ant-design/icons';
import type { Agent, ClusterVO, DashboardStats, Task } from '../../../types';
import type { SecurityOverview } from '../../../api/security';
import type { BossMood, OfficeSummary, OfficeZone, ZoneSummary } from '../officeModel';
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
  needsAttention,
} from '../officeModel';
import type { PropKind } from '../officeFloorplan';
import type { OfficeKey } from '../officeKeys';
import { EmployeeDeskSprite, SupervisorWalkSprite } from './PixelSprites';
import { HostGeography } from './InspectorDrawer';
import type { HostAddress } from './InspectorDrawer';

export interface AnchorPoint {
  x: number;
  y: number;
  containerW: number;
  containerH: number;
}

export type PopupTarget =
  | { kind: 'prop'; prop: PropKind; anchor: AnchorPoint }
  | { kind: 'boss'; anchor: AnchorPoint }
  | { kind: 'host'; hostId: string; anchor: AnchorPoint }
  | { kind: 'cluster'; clusterId: number; anchor: AnchorPoint };

export interface AnchoredPopupProps {
  target: PopupTarget | null;
  hosts: Agent[];
  zones: Array<{ zone: OfficeZone; summary: ZoneSummary }>;
  memberships: Map<string, ClusterVO[]>;
  activeTaskHosts: Set<string>;
  bossMood: BossMood;
  summary: OfficeSummary;
  stats: DashboardStats | null;
  recentTasks: Task[] | null;
  pendingApprovalsCount: number | null;
  securityOverview: SecurityOverview | null;
  motionEnabled: boolean;
  now: number;
  onClose: () => void;
  onNavigate: (url: string) => void;
  onSelectHost: (hostId: string) => void;
  onSelectCluster: (clusterId: number) => void;
  onSwitchToOverview: () => void;
  onOpenBulletin: () => void;
  onToggleMotion: () => void;
  onPetCat: () => void;
  onExpandBossDrawer: () => void;
  onExpandHostDrawer: (hostId: string) => void;
  onExpandClusterDrawer: (clusterId: number) => void;
  text: (key: OfficeKey, options?: Record<string, unknown>) => string;
}

const POPUP_W = 356;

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

const PROP_TITLE_MAP: Record<PropKind | 'boss', OfficeKey> = {
  boss: 'bossOverviewTitle',
  'wall-screen': 'propWallScreenTitle',
  bookshelf: 'propBookshelfTitle',
  inbox: 'propInboxTitle',
  cat: 'propCatTitle',
  newspaper: 'propNewspaperTitle',
  'coffee-machine': 'propCoffeeTitle',
  bulletin: 'taskActivity',
  'water-cooler': 'propWaterCoolerTitle',
  printer: 'propPrinterTitle',
  'restroom-info': 'propRestroomTitle',
};

export function AnchoredPopup({
  target,
  hosts,
  zones,
  memberships,
  activeTaskHosts,
  summary,
  stats,
  recentTasks,
  pendingApprovalsCount,
  securityOverview,
  motionEnabled,
  now,
  onClose,
  onNavigate,
  onSelectHost,
  onSelectCluster,
  onSwitchToOverview,
  onOpenBulletin,
  onToggleMotion,
  onPetCat,
  onExpandBossDrawer,
  onExpandHostDrawer,
  onExpandClusterDrawer,
  text,
}: AnchoredPopupProps) {
  const popupRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    if (!target) return;
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.stopPropagation();
        onClose();
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [onClose, target]);

  if (!target) return null;

  const selectedHost =
    target.kind === 'host' ? (hosts.find(h => h.id === target.hostId) as HostAddress | undefined) : undefined;
  const selectedCluster =
    target.kind === 'cluster' ? zones.find(z => z.zone.id === target.clusterId) : undefined;

  if (target.kind === 'host' && !selectedHost) return null;
  if (target.kind === 'cluster' && !selectedCluster) return null;

  // Smart 4-quadrant positioning right beside the clicked character, desk, or furniture prop.
  const { anchor } = target;
  const isCompact = anchor.containerW <= 680;
  const estHeight = target.kind === 'host' || target.kind === 'cluster' ? 420 : 310;
  let style: CSSProperties;
  if (isCompact) {
    style = { left: '10px', right: '10px', bottom: '50px', width: 'auto' };
  } else {
    const preferRight = anchor.x + 22 + POPUP_W <= anchor.containerW - 12;
    const left = preferRight
      ? Math.max(12, anchor.x + 18)
      : Math.max(12, Math.min(anchor.containerW - POPUP_W - 12, anchor.x - POPUP_W - 18));
    const top = Math.max(54, Math.min(Math.max(54, anchor.containerH - estHeight - 48), anchor.y - 56));
    style = { left: `${Math.round(left)}px`, top: `${Math.round(top)}px`, width: `${POPUP_W}px` };
  }

  const metricNames = [text('cpu'), text('memory'), text('disk')];

  // Resolve header title & testid
  let dialogTitle: string;
  let testId: string;
  if (target.kind === 'host') {
    dialogTitle = selectedHost!.hostname || selectedHost!.id;
    testId = 'prop-popover-host';
  } else if (target.kind === 'cluster') {
    dialogTitle = selectedCluster!.zone.name;
    testId = 'prop-popover-cluster';
  } else {
    const pk: PropKind | 'boss' = target.kind === 'boss' ? 'boss' : target.prop;
    dialogTitle = text(PROP_TITLE_MAP[pk]);
    testId = `prop-popover-${pk}`;
  }

  const loungeHosts = hosts.filter(h => employeeLocation(h, now, activeTaskHosts.has(h.id)) === 'lounge');
  const wcHosts = hosts.filter(h => employeeLocation(h, now, activeTaskHosts.has(h.id)) === 'restroom');
  const attentionHosts = hosts.filter(h => needsAttention(h, now));
  let hottest: { host: Agent; heat: number } | null = null;
  for (const h of hosts) {
    const heat = hostHeat(h, now);
    if (heat !== null && (!hottest || heat > hottest.heat)) hottest = { host: h, heat };
  }
  const rate = hosts.length ? Math.round((summary.online / hosts.length) * 100) : 0;
  const highCounts = [stats?.highCpuAgents ?? 0, stats?.highMemAgents ?? 0, stats?.highDiskAgents ?? 0];
  const propKind: PropKind | 'boss' | null =
    target.kind === 'boss' ? 'boss' : target.kind === 'prop' ? target.prop : null;

  return (
    <div
      ref={popupRef}
      className="prop-popover"
      style={style}
      role="dialog"
      aria-modal="false"
      aria-label={dialogTitle}
      data-testid={testId}
      data-kind={target.kind}
    >
      <header className="prop-popover-head">
        <strong>{dialogTitle}</strong>
        <button type="button" className="prop-popover-close" onClick={onClose} aria-label="Close">
          ×
        </button>
      </header>

      <div className="prop-popover-body">
        {/* A. In-Place Host / Employee Mini-Window */}
        {target.kind === 'host' && selectedHost && (() => {
          const state = hostState(selectedHost, now);
          const mood = employeeMood(selectedHost, now);
          const loc = employeeLocation(selectedHost, now, activeTaskHosts.has(selectedHost.id));
          const hostOnline = state === 'online';
          const memText = formatMemoryCompact(selectedHost.memTotal);
          const hostClusters = memberships.get(selectedHost.id) ?? [];
          const specParts = [
            [selectedHost.os, selectedHost.arch].filter(Boolean).join(' / ') || null,
            selectedHost.cpuCores ? `${selectedHost.cpuCores}C` : null,
            memText,
            selectedHost.agentVersion ? `v${selectedHost.agentVersion.replace(/^v/, '')}` : null,
          ].filter(Boolean);

          return (
            <div className="prop-stack">
              <div className="prop-actor-hero" data-mood={mood}>
                <div className="prop-actor-sprite">
                  <EmployeeDeskSprite
                    mood={mood}
                    appearance={employeeAppearance(selectedHost.id)}
                    bottleneck={hostBottleneck(selectedHost, now)}
                    hasActiveTask={activeTaskHosts.has(selectedHost.id)}
                    osBadge={hostOsBadge(selectedHost.os)}
                  />
                </div>
                <div className="prop-actor-copy">
                  <div className="office-detail-head">
                    <Tag className="office-state-tag" data-tone={STATE_TONES[state] ?? 'neutral'}>
                      {text(state)}
                    </Tag>
                    <p>{text('ip')}: {selectedHost.ip || text('unavailable')}</p>
                  </div>
                  <p className="prop-actor-mood">
                    {loc === 'lounge'
                      ? text('inLoungeHint')
                      : loc === 'restroom'
                        ? text('inRestroomHint')
                        : text(MOOD_COPY[mood] ?? 'moodRelaxed')}
                  </p>
                </div>
              </div>

              <div className="prop-actions">
                <Button
                  size="small"
                  type="primary"
                  icon={<MessageOutlined />}
                  onClick={() => {
                    onClose();
                    onNavigate(conversationUrl('host', selectedHost.id));
                  }}
                >
                  {text('analyzeResource')}
                </Button>
                <Tooltip title={!hostOnline ? text('terminalOfflineHint') : undefined}>
                  <Button
                    size="small"
                    icon={<CodeOutlined />}
                    disabled={!hostOnline}
                    onClick={() => {
                      onClose();
                      onNavigate(`/terminal/${encodeURIComponent(selectedHost.id)}`);
                    }}
                  >
                    {text('openTerminal')}
                  </Button>
                </Tooltip>
                <Button size="small" href={`/host/${encodeURIComponent(selectedHost.id)}`}>
                  {text('details')}
                </Button>
                <Tooltip title={text('openFullDrawer')}>
                  <Button
                    size="small"
                    icon={<ExpandOutlined />}
                    aria-label={text('openFullDrawer')}
                    onClick={() => onExpandHostDrawer(selectedHost.id)}
                  />
                </Tooltip>
              </div>

              <div className="prop-meters">
                {hostMetrics(selectedHost, now).map((val, idx) => {
                  const tone = val === null ? 'unknown' : val >= 80 ? 'hot' : val >= 50 ? 'warm' : 'cool';
                  return (
                    <span key={metricNames[idx]} className="office-meter" data-tone={tone}>
                      <span className="office-meter-label">{metricNames[idx]}</span>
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

              {specParts.length > 0 && (
                <div className="prop-spec-line">{specParts.join(' · ')}</div>
              )}

              <HostGeography key={selectedHost.id} host={selectedHost} text={text} />

              {hostClusters.length > 0 && (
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
              )}
            </div>
          );
        })()}

        {/* B. In-Place Department Supervisor Mini-Window */}
        {target.kind === 'cluster' && selectedCluster && (() => {
          const { zone, summary: zs } = selectedCluster;
          const roster = zone.allMembers ?? zone.hosts;
          return (
            <div className="prop-stack">
              <div className="prop-actor-hero" data-mood={zs.mood}>
                <div className="prop-actor-sprite prop-actor-sprite-sup">
                  <SupervisorWalkSprite mood={zs.mood} walking={false} />
                </div>
                <div className="prop-actor-copy">
                  <div className="office-detail-head">
                    <span className="office-kicker">{text('sector')} #{zone.id}</span>
                    <p>{text('rackCount', { count: zs.total })}</p>
                  </div>
                  {zone.description && <p className="prop-actor-mood">{zone.description}</p>}
                  {!zone.membershipKnown && <Tag>{text('unconfirmed')}</Tag>}
                </div>
              </div>

              <div className="prop-actions">
                <Button
                  size="small"
                  type="primary"
                  icon={<MessageOutlined />}
                  onClick={() => {
                    onClose();
                    onNavigate(conversationUrl('cluster', zone.id!));
                  }}
                >
                  {text('analyzeResource')}
                </Button>
                <Button size="small" href="/cluster">
                  {text('details')}
                </Button>
                <Tooltip title={text('openFullDrawer')}>
                  <Button
                    size="small"
                    icon={<ExpandOutlined />}
                    aria-label={text('openFullDrawer')}
                    onClick={() => onExpandClusterDrawer(zone.id!)}
                  />
                </Tooltip>
              </div>

              <div className="prop-kpi-row">
                <div>
                  <span>{text('online')}</span>
                  <strong>{zs.online}/{zs.total}</strong>
                </div>
                <div>
                  <span>{text('attention')}</span>
                  <strong>{zs.attention}</strong>
                </div>
                <div>
                  <span>{text('peak')}</span>
                  <strong>{zs.maxHeat === null ? '—' : `${Math.round(zs.maxHeat)}%`}</strong>
                </div>
              </div>

              {zs.averages.some(val => val !== null) && (
                <div className="prop-meters">
                  {zs.averages.map((val, idx) => {
                    const tone = val === null ? 'unknown' : val >= 80 ? 'hot' : val >= 50 ? 'warm' : 'cool';
                    return (
                      <span key={metricNames[idx]} className="office-meter" data-tone={tone}>
                        <span className="office-meter-label">{metricNames[idx]}</span>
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
                {roster.length > 0 ? (
                  <ul className="prop-host-list">
                    {roster.map(member => {
                      const state = hostState(member, now);
                      const heat = hostHeat(member, now);
                      return (
                        <li key={member.id}>
                          <button
                            type="button"
                            className="prop-host-item"
                            data-alert={state !== 'online'}
                            onClick={() => onSelectHost(member.id)}
                          >
                            <strong>{member.hostname || member.id}</strong>
                            <small>
                              {member.ip || text('unavailable')} · {heat === null ? text(state) : `${Math.round(heat)}%`}
                            </small>
                          </button>
                        </li>
                      );
                    })}
                  </ul>
                ) : (
                  <p className="prop-empty">{text('emptyZone')}</p>
                )}
              </section>
            </div>
          );
        })()}

        {/* 1. Newspaper: EasyShell Operations Morning Brief */}
        {propKind === 'newspaper' && (
          <div className="prop-newspaper">
            <div className="prop-paper-masthead">
              <span>EASYSHELL DAILY</span>
              <span>{new Date(now).toLocaleDateString()}</span>
            </div>
            <p className="prop-paper-lead">
              {hosts.length
                ? text('newspaperLead', {
                    online: summary.online,
                    total: hosts.length,
                    rate,
                    lounge: loungeHosts.length,
                    wc: wcHosts.length,
                  })
                : text('newspaperNoHosts')}
            </p>
            {hottest && (
              <div className="prop-paper-box">
                <span>
                  {text('bossBriefHottest', {
                    name: hottest.host.hostname || hottest.host.id,
                    heat: Math.round(hottest.heat),
                  })}
                </span>
                <button
                  type="button"
                  className="prop-inline-link"
                  onClick={() => onSelectHost(hottest!.host.id)}
                >
                  {text('inspectHost')} <ArrowRightOutlined />
                </button>
              </div>
            )}
            {stats?.tasksAvailable && stats.todayTasks != null && (
              <p className="prop-paper-sub">
                {text('bossBriefMissions', {
                  today: stats.todayTasks,
                  success: stats.todaySuccessTasks ?? 0,
                  failed: stats.todayFailedTasks ?? 0,
                  rate: stats.todayTaskSuccessRate == null ? '—' : Number(stats.todayTaskSuccessRate.toFixed(1)),
                })}
              </p>
            )}
          </div>
        )}

        {/* 2. Wall Screen / Boss Office Quick Telemetry Popup */}
        {(propKind === 'wall-screen' || propKind === 'boss') && (
          <div className="prop-stack">
            <div className="prop-kpi-row">
              <div>
                <span>{text('readiness')}</span>
                <strong>{hosts.length ? `${rate}%` : '—'}</strong>
              </div>
              <div>
                <span>{text('fleetOnline')}</span>
                <strong>{summary.online}/{hosts.length}</strong>
              </div>
              <div>
                <span>{text('attention')}</span>
                <strong>{summary.attention}</strong>
              </div>
            </div>
            <div className="prop-meters">
              {summary.averages.map((val, i) => {
                const tone = val === null ? 'unknown' : val >= 80 ? 'hot' : val >= 50 ? 'warm' : 'cool';
                return (
                  <div key={metricNames[i]} className="office-meter" data-tone={tone}>
                    <span className="office-meter-label">{metricNames[i]}</span>
                    <span className="office-meter-track"><i style={{ width: `${val ?? 0}%` }} /></span>
                    <strong className="office-meter-value">
                      {val === null ? text('unavailable') : `${Number(val.toFixed(1))}%`}
                      {highCounts[i] > 0 && <em className="prop-high-tag"> ({highCounts[i]})</em>}
                    </strong>
                  </div>
                );
              })}
            </div>
            <div className="prop-actions">
              <Button size="small" type="primary" onClick={() => { onClose(); onSwitchToOverview(); }}>
                {text('openOverview')}
              </Button>
              <Button size="small" icon={<ExpandOutlined />} onClick={() => { onClose(); onExpandBossDrawer(); }}>
                {text('openFullDrawer')}
              </Button>
            </div>
          </div>
        )}

        {/* 3. Coffee Machine: Low-Load Lounge Hosts List */}
        {propKind === 'coffee-machine' && (
          <div className="prop-stack">
            {loungeHosts.length > 0 ? (
              <ul className="prop-host-list">
                {loungeHosts.map(h => {
                  const [c, m, d] = hostMetrics(h, now);
                  return (
                    <li key={h.id}>
                      <button
                        type="button"
                        className="prop-host-item"
                        onClick={() => onSelectHost(h.id)}
                      >
                        <strong>{h.hostname || h.id}</strong>
                        <small>
                          C {c === null ? '—' : `${Math.round(c)}%`} · M {m === null ? '—' : `${Math.round(m)}%`} · D {d === null ? '—' : `${Math.round(d)}%`}
                        </small>
                      </button>
                    </li>
                  );
                })}
              </ul>
            ) : (
              <p className="prop-empty">{text('noLoungeHosts')}</p>
            )}
          </div>
        )}

        {/* 4. Restroom (WC): Offline Hosts List */}
        {propKind === 'restroom-info' && (
          <div className="prop-stack">
            {wcHosts.length > 0 ? (
              <ul className="prop-host-list">
                {wcHosts.map(h => (
                  <li key={h.id}>
                    <button
                      type="button"
                      className="prop-host-item"
                      data-alert="true"
                      onClick={() => onSelectHost(h.id)}
                    >
                      <strong>{h.hostname || h.id}</strong>
                      <small>{h.ip || text('unavailable')} · {text('offline')}</small>
                    </button>
                  </li>
                ))}
              </ul>
            ) : (
              <p className="prop-empty">{text('allOnlineNoWc')}</p>
            )}
          </div>
        )}

        {/* 5. Boss Inbox Tray: Approvals + Security + Attention Hosts */}
        {propKind === 'inbox' && (
          <div className="prop-stack">
            <div className="studio-boss-inbox">
              <a className="studio-inbox-badge" data-alert={(pendingApprovalsCount ?? 0) > 0} href="/approvals">
                <CheckSquareOutlined />
                <span>{text('pendingApprovals')}</span>
                <strong>{pendingApprovalsCount ?? '—'}</strong>
              </a>
              <a className="studio-inbox-badge" data-alert={(securityOverview?.unresolvedFindings ?? 0) > 0} href="/security">
                <SafetyCertificateOutlined />
                <span>{text('securityFindings')}</span>
                <strong>{securityOverview?.unresolvedFindings ?? '—'}</strong>
              </a>
            </div>
            {attentionHosts.length > 0 ? (
              <ul className="prop-host-list">
                {attentionHosts.slice(0, 6).map(h => (
                  <li key={h.id}>
                    <button
                      type="button"
                      className="prop-host-item"
                      data-alert="true"
                      onClick={() => onSelectHost(h.id)}
                    >
                      <strong>{h.hostname || h.id}</strong>
                      <Tag>{text(hostState(h, now))}</Tag>
                    </button>
                  </li>
                ))}
              </ul>
            ) : (
              <p className="prop-empty">{text('noAttentionHosts')}</p>
            )}
          </div>
        )}

        {/* 6. Boss Bookshelf: Scripts & Automation Archive */}
        {propKind === 'bookshelf' && (
          <div className="prop-stack">
            <div className="prop-kpi-row">
              <div>
                <span>{text('scriptsCount')}</span>
                <strong>{stats?.scriptsAvailable && stats.totalScripts != null ? stats.totalScripts : '—'}</strong>
              </div>
              <div>
                <span>{text('todayMissions')}</span>
                <strong>{stats?.tasksAvailable && stats.todayTasks != null ? stats.todayTasks : '—'}</strong>
              </div>
              <div>
                <span>{text('successRate')}</span>
                <strong>{stats?.tasksAvailable && stats.todayTaskSuccessRate != null ? `${Math.round(stats.todayTaskSuccessRate)}%` : '—'}</strong>
              </div>
            </div>
            <div className="prop-link-grid">
              <a href="/script">{text('scriptLibrary')} <ArrowRightOutlined /></a>
              <a href="/workflow">{text('workflows')} <ArrowRightOutlined /></a>
              <a href="/ai/inspection?tab=schedules">{text('schedules')} <ArrowRightOutlined /></a>
            </div>
          </div>
        )}

        {/* 7. Water Cooler: Department Health Leaderboard */}
        {propKind === 'water-cooler' && (
          <div className="prop-stack">
            <ul className="prop-host-list">
              {zones.map(({ zone, summary: zs }) => (
                <li key={zone.id ?? 'ungrouped'}>
                  <button
                    type="button"
                    className="prop-host-item"
                    data-alert={zs.attention > 0}
                    onClick={() => {
                      if (zone.id !== null) onSelectCluster(zone.id);
                    }}
                  >
                    <strong>{zone.id === null ? text('ungrouped') : zone.name}</strong>
                    <small>
                      {text('online')} {zs.online}/{zs.total}
                      {zs.maxHeat !== null ? ` · ${text('peak')} ${Math.round(zs.maxHeat)}%` : ''}
                    </small>
                  </button>
                </li>
              ))}
            </ul>
          </div>
        )}

        {/* 8. Corridor Printer: Reports, Tasks & Audit Station */}
        {propKind === 'printer' && (
          <div className="prop-stack">
            <div className="prop-link-grid">
              <a href="/task">{text('taskCenter')} <ArrowRightOutlined /></a>
              <a href="/ai/inspection?tab=reports">{text('inspectReports')} <ArrowRightOutlined /></a>
              <a href="/audit">{text('auditLogs')} <ArrowRightOutlined /></a>
            </div>
            <Button size="small" icon={<CodeOutlined />} onClick={() => { onClose(); onOpenBulletin(); }}>
              {text('taskActivity')}
            </Button>
          </div>
        )}

        {/* 9. Bulletin Whiteboard */}
        {propKind === 'bulletin' && (
          <div className="prop-stack">
            {recentTasks && recentTasks.length > 0 ? (
              <ul className="prop-host-list">
                {recentTasks.slice(0, 5).map(task => (
                  <li key={task.id}>
                    <a className="prop-host-item" href={`/task?taskId=${encodeURIComponent(task.id)}`}>
                      <strong>{task.name || task.id}</strong>
                      <small>{task.status === 4 ? text('taskFailed') : task.status === 1 ? text('taskRunning') : text('taskSuccess')}</small>
                    </a>
                  </li>
                ))}
              </ul>
            ) : (
              <p className="prop-empty">{stats?.tasksAvailable ? text('noEvents') : text('eventsUnavailable')}</p>
            )}
            <div className="prop-actions">
              <Button size="small" onClick={() => { onClose(); onOpenBulletin(); }}>{text('expandBulletin')}</Button>
              <Button size="small" href="/task">{text('allEvents')}</Button>
            </div>
          </div>
        )}

        {/* 10. Office Ginger Cat: Pet Cat & Studio Rhythm */}
        {propKind === 'cat' && (
          <div className="prop-stack">
            <p className="prop-paper-lead">{text('catPetted')}</p>
            <p className="prop-paper-sub">{text('interactiveHint')}</p>
            <div className="prop-actions">
              <Button size="small" icon={<HeartOutlined />} onClick={onPetCat}>
                {text('petCatBtn')}
              </Button>
              <Button size="small" onClick={onToggleMotion}>
                {motionEnabled ? text('motionOff') : text('motionOn')}
              </Button>
              <Button
                size="small"
                type="primary"
                icon={<MessageOutlined />}
                onClick={() => {
                  onClose();
                  onNavigate('/ai/chat');
                }}
              >
                {text('globalAi')}
              </Button>
            </div>
          </div>
        )}
      </div>
    </div>
  );
}
