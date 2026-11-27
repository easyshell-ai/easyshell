import { Button, Input } from 'antd';
import {
  AppstoreOutlined,
  CheckSquareOutlined,
  DashboardOutlined,
  MessageOutlined,
  PauseCircleOutlined,
  PlayCircleOutlined,
  ReloadOutlined,
  SafetyCertificateOutlined,
} from '@ant-design/icons';
import type { SecurityOverview } from '../../../api/security';
import type { HostFilterKey, OfficeSummary } from '../officeModel';
import type { OfficeKey } from '../officeKeys';
import i18next from 'i18next';
import { normalizeLanguage } from '../../../i18n/localeResources';

export type DashboardViewMode = 'charts' | 'scene';

export interface GameHudProps {
  hasSnapshot: boolean;
  updatedAt: number | null;
  pending: boolean;
  totalHosts: number;
  visibleCount: number;
  matchedCount: number;
  summary: OfficeSummary;
  hotCount: number;
  pendingApprovalsCount: number | null;
  securityOverview: SecurityOverview | null;
  query: string;
  filter: HostFilterKey;
  view: DashboardViewMode;
  motionEnabled: boolean;
  onQueryChange: (value: string) => void;
  onFilterChange: (filter: HostFilterKey) => void;
  onViewChange: (view: DashboardViewMode) => void;
  onToggleMotion: () => void;
  onRefresh: () => void;
  onJump: (kind: 'fit' | 'boss' | 'lounge' | 'restroom') => void;
  onOpenGlobalAi: () => void;
  text: (key: OfficeKey, options?: Record<string, unknown>) => string;
}

