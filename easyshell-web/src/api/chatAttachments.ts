import request from './request';
import type { AiChatAttachment, ApiResponse, AttachmentExtraction } from '../types';

export const MAX_CHAT_ATTACHMENTS = 6;
export const CHAT_ATTACHMENT_ACCEPT = '.txt,.log,.json,.yaml,.yml,.md,.markdown,.pem,.key,text/plain,.png,.jpg,.jpeg,.gif,.webp,.pdf';

export type ChatAttachmentError = 'unsupported' | 'empty' | 'tooMany' | 'uploadFailed';
export interface PendingChatAttachment {
  key: string;
  name: string;
  status: 'uploading' | 'restoring' | 'ready' | 'failed';
  attachment?: AiChatAttachment;
  reused?: boolean;
  error?: ChatAttachmentError;
}

export type LibraryUpload = Pick<AiChatAttachment, 'id' | 'name' | 'mediaType' | 'sizeBytes' | 'createdAt'> & AttachmentExtraction & {
  inUse: boolean;
};

export interface UploadPage {
  items: LibraryUpload[];
  total: number;
  totalBytes: number;
  matches: number;
}

/** Storage identity is independent of whether the server could extract text. */
export function hasStoredOriginal(file: Pick<AiChatAttachment, 'id' | 'sizeBytes'> | null | undefined): boolean {
  return typeof file?.id === 'string' && file.id.length > 0 && file.id.trim() === file.id
    && !file.id.startsWith('reuse:') && Number.isSafeInteger(file.sizeBytes) && file.sizeBytes > 0;
}

export function listMyUploads(query: string, page: number, limit: number, signal: AbortSignal): Promise<ApiResponse<UploadPage>> {
  return request.get('/v1/ai/chat/attachments/mine', { params: { query, page, limit }, signal });
}

export function deleteUnusedUpload(id: string): Promise<ApiResponse<void>> {
  return request.delete(`/v1/ai/chat/attachments/mine/${encodeURIComponent(id)}`);
}

export function uploadPreview(file: LibraryUpload): AiChatAttachment {
  return { ...file, sessionId: null, messageId: null };
}

export function submissionAttachmentIds(files: PendingChatAttachment[]) {
  return files.flatMap(({ attachment, reused }) => attachment ? [reused ? `reuse:${attachment.id}` : attachment.id] : []);
}

const TEXT_TYPES = ['text/plain', 'text/markdown', 'application/json', 'text/json',
  'application/yaml', 'application/x-yaml', 'text/yaml', 'text/x-yaml', 'application/octet-stream'];
const IMAGE_TYPES = ['image/png', 'image/jpeg', 'image/gif', 'image/webp'];

export function isImageAttachment(attachment: AiChatAttachment): boolean {
  return IMAGE_TYPES.includes((attachment.mediaType || '').toLowerCase());
}

export function validateChatAttachment(file: File): ChatAttachmentError | undefined {
  const type = file.type ? file.type.split(';')[0].toLowerCase() : '';
  const sshKey = /\.(pem|key)$/i.test(file.name) || /^id_(rsa|ed25519|ecdsa|dsa)$/i.test(file.name);
  const text = /\.(txt|log|json|ya?ml|md|markdown)$/i.test(file.name);
  const image = /\.(png|jpe?g|gif|webp)$/i.test(file.name);
  const pdf = /\.pdf$/i.test(file.name);
  if (!text && !sshKey && !image && !pdf) return 'unsupported';
  if (text && type && !TEXT_TYPES.includes(type)) return 'unsupported';
  if (image && type && !IMAGE_TYPES.includes(type)) return 'unsupported';
  if (pdf && type && type !== 'application/pdf' && type !== 'application/octet-stream') return 'unsupported';
  if (!file.size) return 'empty';
}

/** Single upload attempt: never replay a POST after a transport failure. */
export function uploadChatAttachment(file: File, sessionId?: string, signal?: AbortSignal): Promise<ApiResponse<AiChatAttachment>> {
  const data = new FormData();
  data.append('file', file);
  if (sessionId) data.append('sessionId', sessionId);
  return request.post('/v1/ai/chat/attachments', data, { signal });
}

export function getChatAttachment(id: string, signal?: AbortSignal): Promise<ApiResponse<AiChatAttachment>> {
  return request.get(`/v1/ai/chat/attachments/${encodeURIComponent(id)}`, { signal });
}

export function getChatAttachmentBlob(id: string, signal?: AbortSignal): Promise<Blob> {
  return request.get(`/v1/ai/chat/attachments/${encodeURIComponent(id)}/download`, {
    signal, responseType: 'blob',
  }).then(response => response.data as Blob);
}
