import request from './request';
import type { ApiResponse, HostProvisionRequest, HostCredentialVO, HostImportResult, HostDeployResult, HostProvisionAttemptVO, HostManagedConfirmation } from '../types';

export function reconcileProvision(id: number): Promise<ApiResponse<HostCredentialVO>> {
  return request.post(`/v1/host/provision/${id}/reconcile`);
}
export function getProvisionAttempts(id: number, params: { limit?: number; before?: string } = {}): Promise<ApiResponse<HostProvisionAttemptVO[]>> {
  return request.get(`/v1/host/provision/${id}/attempts`, { params });
}
export function getProvisionAttempt(id: number, attemptId: string): Promise<ApiResponse<HostProvisionAttemptVO>> {
  return request.get(`/v1/host/provision/${id}/attempts/${encodeURIComponent(attemptId)}`);
}
export function prepareManagedOperation(id: number, operation: 'REINSTALL' | 'UNINSTALL'): Promise<ApiResponse<HostManagedConfirmation>> {
  return request.post(`/v1/host/provision/${id}/managed-confirmations`, { operation });
}
export function executeManagedOperation(id: number, confirmationId: string): Promise<ApiResponse<HostCredentialVO>> {
  return request.post(`/v1/host/provision/${id}/managed-operations`, { confirmationId });
}

export function provisionHost(data: HostProvisionRequest): Promise<ApiResponse<HostCredentialVO>> {
  return request.post('/v1/host/provision', data);
}

/** Explicitly replace an unmanaged existing Agent installation, preserving its files. */
export function takeoverProvision(id: number, confirmIp: string): Promise<ApiResponse<HostCredentialVO>> {
  return request.post(`/v1/host/provision/${id}/takeover`, { confirmIp });
}

export function getProvisionList(): Promise<ApiResponse<HostCredentialVO[]>> {
  return request.get('/v1/host/provision/list');
}

export function getProvisionById(id: number): Promise<ApiResponse<HostCredentialVO>> {
  return request.get(`/v1/host/provision/${id}`);
}

export function deleteProvision(id: number): Promise<ApiResponse<void>> {
  return request.delete(`/v1/host/provision/${id}`);
}

export function retryProvision(id: number): Promise<ApiResponse<HostCredentialVO>> {
  return request.post(`/v1/host/provision/${id}/retry`);
}

/** Explicitly forget the pinned SSH host key; the next deploy performs TOFU again. */
export function resetProvisionHostKey(id: number): Promise<ApiResponse<HostCredentialVO>> {
  return request.post(`/v1/host/provision/${id}/host-key/reset`);
}

export function reinstallAgent(agentId: string): Promise<ApiResponse<HostCredentialVO>> {
  return request.post(`/v1/host/provision/reinstall/${agentId}`);
}

export function batchReinstallAgents(agentIds: string[]): Promise<ApiResponse<HostCredentialVO[]>> {
  return request.post('/v1/host/provision/reinstall/batch', agentIds);
}


export function uninstallAgent(agentId: string): Promise<ApiResponse<HostCredentialVO>> {
  return request.post(`/v1/host/provision/uninstall/${agentId}`);
}

export function batchDeploy(credentialIds: number[]): Promise<ApiResponse<HostDeployResult[]>> {
  return request.post('/v1/host/provision/deploy/batch', credentialIds);
}

export function importCsv(file: File): Promise<ApiResponse<HostImportResult>> {
  const formData = new FormData();
  formData.append('file', file);
  return request.post('/v1/host/provision/import/csv', formData, {
    headers: { 'Content-Type': 'multipart/form-data' },
  });
}

export async function downloadTemplate(): Promise<void> {
  const blob = await request.get('/v1/host/provision/import/template', { responseType: 'blob' });
  const url = URL.createObjectURL(blob as unknown as Blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = 'host_import_template.csv';
  document.body.appendChild(link);
  link.click();
  document.body.removeChild(link);
  URL.revokeObjectURL(url);
}

export function getUnifiedHostList(): Promise<ApiResponse<HostCredentialVO[]>> {
  return request.get('/v1/host/provision/unified-list');
}

export function reinstallByCredentialId(credentialId: number): Promise<ApiResponse<HostCredentialVO>> {
  return request.post(`/v1/host/provision/reinstall/credential/${credentialId}`);
}
