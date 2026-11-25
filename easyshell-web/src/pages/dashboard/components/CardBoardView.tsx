import { useState } from 'react';
import { Button, Empty, Select, Tag, Tooltip } from 'antd';
import {
  ArrowRightOutlined,
  CheckSquareOutlined,
  CodeOutlined,
  MessageOutlined,
  SafetyCertificateOutlined,
} from '@ant-design/icons';
import type { Agent, ClusterVO, DashboardStats, Task } from '../../../types';
import type { SecurityOverview } from '../../../api/security';
import type { HostFilterKey, HostSortKey, OfficeSummary, OfficeZone, ZoneSummary } from '../officeModel';
import {
  conversationUrl,
  formatMemoryCompact,
  hostHeat,
  hostMetrics,
  hostOsBadge,
  hostState,
  hostTone,
  sortHosts,
} from '../officeModel';
import type { OfficeKey } from '../officeMessages';

const RING_RADIUS = 46;
const RING_CIRC = 2 * Math.PI * RING_RADIUS;
const STATE_TONES: Record<string, string> = {
  online: 'online',
  offline: 'failed',
  unstable: 'warning',
  stale: 'warning',
  unknown: 'neutral',
};

export interface CardBoardViewProps {
  hasSnapshot: boolean;
  hosts: Agent[];
  zones: Array<{ zone: OfficeZone; summary: ZoneSummary; visibleHosts: Agent[] }>;
  memberships: Map<string, ClusterVO[]>;
  summary: OfficeSummary;
  stats: DashboardStats | null;
  recentTasks: Task[] | null;
  pendingApprovalsCount: number | null;
  securityOverview: SecurityOverview | null;
  activeFilter: HostFilterKey;
  visibleCount: number;
  matchedCount: number;
  now: number;
  onFilterChange: (next: HostFilterKey) => void;
  onSelectHost: (hostId: string, trigger: HTMLButtonElement) => void;
  onSelectCluster: (clusterId: number, trigger: HTMLButtonElement) => void;
  onNavigate: (url: string) => void;
  onShowMore: () => void;
  text: (key: OfficeKey, options?: Record<string, unknown>) => string;
}

/**
 * Intuitive Big-Screen Metric Card Dashboard ("卡片看板").
 * Pure high-density SRE telemetry with department filters, recent task feed, and zero cartoon clutter.
 */
