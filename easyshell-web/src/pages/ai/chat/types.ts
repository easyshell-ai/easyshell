import type { ExecutionPlan, AiChatMessage, AiToolCall } from '../../../types';
import type { WorkflowDraftResultEnvelope } from './workflowToolResult';

export interface ApprovalRequest {
  taskId: string;
  description: string;
  status: 'pending' | 'approved' | 'rejected';
}

export interface ProcessData {
  plan: ExecutionPlan | null;
  thinkingLog: string[];
  toolCalls: AiToolCall[];
  reviewResult?: string;
  /** Populated only from server message.toolResults or matched live SSE results. */
  toolResults?: WorkflowDraftResultEnvelope[];
}

export interface ActiveStreamState {
  sessionId: string;
  controller: AbortController;
  content: string;
  plan: ExecutionPlan | null;
  thinkingLog: string[];
  toolCalls: AiToolCall[];
  agent: string;
  stepDescription: string;
  stepIndex: number;
  isStreaming: boolean;
  pendingApprovals: ApprovalRequest[];
  messages: AiChatMessage[];
  onStateChange?: () => void;
  planConfirmationStatus?: 'awaiting' | 'confirmed' | 'rejected';
  planId?: string;
  reviewResult?: string;
  parallelProgress?: Array<{ group: number; completed: number; total: number }>;
}

export interface CompletedStreamResult {
  sessionId: string;
  messages: AiChatMessage[];
  processDataMap: Record<number, ProcessData>;
}

export interface TreeNode {
  title: string;
  value: string;
  key: string;
  selectable?: boolean;
  children?: TreeNode[];
}
