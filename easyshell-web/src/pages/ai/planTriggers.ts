import { useCallback } from 'react';
import { useSearchParams } from 'react-router-dom';
import { listOpsPlanMonitors, type OpsPlan, type OpsRule } from '../../api/aiOps';
import {
  getMonitorPage, getPlanTriggers, type MonitorRow, type RuleView, type SubscriptionView,
} from '../../api/monitor';
import { useOpsResource } from '../../hooks/useOpsResource';
import { positiveId } from '../monitor/monitorLocation';
import { readProbeJson } from '../monitor/probeFields';

export const tcpEndpoint = (host: string, port: number) => `${host.includes(':') ? `[${host}]` : host}:${port}`;
export const isTcpEndpoint = (address: string) => /^(?:\[[^\]]+\]|[^:/]+):\d+$/.test(address);
const needsTcpPort = ({ probe }: MonitorRow) => probe.kind === 'TCP' && !isTcpEndpoint(probe.target);

export interface PlanBinding {
  row: MonitorRow;
  rule: RuleView;
  sub: SubscriptionView;
}

export interface HostTemplate {
  key: string;
  kind: 'host';
  definition: OpsRule;
  instances: Map<number, PlanBinding>;
  wakeAllowed?: boolean;
  active?: number;
}

export type PlanTrigger = HostTemplate
  | { key: string; kind: 'network' | 'trigger'; binding: PlanBinding; target: string; active?: number }
  | { key: string; kind: 'missing'; target?: string };

export function usePlanTriggers(plan: OpsPlan) {
  const [params] = useSearchParams();
  const load = useCallback(async () => {
    const response = await getPlanTriggers(plan.id);
    if (response.data?.plan.id !== plan.id) throw new Error();
    return response;
  }, [plan.id]);
  const sources = useOpsResource(load, 15000);
  const items = sources.data?.items ?? [];
  const triggerId = positiveId(params.get('triggerId'));
  const subscriptionId = positiveId(params.get('subscriptionId'));
  const overflow = items.some(row => row.ruleCount > row.rules.length);
  const needExact = overflow && !!(triggerId || subscriptionId) && !items.some(row => row.rules.some(rule =>
    (!triggerId || rule.id === triggerId) && rule.subscriptions.some(sub =>
      sub.planId === plan.id && (!subscriptionId || sub.id === subscriptionId))));
  const loadExact = useCallback(() => getMonitorPage({ page: 1, size: 1, planId: plan.id, triggerId, subscriptionId }),
    [plan.id, triggerId, subscriptionId]);
  const exact = useOpsResource(loadExact, 15000, needExact);
  // Only legacy links can use the plan monitor lookup. Subscriptions carry their endpoint in the projection.
  const ports = plan.networkTargets?.some(isTcpEndpoint) ? items.filter(row => needsTcpPort(row)
    && row.rules.some(rule => rule.source === 'NETWORK' && rule.subscriptions.some(sub => sub.planId === plan.id)))
    .map(({ probe }) => `${probe.id}:${probe.version}`).join(',') : '';
  const needsPorts = !!ports;
  const loadEndpoints = useCallback(async () => {
    if (!ports) throw new Error();
    return listOpsPlanMonitors(plan.id);
  }, [plan.id, ports]);
  const endpoints = useOpsResource(loadEndpoints, undefined, needsPorts);
  const targetByProbe = new Map<number, string>();
  for (const item of endpoints.data ?? []) {
    if (item.kind !== 'TCP') continue;
    if (isTcpEndpoint(item.target)) {
      targetByProbe.set(item.probeId, item.target);
      continue;
    }
    const port = readProbeJson(item.configJson).port;
    if (typeof port === 'number' && Number.isInteger(port) && port > 0 && port <= 65535) {
      targetByProbe.set(item.probeId, tcpEndpoint(item.target, port));
    }
  }
  const bindings: PlanBinding[] = [];
  const seen = new Set<string>();
  for (const row of [...items, ...(needExact ? exact.data?.items ?? [] : [])]) {
    for (const rule of row.rules) {
      for (const sub of rule.subscriptions) {
        if (sub.planId !== plan.id || rule.source === 'ALERT') continue;
        const key = `${row.probe.id}:${rule.source}:${rule.id}:${sub.id}`;
        if (!seen.has(key)) bindings.push({ row, rule, sub });
        seen.add(key);
      }
    }
  }
  const stale = sources.stale || needExact && exact.stale || needsPorts && endpoints.stale;
  const loading = sources.loading || needExact && exact.loading || needsPorts && endpoints.loading;
  const reload = () => {
    sources.reload();
    if (needExact) exact.reload();
    if (needsPorts) endpoints.reload();
  };
  return { bindings, targetByProbe, overflow, stale, loading, reload, plan: sources.data?.plan };
}

