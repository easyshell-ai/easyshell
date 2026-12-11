import { Card, Statistic, theme } from 'antd';
import type { CSSProperties, ReactNode } from 'react';
import HelpTip from './HelpTip';
import './PageStats.css';

export interface PageStat {
  key: string;
  label: ReactNode;
  value: ReactNode;
  suffix?: ReactNode;
  hint?: ReactNode;
  tone?: 'default' | 'success' | 'warning' | 'error' | 'info';
  icon?: ReactNode;
}

export default function PageStats({ items, columns }: { items: PageStat[]; columns?: number }) {
  const { token } = theme.useToken();
  // Five values do not divide evenly into 24 columns. Use equal CSS Grid columns on desktop rather than leaving four columns empty.
  const gridStyle = {
    '--es-stat-cols': columns ?? Math.min(Math.max(items.length, 1), 6),
  } as CSSProperties;
  return (
    <div className="es-page-stats" style={gridStyle}>
      {items.map(item => {
        const tone = item.tone ?? 'default';
        return (
          <Card key={item.key} className="es-stat-card" data-tone={tone} styles={{ body: { padding: 14 } }}>
            <div className="es-stat-card-head">
              <span className="es-stat-card-label">
                {item.icon && <span className="es-stat-card-icon">{item.icon}</span>}
                {item.label}
              </span>
              {item.hint && <HelpTip title={item.hint} />}
            </div>
            <Statistic
              value={item.value as number | string}
              suffix={item.suffix}
              valueStyle={{
                fontSize: 24,
                lineHeight: 1.2,
                fontVariantNumeric: 'tabular-nums',
                color: Number(item.value) === 0 && (tone === 'error' || tone === 'warning')
                  ? token.colorText
                  : tone === 'success' ? token.colorSuccess
                    : tone === 'warning' ? token.colorWarning
                      : tone === 'error' ? token.colorError
                        : tone === 'info' ? token.colorInfo : token.colorText,
              }}
            />
          </Card>
        );
      })}
    </div>
  );
}
