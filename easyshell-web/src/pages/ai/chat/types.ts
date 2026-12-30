import type { ExecutionPlan, AiChatMessage, AiToolCall, AgentEvent, ChatFacts, OpsSession } from '../../../types';
import type { RepairReuse } from '../../../api/aiOps';
import type { WorkflowDraftResultEnvelope } from './workflowToolResult';

export interface ApprovalRequest extends RepairReuse {
  taskId: string;
  description: string;
  status: 'pending' | 'approved' | 'rejected' | 'expired';
  createdAt?: string | null;
  confirmationId?: string | null;
  confirmationStatus?: string | null;
  expiresAt?: string | null;
  canConfirm?: boolean;
  source?: string | null;
  opsSession?: OpsSession | null;
  dispatchedTaskId?: string | null;
  /** Execution state from approval history, kept distinct from approval decision. */
  taskState?: string | null;
  riskLevel?: string | null;
  /** Originating anchor used only for non-interactive status on the matching tool row. */
  sessionId?: string | null;
  runId?: string | null;
  toolCallId?: string | null;
  assistantMessageId?: number | null;
  /** True when projected early from SSE AWAITING_INPUT before snapshot confirms details. */
  awaitingDetails?: boolean;
}

/**
 * A locally projected user turn that is visible before the server persists it.
 * Synthetic ids are negative so they can never collide with a persisted message.
 */
export interface PendingChatMessage extends AiChatMessage {
  pendingState: 'sending' | 'queued';
  /** Queue row this submission came from, when the server created one. */
  queueItemId?: number;
  /** The queue projection, not a same-text user message, owns this placeholder. */
  trackQueue?: boolean;
  /** True when submitted while an assistant reply is already streaming; render after LiveReply until admitted. */
  afterLiveReply?: boolean;
  submittedAt: number;
  /** Persisted ids observed at submission; only rows outside this set can reconcile it. */
  baselineMessageIds: number[];
}

export interface PlatformOperationRequest {
  operationId: string;
  action: string;
  entryId?: string;
  revision?: number;
  /** Server-provided display target, including the single channel key for notifications. */
  target: string;
  /** Final filtered text, including any server-supplied notification prefix. */
  notificationMessage?: string;
  title?: string;
  clusterId?: number;
  clusterName?: string;
  name?: string;
  agentIds?: string[];
  memberIds?: string[];
  currentName?: string;
  existingAgentIds?: string[];
  generation?: number;
  generations?: Record<string, number>;
  membershipRevision?: number;
  fieldCount?: number;
  valueCount?: number;
  agentId?: string;
  hostname?: string;
  ip?: string;
  sshPort?: number;
  sshUsername?: string;
  authType?: 'password' | 'key';
  authMethod?: 'password' | 'key';
  attachmentId?: string;
  attachmentName?: string;
  tagName?: string;
  description?: string;
  detail?: string;
  risk?: string;
  ruleConditions?: string[];
  schedule?: string;
  executorId?: number;
  expiresAt?: string;
  ruleCounts?: { add: number; remove: number; retain: number; unknown: number };
  taskReferencesComplete?: boolean;
  ruleVersion?: number;
  visibleMemberCount?: number;
}

export interface ProcessData {
  plan: ExecutionPlan | null;
  thinkingLog: string[];
  toolCalls: AiToolCall[];
  /** Populated only from server message.toolResults or matched live SSE results. */
  toolResults?: WorkflowDraftResultEnvelope[];
}

export type StreamSegment =
  | { kind: 'text'; text: string }
  | { kind: 'facts'; facts: ChatFacts }
  | { kind: 'tool'; call: AiToolCall; approvalTaskId?: string | null }
  | { kind: 'platformOperation'; operationId: string };

export interface ActiveStreamState {
  runId?: string;
  runState?: ChatRunState;
  recovering?: boolean;
  runIssue?: RunIssue;
  reasoningActive?: boolean;
  actualModel?: string;
  assistantMessageId?: number | null;
  persistedAssistantId?: number;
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
  pendingPlatformOperations?: PlatformOperationRequest[];
  messages: AiChatMessage[];
  onStateChange?: () => void;
  parallelProgress?: Array<{ group: number; completed: number; total: number }>;
}

/** Recovery facts can persist; interrupted execution is never restarted by a read. */
export interface ChatRunSnapshot {
  runId: string;
  errorCode?: string | null;
  error?: string | null;
  sessionId: string;
  status: 'RUNNING' | 'STOPPING' | 'COMPLETED' | 'CANCELLED' | 'FAILED' | 'INTERRUPTED' | 'WAITING_INPUT' | 'UNKNOWN';
  assistantMessageId?: number | null;
  finalized?: boolean;
  oldestSequence: number;
  latestSequence: number;
  content: string;
  contentTruncated: boolean;
  events: Array<{ sequence: number; event: AgentEvent }>;
  recoveryScope: 'PROCESS_LOCAL' | 'PERSISTENT';
}

export type ChatRunState = Pick<ChatRunSnapshot, 'sessionId' | 'runId' | 'status' | 'finalized' | 'errorCode'>;
export type RunIssue = 'unverified' | 'temporary' | 'denied';

export interface ChatRecoverySnapshot {
  sessionId: string;
  opsSession?: OpsSession | null;
  securityInvestigation?: boolean;
  findingGeneration?: boolean;
  runtimeStatus?: ChatRunSnapshot['status'] | 'IDLE';
  responseSource?: 'MESSAGE' | 'RUN' | 'NONE';
  assistantMessageId?: number | null;
  recoveryScope: 'PROCESS_LOCAL' | 'PERSISTENT';
  run: ChatRunSnapshot | null;
  /** Latest page of persisted history; the UI loads older pages by cursor. */
  messages: AiChatMessage[];
  revision: number;
  appendBaseRevision?: number | null;
  hasMoreMessages: boolean;
  nextBeforeId?: number | null;
}

/** One cursor page of persisted chat history, oldest-to-newest within the page. */
export interface AiChatMessagePage {
  items: AiChatMessage[];
  revision: number;
  appendBaseRevision?: number | null;
  hasMore: boolean;
  /** Cursor for the next older page; null when the beginning is reached. */
  nextBeforeId: number | null;
}

export type AiChatCompactionStatus = 'RUNNING' | 'COMPLETED' | 'FAILED';
export type AiChatCompactionReason = 'AUTO' | 'MANUAL' | 'OVERFLOW';

/**
 * Persisted model-context checkpoint. It never hides transcript rows; it only
 * describes which earlier range the model now receives as a summary.
 */
export interface AiChatCompaction {
  id: number;
  sessionId: string;
  status: AiChatCompactionStatus;
  reason: AiChatCompactionReason | string;
  summary: string | null;
  keepFromMessageId: number | null;
  coveredToMessageId: number | null;
  provider: string | null;
  model: string | null;
  tokensBefore: number | null;
  tokensAfter: number | null;
  error: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface TerminalChatReply {
  sessionId: string;
  runId?: string;
  assistantMessageId?: number | null;
  /** Display-only until a context read contains the exact persisted ID. */
  message?: AiChatMessage;
}

export interface CompletedStreamResult {
  sessionId: string;
  runState?: ChatRunState;
  messages: AiChatMessage[];
  processDataMap: Record<number, ProcessData>;
  terminalReply?: TerminalChatReply;
}

export interface TreeNode {
  title: string;
  value: string;
  key: string;
  selectable?: boolean;
  children?: TreeNode[];
}
