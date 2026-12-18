import request from './request';
import type {
  AgentAuthMode,
  AgentBootstrapOperation,
  AgentConfigState,
  AgentConfigValues,
  ApiResponse,
  HostAction,
  HostActionType,
  HostBootstrapSession,
} from '../types';

export interface CreateInstallSessionRequest {
  mode: AgentAuthMode;
  hostname?: string;
  operation?: Extract<AgentBootstrapOperation, 'INSTALL'>;
}

export interface PrepareModeSwitchRequest {
  targetMode: AgentAuthMode;
  confirm: true;
  expectedAutomatic: boolean;
  expectedGeneration: number;
}

export interface ConnectionMigrationRequest {
  targetUrl: string;
  confirm: true;
  expectedGeneration: number;
}

export interface HostActionRequest {
  action: HostActionType;
  expectedGeneration: number;
  confirm: true;
  force?: boolean;
  reason?: string;
}

export function validHostGeneration(value: number | null | undefined): value is number {
  return typeof value === 'number' && Number.isSafeInteger(value) && value > 0;
}

function requireGeneration(value: number) {
  if (!validHostGeneration(value)) throw new RangeError('HOST_GENERATION_INVALID');
}

export function matchesHostAction(receipt: HostAction | null | undefined, agentId: string,
                                  action: HostActionType, generation: number): receipt is HostAction {
  return validHostGeneration(generation) && typeof receipt?.id === 'string' && receipt.id.trim().length > 0
    && receipt.agentId === agentId && receipt.action === action && receipt.generation === generation;
}

const DEFAULT_SESSION_TTL_MS = 30 * 60 * 1000;

/**
 * Creation responses from older lifecycle builds omit the session status/expiry that the
 * contract specifies. Keep the UI honest with the documented defaults instead of rendering
 * an empty status, and let the session list supply the authoritative expiry when available.
 */
function normalizeSession(session: HostBootstrapSession): HostBootstrapSession {
  return {
    ...session,
    status: session.status ?? 'WAITING',
    expiresAt: session.expiresAt || new Date(Date.now() + DEFAULT_SESSION_TTL_MS).toISOString(),
  };
}

async function normalizeCreated(
  call: Promise<ApiResponse<HostBootstrapSession>>,
): Promise<ApiResponse<HostBootstrapSession>> {
  const response = await call;
  if (response.code !== 200 || !response.data) return response;
  let session = normalizeSession(response.data);
  if (!response.data.status || !response.data.expiresAt) {
    try {
      const listed = await listInstallSessions();
      const authoritative = listed.code === 200
        ? listed.data?.find(candidate => candidate.id === session.id)
        : undefined;
      if (authoritative) {
        session = { ...session, ...authoritative, command: session.command || authoritative.command };
      }
    } catch {
      // Creation already succeeded; the local TTL fallback keeps the command usable.
    }
  }
  return { ...response, data: session };
}

/** One-time install command and its server-side bootstrap session. */
export function createInstallSession(data: CreateInstallSessionRequest): Promise<ApiResponse<HostBootstrapSession>> {
  return normalizeCreated(request.post('/v1/host/install-sessions', { ...data, operation: data.operation ?? 'INSTALL' }));
}

export async function listInstallSessions(): Promise<ApiResponse<HostBootstrapSession[]>> {
  const response = await request.get('/v1/host/install-sessions') as ApiResponse<HostBootstrapSession[]>;
  return response.code === 200 && Array.isArray(response.data)
    ? { ...response, data: response.data.map(normalizeSession) }
    : response;
}

export function cancelInstallSession(id: string): Promise<ApiResponse<void>> {
  return request.delete(`/v1/host/install-sessions/${id}`);
}

export function listPendingHostCommands(agentId: string): Promise<ApiResponse<HostBootstrapSession[]>> {
  return request.get(`/v1/host/${encodeURIComponent(agentId)}/pending-commands`);
}

export function cancelPendingHostCommand(agentId: string, id: string): Promise<ApiResponse<void>> {
  return request.delete(`/v1/host/${encodeURIComponent(agentId)}/pending-commands/${encodeURIComponent(id)}`);
}

export function prepareHostRecovery(agentId: string): Promise<ApiResponse<HostBootstrapSession>> {
  return normalizeCreated(request.post(`/v1/host/${agentId}/recovery-command`, { confirm: true }));
}

export async function queueHostReinstall(agentId: string): Promise<ApiResponse<{
  ticket?: { attemptId: string; credentialId: number } | null;
  session?: HostBootstrapSession | null;
}>> {
  const response: ApiResponse<{ ticket?: { attemptId: string; credentialId: number } | null; session?: HostBootstrapSession | null }> =
    await request.post(`/v1/host/${agentId}/reinstall-attempt`, { confirm: true });
  if (response.code === 200 && response.data?.session) {
    return { ...response, data: { ...response.data, session: normalizeSession(response.data.session) } };
  }
  return response;
}

