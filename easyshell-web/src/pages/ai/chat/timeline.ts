import type { AiChatMessage } from '../../../types';
import type { ChatQuestion } from '../../../api/questions';
import type { ApprovalHistoryItem } from '../../../api/sessionApprovals';
import type { ApprovalRequest, PendingChatMessage } from './types';
import { shellApprovalStatus } from './shellInvocations';

/** Milliseconds for display and client clocks. Ordering also needs the fractional remainder. */
export function parseChatTimestamp(value?: string | null): number {
  if (!value) return Number.NaN;
  const normalized = value.trim().replace(' ', 'T').replace(/(\.\d{3})\d+/, '$1');
  return Date.parse(normalized);
}

// Epoch nanoseconds exceed Number's exact range. Compare the remaining six
// digits separately, and only when two instants share a millisecond.
function subMillisecond(value?: string | null): number {
  const digits = value?.match(/\.\d{3}(\d{1,6})/)?.[1];
  return digits ? Number(digits.padEnd(6, '0')) : 0;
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

type TimelineOrder = { at: number | null; id: string; createdAt?: string | null };

function compareTimelineOrder(left: TimelineOrder, right: TimelineOrder): number {
  // Only cards are sorted here. Undated cards stay at the tail, while the
  // merge skips undated persisted messages at the head of local history.
  if (left.at == null) return right.at == null ? 0 : 1;
  if (right.at == null) return -1;
  return left.at - right.at || subMillisecond(left.createdAt) - subMillisecond(right.createdAt)
    || compareStableId(left.id, right.id);
}

function cardOrder(card: ChatQuestion | ApprovalRequest): TimelineOrder {
  const { createdAt } = card;
  return { at: finiteTimestamp(createdAt), id: 'taskId' in card ? card.taskId : card.id, createdAt };
}

export function sortChatMessages<T extends AiChatMessage>(messages: T[]): T[] {
  return messages
    .map((message, index) => ({ message, index, at: finiteTimestamp(message.createdAt) }))
    .sort((left, right) => {
      // Managed branches can inherit rows with later clocks or larger IDs. Local
      // additions (including a provisional reply) follow the ordered projection.
      const a = left.message.contextOrdinal;
      const b = right.message.contextOrdinal;
      if (a != null || b != null) {
        if (a == null) return 1;
        if (b == null) return -1;
        return a - b || left.index - right.index;
      }
      // Local pages arrive oldest first (NULL dates first). Keep the server's
      // relative order for undated rows, including across prepended pages.
      if (left.at == null) return right.at == null ? left.index - right.index : -1;
      if (right.at == null) return 1;
      return left.at - right.at || subMillisecond(left.message.createdAt) - subMillisecond(right.message.createdAt)
        || left.message.id - right.message.id;
    })
    .map(entry => entry.message);
}

/**
 * Queue-backed steers are reconciled by row ID. Only untracked legacy and
 * dispatched turns use the one-to-one match against new history rows.
 */
export function filterPendingMessages(
  pending: PendingChatMessage[],
  messages: AiChatMessage[],
): PendingChatMessage[] {
  const claimed = new Set<number>();
  // Stable ties preserve submission order; synthetic IDs count down.
  const ordered = [...pending].sort((left, right) => left.submittedAt - right.submittedAt);
  return ordered.filter(item => {
    if (item.trackQueue) return true;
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
  return [...byId.values()].sort((a, b) => compareTimelineOrder(cardOrder(a), cardOrder(b)));
}

function finiteTimestamp(value?: string | null): number | null {
  const parsed = parseChatTimestamp(value);
  return Number.isFinite(parsed) ? parsed : null;
}

export function approvalRequestFromHistory(item: ApprovalHistoryItem): ApprovalRequest | null {
  const status = shellApprovalStatus(item.approvalStatus) ?? (item.state === 'PENDING_CONFIRMATION' ? 'pending' : null);
  // Tasks that never needed approval are not approval cards.
  if (!status) return null;
  return {
    taskId: item.taskId,
    description: item.name || item.taskId,
    source: item.source,
    repairReuseBlock: item.repairReuseBlock,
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
      source: approval.source ?? existing?.source,
      repairReuseBlock: status === 'pending' ? approval.repairReuseBlock : existing?.repairReuseBlock,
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
  return [...byTask.values()].sort((a, b) => compareTimelineOrder(cardOrder(a), cardOrder(b)));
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
  const entries: Extract<ChatTimelineEntry, { kind: 'message' }>[] = [];
  const seenMessages = new Set<number>();
  let latestPersistedAt: number | null = null;
  let firstMessageAt: number | null = null;
  for (const message of orderedMessages) {
    if (seenMessages.has(message.id)) continue;
    seenMessages.add(message.id);
    const at = finiteTimestamp(message.createdAt);
    if (at != null && (firstMessageAt == null || at < firstMessageAt)) firstMessageAt = at;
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
  const cards: (ChatTimelineEntry & TimelineOrder)[] = [];
  for (const question of mergeTimelineQuestions(input.pendingQuestions || [], visibleQuestionHistory)) {
    cards.push({
      kind: 'question',
      key: `question:${question.id}`,
      ...cardOrder(question),
      question,
    });
  }
  for (const approval of mergeTimelineApprovals(input.approvals || [], visibleApprovalHistory)) {
    cards.push({
      kind: 'approval',
      key: `approval:${approval.taskId}`,
      ...cardOrder(approval),
      approval,
    });
  }
  // Merge cards into the message stream without a second timestamp sort that
  // would undo server order or move a pending turn before an undated row.
  if (!cards.length) return entries;
  cards.sort(compareTimelineOrder);
  const merged: ChatTimelineEntry[] = [];
  let next = 0;
  for (const entry of entries) {
    if (entry.at != null && next < cards.length) {
      const order = { at: entry.at, id: entry.id, createdAt: entry.message.createdAt };
      while (next < cards.length && compareTimelineOrder(cards[next], order) < 0) merged.push(cards[next++]);
    }
    merged.push(entry);
  }
  return merged.concat(cards.slice(next));
}
