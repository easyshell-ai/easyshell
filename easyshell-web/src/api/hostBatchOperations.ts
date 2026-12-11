import type { ApiResponse } from '../types';
import request from './request';

export type HostBatchAction = 'REMOVE_RECORD' | 'UNINSTALL' | 'ARCHIVE' | 'REINSTALL'
  | 'RESTART_AGENT' | 'UPDATE_CONFIG' | 'MIGRATE_CONNECTION';

export type HostBatchTarget = { agentId: string; credentialId?: never } | { credentialId: number; agentId?: never };

export interface HostBatchValues {
  heartbeatInterval?: number;
  logLevel?: string;
  targetUrl?: string;
}

export interface HostBatchPreviewRequest {
  action: HostBatchAction;
  targets: HostBatchTarget[];
  values?: HostBatchValues;
}

export interface HostBatchPreviewTarget {
  agentId?: string | null;
  credentialId?: number | null;
  label: string;
  ip?: string | null;
  applicability: 'EXECUTABLE' | 'MANUAL' | 'BLOCKED';
  reason?: string | null;
  currentUrl?: string | null;
  currentValues?: Omit<HostBatchValues, 'targetUrl'> | null;
  canary: boolean;
}

export interface HostBatchPreview {
  id: string;
  action: HostBatchAction;
  expiresAt: string;
  values: HostBatchValues;
  suggestedUrl?: string | null;
  targets: HostBatchPreviewTarget[];
}

export type HostBatchStatus = 'PENDING' | 'ACCEPTED' | 'AWAITING_ONLINE' | 'COMPLETED'
  | 'FAILED' | 'UNKNOWN' | 'SKIPPED' | 'HELD' | 'STALE';

export interface HostBatchReceiptTarget extends HostBatchPreviewTarget {
  status: HostBatchStatus;
  referenceType?: 'HOST_ACTION' | 'PROVISION_ATTEMPT' | 'BOOTSTRAP_SESSION' | 'CONFIG_HASH' | 'HOST_IDENTITY' | 'CREDENTIAL';
  referenceId?: string | null;
  referenceCredentialId?: number | null;
  retryable: boolean;
}

export interface HostBatchReceipt {
  id: string;
  action: HostBatchAction;
  values: HostBatchValues;
  createdAt: string;
  targets: HostBatchReceiptTarget[];
  canContinue: boolean;
  canResumePending?: boolean;
}

export function hasResumableHostBatchTargets(receipt: HostBatchReceipt): boolean {
  return receipt.canResumePending ?? receipt.targets.some(target => target.status === 'PENDING');
}

const root = '/v1/host/batch-operations';
const receiptPath = (id: string) => `${root}/${encodeURIComponent(id)}`;

export function previewHostBatch(data: HostBatchPreviewRequest): Promise<ApiResponse<HostBatchPreview | null>> {
  return request.post(`${root}/preview`, data);
}

export function confirmHostBatch(id: string): Promise<ApiResponse<HostBatchReceipt | null>> {
  return request.post(`${receiptPath(id)}/confirm`, undefined, { timeout: 180_000 });
}

export function listHostBatches(): Promise<ApiResponse<HostBatchReceipt[] | null>> {
  return request.get(root);
}

export function getHostBatch(id: string): Promise<ApiResponse<HostBatchReceipt | null>> {
  return request.get(receiptPath(id));
}

export function continueHostBatch(id: string): Promise<ApiResponse<HostBatchReceipt | null>> {
  return request.post(`${receiptPath(id)}/continue`, undefined, { timeout: 180_000 });
}

export function retryHostBatch(id: string): Promise<ApiResponse<HostBatchPreview | null>> {
  return request.post(`${receiptPath(id)}/retry`);
}

/** Recover a previously granted approval. The server only resumes still-unclaimed dispatches. */
export async function recoverHostBatchConfirmation(id: string, allowUnconfirmed = false): Promise<ApiResponse<HostBatchReceipt | null>> {
  const current = await getHostBatch(id);
  if (current.code === 200 && current.data?.id === id) {
    return hasResumableHostBatchTargets(current.data) ? confirmHostBatch(id) : current;
  }
  if (allowUnconfirmed && current.code === 404 && current.errorCode === 'BATCH_NOT_FOUND') {
    return confirmHostBatch(id);
  }
  return current;
}