// Created omits status and expiry. These operations have their own status endpoints;
// never look up a command in the unrelated install-session list.
async function prepared(call: Promise<ApiResponse<HostBootstrapSession>>): Promise<ApiResponse<HostBootstrapSession>> {
  const response = await call;
  return response.code === 200 && response.data ? { ...response, data: normalizeSession(response.data) } : response;
}

export function matchesHostSession(value: HostBootstrapSession | undefined | null, agentId: string,
    operation: 'SWITCH_MODE' | 'MIGRATE_URL', fromMode: AgentAuthMode, mode: AgentAuthMode,
    generation: number, previous?: HostBootstrapSession): value is HostBootstrapSession {
  if (!validHostGeneration(generation) || !validHostGeneration(value?.generation)
    || !value || typeof value.id !== 'string' || !value.id.trim() || value.agentId !== agentId
    || value.operation !== operation || value.mode !== mode || value.fromMode !== fromMode
    || !['WAITING', 'COMPLETED', 'EXPIRED', 'CANCELLED', 'FAILED'].includes(value.status)) return false;
  if (!previous) return value.generation === generation;
  if (value.id !== previous.id || previous.status !== 'WAITING') return false;
  // Consuming a bound-to-legacy switch rotates the installation exactly once, before reconnect.
  const rotating = operation === 'SWITCH_MODE' && fromMode === 'bound' && mode === 'legacy';
  if (rotating && value.generation === generation + 1) return true;
  return previous.generation === generation && value.generation === generation
    && !(rotating && value.status === 'COMPLETED');
}

export function prepareModeSwitch(agentId: string, data: PrepareModeSwitchRequest): Promise<ApiResponse<HostBootstrapSession>> {
  requireGeneration(data.expectedGeneration);
  if (typeof data.expectedAutomatic !== 'boolean') throw new TypeError('MODE_SWITCH_METHOD_REQUIRED');
  return prepared(request.post(`/v1/host/${encodeURIComponent(agentId)}/mode-switch`, data, { timeout: 150_000 }));
}

export async function getReinstallSessionStatus(agentId: string, id: string): Promise<ApiResponse<HostBootstrapSession>> {
  const response = await request.get(`/v1/host/${agentId}/reinstall-attempt/${id}`) as ApiResponse<HostBootstrapSession>;
  return response.code === 200 && response.data ? { ...response, data: normalizeSession(response.data) } : response;
}

export function getModeSwitchOptions(agentId: string, signal?: AbortSignal): Promise<ApiResponse<{ automatic: boolean }>> {
  return request.get(`/v1/host/${encodeURIComponent(agentId)}/mode-switch`, { signal });
}

export function getModeSwitchStatus(agentId: string, id: string, signal?: AbortSignal): Promise<ApiResponse<HostBootstrapSession>> {
  return request.get(`/v1/host/${encodeURIComponent(agentId)}/mode-switch/${encodeURIComponent(id)}`, { signal });
}

/** Prepare Legacy address migration, executing automatically when managed SSH is available. */
export function migrateConnection(agentId: string, data: ConnectionMigrationRequest): Promise<ApiResponse<HostBootstrapSession>> {
  requireGeneration(data.expectedGeneration);
  return prepared(request.post(`/v1/host/${encodeURIComponent(agentId)}/connection-migration`, data, { timeout: 180_000 }));
}

export function getConnectionMigrationStatus(agentId: string, id: string, signal?: AbortSignal): Promise<ApiResponse<HostBootstrapSession>> {
  return request.get(`/v1/host/${encodeURIComponent(agentId)}/connection-migration/${encodeURIComponent(id)}`, { signal });
}

export function getAgentConfig(agentId: string, signal?: AbortSignal): Promise<ApiResponse<AgentConfigState>> {
  return request.get(`/v1/host/${encodeURIComponent(agentId)}/agent-config`, { signal });
}

export function updateAgentConfig(agentId: string, values: AgentConfigValues, expectedGeneration: number): Promise<ApiResponse<AgentConfigState>> {
  requireGeneration(expectedGeneration);
  return request.put(`/v1/host/${encodeURIComponent(agentId)}/agent-config`, values, {
    headers: { 'X-Host-Generation': String(expectedGeneration) },
  });
}

export function performHostAction(agentId: string, data: HostActionRequest): Promise<ApiResponse<HostAction>> {
  requireGeneration(data.expectedGeneration);
  return request.post(`/v1/host/${encodeURIComponent(agentId)}/actions`, data);
}

export function listHostActions(agentId: string, limit = 20): Promise<ApiResponse<HostAction[]>> {
  return request.get(`/v1/host/${encodeURIComponent(agentId)}/actions`, { params: { limit } });
}
