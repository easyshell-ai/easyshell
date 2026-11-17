import request from './request';
import type { AiChatAttachment, ApiResponse } from '../types';

export const MAX_CHAT_ATTACHMENTS = 6;
export const MAX_CHAT_ATTACHMENT_BYTES = 1024 * 1024;
export const CHAT_ATTACHMENT_ACCEPT = '.txt,.log,.json,.yaml,.yml,.md,.markdown';

export type ChatAttachmentError = 'unsupported' | 'tooLarge' | 'empty' | 'tooMany' | 'uploadFailed';
export interface PendingChatAttachment {
  key: string;
  name: string;
  status: 'uploading' | 'ready' | 'failed';
  attachment?: AiChatAttachment;
  error?: ChatAttachmentError;
}

export function validateChatAttachment(file: File): ChatAttachmentError | undefined {
  if (!/\.(txt|log|json|ya?ml|md|markdown)$/i.test(file.name)
    || (file.type && !['text/plain', 'text/markdown', 'application/json', 'text/json',
      'application/yaml', 'application/x-yaml', 'text/yaml', 'text/x-yaml', 'application/octet-stream'].includes(file.type.split(';')[0].toLowerCase()))) return 'unsupported';
  if (file.size > MAX_CHAT_ATTACHMENT_BYTES) return 'tooLarge';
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
