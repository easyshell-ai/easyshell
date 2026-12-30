import request from './request';
import type { ApiResponse } from '../types';
import { newIdempotencyKey } from '../utils/idempotencyKey';

export type ActiveMonitorKind = 'PING' | 'TCP' | 'HTTP' | 'BANDWIDTH' | 'SHELL';
export type MonitorKind = ActiveMonitorKind | 'HEARTBEAT' | 'CLUSTER';
export type MonitorStatus = 'RUNNING' | 'HEALTHY' | 'UNHEALTHY' | 'FAILED' | 'UNKNOWN' | 'STALE';

export interface ProbeSummary {
  id: number;
  name: string;
  kind: MonitorKind;
  enabled: boolean;
  target: string;
  intervalSeconds: number;
  timeoutSeconds: number;
  lastRunAt: string | null;
  lastStatus: MonitorStatus | null;
  targetAgentId: string | null;
  targetGeneration: number | null;
  resultContractJson: string | null;
  alertState: string | null;
  managed?: boolean;
  aggregation?: 'HOST' | 'ANY' | 'AVERAGE';
  retentionEnabled?: boolean;
  retentionDays?: number;
  version: number;
  collectionRevision: number;
}

export interface MonitorProbe extends Omit<ProbeSummary, 'collectionRevision'> {
  collectionRevision?: number;
  triggerMode?: 'LEGACY' | 'SHADOW' | 'ACTIVE';
  configJson: string | null;
  nextRunAt: string | null;
  scriptContent: string | null;
  alertJson: string | null;
  createdBy: number;
  createdAt: string;
  updatedAt: string;
}

export interface MonitorSummary {
  total: number;
  enabled: number;
  healthy: number;
  failing: number;
  alerting: number;
}

export interface TrendBucket {
  metricKey: string;
  value: number;
  unit?: string;
  recordedAt: string;
}

export interface PlanChoice {
  id: number;
  name: string;
  enabled: boolean;
  wakeEnabled: boolean;
  wakeVersion: number;
}

export interface SubscriptionView {
  id: number | null;
  version: number;
  planId?: number;
  planName?: string;
  destination: string;
  enabled: boolean;
  eligible: boolean;
  canEdit: boolean;
  reason?: string;
  incidentId?: number;
}

export interface RuleView {
  id: number | null;
  version: number;
  legacyRuleId: number | null;
  legacyProbeId?: number;
  source: 'TRIGGER' | 'ALERT' | 'HOST' | 'NETWORK';
  name: string;
  metric: string;
  unit?: string;
  comparator: string;
  threshold: number;
  consecutive: number;
  windowSeconds?: number | null;
  recoveryThreshold?: number;
  recoveryConsecutive: number;
  enabled: boolean;
  firing: boolean;
  recovering: boolean;
  eligible: boolean;
  canEdit: boolean;
  reason?: string;
  lastFiredAt?: string;
  subscriptions: SubscriptionView[];
}

export interface MonitorRow {
  status?: string;
  targetName?: string;
  firing: boolean;
  probe: ProbeSummary;
  points: TrendBucket[];
  ruleReadings?: TrendBucket[];
  rules: RuleView[];
  ruleCount: number;
  planCount: number;
  shellAllowed: boolean;
  sampleAt?: string;
  expected?: number;
  covered?: number;
  trusted: boolean;
  canEdit: boolean;
  canRun: boolean;
  canRetire: boolean;
  canAddRule: boolean;
}

export interface MonitorQuery {
  page: number;
  size: number;
  q?: string;
  kind?: MonitorKind;
  status?: 'healthy' | 'unhealthy' | 'firing';
  rules?: 'with' | 'without' | 'inactive';
  planId?: number;
  probeId?: number;
  triggerId?: number;
  subscriptionId?: number;
}

interface Page<T> {
  items: T[];
  total: number;
  page: number;
  size: number;
}

export interface MonitorPageData extends Page<MonitorRow> {
  summary: MonitorSummary;
  plans: PlanChoice[];
}

export interface TriggerInput {
  requestKey: string;
  probeVersion: number;
  version?: number;
  name: string;
  metric: string;
  comparator: string;
  threshold: number;
  consecutive: number;
  windowSeconds?: number;
  recoveryThreshold?: number;
  recoveryConsecutive: number;
  enabled: boolean;
  planIds: number[];
  notifyChannels: string[];
  allowShell?: boolean;
}

