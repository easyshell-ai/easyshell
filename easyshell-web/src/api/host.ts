import request from './request';
import type { ApiResponse, Agent, DashboardStats, TagVO, Job, MetricSnapshot, HostSoftwareInventory } from '../types';

export function getHostList(signal?: AbortSignal): Promise<ApiResponse<Agent[]>> {
  return request.get('/v1/host/list', { signal });
}

export function getHostDetail(agentId: string, signal?: AbortSignal): Promise<ApiResponse<Agent>> {
  return request.get(`/v1/host/${encodeURIComponent(agentId)}`, { signal });
}

export function getDashboardStats(): Promise<ApiResponse<DashboardStats>> {
  return request.get('/v1/host/dashboard/stats');
}

export function getAgentTags(agentId: string): Promise<ApiResponse<TagVO[]>> {
  return request.get(`/v1/host/${agentId}/tags`);
}

export function getHostInventoryTags(signal?: AbortSignal): Promise<ApiResponse<Record<string, TagVO[]>>> {
  return request.get('/v1/host/inventory-tags', { signal });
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

export function getHostInventory(agentId: string, signal?: AbortSignal): Promise<ApiResponse<HostSoftwareInventory[]>> {
  return request.get(`/v1/hosts/${encodeURIComponent(agentId)}/inventory`, { signal });
}

export type HostInventorySource = 'OS' | 'DPKG' | 'RPM' | 'APK' | 'PACMAN' | 'SYSTEMD' | 'PROCESS' | 'DOCKER' | 'PODMAN';
export type HostInventoryKind = 'OS' | 'PACKAGE' | 'SERVICE' | 'PROCESS' | 'CONTAINER' | 'SOFTWARE' | 'SYSTEM';
export type HostInventoryFilterSource = HostInventorySource | 'AI' | 'HUMAN' | 'PREVIOUS';

export interface HostInventorySearch {
  query?: string;
  name?: string;
  version?: string;
  kind?: HostInventoryKind;
  source?: HostInventoryFilterSource;
}

export interface HostInventoryItem {
  name: string;
  version?: string | null;
  detail?: string | null;
}

export interface HostInventorySection {
  source: HostInventorySource;
  state: 'COMPLETE' | 'LIMITED' | 'UNSUPPORTED' | 'FAILED';
  items: HostInventoryItem[];
}

export interface HostInventoryRun {
  taskId: string;
  status: 'PENDING' | 'COMPLETED' | 'FAILED' | 'UNKNOWN';
}

export interface HostInventorySnapshot {
  taskId: string;
  observedAt: string;
  sections: HostInventorySection[];
}

export interface HostInventoryEntry extends HostInventoryItem {
  id: string;
  kind: HostInventoryKind;
  createdOrigin: 'AUTOMATIC' | 'AI' | 'HUMAN';
  updatedOrigin: 'AUTOMATIC' | 'AI' | 'HUMAN';
  revision: number;
  deleted: boolean;
  rediscovered: boolean;
  confirmed: boolean;
  observationSource: HostInventorySource | null;
  observationTaskId: string | null;
  evidence: { sessionId: string; taskId: string | null } | null;
  actorId: number | null;
  updatedAt: string;
}

export interface PreviousInventoryObservation {
  id: string;
  kind: HostInventoryKind;
  name: string;
  version: string | null;
  softwareType: string;
  processId: number | null;
  ports: string | null;
  status: string | null;
  detectedAt: string;
}

export interface HostInventoryEntryPage {
  entries: HostInventoryEntry[];
  previousEntries?: PreviousInventoryObservation[];
  snapshotTaskId: string | null;
  nextCursor: string | null;
}

export interface HostInventorySnapshotView {
  agentId: string;
  generation: number;
  snapshot: HostInventorySnapshot | null;
  run: HostInventoryRun | null;
  entries?: HostInventoryEntry[];
  previousEntries?: PreviousInventoryObservation[];
  nextEntryCursor?: string | null;
}

export function collectHostInventory(agentId: string, signal: AbortSignal): Promise<ApiResponse<string>> {
  return request.post(`/v1/hosts/${encodeURIComponent(agentId)}/inventory/collect`, undefined, { signal });
}

export function getHostInventorySnapshot(agentId: string, signal: AbortSignal, taskId?: string): Promise<ApiResponse<HostInventorySnapshotView>> {
  return request.get(`/v1/hosts/${encodeURIComponent(agentId)}/inventory/snapshot`, { signal, params: { taskId } });
}

export function getHostInventoryEntries(agentId: string, generation: number, afterId: string | undefined,
  signal: AbortSignal, filters?: HostInventorySearch): Promise<ApiResponse<HostInventoryEntryPage>> {
  return request.get(`/v1/hosts/${encodeURIComponent(agentId)}/inventory/entries`,
    { signal, params: { generation, afterId, ...filters } });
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
