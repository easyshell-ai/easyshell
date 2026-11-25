import { useEffect, useState } from 'react';
import request, { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import type { ApiResponse, MetricSnapshot } from '../../../types';
import type { OfficeKey } from '../officeMessages';

const WIDTH = 260;
const HEIGHT = 68;
const PAD_X = 6;
const PAD_Y = 8;

function buildPath(points: MetricSnapshot[], getter: (item: MetricSnapshot) => number | null | undefined): string {
  const valid = points
    .map((item, idx) => ({ idx, val: getter(item) }))
    .filter((entry): entry is { idx: number; val: number } =>
      typeof entry.val === 'number' && Number.isFinite(entry.val) && entry.val >= 0 && entry.val <= 100);
  if (valid.length < 2) return '';
  const denom = Math.max(1, points.length - 1);
  return valid
    .map((entry, i) => {
      const x = PAD_X + (entry.idx / denom) * (WIDTH - PAD_X * 2);
      const y = PAD_Y + (1 - entry.val / 100) * (HEIGHT - PAD_Y * 2);
      return `${i === 0 ? 'M' : 'L'}${x.toFixed(1)},${y.toFixed(1)}`;
    })
    .join(' ');
}

export function MetricSparkline({
  agentId,
  text,
}: {
  agentId: string;
  text: (key: OfficeKey, options?: Record<string, unknown>) => string;
}) {
  const [state, setState] = useState<{ status: 'loading' | 'ready' | 'empty'; items: MetricSnapshot[] }>({
    status: 'loading',
    items: [],
  });

  useEffect(() => {
    let disposed = false;
    const accountEpoch = getSessionEpoch();
    const unsubscribe = subscribeSessionEpoch(() => {
      disposed = true;
      setState({ status: 'empty', items: [] });
    });
    void Promise.resolve(
      request.get(`/v1/host/${encodeURIComponent(agentId)}/metrics`, { params: { range: '1h' } }) as Promise<ApiResponse<MetricSnapshot[]>>,
    )
      .then(response => {
        if (disposed || accountEpoch !== getSessionEpoch()) return;
        if (!response || response.code !== 200 || !Array.isArray(response.data) || response.data.length < 2) {
          setState({ status: 'empty', items: [] });
          return;
        }
        setState({ status: 'ready', items: response.data.slice(-60) });
      })
      .catch(() => {
        if (!disposed && accountEpoch === getSessionEpoch()) setState({ status: 'empty', items: [] });
      });
    return () => {
      disposed = true;
      unsubscribe();
    };
  }, [agentId]);

  if (state.status === 'loading') {
    return (
      <section className="studio-sparkline" aria-label={text('trendTitle')}>
        <header className="studio-sparkline-head">
          <span>{text('trendTitle')}</span>
        </header>
        <p className="studio-sparkline-note">{text('trendLoading')}</p>
      </section>
    );
  }

  if (state.status === 'empty') {
    return (
      <section className="studio-sparkline" aria-label={text('trendTitle')}>
        <header className="studio-sparkline-head">
          <span>{text('trendTitle')}</span>
        </header>
        <p className="studio-sparkline-note">{text('trendEmpty')}</p>
      </section>
    );
  }

  const cpuPath = buildPath(state.items, item => item.cpuUsage);
  const memPath = buildPath(state.items, item => item.memUsage);
  const diskPath = buildPath(state.items, item => item.diskUsage);

  return (
    <section className="studio-sparkline" aria-label={text('trendTitle')}>
      <header className="studio-sparkline-head">
        <span>{text('trendTitle')}</span>
        <div className="studio-sparkline-legend">
          <span><i data-series="cpu" />{text('cpu')}</span>
          <span><i data-series="mem" />{text('memory')}</span>
          <span><i data-series="disk" />{text('disk')}</span>
        </div>
      </header>
      <svg viewBox={`0 0 ${WIDTH} ${HEIGHT}`} role="img" aria-label={text('trendTitle')}>
        <line x1={PAD_X} y1={PAD_Y} x2={WIDTH - PAD_X} y2={PAD_Y} className="studio-spark-grid" />
        <line x1={PAD_X} y1={HEIGHT / 2} x2={WIDTH - PAD_X} y2={HEIGHT / 2} className="studio-spark-grid" />
        <line x1={PAD_X} y1={HEIGHT - PAD_Y} x2={WIDTH - PAD_X} y2={HEIGHT - PAD_Y} className="studio-spark-grid" />
        {diskPath && <path d={diskPath} className="studio-spark-line" data-series="disk" />}
        {memPath && <path d={memPath} className="studio-spark-line" data-series="mem" />}
        {cpuPath && <path d={cpuPath} className="studio-spark-line" data-series="cpu" />}
      </svg>
    </section>
  );
}
