import type { MetricSnapshot } from '../../types';

export interface FleetTrendPoint {
  time: string;
  cpuUsage: number | null;
  memUsage: number | null;
  diskUsage: number | null;
}

interface Bucket {
  cpu: number[];
  mem: number[];
  disk: number[];
}

function average(values: number[]): number | null {
  if (values.length === 0) return null;
  const sum = values.reduce((total, value) => total + value, 0);
  return Math.round((sum / values.length) * 10) / 10;
}

/**
 * Align host snapshots into minute buckets so a fleet trend is not dominated by
 * hosts that happen to report more often.
 */
export function buildFleetTrend(metricsByHost: Record<string, MetricSnapshot[]>): FleetTrendPoint[] {
  const buckets = new Map<string, Bucket>();
  for (const points of Object.values(metricsByHost)) {
    for (const point of points) {
      if (!point.recordedAt) continue;
      const epoch = Date.parse(point.recordedAt);
      if (!Number.isFinite(epoch)) continue;
      const time = new Date(Math.floor(epoch / 60000) * 60000).toISOString();
      let bucket = buckets.get(time);
      if (!bucket) {
        bucket = { cpu: [], mem: [], disk: [] };
        buckets.set(time, bucket);
      }
      if (typeof point.cpuUsage === 'number' && Number.isFinite(point.cpuUsage)) bucket.cpu.push(point.cpuUsage);
      if (typeof point.memUsage === 'number' && Number.isFinite(point.memUsage)) bucket.mem.push(point.memUsage);
      if (typeof point.diskUsage === 'number' && Number.isFinite(point.diskUsage)) bucket.disk.push(point.diskUsage);
    }
  }
  return [...buckets.entries()]
    .sort(([left], [right]) => left.localeCompare(right))
    .map(([time, bucket]) => ({
      time,
      cpuUsage: average(bucket.cpu),
      memUsage: average(bucket.mem),
      diskUsage: average(bucket.disk),
    }));
}

/** Current fleet average from the host list, used before history is available. */
export function currentFleetAverage(
  hosts: Array<{ cpuUsage?: number | null; memUsage?: number | null; diskUsage?: number | null }>,
): Omit<FleetTrendPoint, 'time'> {
  const values = (key: 'cpuUsage' | 'memUsage' | 'diskUsage') => hosts
    .map(host => host[key])
    .filter((value): value is number => typeof value === 'number' && Number.isFinite(value));
  return {
    cpuUsage: average(values('cpuUsage')),
    memUsage: average(values('memUsage')),
    diskUsage: average(values('diskUsage')),
  };
}