export function GameHud({
  hasSnapshot,
  updatedAt,
  pending,
  totalHosts,
  visibleCount,
  matchedCount,
  summary,
  hotCount,
  pendingApprovalsCount,
  securityOverview,
  query,
  filter,
  view,
  motionEnabled,
  onQueryChange,
  onFilterChange,
  onViewChange,
  onToggleMotion,
  onRefresh,
  onJump,
  onOpenGlobalAi,
  text,
}: GameHudProps) {
  const [cpuAvg, memAvg, diskAvg] = summary.averages;
  const locale = normalizeLanguage(i18next.language);

  const filters = [
    { key: 'all', label: text('allHosts') },
    { key: 'attention', label: text('attention'), count: summary.attention },
    { key: 'notOnline', label: text('notOnline'), count: summary.notOnline },
    { key: 'hot', label: text('filterHot'), count: hotCount },
  ] as Array<{ key: HostFilterKey; label: string; count?: number }>;

  if (view === 'charts') {
    return (
      <header className="dash-page-head is-compact">
        <div className="dash-page-head-top">
          <div className="dash-page-title">
            <h1>{text('overviewTitle')}</h1>
            <span className="dash-sync">
              <span className="office-live-dot" />
              {updatedAt ? text('updated', { time: new Date(updatedAt).toLocaleTimeString(locale) }) : text('syncing')}
            </span>
          </div>
          <div className="dash-page-actions">
            <Input.Search
              className="dash-search"
              aria-label={text('searchHosts')}
              placeholder={text('searchHosts')}
              value={query}
              onChange={event => onQueryChange(event.target.value)}
              allowClear
            />
            <Button icon={<MessageOutlined />} onClick={onOpenGlobalAi} title={text('globalAi')}>
              <span className="dash-hide-sm">{text('globalAi')}</span>
            </Button>
            <div className="dash-view-switch" role="group" aria-label={text('viewMode')}>
              <button type="button" aria-pressed onClick={() => onViewChange('charts')}>
                <DashboardOutlined /><span>{text('overviewView')}</span>
              </button>
              <button type="button" onClick={() => onViewChange('scene')}>
                <AppstoreOutlined /><span>{text('sceneView')}</span>
              </button>
            </div>
            <Button type="primary" icon={<ReloadOutlined />} loading={pending} onClick={onRefresh}>
              {text('refresh')}
            </Button>
          </div>
        </div>

        <div className="dash-page-toolbar">
          <div className="dash-filter-group" role="group" aria-label={text('filterStatus')}>
            {filters.map(item => (
              <button
                key={item.key}
                type="button"
                className="dash-chip"
                aria-pressed={filter === item.key}
                onClick={() => onFilterChange(item.key)}
              >
                {item.label}
                {hasSnapshot && typeof item.count === 'number' && item.count > 0 && <small>{item.count}</small>}
              </button>
            ))}
          </div>
          <span className="dash-toolbar-count">{text('matchedHosts', { count: matchedCount, total: totalHosts })}</span>
        </div>
      </header>
    );
  }

  return (
    <>
      {/* Top Floating Bar — Lightweight Translucent Game HUD (Not Cards!) */}
      <header className="hud-top">
        {/* Top-Left: Studio Title & Compact Live Telemetry Strip */}
        <div className="hud-pill hud-vitals">
          <button type="button" className="hud-brand" onClick={() => onJump('boss')}>
            <span className="office-live-dot" />
            <strong>{text('baseTitle')}</strong>
          </button>
          <span className="hud-sep" aria-hidden="true" />
          <button
            type="button"
            className="hud-stat-btn"
            data-active={filter === 'online'}
            data-tone="online"
            onClick={() => onFilterChange(filter === 'online' ? 'all' : 'online')}
          >
            <span>{text('fleetOnline')}</span>
            <strong>{hasSnapshot ? `${summary.online}/${totalHosts}` : '—'}</strong>
          </button>
          <button
            type="button"
            className="hud-stat-btn"
            data-active={filter === 'attention'}
            data-tone={summary.attention > 0 ? 'warning' : 'neutral'}
            onClick={() => onFilterChange(filter === 'attention' ? 'all' : 'attention')}
          >
            <span>{text('attention')}</span>
            <strong>{hasSnapshot ? summary.attention : '—'}</strong>
          </button>
          <span className="hud-sep hud-hide-sm" aria-hidden="true" />
          <span className="hud-avg-strip hud-hide-md" title={text('metricsHint')}>
            <span>CPU <b>{cpuAvg === null ? '—' : `${Math.round(cpuAvg)}%`}</b></span>
            <span>{text('memory')} <b>{memAvg === null ? '—' : `${Math.round(memAvg)}%`}</b></span>
            <span>{text('disk')} <b>{diskAvg === null ? '—' : `${Math.round(diskAvg)}%`}</b></span>
          </span>
          {(pendingApprovalsCount ?? 0) > 0 && (
            <a className="hud-alert-badge" href="/approvals" title={text('pendingApprovals')}>
              <CheckSquareOutlined />
              <span>{pendingApprovalsCount}</span>
            </a>
          )}
          {(securityOverview?.unresolvedFindings ?? 0) > 0 && (
            <a className="hud-alert-badge" href="/security" title={text('securityFindings')}>
              <SafetyCertificateOutlined />
              <span>{securityOverview!.unresolvedFindings}</span>
            </a>
          )}
        </div>

        {/* Top-Right: Search, Quick Filters, Room Jump, Motion, View Switch & Refresh */}
        <div className="hud-pill hud-controls">
          <Input.Search
            size="small"
            className="hud-search"
            aria-label={text('searchHosts')}
            placeholder={text('searchHosts')}
            value={query}
            onChange={event => onQueryChange(event.target.value)}
          />

          <div className="hud-filter-group" role="group" aria-label={text('filterStatus')}>
            {(
              [
                { key: 'all', label: text('allHosts') },
                { key: 'attention', label: text('attention'), count: summary.attention },
                { key: 'notOnline', label: text('notOnline'), count: summary.notOnline },
                { key: 'hot', label: text('filterHot'), count: hotCount },
              ] as Array<{ key: HostFilterKey; label: string; count?: number }>
            ).map(item => (
              <button
                key={item.key}
                type="button"
                className="hud-chip"
                data-key={item.key}
                aria-pressed={filter === item.key}
                onClick={() => onFilterChange(item.key)}
              >
                {item.label}
                {hasSnapshot && typeof item.count === 'number' && item.count > 0 && <small>{item.count}</small>}
              </button>
            ))}
          </div>

          {view === 'scene' && (
            <div className="hud-jump-group hud-hide-lg" role="group" aria-label={text('floorJump')}>
              <button type="button" className="hud-chip" onClick={() => onJump('fit')}>{text('viewFit')}</button>
              <button type="button" className="hud-chip" onClick={() => onJump('boss')}>{text('bossShort')}</button>
              <button type="button" className="hud-chip" onClick={() => onJump('lounge')}>{text('loungeShort')}</button>
              <button type="button" className="hud-chip" onClick={() => onJump('restroom')}>{text('wcShort')}</button>
            </div>
          )}

          {view === 'scene' && (
            <button
              type="button"
              className="hud-icon-btn"
              aria-pressed={motionEnabled}
              onClick={onToggleMotion}
              title={motionEnabled ? text('motionOn') : text('motionOff')}
            >
              {motionEnabled ? <PlayCircleOutlined /> : <PauseCircleOutlined />}
              <span className="hud-hide-xl">{motionEnabled ? text('motionOn') : text('motionOff')}</span>
            </button>
          )}

          <div className="hud-view-switch" role="group" aria-label={text('viewMode')}>
            <button type="button" aria-pressed={false} onClick={() => onViewChange('charts')}>
              <DashboardOutlined />
              <span>{text('overviewView')}</span>
            </button>
            <button type="button" aria-pressed={view === 'scene'} onClick={() => onViewChange('scene')}>
              <AppstoreOutlined />
              <span>{text('sceneView')}</span>
            </button>
          </div>

          <Button size="small" icon={<MessageOutlined />} onClick={onOpenGlobalAi} title={text('globalAi')} />
          <Button
            size="small"
            type="primary"
            className="office-refresh"
            icon={<ReloadOutlined />}
            loading={pending}
            onClick={onRefresh}
            aria-label={text('refreshBase')}
          >
            <span className="hud-hide-xl">{text('refresh')}</span>
          </Button>
        </div>
      </header>

      {/* Bottom-Left Meta Pill (Bulletin itself sits right beside it cleanly) */}
      <footer className="hud-bottom-right-meta">
        <span className="hud-pill hud-meta-pill hud-hide-sm">
          <span>{text('showingHosts', { visible: Math.min(visibleCount, matchedCount), total: matchedCount })}</span>
          {updatedAt && (
            <>
              <span className="hud-sep" aria-hidden="true" />
              <span>{text('updated', { time: new Date(updatedAt).toLocaleTimeString(locale) })}</span>
            </>
          )}
        </span>
      </footer>
    </>
  );
}
