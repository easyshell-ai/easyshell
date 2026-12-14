import type { MonitorKind, MonitorProbe } from '../../api/monitor';

export const monitorKinds: MonitorKind[] = ['PING', 'TCP', 'HTTP', 'BANDWIDTH', 'SHELL'];
export const monitorStatusColors: Record<string, string> = {
  HEALTHY: 'success', UNHEALTHY: 'warning', FAILED: 'error', UNKNOWN: 'default', RUNNING: 'processing',
};

type Metric = { key: string; unit: string; labelKey?: string };
const defaultMetrics: Record<Exclude<MonitorKind, 'SHELL'>, Metric[]> = {
  PING: [
    { key: 'packet_loss_percent', labelKey: 'monitor.metrics.packetLoss', unit: '%' },
    { key: 'rtt_avg_ms', labelKey: 'monitor.metrics.rttAvg', unit: 'ms' },
    { key: 'rtt_max_ms', labelKey: 'monitor.metrics.rttMax', unit: 'ms' },
  ],
  TCP: [
    { key: 'success_percent', labelKey: 'monitor.metrics.success', unit: '%' },
    { key: 'connect_ms_avg', labelKey: 'monitor.metrics.connectAvg', unit: 'ms' },
    { key: 'connect_ms_max', labelKey: 'monitor.metrics.connectMax', unit: 'ms' },
  ],
  HTTP: [
    { key: 'response_ms', labelKey: 'monitor.metrics.response', unit: 'ms' },
    { key: 'status_code', labelKey: 'monitor.metrics.statusCode', unit: '' },
    { key: 'body_bytes', labelKey: 'monitor.metrics.body', unit: 'bytes' },
  ],
  BANDWIDTH: [
    { key: 'mbps', labelKey: 'monitor.metrics.bandwidth', unit: 'Mbps' },
    { key: 'duration_ms', labelKey: 'monitor.metrics.duration', unit: 'ms' },
    { key: 'bytes', labelKey: 'monitor.metrics.bytes', unit: 'bytes' },
  ],
};

export function readProbeJson(value?: string | null): Record<string, unknown> {
  if (!value) return {};
  try {
    const parsed = JSON.parse(value);
    return parsed && typeof parsed === 'object' ? parsed as Record<string, unknown> : {};
  } catch {
    return {};
  }
}

export function monitorMetrics(probe: MonitorProbe): Metric[] {
  if (probe.kind !== 'SHELL') return defaultMetrics[probe.kind];
  const { metrics } = readProbeJson(probe.resultContractJson);
  const declared = Array.isArray(metrics) ? metrics.flatMap((item: { key?: unknown; unit?: unknown } | null) =>
    typeof item?.key === 'string' && item.key ? [{ key: item.key, unit: typeof item.unit === 'string' ? item.unit : '' }] : []) : [];
  return declared.length ? declared : [{ key: 'value', unit: '' }];
}
