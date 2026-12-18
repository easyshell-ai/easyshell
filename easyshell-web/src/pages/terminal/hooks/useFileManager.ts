import { useState, useCallback, useLayoutEffect, useRef } from 'react';
import request, { getToken, sanitizeErrorMessage } from '../../../api/request';
import { message } from 'antd';
import { useTranslation } from 'react-i18next';
import { uploadFileToHost, type FileInfo } from '../../../api/files';

export type { FileInfo } from '../../../api/files';

type MutationResponse = { code: number; message: string };

interface UseFileManagerReturn {
  files: FileInfo[];
  currentPath: string;
  loading: boolean;
  error: string | null;
  uploadProgress: number | null;
  uploadPhase: 'uploading' | 'transferring' | null;
  downloadProgress: number | null;
  navigate: (path: string) => Promise<void>;
  upload: (file: File) => Promise<void>;
  download: (
    path: string,
    fileName: string,
    options?: { silent?: boolean },
  ) => Promise<boolean>;
  mkdir: (name: string) => Promise<void>;
  remove: (path: string) => Promise<void>;
  rename: (oldPath: string, newPath: string) => Promise<void>;
  refresh: () => Promise<void>;
  goUp: () => Promise<void>;
}

function getErrorMessage(err: unknown): string {
  return err instanceof Error ? err.message : 'Unknown error';
}

