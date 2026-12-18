import request from './request';
import { getToken, clearSession, getSessionEpoch, subscribeSessionEpoch } from './request';
import i18n from '../i18n';
import type { ApiResponse, Script, ScriptRequest } from '../types';

export function getScriptList(): Promise<ApiResponse<Script[]>> {
  return request.get('/v1/script/list');
}

export function getScriptTemplates(): Promise<ApiResponse<Script[]>> {
  return request.get('/v1/script/templates');
}

export function getUserScripts(): Promise<ApiResponse<Script[]>> {
  return request.get('/v1/script/user-scripts');
}

export function getScript(id: number): Promise<ApiResponse<Script>> {
  return request.get(`/v1/script/${id}`);
}

export function createScript(data: ScriptRequest): Promise<ApiResponse<Script>> {
  return request.post('/v1/script', data);
}

export function updateScript(id: number, data: ScriptRequest): Promise<ApiResponse<Script>> {
  return request.put(`/v1/script/${id}`, data);
}

export function deleteScript(id: number): Promise<ApiResponse<void>> {
  return request.delete(`/v1/script/${id}`);
}

export function getScriptParameters(id: number): Promise<ApiResponse<string[]>> {
  return request.get(`/v1/script/${id}/parameters`);
}

export function parseScriptParameters(content: string): Promise<ApiResponse<string[]>> {
  return request.post('/v1/script/parse-parameters', { content });
}

export interface ScriptGenerateRequest {
  prompt: string;
  os: string;
  scriptType: string;
  language: string;
  existingScript?: string;
}

export interface ScriptGenerationResult {
  name: string;
  description: string;
  content: string;
  summary: string;
}

export type ScriptGenerationEvent =
  | { type: 'DONE'; result: ScriptGenerationResult }
  | { type: 'ERROR'; errorCode: 'SCRIPT_GENERATION_FAILED' };

type GenerationOutcome = ScriptGenerationEvent | { type: 'RATE_LIMITED' };

// Even fully escaped JSON fits with room for comment heartbeats.
const MAX_TRANSCRIPT_BYTES = 192 * 1024;
const failed = { type: 'ERROR', errorCode: 'SCRIPT_GENERATION_FAILED' } as const;

function validField(value: unknown, limit: number): value is string {
  return typeof value === 'string' && value.length <= limit && !!value.trim()
    && !value.includes('\0') && !/[\uD800-\uDFFF]/u.test(value);
}

// JSON.parse keeps only the last duplicate. Count members outside string literals
// as well as checking the exact decoded shape of this fixed, two-level schema.
function memberCount(json: string) {
  let count = 0;
  let quoted = false;
  for (let i = 0; i < json.length; i++) {
    if (quoted && json[i] === '\\') i++;
    else if (json[i] === '"') quoted = !quoted;
    else if (!quoted && json[i] === ':') count++;
  }
  return count;
}

function parseTranscript(text: string, modifying: boolean): ScriptGenerationEvent {
  const lines = text.split(/\r\n|\r|\n/);
  if (lines.pop() !== '' || lines.pop() !== '') return failed;
  const data: string[] = [];
  for (const line of lines) {
    if (!data.length && (!line || line.startsWith(':'))) continue;
    if (!line.startsWith('data:')) return failed;
    data.push(line.slice(5).replace(/^ /, ''));
  }
  if (!data.length) return failed;
  const json = data.join('\n');
  const event = JSON.parse(json);
  if (event?.type !== 'DONE' || Object.keys(event).length !== 2 || memberCount(json) !== 6) return failed;
  const result = event.result;
  if (!result || Object.keys(result).length !== 4 || !validField(result.name, 128)
    || !validField(result.description, 512) || !validField(result.content, 20000)
    || (modifying ? !validField(result.summary, 2000) : result.summary !== '')) return failed;
  return { type: 'DONE', result };
}

export function generateScript(
  data: ScriptGenerateRequest,
  onEvent: (event: GenerationOutcome) => void,
): AbortController {
  const controller = new AbortController();
  const epoch = getSessionEpoch();
  const isCurrentSession = () => epoch === getSessionEpoch();
  const token = getToken();
  let reader: ReadableStreamDefaultReader<Uint8Array> | undefined;
  const fetchAbort = new AbortController();
  const cleanup = () => {
    unsubscribe();
    controller.signal.removeEventListener('abort', cancel);
  };
  const cancel = () => {
    fetchAbort.abort();
    if (reader) void reader.cancel().catch(() => {});
    cleanup();
  };
  const unsubscribe = subscribeSessionEpoch(() => {
    if (!isCurrentSession()) cancel();
  });
  controller.signal.addEventListener('abort', cancel, { once: true });

  const modifying = !!data.existingScript?.trim();
  async function receive(): Promise<GenerationOutcome | undefined> {
    const response = await fetch('/api/v1/ai/script/generate', {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'Authorization': token ? `Bearer ${token}` : '',
        'Accept': 'text/event-stream',
        'Accept-Language': i18n.language || 'zh-CN',
      },
      body: JSON.stringify(data),
      signal: fetchAbort.signal,
    });
    if (!isCurrentSession() || controller.signal.aborted) return;
    if (response.status === 401) {
      clearSession();
      window.location.href = '/login';
      return;
    }
    if (response.status === 429) return { type: 'RATE_LIMITED' };
    if (!response.ok || response.headers.get('Content-Type')?.split(';')[0].trim().toLowerCase() !== 'text/event-stream') return failed;
    reader = response.body?.getReader();
    if (!reader) return failed;

    // Require both the frame delimiter and a clean close before exposing code.
    const decoder = new TextDecoder('utf-8', { fatal: true });
    let bytes = 0;
    let transcript = '';
    while (true) {
      const { done, value } = await reader.read();
      if (!isCurrentSession() || controller.signal.aborted) return;
      if (done) return parseTranscript(transcript + decoder.decode(), modifying);
      bytes += value.byteLength;
      if (bytes > MAX_TRANSCRIPT_BYTES) return failed;
      transcript += decoder.decode(value, { stream: true });
    }
  }

  void receive().catch(() => failed).then(event => {
    if (!fetchAbort.signal.aborted) cancel();
    if (event && isCurrentSession() && !controller.signal.aborted) onEvent(event);
  });

  return controller;
}
