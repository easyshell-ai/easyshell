import { describe, expect, it } from 'vitest';
import { buildFleetTrend, currentFleetAverage } from './hostTrend';
import type { MetricSnapshot } from '../../types';

function snapshot(host: string, recordedAt: string, cpu: number, mem: number, disk: number): MetricSnapshot {
  return { id: 1, agentId: host, cpuUsage: cpu, memUsage: mem, diskUsage: disk, recordedAt };
}

describe('host fleet trend', () => {
  it('aligns host samples by minute and averages each metric', () => {
    const trend = buildFleetTrend({
      a: [
        snapshot('a', '2026-11-27T10:00:05Z', 20, 40, 60),
        snapshot('a', '2026-11-27T10:01:05Z', 30, 50, 70),
      ],
      b: [
        snapshot('b', '2026-11-27T15:45:45+05:45', 40, 60, 80),
      ],
    });
    expect(trend).toEqual([
      { time: '2026-11-27T10:00:00.000Z', cpuUsage: 30, memUsage: 50, diskUsage: 70 },
      { time: '2026-11-27T10:01:00.000Z', cpuUsage: 30, memUsage: 50, diskUsage: 70 },
    ]);
  });

  it('ignores missing values without dropping the whole point', () => {
    const trend = buildFleetTrend({
      a: [{ id: 1, agentId: 'a', cpuUsage: 12, memUsage: null as never, diskUsage: 50, recordedAt: '2026-11-27T10:00:00' }],
    });
    expect(trend[0].cpuUsage).toBe(12);
    expect(trend[0].memUsage).toBeNull();
    expect(trend[0].diskUsage).toBe(50);
  });

  it('computes the current fleet average and tolerates empty data', () => {
    expect(currentFleetAverage([{ cpuUsage: 10, memUsage: 20, diskUsage: 30 }, { cpuUsage: 30, memUsage: 40, diskUsage: 50 }]))
      .toEqual({ cpuUsage: 20, memUsage: 30, diskUsage: 40 });
    expect(currentFleetAverage([])).toEqual({ cpuUsage: null, memUsage: null, diskUsage: null });
  });
});
