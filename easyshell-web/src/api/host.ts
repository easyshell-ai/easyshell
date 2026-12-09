import request from './request';
import type { ApiResponse, Agent, DashboardStats, TagVO, Job, MetricSnapshot, HostSoftwareInventory } from '../types';

export function getHostList(): Promise<ApiResponse<Agent[]>> {
  return request.get('/v1/host/list');
}

export function getHostDetail(agentId: string): Promise<ApiResponse<Agent>> {
  return request.get(`/v1/host/${agentId}`);
}

export function getDashboardStats(): Promise<ApiResponse<DashboardStats>> {
  return request.get('/v1/host/dashboard/stats');
}

export function getAgentTags(agentId: string): Promise<ApiResponse<TagVO[]>> {
  return request.get(`/v1/host/${agentId}/tags`);
}

export function getAgentJobs(agentId: string): Promise<ApiResponse<Job[]>> {
  return request.get(`/v1/task/agent/${agentId}/jobs`);
}

export function getAgentMetrics(agentId: string, range: string): Promise<ApiResponse<MetricSnapshot[]>> {
  return request.get(`/v1/host/${agentId}/metrics`, { params: { range } });
}

export function triggerDetection(agentId: string): Promise<ApiResponse<string>> {
  return request.post(`/v1/hosts/${agentId}/detect`);
}

export function parseDetection(agentId: string, taskId: string): Promise<ApiResponse<HostSoftwareInventory[]>> {
  return request.post(`/v1/hosts/${agentId}/detect/${taskId}/parse`);
}

export function getHostSoftware(agentId: string): Promise<ApiResponse<HostSoftwareInventory[]>> {
  return request.get(`/v1/hosts/${agentId}/software`);
}

export function getDockerContainers(agentId: string): Promise<ApiResponse<HostSoftwareInventory[]>> {
  return request.get(`/v1/hosts/${agentId}/docker/containers`);
}

export function getHostInventory(agentId: string): Promise<ApiResponse<HostSoftwareInventory[]>> {
  return request.get(`/v1/hosts/${agentId}/inventory`);
}

export interface HostFactsRun {
  runId: number;
  taskId: string | null;
  status: 'PENDING' | 'UNKNOWN' | 'COMPLETED' | 'FAILED';
  reason: string | null;
  startedAt: string;
  finishedAt: string | null;
}

export interface HostFactsSection {
  code: 'OS' | 'PACKAGES' | 'SERVICES' | 'CONTAINERS';
  state: 'COMPLETE' | 'PARTIAL' | 'UNSUPPORTED' | 'FAILED' | 'UNOBSERVED' | 'STALE';
  observedAt: string | null;
  lastAttemptAt: string | null;
  reason: string | null;
  facts: Record<string, string>;
}

export interface HostFactsView {
  agentId: string;
  generation: number;
  latestRun: HostFactsRun | null;
  sections: HostFactsSection[];
}

export function getHostFacts(agentId: string, signal: AbortSignal, runId?: number): Promise<ApiResponse<HostFactsView>> {
  return request.get(`/v1/hosts/${encodeURIComponent(agentId)}/facts`, { signal, params: { runId } });
}

export function detectHostFacts(agentId: string, signal: AbortSignal): Promise<ApiResponse<HostFactsRun>> {
  return request.post(`/v1/hosts/${encodeURIComponent(agentId)}/facts/detect`, undefined, { signal });
}

export interface HostRecoveryResult {
  agentId: string;
  generation: number;
  enrollmentToken: string;
  expiresAt: string;
}

/** Rotates an offline host's bound key and returns a one-time reinstall token. */
export function recoverHostIdentity(agentId: string): Promise<ApiResponse<HostRecoveryResult>> {
  return request.post(`/v1/hosts/${agentId}/identity/recovery`, { confirm: true });
}

export function deleteHost(agentId: string, force = false): Promise<ApiResponse<void>> {
  return request.delete(`/v1/host/${agentId}`, force ? { params: { force: true } } : undefined);
}

export interface HostUninstallInfo {
  managed: boolean;
  command: string | null;
}

/** Managed/unmanaged uninstall capability and the copyable manual command. */
export function getHostUninstallInfo(agentId: string): Promise<ApiResponse<HostUninstallInfo>> {
  return request.get(`/v1/host/${agentId}/uninstall-info`);
}

export interface HostUninstallTicket {
  attemptId: string;
  credentialId: number;
}

/** Queues managed uninstall; a background finalizer retires the platform record. */
export function uninstallAndDeleteHost(agentId: string, force = false): Promise<ApiResponse<HostUninstallTicket>> {
  return request.delete(`/v1/host/${agentId}`, {
    params: { uninstall: true, ...(force ? { force: true } : {}) },
    timeout: 30_000,
  });
}

export function deleteCredential(id: number): Promise<ApiResponse<void>> {
  return request.delete(`/v1/host/credential/${id}`);
}
