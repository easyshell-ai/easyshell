import { Button, Empty, Tag, Typography } from 'antd';
import {
  ArrowRightOutlined, CheckCircleOutlined, CloudServerOutlined, DashboardOutlined, FireOutlined,
  SafetyCertificateOutlined, ThunderboltOutlined,
} from '@ant-design/icons';
import { Link } from 'react-router-dom';
import dayjs from 'dayjs';
import { useTranslation } from 'react-i18next';
import type { SecurityOverview } from '../../../api/security';
import type { Agent, ClusterDetailVO, ClusterVO, DashboardStats, Task } from '../../../types';
import './DashboardOverview.css';

interface Props {
  stats: DashboardStats | null;
  statsError: boolean;
  hosts: Agent[];
  filteredHosts: Agent[];
  clusters: ClusterVO[];
  details: Map<number, ClusterDetailVO>;
  pendingApprovalsCount: number | null;
  securityOverview: SecurityOverview | null;
  onOpenHost: (id: string) => void;
  onOpenSecurity: () => void;
  onOpenApprovals: () => void;
  onClearFilters: () => void;
}

const taskState = (status: number) => {
  switch (status) {
    case 0: return 'pending';
    case 1: return 'running';
    case 2: return 'success';
    case 3: return 'partialFailed';
    case 4: return 'failed';
    case 5: return 'cancelled';
    case 6: return 'confirmation';
    default: return 'unknown';
  }
};

const taskTone = (status: number) => {
  if (status === 2) return 'success';
  if (status === 3) return 'warning';
  if (status === 4) return 'error';
  if (status === 1) return 'processing';
  if (status === 6) return 'gold';
  return 'default';
};

const clampPercent = (value: number | null | undefined) => {
  if (value == null || !Number.isFinite(value)) return 0;
  return Math.max(0, Math.min(100, Math.round(value)));
};

const metricTone = (value: number | null | undefined) => {
  if (value == null) return 'muted';
  if (value >= 90) return 'hot';
  if (value >= 70) return 'warm';
  return 'cool';
};

