import { Card, Col, Row, Statistic, theme } from 'antd';
import type { ReactNode } from 'react';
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
  const span = columns ?? (items.length >= 5 ? 4 : items.length === 4 ? 6 : items.length === 3 ? 8 : 12);
  return (
    <Row gutter={[12, 12]} className="es-page-stats">
      {items.map(item => {
        const tone = item.tone ?? 'default';
        return (
          <Col key={item.key} xs={24} sm={12} xl={span}>
            <Card className="es-stat-card" data-tone={tone} styles={{ body: { padding: 14 } }}>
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
                  color: tone === 'success' ? token.colorSuccess
                    : tone === 'warning' ? token.colorWarning
                      : tone === 'error' ? token.colorError
                        : tone === 'info' ? token.colorInfo : token.colorText,
                }}
              />
            </Card>
          </Col>
        );
      })}
    </Row>
  );
}
