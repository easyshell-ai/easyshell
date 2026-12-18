import type { ApiResponse } from '../types';
import request from './request';

type Visibility = 'INCLUDED' | 'WITHHELD';
type InputKind = 'MESSAGE' | 'CONFIGURATION_OBJECTIVE' | 'ATTACHMENT' | 'REPORT' | 'SKILL'
  | 'CHECKPOINT' | 'DELEGATION' | 'WITHHELD' | 'UNAVAILABLE';

interface InstructionSource {
  module: string;
  id: string;
  version?: number | null;
  sha256: string;
  visibility: Visibility;
}

interface RequestTool {
  name: string;
  contractVersion: number;
  sha256: string;
  description?: string | null;
  inputSchema?: string | null;
  visibility: Visibility;
}

export interface ChatRequestDetail {
  sessionId: string;
  messageId: number;
  runId: string;
  turnId: string;
  attemptNo: number;
  step: number;
  total: number;
  iteration: number;
  retry: number;
  delivery: 'SENT' | 'NOT_SENT' | 'UNKNOWN';
  outcome: 'RUNNING' | 'REPORTED' | 'UNKNOWN' | 'NOT_SENT';
  provider?: string | null;
  model?: string | null;
  mode: 'PLAN' | 'BUILD';
  reported?: { input: number; output: number } | null;
  estimate?: { messages: number; definitions: number; media: number; output: number; window: number } | null;
  compacted: boolean;
  instructions: { content: string; sources: InstructionSource[] }[];
  retryInstruction?: string | null;
  inputs: { kind: InputKind; status: Visibility | 'UNAVAILABLE'; text?: string | null }[];
  bindingRevision?: number | null;
  schemaBytes: number;
  offerDigest: string;
  tools: RequestTool[];
}

export type RequestAttempt = Pick<ChatRequestDetail, 'runId' | 'turnId' | 'attemptNo' | 'total'>;

const text = (value: unknown) => typeof value === 'string' && value.trim().length > 0;
const optionalText = (value: unknown) => value == null || typeof value === 'string';
const count = (value: number) => Number.isSafeInteger(value) && value >= 0;
const knownVisibility = (value: Visibility) => value === 'INCLUDED' || value === 'WITHHELD';

function validDetail(d: ChatRequestDetail) {
  const { reported, estimate } = d;
  return text(d.runId) && text(d.turnId) && count(d.attemptNo) && d.attemptNo > 0
    && count(d.total) && d.total > d.step && count(d.iteration) && d.iteration > 0
    && ((d.retry === 0 && d.retryInstruction == null) || (d.retry === 1 && text(d.retryInstruction)))
    && ['SENT', 'NOT_SENT', 'UNKNOWN'].includes(d.delivery) && ['PLAN', 'BUILD'].includes(d.mode)
    && ['RUNNING', 'REPORTED', 'UNKNOWN', 'NOT_SENT'].includes(d.outcome)
    && optionalText(d.provider) && optionalText(d.model) && typeof d.compacted === 'boolean'
    && (d.outcome === 'REPORTED' ? reported != null && count(reported.input) && count(reported.output) : reported == null)
    && (estimate == null || [estimate.messages, estimate.media, estimate.definitions, estimate.window, estimate.output].every(count))
    && Array.isArray(d.instructions) && d.instructions.length > 0 && d.instructions.every(instruction =>
      typeof instruction?.content === 'string' && Array.isArray(instruction.sources) && instruction.sources.length > 0
      && instruction.sources.every(s => text(s?.module) && text(s.id) && text(s.sha256)
        && (s.version == null || count(s.version)) && knownVisibility(s.visibility)))
    && Array.isArray(d.inputs) && d.inputs.every(input => text(input?.kind) && optionalText(input.text))
    && (d.bindingRevision == null || count(d.bindingRevision)) && count(d.schemaBytes) && text(d.offerDigest)
    && Array.isArray(d.tools) && d.tools.every(tool => text(tool?.name) && count(tool.contractVersion)
      && text(tool.sha256) && knownVisibility(tool.visibility) && optionalText(tool.description) && optionalText(tool.inputSchema));
}

export async function getChatRequestDetails(sessionId: string, messageId: number, step: number,
  signal: AbortSignal, attempt?: RequestAttempt): Promise<ChatRequestDetail | null> {
  if (!text(sessionId) || sessionId.length > 64 || sessionId === '.' || sessionId === '..'
    || !count(messageId) || !messageId || !count(step)) return null;
  const path = `/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/messages/${messageId}/requests`;
  const response = await request.get<never, ApiResponse<ChatRequestDetail>>(path, {
    params: { step }, signal, reject4xxEnvelope: true,
  });
  const d = response.data;
  if (response.code !== 200 || response.errorCode || !d || d.sessionId !== sessionId
    || d.messageId !== messageId || d.step !== step || !validDetail(d)) return null;
  if (attempt && (attempt.runId !== d.runId || attempt.turnId !== d.turnId
    || attempt.attemptNo !== d.attemptNo || attempt.total !== d.total)) return null;
  return d;
}