export default function DashboardOverview({
  stats, statsError, hosts, filteredHosts, clusters, details, pendingApprovalsCount, securityOverview,
  onOpenHost, onOpenSecurity, onOpenApprovals, onClearFilters,
}: Props) {
  const { t } = useTranslation();
  const online = hosts.filter(host => host.status === 1);
  const withMetric = (value: unknown): number | null => typeof value === 'number' && Number.isFinite(value) ? value : null;
  // Only the dashboard snapshot validates measurement freshness independently of host status.
  const fleet = statsError ? null : stats;
  const cpu = withMetric(fleet?.avgCpuUsage);
  const mem = withMetric(fleet?.avgMemUsage);
  const disk = withMetric(fleet?.avgDiskUsage);
  const samples = new Map(fleet?.onlineAgentDetails?.map(detail => [detail.id, detail]));
  const recentTasks: Task[] = stats?.recentTasks ?? [];
  const successRate = withMetric(stats?.taskSuccessRate);
  const unresolved = securityOverview?.unresolvedFindings ?? 0;
  const severity = securityOverview?.bySeverity ?? {};
  const severityTotal = Object.values(severity).reduce((sum, value) => sum + value, 0) || 1;
  const taskTotal = (stats?.todaySuccessTasks ?? 0) + (stats?.todayFailedTasks ?? 0);

  const clusterByHost = new Map<string, string>();
  for (const cluster of clusters) {
    for (const member of details.get(cluster.id)?.agents ?? []) {
      if (!clusterByHost.has(member.id)) clusterByHost.set(member.id, cluster.name);
    }
  }
  const fleetHosts = filteredHosts.map(host => {
    const detail = samples.get(host.id);
    const sample = host.status === 1 && host.generation != null && host.generation > 0
      && detail?.generation === host.generation ? detail : undefined;
    const cpu = withMetric(sample?.cpuUsage);
    const mem = withMetric(sample?.memUsage);
    const disk = withMetric(sample?.diskUsage);
    return { host, cpu, mem, disk, load: Math.max(cpu ?? -1, mem ?? -1, disk ?? -1) };
  })
    .sort((left, right) => Number(right.host.status !== 1) - Number(left.host.status !== 1) || right.load - left.load)
    .slice(0, 6);
  const highCpu = fleet?.highCpuAgents ?? 0;
  const highMem = fleet?.highMemAgents ?? 0;
  const highDisk = fleet?.highDiskAgents ?? 0;
  const loadAlerts = [
    { key: 'cpu', count: highCpu, tone: 'error' as const, label: t('dashboard.charts.highCpu', { count: highCpu }) },
    { key: 'mem', count: highMem, tone: 'warning' as const, label: t('dashboard.charts.highMemory', { count: highMem }) },
    { key: 'disk', count: highDisk, tone: 'warning' as const, label: t('dashboard.charts.highDisk', { count: highDisk }) },
  ].filter(item => item.count > 0);

  const clusterRows = clusters.map(cluster => {
    const detail = details.get(cluster.id);
    const members = detail?.agents ?? [];
    const active = members.filter(member => member.status === 1).length;
    return { cluster, members: members.length || cluster.agentCount || 0, active };
  }).sort((a, b) => b.members - a.members).slice(0, 6);

  const pulseItems = [
    {
      key: 'fleet', label: t('dashboard.charts.fleet'), value: fleet?.totalAgents ?? hosts.length,
      sub: t('dashboard.charts.onlineCount', { count: fleet?.onlineAgents ?? online.length }),
      icon: <CloudServerOutlined />, tone: 'info',
    },
    {
      key: 'today', label: t('dashboard.charts.todayTasks'), value: stats?.todayTasks ?? '—',
      sub: stats?.tasksAvailable === false ? t('dashboard.charts.unavailable') : t('dashboard.charts.todayTasksHint'),
      icon: <ThunderboltOutlined />, tone: 'default',
    },
    {
      key: 'success', label: t('dashboard.charts.successRate'),
      value: successRate == null ? '—' : `${successRate.toFixed(1)}%`,
      sub: taskTotal ? `${stats?.todaySuccessTasks ?? 0} / ${taskTotal}` : t('dashboard.charts.noTaskData'),
      icon: <CheckCircleOutlined />, tone: successRate != null && successRate < 80 ? 'warning' : 'success',
    },
    {
      key: 'risk', label: t('dashboard.charts.unresolvedFindings'), value: unresolved,
      sub: t('dashboard.charts.securityHint'), icon: <SafetyCertificateOutlined />,
      tone: unresolved > 0 ? 'error' : 'success',
    },
    {
      key: 'approval', label: t('dashboard.charts.pendingApprovals'), value: pendingApprovalsCount ?? '—',
      sub: t('dashboard.charts.approvalHint'), icon: <DashboardOutlined />,
      tone: (pendingApprovalsCount ?? 0) > 0 ? 'warning' : 'default',
    },
  ];

  return <div className="dash-overview" data-testid="dashboard-overview">
    <section className="dash-pulse" aria-label={t('dashboard.charts.fleet')}>
      {pulseItems.map(item => <div className="dash-pulse-item" key={item.key} data-tone={item.tone}>
        <span className="dash-pulse-label"><i>{item.icon}</i>{item.label}</span>
        <strong>{item.value}</strong>
        <small>{item.sub}</small>
      </div>)}
    </section>

    <div className="dash-layout">
      <div className="dash-main">
        <section className="dash-panel dash-fleet-panel">
          <header className="dash-panel-head">
            <div>
              <span className="dash-panel-kicker">{t('dashboard.charts.fleet')}</span>
              <h2><FireOutlined /> {t('dashboard.charts.hostHealth')}<span className="dash-panel-count">{filteredHosts.length} / {hosts.length}</span></h2>
            </div>
            <Link className="dash-panel-link" to="/host">{t('dashboard.charts.viewHosts')} <ArrowRightOutlined /></Link>
          </header>

          <div className="dash-vitals-strip">
            {[
              { key: 'cpu', label: t('dashboard.charts.cpu'), value: cpu },
              { key: 'mem', label: t('dashboard.charts.memory'), value: mem },
              { key: 'disk', label: t('dashboard.charts.disk'), value: disk },
            ].map(item => <div className="dash-vital" key={item.key} data-tone={metricTone(item.value)}>
              <div><span>{item.label}</span><b>{item.value == null ? '—' : `${Math.round(item.value)}%`}</b></div>
              <span className="dash-bar"><i style={{ width: `${clampPercent(item.value)}%` }} /></span>
              <small>{t('dashboard.charts.average')}</small>
            </div>)}
            <div className="dash-vital-alerts">
              {loadAlerts.map(item => <Tag key={item.key} color={item.tone}>{item.label}</Tag>)}
              {loadAlerts.length === 0 && hosts.length > 0 && (cpu != null && mem != null && disk != null
                ? <Tag color="success">{t('dashboard.charts.balanced')}</Tag>
                : <Tag>{t('dashboard.charts.unavailable')}</Tag>)}
            </div>
          </div>

          {fleetHosts.length === 0 ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE}
            description={hosts.length ? t('dashboard.charts.noMatches') : t('dashboard.charts.noMetrics')}>
            {hosts.length > 0 && <Button size="small" onClick={onClearFilters}>{t('common.reset')}</Button>}
          </Empty> : (
            <div className="dash-host-grid">
              {fleetHosts.map(({ host, cpu, mem, disk }) => {
                const onlineHost = host.status === 1;
                const cluster = clusterByHost.get(host.id);
                return <button type="button" className="dash-host-card" key={host.id}
                  data-testid={`dash-host-card-${host.id}`}
                  data-status={onlineHost ? 'online' : 'offline'} onClick={() => onOpenHost(host.id)}>
                  <div className="dash-host-head">
                    <div className="dash-host-identity">
                      <strong>{host.hostname || host.id}</strong>
                      <span>{host.ip || '—'}</span>
                    </div>
                    <span className="dash-host-status"><i />{onlineHost ? t('dashboard.charts.online') : t('dashboard.charts.offline')}</span>
                  </div>
                  <div className="dash-host-sub">
                    <span>{cluster || t('dashboard.charts.ungrouped')}</span>
                    <span>{host.os || '—'} · {host.arch || '—'}</span>
                  </div>
                  <div className="dash-host-metrics">
                    {[
                      { key: 'cpu', label: t('dashboard.charts.cpu'), value: cpu },
                      { key: 'mem', label: t('dashboard.charts.memory'), value: mem },
                      { key: 'disk', label: t('dashboard.charts.disk'), value: disk },
                    ].map(metric => <div className="dash-host-metric" key={metric.key} data-tone={metricTone(metric.value)}>
                      <span>{metric.label}</span>
                      <b>{metric.value == null ? '—' : `${Math.round(metric.value)}%`}</b>
                      <span className="dash-bar"><i style={{ width: `${clampPercent(metric.value)}%` }} /></span>
                    </div>)}
                  </div>
                  <span className="dash-host-open">{t('dashboard.charts.openHost')} <ArrowRightOutlined /></span>
                </button>;
              })}
            </div>
          )}
        </section>

        <section className="dash-panel">
          <header className="dash-panel-head">
            <div>
              <span className="dash-panel-kicker">{t('dashboard.charts.todayTasks')}</span>
              <h2>{t('dashboard.charts.taskActivity')}</h2>
            </div>
            <Link className="dash-panel-link" to="/task">{t('dashboard.charts.viewTasks')} <ArrowRightOutlined /></Link>
          </header>
          <div className="dash-task-summary">
            <div data-tone="success"><span>{t('dashboard.charts.success')}</span><b>{stats?.todaySuccessTasks ?? 0}</b></div>
            <div data-tone="error"><span>{t('dashboard.charts.failed')}</span><b>{stats?.todayFailedTasks ?? 0}</b></div>
            <div data-tone="muted"><span>{t('dashboard.charts.successRate')}</span><b>{successRate == null ? '—' : `${successRate.toFixed(1)}%`}</b></div>
          </div>
          {statsError ? <Typography.Text type="warning">{t('dashboard.charts.statsUnavailable')}</Typography.Text>
            : recentTasks.length === 0 ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('dashboard.charts.noTasks')} /> : (
              <div className="dash-task-list">
                {recentTasks.slice(0, 6).map(task => <Link className="dash-task-row" key={task.id} to={`/task?taskId=${encodeURIComponent(task.id)}`}>
                  <span className={`dash-task-dot is-${taskState(task.status)}`} />
                  <span className="dash-task-name">{task.name || task.id}</span>
                  <span className="dash-task-time">
                    {task.createdAt ? dayjs(task.createdAt).format('MM-DD HH:mm:ss') : '—'}
                  </span>
                  <Tag color={taskTone(task.status)}>
                    {t(`status.task.${taskState(task.status)}`, { defaultValue: t('common.unknown') })}
                  </Tag>
                </Link>)}
              </div>)}
        </section>
      </div>

      <aside className="dash-side">
        <section className="dash-panel">
          <header className="dash-panel-head">
            <div>
              <span className="dash-panel-kicker">{t('dashboard.charts.securityHint')}</span>
              <h2>{t('dashboard.charts.security')}</h2>
            </div>
            <Button type="link" size="small" onClick={onOpenSecurity}>{t('dashboard.charts.openSecurity')} <ArrowRightOutlined /></Button>
          </header>
          <div className="dash-security-total"><strong>{unresolved}</strong><span>{t('dashboard.charts.unresolvedFindings')}</span></div>
          {(['HIGH', 'MEDIUM', 'LOW'] as const).map(level => {
            const count = severity[level] ?? 0;
            return <div className="dash-severity" key={level} data-tone={level.toLowerCase()}>
              <span>{t(`security.severity.${level}`)}</span>
              <span className="dash-bar"><i style={{ width: `${Math.round(count * 100 / severityTotal)}%` }} /></span>
              <b>{count}</b>
            </div>;
          })}
          {(pendingApprovalsCount ?? 0) > 0 && <Button block icon={<CheckCircleOutlined />} onClick={onOpenApprovals}>
            {t('dashboard.charts.reviewApprovals', { count: pendingApprovalsCount })}
          </Button>}
        </section>

        <section className="dash-panel">
          <header className="dash-panel-head">
            <div>
              <span className="dash-panel-kicker">{t('dashboard.charts.clusterMembers', { count: clusters.length })}</span>
              <h2>{t('dashboard.charts.clusterCoverage')}</h2>
            </div>
            <Link className="dash-panel-link" to="/cluster">{t('dashboard.charts.viewClusters')} <ArrowRightOutlined /></Link>
          </header>
          {clusterRows.length === 0 ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('dashboard.charts.noClusters')} /> :
            <div className="dash-cluster-list">{clusterRows.map(row => <div className="dash-cluster-row" key={row.cluster.id}>
              <span>{row.cluster.name}<small>{t('dashboard.charts.clusterMembers', { count: row.members })}</small></span>
              <span className="dash-bar" data-tone="cool"><i style={{ width: `${row.members ? Math.round(row.active * 100 / row.members) : 0}%` }} /></span>
              <b>{row.active}/{row.members}</b>
            </div>)}</div>}
        </section>
      </aside>
    </div>

    {stats?.tasksAvailable === false && <Typography.Text type="secondary" className="dash-footnote">
      {t('dashboard.charts.taskUnavailableHint')}
    </Typography.Text>}
  </div>;
}
