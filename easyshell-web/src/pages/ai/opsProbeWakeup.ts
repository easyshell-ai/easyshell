import { opsComparators } from './opsPresentation';

function readSettings(value?: string | null): Record<string, unknown> {
  try {
    return JSON.parse(value ?? '{}') ?? {};
  } catch {
    return {};
  }
}

// Keep these defaults aligned with AiOpsIncidents.evidence: this describes the
// sample that starts an investigation, not the probe's generic health badge.
export function opsProbeWakeup(probe: { kind: string; alertJson?: string | null; configJson?: string | null }) {
  if (probe.alertJson?.trim()) {
    const { metric, threshold, comparator = 'GT' } = readSettings(probe.alertJson);
    const operator = typeof comparator === 'string' ? comparator.toUpperCase() : '';
    if (typeof metric !== 'string' || !metric || typeof threshold !== 'number' || !Number.isFinite(threshold)
      || (operator !== 'NE' && !Object.hasOwn(opsComparators, operator))) return undefined;
    return { metric, comparator: operator, threshold };
  }

  switch (probe.kind) {
    case 'HTTP': {
      const value = readSettings(probe.configJson).expectedStatus;
      const expected = typeof value === 'number' || typeof value === 'string' || typeof value === 'boolean'
        ? Math.trunc(Number(value)) : 0;
      return Number.isFinite(expected) && expected > 0
        ? { metric: 'status_code', comparator: 'NE', threshold: expected }
        : { metric: 'status_code', comparator: 'GTE', threshold: 400 };
    }
    case 'TCP':
    case 'BANDWIDTH':
      return { metric: 'success_percent', comparator: 'LT', threshold: 100 };
    case 'PING':
      return { metric: 'packet_loss_percent', comparator: 'GT', threshold: 0 };
    default:
      return undefined;
  }
}

export const opsNetworkMetricLabels: Readonly<Record<string, readonly [label: string, unit: string]>> = {
  status_code: ['aiOps.httpStatus', ''],
  packet_loss_percent: ['monitor.metrics.packetLoss', '%'],
  success_percent: ['monitor.metrics.success', '%'],
  response_ms: ['monitor.metrics.response', 'ms'],
  rtt_avg_ms: ['monitor.metrics.rttAvg', 'ms'],
  rtt_max_ms: ['monitor.metrics.rttMax', 'ms'],
  connect_ms_avg: ['monitor.metrics.connectAvg', 'ms'],
  connect_ms_max: ['monitor.metrics.connectMax', 'ms'],
  body_bytes: ['monitor.metrics.body', 'B'],
  download_mbps: ['monitor.metrics.bandwidth', 'Mbps'],
};
