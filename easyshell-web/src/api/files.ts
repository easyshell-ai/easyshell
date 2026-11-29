import request, { sanitizeErrorMessage } from './request';

export interface FileInfo {
  name: string;
  isDir: boolean;
  size: number;
  mode: string;
  modTime: number;
}

export type TransferConflictPolicy = 'rename' | 'skip' | 'overwrite';

export interface FileTransferRequest {
  sourceAgentId: string;
  targetAgentId: string;
  sourcePath: string;
  targetPath: string;
  conflictPolicy: TransferConflictPolicy;
  createTargetDir: boolean;
}

export interface FileTransferResult {
  targetPath: string | null;
  skipped: boolean;
}

interface ApiEnvelope<T> {
  code: number;
  message: string;
  data?: T;
}

function apiError(message: unknown, fallback: string): Error {
  const clean = sanitizeErrorMessage(message);
  return new Error(clean || fallback);
}

function apiErrorFromUnknown(error: unknown, fallback: string): Error {
  const response = (error as { response?: { data?: { message?: unknown } } })?.response;
  if (response?.data?.message) return apiError(response.data.message, fallback);
  if (error instanceof Error) return apiError(error.message, fallback);
  return new Error(fallback);
}

export async function listRemoteFiles(agentId: string, path: string): Promise<FileInfo[]> {
  try {
    const response = await request.get<unknown, ApiEnvelope<FileInfo[]>>(
      `/v1/agents/${agentId}/files`,
      { params: { path } },
    );
    if (response.code !== 200) throw apiError(response.message, 'Failed to list files');
    return response.data ?? [];
  } catch (error) {
    throw apiErrorFromUnknown(error, 'Failed to list files');
  }
}

export async function createRemoteDirectory(agentId: string, path: string): Promise<void> {
  try {
    const response = await request.post<unknown, ApiEnvelope<void>>(
      `/v1/agents/${agentId}/files/mkdir`,
      null,
      { params: { path } },
    );
    if (response.code !== 200) throw apiError(response.message, 'Failed to create directory');
  } catch (error) {
    throw apiErrorFromUnknown(error, 'Failed to create directory');
  }
}

export async function uploadFileToHost(
  agentId: string,
  targetDir: string,
  file: File,
  options: {
    signal?: AbortSignal;
    onProgress?: (percent: number) => void;
  } = {},
): Promise<void> {
  const formData = new FormData();
  formData.append('file', file);
  try {
    const response = await request.post<unknown, ApiEnvelope<void>>(
      `/v1/agents/${agentId}/files/upload`,
      formData,
      {
        params: { path: targetDir },
        headers: { 'Content-Type': 'multipart/form-data' },
        timeout: 0,
        signal: options.signal,
        onUploadProgress: event => {
          if (event.total) {
            options.onProgress?.(Math.round((event.loaded * 100) / event.total));
          }
        },
      },
    );
    if (response.code !== 200) throw apiError(response.message, 'Failed to upload file');
  } catch (error) {
    throw apiErrorFromUnknown(error, 'Failed to upload file');
  }
}

export async function transferFile(
  payload: FileTransferRequest,
  signal?: AbortSignal,
): Promise<FileTransferResult> {
  try {
    const response = await request.post<unknown, ApiEnvelope<FileTransferResult>>(
      '/v1/files/transfer',
      payload,
      { timeout: 0, signal },
    );
    if (response.code !== 200) throw apiError(response.message, 'File transfer failed');
    return response.data ?? { targetPath: null, skipped: false };
  } catch (error) {
    throw apiErrorFromUnknown(error, 'File transfer failed');
  }
}
