import { useState, useEffect, useLayoutEffect, useRef, useCallback, useMemo } from 'react';
import { Input, message, theme } from 'antd';
import { useTranslation } from 'react-i18next';
import { visibleError } from '../i18n/visibleError';
import { getChatSessions, getChatMessages, deleteChatSession, updateChatSession, sendChatStream, steerChat, approveExecution, rejectExecution, saveProcessData, decidePlatformOperation } from '../api/ai';
import * as aiApi from '../api/ai';
import * as agentApi from '../api/agent';
import { useChatAccount } from './useChatAccount';
import { useChatModelSelection } from './useChatModelSelection';
export type { ReasoningEffort } from './useChatModelSelection';
import { useChatComposerDraft } from './useChatComposerDraft';
import { newIdempotencyKey } from '../utils/idempotencyKey';
import { markRecentSession } from '../utils/recentSessions';
import { clearChatDrafts, consumeChatDraft, pendingChatDraft, subscribeDraftReceipts } from '../utils/chatDraft';
import { clearDeliveries, deliveryStore, type FollowUpDelivery, type FollowUpMode } from './chatDelivery';
import { hasResourceDirective, splitDraftResources } from '../utils/chatResources';
import { getChatAttachment, MAX_CHAT_ATTACHMENTS, submissionAttachmentIds, uploadChatAttachment, uploadPreview,
  validateChatAttachment, type LibraryUpload, type PendingChatAttachment } from '../api/chatAttachments';
import type { WorkspaceAgentKey } from '../api/agent';
import { useChatTargets } from './useChatTargets';
import { getSessionEpoch, subscribeSessionEpoch } from '../api/request';
import { viewerZone } from '../utils/timeZone';
import { isIncidentReviewFork, matchesSubmissionTarget } from '../api/chatEvidence';
import type { AiChatSession, AiChatMessage, AiChatRequest, AiToolCall, AgentEvent, ExecutionPlan } from '../types';
import type { AiChatCompaction, ApprovalRequest, PendingChatMessage, PlatformOperationRequest, ProcessData, ActiveStreamState, CompletedStreamResult, ChatRecoverySnapshot, ChatRunSnapshot, ChatRunState, TerminalChatReply } from '../pages/ai/chat/types';
import type { AiChatQueueItem } from '../api/ai';
import { CHAT_QUEUE_REFRESH_EVENT } from '../pages/ai/chat/queueSendNow';
import { denied, readStatus, settledRun, verifiedRecovery } from '../pages/ai/chat/chatLifecycle';
import type { RunIssue } from '../pages/ai/chat/types';
import { appendSteerApplied, applySteerAdmitted } from '../pages/ai/chat/steerTimeline';
import { filterPendingMessages, parseChatTimestamp, sortChatMessages } from '../pages/ai/chat/timeline';
import { createLiveReplyStore } from '../pages/ai/chat/liveReplyStore';
import { findTerminalAssistant } from '../pages/ai/chat/terminalReply';
import { parseWorkflowDraftResult, uniqueWorkflowDraftResults } from '../pages/ai/chat/workflowToolResult';
import { THINKING_MARKERS } from '../pages/ai/chat/thinkingMarkers';
import { scheduleChatPresentation } from './chatPresentationScheduler';
import { CHAT_SNAPSHOT_REFRESH_EVENT } from './useChatSnapshot';
import { isShellTool } from '../pages/ai/chat/shellInvocations';

// Client-written processData is presentation only: explicitly project legacy fields.
function legacyProcessData(value: ProcessData): ProcessData {
  return {
    plan: value.plan ?? null,
    thinkingLog: Array.isArray(value.thinkingLog) ? value.thinkingLog : [],
    toolCalls: Array.isArray(value.toolCalls) ? value.toolCalls.map(tc => ({
      toolCallId: tc.toolCallId, toolName: tc.toolName, toolArgs: tc.toolArgs, toolResult: tc.toolResult,
    })) : [],
    reviewResult: value.reviewResult,
  };
}

function historyProcessData(msg: AiChatMessage): ProcessData | null {
  let process: ProcessData | null = null;
  if (msg.processData) {
    try { process = legacyProcessData(JSON.parse(msg.processData)); } catch { /* Ignore invalid legacy display data. */ }
  }
  const toolResults = uniqueWorkflowDraftResults(msg.toolResults);
  if (!process && !toolResults.length) return null;
  return { ...(process || { plan: null, thinkingLog: [], toolCalls: [] }), toolResults };
}

function liveToolResults(calls: AiToolCall[]) {
  return uniqueWorkflowDraftResults(calls.map(call => call.workflowDraftResult));
}

function hasPersistedRunMessage(stream: ActiveStreamState) {
  return !!findTerminalAssistant(stream.messages, stream.sessionId, stream.assistantMessageId);
}

function runStateOf({ sessionId, runId, status, finalized, errorCode }: ChatRunSnapshot): ChatRunState {
  return { sessionId, runId, status, finalized, errorCode };
}

function settledHistory(run: ChatRunSnapshot, history: AiChatMessage[]) {
  if (!settledRun(run) || ['INTERRUPTED', 'UNKNOWN'].includes(run.status)) return false;
  const saved = findTerminalAssistant(history, run.sessionId, run.assistantMessageId);
  return !!saved && (!!saved.content || !!saved.segments?.length || !run.content);
}

function eventBelongsToSession(event: AgentEvent, sessionId: string) {
  return event.type === 'SESSION' || !event.sessionId || event.sessionId === sessionId;
}

function replyText(event: AgentEvent) {
  return event.type === 'CONTENT' || event.type === 'PLAN_SUMMARY' ? event.content || '' : '';
}

function canReplaySnapshot(run: ChatRunSnapshot) {
  if (run.contentTruncated || run.oldestSequence !== 1 || !Array.isArray(run.events)
    || run.events.length !== run.latestSequence) return false;
  let content = '';
  for (const [index, item] of run.events.entries()) {
    if (item?.sequence !== index + 1 || !item.event) return false;
    if (eventBelongsToSession(item.event, run.sessionId)) {
      if (item.event.type === 'STEER_ADMITTED') content = '';
      else content += replyText(item.event);
    }
  }
  return content === run.content;
}

function terminalReplyFromStream(stream: ActiveStreamState, localMessage?: AiChatMessage): TerminalChatReply {
  return { sessionId: stream.sessionId, runId: stream.runId, assistantMessageId: stream.assistantMessageId,
    message: localMessage ?? findTerminalAssistant(stream.messages, stream.sessionId, stream.assistantMessageId) };
}

function projectedSegments({ segments }: ActiveStreamState): AiChatMessage['segments'] {
  if (!segments.some(s => s.kind === 'tool' || s.kind === 'facts')) return undefined;
  return segments.filter(s => s.kind !== 'platformOperation').map(segment => {
    if (segment.kind !== 'tool') return segment;
    const { call, approvalTaskId } = segment;
    return {
      kind: 'tool', toolCallId: call.toolCallId, toolName: call.toolName,
      toolArgs: call.toolArgs, toolResult: call.toolResult,
      questionId: call.questionId, partStatus: call.partStatus, approvalTaskId,
    };
  });
}

/**
 * Optimistic client timestamps must never sort before already-loaded server rows.
 * Persisted LocalDateTime strings carry no timezone offset, so a server in a
 * different timezone (e.g. +09:00 vs browser +08:00) can parse ahead of UTC now.
 */
function nextOptimisticCreatedAt(existing: ReadonlyArray<{ createdAt?: string | null }>): string {
  let latest = Date.now();
  for (const item of existing) {
    const parsed = parseChatTimestamp(item.createdAt);
    if (Number.isFinite(parsed) && parsed >= latest) {
      latest = parsed + 1;
    }
  }
  return new Date(latest).toISOString();
}

const CHAT_HISTORY_PAGE_SIZE = 50;
const COMPACTION_POLL_INTERVAL_MS = 2_000;

/**
 * First persisted row in the timeline's own order. The server's cursor is the
 * oldest item by (createdAt, id), not necessarily the smallest numeric id.
 */
function oldestPersistedMessageId(messages: ReadonlyArray<AiChatMessage>): number | null {
  for (const message of messages) {
    if (Number.isSafeInteger(message.id) && message.id > 0) return message.id;
  }
  return null;
}

function newestHistoryPage(items: AiChatMessage[], hasMore: boolean, cursor?: number | null) {
  const messages = sortChatMessages(items);
  const nextBeforeId = hasMore ? cursor ?? oldestPersistedMessageId(messages) : null;
  return { messages, hasOlderMessages: nextBeforeId != null, nextBeforeId };
}

// Module-level mutable state — survives React navigation (unmount/remount).
// These are intentionally NOT React state.
let activeStream: ActiveStreamState | null = null;
let completedStreamResult: CompletedStreamResult | null = null;
let completedStreamOwner: ActiveStreamState | null = null;
let latestStream: ActiveStreamState | null = null;
const sessionMessageCache = new Map<string, {
  epoch: number;
  messages: AiChatMessage[];
  processDataMap: Record<number, ProcessData>;
  hasOlderMessages: boolean;
  nextBeforeId: number | null;
}>();
function cacheSessionTranscript(
  sessionId: string,
  epoch: number,
  messages: AiChatMessage[],
  processDataMap: Record<number, ProcessData>,
  pagination?: { hasOlderMessages: boolean; nextBeforeId: number | null },
) {
  if (!sessionId || !messages.length) return;
  if (sessionMessageCache.has(sessionId)) sessionMessageCache.delete(sessionId);
  sessionMessageCache.set(sessionId, {
    epoch,
    messages,
    processDataMap,
    hasOlderMessages: pagination?.hasOlderMessages ?? false,
    nextBeforeId: pagination?.nextBeforeId ?? null,
  });
  if (sessionMessageCache.size > 30) {
    const oldest = sessionMessageCache.keys().next().value;
    if (oldest) sessionMessageCache.delete(oldest);
  }
}

/**
 * Rebuilds a transcript from the newest server page plus any older pages already cached
 * for this session. Recovery reads are bounded now, so a resumed stream must not replace
 * an already-expanded history with only its latest page.
 */
function mergeCachedOlderPages(
  sessionId: string,
  epoch: number,
  pageMessages: AiChatMessage[],
  pageHasMore: boolean,
  pageNextBeforeId: number | null,
): { messages: AiChatMessage[]; hasOlderMessages: boolean; nextBeforeId: number | null } {
  const cached = sessionMessageCache.get(sessionId);
  if (!cached || cached.epoch !== epoch || !cached.messages.length) {
    return { messages: pageMessages, hasOlderMessages: pageHasMore, nextBeforeId: pageHasMore ? pageNextBeforeId : null };
  }
  const known = new Set(pageMessages.map(message => message.id));
  const retained = cached.messages.filter(message => !known.has(message.id));
  const messages = retained.length ? sortChatMessages([...retained, ...pageMessages]) : pageMessages;
  let hasOlderMessages = cached.hasOlderMessages;
  const nextBeforeId = hasOlderMessages ? cached.nextBeforeId : null;
  if (hasOlderMessages && nextBeforeId == null) hasOlderMessages = false;
  return { messages, hasOlderMessages, nextBeforeId };
}

/**
 * Reads only the newest persisted page for a completed run. Returns null when the
 * paged/recovery surface is unavailable so callers can use the legacy full read.
 */
async function loadNewestHistoryPage(sessionId: string): Promise<{
  messages: AiChatMessage[];
  hasOlderMessages: boolean;
  nextBeforeId: number | null;
} | null> {
  if ('getChatMessagesPage' in aiApi) {
    try {
      const page = await aiApi.getChatMessagesPage(sessionId, { limit: CHAT_HISTORY_PAGE_SIZE });
      if (denied(page?.code)) throw page;
      if (page?.code === 200 && page.data) {
        return newestHistoryPage(page.data.items || [], !!page.data.hasMore, page.data.nextBeforeId);
      }
    } catch (error) { if (denied(readStatus(error))) throw error; }
  }
  if ('getChatRecovery' in aiApi) {
    try {
      const recovery = await aiApi.getChatRecovery(sessionId, CHAT_HISTORY_PAGE_SIZE);
      if (denied(recovery?.code)) throw recovery;
      if (recovery?.code === 200 && recovery.data?.sessionId === sessionId
        && typeof recovery.data.hasMoreMessages === 'boolean') {
        return newestHistoryPage(recovery.data.messages || [], recovery.data.hasMoreMessages, recovery.data.nextBeforeId);
      }
    } catch (error) { if (denied(readStatus(error))) throw error; }
  }
  return null;
}
const pendingSessionDeletes = new Map<object, { sessionId: string; done: Promise<void> }>();
const deletedSessions = new Set<string>();
const deleteSubscribers = new Set<(sessionId: string) => void>();
const streamSubscribers = new WeakMap<ActiveStreamState, Set<(controlsChanged: boolean) => void>>();
// Reconnect synchronously to the current stream or its terminal publication.
// A route may have changed the singleton between render and subscription.
function resumeStreamView(onLive: (stream: ActiveStreamState) => void, onComplete: (result: CompletedStreamResult) => void) {
  if (activeStream?.isStreaming) onLive(activeStream);
  else if (completedStreamResult) onComplete(completedStreamResult);
}
// A control update in the same frame must not be lost when a later CONTENT
// event only dirties the reply body.
const scheduledStreams = new Map<ActiveStreamState, boolean>();
let cancelStreamFlush: (() => void) | undefined;
function flushStreams() {
  cancelStreamFlush = undefined;
  const pending = [...scheduledStreams];
  scheduledStreams.clear();
  for (const [stream, controlsChanged] of pending) {
    streamSubscribers.get(stream)?.forEach(listener => listener(controlsChanged));
  }
}
function notifyStream(stream: ActiveStreamState, controlsChanged = true) {
  scheduledStreams.set(stream, controlsChanged || scheduledStreams.get(stream) === true);
  if (cancelStreamFlush) return;
  if (import.meta.env.MODE === 'test') { flushStreams(); return; }
  cancelStreamFlush = scheduleChatPresentation(flushStreams);
}
function notifyStreamNow(stream: ActiveStreamState) {
  scheduledStreams.delete(stream);
  if (!scheduledStreams.size) {
    cancelStreamFlush?.();
    cancelStreamFlush = undefined;
  }
  streamSubscribers.get(stream)?.forEach(listener => listener(true));
}
// A snapshot may still carry the request event after a local decision succeeds.
// Keep those acknowledgements on the originating run, outside the reset projection.
interface RunDecisionAcks {
  approvals: Map<string, 'approved' | 'rejected'>;
  platformOperations: Set<string>;
}
const runDecisionAcks = new WeakMap<ActiveStreamState, RunDecisionAcks>();
const platformDecisionsInFlight = new WeakMap<ActiveStreamState, Set<string>>();
const approvalDecisionsInFlight = new WeakMap<ActiveStreamState, Set<string>>();
const EMPTY_DECIDING_APPROVALS: ReadonlySet<string> = new Set();

function upsertPendingApproval(
  existing: ApprovalRequest[],
  incoming: ApprovalRequest,
): ApprovalRequest[] {
  const index = existing.findIndex(item => item.taskId === incoming.taskId);
  if (index < 0) return [...existing, incoming];
  const current = existing[index];
  const status = current.status !== 'pending' ? current.status : incoming.status;
  const merged: ApprovalRequest = {
    ...current,
    ...incoming,
    description: incoming.awaitingDetails && !current.awaitingDetails && current.description
      ? current.description
      : incoming.description || current.description,
    status,
    canConfirm: status === 'pending'
      ? (incoming.canConfirm ?? current.canConfirm)
      : false,
    createdAt: current.createdAt ?? incoming.createdAt,
    sessionId: incoming.sessionId ?? current.sessionId,
    runId: incoming.runId ?? current.runId,
    toolCallId: incoming.toolCallId ?? current.toolCallId,
    awaitingDetails: status === 'pending'
      ? (current.awaitingDetails === false ? false : incoming.awaitingDetails)
      : false,
  };
  if (
    merged.description === current.description
    && merged.status === current.status
    && merged.canConfirm === current.canConfirm
    && merged.sessionId === current.sessionId
    && merged.runId === current.runId
    && merged.toolCallId === current.toolCallId
    && merged.awaitingDetails === current.awaitingDetails
  ) {
    return existing;
  }
  const next = [...existing];
  next[index] = merged;
  return next;
}
function decisionAcksFor(stream: ActiveStreamState) {
  let acks = runDecisionAcks.get(stream);
  if (!acks) {
    acks = { approvals: new Map(), platformOperations: new Set() };
    runDecisionAcks.set(stream, acks);
  }
  return acks;
}

function acknowledgeApproval(stream: ActiveStreamState, taskId: string, decision: 'approved' | 'rejected') {
  decisionAcksFor(stream).approvals.set(taskId, decision);
  stream.pendingApprovals = stream.pendingApprovals.map(a => a.taskId === taskId && a.status === 'pending'
    ? { ...a, status: decision, canConfirm: false, awaitingDetails: false } : a);
  notifyStream(stream);
}
const streamResults = new WeakMap<ActiveStreamState, CompletedStreamResult>();
const stoppingStreams = new WeakSet<ActiveStreamState>();
// The local Stop closes presentation immediately. A view returning to the same
// projection must wait for the same POST before verifying the run, not open SSE.
const stopReceipts = new WeakMap<ChatRunState, Promise<boolean>>();
const unsubmittedHistories = new WeakMap<ActiveStreamState, AiChatMessage[]>();
const pendingRunStops = new WeakMap<ActiveStreamState, () => void>();
const EMPTY_PLATFORM_OPERATIONS: PlatformOperationRequest[] = [];
const EMPTY_PARALLEL_PROGRESS: NonNullable<ActiveStreamState['parallelProgress']> = [];
type TargetSelection = { ids: string[] | null; persistence: 'once' | 'session' };
const defaultTargetSelection = (): TargetSelection => ({ ids: null, persistence: 'once' });
// Per-conversation composer state survives navigation, but never an account change.
const targetSelections = new Map<string | null, TargetSelection>();
const targetSubscribers = new Set<() => void>();
const TARGET_PREFERENCES_KEY = 'easyshell-chat-target-preferences';
let targetAccountId: string | null = null;
function saveTargetPreferences() {
  if (!targetAccountId) return;
  const sessions = [...targetSelections].flatMap(([sessionId, selection]) =>
    sessionId && selection.persistence === 'session'
      ? [{ sessionId, ids: selection.ids, persistence: 'session' }] : []);
  try { sessionStorage.setItem(TARGET_PREFERENCES_KEY, JSON.stringify({ accountId: targetAccountId, sessions })); }
  catch { /* Browser storage can be disabled; the current composer remains usable. */ }
}
const notifyTargets = () => {
  saveTargetPreferences();
  targetSubscribers.forEach(listener => listener());
};
function loadTargetPreferences(accountId: string) {
  if (targetAccountId === accountId) return;
  if (targetAccountId) {
    targetSelections.clear();
    pendingTargetSubmission = null;
    clearDeliveries(targetAccountId);
    clearChatDrafts(targetAccountId);
  }
  targetAccountId = accountId;
  try {
    const stored = JSON.parse(sessionStorage.getItem(TARGET_PREFERENCES_KEY) || 'null');
    if (stored?.accountId === accountId && Array.isArray(stored.sessions)) {
      for (const entry of stored.sessions) {
        if (!entry || typeof entry.sessionId !== 'string' || !entry.sessionId || entry.persistence !== 'session') continue;
        if (entry.ids !== null && (!Array.isArray(entry.ids) || !entry.ids.every((id: unknown) => typeof id === 'string' && id.length > 0))) continue;
        if (!targetSelections.has(entry.sessionId)) targetSelections.set(entry.sessionId, {
          ids: entry.ids === null ? null : [...entry.ids], persistence: 'session',
        });
      }
    }
  } catch { /* Preferences are optional; verification already established the owner. */ }
  notifyTargets();
}
let pendingTargetSubmission: { sessionId: string | null; selection: TargetSelection } | null = null;
function acceptTargetSubmission(sessionId: string, receipt?: aiApi.RecoverableChatRun) {
  const pending = pendingTargetSubmission;
  if (receipt?.reviewFork) {
    if (isIncidentReviewFork(pending?.sessionId, receipt)) pendingTargetSubmission = null;
    return;
  }
  if (!pending || (pending.sessionId && pending.sessionId !== sessionId)) return;
  pendingTargetSubmission = null;
  const current = targetSelections.get(pending.sessionId);
  const selection = pending.sessionId === null ? pending.selection : current;
  const next = selection === pending.selection && selection.persistence === 'once'
    ? { ...selection, ids: null } : selection;
  if (next) {
    targetSelections.set(sessionId, next);
    if (pending.sessionId === null && current === pending.selection) targetSelections.delete(null);
  }
  notifyTargets();
}
subscribeSessionEpoch(() => {
  clearDeliveries();
  clearChatDrafts();
  targetAccountId = null;
  try { sessionStorage.removeItem(TARGET_PREFERENCES_KEY); } catch { /* Storage unavailable. */ }
  targetSelections.clear();
  pendingTargetSubmission = null;
  notifyTargets();
  const previous = activeStream;
  activeStream = null;
  completedStreamResult = null;
  completedStreamOwner = null;
  latestStream = null;
  sessionMessageCache.clear();
  pendingSessionDeletes.clear();
  deletedSessions.clear();
  if (previous) {
    streamSubscribers.delete(previous);
    previous.controller?.abort();
  }
});

