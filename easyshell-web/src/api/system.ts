import request from './request';
import type {
  ApiResponse,
  UserVO,
  UserDirectoryVO,
  UserCreateRequest,
  UserUpdateRequest,
  PasswordResetRequest,
  SystemConfigVO,
  SystemConfigRequest,
  SettingDefinitionVO,
} from '../types';

const SETUP_TOKEN_HEADER = 'X-EasyShell-Setup-Token';

/**
 * The setup token only ever travels in this request header. Callers keep it in memory;
 * it must never be placed in a URL, logged, or persisted by the browser.
 */
function accountAdminHeaders(setupToken?: string): Record<string, string> | undefined {
  return setupToken ? { [SETUP_TOKEN_HEADER]: setupToken } : undefined;
}

/**
 * Account-administration errors are ordinary API envelopes. The shared request wrapper
 * already resolves 4xx envelopes; a deployment that has no token configured answers 503,
 * which must reach the gate as the same envelope so it can show the deployment hint.
 */
function accountAdminEnvelope<T>(call: Promise<ApiResponse<T>>): Promise<ApiResponse<T>> {
  return call.catch((error: unknown) => {
    const response = (error as { response?: { status?: number; data?: unknown } }).response;
    const body = response?.data;
    if (
      (response?.status === 401 || response?.status === 403 || response?.status === 503)
      && body && typeof body === 'object' && 'code' in body
    ) {
      return body as ApiResponse<T>;
    }
    throw error;
  });
}

export function getUserList(setupToken?: string): Promise<ApiResponse<UserVO[]>> {
  return accountAdminEnvelope(
    request.get('/v1/user/list', { headers: accountAdminHeaders(setupToken) })
  );
}

/** Active accounts only; safe for any signed-in account and free of administration fields. */
export function getUserDirectory(): Promise<ApiResponse<UserDirectoryVO[]>> {
  return request.get('/v1/user/directory');
}

export function getUserDetail(id: number, setupToken?: string): Promise<ApiResponse<UserVO>> {
  return accountAdminEnvelope(
    request.get(`/v1/user/${id}`, { headers: accountAdminHeaders(setupToken) })
  );
}

export function createUser(
  data: UserCreateRequest,
  setupToken?: string
): Promise<ApiResponse<UserVO>> {
  return accountAdminEnvelope(
    request.post('/v1/user', data, { headers: accountAdminHeaders(setupToken) })
  );
}

export function updateUser(
  id: number,
  data: UserUpdateRequest,
  setupToken?: string
): Promise<ApiResponse<UserVO>> {
  return accountAdminEnvelope(
    request.put(`/v1/user/${id}`, data, { headers: accountAdminHeaders(setupToken) })
  );
}

export function deleteUser(id: number, setupToken?: string): Promise<ApiResponse<null>> {
  return accountAdminEnvelope(
    request.delete(`/v1/user/${id}`, { headers: accountAdminHeaders(setupToken) })
  );
}

export function resetUserPassword(
  id: number,
  data: PasswordResetRequest,
  setupToken?: string
): Promise<ApiResponse<null>> {
  return accountAdminEnvelope(
    request.put(`/v1/user/${id}/password`, data, { headers: accountAdminHeaders(setupToken) })
  );
}

export function getSystemConfigList(
  group?: string
): Promise<ApiResponse<SystemConfigVO[]>> {
  const params = group ? { group } : {};
  return request.get('/v1/system/config', { params });
}
export function getSettingCatalog(signal?: AbortSignal): Promise<ApiResponse<SettingDefinitionVO[]>> {
  return request.get('/v1/system/config/catalog', { signal });
}

export function saveSystemConfig(
  data: SystemConfigRequest
): Promise<ApiResponse<SystemConfigVO>> {
  return request.put('/v1/system/config', data);
}

export function deleteSystemConfig(id: number): Promise<ApiResponse<null>> {
  return request.delete(`/v1/system/config/${id}`);
}

export interface VersionInfo {
  version: string;
  agentVersion: string;
}

export function getSystemVersion(): Promise<ApiResponse<VersionInfo>> {
  return request.get('/v1/system/version');
}

export function getLatestSystemVersion(signal: AbortSignal): Promise<ApiResponse<{ version: string }>> {
  return request.get('/v1/system/version/latest', { signal, timeout: 15000 });
}

export interface ServerInfo {
  configuredUrl: string | null;
  effectiveUrl: string | null;
  source: 'CONFIG' | 'ENV' | 'NONE';
  effectiveUrlSecure: boolean;
  localOnly: boolean;
}

/** Advertised agent callback address; never contains credentials. */
export function getServerInfo(): Promise<ApiResponse<ServerInfo>> {
  return request.get('/v1/system/server-info');
}
