import type { ApprovalHistoryItem } from '../../../api/sessionApprovals';
import type { ShellInvocation } from '../../../api/shellInvocations';

const SHELL_TOOLS = new Set(['executeScript', 'createTask', 'createAndRunTask']);
const TERMINAL_EXECUTION = new Set(['SUCCESS', 'COMPLETED', 'PARTIAL', 'FAILED', 'CANCELLED', 'REJECTED', 'EXPIRED', 'NOT_EXECUTED']);
const MAX_CACHED_INVOCATIONS = 200;

export const EMPTY_SHELL_INVOCATIONS: ShellInvocation[] = [];

export function isShellTool(toolName?: string): boolean {
  return !!toolName && SHELL_TOOLS.has(toolName);
}

export function shellCommand(args?: string): string {
  if (!args) return '';
  try {
    const parsed = JSON.parse(args);
    const command = parsed?.scriptContent ?? parsed?.command ?? parsed?.cmd;
    return typeof command === 'string' ? command : '';
  } catch { return ''; }
}

export function shellApprovalStatus(status?: string | null) {
  switch (status?.toLowerCase()) {
    case 'approved': return 'approved';
    case 'rejected': return 'rejected';
    case 'expired': return 'expired';
    case 'pending':
    case 'pending_confirmation':
    case 'waiting_confirmation': return 'pending';
    default: return undefined;
  }
}

export function shellExecutionStatus(fact: Pick<ShellInvocation, 'executionStatus' | 'approvalStatus' | 'dispatchedTaskId'>): string {
  const approval = shellApprovalStatus(fact.approvalStatus);
  if (approval === 'rejected') return 'REJECTED';
  if (approval === 'expired') return 'EXPIRED';
  if (approval === 'pending' && !fact.dispatchedTaskId) return 'PENDING_CONFIRMATION';
  if (approval === 'approved' && ['PENDING_CONFIRMATION', 'WAITING_CONFIRMATION'].includes(fact.executionStatus)) {
    return fact.dispatchedTaskId ? 'DISPATCHED' : 'UNKNOWN';
  }
  return fact.executionStatus || 'UNKNOWN';
}

function mergeApprovalStatus(previous?: string | null, next?: string | null) {
  const status = shellApprovalStatus(previous);
  return status && status !== 'pending' ? status : next || previous;
}

function mergeExecutionStatus(previous: string, next: string, newReceipt = false): string {
  if (previous === 'UNKNOWN') return newReceipt && TERMINAL_EXECUTION.has(next) ? next : previous;
  if (TERMINAL_EXECUTION.has(previous)) return previous;
  if (previous === 'RUNNING' && (next === 'DISPATCHED' || next === 'PENDING')) return previous;
  return next;
}

export function mergeShellInvocations(previous: ShellInvocation[], incoming: ShellInvocation[]): ShellInvocation[] {
  const byId = new Map(previous.map(item => [item.invocationId, item]));
  for (const item of incoming) {
    if (!item.invocationId || !isShellTool(item.toolName)) continue;
    const prior = byId.get(item.invocationId);
    if (!prior) {
      byId.set(item.invocationId, item);
      continue;
    }
    if (prior.toolName !== item.toolName
      || (prior.approvalTaskId && item.approvalTaskId && prior.approvalTaskId !== item.approvalTaskId)
      || (prior.dispatchedTaskId && item.dispatchedTaskId && prior.dispatchedTaskId !== item.dispatchedTaskId)) continue;
    const dispatchedTaskId = prior.dispatchedTaskId || item.dispatchedTaskId;
    const nextExecution = prior.dispatchedTaskId && !item.dispatchedTaskId ? prior.executionStatus : item.executionStatus;
    byId.set(item.invocationId, {
      ...item,
      originRunId: item.originRunId ?? prior.originRunId,
      assistantMessageId: item.assistantMessageId ?? prior.assistantMessageId,
      command: item.command || prior.command,
      approvalTaskId: prior.approvalTaskId || item.approvalTaskId,
      dispatchedTaskId,
      approvalStatus: mergeApprovalStatus(prior.approvalStatus, item.approvalStatus),
      // A proven late receipt is bound to the same execution, never inferred from a tool result.
      executionStatus: prior.executionStatus === 'UNKNOWN' && !prior.dispatchedTaskId
        ? nextExecution
        : mergeExecutionStatus(prior.executionStatus, nextExecution, !!item.dispatchedTaskId && item.receiptAvailable),
      receiptAvailable: prior.receiptAvailable || (!!item.dispatchedTaskId && item.receiptAvailable),
      createdAt: item.createdAt ?? prior.createdAt,
    });
  }
  return [...byId.values()].slice(-MAX_CACHED_INVOCATIONS);
}

export function mergeApprovalHistoryItem(previous: ApprovalHistoryItem | undefined, item: ApprovalHistoryItem): ApprovalHistoryItem {
  if (!previous) return item;
  const approvalStatus = mergeApprovalStatus(previous.approvalStatus, item.approvalStatus);
  const previousTask = previous.dispatchedTaskId;
  // The legacy route reads the actual task state but does not expose receipt availability.
  const sameTask = !!previousTask && item.dispatchedTaskId === previousTask;
  return {
    ...item,
    approvalStatus,
    confirmationStatus: mergeApprovalStatus(previous.confirmationStatus, item.confirmationStatus),
    dispatchedTaskId: previousTask || item.dispatchedTaskId,
    state: previousTask && item.dispatchedTaskId && !sameTask ? previous.state
      : mergeExecutionStatus(previous.state, item.state,
        !!item.dispatchedTaskId && (!previousTask || sameTask) && TERMINAL_EXECUTION.has(item.state)),
    runId: item.runId ?? previous.runId,
    toolCallId: item.toolCallId ?? previous.toolCallId,
    assistantMessageId: item.assistantMessageId ?? previous.assistantMessageId,
    createdAt: item.createdAt ?? previous.createdAt,
    name: item.name ?? previous.name,
    riskLevel: item.riskLevel ?? previous.riskLevel,
  };
}

export function projectShellApprovalHistory(history: ApprovalHistoryItem[], invocations: ShellInvocation[]): ApprovalHistoryItem[] {
  if (!invocations.length) return history;
  const byTask = new Map(history.map(item => [item.taskId, item]));
  for (const invocation of invocations) {
    const taskId = invocation.approvalTaskId;
    if (!taskId) continue;
    const item = byTask.get(taskId);
    const approvalStatus = mergeApprovalStatus(item?.approvalStatus, invocation.approvalStatus);
    const fact = { ...invocation, approvalStatus };
    byTask.set(taskId, {
      ...item, taskId, approvalStatus,
      name: item?.name || invocation.command || taskId,
      state: shellExecutionStatus(fact),
      dispatchedTaskId: invocation.dispatchedTaskId ?? item?.dispatchedTaskId,
      runId: invocation.originRunId ?? item?.runId,
      toolCallId: invocation.invocationId,
      assistantMessageId: invocation.assistantMessageId ?? item?.assistantMessageId,
      createdAt: invocation.createdAt ?? item?.createdAt,
    });
  }
  return [...byTask.values()];
}