export function useAiChat(options?: {
  resourceSession?: {
    sessionId: string | null;
    status: 'loading' | 'legacy' | 'bound' | 'blocked';
    reason?: 'temporary' | 'denied' | 'missing' | 'invalid';
    conversationAvailable: boolean;
  };
}) {
  // Read admission at dispatch time, including from callbacks retained by children.
  const resourceSessionRef = useRef(options?.resourceSession);
  useLayoutEffect(() => {
    resourceSessionRef.current = options?.resourceSession;
  }, [options?.resourceSession]);
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const mountedRef = useRef(false);
  useLayoutEffect(() => {
    mountedRef.current = true;
    return () => { mountedRef.current = false; };
  }, []);

  const [sessions, setSessions] = useState<AiChatSession[]>([]);
  const [currentSessionId, setCurrentSessionId] = useState<string | null>(null);
  const currentSessionIdRef = useRef<string | null>(null);
  const [messages, setMessagesState] = useState<AiChatMessage[]>([]);
  const messagesRef = useRef(messages);
  const [pendingOutgoing, setPendingOutgoingState] = useState<PendingChatMessage[]>([]);
  const pendingOutgoingRef = useRef(pendingOutgoing);
  const pendingOutgoingId = useRef(-1_000_000_000);
  const setPendingOutgoing = useCallback((update: (previous: PendingChatMessage[]) => PendingChatMessage[]) => {
    const next = update(pendingOutgoingRef.current);
    const remaining = next.length ? filterPendingMessages(next, messagesRef.current) : next;
    pendingOutgoingRef.current = remaining;
    setPendingOutgoingState(remaining);
  }, []);
  const setMessages = useCallback((next: AiChatMessage[]) => {
    messagesRef.current = next;
    setMessagesState(next);
    // Retire optimistic rows with the authoritative write, before a later
    // context change can hide the persisted row again.
    if (pendingOutgoingRef.current.length) setPendingOutgoing(previous => previous);
  }, [setPendingOutgoing]);
  const addPendingOutgoing = useCallback((
    content: string,
    pendingState: PendingChatMessage['pendingState'] = 'sending',
    queueItemId?: number,
    trackQueue = false,
  ): PendingChatMessage | null => {
    const sessionId = currentSessionIdRef.current;
    if (!content.trim() || !sessionId) return null;
    const baselineMessageIds = messagesRef.current
      .map(message => message.id)
      .filter(id => id > 0);
    const item: PendingChatMessage = {
      id: pendingOutgoingId.current--,
      sessionId,
      role: 'user',
      content,
      createdAt: nextOptimisticCreatedAt([...messagesRef.current, ...pendingOutgoingRef.current]),
      pendingState,
      trackQueue,
      ...(queueItemId != null ? { queueItemId } : {}),
      afterLiveReply: pendingState === 'queued' || (activeStream?.sessionId === sessionId && activeStream.isStreaming),
      submittedAt: Date.now(),
      baselineMessageIds,
    };
    setPendingOutgoing(previous => [...previous, item]);
    return item;
  }, [setPendingOutgoing]);
  const markPendingOutgoing = useCallback((id: number | undefined,
    patch: { pendingState?: PendingChatMessage['pendingState']; queueItemId?: number; trackQueue?: boolean }) => {
    if (id == null) return;
    setPendingOutgoing(previous => previous.map(item => item.id === id ? { ...item, ...patch } : item));
  }, [setPendingOutgoing]);
  const removePendingOutgoing = useCallback((id: number) => {
    setPendingOutgoing(previous => previous.filter(item => item.id !== id));
  }, [setPendingOutgoing]);
  const reconcileQueue = useCallback((sessionId: string, remaining: Set<number>) => {
    setPendingOutgoing(previous => previous.filter(item => item.sessionId !== sessionId || !item.trackQueue
      || item.queueItemId == null || remaining.has(item.queueItemId)));
  }, [setPendingOutgoing]);
  const clearPendingOutgoing = useCallback(() => setPendingOutgoing(() => []), [setPendingOutgoing]);
  const pendingMessages = useMemo(() => pendingOutgoing.filter(item => item.sessionId === currentSessionId),
    [pendingOutgoing, currentSessionId]);
  const [sessionEpoch, setSessionEpoch] = useState(getSessionEpoch);
  const accountId = useChatAccount(sessionEpoch);
  const targetPreferencesLoaded = !!accountId && accountId === targetAccountId;
  const [draftWorkspace, setDraftWorkspace] = useState<{ accountId: string; id: number } | null>(null);
  const activeWorkspaceClusterId = currentSessionId
    ? sessions.find(session => session.id === currentSessionId)?.workspaceClusterId ?? null
    : draftWorkspace?.accountId === accountId ? draftWorkspace.id : null;
  const { inputValue, inputVersion, inputRevision, getDraft, setInputValue, setTransientInputValue, selectDraft, pinDraft,
    restoreDraft, forgetDraft, isCurrentEditor } = useChatComposerDraft(sessionEpoch, accountId, currentSessionId, options?.resourceSession?.sessionId ?? null);
  const [submissionPending, setSubmissionPending] = useState(false);
  const [submissionCanRetire, setSubmissionCanRetire] = useState(false);
  const [submissionChecking, setSubmissionChecking] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [submittedRun, setSubmittedRun] = useState<{ runId: string; sessionId: string }>();
  const submissionCheck = useRef<AbortController | null>(null);
  const submissionDraft = useRef<{
    generation: number;
    accountId: string | null;
    sessionId: string | null;
    revision?: string;
    settleModel?: (accepted: boolean) => void;
    inputVersion: number | null;
    connector?: { view: number; id: string };
    attachmentKeys: ReadonlySet<string>;
    fileEdits?: aiApi.SubmissionFileEdits;
    hiddenText?: string;
    transient?: boolean;
  } | null>(null);
  const [loading, setLoading] = useState(false);
  const [loadingMessages, setLoadingMessages] = useState(false);
  const [hasOlderMessages, setHasOlderMessages] = useState(false);
  const [loadingOlderMessages, setLoadingOlderMessages] = useState(false);
  const [oldestMessageId, setOldestMessageId] = useState<number | null>(null);
  const [compaction, setCompaction] = useState<AiChatCompaction | null>(null);
  const paginationRef = useRef<{
    sessionId: string | null;
    hasMore: boolean;
    nextBeforeId: number | null;
    loading: boolean;
    request: number;
  }>({ sessionId: null, hasMore: false, nextBeforeId: null, loading: false, request: 0 });
  const setMessagePagination = useCallback((
    sessionId: string | null,
    hasMore: boolean,
    nextBeforeId: number | null,
    history: ReadonlyArray<AiChatMessage>,
  ) => {
    paginationRef.current = {
      sessionId,
      hasMore,
      nextBeforeId,
      loading: false,
      request: paginationRef.current.request + 1,
    };
    setHasOlderMessages(hasMore);
    setLoadingOlderMessages(false);
    setOldestMessageId(oldestPersistedMessageId(history));
  }, []);

  const { provider, model, reasoningEffort, handleProviderChange, setModel, setReasoningEffort,
    settleModel, observeModelRun, clearModelRun } = useChatModelSelection();
  const [enableTools, setEnableTools] = useState(true);
  const [connector, setConnector] = useState<{ view: number; id: string; accountId: string | null }>();
  const [reviewSessions, setReviewSessions] = useState<ReadonlySet<string>>(() => new Set());
  const [executionMode, setExecutionMode] = useState<'PLAN' | 'BUILD'>('BUILD');
  const contextRefreshBlocked = useRef(new Set<string>());
  const [loadingSessions, setLoadingSessions] = useState(true);
  const setActiveWorkspaceClusterId = useCallback((id: number | null) => {
    if (!isCurrentEditor() || !accountId || accountId !== targetAccountId) return;
    setDraftWorkspace(id == null ? null : { accountId, id });
  }, [isCurrentEditor, accountId]);
  const [selectedAgentKey, setSelectedAgentKey] = useState<WorkspaceAgentKey>();
  const [defaultAgentKey, setDefaultAgentKey] = useState<WorkspaceAgentKey>();
  const [agentOptions, setAgentOptions] = useState<Array<{ value: WorkspaceAgentKey; label: string; isDefault: boolean }>>([]);
  const [agentSettingsStatus, setAgentSettingsStatus] = useState<'loading' | 'ready' | 'error'>('loading');
  const agentKey = selectedAgentKey ?? defaultAgentKey;
  const setAgentKey = useCallback((key: WorkspaceAgentKey | undefined) => {
    if (sessionEpoch === getSessionEpoch()) setSelectedAgentKey(key);
  }, [sessionEpoch]);
  const [hoveredMsgId, setHoveredMsgId] = useState<number | null>(null);

  const [, refreshTargets] = useState(0);
  const targetSelection = (targetPreferencesLoaded && targetSelections.get(currentSessionId)) || defaultTargetSelection();
  const selectedTargetIds = targetSelection.ids ?? [];
  const targetSelectionMode: 'default' | 'selected' | 'explicit-empty' = targetSelection.ids === null
    ? 'default' : targetSelection.ids.length ? 'selected' : 'explicit-empty';
  const setSelectedTargetIds = useCallback((value: React.SetStateAction<string[]>) => {
    if (!isCurrentEditor() || !accountId || accountId !== targetAccountId) return;
    const key = currentSessionIdRef.current;
    const previous = targetSelections.get(key) ?? defaultTargetSelection();
    const ids = typeof value === 'function' ? value(previous.ids ?? []) : value;
    targetSelections.set(key, { ...previous, ids: [...ids], persistence: 'session' });
    notifyTargets();
  }, [isCurrentEditor, accountId]);
  const resetTargetSelection = useCallback(() => {
    if (!isCurrentEditor() || !accountId || accountId !== targetAccountId) return;
    const key = currentSessionIdRef.current;
    targetSelections.set(key, { ...(targetSelections.get(key) ?? defaultTargetSelection()), ids: null });
    notifyTargets();
  }, [isCurrentEditor, accountId]);
  const setTargetPersistence = useCallback((persistence: 'once' | 'session') => {
    if (!isCurrentEditor() || !accountId || accountId !== targetAccountId) return;
    const key = currentSessionIdRef.current;
    targetSelections.set(key, { ...(targetSelections.get(key) ?? defaultTargetSelection()), persistence });
    notifyTargets();
  }, [isCurrentEditor, accountId]);
  const { catalog, targetTreeData, loadingTargets, targetsStatus } = useChatTargets(sessionEpoch, accountId);
  const activeWorkspace = activeWorkspaceClusterId == null ? undefined : catalog?.clusters.get(activeWorkspaceClusterId);

  const [liveReplyStore] = useState(createLiveReplyStore);
  const [terminalReply, setTerminalReplyState] = useState<TerminalChatReply>();
  const terminalReplyRef = useRef<TerminalChatReply>(undefined);
  const setTerminalReply = useCallback((reply?: TerminalChatReply) => {
    terminalReplyRef.current = reply;
    setTerminalReplyState(reply);
  }, []);
  const acceptTerminalContext = useCallback((reply: TerminalChatReply, history: AiChatMessage[]) => {
    if (terminalReplyRef.current !== reply || currentSessionIdRef.current !== reply.sessionId) return false;
    if (completedStreamResult?.terminalReply === reply) {
      completedStreamResult = null;
      // A late /messages read must not restore an older context projection.
      completedStreamOwner = null;
    }
    setMessages(history);
    setTerminalReply();
    return true;
  }, [setMessages, setTerminalReply]);
  const [streamingPlan, setStreamingPlan] = useState<ExecutionPlan | null>(null);
  const [streamingStepIndex, setStreamingStepIndex] = useState(-1);
  const [streamingThinkingLog, setStreamingThinkingLog] = useState<string[]>([]);
  const [streamingAgent, setStreamingAgent] = useState('');
  const [streamingStepDescription, setStreamingStepDescription] = useState('');
  const [streamingToolCalls, setStreamingToolCalls] = useState<AiToolCall[]>([]);
  const [streamingHasDelegate, setStreamingHasDelegate] = useState(false);
  const [streamingRunId, setStreamingRunId] = useState<string>();
  const [runState, setRunState] = useState<ChatRunState>();
  const [recovering, setRecovering] = useState(false);
  const [runIssue, setRunIssue] = useState<RunIssue>();
  const withdrawTranscript = useCallback((sessionId: string) => {
    if (mountedRef.current && sessionEpoch === getSessionEpoch() && currentSessionIdRef.current === sessionId) {
      setRunIssue('denied');
    }
  }, [sessionEpoch]);
  const admission = options?.resourceSession;
  const accessWithdrawn = !!currentSessionId && admission?.sessionId === currentSessionId
    && admission.status === 'blocked' && !!admission.reason && admission.reason !== 'temporary';
  const runUnavailable = runIssue === 'denied' || accessWithdrawn;
  const admissionPending = !!admission && (admission.sessionId !== currentSessionId
    || admission.status === 'loading' || admission.status === 'blocked');
  const [verifyingRun, setVerifyingRun] = useState(false);
  const verifyNow = useRef<(() => void) | undefined>(undefined);
  const [readingHistory, setReadingHistory] = useState(false);
  const [isStreaming, setIsStreaming] = useState(false);
  const [pendingApprovals, setPendingApprovals] = useState<ApprovalRequest[]>([]);
  const [pendingPlatformOperations, setPendingPlatformOperations] = useState<PlatformOperationRequest[]>([]);
  const [approvalLoading, setApprovalLoading] = useState(false);
  const [decidingApprovalTaskIds, setDecidingApprovalTaskIds] = useState<ReadonlySet<string>>(EMPTY_DECIDING_APPROVALS);
  const [reviewResult, setReviewResult] = useState<string | undefined>();
  const [parallelProgress, setParallelProgress] = useState<Array<{ group: number; completed: number; total: number }>>([]);
  const [processDataMap, setProcessDataMap] = useState<Record<number, ProcessData>>({});
  const processDataMapRef = useRef<Record<number, ProcessData>>({});
  useEffect(() => { processDataMapRef.current = processDataMap; }, [processDataMap]);
  const abortRef = useRef<AbortController | null>(null);
  const viewVersionRef = useRef(0);
  const historyRequestRef = useRef(0);
  const titleTimers = useRef<number[]>([]);
  const clearTitleRefresh = useCallback(() => {
    titleTimers.current.forEach(timer => window.clearTimeout(timer));
    titleTimers.current = [];
  }, []);
  const attachedStreamRef = useRef<ActiveStreamState | null>(null);
  const [attachments, setAttachments] = useState<PendingChatAttachment[]>([]);
  const attachmentsRef = useRef(attachments);
  const attachmentGenerationRef = useRef(0);
  const deliveryFlight = useRef<{ generation: number; key: string } | null>(null);
  const [{ generation: deliveryGeneration, pending: deliveryPending }, setDeliveryState] =
    useState<{ generation: number; pending?: string }>({ generation: 0 });
  const attachmentControllersRef = useRef(new Map<string, AbortController>());
  const updateAttachments = useCallback((next: PendingChatAttachment[]) => {
    attachmentsRef.current = next;
    setAttachments(next);
  }, []);
  const clearAttachments = useCallback(() => {
    attachmentGenerationRef.current++;
    deliveryFlight.current = null;
    setDeliveryState({ generation: attachmentGenerationRef.current });
    attachmentControllersRef.current.forEach(controller => controller.abort());
    attachmentControllersRef.current.clear();
    updateAttachments([]);
  }, [updateAttachments]);
  useLayoutEffect(() => {
    const listener = () => refreshTargets(value => value + 1);
    targetSubscribers.add(listener);
    if (accountId && sessionEpoch === getSessionEpoch()) {
      if (targetAccountId && targetAccountId !== accountId) {
        // A replacement verified identity can arrive before a route remount.
        clearAttachments();
        submissionDraft.current = null;
        clearModelRun();
      }
      loadTargetPreferences(accountId);
    }
    return () => { targetSubscribers.delete(listener); };
  }, [sessionEpoch, accountId, clearAttachments, clearModelRun]);
  const consumeSubmissionDraft = useCallback(() => {
    const draft = submissionDraft.current;
    submissionDraft.current = null;
    if (draft?.accountId && draft.revision) consumeChatDraft(draft.accountId, draft.sessionId, draft.revision);
    if (!draft || draft.generation !== attachmentGenerationRef.current || !mountedRef.current) return;
    if (draft.connector) setConnector(current => current === draft.connector ? undefined : current);
    if (!draft.revision && draft.inputVersion === getDraft().version && getDraft().value) setInputValue('');
    if (draft.attachmentKeys.size) updateAttachments(attachmentsRef.current.filter(item => !draft.attachmentKeys.has(item.key)));
  }, [getDraft, setInputValue, updateAttachments]);
  const releaseSubmissionDraft = useCallback(() => {
    const draft = submissionDraft.current;
    submissionDraft.current = null;
    pendingTargetSubmission = null;
    if (!mountedRef.current || draft?.generation !== attachmentGenerationRef.current) return;
    if (draft.hiddenText && draft.inputVersion === getDraft().version && restoreDraft(draft.hiddenText, draft.transient)) return;
    if (draft.connector) {
      // A replacement draft must not inherit consent from a rejected submission.
      setConnector(current => current === draft.connector ? undefined : current);
    }
  }, [getDraft, restoreDraft]);
  const handleRemoveAttachment = useCallback((key: string) => {
    const file = attachmentsRef.current.find(item => item.key === key);
    if (!file) return;
    attachmentControllersRef.current.get(key)?.abort();
    attachmentControllersRef.current.delete(key);
    const draft = getDraft();
    const pending = submissionDraft.current;
    // Editing files must not persist the blank placeholder over hidden direct text.
    if (pending?.fileEdits && pending.attachmentKeys.has(key)) {
      for (const id of submissionAttachmentIds([file])) pending.fileEdits.removed.add(id);
      pending.fileEdits.persist?.();
    } else if (draft.revision) setInputValue(draft.value);
    updateAttachments(attachmentsRef.current.filter(item => item.key !== key));
  }, [getDraft, setInputValue, updateAttachments]);
  const attachmentViewVersion = viewVersionRef.current;
  const canAttach = useCallback(() => {
    if (!mountedRef.current || sessionEpoch !== getSessionEpoch() || loading
      || attachmentViewVersion !== viewVersionRef.current || activeStream
      || currentSessionIdRef.current !== currentSessionId || submitting || submissionPending || submissionChecking
      || splitDraftResources(getDraft().value).hasReference) return false;
    const resource = resourceSessionRef.current;
    return !resource || (resource.sessionId === currentSessionIdRef.current && resource.status !== 'loading'
      && resource.status !== 'blocked' && (resource.status !== 'bound' || resource.conversationAvailable));
  }, [sessionEpoch, loading, currentSessionId, attachmentViewVersion, submitting, submissionPending, submissionChecking, getDraft]);
  const handleReuseAttachments = useCallback((files: LibraryUpload[]) => {
    if (!canAttach() || !files.length) return;
    const pending = attachmentsRef.current;
    const used = new Set(pending.map(item => item.attachment?.id));
    if (pending.length + files.length > MAX_CHAT_ATTACHMENTS || files.some(file => used.has(file.id))
      || new Set(files.map(file => file.id)).size !== files.length) return;
    if (getDraft().revision) setInputValue(getDraft().value);
    updateAttachments([...pending, ...files.map(file => ({
      key: newIdempotencyKey(), name: file.name, status: 'ready' as const, attachment: uploadPreview(file), reused: true,
    }))]);
  }, [canAttach, getDraft, setInputValue, updateAttachments]);
  const handleAddAttachments = useCallback((files: File[]) => {
    if (!canAttach()) return;
    const generation = attachmentGenerationRef.current;
    const epoch = getSessionEpoch();
    for (const file of files) {
      if (attachmentsRef.current.length >= MAX_CHAT_ATTACHMENTS) {
        message.warning(t('chat.attachments.tooMany'));
        break;
      }
      if (getDraft().revision) setInputValue(getDraft().value);
      const key = newIdempotencyKey();
      const error = validateChatAttachment(file);
      const item: PendingChatAttachment = { key, name: file.name, status: error ? 'failed' : 'uploading', error };
      updateAttachments([...attachmentsRef.current, item]);
      if (error) continue;
      const controller = new AbortController();
      attachmentControllersRef.current.set(key, controller);
      const valid = () => mountedRef.current && epoch === getSessionEpoch()
        && generation === attachmentGenerationRef.current && !controller.signal.aborted
        && attachmentsRef.current.some(entry => entry.key === key);
      void uploadChatAttachment(file, currentSessionId || undefined, controller.signal).then(response => {
        if (!valid()) return;
        if (response.code !== 200 || !response.data?.id || !['TEXT_EXTRACTED', 'IMAGE_READY'].includes(response.data.parseStatus)) throw new Error('Upload failed');
        updateAttachments(attachmentsRef.current.map(entry => entry.key === key
          ? { ...entry, status: 'ready', attachment: response.data } : entry));
      }).catch(() => {
        if (valid()) updateAttachments(attachmentsRef.current.map(entry => entry.key === key
          ? { ...entry, status: 'failed', error: 'uploadFailed' } : entry));
      }).finally(() => { attachmentControllersRef.current.delete(key); });
    }
  }, [canAttach, currentSessionId, getDraft, setInputValue, t, updateAttachments]);
  useEffect(() => {
    const controllers = attachmentControllersRef.current;
    return () => {
      controllers.forEach(controller => controller.abort());
      controllers.clear();
    };
  }, []);
  const unsubscribeStreamRef = useRef<(() => void) | null>(null);
  const sessionsRequestRef = useRef(0);
  const recoverRunRef = useRef<(run: ChatRunSnapshot, messages: AiChatMessage[]) => void>(() => {});
  const detachStream = useCallback(() => {
    unsubscribeStreamRef.current?.();
    unsubscribeStreamRef.current = null;
    attachedStreamRef.current = null;
  }, []);

  useLayoutEffect(() => {
    // Retire the cache only after the parent commits removal of the busy row.
    // Notifying an external-store reader earlier can synchronously blank it
    // before React commits the terminal messages.
    if (!loading && !attachedStreamRef.current) liveReplyStore.publish('', []);
  }, [loading, liveReplyStore]);

  // Refs to capture current streaming state inside callbacks (closures capture stale state)
  const streamingPlanRef = useRef<ExecutionPlan | null>(null);
  const streamingThinkingLogRef = useRef<string[]>([]);
  const streamingToolCallsRef = useRef<AiToolCall[]>([]);

  const inputRef = useRef<React.ComponentRef<typeof Input.TextArea>>(null);
  // Only intentional view changes reset scrolling, not send/stop or draft association.
  const [chatView, setChatView] = useState(0);
  const stopReceipt = runState && stopReceipts.get(runState);
  useEffect(() => {
    if (!stopReceipt || !runState || runState.sessionId !== currentSessionId || runUnavailable || !('getChatRun' in aiApi)) return;
    const controller = new AbortController();
    const version = viewVersionRef.current;
    const current = () => !controller.signal.aborted && mountedRef.current && sessionEpoch === getSessionEpoch()
      && currentSessionIdRef.current === runState.sessionId && version === viewVersionRef.current;
    let timer: number | undefined;
    let delay = 250;
    let checking = false;
    const verify = async (accepted: boolean) => {
      if (!current() || checking) return;
      checking = true;
      window.clearTimeout(timer);
      try {
        const response = await aiApi.getChatRun(runState.runId, controller.signal);
        if (!current()) return;
        if (denied(response.code)) {
          setRunIssue('denied');
          return;
        }
        const snapshot = response.data;
        if (response.code === 200 && snapshot?.sessionId === runState.sessionId && snapshot.runId === runState.runId
          && (settledRun(snapshot) || (!accepted && snapshot.status === 'RUNNING'))) {
          // A failed stop can return to a verified live run. A successful stop
          // keeps checking status only until the server finalizer settles.
          const state = runStateOf(snapshot);
          observeModelRun(state);
          if (completedStreamResult?.runState === runState) completedStreamResult.runState = state;
          setRunIssue(undefined);
          setRunState(state);
          if (snapshot.status === 'RUNNING') {
            const history = completedStreamOwner?.runId === snapshot.runId ? completedStreamOwner.messages : messagesRef.current;
            recoverRunRef.current(snapshot, history);
          } else {
            const reply = terminalReplyRef.current;
            if (reply?.sessionId === snapshot.sessionId && reply.runId === snapshot.runId && snapshot.assistantMessageId != null) {
              const identified = { ...reply, assistantMessageId: snapshot.assistantMessageId };
              if (completedStreamResult?.terminalReply === reply) completedStreamResult.terminalReply = identified;
              setTerminalReply(identified);
            }
          }
          return;
        }
        setRunIssue(response.code === 200 && snapshot?.sessionId === runState.sessionId && snapshot.runId === runState.runId
          ? undefined : 'temporary');
      } catch (error) {
        if (!current()) return;
        if (denied(readStatus(error))) { setRunIssue('denied'); return; }
        setRunIssue('temporary');
      } finally {
        checking = false;
      }
      if (current()) {
        timer = window.setTimeout(() => void verify(accepted), delay);
        delay = Math.min(delay * 2, 5000);
      }
    };
    void stopReceipt.then(accepted => {
      if (!current()) return;
      verifyNow.current = () => void verify(accepted);
      void verify(accepted);
    });
    return () => { controller.abort(); window.clearTimeout(timer); verifyNow.current = undefined; };
  }, [stopReceipt, runState, currentSessionId, sessionEpoch, chatView, runUnavailable, setTerminalReply, observeModelRun]);
  // A verified handoff can precede the catalog refresh for a new review.
  const rememberReviewSession = useCallback((id: string) => {
    if (sessionEpoch !== getSessionEpoch()) return;
    setReviewSessions(previous => previous.has(id) ? previous : new Set(previous).add(id));
  }, [sessionEpoch]);
  const session = sessions.find(item => item.id === currentSessionId);
  const [recoveryLinks, setRecoveryLinks] = useState<{
    sessionId: string; epoch: number; opsSession?: AiChatSession['opsSession']; securityInvestigation?: boolean; findingGeneration?: boolean;
  }>();
  const recoveredLinks = recoveryLinks?.epoch === sessionEpoch && recoveryLinks.sessionId === currentSessionId
    ? recoveryLinks : undefined;
  const opsSession = recoveredLinks?.opsSession ?? session?.opsSession;
  const securityInvestigation = recoveredLinks?.securityInvestigation || session?.securityInvestigation;
  const findingGeneration = recoveredLinks?.findingGeneration || session?.findingGeneration;
  const connectorAllowed = enableTools && executionMode === 'BUILD' && !opsSession
    && (!currentSessionId || (!!session && !session.reviewOnly && !securityInvestigation && !findingGeneration
      && !session.parentSessionId && !reviewSessions.has(currentSessionId)));
  const activeConnector = connector?.view === chatView && connector.accountId === accountId && connectorAllowed ? connector : undefined;
  const connectorRef = useRef({ chatView, activeConnector });
  useLayoutEffect(() => { connectorRef.current = { chatView, activeConnector }; });
  if (connector && !activeConnector) setConnector(undefined);
  const setConnectorId = useCallback((id?: string) => {
    if (!isCurrentEditor() || connectorRef.current.chatView !== chatView) return;
    if (id && (!connectorAllowed || submitting || submissionPending || submissionChecking || isStreaming
      || attachmentsRef.current.length)) return;
    const next = id ? { view: chatView, id, accountId } : undefined;
    connectorRef.current = { chatView, activeConnector: next };
    setConnector(next);
  }, [chatView, connectorAllowed, accountId, isCurrentEditor, submitting, submissionPending, submissionChecking, isStreaming]);
  const consumeConnector = useCallback(() => {
    setConnector(current => current === connector ? undefined : current);
  }, [connector]);

  useEffect(() => { streamingPlanRef.current = streamingPlan; }, [streamingPlan]);
  useEffect(() => { streamingThinkingLogRef.current = streamingThinkingLog; }, [streamingThinkingLog]);
  useEffect(() => { streamingToolCallsRef.current = streamingToolCalls; }, [streamingToolCalls]);
  useEffect(() => { currentSessionIdRef.current = currentSessionId; }, [currentSessionId]);

  const attachToActiveStream = useCallback(() => {
    if (!activeStream) return;
    detachStream();
    const stream = activeStream;
    const epoch = getSessionEpoch();
    const version = viewVersionRef.current;
    attachedStreamRef.current = stream;
    const syncControls = () => {
      setRunState(stream.runState);
      setRecovering(!!stream.recovering);
      setRunIssue(undefined);
      setStreamingPlan(stream.plan);
      setStreamingStepIndex(stream.stepIndex);
      setStreamingThinkingLog(stream.thinkingLog);
      setStreamingAgent(stream.agent);
      setStreamingStepDescription(stream.stepDescription);
      setStreamingToolCalls(stream.toolCalls);
      setStreamingHasDelegate(stream.segments.some(segment => segment.kind === 'tool' && segment.call.toolName === 'delegateTask'));
      setPendingApprovals(stream.pendingApprovals);
      setPendingPlatformOperations(stream.pendingPlatformOperations ?? EMPTY_PLATFORM_OPERATIONS);
      setReviewResult(stream.reviewResult);
      setParallelProgress(stream.parallelProgress ?? EMPTY_PARALLEL_PROGRESS);
    };
    syncControls();
    const inFlightApprovals = approvalDecisionsInFlight.get(stream);
    setDecidingApprovalTaskIds(inFlightApprovals?.size ? new Set(inFlightApprovals) : EMPTY_DECIDING_APPROVALS);
    if (platformDecisionsInFlight.get(stream)?.size || inFlightApprovals?.size) setApprovalLoading(true);
    setStreamingRunId(stream.runId);
    setIsStreaming(true);
    setLoading(true);
    if (stream.messages.length > 0) {
      setMessages([...stream.messages]);
    }
    abortRef.current = stream.controller;
    liveReplyStore.publish(stream.content, stream.segments, stream.reasoningActive);
    const listener = (controlsChanged: boolean) => {
      if (!mountedRef.current || epoch !== getSessionEpoch() || activeStream !== stream || attachedStreamRef.current !== stream) return;
      // Stop bumps the command/view fence before notifying this still-attached
      // run's terminal result. A real view change always detaches first.
      if (!stream.isStreaming) {
        setRunState(stream.runState);
        setRecovering(false);
        setRunIssue(stream.runIssue);
        const result = streamResults.get(stream);
        if (result) {
          setMessages([...result.messages]);
          setProcessDataMap(prev => ({ ...prev, ...result.processDataMap }));
          setTerminalReply(result.terminalReply);
        }
        setLoading(false);
        setIsStreaming(false);
        setStreamingPlan(null);
        setStreamingThinkingLog([]);
        setStreamingToolCalls([]);
        setStreamingHasDelegate(false);
        setStreamingRunId(undefined);
        setPendingApprovals([]);
        setPendingPlatformOperations(EMPTY_PLATFORM_OPERATIONS);
        setApprovalLoading(false);
        setDecidingApprovalTaskIds(EMPTY_DECIDING_APPROVALS);
        detachStream();
        return;
      }
      if (version !== viewVersionRef.current) return;
      if (controlsChanged) {
        if (stream.sessionId && currentSessionIdRef.current !== stream.sessionId) {
          currentSessionIdRef.current = stream.sessionId;
          setCurrentSessionId(stream.sessionId);
        }
        syncControls();
      }
      liveReplyStore.publish(stream.content, stream.segments, stream.reasoningActive);
    };
    let subscribers = streamSubscribers.get(stream);
    if (!subscribers) {
      subscribers = new Set();
      streamSubscribers.set(stream, subscribers);
    }
    subscribers.add(listener);
    unsubscribeStreamRef.current = () => subscribers.delete(listener);
  }, [detachStream, liveReplyStore, setMessages, setTerminalReply]);

  useEffect(() => {
    return subscribeSessionEpoch(() => {
      clearTitleRefresh();
      setRunState(undefined);
      setRunIssue(undefined);
      setRecovering(false);
      setReadingHistory(false);
      clearAttachments();
      viewVersionRef.current++;
      setChatView(view => view + 1);
      setReviewSessions(new Set());
      setRecoveryLinks(undefined);
      detachStream();
      sessionsRequestRef.current++;
      setLoadingSessions(true);
      setSessionEpoch(getSessionEpoch());
      contextRefreshBlocked.current.clear();
      setSelectedAgentKey(undefined);
      setExecutionMode('BUILD');
      setDefaultAgentKey(undefined);
      setAgentOptions([]);
      setAgentSettingsStatus('loading');
      abortRef.current = null;
      currentSessionIdRef.current = null;
      setCurrentSessionId(null);
      setMessages([]);
      setMessagePagination(null, false, null, []);
      setCompaction(null);
      setTerminalReply();
      clearPendingOutgoing();
      submissionCheck.current?.abort();
      submissionCheck.current = null;
      submissionDraft.current = null;
      clearModelRun();
      setSubmissionPending(false);
      setSubmissionCanRetire(false);
      setSubmissionChecking(false);
      setSubmitting(false);
      setSubmittedRun(undefined);
      setSessions([]);
      setProcessDataMap({});
      setHoveredMsgId(null);
      setStreamingHasDelegate(false);
      setStreamingPlan(null);
      setStreamingStepIndex(-1);
      setStreamingThinkingLog([]);
      setStreamingAgent('');
      setStreamingStepDescription('');
      setStreamingToolCalls([]);
      setPendingApprovals([]);
      setStreamingRunId(undefined);
      setPendingPlatformOperations(EMPTY_PLATFORM_OPERATIONS);
      setReviewResult(undefined);
      setParallelProgress([]);
      setDraftWorkspace(null);
      setLoading(false);
      setIsStreaming(false);
      setApprovalLoading(false);
    });
  }, [clearAttachments, clearModelRun, clearPendingOutgoing, clearTitleRefresh, detachStream, setMessages,
    setMessagePagination, setTerminalReply]);

  const releaseView = useCallback(() => {
    clearTitleRefresh();
    submissionCheck.current?.abort();
    submissionCheck.current = null;
    viewVersionRef.current++;
    detachStream();
  }, [clearTitleRefresh, detachStream]);

  useEffect(() => {
    const restoreSession = (id: string) => {
      currentSessionIdRef.current = id;
      setCurrentSessionId(id);
      const cached = sessionMessageCache.get(id);
      if (cached?.epoch === getSessionEpoch()) {
        setMessagePagination(id, cached.hasOlderMessages, cached.nextBeforeId, cached.messages);
      }
    };
    resumeStreamView(stream => {
      restoreSession(stream.sessionId);
      attachToActiveStream();
    }, result => {
      restoreSession(result.sessionId);
      setRunState(result.runState);
      setMessages(result.messages);
      setTerminalReply(result.terminalReply);
      setProcessDataMap(prev => ({ ...prev, ...result.processDataMap }));
    });
    return releaseView;
  }, [attachToActiveStream, releaseView, setMessagePagination, setMessages, setTerminalReply]);

  const loadSessions = useCallback(() => {
    const epoch = getSessionEpoch();
    const request = ++sessionsRequestRef.current;
    const valid = () => mountedRef.current && epoch === getSessionEpoch() && request === sessionsRequestRef.current;
    return getChatSessions().then(res => {
      if (valid() && res.code === 200) {
        setSessions((res.data || []).filter(session => !deletedSessions.has(session.id)));
      }
    }).catch(() => { /* Preserve the previous list on a failed refresh. */ }).finally(() => {
      if (valid()) setLoadingSessions(false);
    });
  }, []);

  useEffect(() => {
    if (sessionEpoch === getSessionEpoch()) void loadSessions();
  }, [loadSessions, sessionEpoch]);

  useEffect(() => {
    let cancelled = false;
    const epoch = getSessionEpoch();
    const valid = () => !cancelled && epoch === getSessionEpoch();
    const load = async () => {
      try {
        if (!('getAgentDefaults' in agentApi)) throw new Error('Agent defaults unavailable');
        const res = await agentApi.getAgentDefaults();
        if (!valid()) return;
        const settings = res.data;
        const keys: WorkspaceAgentKey[] = ['expert', 'operations', 'security'];
        if (res.code !== 200 || !settings || !keys.includes(settings.defaultAgentKey)
          || !Array.isArray(settings.slots) || settings.slots.length !== keys.length
          || keys.some(key => settings.slots.filter(slot => slot.key === key && slot.canBePrimary
            && typeof slot.displayName === 'string' && slot.displayName.trim()).length !== 1)) {
          throw new Error('Invalid agent defaults');
        }
        setDefaultAgentKey(settings.defaultAgentKey);
        setAgentOptions(keys.map(key => ({
          value: key, label: settings.slots.find(slot => slot.key === key)!.displayName,
          isDefault: key === settings.defaultAgentKey,
        })));
        setAgentSettingsStatus('ready');
      } catch {
        if (valid()) setAgentSettingsStatus('error');
      }
    };
    void load();
    return () => { cancelled = true; };
  }, [sessionEpoch]);

  const loadMessages = useCallback(async (
    sessionId: string,
    preservedReply?: TerminalChatReply,
    preserveOlder = false,
    snapshot?: ChatRecoverySnapshot,
  ) => {
    const epoch = getSessionEpoch();
    const version = viewVersionRef.current;
    const request = ++historyRequestRef.current;
    const isCurrentView = () => mountedRef.current && epoch === getSessionEpoch() && version === viewVersionRef.current
      && request === historyRequestRef.current && !deletedSessions.has(sessionId);
    setReadingHistory(true);
    try {
      let msgs: AiChatMessage[] | null = null;
      let pageHasMore = false;
      let pageNextBeforeId: number | null = null;
      let run: aiApi.RecoverableChatRun | null = null;
      // Prefer the recovery read: it carries the live run plus only the newest page.
      if ('getChatRecovery' in aiApi) {
        try {
          const recovery = snapshot ? { code: 200, data: snapshot } : await aiApi.getChatRecovery(sessionId, CHAT_HISTORY_PAGE_SIZE);
          if (!isCurrentView()) return false;
          if (recovery?.code === 200 && verifiedRecovery(sessionId, recovery.data)) {
            const items = recovery.data.messages || [];
            const history = newestHistoryPage(items, recovery.data.hasMoreMessages ?? (items.length >= CHAT_HISTORY_PAGE_SIZE),
              recovery.data.nextBeforeId);
            msgs = history.messages;
            pageHasMore = history.hasOlderMessages;
            pageNextBeforeId = history.nextBeforeId;
            run = recovery.data.run?.sessionId === sessionId ? recovery.data.run : null;
            if (run) observeModelRun(run);
            setRecoveryLinks({ sessionId, epoch, opsSession: recovery.data.opsSession,
              securityInvestigation: recovery.data.securityInvestigation, findingGeneration: recovery.data.findingGeneration });
            setRunState(run ? runStateOf(run) : undefined);
            setRunIssue(undefined);
          } else if (denied(recovery?.code)) {
            setRunIssue('denied');
            return false;
          }
        } catch (error) {
          if (!isCurrentView()) return false;
          if (denied(readStatus(error))) { setRunIssue('denied'); return false; }
        }
        if (!isCurrentView()) return false;
        if (msgs == null) setRunIssue('unverified');
      }
      // No recovery facts: request only the newest page when the paged endpoint exists.
      if (msgs == null && 'getChatMessagesPage' in aiApi) {
        try {
          const page = await aiApi.getChatMessagesPage(sessionId, { limit: CHAT_HISTORY_PAGE_SIZE });
          if (!isCurrentView()) return false;
          if (denied(page?.code)) { setRunIssue('denied'); return false; }
          if (page?.code === 200 && page.data) {
            const history = newestHistoryPage(page.data.items || [], !!page.data.hasMore, page.data.nextBeforeId);
            msgs = history.messages;
            pageHasMore = history.hasOlderMessages;
            pageNextBeforeId = history.nextBeforeId;
          }
        } catch (error) {
          if (!isCurrentView()) return false;
          if (denied(readStatus(error))) { setRunIssue('denied'); return false; }
        }
        if (!isCurrentView()) return false;
      }
      // Legacy surface: /messages remains a full compatible read.
      if (msgs == null) {
        const res = await getChatMessages(sessionId);
        if (!isCurrentView()) return false;
        if (denied(res?.code)) { setRunIssue('denied'); return false; }
        if (res?.code !== 200) throw new Error('Messages unavailable');
        msgs = sortChatMessages(res.data || []);
        pageHasMore = false;
        pageNextBeforeId = null;
      }
      if (!isCurrentView()) return false;
      if (pageHasMore && pageNextBeforeId == null) pageHasMore = false;
      // Re-selecting a cached conversation keeps its already-loaded older pages.
      // The latest page is still authoritative for new rows, run state and cursor.
      const mergedHistory = preserveOlder && msgs.length
        ? mergeCachedOlderPages(sessionId, epoch, msgs, pageHasMore, pageNextBeforeId)
        : { messages: msgs, hasOlderMessages: pageHasMore,
            nextBeforeId: pageHasMore ? pageNextBeforeId : null };
      const history = mergedHistory.messages;
      const hasOlderMessages = mergedHistory.hasOlderMessages;
      const nextBeforeId = mergedHistory.nextBeforeId;
      const pagination = {
        hasOlderMessages,
        nextBeforeId: hasOlderMessages ? nextBeforeId : null,
      };
      const sameTerminal = preservedReply && terminalReplyRef.current === preservedReply
        && (!run || run.runId === preservedReply.runId);
      const draft = sameTerminal ? preservedReply.message : undefined;
      const exact = draft && findTerminalAssistant(history, sessionId,
        preservedReply?.assistantMessageId ?? run?.assistantMessageId);
      setMessages(draft && !exact ? [...history, draft] : history);
      setMessagePagination(sessionId, pagination.hasOlderMessages, pagination.nextBeforeId, history);
      contextRefreshBlocked.current.delete(sessionId);
      const newProcessDataMap: Record<number, ProcessData> = {};
      for (const msg of history) {
        if (msg.role === 'assistant' && msg.sessionId === sessionId) {
          const parsed = historyProcessData(msg);
          if (parsed) newProcessDataMap[msg.id] = parsed;
        }
      }
      if (history.length) cacheSessionTranscript(sessionId, epoch, history, newProcessDataMap, pagination);
      else sessionMessageCache.delete(sessionId);
      setProcessDataMap(prev => ({ ...prev, ...newProcessDataMap }));
      if (run?.status === 'FAILED' && settledRun(run) && findTerminalAssistant(history, sessionId, run.assistantMessageId)) return true;
      if (run && settledHistory(run, history)) {
        if (preservedReply && terminalReplyRef.current === preservedReply) setTerminalReply();
        return true;
      }
      if (sameTerminal && (!run || (run.finalized !== false && !['RUNNING', 'STOPPING'].includes(run.status)))) return true;
      if (run && !['INTERRUPTED', 'UNKNOWN'].includes(run.status)) {
        // Attaching the recovered run advances the view version, so this read's
        // finally block no longer owns the history loading state.
        setLoadingMessages(false);
        setReadingHistory(false);
        recoverRunRef.current(run, history);
      } else if (run && ['INTERRUPTED', 'UNKNOWN'].includes(run.status)) {
        if (run.content && !findTerminalAssistant(history, sessionId, run.assistantMessageId)) {
          const interrupted: AiChatMessage = { id: run.assistantMessageId ?? -1, sessionId, role: 'assistant',
            content: run.content, createdAt: nextOptimisticCreatedAt(history) };
          setMessages([...history, interrupted]);
          setTerminalReply({ sessionId, runId: run.runId, assistantMessageId: run.assistantMessageId, message: interrupted });
        }
      }
      return true;
    } catch (error) {
      if (isCurrentView()) {
        if (denied(readStatus(error))) setRunIssue('denied');
        else message.error(t('chat.loadMessagesFailed'));
      }
      return false;
    } finally {
      if (isCurrentView()) {
        setLoadingMessages(false);
        setReadingHistory(false);
      }
    }
  }, [setMessagePagination, setMessages, setTerminalReply, observeModelRun, t]);

  /**
   * Prepends one older page. The visible page is read again after the request so
   * streamed rows appended meanwhile are never replaced by a stale snapshot.
   */
  const loadOlderMessages = useCallback(async (sessionId?: string) => {
    const target = sessionId || currentSessionIdRef.current;
    if (!target || !mountedRef.current || currentSessionIdRef.current !== target) return false;
    const state = paginationRef.current;
    const cursor = state.nextBeforeId;
    if (state.sessionId !== target || state.loading || !state.hasMore || cursor == null) return false;
    const epoch = getSessionEpoch();
    const request = state.request + 1;
    paginationRef.current = { ...state, loading: true, request };
    setLoadingOlderMessages(true);
    let items: AiChatMessage[] = [];
    let serverHasMore = false;
    let serverNextBeforeId: number | null = null;
    try {
      let pageLoaded = false;
      if ('getChatMessagesPage' in aiApi) {
        try {
          const page = await aiApi.getChatMessagesPage(target, { beforeId: cursor, limit: CHAT_HISTORY_PAGE_SIZE });
          if (denied(page?.code)) throw page;
          if (page?.code === 200 && page.data) {
            items = page.data.items || [];
            serverHasMore = !!page.data.hasMore;
            serverNextBeforeId = page.data.nextBeforeId ?? null;
            pageLoaded = true;
          }
        } catch (error) {
          if (denied(readStatus(error))) throw error;
          // Older server: fall back to the compatible full read.
        }
      }
      if (!pageLoaded) {
        // Legacy full read: derive the older slice from the same cursor.
        const res = await getChatMessages(target);
        if (denied(res?.code)) throw res;
        if (res?.code !== 200) throw new Error('Older messages unavailable');
        items = sortChatMessages(res.data || []).filter(message => message.id > 0 && message.id < cursor);
      }
    } catch (error) {
      if (mountedRef.current && epoch === getSessionEpoch() && currentSessionIdRef.current === target
        && paginationRef.current.request === request) {
        paginationRef.current = { ...paginationRef.current, loading: false };
        setLoadingOlderMessages(false);
        if (denied(readStatus(error))) setRunIssue('denied');
        else message.error(t('workspace.history.loadFailed'));
      }
      return false;
    }
    if (epoch !== getSessionEpoch() || currentSessionIdRef.current !== target || !mountedRef.current
      || paginationRef.current.request !== request) return false;
    // Merge against the live list, not the list captured before the request.
    const current = messagesRef.current;
    const known = new Set(current.map(message => message.id));
    const older = sortChatMessages(items.filter(message => {
      if (known.has(message.id)) return false;
      known.add(message.id);
      return true;
    }));
    const merged = older.length ? sortChatMessages([...older, ...current]) : current;
    const nextCursor = serverHasMore ? (serverNextBeforeId ?? oldestPersistedMessageId(merged)) : null;
    // Every successful page must move the cursor; otherwise the control cannot end.
    const canContinue = serverHasMore && nextCursor != null && nextCursor !== cursor;
    const nextPagination = {
      hasOlderMessages: canContinue,
      nextBeforeId: canContinue ? nextCursor : null,
    };
    paginationRef.current = {
      sessionId: target,
      hasMore: nextPagination.hasOlderMessages,
      nextBeforeId: nextPagination.nextBeforeId,
      loading: false,
      request,
    };
    setHasOlderMessages(nextPagination.hasOlderMessages);
    setLoadingOlderMessages(false);
    setOldestMessageId(oldestPersistedMessageId(merged));
    if (older.length) {
      // A running/terminal snapshot owns the next timeline write; keep the older
      // rows in that snapshot so finalization does not drop them.
      if (activeStream?.sessionId === target) activeStream.messages = merged;
      if (latestStream?.sessionId === target && latestStream !== activeStream) latestStream.messages = merged;
      if (completedStreamResult?.sessionId === target && !activeStream) {
        completedStreamResult = { ...completedStreamResult, messages: merged };
      }
      // Identical text from a newly revealed old turn must not retire an
      // optimistic send that predates this page.
      if (pendingOutgoingRef.current.some(item => item.sessionId === target)) {
        const olderIds = older.map(message => message.id).filter(id => id > 0);
        setPendingOutgoing(previous => previous.map(item => item.sessionId === target
          ? { ...item, baselineMessageIds: [...new Set([...item.baselineMessageIds, ...olderIds])] }
          : item));
      }
      setMessages(merged);
    }
    const olderProcessData: Record<number, ProcessData> = {};
    for (const msg of older) {
      if (msg.role === 'assistant' && msg.sessionId === target) {
        const parsed = historyProcessData(msg);
        if (parsed) olderProcessData[msg.id] = parsed;
      }
    }
    const mergedProcessData = { ...processDataMapRef.current, ...olderProcessData };
    if (Object.keys(olderProcessData).length) {
      processDataMapRef.current = mergedProcessData;
      setProcessDataMap(prev => ({ ...prev, ...olderProcessData }));
    }
    cacheSessionTranscript(target, epoch, merged, mergedProcessData, nextPagination);
    return true;
  }, [setMessages, setPendingOutgoing, t]);

  const resetStreamingUI = useCallback(() => {
    setRecovering(false);
    setIsStreaming(false);
    setLoading(false);
    setStreamingPlan(null);
    setStreamingStepIndex(-1);
    setStreamingThinkingLog([]);
    setStreamingAgent('');
    setStreamingStepDescription('');
    setStreamingToolCalls([]);
    setStreamingHasDelegate(false);
    setStreamingRunId(undefined);
    setPendingApprovals([]);
    setPendingPlatformOperations(EMPTY_PLATFORM_OPERATIONS);
    setApprovalLoading(false);
    setDecidingApprovalTaskIds(EMPTY_DECIDING_APPROVALS);
    setReviewResult(undefined);
    setParallelProgress([]);
  }, []);

  // A denied read withdraws the projection. A temporary lookup failure keeps
  // the last readable transcript, but cannot authorize a new turn.
  useLayoutEffect(() => {
    if (!runUnavailable || !currentSessionId || currentSessionIdRef.current !== currentSessionId) return;
    historyRequestRef.current++;
    viewVersionRef.current++;
    clearTitleRefresh();
    sessionMessageCache.delete(currentSessionId);
    if (completedStreamResult?.sessionId === currentSessionId) completedStreamOwner = completedStreamResult = null;
    if (activeStream?.sessionId === currentSessionId) {
      const reader = activeStream;
      activeStream = null;
      reader.controller?.abort();
    }
    if (latestStream?.sessionId === currentSessionId) latestStream = null;
    detachStream();
    resetStreamingUI();
    setRunState(undefined);
    setLoadingMessages(false);
    setReadingHistory(false);
    setMessages([]);
    setTerminalReply();
    clearPendingOutgoing();
    setMessagePagination(currentSessionId, false, null, []);
    setProcessDataMap({});
    setCompaction(null);
  }, [runUnavailable, currentSessionId, chatView, clearTitleRefresh, detachStream, resetStreamingUI,
    setMessages, setTerminalReply, clearPendingOutgoing, setMessagePagination]);

  const handleSelectSession = useCallback((sessionId: string) => {
    if (deletedSessions.has(sessionId)) return false;
    selectDraft(sessionId);
    const epoch = getSessionEpoch();
    const sessionChanged = currentSessionIdRef.current !== sessionId;
    if (sessionChanged || activeStream?.sessionId !== sessionId) setRecoveryLinks(undefined);
    clearTitleRefresh();
    setRunState(undefined);
    setRunIssue(undefined);
    setReadingHistory(false);
    clearAttachments();
    viewVersionRef.current++;
    if (sessionChanged) {
      setChatView(view => view + 1);
      setCompaction(null);
    }
    currentSessionIdRef.current = sessionId;
    detachStream();
    setTerminalReply();
    clearPendingOutgoing();
    setApprovalLoading(false);
    setDecidingApprovalTaskIds(EMPTY_DECIDING_APPROVALS);
    if (activeStream && activeStream.sessionId !== sessionId) {
      resetStreamingUI();
    }

    setCurrentSessionId(sessionId);

    // A decision queue belongs to the conversation that produced it. Switching to a
    // cached or completed conversation must not keep another session's pending cards.
    const targetStream = activeStream && activeStream.sessionId === sessionId ? activeStream : null;
    if (sessionChanged && !targetStream) {
      setPendingApprovals([]);
      setPendingPlatformOperations(EMPTY_PLATFORM_OPERATIONS);
      setApprovalLoading(false);
      setDecidingApprovalTaskIds(EMPTY_DECIDING_APPROVALS);
    }

    const cached = sessionMessageCache.get(sessionId);
    const cachedTranscript = cached && cached.epoch === epoch ? cached : null;
    // A page fetch from the previous conversation must not prepend into this one.
    setMessagePagination(sessionId, false, null, []);

    if (activeStream && activeStream.sessionId === sessionId) {
      setLoadingMessages(false);
      attachToActiveStream();
      if (cachedTranscript) {
        setMessagePagination(sessionId, cachedTranscript.hasOlderMessages, cachedTranscript.nextBeforeId, cachedTranscript.messages);
      }
    } else if (completedStreamResult && completedStreamResult.sessionId === sessionId) {
      const result = completedStreamResult;
      setRunState(result.runState);
      setLoadingMessages(false);
      setMessages(result.messages);
      setTerminalReply(result.terminalReply);
      setProcessDataMap(prev => ({ ...prev, ...result.processDataMap }));
      if (cachedTranscript) {
        setMessagePagination(sessionId, cachedTranscript.hasOlderMessages, cachedTranscript.nextBeforeId, cachedTranscript.messages);
      }
    } else {
      if (cachedTranscript) {
        setLoadingMessages(false);
        setMessages(cachedTranscript.messages);
        setProcessDataMap(cachedTranscript.processDataMap);
        setMessagePagination(sessionId, cachedTranscript.hasOlderMessages, cachedTranscript.nextBeforeId, cachedTranscript.messages);
      } else {
        setMessages([]);
        setProcessDataMap({});
        setLoadingMessages(true);
      }
      loadMessages(sessionId, undefined, !!cachedTranscript);
    }
    return true;
  }, [loadMessages, resetStreamingUI, attachToActiveStream, clearPendingOutgoing, setTerminalReply, setMessagePagination,
    selectDraft, clearAttachments, clearTitleRefresh, detachStream, setMessages]);

  /** Context mutations invalidate completed-response caches; refresh remains GET-only. */
  const reloadCurrentSessionHistory = useCallback(async (preserveTerminal = false) => {
    const sessionId = currentSessionIdRef.current;
    if (!sessionId || sessionEpoch !== getSessionEpoch() || deletedSessions.has(sessionId)) return false;
    if (activeStream?.sessionId === sessionId || stopReceipt || runUnavailable) return false;
    contextRefreshBlocked.current.add(sessionId);
    const currentReply = terminalReplyRef.current;
    const preservedReply = preserveTerminal && currentReply?.sessionId === sessionId ? currentReply : undefined;
    if (!preservedReply && completedStreamResult?.sessionId === sessionId) {
      completedStreamResult = null;
      completedStreamOwner = null;
    }
    if (!preservedReply) setTerminalReply();
    viewVersionRef.current++;
    detachStream();
    resetStreamingUI();
    setProcessDataMap({});
    // A context mutation invalidates every cached page, not just the newest one.
    sessionMessageCache.delete(sessionId);
    return await loadMessages(sessionId, preservedReply);
  }, [sessionEpoch, loadMessages, detachStream, resetStreamingUI, setTerminalReply, stopReceipt, runUnavailable]);

  // The checkpoint is presentation-only: a missing endpoint on older servers
  // leaves the transcript fully usable.
  useEffect(() => {
    const sessionId = currentSessionId;
    if (!sessionId || runUnavailable || !('getChatCompaction' in aiApi) || isStreaming || loading) return;
    const epoch = getSessionEpoch();
    let disposed = false;
    void aiApi.getChatCompaction(sessionId).then(response => {
      if (disposed || epoch !== getSessionEpoch() || currentSessionIdRef.current !== sessionId) return;
      if (response?.code === 200) {
        setCompaction(response.data ?? null);
      }
    }).catch(() => { /* Optional endpoint predating context compaction. */ });
    return () => { disposed = true; };
  }, [currentSessionId, sessionEpoch, isStreaming, loading, runUnavailable]);

  // A running checkpoint is server-owned; follow it until it settles.
  useEffect(() => {
    if (!currentSessionId || runUnavailable || compaction?.status !== 'RUNNING' || !('getChatCompaction' in aiApi)) return;
    const sessionId = currentSessionId;
    const epoch = getSessionEpoch();
    let disposed = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let failures = 0;
    const poll = async () => {
      try {
        const response = await aiApi.getChatCompaction(sessionId);
        if (disposed || epoch !== getSessionEpoch() || currentSessionIdRef.current !== sessionId) return;
        if (response?.code === 200) {
          failures = 0;
          setCompaction(response.data ?? null);
          if (response.data?.status !== 'RUNNING') return;
        } else {
          failures += 1;
        }
      } catch {
        failures += 1;
      }
      if (!disposed && failures < 5) timer = setTimeout(poll, COMPACTION_POLL_INTERVAL_MS);
    };
    timer = setTimeout(poll, COMPACTION_POLL_INTERVAL_MS);
    return () => { disposed = true; if (timer) clearTimeout(timer); };
  }, [currentSessionId, sessionEpoch, compaction?.status, compaction?.id, runUnavailable]);

  const handleNewChat = useCallback(() => {
    selectDraft(null);
    clearTitleRefresh();
    setReadingHistory(false);
    setRunState(undefined);
    setRunIssue(undefined);
    targetSelections.delete(null);
    notifyTargets();
    setDraftWorkspace(null);
    clearAttachments();
    viewVersionRef.current++;
    setChatView(view => view + 1);
    currentSessionIdRef.current = null;
    detachStream();
    setProcessDataMap({});
    resetStreamingUI();
    setCurrentSessionId(null);
    setLoadingMessages(false);
    setMessages([]);
    setMessagePagination(null, false, null, []);
    setCompaction(null);
    setTerminalReply();
    clearPendingOutgoing();
  }, [resetStreamingUI, clearPendingOutgoing, setTerminalReply, setMessagePagination, selectDraft,
    clearAttachments, clearTitleRefresh, detachStream, setMessages]);

  useEffect(() => {
    const onDelete = (sessionId: string) => {
      forgetDraft(sessionId);
      if (targetAccountId) deliveryStore(targetAccountId, sessionId).clear();
      sessionMessageCache.delete(sessionId);
      targetSelections.delete(sessionId);
      notifyTargets();
      sessionsRequestRef.current++;
      setSessions(prev => prev.filter(session => session.id !== sessionId));
      void loadSessions();
      if (currentSessionIdRef.current === sessionId) {
        clearTitleRefresh();
        setReadingHistory(false);
        setRunState(undefined);
        setRunIssue(undefined);
        clearAttachments();
        viewVersionRef.current++;
        setChatView(view => view + 1);
        currentSessionIdRef.current = null;
        detachStream();
        resetStreamingUI();
        setCurrentSessionId(null);
        setMessages([]);
        setMessagePagination(null, false, null, []);
        setCompaction(null);
        setTerminalReply();
        clearPendingOutgoing();
        setProcessDataMap({});
      }
    };
    deleteSubscribers.add(onDelete);
    return () => { deleteSubscribers.delete(onDelete); };
  }, [detachStream, resetStreamingUI, loadSessions, clearPendingOutgoing, setMessagePagination, forgetDraft,
    clearAttachments, clearTitleRefresh, setMessages, setTerminalReply]);

  const handleDeleteSession = useCallback(async (sessionId: string) => {
    if (activeStream && (!activeStream.sessionId || activeStream.sessionId === sessionId)) {
      message.warning(t('chat.stopStreamBeforeDelete'));
      return;
    }
    const epoch = getSessionEpoch();
    const deletion = {};
    let finishDeletion!: () => void;
    const done = new Promise<void>(resolve => { finishDeletion = resolve; });
    pendingSessionDeletes.set(deletion, { sessionId, done });
    try {
      const res = await deleteChatSession(sessionId);
      if (epoch !== getSessionEpoch()) return;
      if (res.code !== 200) throw new Error('delete failed');
      deletedSessions.add(sessionId);
      if (latestStream?.sessionId === sessionId) latestStream = null;
      if (completedStreamResult?.sessionId === sessionId) { completedStreamResult = null; completedStreamOwner = null; }
      deleteSubscribers.forEach(listener => listener(sessionId));
      if (!mountedRef.current) return;
      message.success(t('common.deleted'));
    } catch {
      if (mountedRef.current && epoch === getSessionEpoch()) message.error(t('common.deleteFailed'));
    } finally {
      pendingSessionDeletes.delete(deletion);
      finishDeletion();
    }
  }, [t]);

  const handleUpdateSession = useCallback(async (sessionId: string,
          patch: { title?: string; archived?: boolean }) => {
    const epoch = getSessionEpoch();
    try {
      const res = await updateChatSession(sessionId, patch);
      if (epoch !== getSessionEpoch()) return;
      if (res.code !== 200 || !res.data) throw new Error('update failed');
      // A list request started before this mutation may still carry the old archivedAt/title.
      // Invalidate it before publishing the authoritative response.
      sessionsRequestRef.current++;
      setSessions(prev => prev.map(item => {
        if (item.id !== sessionId) return item;
        const next = { ...item, ...res.data };
        // Older servers omit a null field; a successful restore must clear it locally too.
        if (patch.archived === false && res.data.archivedAt == null) next.archivedAt = null;
        return next;
      }));
      if (patch.archived === true) message.success(t('workspace.archivedDone'));
      else if (patch.archived === false) message.success(t('workspace.restoreDone'));
    } catch {
      if (mountedRef.current && epoch === getSessionEpoch()) message.error(t('workspace.updateFailed'));
    }
  }, [t]);

  const handleCopyMessage = useCallback((content: string) => {
    const fallbackCopy = (text: string) => {
      const textarea = document.createElement('textarea');
      textarea.value = text;
      textarea.style.position = 'fixed';
      textarea.style.left = '-9999px';
      textarea.style.top = '-9999px';
      document.body.appendChild(textarea);
      textarea.focus();
      textarea.select();
      try {
        const ok = document.execCommand('copy');
        if (ok) {
          message.success(t('common.copied'));
        } else {
          message.error(t('common.copyFailed'));
        }
      } catch {
        message.error(t('common.copyFailed'));
      } finally {
        document.body.removeChild(textarea);
      }
    };
    if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function') {
      navigator.clipboard.writeText(content).then(() => {
        message.success(t('common.copied'));
      }).catch(() => {
        fallbackCopy(content);
      });
    } else {
      fallbackCopy(content);
    }
  }, [t]);

  const canDecideLegacyApproval = useCallback((stream: ActiveStreamState) => {
    if (!mountedRef.current || sessionEpoch !== getSessionEpoch()
      || attachedStreamRef.current !== stream || activeStream !== stream
      || (currentSessionIdRef.current || '') !== stream.sessionId) return false;
    const resourceSession = resourceSessionRef.current;
    return !resourceSession || (resourceSession.status === 'legacy'
      && resourceSession.sessionId === currentSessionIdRef.current
      && resourceSession.sessionId === stream.sessionId);
  }, [sessionEpoch]);

  const recordLiveApproval = useCallback((taskId: string, decision: 'approved' | 'rejected', expected: ApprovalRequest) => {
    const stream = attachedStreamRef.current;
    if (!stream || !canDecideLegacyApproval(stream)
      || (expected.runId && stream.runId !== expected.runId)
      || !stream.pendingApprovals.some(a => a.taskId === taskId && a.status === 'pending')) return;
    acknowledgeApproval(stream, taskId, decision);
  }, [canDecideLegacyApproval]);

  const decideLiveApproval = useCallback(async (taskId: string, decision: 'approved' | 'rejected') => {
    const stream = attachedStreamRef.current;
    if (!stream || !canDecideLegacyApproval(stream) || !stream.pendingApprovals.some(a => a.taskId === taskId && a.status === 'pending')) return;
    let inFlight = approvalDecisionsInFlight.get(stream);
    if (!inFlight) {
      inFlight = new Set();
      approvalDecisionsInFlight.set(stream, inFlight);
    }
    if (inFlight.has(taskId)) return;
    inFlight.add(taskId);
    const epoch = getSessionEpoch(), version = viewVersionRef.current;
    const valid = () => epoch === getSessionEpoch() && activeStream === stream;
    const visible = () => valid() && mountedRef.current && version === viewVersionRef.current && attachedStreamRef.current === stream;
    setDecidingApprovalTaskIds(new Set(inFlight));
    setApprovalLoading(true);
    try {
      const res = decision === 'approved' ? await approveExecution(taskId) : await rejectExecution(taskId);
      if (!valid()) return;
      if (res.code === 200) {
        acknowledgeApproval(stream, taskId, decision);
        if (res.data?.suspended) window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', {
          detail: {
            sessionId: stream.sessionId,
            runId: res.data.resumedRunId || null,
            afterRunId: res.data.suspendedRunId || stream.runId || null,
          },
        }));
        if (visible()) message.success(t(decision === 'approved' ? 'chat.executionConfirmed' : 'chat.executionCancelled'));
      } else if (visible()) {
        message.error(res.message || t('common.error'));
      }
    } catch {
      if (visible()) message.error(t('common.error'));
    } finally {
      inFlight.delete(taskId);
      if (visible()) {
        setDecidingApprovalTaskIds(inFlight.size ? new Set(inFlight) : EMPTY_DECIDING_APPROVALS);
        if (inFlight.size === 0) setApprovalLoading(false);
      }
    }
  }, [canDecideLegacyApproval, t]);

  const handleApprove = useCallback((taskId: string) => decideLiveApproval(taskId, 'approved'), [decideLiveApproval]);
  const handleReject = useCallback((taskId: string) => decideLiveApproval(taskId, 'rejected'), [decideLiveApproval]);

  const viewVersion = viewVersionRef.current;
  const doSend = useCallback(async (text: string, { composer, retryMessages, recovered, initialApproval, cancelQuestion }: {
    composer?: boolean;
    retryMessages?: AiChatMessage[];
    recovered?: ChatRunSnapshot;
    initialApproval?: AiChatRequest['autoApprove'];
    cancelQuestion?: AiChatRequest['cancelQuestion'];
  } = {}) => {
    if (!mountedRef.current || sessionEpoch !== getSessionEpoch()) return;
    if (recovered && latestStream?.runId === recovered.runId && stoppingStreams.has(latestStream)) return;
    if (!recovered && currentSessionIdRef.current && contextRefreshBlocked.current.has(currentSessionIdRef.current)) {
      message.warning(t('workspace.contextRefreshRequired'));
      return;
    }
    if (!recovered && (!isCurrentEditor() || !targetPreferencesLoaded || accountId !== targetAccountId)) return;
    if (!recovered && (loadingMessages || readingHistory || runIssue || stopReceipt
      || (runState?.sessionId === currentSessionId && !settledRun(runState)))) return;
    if (recovered ? recovered.sessionId !== currentSessionIdRef.current
      : viewVersion !== viewVersionRef.current || currentSessionIdRef.current !== currentSessionId) return;
    if (!recovered && messages !== messagesRef.current) return;
    const resourceSession = resourceSessionRef.current;
    const submittedSelection = targetSelections.get(currentSessionId) ?? defaultTargetSelection();
    const actualTargetIds = submittedSelection.ids ?? undefined;
    if (!recovered && resourceSession?.status !== 'bound') {
      if (activeWorkspaceClusterId != null && !activeWorkspace?.agents.length) return;
      if (actualTargetIds && (new Set(actualTargetIds).size !== actualTargetIds.length
        || actualTargetIds.some(id => !catalog?.byId.has(id)))) return;
    }
    if (!recovered && resourceSession && (
      resourceSession.sessionId !== currentSessionIdRef.current
      || resourceSession.status === 'loading'
      || resourceSession.status === 'blocked'
      || (resourceSession.status === 'bound' && !resourceSession.conversationAvailable)
    )) return;
    if (!recovered && (!text?.trim() || loading)) return;
    // A suggestion or retry may have identical text. Only the current composer can share terms.
    if (composer && activeConnector !== connectorRef.current.activeConnector) return;
    const submittedConnector = composer ? activeConnector : undefined;
    const currentDraft = getDraft();
    if (submittedConnector && (currentDraft.value !== text || hasResourceDirective(text)
      || attachmentsRef.current.length)) return;
    if (composer && hasResourceDirective(text)) {
      const draft = splitDraftResources(text);
      if (draft.referenceConflict || (draft.hasReference && (attachmentsRef.current.length
        || !draft.body.trim() || (!enableTools && executionMode !== 'PLAN')))) return;
    }
    if (!recovered && (submissionPending || submissionCheck.current)) return;
    if (!recovered && attachmentsRef.current.some(item => item.status !== 'ready')) return;
    const activeSessionId = activeStream?.sessionId || '';
    const visibleSessionId = currentSessionIdRef.current || '';
    if (recovered && activeStream && activeSessionId === visibleSessionId) {
      if (activeStream.runId && activeStream.runId === recovered.runId) return;
      const previous = activeStream;
      detachStream();
      previous.controller?.abort();
      activeStream = null;
    } else if (activeStream && (activeSessionId === visibleSessionId || (!visibleSessionId && !activeSessionId))) {
      message.warning(t('workspace.otherSessionRunning'));
      return;
    }
    if (activeStream && activeSessionId !== visibleSessionId) {
      // Keep the server run alive, but detach the previous reader so another
      // conversation can be opened. Switching back recovers the same run by GET.
      const previous = activeStream;
      detachStream();
      previous.controller?.abort();
      activeStream = null;
    }
    if (currentSessionId && deletedSessions.has(currentSessionId)) return;
    if (pendingSessionDeletes.size) {
      message.warning(t('chat.waitForSessionDelete'));
      return;
    }
    const submissionView = ++viewVersionRef.current;
    clearTitleRefresh();
    const epoch = sessionEpoch;
    const isCurrentEpoch = () => epoch === getSessionEpoch();

    const modernTransport = 'sendChatRunStream' in aiApi;
    let draftRevision: string | undefined;
    const outgoingAttachments = recovered || retryMessages ? [] : attachmentsRef.current;
    const sentAttachments = outgoingAttachments.flatMap(item => item.attachment ? [item.attachment] : []);
    const userMsg: AiChatMessage = {
      id: Date.now(),
      sessionId: currentSessionId || '',
      role: 'user',
      content: text,
      ...(sentAttachments.length ? { attachments: sentAttachments } : {}),
      createdAt: nextOptimisticCreatedAt(messages),
    };

    const currentMessages = retryMessages ?? [...messages, userMsg];
    setMessages(currentMessages);
    setTerminalReply();
    if (!recovered) {
      clearModelRun();
      const fromComposer = composer && (currentDraft.value === text
        || (!currentDraft.value.trim() && sentAttachments.length > 0));
      submissionDraft.current = {
        generation: attachmentGenerationRef.current,
        accountId, sessionId: currentSessionId,
        // A pre-existing marker belongs to an earlier send, even for revisionless prompts.
        settleModel: modernTransport && !pendingChatDraft() ? settleModel : undefined,
        inputVersion: fromComposer ? currentDraft.version : null,
        connector: submittedConnector,
        attachmentKeys: new Set(outgoingAttachments.map(item => item.key)),
        fileEdits: sentAttachments.length ? { removed: new Set() } : undefined,
      };
      // Flush the existing composer draft before a refresh can detach the reader.
      if (fromComposer) {
        const { value: composerText, transient } = currentDraft;
        if (!transient && accountId) {
          try { draftRevision = newIdempotencyKey(); } catch { /* Optional draft correlation. */ }
        }
        submissionDraft.current.revision = draftRevision;
        pinDraft(draftRevision, modernTransport && !!composerText);
        if (modernTransport && composerText) {
          submissionDraft.current.inputVersion = getDraft().version;
          submissionDraft.current.hiddenText = composerText;
          submissionDraft.current.transient = transient;
        }
      }
      if (!modernTransport) consumeSubmissionDraft();
      else setSubmitting(true);
    }
    setLoading(true);
    setIsStreaming(true);
    setStreamingPlan(null);
    setStreamingStepIndex(-1);
    setStreamingThinkingLog([]);
    setStreamingAgent('');
    setStreamingStepDescription('');
    setStreamingToolCalls([]);
    setPendingApprovals([]);


    if (!recovered && resourceSession?.status !== 'bound' && !pendingTargetSubmission) {
      targetSelections.set(currentSessionId, submittedSelection);
      pendingTargetSubmission = { sessionId: currentSessionId, selection: submittedSelection };
    }

    const requestData: AiChatRequest = {
      ...(!recovered && currentSessionId && cancelQuestion ? { cancelQuestion } : {}),
      ...(!currentSessionId && !recovered && !retryMessages && resourceSession?.status !== 'bound' && initialApproval
        ? { autoApprove: initialApproval } : {}),
      executionMode,
      viewerZone: viewerZone(),
      ...(submittedConnector ? { connectorId: submittedConnector.id } : {}),
      ...(!currentSessionId ? { workspaceClusterId: activeWorkspaceClusterId } : {}),
      ...(selectedAgentKey ? { agentKey: selectedAgentKey } : {}),
      sessionId: currentSessionId || undefined,
      message: text,
      ...(sentAttachments.length ? { attachmentIds: submissionAttachmentIds(outgoingAttachments) } : {}),
      provider,
      model: model || undefined,
      ...(reasoningEffort ? { reasoningEffort } : {}),
      enableTools: executionMode === 'PLAN' ? true : enableTools,
      ...(resourceSession?.status === 'bound' ? {} : {
        targetAgentIds: actualTargetIds,
      }),
    };

    let streamSessionId = recovered?.sessionId || currentSessionId || '';

    const singletonState: ActiveStreamState = {
      sessionId: streamSessionId,
      runId: recovered?.runId,
      runState: recovered && runStateOf(recovered),
      assistantMessageId: recovered?.assistantMessageId,
      controller: null as unknown as AbortController,
      content: '',
      plan: null,
      thinkingLog: [],
      toolCalls: [],
      segments: [],
      agent: '',
      stepDescription: '',
      stepIndex: -1,
      isStreaming: true,
      pendingApprovals: [],
      pendingPlatformOperations: EMPTY_PLATFORM_OPERATIONS,
      messages: currentMessages,
      onStateChange: undefined,
      reviewResult: undefined,
      parallelProgress: [],
    };
    if (!recovered) unsubmittedHistories.set(singletonState, messages);
    completedStreamResult = null;
    completedStreamOwner = null;
    latestStream = singletonState;
    activeStream = singletonState;
    attachedStreamRef.current = singletonState;
    attachToActiveStream();

    let streamFailed = false;

    const transport: typeof aiApi.sendChatRunStream = modernTransport
      ? aiApi.sendChatRunStream
      : (data, onEvent, onError, onComplete) => sendChatStream(data!, onEvent, onError, onComplete);
    const isViewingRun = () => mountedRef.current && attachedStreamRef.current === singletonState
      && (currentSessionIdRef.current || '') === singletonState.sessionId;
    const handleEvent = (event: AgentEvent, source: 'live' | 'replay' | 'compact' = 'live') => {
        if (!isCurrentEpoch() || activeStream !== singletonState) return;
        if (!eventBelongsToSession(event, singletonState.sessionId)) return;
        const fromSnapshot = source !== 'live';
        // Finalization may have persisted the assistant while the run still owns
        // cleanup. Observe its terminal waterline without replaying presentation/actions.
        // STEER_ADMITTED / STEER_APPLIED still reconcile persisted messages and queue state by id.
        if (event.type !== 'SESSION' && event.type !== 'STEER_ADMITTED' && event.type !== 'STEER_APPLIED'
            && hasPersistedRunMessage(singletonState)) return;
        const value = source === 'compact' ? '' : replyText(event);
        if (value) {
          singletonState.content += value;
          const { segments } = singletonState;
          const last = segments[segments.length - 1];
          singletonState.segments = last?.kind === 'text'
            ? [...segments.slice(0, -1), { kind: 'text', text: last.text + value }]
            : [...segments, { kind: 'text', text: value }];
        }
        switch (event.type) {
          case 'FACTS':
            if (event.facts) singletonState.segments = [...singletonState.segments, { kind: 'facts', facts: event.facts }];
            break;
          case 'SESSION':
            if (fromSnapshot) break; // The transport already assigned this snapshot's session.
            if (event.sessionId) {
              if (streamSessionId && event.sessionId !== streamSessionId) return;
              if (!modernTransport) acceptTargetSubmission(event.sessionId);
              const assignedSessionId = event.sessionId;
              if (!recovered && accountId === targetAccountId) markRecentSession(accountId, assignedSessionId, epoch);
              streamSessionId = assignedSessionId;
              singletonState.sessionId = assignedSessionId;
              // New Chat detaches this reader before a late SESSION event; never drag the
              // user back into the conversation they just left.
              if (!currentSessionIdRef.current && attachedStreamRef.current === singletonState) {
                selectDraft(assignedSessionId, submissionDraft.current?.inputVersion != null);
                currentSessionIdRef.current = assignedSessionId;
                setCurrentSessionId(assignedSessionId);
              }
              setSessions(prev => prev.some(session => session.id === assignedSessionId)
                ? prev
                : [{ id: assignedSessionId, title: text.slice(0, 50), provider: 'default', messageCount: 1,
                    createdAt: new Date().toISOString(), updatedAt: new Date().toISOString() }, ...prev]);
              if (!recovered && isViewingRun()) void loadSessions();
            }
            break;
          case 'PLAN':
            if (event.plan) {
              singletonState.plan = event.plan;

            }
            break;
          case 'STEP_START':
            if (event.stepIndex !== undefined) {
              singletonState.stepIndex = event.stepIndex;
              singletonState.agent = event.agent || '';
              singletonState.stepDescription = event.stepDescription || '';



            }
            break;
          case 'THINKING':
            if (event.agent !== 'system') {
              singletonState.thinkingLog = [...singletonState.thinkingLog, event.content || ''];

            }
            break;
          case 'MODEL_REASONING':
            singletonState.reasoningActive = event.reasoningActive === true;
            break;
          case 'TOOL_CALL': {
            const toolCallId = event.callId ?? event.toolCallId ?? event.metadata?.callId;
            if (toolCallId && isShellTool(event.toolName)
                && singletonState.toolCalls.some(call => call.toolCallId === toolCallId)) break;
            const newCall: AiToolCall = { toolCallId, toolName: event.toolName || '', toolArgs: event.toolArgs || '' };
            singletonState.toolCalls = [...singletonState.toolCalls, newCall];
            singletonState.segments = [...singletonState.segments, { kind: 'tool', call: newCall }];
            break;
          }
          case 'TOOL_RESULT': {
            const toolCallId = event.callId ?? event.toolCallId ?? event.metadata?.callId;
            if (!toolCallId && isShellTool(event.toolName)) break;
            const matches = (call: AiToolCall) => {
              if (isShellTool(event.toolName) || isShellTool(call.toolName)) {
                return !!toolCallId && call.toolCallId === toolCallId && (!event.toolName || call.toolName === event.toolName);
              }
              return toolCallId !== undefined ? call.toolCallId === toolCallId
                : call.toolCallId === undefined && call.toolName === event.toolName;
            };
            const trusted = parseWorkflowDraftResult(event.workflowDraftResult);
            if (trusted && event.callId === trusted.callId && event.toolName === trusted.toolName) {
              const match = singletonState.toolCalls.findIndex(tc => tc.toolCallId === event.callId && tc.toolName === trusted.toolName);
              if (match >= 0 && !singletonState.toolCalls.some(tc => tc.workflowDraftResult?.callId === trusted.callId)) {
                singletonState.toolCalls = singletonState.toolCalls.map((tc, i) => i === match ? { ...tc, workflowDraftResult: trusted } : tc);
              }
            }
            const ridx = [...singletonState.toolCalls].reverse().findIndex(tc =>
              tc.toolResult === undefined && matches(tc)
            );
            if (ridx >= 0) {
              const realIdx = singletonState.toolCalls.length - 1 - ridx;
              singletonState.toolCalls = singletonState.toolCalls.map((tc, i) => i === realIdx ? { ...tc, toolResult: event.toolResult } : tc);
            }
            let segmentChanged = false;
            const segments = singletonState.segments.map(segment => {
              if (segment.kind !== 'tool') return segment;
              const match = matches(segment.call) && (toolCallId !== undefined || segment.call.toolResult === undefined);
              if (!match || segment.call.toolResult === event.toolResult) return segment;
              segmentChanged = true;
              return { ...segment, call: { ...segment.call, toolResult: event.toolResult } };
            });
            if (segmentChanged) singletonState.segments = segments;
            break;
          }
          case 'PLATFORM_OPERATION_CONFIRMATION': {
            const data = event.platformOperationData as unknown as PlatformOperationRequest | undefined;
            if (data?.operationId && data.action && !runDecisionAcks.get(singletonState)?.platformOperations.has(data.operationId)) {
              if (!singletonState.segments.some(segment => segment.kind === 'platformOperation' && segment.operationId === data.operationId)) {
                singletonState.segments = [...singletonState.segments, { kind: 'platformOperation', operationId: data.operationId }];
              }
              singletonState.pendingPlatformOperations = [...(singletonState.pendingPlatformOperations ?? EMPTY_PLATFORM_OPERATIONS)
                .filter(item => item.operationId !== data.operationId), data];
              if (!fromSnapshot && isViewingRun()) setPendingPlatformOperations(singletonState.pendingPlatformOperations);
            }
            break;
          }
          case 'STEP_COMPLETE':
            singletonState.agent = '';
            singletonState.stepDescription = '';


            break;
          case 'ERROR':
            streamFailed = true;
            if (!modernTransport && !fromSnapshot && isViewingRun()) {
              message.error(visibleError(t, '', t('common.error'), event.errorCode));
            }
            break;
          case 'AWAITING_INPUT':
            if (event.waitKind === 'RISK_CONFIRMATION' && typeof event.waitRef === 'string' && event.waitRef) {
              const taskId = event.waitRef;
              const approval: ApprovalRequest = {
                taskId,
                description: event.content || t('chat.needConfirmation'),
                status: runDecisionAcks.get(singletonState)?.approvals.get(taskId) ?? 'pending',
                createdAt: nextOptimisticCreatedAt(singletonState.messages),
                canConfirm: false,
                sessionId: singletonState.sessionId,
                runId: singletonState.runId ?? null,
                toolCallId: event.callId || event.toolCallId || null,
                awaitingDetails: true,
              };
              singletonState.pendingApprovals = upsertPendingApproval(singletonState.pendingApprovals, approval);
              if (!fromSnapshot) {
                window.dispatchEvent(new CustomEvent(CHAT_SNAPSHOT_REFRESH_EVENT, {
                  detail: {
                    sessionId: singletonState.sessionId,
                    optimisticApproval: {
                      id: taskId,
                      name: approval.description,
                      approvalStatus: 'pending',
                      sessionId: singletonState.sessionId,
                      createdAt: approval.createdAt ?? undefined,
                      canConfirm: false,
                    },
                  },
                }));
              }
            } else if ((event.waitKind === 'QUESTION' || event.waitKind === 'REPEATED_CALL')
                && typeof event.waitRef === 'string' && event.waitRef) {
              const questionId = event.waitRef;
              const callId = event.callId ?? event.toolCallId;
              if (callId) {
                singletonState.toolCalls = singletonState.toolCalls.map(call =>
                  call.toolCallId === callId ? { ...call, questionId } : call);
                singletonState.segments = singletonState.segments.map(segment =>
                  segment.kind === 'tool' && segment.call.toolCallId === callId
                    ? { ...segment, call: { ...segment.call, questionId } } : segment);
              }
              if (!fromSnapshot) window.dispatchEvent(new CustomEvent(CHAT_SNAPSHOT_REFRESH_EVENT, {
                detail: { sessionId: singletonState.sessionId },
              }));
            }
            break;
          case 'APPROVAL':
            if (event.approvalData && typeof event.approvalData.taskId === 'string') {
              const taskId = event.approvalData.taskId as string;
              const approval: ApprovalRequest = {
                taskId,
                description: (event.approvalData.description as string) || event.content || t('chat.needConfirmation'),
                status: runDecisionAcks.get(singletonState)?.approvals.get(taskId) ?? 'pending',
                createdAt: nextOptimisticCreatedAt(singletonState.messages),
                sessionId: singletonState.sessionId,
                runId: singletonState.runId ?? null,
                toolCallId: event.callId || event.toolCallId
                  || (typeof event.approvalData.toolCallId === 'string' ? event.approvalData.toolCallId : null),
                awaitingDetails: false,
              };
              singletonState.pendingApprovals = upsertPendingApproval(singletonState.pendingApprovals, approval);
            }
            break;
          case 'STEER_ADMITTED': {
            const admitted = applySteerAdmitted(
              singletonState.messages,
              event,
              singletonState.sessionId,
              nextOptimisticCreatedAt(singletonState.messages),
            );
            if (admitted.inserted) {
              singletonState.messages = admitted.messages;
              if (isViewingRun()) setMessages([...singletonState.messages]);
            }
            // In live/replay mode, pre-steer text and tools now belong to the sealed assistant message;
            // reset the live segment so post-steer tokens stream cleanly below the admitted steer.
            // In compact mode, run.content and presentationEvents are already scoped to the post-steer tail.
            if (source !== 'compact' && !hasPersistedRunMessage(singletonState)) {
              singletonState.content = '';
              singletonState.segments = [];
              singletonState.toolCalls = [];
            }
            if (!fromSnapshot) window.dispatchEvent(new CustomEvent(CHAT_QUEUE_REFRESH_EVENT, {
              detail: { sessionId: singletonState.sessionId },
            }));
            break;
          }
          case 'STEER_APPLIED': {
            // A message ID is not a queue ID. Retire pending deliveries only
            // from the post-event queue read, never by comparing user text.
            const applied = appendSteerApplied(
              singletonState.messages,
              event,
              singletonState.sessionId,
              nextOptimisticCreatedAt(singletonState.messages),
            );
            if (applied.inserted) {
              singletonState.messages = applied.messages;
              if (isViewingRun()) setMessages([...singletonState.messages]);
            }
            if (!fromSnapshot) window.dispatchEvent(new CustomEvent(CHAT_QUEUE_REFRESH_EVENT, {
              detail: { sessionId: singletonState.sessionId },
            }));
            break;
          }
          case 'DONE':
            break;
          case 'ITERATION_START': {
            const iterMsg = `--- ${t('ai.chat.iteration', { current: event.iteration ?? '?', max: event.maxIterations ?? '?' })} ---`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, iterMsg];

            break;
          }
          case 'REFLECTION': {
            const refMsg = `${THINKING_MARKERS.reflection} ${t('ai.chat.reflection')} ${event.content || ''}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, refMsg];

            break;
          }
          case 'SUBTASK_STARTED': {
            const stAgent = event.metadata?.agentName || event.agent || '';
            const stMsg = `${THINKING_MARKERS.subtaskStarted} ${t('ai.chat.subtask_started', { agent: stAgent, description: event.content || '' })}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, stMsg];

            break;
          }
          case 'SUBTASK_COMPLETED': {
            const scMsg = `${THINKING_MARKERS.subtaskCompleted} ${t('ai.chat.subtask_completed')} ${event.content || ''}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, scMsg];

            break;
          }
          case 'SUBTASK_PROGRESS': {
            const spMsg = `${THINKING_MARKERS.subtaskProgress} ${t('ai.chat.subtask_progress')} ${event.content || ''}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, spMsg];

            break;
          }
          case 'PLAN_AWAIT_CONFIRMATION':
            if (event.plan) singletonState.plan = event.plan;
            break;
          case 'PLAN_CONFIRMED':
            singletonState.thinkingLog = [...singletonState.thinkingLog, `${THINKING_MARKERS.planConfirmed} ${t('ai.chat.plan_confirmed')}`];

            break;
          case 'PLAN_REJECTED':
            singletonState.thinkingLog = [...singletonState.thinkingLog, `${THINKING_MARKERS.planRejected} ${t('ai.chat.plan_rejected')}`];

            break;
          case 'STEP_RETRY': {
            const retryMsg = `${THINKING_MARKERS.stepRetry} ${t('ai.chat.step_retry')} ${event.stepIndex ?? '?'}: ${event.content || ''}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, retryMsg];

            break;
          }
          case 'PLAN_SUMMARY':
            if (event.plan) {
              singletonState.plan = event.plan;

            }
            break;
          case 'REVIEW_START': {
            const rsMsg = `${THINKING_MARKERS.reviewStart} ${t('ai.chat.review_start')}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, rsMsg];

            break;
          }
          case 'REVIEW_COMPLETE': {
            singletonState.reviewResult = event.content || '';

            const rcMsg = `${THINKING_MARKERS.reviewComplete} ${t('ai.chat.review_complete')} ${event.content || ''}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, rcMsg];

            break;
          }
          case 'PARALLEL_START': {
            const pg = event.parallelGroup ?? 0;
            const total = event.totalTasks ?? 0;
            const newProgress = [...(singletonState.parallelProgress || []), { group: pg, completed: 0, total }];
            singletonState.parallelProgress = newProgress;

            const psMsg = `${THINKING_MARKERS.parallelStart} ${t('ai.chat.parallel_start')} ${pg}: ${total}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, psMsg];

            break;
          }
          case 'PARALLEL_PROGRESS': {
            const ppg = event.parallelGroup ?? 0;
            const ppCompleted = event.completedTasks ?? 0;
            const ppTotal = event.totalTasks ?? 0;
            const updatedProgress = (singletonState.parallelProgress || []).map(p =>
              p.group === ppg ? { ...p, completed: ppCompleted, total: ppTotal } : p
            );
            singletonState.parallelProgress = updatedProgress;

            break;
          }
          case 'PARALLEL_COMPLETE': {
            const pcg = event.parallelGroup ?? 0;
            const updatedPc = (singletonState.parallelProgress || []).map(p =>
              p.group === pcg ? { ...p, completed: p.total } : p
            );
            singletonState.parallelProgress = updatedPc;

            const pcMsg = `${THINKING_MARKERS.parallelComplete} ${t('ai.chat.parallel_complete')} ${pcg}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, pcMsg];

            break;
          }
          case 'MEMORY_RETRIEVED': {
            const memMsg = `[${t('ai.chat.memory_retrieved')}] ${event.content || ''}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, memMsg];

            break;
          }
          case 'SOP_MATCHED': {
            const sopMsg = `[${t('ai.chat.sop_matched')}] ${event.content || ''}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, sopMsg];

            break;
          }
          case 'SOP_APPLIED': {
            const sopAppliedMsg = `[${t('ai.chat.sop_applied')}] SOP #${event.content || ''}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, sopAppliedMsg];

            break;
          }
          case 'TASK_CLASSIFIED': {
            const taskClassifiedMsg = `[${t('ai.chat.task_classified')}] ${event.content || ''}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, taskClassifiedMsg];

            break;
          }
          case 'STEP_CHECKPOINT': {
            const checkpointMsg = `[${t('ai.chat.step_checkpoint')}] Step ${event.stepIndex}: ${event.stepDescription || ''}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, checkpointMsg];
            break;
          }
          case 'STEP_CONDITION_EVAL': {
            const condResult = event.metadata?.result === 'true' ? '✓' : '✗';
            const condMsg = `[${t('ai.chat.step_condition_eval')}] Step ${event.stepIndex}: ${event.content || ''} → ${condResult}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, condMsg];

            break;
          }
          case 'VARIABLE_SET': {
            const varMsg = `[${t('ai.chat.variable_set')}] ${event.metadata?.varName || ''} = ${event.content || ''}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, varMsg];

            break;
          }
        }
        if (!fromSnapshot) notifyStream(singletonState, event.type !== 'CONTENT');
      };
    const controller = transport(
      recovered ? null : requestData,
      event => handleEvent(event),
      (err: Error) => {
        if (!isCurrentEpoch() || activeStream !== singletonState) return;
        singletonState.isStreaming = false;
        if (modernTransport && !recovered && !singletonState.runId) {
          const unresolved = 'ChatSubmissionError' in aiApi && err instanceof aiApi.ChatSubmissionError && err.outcome === 'unresolved';
          const unavailable = 'ChatSubmissionError' in aiApi && err instanceof aiApi.ChatSubmissionError && err.outcome === 'unavailable';
          if (unavailable) {
            pendingTargetSubmission = null;
            consumeSubmissionDraft();
          } else if (!unresolved) {
            settleModel(false);
            releaseSubmissionDraft();
          }
          const viewing = isViewingRun();
          if (viewing) {
            setMessages(messages);
            resetStreamingUI();
            detachStream();
          }
          if (mountedRef.current) {
            setSubmissionPending(unresolved);
            setSubmissionCanRetire(unresolved && err.canRetire);
            setSubmitting(false);
          }
          activeStream = null;
          if (!unresolved && viewing) {
            message.error(unavailable ? t('workspace.runAccess.denied') : visibleError(t, err.message, t('common.error')));
          }
          return;
        }
        if ((err as { unavailable?: boolean }).unavailable || denied(readStatus(err)) || [404, 410].includes(readStatus(err))) {
          singletonState.runIssue = denied(readStatus(err)) ? 'denied' : 'temporary';
          if (singletonState.runIssue === 'denied') sessionMessageCache.delete(streamSessionId);
          streamResults.set(singletonState, { sessionId: streamSessionId,
            messages: singletonState.runIssue === 'denied' ? [] : singletonState.messages, processDataMap: {} });
          notifyStreamNow(singletonState);
          activeStream = null;
          return;
        }
        const interruptedId = Date.now() + 1;
        const interruptedProcess: ProcessData = {
          plan: singletonState.plan,
          thinkingLog: [...singletonState.thinkingLog],
          toolCalls: [...singletonState.toolCalls],
          reviewResult: singletonState.reviewResult,
        };
        // A detached reader can leave a provisional body, but cannot declare
        // that a server run was interrupted while it is still executing.
        const segments = projectedSegments(singletonState);
        const interrupted: AiChatMessage | undefined = hasPersistedRunMessage(singletonState)
          || (!singletonState.content && !singletonState.toolCalls.length && !segments) ? undefined : {
            id: interruptedId, sessionId: streamSessionId, role: 'assistant',
            segments,
            toolResults: liveToolResults(singletonState.toolCalls),
            content: singletonState.content,
            createdAt: nextOptimisticCreatedAt(singletonState.messages),
        };
        const result: CompletedStreamResult = {
          sessionId: streamSessionId,
          runState: singletonState.runState,
          messages: interrupted ? [...singletonState.messages, interrupted] : [...singletonState.messages],
          processDataMap: { [interruptedId]: { ...interruptedProcess, toolResults: liveToolResults(singletonState.toolCalls) } },
          terminalReply: terminalReplyFromStream(singletonState, interrupted),
        };
        streamResults.set(singletonState, result);
        completedStreamResult = result;
        completedStreamOwner = singletonState;
        if (streamSubscribers.get(singletonState)?.size) {
          notifyStreamNow(singletonState);
          message.error(visibleError(t, err.message, t('common.error')));
        }
        activeStream = null;
      },
      () => {
        if (!isCurrentEpoch() || activeStream !== singletonState) return;
        singletonState.isStreaming = false;
        if (!modernTransport && !recovered) settleModel(!streamFailed);

        const tempMsgId = Date.now() + 1;
        let assistantMsg: AiChatMessage | undefined;
        const tempSegments = projectedSegments(singletonState);
        if (!hasPersistedRunMessage(singletonState) && (singletonState.content || tempSegments || liveToolResults(singletonState.toolCalls).length)) {
          assistantMsg = {
            id: tempMsgId,
            sessionId: streamSessionId,
            role: 'assistant',
            content: singletonState.content,
            toolResults: liveToolResults(singletonState.toolCalls),
            ...(tempSegments ? { segments: tempSegments } : {}),
            createdAt: nextOptimisticCreatedAt(singletonState.messages),
          };
          singletonState.messages = [...singletonState.messages, assistantMsg];
        }

        const hasProcessData = singletonState.plan || singletonState.thinkingLog.length > 0 || singletonState.toolCalls.length > 0;
        const localProcessData: Record<number, ProcessData> = {};
        if (hasProcessData) {
          localProcessData[tempMsgId] = {
            plan: singletonState.plan,
            thinkingLog: [...singletonState.thinkingLog],
            toolCalls: [...singletonState.toolCalls],
            reviewResult: singletonState.reviewResult,
            toolResults: liveToolResults(singletonState.toolCalls),
          };
        }

        const reply = terminalReplyFromStream(singletonState, assistantMsg);
        const result: CompletedStreamResult = { sessionId: streamSessionId, runState: singletonState.runState, messages: [...singletonState.messages],
          processDataMap: localProcessData, terminalReply: reply };
        streamResults.set(singletonState, result);
        completedStreamOwner = singletonState;
        completedStreamResult = result;
        const hasSubscriber = !!streamSubscribers.get(singletonState)?.size;
        notifyStreamNow(singletonState);
        const isViewingThisSession = hasSubscriber || (mountedRef.current && attachedStreamRef.current === singletonState);

        if (isViewingThisSession && mountedRef.current && currentSessionIdRef.current === streamSessionId) {
          setMessages([...singletonState.messages]);
          if (Object.keys(localProcessData).length > 0) {
            setProcessDataMap(prev => ({ ...prev, ...localProcessData }));
          }
          resetStreamingUI();
        } else if (!isViewingThisSession) {
          completedStreamOwner = singletonState;
          completedStreamResult = result;
        }

        activeStream = null;
        if (isViewingThisSession) attachedStreamRef.current = null;
        const finalizeVersion = viewVersionRef.current;
        const stillViewing = () => isViewingThisSession && mountedRef.current && isCurrentEpoch()
          && viewVersionRef.current === finalizeVersion && currentSessionIdRef.current === streamSessionId;
        if (stillViewing()) {
          loadSessions();
          // AI titles are generated just after the run finalizer commits; refresh once they settle.
          clearTitleRefresh();
          titleTimers.current = [5000, 11000].map(delay => window.setTimeout(() => {
            if (stillViewing()) void loadSessions();
          }, delay));
        }

        const finalize = async () => {
          const valid = () => isCurrentEpoch() && latestStream === singletonState && !!streamSessionId && !deletedSessions.has(streamSessionId)
            && (!modernTransport || stillViewing());
          const waitForDeletes = async () => {
            while (valid()) {
              const pending = [...pendingSessionDeletes.values()].filter(deletion => deletion.sessionId === streamSessionId);
              if (!pending.length) return;
              await Promise.all(pending.map(deletion => deletion.done));
            }
          };
          await waitForDeletes();
          if (valid()) {
            try {
              let msgs: AiChatMessage[] | null = null;
              let hasOlderMessages = false;
              let nextBeforeId: number | null = null;
              const page = await loadNewestHistoryPage(streamSessionId);
              await waitForDeletes();
              if (valid() && page) {
                const terminalOnPage = findTerminalAssistant(
                  page.messages, streamSessionId, reply.assistantMessageId);
                if (!reply.message || terminalOnPage) {
                  const merged = mergeCachedOlderPages(streamSessionId, epoch, page.messages,
                    page.hasOlderMessages, page.nextBeforeId);
                  msgs = merged.messages;
                  hasOlderMessages = merged.hasOlderMessages;
                  nextBeforeId = merged.nextBeforeId;
                }
              }
              if (valid() && msgs == null) {
                // Legacy fallback only when paged/recovery reads are unavailable or the
                // terminal assistant is outside the newest page.
                const res = await getChatMessages(streamSessionId);
                if (denied(res?.code)) throw res;
                await waitForDeletes();
                if (valid() && res.code === 200) {
                  msgs = sortChatMessages(res.data || []);
                  hasOlderMessages = false;
                  nextBeforeId = null;
                }
              }
              if (valid() && msgs) {
                const newProcessDataMap: Record<number, ProcessData> = {};
                for (const msg of msgs) {
                  if (msg.role === 'assistant' && msg.sessionId === streamSessionId) {
                    const parsed = historyProcessData(msg);
                    if (parsed) newProcessDataMap[msg.id] = parsed;
                  }
                }
                const exact = findTerminalAssistant(msgs, streamSessionId, reply.assistantMessageId);
                const legacy = !('sendChatRunStream' in aiApi);
                const acceptMessages = msgs.length > 0 && (!reply.message || !!exact || legacy);
                if (acceptMessages) {
                  cacheSessionTranscript(streamSessionId, epoch, msgs, newProcessDataMap,
                    { hasOlderMessages, nextBeforeId });
                }
                if (mountedRef.current && viewVersionRef.current === finalizeVersion && currentSessionIdRef.current === streamSessionId && !activeStream
                    && terminalReplyRef.current === reply) {
                  if (acceptMessages) {
                    setMessages(msgs);
                    setMessagePagination(streamSessionId, hasOlderMessages, nextBeforeId, msgs);
                    if (legacy) setTerminalReply(); // Legacy stream has no run identity.
                  }
                  if (Object.keys(newProcessDataMap).length > 0) {
                    setProcessDataMap(prev => ({ ...prev, ...newProcessDataMap }));
                  }
                }
                if (!activeStream && completedStreamOwner === singletonState && completedStreamResult && completedStreamResult.sessionId === streamSessionId) {
                  completedStreamResult = {
                    sessionId: streamSessionId,
                    runState: singletonState.runState,
                    messages: acceptMessages ? msgs : completedStreamResult.messages,
                    terminalReply: acceptMessages && legacy ? undefined : completedStreamResult.terminalReply,
                    processDataMap: { ...completedStreamResult.processDataMap, ...newProcessDataMap },
                  };
                }
              }
            } catch (error) {
              if (valid() && stillViewing() && denied(readStatus(error))) setRunIssue('denied');
            }
          }
        };

        if (!singletonState.runId && !recovered && isCurrentEpoch() && hasProcessData && streamSessionId) {
          const processDataJson = JSON.stringify(legacyProcessData({
            plan: singletonState.plan,
            thinkingLog: [...singletonState.thinkingLog],
            toolCalls: [...singletonState.toolCalls],
            reviewResult: singletonState.reviewResult,
          }));
          saveProcessData(streamSessionId, processDataJson).then(() => finalize()).catch(() => finalize());
        } else {
          finalize();
        }

        if (isViewingThisSession) setTimeout(() => {
          if (typeof document !== 'undefined' && document.activeElement === document.body && isCurrentEpoch() && mountedRef.current && viewVersionRef.current === finalizeVersion
            && currentSessionIdRef.current === streamSessionId) inputRef.current?.focus({ preventScroll: true });
        }, 100);
      },
      recovered,
      (run: aiApi.RecoverableChatRun) => {
        if (!isCurrentEpoch()) return;
        const fork = !recovered && !singletonState.runId && isIncidentReviewFork(currentSessionId, run);
        if (streamSessionId && run.sessionId !== streamSessionId && !fork) return;
        if (singletonState.runId && singletonState.runId !== run.runId) return;
        // A detached reader can still deliver the verified association. Its
        // captured revision is independent of the next composer's submission.
        if (draftRevision && accountId && accountId === targetAccountId && activeStream !== singletonState
          && !singletonState.runId && run.runId && run.sessionId
          && (!currentSessionId || currentSessionId === run.sessionId || fork)) {
          consumeChatDraft(accountId, currentSessionId, draftRevision);
        }
        if (activeStream !== singletonState) {
          // The local view may already be closed after a stop. The run ID can still arrive
          // later; send the best-effort server stop then instead of losing it.
          pendingRunStops.get(singletonState)?.();
          pendingRunStops.delete(singletonState);
          return;
        }
        // Only the verified submission receipt can assign a review to another session.
        // Keep the original transcript and execution targets out of the new chat.
        if (fork) {
          rememberReviewSession(run.sessionId);
          const viewingOriginal = isViewingRun() && submissionView === viewVersionRef.current;
          if (!viewingOriginal && attachedStreamRef.current === singletonState) {
            // A return to the original transcript is a new selection, not consent to navigate.
            detachStream();
            resetStreamingUI();
            setMessages(messages);
          }
          streamSessionId = run.sessionId;
          singletonState.sessionId = run.sessionId;
          singletonState.messages = [{ ...userMsg, sessionId: run.sessionId }];
          if (viewingOriginal) {
            currentSessionIdRef.current = run.sessionId;
            setCurrentSessionId(run.sessionId);
            setChatView(view => view + 1);
            setMessages(singletonState.messages);
            setMessagePagination(run.sessionId, false, null, []);
            setProcessDataMap({});
          }
          handleEvent({ type: 'SESSION', sessionId: run.sessionId });
        }
        if (!recovered || pendingTargetSubmission?.sessionId === run.sessionId) acceptTargetSubmission(run.sessionId, run);
        if (!recovered && singletonState.runId !== run.runId) {
          unsubmittedHistories.delete(singletonState);
          consumeSubmissionDraft();
          if (mountedRef.current) {
            setSubmitting(false);
            setSubmittedRun({ runId: run.runId, sessionId: run.sessionId });
          }
        }
        // Display identity only: a snapshot question can replace pre-reply waiting
        // only when it belongs to the run attached to this view.
        if (attachedStreamRef.current === singletonState && singletonState.runId !== run.runId) {
          setStreamingRunId(run.runId);
        }
        observeModelRun(run, !recovered && !singletonState.runId ? settleModel : undefined);
        singletonState.runId = run.runId;
        singletonState.runState = runStateOf(run);
        if (isViewingRun()) setRunState(singletonState.runState);
        singletonState.assistantMessageId = run.assistantMessageId;
        pendingRunStops.get(singletonState)?.();
        pendingRunStops.delete(singletonState);
      },
      (run: aiApi.RecoverableChatRun) => {
        if (!isCurrentEpoch()) return;
        // Bind the run identity before any view guard: a stop requested before run creation
        // must still reach the server after the local UI has already closed.
        singletonState.runId = run.runId;
        singletonState.assistantMessageId = run.assistantMessageId;
        if (activeStream !== singletonState) {
          pendingRunStops.get(singletonState)?.();
          pendingRunStops.delete(singletonState);
          return;
        }
        singletonState.content = '';
        singletonState.segments = [];
        singletonState.reasoningActive = undefined;
        singletonState.plan = null;
        singletonState.thinkingLog = [];
        singletonState.toolCalls = [];
        singletonState.pendingApprovals = [];
        singletonState.pendingPlatformOperations = EMPTY_PLATFORM_OPERATIONS;
        singletonState.agent = '';
        singletonState.stepDescription = '';
        singletonState.stepIndex = -1;
        singletonState.reviewResult = undefined;
        singletonState.parallelProgress = [];
        if (!hasPersistedRunMessage(singletonState)) {
          if (canReplaySnapshot(run)) {
            for (const { event } of run.events) handleEvent(event, 'replay');
          } else {
            singletonState.content = run.content;
            const presentation = run.presentationEvents ?? [];
            let cursor = 0;
            const appendTextThrough = (end: number) => {
              if (end > cursor) singletonState.segments = [...singletonState.segments,
                { kind: 'text', text: run.content.slice(cursor, end) }];
              cursor = end;
            };
            const ordered = presentation.some(event => Number.isInteger(event.replyTextOffset));
            if (!ordered) appendTextThrough(run.content.length);
            for (const event of presentation) {
              const offset = event.replyTextOffset;
              if (eventBelongsToSession(event, run.sessionId) && offset != null && Number.isInteger(offset)
                && offset >= cursor && offset <= run.content.length) appendTextThrough(offset);
              handleEvent(event, 'compact');
            }
            appendTextThrough(run.content.length);
          }
        }
        notifyStream(singletonState);
      },
      draftRevision,
      reconnecting => {
        if (!isCurrentEpoch() || activeStream !== singletonState || !!singletonState.recovering === reconnecting) return;
        singletonState.recovering = reconnecting;
        notifyStream(singletonState);
      },
      recovered ? undefined : submissionDraft.current?.fileEdits,
    );

    singletonState.controller = controller;
    abortRef.current = controller;
  }, [sessionEpoch, viewVersion, loading, loadingMessages, readingHistory, runIssue, runState, stopReceipt, clearTitleRefresh, currentSessionId, activeWorkspaceClusterId, provider, model,
    reasoningEffort, settleModel, observeModelRun, clearModelRun, enableTools, executionMode, activeConnector, selectedAgentKey, loadSessions, resetStreamingUI, attachToActiveStream,
    messages, setMessages, setMessagePagination, setTerminalReply, targetPreferencesLoaded, activeWorkspace, catalog,
    submissionPending, consumeSubmissionDraft, releaseSubmissionDraft, rememberReviewSession, detachStream, accountId, getDraft, isCurrentEditor, pinDraft, selectDraft, t]);

  useLayoutEffect(() => {
    recoverRunRef.current = (run, history) => {
      if (run.sessionId === currentSessionIdRef.current) void doSend('', { retryMessages: history, recovered: run });
    };
  }, [doSend]);

  const loadMessagesRef = useRef(loadMessages);
  useLayoutEffect(() => { loadMessagesRef.current = loadMessages; }, [loadMessages]);
  // A successful history fallback says nothing about execution. Verify on a
  // separate GET-only clock without replacing the transcript on each failure.
  useEffect(() => {
    if (!currentSessionId || !runIssue || runUnavailable || readingHistory || stopReceipt || admissionPending) return;
    const sessionId = currentSessionId;
    const version = viewVersionRef.current;
    const history = historyRequestRef.current;
    const controller = new AbortController();
    let timer: number | undefined;
    let checking = false;
    let delay = 1000;
    const current = () => !controller.signal.aborted && mountedRef.current && getSessionEpoch() === sessionEpoch
      && version === viewVersionRef.current && history === historyRequestRef.current
      && currentSessionIdRef.current === sessionId && !deletedSessions.has(sessionId);
    const schedule = () => {
      if (current() && !document.hidden && navigator.onLine) {
        timer = window.setTimeout(check, delay);
        delay = Math.min(15_000, delay * 2);
      }
    };
    async function check() {
      if (!current() || checking || document.hidden || !navigator.onLine) return;
      window.clearTimeout(timer);
      checking = true;
      setVerifyingRun(true);
      try {
        const response = await aiApi.getChatRecovery(sessionId, CHAT_HISTORY_PAGE_SIZE, controller.signal);
        if (!current()) return;
        if (denied(response.code)) { setRunIssue('denied'); return; }
        if (response.code === 200 && verifiedRecovery(sessionId, response.data)) {
          // Losing the current run's projection is not a terminal receipt.
          if (!runState || settledRun(runState) || response.data.run) {
            await loadMessagesRef.current(sessionId, terminalReplyRef.current, true, response.data);
            return;
          }
        }
      } catch (error) {
        if (!current()) return;
        if (denied(readStatus(error))) { setRunIssue('denied'); return; }
      } finally {
        checking = false;
        if (current()) setVerifyingRun(false);
      }
      schedule();
    }
    verifyNow.current = check;
    schedule();
    window.addEventListener('online', check);
    document.addEventListener('visibilitychange', check);
    return () => {
      controller.abort();
      window.clearTimeout(timer);
      setVerifyingRun(false);
      verifyNow.current = undefined;
      window.removeEventListener('online', check);
      document.removeEventListener('visibilitychange', check);
    };
  }, [currentSessionId, sessionEpoch, chatView, runIssue, runUnavailable, readingHistory, stopReceipt, admissionPending, runState]);
  const retryRun = useCallback(() => {
    if (sessionEpoch === getSessionEpoch() && currentSessionId === currentSessionIdRef.current
      && viewVersion === viewVersionRef.current && !runUnavailable && !admissionPending) verifyNow.current?.();
  }, [currentSessionId, sessionEpoch, viewVersion, runUnavailable, admissionPending]);
  const settledRunId = runState && settledRun(runState) ? runState.runId : undefined;
  useEffect(() => {
    if (runIssue || runUnavailable || stopReceipt) return;
    let timer: number | undefined;
    let reader: AbortController | undefined;
    const cancel = () => { window.clearTimeout(timer); reader?.abort(); };
    const handler = (native: Event) => {
      const detail = (native as CustomEvent<{ sessionId?: string; runId?: string | null; afterRunId?: string | null }>).detail;
      const targetSessionId = detail?.sessionId;
      if (!targetSessionId || targetSessionId !== currentSessionIdRef.current || sessionEpoch !== getSessionEpoch()
        || (settledRunId && detail.runId === settledRunId)) return;
      if (activeStream?.sessionId === targetSessionId && (!activeStream.runId || activeStream.runId === detail.runId)) return;
      cancel();
      const controller = new AbortController();
      reader = controller;
      const version = viewVersionRef.current;
      const historyVersion = historyRequestRef.current;
      const current = () => mountedRef.current && !controller.signal.aborted && sessionEpoch === getSessionEpoch()
        && currentSessionIdRef.current === targetSessionId && viewVersionRef.current === version && historyRequestRef.current === historyVersion;
      let attempts = 20;
      const retry = () => { if (current() && attempts-- > 0) timer = window.setTimeout(poll, 800); };
      const poll = () => {
        if (!current()) return;
        void aiApi.getChatRecovery(targetSessionId, CHAT_HISTORY_PAGE_SIZE, controller.signal).then(recovery => {
          if (!current()) return;
          if (denied(recovery.code)) {
            setRunIssue('denied');
            return;
          }
          const run = recovery?.data?.run;
          // afterRunId only attaches to a *new* run. When neither runId nor afterRunId
          // is known, reject WAITING_INPUT so we do not reattach to the suspended run.
          const isNewRun = run != null && run.runId !== settledRunId && (detail.afterRunId
            ? run.runId !== detail.afterRunId
            : !!detail.runId || run.status !== 'WAITING_INPUT');
          if (recovery.code === 200 && verifiedRecovery(targetSessionId, recovery.data)
              && run?.sessionId === targetSessionId && isNewRun && (!detail.runId || run.runId === detail.runId)) {
            void loadMessagesRef.current(targetSessionId, undefined, true, recovery.data);
          } else retry();
        }).catch(error => {
          if (!current()) return;
          if (denied(readStatus(error))) setRunIssue('denied');
          else retry();
        });
      };
      timer = window.setTimeout(poll, 200);
    };
    window.addEventListener('easyshell:chat-resumed', handler);
    return () => {
      cancel();
      window.removeEventListener('easyshell:chat-resumed', handler);
    };
  }, [chatView, sessionEpoch, stopReceipt, runIssue, runUnavailable, settledRunId]);

  useEffect(() => {
    if (currentSessionId && submittedRun?.sessionId === currentSessionId && 'acknowledgeChatSubmission' in aiApi) {
      aiApi.acknowledgeChatSubmission(currentSessionId, submittedRun.runId);
    }
  }, [currentSessionId, submittedRun]);

  const loadSubmission = useCallback(async (controller: AbortController, action: 'recover' | 'check' | 'retire') => {
    const epoch = getSessionEpoch();
    const version = viewVersionRef.current;
    const resolve = action !== 'recover';
    const pending = pendingChatDraft();
    const owner = getDraft().accountId;
    const settleSubmissionDraft = (revision?: string) => {
      const local = submissionDraft.current;
      // An older marker can block a later POST before admission. Recovering the
      // older request must reveal the blocked draft, never consume it.
      if (local && pending && (pending.accountId !== local.accountId || pending.sessionId !== local.sessionId
        || pending.revision !== local.revision)) releaseSubmissionDraft();
      if (pending && revision !== pending.revision) return;
      if (submissionDraft.current) {
        consumeSubmissionDraft();
        return local;
      }
      if (pending && revision) consumeChatDraft(pending.accountId, pending.sessionId, revision);
    };
    const valid = () => !controller.signal.aborted && mountedRef.current && epoch === getSessionEpoch()
      && (!owner || owner === getDraft().accountId);
    try {
      let releasedDraft: aiApi.ReleasedChatSubmission | undefined;
      const onRelease = (draft: aiApi.ReleasedChatSubmission) => { releasedDraft = draft; };
      const run = resolve
        ? await aiApi.resolveChatSubmission(controller.signal, onRelease, action === 'retire')
        : await aiApi.recoverChatSubmission(controller.signal, onRelease);
      if (!valid()) return;
      setSubmissionCanRetire(false);
      if (releasedDraft?.unavailable) {
        settleSubmissionDraft(releasedDraft.unavailable.draftRevision);
        pendingTargetSubmission = null;
        setSubmissionPending(false);
        if (version === viewVersionRef.current) message.info(t('workspace.runAccess.denied'));
        return;
      }
      if (!run) {
        // Same-view failures already have their files in memory. After reload, fetch
        // metadata by opaque ID and only restore files still available to this draft.
        const currentDraft = getDraft();
        if (releasedDraft && !submissionDraft.current && !attachmentsRef.current.length
          && (!pending || (pending.accountId === currentDraft.accountId && pending.sessionId === currentDraft.sessionId
            && pending.revision === currentDraft.revision && (pending.revision || (!currentDraft.value && !currentDraft.dirty))))
          && (releasedDraft.sessionId ?? null) === currentSessionIdRef.current) {
          const draftSession = currentSessionIdRef.current;
          const draftVersion = currentDraft.version;
          const generation = attachmentGenerationRef.current;
          const ids = [...new Set(releasedDraft.attachmentIds)].slice(0, MAX_CHAT_ATTACHMENTS);
          const originalIds = ids.map(id => id.replace(/^reuse:/, ''));
          const uploads = await Promise.allSettled(originalIds.map(id => getChatAttachment(id, controller.signal)));
          if (!valid()) return;
          if (currentSessionIdRef.current === draftSession && generation === attachmentGenerationRef.current && draftVersion === getDraft().version
            && !attachmentsRef.current.length) {
            const restored = uploads.flatMap((upload, index): PendingChatAttachment[] => {
              if (upload.status !== 'fulfilled' || upload.value.code !== 200) return [];
              const attachment = upload.value.data;
              const reused = originalIds[index] !== ids[index];
              return attachment?.id === originalIds[index] && (reused || (!attachment.messageId
                && (!attachment.sessionId || attachment.sessionId === draftSession)))
                && ['TEXT_EXTRACTED', 'IMAGE_READY'].includes(attachment.parseStatus)
                ? [{ key: newIdempotencyKey(), name: attachment.name, status: 'ready', attachment, ...(reused ? { reused } : {}) }] : [];
            });
            updateAttachments(restored);
            if (restored.length !== ids.length) message.warning(t('chat.attachments.uploadFailed'));
          }
        }
        if (resolve || releasedDraft) {
          releaseSubmissionDraft();
          message.info(t(releasedDraft?.retired ? 'workspace.submission.retired' : 'workspace.submission.released'));
        }
        setSubmissionPending(false);
        return;
      }
      const revision = 'associatedChatDraftRevision' in aiApi ? aiApi.associatedChatDraftRevision(run) : undefined;
      const submitted = settleSubmissionDraft(revision);
      if (submitted?.settleModel && matchesSubmissionTarget(submitted.sessionId, run)) {
        observeModelRun(run, submitted.settleModel);
      }
      const current = currentSessionIdRef.current;
      // Automatic recovery must not change an explicit route or navigation that won the race.
      if (version !== viewVersionRef.current && current !== run.sessionId
        || !resolve && current && current !== run.sessionId) {
        setSubmissionPending(true);
        return;
      }
      if (run.reviewFork) rememberReviewSession(run.sessionId);
      acceptTargetSubmission(run.sessionId, run);
      setSubmittedRun({ runId: run.runId, sessionId: run.sessionId });
      setSubmissionPending(false);
      if (current !== run.sessionId) {
        if (!current && submitted?.sessionId === null && submitted.inputVersion != null
          && submitted.generation === attachmentGenerationRef.current) selectDraft(run.sessionId, true);
        handleSelectSession(run.sessionId);
      } else if (activeStream?.runId !== run.runId && !loadingMessages) {
        void loadMessages(run.sessionId, undefined, true);
      }
    } catch (error) {
      if (valid()) {
        setSubmissionPending(true);
        if ('ChatSubmissionError' in aiApi && error instanceof aiApi.ChatSubmissionError && error.canRetire) {
          setSubmissionCanRetire(true);
        }
      }
    } finally {
      if (submissionCheck.current === controller) {
        submissionCheck.current = null;
        if (valid()) setSubmissionChecking(false);
      }
    }
  }, [consumeSubmissionDraft, getDraft, handleSelectSession, loadMessages, loadingMessages, releaseSubmissionDraft,
    rememberReviewSession, observeModelRun, selectDraft, t, updateAttachments]);
  const loadSubmissionRef = useRef(loadSubmission);
  useLayoutEffect(() => { loadSubmissionRef.current = loadSubmission; }, [loadSubmission]);

  useEffect(() => {
    if (!('recoverChatSubmission' in aiApi) || activeStream) return;
    const controller = new AbortController();
    submissionCheck.current = controller;
    void loadSubmissionRef.current(controller, 'recover');
    return () => {
      controller.abort();
      if (submissionCheck.current === controller) submissionCheck.current = null;
    };
  }, [sessionEpoch]);

  const handleResolveSubmission = useCallback((action: 'check' | 'retire' = 'check') => {
    if (submissionCheck.current || activeStream || sessionEpoch !== getSessionEpoch()) return;
    if (action === 'retire' && !submissionCanRetire) return;
    const controller = new AbortController();
    submissionCheck.current = controller;
    setSubmissionChecking(true);
    void loadSubmissionRef.current(controller, action);
  }, [sessionEpoch, submissionCanRetire]);

  // Captured text may follow a synchronous edit in the same event. Reject
  // callbacks retained across a committed edit, even when the text is identical.
  const renderedVersion = useRef(inputVersion);
  useLayoutEffect(() => { renderedVersion.current = inputVersion; }, [inputVersion]);
  const handleSend = useCallback((initialApproval?: AiChatRequest['autoApprove'], cancelQuestion?: AiChatRequest['cancelQuestion']) => {
    if (getDraft().version !== inputVersion || attachmentsRef.current !== attachments) return;
    const hasText = !!inputValue.trim();
    if (!hasText && !attachments.some(item => item.status === 'ready')) return;
    doSend(hasText ? inputValue : t('chat.attachments.defaultPrompt'), { composer: true, initialApproval, cancelQuestion });
  }, [getDraft, inputVersion, inputValue, attachments, doSend, t]);

  /** Send a captured composer text without waiting for the controlled input to re-render. */
  const handleSendText = useCallback((text: string) => {
    if (!text.trim() || renderedVersion.current !== inputVersion || attachmentsRef.current !== attachments) return;
    const draft = getDraft();
    if (draft.version !== inputVersion && draft.value !== text) return;
    doSend(text, { composer: true });
  }, [getDraft, inputVersion, attachments, doSend]);

  const deliveryCurrent = useCallback(() => mountedRef.current && sessionEpoch === getSessionEpoch()
    && !!accountId && accountId === targetAccountId && deliveryGeneration === attachmentGenerationRef.current
    && currentSessionIdRef.current === currentSessionId, [sessionEpoch, accountId, deliveryGeneration, currentSessionId]);
  const readDeliveries = useCallback(() => ({
    accountId, currentSessionId, chatView,
    items: currentSessionId && accountId ? deliveryStore(accountId, currentSessionId).read() : [],
  }), [accountId, currentSessionId, chatView]);
  const [deliverySnapshot, setDeliverySnapshot] = useState(readDeliveries);
  const refreshDeliveries = useCallback(() => setDeliverySnapshot(readDeliveries()), [readDeliveries]);
  const sameView = deliverySnapshot.accountId === accountId && deliverySnapshot.currentSessionId === currentSessionId
    && deliverySnapshot.chatView === chatView;
  if (!sameView) setDeliverySnapshot(readDeliveries());
  const deliveries = sameView ? deliverySnapshot.items : [];
  useLayoutEffect(() => subscribeDraftReceipts((owner, sessionId) => {
    if (owner !== accountId || sessionEpoch !== getSessionEpoch()) return;
    if (sessionId === currentSessionIdRef.current) refreshDeliveries();
  }), [accountId, sessionEpoch, refreshDeliveries]);
  // Edits to text or files release the pin. The frozen message may be a localized
  // attachment prompt or a request trimmed by an older client.
  const draftDelivery = deliveries.find(item => item.revision === inputRevision);
  const discardDelivery = useCallback((key: string) => {
    if (!deliveryCurrent() || !accountId || !currentSessionId || deliveryFlight.current?.key === key) return;
    try {
      deliveryStore(accountId, currentSessionId).remove(key);
      refreshDeliveries();
    } catch { message.error(t('common.error')); }
  }, [deliveryCurrent, accountId, currentSessionId, refreshDeliveries, t]);

  // Both modes reserve the same synchronous slot. A retry is always the frozen
  // request, even if the original run has since ended or the page was reloaded.
  const handleFollowUp = useCallback(async (mode: FollowUpMode, request: AiChatRequest, workspaceRunId?: string): Promise<AiChatQueueItem | null> => {
    const sessionId = currentSessionId;
    if (!sessionId || !accountId || !deliveryCurrent() || deliveryFlight.current?.generation === deliveryGeneration
      || !request.message?.trim() || request.connectorId || request.cancelQuestion || request.autoApprove || request.incidentRef
      || (request.sessionId && request.sessionId !== sessionId) || runIssue || stopReceipt || readingHistory) return null;
    if (!request.deliveryKey && (renderedVersion.current !== inputVersion || attachmentsRef.current !== attachments)) return null;
    const resource = resourceSessionRef.current;
    if (resource && (resource.sessionId !== sessionId || resource.status === 'loading' || resource.status === 'blocked'
      || (resource.status === 'bound' && !resource.conversationAvailable))) return null;
    const store = deliveryStore(accountId, sessionId);
    try {
      const saved = store.read();
      const currentDraft = getDraft();
      let intent = request.deliveryKey
        ? saved.find(item => item.request.deliveryKey === request.deliveryKey)
        : saved.find(item => item.revision === currentDraft.revision);
      if (!intent) {
        if (request.deliveryKey || currentDraft.transient || attachmentsRef.current.some(item => item.status !== 'ready')) return null;
        const own = activeStream?.sessionId === sessionId ? activeStream.runState : runState;
        const expectedRunId = own?.sessionId === sessionId && own.status === 'RUNNING' ? own.runId : workspaceRunId;
        if (mode === 'steer' && (!expectedRunId?.trim() || (workspaceRunId && workspaceRunId !== expectedRunId))) return null;
        if (request.expectedRunId !== undefined) return null;
        const text = currentDraft.value;
        if (text.trim() ? text !== request.message : !attachmentsRef.current.length) return null;
        const files = submissionAttachmentIds(attachmentsRef.current);
        intent = {
          mode, revision: newIdempotencyKey(), attachmentKeys: attachmentsRef.current.map(item => item.key),
          request: { ...request, sessionId, deliveryKey: newIdempotencyKey(),
            ...(mode === 'steer' ? { expectedRunId } : {}),
            ...(files.length ? { attachmentIds: files } : {}) },
        };
        // Failure to save the ID must fail before POST, not leave an unrepeatable request.
        store.add(intent);
        pinDraft(intent.revision, false);
      }
      const delivery: FollowUpDelivery = intent;
      // Never backfill a saved steer from the currently visible run. Old or
      // malformed records without a binding cannot safely be sent as new work.
      const origin = delivery.request.expectedRunId;
      if (delivery.mode === 'steer' ? typeof origin !== 'string' || !origin.trim() : origin !== undefined) return null;
      if (request.deliveryKey && (request.expectedRunId !== origin || mode !== delivery.mode)) return null;
      const flight = { generation: deliveryGeneration, key: delivery.request.deliveryKey };
      deliveryFlight.current = flight;
      setDeliveryState({ generation: deliveryGeneration, pending: flight.key });
      refreshDeliveries();
      const response = delivery.mode === 'steer'
        ? await steerChat(sessionId, delivery.request)
        : await aiApi.enqueueChatQueue(delivery.request);
      if (sessionEpoch !== getSessionEpoch() || accountId !== targetAccountId) return null;
      if (response.code !== 200 || !Number.isSafeInteger(response.data?.id) || response.data.id <= 0 || response.data.sessionId !== sessionId) {
        if (deliveryCurrent() && deliveryFlight.current === flight) {
          message.error(visibleError(t, response.message, t('workspace.queue.failed')));
        }
        return null;
      }
      store.settle(delivery);
      if (!deliveryCurrent() || deliveryFlight.current !== flight) return null;
      if (delivery.attachmentKeys.length) {
        updateAttachments(attachmentsRef.current.filter(item => !delivery.attachmentKeys.includes(item.key)));
      }
      return response.data;
    } catch {
      if (deliveryCurrent()) message.error(t(mode === 'steer' ? 'workspace.steerFailed' : 'workspace.queue.failed'));
      return null;
    } finally {
      if (deliveryCurrent() && deliveryFlight.current?.generation === deliveryGeneration) {
        deliveryFlight.current = null;
        setDeliveryState({ generation: deliveryGeneration });
        refreshDeliveries();
      }
    }
  }, [accountId, currentSessionId, deliveryCurrent, deliveryGeneration, runIssue, runState, stopReceipt, readingHistory,
    inputVersion, attachments, getDraft, pinDraft, sessionEpoch, updateAttachments, refreshDeliveries, t]);
  const handleSteer = useCallback((request: AiChatRequest, workspaceRunId?: string) => handleFollowUp('steer', request, workspaceRunId), [handleFollowUp]);

  /** Explicit one-click continuation after a human approves a blocked shell action. */
  const handleContinueAfterApproval = useCallback(() => {
    if (!mountedRef.current || activeStream || loading || !currentSessionIdRef.current) return;
    void doSend(t('workspace.approvalContinuePrompt'));
  }, [doSend, loading, t]);

  const handleRetry = useCallback((cancelQuestion?: AiChatRequest['cancelQuestion']) => {
    if (messages !== messagesRef.current) return;
    const lastUserIndex = messages.length - 1 - [...messages].reverse().findIndex(m => m.role === 'user');
    if (lastUserIndex < messages.length) {
      doSend(messages[lastUserIndex].content, { retryMessages: messages.slice(0, lastUserIndex + 1), cancelQuestion });
    }
  }, [messages, doSend]);

  const handleStop = useCallback(() => {
    if (!activeStream || attachedStreamRef.current !== activeStream) return;
    const stoppedStream = activeStream;
    if ('recoverChatSubmission' in aiApi && !stoppedStream.runId) {
      // Without a run identity, a stop by session could target somebody else's run.
      // Detach the reader and let the ledger establish what happened to this send.
      stoppedStream.controller?.abort();
      activeStream = null;
      detachStream();
      if (completedStreamOwner === stoppedStream) completedStreamResult = completedStreamOwner = null;
      setMessages(unsubmittedHistories.get(stoppedStream) ?? []);
      resetStreamingUI();
      setSubmitting(false);
      setSubmissionPending(true);
      return;
    }
    const epoch = getSessionEpoch();
    const stoppedVersion = viewVersionRef.current + 1;
    const cancelOpenTools = () => {
      // The server stop is best-effort: close the local UI immediately and never leave a
      // spinner forever. Late server events for this stream are ignored by the finish path.
      stoppedStream.toolCalls = stoppedStream.toolCalls.map(call =>
        call.toolResult === undefined && call.partStatus !== 'COMPLETED' && call.partStatus !== 'FAILED'
          ? { ...call, partStatus: 'CANCELLED' as const }
          : call);
      stoppedStream.segments = stoppedStream.segments.map(segment =>
        segment.kind === 'tool' && segment.call.toolResult === undefined
          && segment.call.partStatus !== 'COMPLETED' && segment.call.partStatus !== 'FAILED'
          ? { ...segment, call: { ...segment.call, partStatus: 'CANCELLED' as const } }
          : segment);
    };
    const finishStop = () => {
      if (epoch !== getSessionEpoch() || activeStream !== stoppedStream) return;
      viewVersionRef.current++;
      stoppedStream.isStreaming = false;
      cancelOpenTools();
      const msgId = Date.now() + 1;
      const stoppedMessages = [...stoppedStream.messages];
      const stoppedMessage: AiChatMessage | undefined = hasPersistedRunMessage(stoppedStream) ? undefined : {
        id: msgId, sessionId: stoppedStream.sessionId, role: 'assistant',
        toolResults: liveToolResults(stoppedStream.toolCalls),
        content: (stoppedStream.content || '') + '\n\n*[' + t('chat.stopped') + ']*',
        createdAt: nextOptimisticCreatedAt(stoppedStream.messages),
      };
      if (stoppedMessage) stoppedMessages.push(stoppedMessage);
      const processDataMap: Record<number, ProcessData> = {};
      if (stoppedStream.plan || stoppedStream.thinkingLog.length || stoppedStream.toolCalls.length) {
        processDataMap[msgId] = { plan: stoppedStream.plan, thinkingLog: [...stoppedStream.thinkingLog], toolCalls: [...stoppedStream.toolCalls], toolResults: liveToolResults(stoppedStream.toolCalls) };
      }
      const result: CompletedStreamResult = { sessionId: stoppedStream.sessionId, runState: stoppedStream.runState,
        messages: stoppedMessages, processDataMap,
        terminalReply: terminalReplyFromStream(stoppedStream, stoppedMessage) };
      streamResults.set(stoppedStream, result);
      completedStreamResult = result;
      completedStreamOwner = stoppedStream;
      notifyStreamNow(stoppedStream);
      activeStream = null;
      stoppedStream.controller?.abort();
    };
    if (!('stopChatRun' in aiApi)) { finishStop(); return; }
    if (stoppingStreams.has(stoppedStream)) return;
    stoppingStreams.add(stoppedStream);
    const requestStop = () => {
      const runId = stoppedStream.runId;
      if (!runId || epoch !== getSessionEpoch()) return;
      const receipt = aiApi.stopChatRun(runId).then(res => {
        if (res.code !== 200) throw new Error(res.message);
        return true;
      }).catch(() => {
        if (epoch === getSessionEpoch() && mountedRef.current && stoppedVersion === viewVersionRef.current && completedStreamOwner === stoppedStream
          && currentSessionIdRef.current === stoppedStream.sessionId) message.error(t('common.error'));
        return false;
      }).finally(() => stoppingStreams.delete(stoppedStream));
      stoppedStream.runState = { sessionId: stoppedStream.sessionId, runId, status: 'STOPPING', finalized: false };
      stopReceipts.set(stoppedStream.runState, receipt);
    };
    if (stoppedStream.runId) {
      requestStop();
    } else if ('stopChatSession' in aiApi && stoppedStream.sessionId) {
      // The server may already have accepted the stream while the client has not received
      // its runId. Aborting the transport drops that late response, so stop by session.
      void aiApi.stopChatSession(stoppedStream.sessionId).catch(() => {
        if (epoch === getSessionEpoch() && mountedRef.current && stoppedVersion === viewVersionRef.current
          && currentSessionIdRef.current === stoppedStream.sessionId) message.error(t('common.error'));
      });
    } else {
      pendingRunStops.set(stoppedStream, requestStop);
    }
    finishStop();
  }, [detachStream, resetStreamingUI, setMessages, t]);

  const handleSuggestedPrompt = useCallback((text: string, initialApproval?: AiChatRequest['autoApprove'], cancelQuestion?: AiChatRequest['cancelQuestion']) => {
    doSend(text, { initialApproval, cancelQuestion });
  }, [doSend]);

  const handleKeyDown = useCallback((e: React.KeyboardEvent, initialApproval?: AiChatRequest['autoApprove']) => {
    if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent?.isComposing && e.nativeEvent?.keyCode !== 229) {
      e.preventDefault();
      if (!e.repeat) handleSend(initialApproval);
    }
  }, [handleSend]);

  const handlePlatformOperation = useCallback(async (operationId: string, decision: 'confirm' | 'reject') => {
    const stream = attachedStreamRef.current;
    if (!currentSessionId || !stream || activeStream !== stream || stream.sessionId !== currentSessionId
      || currentSessionIdRef.current !== currentSessionId
      || !stream.pendingPlatformOperations?.some(item => item.operationId === operationId)) return;
    const pendingDecisions = platformDecisionsInFlight.get(stream) ?? new Set<string>();
    if (pendingDecisions.has(operationId)) return;
    pendingDecisions.add(operationId);
    platformDecisionsInFlight.set(stream, pendingDecisions);
    const epoch = getSessionEpoch();
    const valid = () => epoch === getSessionEpoch() && activeStream === stream;
    const visible = () => valid() && mountedRef.current && attachedStreamRef.current === stream
      && currentSessionIdRef.current === stream.sessionId;
    setApprovalLoading(true);
    try {
      const result = await decidePlatformOperation(currentSessionId, operationId, decision);
      if (!valid()) return;
      const retired = result.errorCode === 'PLATFORM_OPERATION_NOT_PENDING';
      if (result.code === 200 || retired) {
        decisionAcksFor(stream).platformOperations.add(operationId);
        stream.pendingPlatformOperations = stream.pendingPlatformOperations?.filter(item => item.operationId !== operationId) ?? EMPTY_PLATFORM_OPERATIONS;
        if (visible()) setPendingPlatformOperations(stream.pendingPlatformOperations);
        notifyStream(stream);
        if (retired && visible()) message.warning(t('workspace.platformOperation.noLongerPending'));
      } else if (visible()) message.error(t('common.error'));
    } catch {
      if (visible()) message.error(t('common.error'));
    } finally {
      pendingDecisions.delete(operationId);
      if (visible() && !pendingDecisions.size) setApprovalLoading(false);
    }
  }, [currentSessionId, t]);

  return {
    token,
    accountId, sessions, currentSessionId, loadingSessions,
    activeWorkspaceClusterId, setActiveWorkspaceClusterId,
    messages, loading, loadingMessages, pendingMessages,
    runState, recovering, runIssue, runUnavailable, verifyingRun, retryRun, withdrawTranscript, readingHistory, stopPending: !!stopReceipt,
    hasOlderMessages, loadingOlderMessages, oldestMessageId, loadOlderMessages,
    compaction,
    addPendingOutgoing, markPendingOutgoing, removePendingOutgoing, reconcileQueue,
    inputValue, setInputValue, setTransientInputValue,
    inputVersion, deliveries, draftDelivery, discardDelivery, handleFollowUp,
    deliveryPending,
    submitting, submissionPending, submissionCanRetire, submissionChecking, handleResolveSubmission,
    attachments, attachmentsUploading: attachments.some(item => item.status === 'uploading'),
    handleAddAttachments, handleReuseAttachments, handleRemoveAttachment,
    provider, model, setModel, reasoningEffort, setReasoningEffort, enableTools, setEnableTools,
    connectorId: activeConnector?.id, connectorAllowed, setConnectorId, consumeConnector, rememberReviewSession,
    reviewOnly: !!currentSessionId && (!!session?.reviewOnly || reviewSessions.has(currentSessionId)),
    opsSession, securityInvestigation, findingGeneration,
    executionMode, setExecutionMode,
    agentKey, setAgentKey, agentOptions, defaultAgentKey, agentSettingsStatus,
    selectedTargetIds, setSelectedTargetIds, targetTreeData, loadingTargets, hosts: catalog?.hosts ?? [], targetsStatus, activeWorkspace,
    targetSelectionMode, resetTargetSelection, targetPersistence: targetSelection.persistence, setTargetPersistence,
    targetPreferencesLoading: !targetPreferencesLoaded,
    liveReply: liveReplyStore.reader, terminalReply, acceptTerminalContext, streamingHasDelegate, streamingPlan, streamingStepIndex,
    streamingThinkingLog, streamingAgent, streamingStepDescription,
    streamingToolCalls, streamingRunId, isStreaming, pendingApprovals, pendingPlatformOperations, approvalLoading, decidingApprovalTaskIds,
    reviewResult, parallelProgress,
    processDataMap,
    chatView, inputRef,
    handleSelectSession, handleNewChat, handleDeleteSession, handleUpdateSession,
    reloadCurrentSessionHistory,
    handleProviderChange, handleCopyMessage, handleSend, handleSendText, handleSteer, handleContinueAfterApproval, handleRetry,
    handleStop, handleSuggestedPrompt, handleKeyDown,
    handleApprove, handleReject, recordLiveApproval,
    handlePlatformOperation,
    hoveredMsgId, setHoveredMsgId,
  };
}
