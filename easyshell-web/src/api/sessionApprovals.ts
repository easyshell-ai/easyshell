import request from './request';
import type { ApiResponse } from '../types';
import type { RepairReuseBlock } from './aiOps';

export interface ApprovalHistoryItem {
  taskId: string;
  name?: string | null;
  source?: string | null;
  repairReuseBlock?: RepairReuseBlock | null;
  state: string;
  approvalStatus?: string | null;
  riskLevel?: string | null;
  createdAt?: string | null;
  runId?: string | null;
  toolCallId?: string | null;
  assistantMessageId?: number | null;
  dispatchedTaskId?: string | null;
  confirmationStatus?: string | null;
}

export function getSessionApprovalHistory(sessionId: string): Promise<ApiResponse<ApprovalHistoryItem[]>> {
  return request.get(`/v1/ai/chat/sessions/${encodeURIComponent(sessionId)}/approval-history`);
}