export type PlanSources = ReturnType<typeof usePlanTriggers>;

export function planTriggerRows(definitions: OpsRule[], enabled: boolean, plan?: OpsPlan, sources?: PlanSources): PlanTrigger[] {
  const snapshot = sources?.plan;
  const wakeKnown = !plan || !snapshot || (plan.enabled === snapshot.enabled
    && plan.wakeEnabled === snapshot.wakeEnabled && plan.wakeVersion === snapshot.wakeVersion);
  const awake = wakeKnown ? enabled && plan?.wakeEnabled !== false : undefined;
  const hosts = new Map<number, Map<number, PlanBinding>>();
  const others: PlanTrigger[] = [];
  const configured = new Set<number>();
  const addresses = new Set<string>();
  for (const binding of sources?.bindings ?? []) {
    const { row, rule, sub } = binding;
    const id = row.probe.id;
    if (rule.source === 'HOST' && rule.legacyRuleId != null) {
      const instances = hosts.get(rule.legacyRuleId) ?? new Map<number, PlanBinding>();
      instances.set(id, binding);
      hosts.set(rule.legacyRuleId, instances);
      continue;
    }
    const network = rule.source === 'NETWORK';
    if (!network && (rule.source !== 'TRIGGER' || !rule.id || !sub.id)) continue;
    const target = network && needsTcpPort(row) ? sources?.targetByProbe.get(id) ?? row.probe.target : row.probe.target;
    configured.add(id);
    if (['HTTP', 'TCP', 'PING', 'BANDWIDTH'].includes(row.probe.kind)
        && (row.probe.kind !== 'TCP' || isTcpEndpoint(target))) addresses.add(target);
    others.push({ key: network ? `network-${id}` : `subscription-${sub.id}`, kind: network ? 'network' : 'trigger',
      binding, target, active: awake == null ? undefined : Number(awake && sub.eligible) });
  }
  const templates: HostTemplate[] = definitions.map(definition => {
    const projected = hosts.get(definition.id);
    const instances = new Map<number, PlanBinding>();
    const current = definition.instances.filter(item => item.status !== 'RETIRED');
    for (const item of current) {
      const binding = projected?.get(item.probeId);
      if (binding?.rule.version === definition.version) instances.set(item.probeId, binding);
    }
    const wakeAllowed = !definition.enabled || definition.deleted ? false : awake;
    const active = wakeAllowed == null ? undefined : !wakeAllowed ? 0
      : !sources ? definition.activeInstanceCount
        : current.length !== instances.size || instances.size !== (projected?.size ?? 0) ? undefined
          : current.filter(item => instances.get(item.probeId)?.sub.eligible).length;
    return { key: `rule-${definition.id}`, kind: 'host', definition, active, instances, wakeAllowed };
  });
  if (sources?.plan && !sources.loading && !sources.stale && !sources.overflow) {
    for (const id of new Set(plan?.probeIds)) {
      if (!configured.has(id)) others.push({ key: `missing-${id}`, kind: 'missing' });
    }
    for (const target of new Set(plan?.networkTargets)) {
      if (!addresses.has(target)) others.push({ key: `address-${target}`, kind: 'missing', target });
    }
  }
  return [...templates, ...others];
}

export function matchesPlanRow(row: PlanTrigger, params: URLSearchParams) {
  const trigger = params.get('triggerId');
  const sub = params.get('subscriptionId');
  const probe = params.get('probeId');
  const rules = params.getAll('rule');
  if (row.kind === 'missing') return false;
  if (row.kind === 'host') {
    return !trigger && !sub && (!rules.length || rules.includes(String(row.definition.id)))
      && (probe ? row.instances.has(positiveId(probe) ?? -1) : !!rules.length);
  }
  const { binding } = row;
  if (rules.length || probe && probe !== String(binding.row.probe.id)) return false;
  if (trigger || sub) return row.kind === 'trigger'
    && (!trigger || trigger === String(binding.rule.id)) && (!sub || sub === String(binding.sub.id));
  return !!probe && row.kind === 'network';
}