export function CardBoardView({
  hasSnapshot,
  hosts,
  zones,
  memberships,
  summary,
  stats,
  recentTasks,
  pendingApprovalsCount,
  securityOverview,
  activeFilter,
  visibleCount,
  matchedCount,
  now,
  onFilterChange,
  onSelectHost,
  onSelectCluster,
  onNavigate,
  onShowMore,
  text,
}: CardBoardViewProps) {
  const [sort, setSort] = useState<HostSortKey>('attention');
  const [deptFilter, setDeptFilter] = useState<string>('all');

  const readiness = hasSnapshot && hosts.length ? Math.round((summary.online / hosts.length) * 100) : null;
  const metricNames = [text('cpu'), text('memory'), text('disk')];
  const highCounts = [stats?.highCpuAgents ?? 0, stats?.highMemAgents ?? 0, stats?.highDiskAgents ?? 0];
  const clusterCount = zones.filter(item => item.zone.id !== null).length;

  const displayedZones =
    deptFilter === 'all'
      ? zones
      : zones.filter(({ zone }) => String(zone.id ?? 'ungrouped') === deptFilter);

  return (
    <div className="card-board" data-testid="card-board-view">
      {/* Row 1: Big-Screen Executive KPI Grid */}
      <section className="cb-hero" aria-label={text('overview')}>
        {/* Readiness Donut Card */}
        <div className="cb-panel cb-readiness" data-tone={readiness === null ? 'neutral' : summary.attention ? 'warning' : 'online'}>
          <div className="cb-ring">
            <svg viewBox="0 0 108 108" aria-hidden="true">
              <circle className="cb-ring-track" cx="54" cy="54" r={RING_RADIUS} />
              <circle
                className="cb-ring-val"
                cx="54"
                cy="54"
                r={RING_RADIUS}
                style={{ strokeDasharray: `${readiness === null ? 0 : (readiness / 100) * RING_CIRC} ${RING_CIRC}` }}
              />
            </svg>
            <div className="cb-ring-text">
              <span>{text('readiness')}</span>
              <strong>{readiness === null ? '—' : `${readiness}%`}</strong>
              <small>{hasSnapshot ? `${summary.online} / ${hosts.length}` : text('syncing')}</small>
            </div>
          </div>
          <div className="cb-kpi-mini-grid">
            <button
              type="button"
              className="cb-mini-kpi"
              data-tone="online"
              aria-pressed={activeFilter === 'online'}
              onClick={() => onFilterChange(activeFilter === 'online' ? 'all' : 'online')}
            >
              <span>{text('fleetOnline')}</span>
              <strong>{hasSnapshot ? summary.online : '—'}</strong>
            </button>
            <button
              type="button"
              className="cb-mini-kpi"
              data-tone={summary.attention ? 'warning' : 'neutral'}
              aria-pressed={activeFilter === 'attention'}
              onClick={() => onFilterChange(activeFilter === 'attention' ? 'all' : 'attention')}
            >
              <span>{text('attention')}</span>
              <strong>{hasSnapshot ? summary.attention : '—'}</strong>
            </button>
            <button
              type="button"
              className="cb-mini-kpi"
              data-tone={summary.notOnline ? 'hot' : 'neutral'}
              aria-pressed={activeFilter === 'notOnline'}
              onClick={() => onFilterChange(activeFilter === 'notOnline' ? 'all' : 'notOnline')}
            >
              <span>{text('notOnline')}</span>
              <strong>{hasSnapshot ? summary.notOnline : '—'}</strong>
            </button>
            <div className="cb-mini-kpi" data-tone="info">
              <span>{text('sectors')}</span>
              <strong>{hasSnapshot ? clusterCount : '—'}</strong>
            </div>
          </div>
        </div>

        {/* Resource Vitals Big Screen */}
        <div className="cb-panel cb-vitals">
          <div className="cb-panel-head">
            <span className="office-kicker">{text('resourceUsage')}</span>
            <small>{text('metricsHint')}</small>
          </div>
          <div className="cb-vitals-bars">
            {summary.averages.map((avg, idx) => {
              const tone = avg === null ? 'unknown' : avg >= 80 ? 'hot' : avg >= 50 ? 'warm' : 'cool';
              return (
                <div key={metricNames[idx]} className="cb-vital-item" data-tone={tone}>
                  <div className="cb-vital-top">
                    <span>{metricNames[idx]}</span>
                    <div className="cb-vital-right">
                      {highCounts[idx] > 0 && (
                        <button type="button" className="cb-high-pill" onClick={() => onFilterChange('hot')}>
                          {text('highLoadCount', { count: highCounts[idx] })}
                        </button>
                      )}
                      <small>{text('samples', { count: summary.counts[idx] })}</small>
                      <strong>{avg === null ? text('unavailable') : `${Number(avg.toFixed(1))}%`}</strong>
                    </div>
                  </div>
                  <div className="cb-vital-track">
                    <i style={{ width: `${avg ?? 0}%` }} />
                  </div>
                </div>
              );
            })}
          </div>
        </div>

        {/* Operations & Governance Big Screen */}
        <div className="cb-panel cb-ops">
          <div className="cb-panel-head">
            <span className="office-kicker">{text('eventsHint')}</span>
            <a href="/task">{text('allEvents')} <ArrowRightOutlined /></a>
          </div>
          <div className="cb-ops-grid">
            <div>
              <span>{text('todayMissions')}</span>
              <strong>{stats?.tasksAvailable && stats.todayTasks != null ? stats.todayTasks : '—'}</strong>
              {stats?.tasksAvailable && stats.todaySuccessTasks != null && (
                <small>{text('todayBreakdown', { success: stats.todaySuccessTasks, failed: stats.todayFailedTasks ?? 0 })}</small>
              )}
            </div>
            <div>
              <span>{text('successRate')}</span>
              <strong>{stats?.tasksAvailable && stats.taskSuccessRate != null ? `${Number(stats.taskSuccessRate.toFixed(1))}%` : '—'}</strong>
              {stats?.scriptsAvailable && stats.totalScripts != null && (
                <small>{text('scriptsCount')} · {stats.totalScripts}</small>
              )}
            </div>
          </div>
          {recentTasks && recentTasks.length > 0 && (
            <div className="cb-recent-strip">
              {recentTasks.slice(0, 2).map(task => (
                <button
                  key={task.id}
                  type="button"
                  className="cb-recent-item"
                  data-failed={task.status === 4}
                  onClick={() => onNavigate(`/task?taskId=${encodeURIComponent(task.id)}`)}
                >
                  <span className="cb-recent-name">{task.name || task.id}</span>
                  <small>
                    {task.status === 4
                      ? text('taskFailed')
                      : task.status === 1
                        ? text('taskRunning')
                        : text('taskSuccess')}
                  </small>
                </button>
              ))}
            </div>
          )}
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
        </div>
      </section>

      {/* Row 2: Department Pills + Sort & Cluster Metric Sections */}
      <div className="cb-subbar">
        <div className="cb-dept-pills" role="group" aria-label={text('sectors')}>
          <button
            type="button"
            className="hud-chip"
            aria-pressed={deptFilter === 'all'}
            onClick={() => setDeptFilter('all')}
          >
            {text('allDepartments')}
          </button>
          {zones.map(({ zone, summary: zs }) => {
            const key = String(zone.id ?? 'ungrouped');
            return (
              <button
                key={key}
                type="button"
                className="hud-chip"
                aria-pressed={deptFilter === key}
                onClick={() => setDeptFilter(prev => (prev === key ? 'all' : key))}
              >
                <span>{zone.id === null ? text('ungrouped') : zone.name}</span>
                <small>{zs.total}</small>
              </button>
            );
          })}
        </div>

        <div className="cb-subbar-right">
          <span className="office-kicker">
            {text('showingHosts', { visible: Math.min(visibleCount, matchedCount), total: matchedCount })}
          </span>
          <Select
            size="small"
            className="cb-sort"
            aria-label={text('sortLabel')}
            value={sort}
            onChange={val => setSort(val as HostSortKey)}
            options={[
              { value: 'attention', label: text('sortAttention') },
              { value: 'heat', label: text('sortHeat') },
              { value: 'name', label: text('sortName') },
            ]}
          />
        </div>
      </div>

      <div className="cb-zones">
        {displayedZones.map(({ zone, summary: zs, visibleHosts }) => {
          const isCluster = zone.id !== null;
          const label = isCluster ? zone.name : text('ungrouped');
          const sorted = sortHosts(visibleHosts, sort, now);
          return (
            <section key={zone.id ?? 'ungrouped'} className="cb-zone" data-testid={`office-zone-${zone.id ?? 'ungrouped'}`}>
              <header className="cb-zone-head office-zone-header">
                <div className="cb-zone-title">
                  <h2>{label}</h2>
                  <small>{text('rackCount', { count: zs.total })}</small>
                  {zone.description && <span className="cb-zone-desc">{zone.description}</span>}
                  {!zone.membershipKnown && <Tag>{text('unconfirmed')}</Tag>}
                </div>
                <div className="cb-zone-right">
                  <span className="cb-zone-pill" data-tone="online">{text('online')} {zs.online}/{zs.total}</span>
                  {zs.maxHeat !== null && (
                    <span className="cb-zone-pill" data-tone={zs.maxHeat >= 80 ? 'hot' : zs.maxHeat >= 50 ? 'warm' : 'cool'}>
                      {text('peak')} {Math.round(zs.maxHeat)}%
                    </span>
                  )}
                  {isCluster && (
                    <>
                      <Button size="small" icon={<MessageOutlined />} onClick={() => onNavigate(conversationUrl('cluster', zone.id!))}>
                        {text('analyzeResource')}
                      </Button>
                      <Button
                        size="small"
                        aria-label={`${zone.name} · ${text('zoneDetails')}`}
                        onClick={event => onSelectCluster(zone.id!, event.currentTarget as HTMLButtonElement)}
                      >
                        #{zone.id}
                      </Button>
                    </>
                  )}
                </div>
              </header>

              {sorted.length > 0 ? (
                <div className="cb-host-grid">
                  {sorted.map(host => {
                    const tone = hostTone(host, now);
                    const state = hostState(host, now);
                    const heat = hostHeat(host, now);
                    const metrics = hostMetrics(host, now);
                    const others = (memberships.get(host.id) ?? []).slice(1);
                    const memLabel = formatMemoryCompact(host.memTotal);
                    const spec = [hostOsBadge(host.os), host.cpuCores ? `${host.cpuCores}C` : null, memLabel].filter(Boolean).join(' · ');
                    const online = state === 'online';
                    return (
                      <article key={host.id} className="cb-host-card" data-tone={tone} data-state={state}>
                        <button
                          type="button"
                          className="cb-host-main studio-employee-desk"
                          data-testid={`office-host-${host.id}`}
                          data-tone={tone}
                          data-state={state}
                          onClick={event => onSelectHost(host.id, event.currentTarget)}
                        >
                          <div className="cb-host-top">
                            <span className="office-host-state" data-tone={STATE_TONES[state] ?? 'neutral'}>
                              <i aria-hidden="true" />
                              {text(state)}
                            </span>
                            <span className="cb-host-peak" data-tone={tone}>
                              {heat === null ? '—' : `${Math.round(heat)}%`}
                            </span>
                          </div>
                          <strong className="office-hostname">{host.hostname || host.id}</strong>
                          <div className="cb-host-meta">
                            <span>{host.ip || text('unavailable')}</span>
                            {spec && <span>{spec}</span>}
                          </div>
                          <div className="office-meters cb-host-meters">
                            {metrics.map((v, i) => {
                              const mt = v === null ? 'unknown' : v >= 80 ? 'hot' : v >= 50 ? 'warm' : 'cool';
                              return (
                                <span key={metricNames[i]} className="office-meter" data-tone={mt}>
                                  <span className="office-meter-label">{metricNames[i]}</span>
                                  <span className="office-meter-track"><i style={{ width: `${v ?? 0}%` }} /></span>
                                  <strong className="office-meter-value">{v === null ? text('unavailable') : `${Number(v.toFixed(1))}%`}</strong>
                                </span>
                              );
                            })}
                          </div>
                        </button>
                        <footer className="cb-host-foot">
                          <span className="cb-host-cluster">
                            {label}
                            {others.length > 0 && ` +${others.length}`}
                          </span>
                          <div className="cb-host-quick">
                            <Tooltip title={text('analyzeResource')}>
                              <button type="button" onClick={() => onNavigate(conversationUrl('host', host.id))} aria-label={text('analyzeResource')}>
                                <MessageOutlined />
                              </button>
                            </Tooltip>
                            <Tooltip title={online ? text('openTerminal') : text('terminalOfflineHint')}>
                              <button
                                type="button"
                                disabled={!online}
                                onClick={() => onNavigate(`/terminal/${encodeURIComponent(host.id)}`)}
                                aria-label={text('openTerminal')}
                              >
                                <CodeOutlined />
                              </button>
                            </Tooltip>
                          </div>
                        </footer>
                      </article>
                    );
                  })}
                </div>
              ) : (
                <p className="cb-empty-zone">{text('emptyZone')}</p>
              )}
            </section>
          );
        })}
      </div>

      {hasSnapshot && matchedCount === 0 && hosts.length > 0 && <Empty description={text('noMatches')} />}
      {visibleCount < matchedCount && (
        <div className="office-load-more-wrap">
          <Button className="office-load-more" onClick={onShowMore}>{text('showMore')}</Button>
        </div>
      )}
    </div>
  );
}
