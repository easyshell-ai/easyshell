import type { ActiveMonitorKind, MonitorKind, ProbeSummary } from '../../api/monitor';

export const activeKinds: MonitorKind[] = ['PING', 'TCP', 'HTTP', 'BANDWIDTH', 'SHELL'];
export const monitorKinds: MonitorKind[] = [...activeKinds, 'HEARTBEAT', 'CLUSTER'];
export const isPassive = (kind: MonitorKind) => kind === 'HEARTBEAT' || kind === 'CLUSTER';
export const kindLabel = (kind: MonitorKind) => isPassive(kind) ? `monitorRules.${kind}` : `monitor.kind.${kind}`;
export const monitorStatusColors: Record<string, string> = {
  FIRING: 'error',
  HEALTHY: 'success', UNHEALTHY: 'warning', FAILED: 'error', UNKNOWN: 'default', RUNNING: 'processing', STALE: 'warning',
};

export function monitorStatusKey(status: string) {
  switch (status) {
    case 'FIRING': return 'monitor.summary.alerting';
    case 'PAUSED': return 'aiOps.paused';
    case 'PENDING': return 'aiOps.status.PENDING';
    case 'STALE': return 'aiOps.status.STALE';
    default: return `monitor.status.${status}`;
  }
}

type Metric = { key: string; unit: string; labelKey?: string };
const defaultMetrics: Record<Exclude<ActiveMonitorKind, 'SHELL'>, Metric[]> = {
  PING: [
    { key: 'packet_loss_percent', labelKey: 'monitor.metrics.packetLoss', unit: '%' },
    { key: 'rtt_min_ms', unit: 'ms' },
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
    { key: 'success_percent', labelKey: 'monitor.metrics.success', unit: '%' },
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

export function monitorMetrics(probe: Pick<ProbeSummary, 'kind' | 'resultContractJson'>): Metric[] {
  if (probe.kind !== 'SHELL' && probe.kind !== 'HEARTBEAT' && probe.kind !== 'CLUSTER') return defaultMetrics[probe.kind];
  const { metrics } = readProbeJson(probe.resultContractJson);
  const declared = Array.isArray(metrics) ? metrics.flatMap((item: { key?: unknown; unit?: unknown } | null) =>
    typeof item?.key === 'string' && item.key ? [{ key: item.key, unit: typeof item.unit === 'string' ? item.unit : '' }] : []) : [];
  return declared.length ? declared.map(metric => ({
    ...metric, labelKey: metric.key === 'cpu_percent' || metric.key === 'memory_percent' ? `monitorRules.${metric.key}` : undefined,
  })) : [{ key: 'value', unit: '' }];
}

export function notificationLabel(key: string) {
  return `scheduled.channel.${key === 'wechat-work' ? 'wechatWork' : key}`;
}

const reasonKeys: Record<string, string> = {
  PROBE_DISABLED: 'monitorRules.probePaused',
  RULE_DISABLED: 'aiOps.ruleSwitchOff',
  SUBSCRIPTION_DISABLED: 'monitorRules.subscriptionPaused',
  PLAN_DISABLED: 'aiOps.feedback.planPaused',
  WAKE_PAUSED: 'monitorRules.wakePaused',
  INSTANCE_PAUSED: 'monitorRules.probePaused',
  MANAGED: 'aiOps.feedback.managedMonitor',
  SHADOW: 'monitorRules.shadow',
  INVALID_CONDITION: 'aiOps.planView.conditionUnavailable',
  APPROVAL_REQUIRED: 'monitorRules.approvalRequired',
  OUT_OF_SCOPE: 'aiOps.feedback.scopeChanged',
  TARGET_CHANGED: 'aiOps.feedback.targetUnavailable',
  SIGNAL_STALE: 'aiOps.status.STALE',
  METRIC_NOT_AUTHORIZED: 'monitorRules.metricDenied',
  SHELL_NOT_AUTHORIZED: 'monitorRules.shellRequired',
  REVISION_CHANGED: 'monitorRules.revisionChanged',
  PROBE_PAUSED: 'monitorRules.probePaused',
  LEGACY_DESTINATION: 'monitorRules.legacyDestination',
  NO_DESTINATION: 'monitorRules.noDestinations',
};

export function eligibilityReason(code?: string) {
  return code && Object.hasOwn(reasonKeys, code) ? reasonKeys[code] : undefined;
}