export function useFileManager(agentId: string): UseFileManagerReturn {
  const { t } = useTranslation();
  const [files, setFiles] = useState<FileInfo[]>([]);
  const [directory, setDirectory] = useState({ path: '/' });
  const currentPath = directory.path;
  const endpoint = `/v1/agents/${encodeURIComponent(agentId)}/files`;
  const listing = useRef<{ controller: AbortController; path: string } | null>(null);
  const active = useRef<typeof directory | null>(null);
  const uploads = useRef(new Set<AbortController>());
  const downloads = useRef(new Set<XMLHttpRequest>());
  const latestUpload = useRef<AbortController | null>(null);
  const latestDownload = useRef<XMLHttpRequest | null>(null);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [uploadProgress, setUploadProgress] = useState<number | null>(null);
  const [downloadProgress, setDownloadProgress] = useState<number | null>(null);
  const [uploadPhase, setUploadPhase] = useState<'uploading' | 'transferring' | null>(null);

  useLayoutEffect(() => {
    const pendingUploads = uploads.current;
    const pendingDownloads = downloads.current;
    active.current = directory;
    return () => {
      active.current = null;
      listing.current?.controller.abort();
      listing.current = null;
      latestUpload.current = null;
      latestDownload.current = null;
      pendingUploads.forEach(controller => controller.abort());
      pendingDownloads.forEach(xhr => xhr.abort());
    };
  }, [agentId, directory]);

  const navigate = useCallback(async (path: string) => {
    if (!agentId || active.current !== directory) return;
    listing.current?.controller.abort();
    const controller = new AbortController();
    listing.current = { controller, path };
    setLoading(true);
    setError(null);
    try {
      const response = await request.get<unknown, { code: number, data: FileInfo[], message: string }>(
        endpoint,
        { params: { path }, signal: controller.signal }
      );
      if (controller.signal.aborted) return;
      if (response.code === 200) {
        setFiles(response.data || []);
        if (path !== currentPath) {
          setDirectory({ path });
          setUploadProgress(null);
          setUploadPhase(null);
          setDownloadProgress(null);
        }
      } else {
        throw new Error(sanitizeErrorMessage(response.message) || 'Failed to list files');
      }
    } catch (err) {
      if (controller.signal.aborted) return;
      const errMsg = getErrorMessage(err);
      setError(errMsg);
      message.error(t('terminal.files.operationFailed', { error: errMsg }));
    } finally {
      if (!controller.signal.aborted) {
        listing.current = null;
        setLoading(false);
      }
    }
  }, [agentId, directory, currentPath, endpoint, t]);

  // Mutation completions must not supersede navigation to another directory.
  const refresh = useCallback(async () => {
    if (!listing.current || listing.current.path === currentPath) await navigate(currentPath);
  }, [currentPath, navigate]);

  const upload = useCallback(async (file: File) => {
    if (!agentId || active.current !== directory) return;
    const controller = new AbortController();
    uploads.current.add(controller);
    latestUpload.current = controller;
    setUploadProgress(0);
    setUploadPhase('uploading');
    try {
      await uploadFileToHost(encodeURIComponent(agentId), currentPath, file, {
        signal: controller.signal,
        onProgress: percent => {
          if (controller.signal.aborted || latestUpload.current !== controller) return;
          setUploadProgress(percent);
          if (percent >= 100) setUploadPhase('transferring');
        },
      });
      if (controller.signal.aborted) return;
      message.success(t('terminal.files.uploadSuccess'));
      await refresh();
    } catch (err) {
      if (controller.signal.aborted) return;
      message.error(t('terminal.files.operationFailed', { error: getErrorMessage(err) }));
    } finally {
      uploads.current.delete(controller);
      if (latestUpload.current === controller && !controller.signal.aborted) {
        latestUpload.current = null;
        setUploadProgress(null);
        setUploadPhase(null);
      }
    }
  }, [agentId, currentPath, directory, refresh, t]);

  const download = useCallback(async (
    path: string,
    fileName: string,
    options: { silent?: boolean } = {},
  ): Promise<boolean> => {
    if (!agentId || active.current !== directory) return false;
    const xhr = new XMLHttpRequest();
    downloads.current.add(xhr);
    latestDownload.current = xhr;
    setDownloadProgress(0);
    try {
      const token = getToken();
      const url = `/api${endpoint}/download?path=${encodeURIComponent(path)}`;

      const blob: Blob = await new Promise((resolve, reject) => {
        xhr.open('GET', url, true);
        xhr.responseType = 'blob';
        if (token) xhr.setRequestHeader('Authorization', `Bearer ${token}`);

        xhr.onprogress = (event) => {
          if (active.current === directory && latestDownload.current === xhr && event.lengthComputable && event.total > 0) {
            const percent = Math.round((event.loaded * 100) / event.total);
            setDownloadProgress(percent);
          }
        };

        xhr.onload = () => {
          if (xhr.status >= 200 && xhr.status < 300) {
            resolve(xhr.response as Blob);
          } else {
            reject(new Error(`Download failed with status ${xhr.status}`));
          }
        };

        xhr.onerror = () => reject(new Error('Download failed'));
        xhr.onabort = () => reject(new DOMException('Aborted', 'AbortError'));
        xhr.ontimeout = () => reject(new Error('Download timed out'));
        xhr.timeout = 0; // No timeout for file downloads
        xhr.send();
      });

      if (active.current !== directory) return false;
      const blobUrl = window.URL.createObjectURL(blob);
      const a = document.createElement('a');
      a.href = blobUrl;
      a.download = fileName;
      document.body.appendChild(a);
      a.click();
      document.body.removeChild(a);
      window.URL.revokeObjectURL(blobUrl);
      if (!options.silent) message.success(t('terminal.files.downloadSuccess'));
      return true;
    } catch (err) {
      if (active.current === directory && !options.silent) {
        message.error(t('terminal.files.operationFailed', { error: getErrorMessage(err) }));
      }
      return false;
    } finally {
      downloads.current.delete(xhr);
      if (latestDownload.current === xhr && active.current === directory) {
        latestDownload.current = null;
        setDownloadProgress(null);
      }
    }
  }, [agentId, directory, endpoint, t]);

  const mutate = useCallback(async (run: () => Promise<MutationResponse>) => {
    if (!agentId || active.current !== directory) return;
    try {
      const response = await run();
      if (active.current !== directory) return;
      if (response.code === 200) {
        await refresh();
      } else {
        throw new Error(sanitizeErrorMessage(response.message) || t('terminal.file.opFailed'));
      }
    } catch (err) {
      if (active.current !== directory) return;
      message.error(t('terminal.files.operationFailed', { error: getErrorMessage(err) }));
    }
  }, [agentId, directory, refresh, t]);

  const mkdir = (name: string) => {
    const path = currentPath.endsWith('/') ? `${currentPath}${name}` : `${currentPath}/${name}`;
    return mutate(() => request.post<unknown, MutationResponse>(`${endpoint}/mkdir`, null, { params: { path } }));
  };

  const remove = (path: string) => mutate(() => request.delete<unknown, MutationResponse>(endpoint, { params: { path } }));

  const rename = (oldPath: string, newPath: string) =>
    mutate(() => request.put<unknown, MutationResponse>(`${endpoint}/rename`, { oldPath, newPath }));

  const goUp = useCallback(async () => {
    if (currentPath === '/') return;
    const parent = currentPath.substring(0, currentPath.lastIndexOf('/')) || '/';
    await navigate(parent);
  }, [currentPath, navigate]);

  return {
    files, currentPath, loading, error, uploadProgress, uploadPhase, downloadProgress,
    navigate, upload, download, mkdir, remove, rename, refresh, goUp,
  };
}
