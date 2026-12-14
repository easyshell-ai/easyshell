import type { AiChatMessage } from '../../../types';
import type { ChatQuestion } from '../../../api/questions';
import type { ApprovalHistoryItem } from '../../../api/sessionApprovals';
import type { ApprovalRequest, PendingChatMessage } from './types';

/**
 * Server timestamps are local "YYYY-MM-DD HH:mm:ss" or a LocalDateTime with up to
 * nanosecond precision. Normalize both before asking the browser to parse them.
 */
export function parseChatTimestamp(value?: string | null): number {
  if (!value) return Number.NaN;
  const normalized = value.trim().replace(' ', 'T').replace(/(\.\d{3})\d+/, '$1');
  return Date.parse(normalized);
}

export type ChatTimelineEntry =
  | { kind: 'message'; key: string; at: number | null; id: string; message: AiChatMessage | PendingChatMessage }
  | { kind: 'question'; key: string; at: number | null; id: string; question: ChatQuestion }
  | { kind: 'approval'; key: string; at: number | null; id: string; approval: ApprovalRequest };

function numericId(value: string): number | null {
  return /^-?\d+$/.test(value) ? Number(value) : null;
}

export function compareStableId(a: string, b: string): number {
  const left = numericId(a);
  const right = numericId(b);
  if (left != null && right != null) return left - right;
  return a.localeCompare(b);
}

function compareTimelineOrder(left: { at: number | null; id: string }, right: { at: number | null; id: string }): number {
  if (left.at != null && right.at != null) {
    if (left.at !== right.at) return left.at - right.at;
    return compareStableId(left.id, right.id);
  }
  // Undated legacy rows keep their supplied relative order at the end.
  if (left.at != null) return -1;
  if (right.at != null) return 1;
  return 0;
}

export function sortChatMessages<T extends AiChatMessage>(messages: T[]): T[] {
  return messages
    .map((message, index) => ({ message, index, at: parseChatTimestamp(message.createdAt) }))
    .sort((left, right) => {
      const dated = compareTimelineOrder(
        { at: Number.isFinite(left.at) ? left.at : null, id: String(left.message.id) },
        { at: Number.isFinite(right.at) ? right.at : null, id: String(right.message.id) },
      );
      return dated || left.index - right.index;
    })
    .map(entry => entry.message);
}

/**
 * Keep only pending turns whose server row has not appeared yet. A row that was
 * not in the submission baseline and carries the same text is the persisted copy;
 * identical older text therefore never hides a new optimistic send. Matches are
 * claimed one-to-one so a repeated text needs one persisted row per optimistic row.
 */
export function filterPendingMessages(
  pending: PendingChatMessage[],
  messages: AiChatMessage[],
): PendingChatMessage[] {
  const claimed = new Set<number>();
  const ordered = [...pending].sort((left, right) => left.submittedAt - right.submittedAt || left.id - right.id);
  return ordered.filter(item => {
    const baseline = new Set(item.baselineMessageIds);
    const match = messages.find(message => message.role === 'user'
      && !baseline.has(message.id)
      && message.content === item.content
      && !claimed.has(message.id));
    if (!match) return true;
    claimed.add(match.id);
    return false;
  });
}

export function mergeTimelineQuestions(
  pendingQuestions: ChatQuestion[],
  history: ChatQuestion[],
): ChatQuestion[] {
  const byId = new Map<string, ChatQuestion>();
  for (const question of history) byId.set(question.id, question);
  for (const question of pendingQuestions) {
    if ((byId.get(question.id)?.version ?? 0) <= question.version) byId.set(question.id, question);
  }
  return [...byId.values()].sort((left, right) => compareTimelineOrder(
    { at: finiteTimestamp(left.createdAt), id: left.id },
    { at: finiteTimestamp(right.createdAt), id: right.id },
  ));
}

function finiteTimestamp(value?: string | null): number | null {
  const parsed = parseChatTimestamp(value);
  return Number.isFinite(parsed) ? parsed : null;
}

export function approvalRequestFromHistory(item: ApprovalHistoryItem): ApprovalRequest | null {
  const approvalStatus = (item.approvalStatus || '').toLowerCase();
  const status = approvalStatus === 'approved' || approvalStatus === 'rejected' || approvalStatus === 'expired'
    || approvalStatus === 'pending'
    ? approvalStatus
    : item.state === 'PENDING_CONFIRMATION' ? 'pending' : null;
  // Tasks that never needed approval are not approval cards.
  if (!status) return null;
  return {
    taskId: item.taskId,
    description: item.name || item.taskId,
    status,
    taskState: item.state || null,
    riskLevel: item.riskLevel ?? null,
    runId: item.runId ?? null,
    toolCallId: item.toolCallId ?? null,
    assistantMessageId: item.assistantMessageId ?? null,
    dispatchedTaskId: item.dispatchedTaskId ?? null,
    confirmationStatus: item.confirmationStatus ?? null,
    createdAt: item.createdAt ?? null,
  };
}

/**
 * The pending projection wins while a task can still be acted on. Once history
 * records a terminal state it wins even if the pending poll is one cycle stale.
 */
