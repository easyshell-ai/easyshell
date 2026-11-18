import type { ExecutionPlan, AiChatMessage, AiToolCall, AgentEvent } from '../../../types';
import type { WorkflowDraftResultEnvelope } from './workflowToolResult';

export interface ApprovalRequest {
  taskId: string;
  description: string;
  status: 'pending' | 'approved' | 'rejected' | 'expired';
  confirmationStatus?: string | null;
  expiresAt?: string | null;
  canConfirm?: boolean;
  dispatchedTaskId?: string | null;
}

export interface ProcessData {
  plan: ExecutionPlan | null;
  thinkingLog: string[];
  toolCalls: AiToolCall[];
  reviewResult?: string;
  /** Populated only from server message.toolResults or matched live SSE results. */
  toolResults?: WorkflowDraftResultEnvelope[];
}

export type StreamSegment =
  | { kind: 'text'; text: string }
  | { kind: 'tool'; call: AiToolCall };

export interface ActiveStreamState {
  runId?: string;
  assistantMessageId?: number | null;
  sessionId: string;
  controller: AbortController;
  content: string;
  plan: ExecutionPlan | null;
  thinkingLog: string[];
  toolCalls: AiToolCall[];
  segments: StreamSegment[];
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

/** Recovery facts can persist; interrupted execution is never restarted by a read. */
export interface ChatRunSnapshot {
  runId: string;
  sessionId: string;
  status: 'RUNNING' | 'STOPPING' | 'COMPLETED' | 'CANCELLED' | 'FAILED' | 'INTERRUPTED' | 'UNKNOWN';
  assistantMessageId?: number | null;
  oldestSequence: number;
  latestSequence: number;
  content: string;
  contentTruncated: boolean;
  events: Array<{ sequence: number; event: AgentEvent }>;
  recoveryScope: 'PROCESS_LOCAL' | 'PERSISTENT';
}

export interface ChatRecoverySnapshot {
  sessionId: string;
  recoveryScope: 'PROCESS_LOCAL' | 'PERSISTENT';
  run: ChatRunSnapshot | null;
  messages: AiChatMessage[];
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
