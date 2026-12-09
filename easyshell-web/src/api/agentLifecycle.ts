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
  expectedAutomatic?: boolean;
}

export interface ConnectionMigrationRequest {
  targetUrl: string;
  confirm: true;
}

export interface HostActionRequest {
  action: HostActionType;
  confirm: true;
  force?: boolean;
  reason?: string;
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

export function prepareModeSwitch(agentId: string, data: PrepareModeSwitchRequest): Promise<ApiResponse<HostBootstrapSession>> {
  return normalizeCreated(request.post(`/v1/host/${agentId}/mode-switch`, data, { timeout: 150_000 }));
}

export async function getReinstallSessionStatus(agentId: string, id: string): Promise<ApiResponse<HostBootstrapSession>> {
  const response = await request.get(`/v1/host/${agentId}/reinstall-attempt/${id}`) as ApiResponse<HostBootstrapSession>;
  return response.code === 200 && response.data ? { ...response, data: normalizeSession(response.data) } : response;
}

export function getModeSwitchOptions(agentId: string): Promise<ApiResponse<{ automatic: boolean }>> {
  return request.get(`/v1/host/${agentId}/mode-switch`);
}

export async function getModeSwitchStatus(agentId: string, id: string): Promise<ApiResponse<HostBootstrapSession>> {
  const response = await request.get(`/v1/host/${agentId}/mode-switch/${id}`) as ApiResponse<HostBootstrapSession>;
  return response.code === 200 && response.data
    ? { ...response, data: normalizeSession(response.data) }
    : response;
}

/** Prepare Legacy address migration, executing automatically when managed SSH is available. */
export function migrateConnection(agentId: string, data: ConnectionMigrationRequest): Promise<ApiResponse<HostBootstrapSession>> {
  return normalizeCreated(request.post(`/v1/host/${agentId}/connection-migration`, data, { timeout: 180_000 }));
}

export async function getConnectionMigrationStatus(agentId: string, id: string): Promise<ApiResponse<HostBootstrapSession>> {
  const response = await request.get(`/v1/host/${agentId}/connection-migration/${id}`) as ApiResponse<HostBootstrapSession>;
  return response.code === 200 && response.data
    ? { ...response, data: normalizeSession(response.data) }
    : response;
}

export function getAgentConfig(agentId: string): Promise<ApiResponse<AgentConfigState>> {
  return request.get(`/v1/host/${agentId}/agent-config`);
}

export function updateAgentConfig(agentId: string, values: AgentConfigValues): Promise<ApiResponse<AgentConfigState>> {
  return request.put(`/v1/host/${agentId}/agent-config`, values);
}

export function performHostAction(agentId: string, data: HostActionRequest): Promise<ApiResponse<HostAction>> {
  return request.post(`/v1/host/${agentId}/actions`, data);
}

export function listHostActions(agentId: string, limit = 20): Promise<ApiResponse<HostAction[]>> {
  return request.get(`/v1/host/${agentId}/actions`, { params: { limit } });
}