export interface MonitorImpact {
  token: string;
  ruleCount: number;
  planCount: number;
  canRetire: boolean;
  adoptionTriggerId?: number | null;
}

export interface PassiveInput {
  targetType: 'agent' | 'cluster';
  targetId: string;
  metric: 'cpu_percent' | 'memory_percent';
  aggregation: 'HOST' | 'ANY' | 'AVERAGE';
  intervalSeconds: number;
  name: string;
}

type PassiveTarget = { id: string; name: string };

export function getMonitorPage(params: MonitorQuery, signal?: AbortSignal): Promise<ApiResponse<MonitorPageData>> {
  return request.get('/v1/monitor/probes/page', { params, signal });
}

export function getMonitorProbe(id: number): Promise<ApiResponse<MonitorProbe>> {
  return request.get(`/v1/monitor/probes/${id}`);
}

export function getMonitorTriggers(id: number, page: number, size: number): Promise<ApiResponse<Page<RuleView>>> {
  return request.get(`/v1/monitor/probes/${id}/triggers`, { params: { page, size } });
}

export function getPlanTriggers(planId: number): Promise<ApiResponse<{ plan: PlanChoice; items: MonitorRow[] }>> {
  return request.get(`/v1/monitor/plans/${planId}/triggers`);
}

export function createMonitorTrigger(probeId: number, input: TriggerInput): Promise<ApiResponse<number>> {
  return request.post(`/v1/monitor/probes/${probeId}/triggers`, input);
}

export function updateMonitorTrigger(id: number, input: TriggerInput): Promise<ApiResponse<number>> {
  return request.put(`/v1/monitor/triggers/${id}`, input);
}

export function setTriggerEnabled(id: number, version: number, enabled: boolean): Promise<ApiResponse<void>> {
  return request.post(`/v1/monitor/triggers/${id}/enabled`, { version, enabled });
}

export function setSubscriptionEnabled(id: number, version: number, enabled: boolean): Promise<ApiResponse<void>> {
  return request.post(`/v1/monitor/subscriptions/${id}/enabled`, { version, enabled });
}

export function setPlanWake(id: number, version: number, enabled: boolean, includeExclusive?: boolean): Promise<ApiResponse<void>> {
  return request.post(`/v1/monitor/plans/${id}/wake`, {
    version, enabled, ...(includeExclusive != null && { includeExclusive }),
  });
}

export function deleteMonitorTrigger(id: number, version: number): Promise<ApiResponse<void>> {
  return request.delete(`/v1/monitor/triggers/${id}`, { params: { version } });
}

export function getMonitorImpact(id: number): Promise<ApiResponse<MonitorImpact>> {
  return request.get(`/v1/monitor/probes/${id}/impact`);
}

export function retireMonitorProbe(id: number, token: string): Promise<ApiResponse<void>> {
  return request.post(`/v1/monitor/probes/${id}/retire`, { token });
}

export function getPassiveTargets(): Promise<ApiResponse<{ agents: PassiveTarget[]; clusters: PassiveTarget[] }>> {
  return request.get('/v1/monitor/passive/targets');
}

export function createPassiveMonitor(input: PassiveInput): Promise<ApiResponse<number>> {
  return request.post('/v1/monitor/passive', input);
}

export interface MonitorRun {
  id: number;
  status: MonitorStatus;
  startedAt: string | null;
  finishedAt: string | null;
  durationMs: number | null;
  errorCode: string | null;
  message: string | null;
  resultJson: string | null;
}

export interface MonitorPoint {
  runId: number;
  metricKey: string;
  value: number | null;
  text: string | null;
  unit: string | null;
  recordedAt: string | null;
}

export interface MonitorProbeInput {
  name: string;
  kind: MonitorKind;
  enabled: boolean;
  target: string;
  configJson: string | null;
  intervalSeconds: number;
  timeoutSeconds: number;
  targetAgentId?: string | null;
  scriptContent?: string | null;
  resultContractJson?: string | null;
  alertJson?: string | null;
  retentionEnabled?: boolean;
  retentionDays?: number;
}

export interface MonitorRetention {
  retentionEnabled: boolean;
  retentionDays: number;
}

