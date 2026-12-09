import request from './request';
import type { ApiResponse } from '../types';

export interface ShellInvocation {
  invocationId: string;
  originRunId?: string | null;
  assistantMessageId?: number | null;
  toolName: string;
  command: string;
  approvalTaskId?: string | null;
  dispatchedTaskId?: string | null;
  approvalStatus?: string | null;
  executionStatus: string;
  receiptAvailable: boolean;
  createdAt?: string | null;
}

export function getShellInvocations(sessionId: string): Promise<ApiResponse<ShellInvocation[]>> {
  return request.get(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/shell-invocations`);
}
