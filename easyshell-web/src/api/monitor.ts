import request from './request';
import type { ApiResponse } from '../types';

export type MonitorKind = 'PING' | 'TCP' | 'HTTP' | 'BANDWIDTH' | 'SHELL';
export type MonitorStatus = 'RUNNING' | 'HEALTHY' | 'UNHEALTHY' | 'FAILED' | 'UNKNOWN';

export interface MonitorProbe {
  id: number;
  name: string;
  kind: MonitorKind;
  enabled: boolean;
  target: string;
  configJson: string | null;
  intervalSeconds: number;
  timeoutSeconds: number;
  nextRunAt: string | null;
  lastRunAt: string | null;
  lastStatus: MonitorStatus | null;
  targetAgentId: string | null;
  targetGeneration: number | null;
  scriptContent: string | null;
  resultContractJson: string | null;
  alertJson: string | null;
  alertState: string | null;
  managed?: boolean;
  retentionEnabled?: boolean;
  retentionDays?: number;
  createdBy: number;
  createdAt: string;
  updatedAt: string;
  version: number;
}

export interface MonitorSummary {
  total: number;
  enabled: number;
  healthy: number;
  failing: number;
  alerting: number;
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

export function runMonitorProbe(id: number): Promise<ApiResponse<void>> {
  return request.post(`/v1/monitor/probes/${id}/run`);
}

export function getMonitorRuns(id: number, limit = 50): Promise<ApiResponse<MonitorRun[]>> {
  return request.get(`/v1/monitor/probes/${id}/runs`, { params: { limit } });
}

export function getMonitorSeries(id: number, metric: string, from?: string, to?: string): Promise<ApiResponse<MonitorPoint[]>> {
  return request.get(`/v1/monitor/probes/${id}/series`, { params: { metric, from, to } });
}