export interface MonitorCleanupSettings {
  cleanupTime: string;
  lastCleanedOn?: string | null;
}

export function getMonitorCleanupSettings(): Promise<ApiResponse<MonitorCleanupSettings>> {
  return request.get('/v1/monitor/settings/retention');
}

export function saveMonitorCleanupSettings(cleanupTime: string): Promise<ApiResponse<MonitorCleanupSettings>> {
  return request.put('/v1/monitor/settings/retention', { cleanupTime });
}

export function saveMonitorProbeRetention(id: number, settings: MonitorRetention): Promise<ApiResponse<MonitorProbe>> {
  return request.put(`/v1/monitor/probes/${id}/retention`, settings);
}

export function getMonitorSummary(): Promise<ApiResponse<MonitorSummary>> {
  return request.get('/v1/monitor/summary');
}

export function getMonitorProbes(): Promise<ApiResponse<MonitorProbe[]>> {
  return request.get('/v1/monitor/probes');
}

export function createMonitorProbe(input: MonitorProbeInput): Promise<ApiResponse<MonitorProbe>> {
  return request.post('/v1/monitor/probes', input);
}

export function updateMonitorProbe(id: number, input: MonitorProbeInput): Promise<ApiResponse<MonitorProbe>> {
  return request.put(`/v1/monitor/probes/${id}`, input);
}

export function deleteMonitorProbe(id: number): Promise<ApiResponse<void>> {
  return request.delete(`/v1/monitor/probes/${id}`);
}

export function setMonitorEnabled(id: number, version: number, enabled: boolean): Promise<ApiResponse<void>> {
  return request.post(`/v1/monitor/probes/${id}/enabled`, { version, enabled });
}

export function runMonitorProbe(id: number, key = newIdempotencyKey()): Promise<ApiResponse<void>> {
  return request.post(`/v1/monitor/probes/${id}/run`, null, { headers: { 'Idempotency-Key': key } });
}

export function withdrawShellConsent(id: number, probeVersion: number): Promise<ApiResponse<void>> {
  return request.delete(`/v1/monitor/probes/${id}/shell-consent`, { params: { probeVersion } });
}

export interface UnknownDelivery {
  id: number;
  probeId: number;
  triggerId: number;
  subscriptionId: number;
  bindingRevision: number;
  episode: number;
  edge: 'FIRING' | 'RECOVERED';
  destination: string;
  status: 'UNKNOWN';
  error?: string;
  createdAt: string;
}

export function getUnknownDeliveries(id: number, afterId: number): Promise<ApiResponse<UnknownDelivery[]>> {
  return request.get(`/v1/monitor/probes/${id}/deliveries/unknown`, { params: { afterId } });
}

export function acknowledgeDelivery(delivery: UnknownDelivery): Promise<ApiResponse<void>> {
  const { probeId, id, subscriptionId, bindingRevision } = delivery;
  return request.post(`/v1/monitor/probes/${probeId}/deliveries/${id}/acknowledge`, { subscriptionId, bindingRevision });
}

type AdoptionInput = { probeVersion: number; collectionRevision: number } & (
  | { action: 'SHADOW'; allowShell: true }
  | { action: 'CUTOVER'; triggerId: number; allowShell: true }
  | { action: 'ROLLBACK'; triggerId: number }
  | { action: 'FREEZE'; triggerId: number; impactToken: string }
);

interface AdoptionResult {
  mode: 'LEGACY' | 'SHADOW' | 'ACTIVE';
  probeVersion: number;
  collectionRevision: number;
  triggerId: number;
  afterRunId: number;
  frozen: boolean;
  affectedRules: number;
}

export function changeAlertAdoption(id: number, input: AdoptionInput): Promise<ApiResponse<AdoptionResult>> {
  return request.post(`/v1/monitor/probes/${id}/adoption`, input);
}

export function getMonitorRuns(id: number, limit = 50): Promise<ApiResponse<MonitorRun[]>> {
  return request.get(`/v1/monitor/probes/${id}/runs`, { params: { limit } });
}

export function getMonitorSeries(id: number, metric: string, from?: string, to?: string): Promise<ApiResponse<MonitorPoint[]>> {
  return request.get(`/v1/monitor/probes/${id}/series`, { params: { metric, from, to } });
}