export function mergeTimelineApprovals(
  pending: ApprovalRequest[],
  history: ApprovalHistoryItem[],
): ApprovalRequest[] {
  const byTask = new Map<string, ApprovalRequest>();
  for (const item of history) {
    const approval = approvalRequestFromHistory(item);
    if (approval) byTask.set(approval.taskId, approval);
  }
  for (const approval of pending) {
    const existing = byTask.get(approval.taskId);
    const status = existing && existing.status !== 'pending' ? existing.status : approval.status;
    byTask.set(approval.taskId, {
      ...existing,
      ...approval,
      description: approval.awaitingDetails && existing?.description
        ? existing.description
        : approval.description || existing?.description || approval.taskId,
      status,
      canConfirm: status === 'pending' ? approval.canConfirm ?? existing?.canConfirm : false,
      taskState: existing?.taskState ?? approval.taskState ?? null,
      riskLevel: approval.riskLevel ?? existing?.riskLevel ?? null,
      sessionId: approval.sessionId ?? existing?.sessionId ?? null,
      runId: approval.runId ?? existing?.runId ?? null,
      toolCallId: approval.toolCallId ?? existing?.toolCallId ?? null,
      assistantMessageId: approval.assistantMessageId ?? existing?.assistantMessageId ?? null,
      dispatchedTaskId: approval.dispatchedTaskId ?? existing?.dispatchedTaskId ?? null,
      confirmationStatus: approval.confirmationStatus ?? existing?.confirmationStatus ?? null,
      awaitingDetails: status === 'pending' ? approval.awaitingDetails : false,
      createdAt: approval.createdAt ?? existing?.createdAt ?? null,
    });
  }
  return [...byTask.values()].sort((left, right) => compareTimelineOrder(
    { at: finiteTimestamp(left.createdAt), id: left.taskId },
    { at: finiteTimestamp(right.createdAt), id: right.taskId },
  ));
}

export function buildChatTimeline(input: {
  messages: AiChatMessage[];
  pendingMessages?: PendingChatMessage[];
  pendingQuestions?: ChatQuestion[];
  questionHistory?: ChatQuestion[];
  approvals?: ApprovalRequest[];
  approvalHistory?: ApprovalHistoryItem[];
}): ChatTimelineEntry[] {
  const orderedMessages = sortChatMessages(input.messages);
  const pending = filterPendingMessages(input.pendingMessages || [], orderedMessages);
  const entries: ChatTimelineEntry[] = [];
  const seenMessages = new Set<number>();
  let latestPersistedAt: number | null = null;
  for (const message of orderedMessages) {
    if (seenMessages.has(message.id)) continue;
    seenMessages.add(message.id);
    const at = finiteTimestamp(message.createdAt);
    if (at != null && (latestPersistedAt == null || at > latestPersistedAt)) {
      latestPersistedAt = at;
    }
    entries.push({
      kind: 'message',
      key: `message:${message.id}`,
      at,
      id: String(message.id),
      message,
    });
  }
  // Pending / send-now turns have not been persisted yet and must NEVER sort above
  // already-persisted server messages regardless of timezone or clock skew.
  let pendingFloor = latestPersistedAt;
  for (const message of pending) {
    if (seenMessages.has(message.id)) continue;
    seenMessages.add(message.id);
    const rawAt = finiteTimestamp(message.createdAt);
    const at = pendingFloor != null
      ? Math.max(rawAt ?? 0, pendingFloor + 1)
      : rawAt;
    if (at != null) pendingFloor = at;
    entries.push({
      kind: 'message',
      key: `message:${message.id}`,
      at,
      id: String(message.id),
      message,
    });
  }
  // Repaired sessions can reference tasks/questions from older forks through their
  // tool trace. Keep those records out of this conversation's timeline; a five-minute
  // grace covers clock rounding between the session row and its first message.
  const firstMessageAt = orderedMessages
    .map(message => finiteTimestamp(message.createdAt))
    .filter((value): value is number => value != null)
    .sort((left, right) => left - right)[0] ?? null;
  const conversationStart = firstMessageAt == null ? null : firstMessageAt - 5 * 60_000;
  const historyIsCurrent = (createdAt?: string | null): boolean => {
    if (conversationStart == null) return true;
    const at = finiteTimestamp(createdAt);
    return at == null || at >= conversationStart;
  };
  const anchoredQuestionIds = new Set(orderedMessages.flatMap(message =>
    message.segments?.flatMap(segment => segment.questionId ? [segment.questionId] : []) ?? []));
  const visibleQuestionHistory = (input.questionHistory || []).filter(question =>
    anchoredQuestionIds.has(question.id) || historyIsCurrent(question.createdAt));
  const visibleApprovalHistory = (input.approvalHistory || []).filter(approval =>
    (approval.assistantMessageId != null && seenMessages.has(approval.assistantMessageId))
    || historyIsCurrent(approval.createdAt));
  for (const question of mergeTimelineQuestions(input.pendingQuestions || [], visibleQuestionHistory)) {
    entries.push({
      kind: 'question',
      key: `question:${question.id}`,
      at: finiteTimestamp(question.createdAt),
      id: question.id,
      question,
    });
  }
  for (const approval of mergeTimelineApprovals(input.approvals || [], visibleApprovalHistory)) {
    entries.push({
      kind: 'approval',
      key: `approval:${approval.taskId}`,
      at: finiteTimestamp(approval.createdAt),
      id: approval.taskId,
      approval,
    });
  }
  return entries
    .map((entry, index) => ({ entry, index }))
    .sort((left, right) => compareTimelineOrder(left.entry, right.entry) || left.index - right.index)
    .map(entry => entry.entry);
}
