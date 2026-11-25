import { ArrowRightOutlined } from '@ant-design/icons';
import type { Agent, ClusterVO } from '../../../types';
import {
  employeeAppearance,
  employeeMood,
  formatMemoryCompact,
  hostBottleneck,
  hostHeat,
  hostMetrics,
  hostOsBadge,
  hostState,
  hostTone,
} from '../officeModel';
import type { OfficeKey } from '../officeMessages';
import { EmployeeDeskSprite } from './PixelSprites';

const STATE_TONES: Record<string, string> = {
  online: 'online',
  offline: 'failed',
  unstable: 'warning',
  stale: 'warning',
  unknown: 'neutral',
};

export interface EmployeeDeskProps {
  host: Agent;
  now: number;
  zoneLabel: string;
  otherClusters: ClusterVO[];
  selected: boolean;
  hasActiveTask: boolean;
  onSelect: (trigger: HTMLButtonElement) => void;
  text: (key: OfficeKey, options?: Record<string, unknown>) => string;
}

export function EmployeeDesk({
  host,
  now,
  zoneLabel,
  otherClusters,
  selected,
  hasActiveTask,
  onSelect,
  text,
}: EmployeeDeskProps) {
  const heat = hostHeat(host, now);
  const tone = hostTone(host, now);
  const state = hostState(host, now);
  const mood = employeeMood(host, now);
  const bottleneck = hostBottleneck(host, now);
  const appearance = employeeAppearance(host.id);
  const osBadge = hostOsBadge(host.os);
  const metrics = hostMetrics(host, now);
  const metricNames = [text('cpu'), text('memory'), text('disk')];
  const memLabel = formatMemoryCompact(host.memTotal);
  const specLabel = [host.cpuCores ? `${host.cpuCores}C` : null, memLabel].filter(Boolean).join(' · ');

  return (
    <button
      type="button"
      className="office-host-card studio-employee-desk"
      title={`${host.hostname || host.id}\n${text('ip')}: ${host.ip || text('unavailable')}\n${text(state)} · ${zoneLabel}`}
      data-tone={tone}
      data-state={state}
      data-mood={mood}
      data-selected={selected}
      data-testid={`office-host-${host.id}`}
      onClick={event => onSelect(event.currentTarget)}
    >
      {/* Top 2.5D Pixel Desk Scene (hidden in Roster/List view via CSS) */}
      <span className="studio-desk-stage" aria-hidden="true">
        <EmployeeDeskSprite
          mood={mood}
          appearance={appearance}
          bottleneck={bottleneck}
          hasActiveTask={hasActiveTask}
          osBadge={osBadge}
        />
        {hasActiveTask && <span className="studio-desk-task-pill">{text('activeTaskBadge')}</span>}
      </span>

      {/* Always-visible Telemetry Nameplate */}
      <span className="office-host-card-head">
        <span className="office-host-state" data-tone={STATE_TONES[state] ?? 'neutral'}>
          <i aria-hidden="true" />
          {text(state)}
        </span>
        <span className="office-host-heat" data-tone={tone}>
          {heat === null ? '—' : `${Math.round(heat)}%`}
          <small>{text('peak')}</small>
        </span>
      </span>

      <span className="office-host-identity">
        <strong className="office-hostname">{host.hostname || host.id}</strong>
        <span className="office-host-ip-row">
          <span className="office-host-ip">{host.ip || text('unavailable')}</span>
          {specLabel && <span className="studio-host-spec">{specLabel}</span>}
        </span>
      </span>

      <span className="office-meters">
        {metrics.map((value, index) => {
          const meterTone = value === null ? 'unknown' : value >= 80 ? 'hot' : value >= 50 ? 'warm' : 'cool';
          return (
            <span key={metricNames[index]} className="office-meter" data-tone={meterTone}>
              <span className="office-meter-label">{metricNames[index]}</span>
              <span className="office-meter-track" aria-hidden="true">
                <i style={{ width: `${value === null ? 0 : value}%` }} />
              </span>
              <strong className="office-meter-value">
                {value === null ? text('unavailable') : `${Number(value.toFixed(1))}%`}
              </strong>
            </span>
          );
        })}
      </span>

      <span className="office-host-card-foot">
        <span className="office-host-sector">{zoneLabel}</span>
        {otherClusters.length > 0 && (
          <span
            className="office-host-more"
            title={text('otherClusters', { names: otherClusters.map(cluster => cluster.name).join(', ') })}
          >
            +{otherClusters.length}
          </span>
        )}
        <ArrowRightOutlined />
      </span>
    </button>
  );
}
