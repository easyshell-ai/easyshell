import request from './request';
import type { AiChatAttachment, ApiResponse } from '../types';

export const MAX_CHAT_ATTACHMENTS = 6;
export const MAX_CHAT_ATTACHMENT_BYTES = 1024 * 1024;
export const MAX_CHAT_MEDIA_BYTES = 10 * 1024 * 1024;
export const CHAT_ATTACHMENT_ACCEPT = '.txt,.log,.json,.yaml,.yml,.md,.markdown,.png,.jpg,.jpeg,.gif,.webp,.pdf';

export type ChatAttachmentError = 'unsupported' | 'tooLarge' | 'empty' | 'tooMany' | 'uploadFailed';
export interface PendingChatAttachment {
  key: string;
  name: string;
  status: 'uploading' | 'ready' | 'failed';
  attachment?: AiChatAttachment;
  error?: ChatAttachmentError;
}

const TEXT_TYPES = ['text/plain', 'text/markdown', 'application/json', 'text/json',
  'application/yaml', 'application/x-yaml', 'text/yaml', 'text/x-yaml', 'application/octet-stream'];
const IMAGE_TYPES = ['image/png', 'image/jpeg', 'image/gif', 'image/webp'];

export function isImageAttachment(attachment: AiChatAttachment): boolean {
  return IMAGE_TYPES.includes((attachment.mediaType || '').toLowerCase());
}

export function validateChatAttachment(file: File): ChatAttachmentError | undefined {
  const type = file.type ? file.type.split(';')[0].toLowerCase() : '';
  const text = /\.(txt|log|json|ya?ml|md|markdown)$/i.test(file.name);
  const image = /\.(png|jpe?g|gif|webp)$/i.test(file.name);
  const pdf = /\.pdf$/i.test(file.name);
  if (!text && !image && !pdf) return 'unsupported';
  if (text && type && !TEXT_TYPES.includes(type)) return 'unsupported';
  if (image && type && !IMAGE_TYPES.includes(type)) return 'unsupported';
  if (pdf && type && type !== 'application/pdf' && type !== 'application/octet-stream') return 'unsupported';
  if (file.size > (text ? MAX_CHAT_ATTACHMENT_BYTES : MAX_CHAT_MEDIA_BYTES)) return 'tooLarge';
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
