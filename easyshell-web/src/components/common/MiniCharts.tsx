import type { CSSProperties } from 'react';
import './MiniCharts.css';

export type MiniChartTone = 'primary' | 'success' | 'warning' | 'error' | 'muted';

const toneColor: Record<MiniChartTone, string> = {
  primary: 'var(--es-color-primary)',
  success: 'var(--es-color-success)',
  warning: 'var(--es-color-warning)',
  error: 'var(--es-color-error)',
  muted: 'var(--es-color-text-tertiary)',
};

/**
 * Tiny SVG trend line for list cards and overview strips. No chart library is
 * involved, so dozens of cards can render without mounting full chart instances.
 */
export function Sparkline({ values, width = 92, height = 26, tone = 'primary', ariaLabel = 'trend' }: {
  values: Array<number | null | undefined>;
  width?: number;
  height?: number;
  tone?: MiniChartTone;
  ariaLabel?: string;
}) {
  const points = values.filter((value): value is number => typeof value === 'number' && Number.isFinite(value));
  if (points.length < 2) return <span className="es-mini-spark-empty">—</span>;
  const min = Math.min(...points);
  const max = Math.max(...points);
  const span = max - min || 1;
  const padding = 2;
  const line = points.map((value, index) => {
    const x = index * width / (points.length - 1);
    const y = height - padding - (value - min) * (height - padding * 2) / span;
    return `${x.toFixed(1)},${y.toFixed(1)}`;
  }).join(' ');
  const area = `0,${height} ${line} ${width},${height}`;
  return (
    <svg
      className="es-mini-spark"
      width={width}
      height={height}
      viewBox={`0 0 ${width} ${height}`}
      role="img"
      aria-label={ariaLabel}
      style={{ '--es-mini-chart-color': toneColor[tone] } as CSSProperties}
    >
      <polygon points={area} fill="color-mix(in srgb, var(--es-mini-chart-color) 12%, transparent)" stroke="none" />
      <polyline
        points={line}
        fill="none"
        stroke="var(--es-mini-chart-color)"
        strokeWidth="1.6"
        strokeLinecap="round"
        strokeLinejoin="round"
      />
    </svg>
  );
}

export interface MiniBarItem {
  key: string;
  label: string;
  value: number | null | undefined;
  color?: string;
}

/** Three compact metric bars for cards where a full chart would dominate. */
export function MiniBars({ items, compact = false }: { items: MiniBarItem[]; compact?: boolean }) {
  return (
    <div className={`es-mini-bars${compact ? ' is-compact' : ''}`}>
      {items.map(item => {
        const value = typeof item.value === 'number' && Number.isFinite(item.value) ? item.value : null;
        return (
          <div className="es-mini-bar" key={item.key}>
            <span className="es-mini-bar-label" title={item.label}>{item.label}</span>
            <span className="es-mini-bar-track" aria-hidden="true">
              <span
                className="es-mini-bar-fill"
                style={{
                  width: `${Math.max(0, Math.min(100, value ?? 0))}%`,
                  background: item.color ?? 'var(--es-color-primary)',
                }}
              />
            </span>
            <span className="es-mini-bar-value">
              {value == null ? '—' : `${value.toFixed(value >= 10 ? 0 : 1)}%`}
            </span>
          </div>
        );
      })}
    </div>
  );
}

/** Compact online-member ring. The center label shows the raw count, not just a percentage. */
export function MiniDonut({ percent, label, sublabel, size = 58, stroke = 6, tone = 'success' }: {
  percent: number;
  label: string;
  sublabel?: string;
  size?: number;
  stroke?: number;
  tone?: MiniChartTone;
}) {
  const safe = Math.max(0, Math.min(100, percent));
  const radius = (size - stroke) / 2;
  const circumference = 2 * Math.PI * radius;
  const dash = circumference * safe / 100;
  return (
    <div
      className="es-mini-donut"
      style={{ width: size, height: size, '--es-mini-chart-color': toneColor[tone] } as CSSProperties}
      role="img"
      aria-label={`${label}${sublabel ? ` ${sublabel}` : ''}`}
    >
      <svg width={size} height={size} viewBox={`0 0 ${size} ${size}`} aria-hidden="true">
        <circle
          cx={size / 2}
          cy={size / 2}
          r={radius}
          fill="none"
          stroke="var(--es-color-fill-tertiary)"
          strokeWidth={stroke}
        />
        <circle
          cx={size / 2}
          cy={size / 2}
          r={radius}
          fill="none"
          stroke="var(--es-mini-chart-color)"
          strokeWidth={stroke}
          strokeLinecap="round"
          strokeDasharray={`${dash} ${circumference - dash}`}
        />
      </svg>
      <span className="es-mini-donut-text">
        <strong>{label}</strong>
        {sublabel && <small>{sublabel}</small>}
      </span>
    </div>
  );
}
