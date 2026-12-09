import type { ApprovalHistoryItem } from '../../../api/sessionApprovals';
import type { ShellInvocation } from '../../../api/shellInvocations';
import type { AiChatMessage, AiToolCall, ChatTraceEntry } from '../../../types';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { isShellTool, shellCommand, shellExecutionStatus } from './shellInvocations';
import { parseChatTimestamp } from './timeline';

interface ShellRow {
  id: string;
  command: string;
  status: string;
  taskId?: string | null;
  receiptAvailable?: boolean;
  source: string;
  at: number;
}

export function sessionShellRows({
  sessionId, label, invocations, trace, history = [], messages = [], completeMessages = false, liveCalls = [],
}: {
  sessionId: string;
  label: string;
  invocations: ShellInvocation[];
  trace: ChatTraceEntry[];
  history?: ApprovalHistoryItem[];
  messages?: AiChatMessage[];
  completeMessages?: boolean;
  liveCalls?: AiToolCall[];
}): ShellRow[] {
  const source = maskChatSecrets(label || trace.find(entry => entry.agentName)?.agentName || '');
  const knownCalls = new Set<string>();
  const byApproval = new Map(history.map(item => [item.taskId, item]));
  const anchoredApprovals = new Map<string, ApprovalHistoryItem | null>();
  const approvalsByCall = new Map<string, ApprovalHistoryItem | null>();
  for (const item of history) {
    if (item.toolCallId && (item.runId || item.assistantMessageId != null)) {
      approvalsByCall.set(item.toolCallId, approvalsByCall.has(item.toolCallId) ? null : item);
    }
    if (item.toolCallId && item.assistantMessageId != null) {
      const anchor = `${item.assistantMessageId}:${item.toolCallId}`;
      anchoredApprovals.set(anchor, anchoredApprovals.has(anchor) ? null : item);
    }
  }
  const approvalExecution = (approval?: ApprovalHistoryItem | null) => approval ? shellExecutionStatus({
    executionStatus: approval.dispatchedTaskId ? approval.state : 'UNKNOWN',
    dispatchedTaskId: approval.dispatchedTaskId,
    approvalStatus: approval.approvalStatus,
  }) : 'UNKNOWN';
  const row = (id: string, command: string, status: string, createdAt?: string | null): ShellRow => ({
    id: `${sessionId}:${id}`, command: maskChatSecrets(command), status,
    source, at: parseChatTimestamp(createdAt) || 0,
  });
  const projected = invocations.map(invocation => {
    knownCalls.add(invocation.invocationId);
    const approval = invocation.approvalTaskId ? byApproval.get(invocation.approvalTaskId) : undefined;
    const taskId = invocation.dispatchedTaskId ?? approval?.dispatchedTaskId;
    const status = shellExecutionStatus({
      ...invocation, dispatchedTaskId: taskId, approvalStatus: approval?.approvalStatus ?? invocation.approvalStatus,
    });
    return {
      ...row(invocation.invocationId, invocation.command || invocation.toolName, status, invocation.createdAt),
      taskId,
      receiptAvailable: invocation.receiptAvailable,
    };
  });

  const stored: ShellRow[] = [];
  let hasStoredShell = false;
  const ownMessages = messages.filter(message => message.role === 'assistant' && message.sessionId === sessionId && !message.sourceSessionId);
  const approvalOccurrences = new Map<string, number>();
  for (const message of ownMessages) {
    for (const segment of message.segments || []) {
      if (segment.kind === 'tool' && segment.approvalTaskId && isShellTool(segment.toolName)) {
        approvalOccurrences.set(segment.approvalTaskId, (approvalOccurrences.get(segment.approvalTaskId) || 0) + 1);
      }
    }
  }
  for (const message of ownMessages) {
    for (const [index, segment] of (message.segments || []).entries()) {
      if (segment.kind !== 'tool' || !segment.toolName || !isShellTool(segment.toolName)) continue;
      hasStoredShell = true;
      if (segment.toolCallId && knownCalls.has(segment.toolCallId)) continue;
      const approval = (segment.approvalTaskId && approvalOccurrences.get(segment.approvalTaskId) === 1
        ? byApproval.get(segment.approvalTaskId) : undefined)
        ?? (segment.toolCallId ? anchoredApprovals.get(`${message.id}:${segment.toolCallId}`) : undefined);
      // On a partial transcript use trace for unanchored history. No attempt is made
      // to pair an unidentified trace result to a message or a same-name call.
      if (!completeMessages && !approval && !segment.toolCallId) continue;
      if (segment.toolCallId) knownCalls.add(segment.toolCallId);
      stored.push({
        ...row(segment.toolCallId || `message:${message.id}:${index}`, shellCommand(segment.toolArgs) || segment.toolName,
          approvalExecution(approval), message.createdAt),
        taskId: approval?.dispatchedTaskId,
      });
    }
  }

  const traced: ShellRow[] = [];
  for (const entry of trace) {
    if (entry.role !== 'tool_call' || !entry.toolName || !isShellTool(entry.toolName)) continue;
    if (entry.invocationId) {
      if (knownCalls.has(entry.invocationId)) continue;
      knownCalls.add(entry.invocationId);
    } else if (completeMessages && hasStoredShell) {
      // The complete transcript is the legacy presentation source when it has
      // Shell segments. Stable trace IDs still cover calls before message save.
      continue;
    }
    const approval = entry.invocationId ? approvalsByCall.get(entry.invocationId) : undefined;
    traced.push({
      ...row(entry.invocationId || `trace:${entry.id}`, shellCommand(entry.toolArgs) || entry.toolName,
        approvalExecution(approval), entry.createdAt),
      taskId: approval?.dispatchedTaskId,
    });
  }

  const live: ShellRow[] = [];
  for (const [index, call] of liveCalls.entries()) {
    if (!isShellTool(call.toolName) || (call.toolCallId && knownCalls.has(call.toolCallId))) continue;
    if (call.toolCallId) knownCalls.add(call.toolCallId);
    live.push({
      ...row(call.toolCallId || `live:${index}`, shellCommand(call.toolArgs) || call.toolName,
        call.toolResult === undefined ? 'RUNNING' : 'UNKNOWN'),
      at: Number.MAX_SAFE_INTEGER,
    });
  }
  return [...projected, ...stored, ...traced, ...live];
}
