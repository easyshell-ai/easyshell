import { useState, useEffect, useLayoutEffect, useRef, useCallback, useMemo, useReducer, useSyncExternalStore } from 'react';
import { Input, message, theme } from 'antd';
import { useTranslation } from 'react-i18next';
import { operationError, visibleError } from '../i18n/visibleError';
import { deleteChatSession, updateChatSession, steerChat, decidePlatformOperation } from '../api/ai';
import { createChatSessionList } from './chatSessionList';
import type { ChatContextView } from '../api/chatContext';
import * as aiApi from '../api/ai';
import * as agentApi from '../api/agent';
import { useChatAccount } from './useChatAccount';
import { useChatModelSelection } from './useChatModelSelection';
export type { ReasoningEffort } from './useChatModelSelection';
import { useChatComposerDraft } from './useChatComposerDraft';
import { newIdempotencyKey } from '../utils/idempotencyKey';
import { copyText } from '../utils/copyText';
import { markRecentSession } from '../utils/recentSessions';
import { consumeChatDraft, pendingChatDraft, readChatDraft, subscribeDraftReceipts, writeChatDraft } from '../utils/chatDraft';
import { deliveryStore, type FollowUpDelivery, type FollowUpMode } from './chatDelivery';
import { hasResourceDirective, splitDraftResources } from '../utils/chatResources';
import { isConnectorSelection, validConnectorQuery } from '../api/availableConnectors';
import { getChatAttachment, hasStoredOriginal, MAX_CHAT_ATTACHMENTS, submissionAttachmentIds, uploadChatAttachment, uploadPreview,
  validateChatAttachment, type LibraryUpload, type PendingChatAttachment } from '../api/chatAttachments';
import type { WorkspaceAgentKey } from '../api/agent';
import { useChatTargets, validChatTargets } from './useChatTargets';
import { getSessionEpoch } from '../api/request';
import { isIncidentReviewFork, matchesSubmissionTarget } from '../api/chatEvidence';
import type { AiChatSession, AiChatMessage, AiChatRequest, AiToolCall, ExecutionPlan } from '../types';
import type { AiChatCompaction, ApprovalRequest, PendingChatMessage, PlatformOperationRequest, ProcessData, ChatRecoverySnapshot, ChatRunSnapshot, ChatRunState, TerminalChatReply } from '../pages/ai/chat/types';
import type { AiChatQueueItem } from '../api/ai';
import { completeNotification, isNotificationReview } from '../pages/ai/chat/notificationReview';
import { denied, readStatus, settledRun, verifiedRecovery } from '../pages/ai/chat/chatLifecycle';
import type { RunIssue } from '../pages/ai/chat/types';
import { filterPendingMessages } from '../pages/ai/chat/timeline';
import { createLiveReplyStore } from '../pages/ai/chat/liveReplyStore';
import { findTerminalAssistant } from '../pages/ai/chat/terminalReply';
import { uniqueWorkflowDraftResults } from '../pages/ai/chat/workflowToolResult';
import { chatRuntime as runtime, type HistoryPage, type SubmissionDraft } from './chatRuntime';
import { createChatStream, mergeRecoveryLinks, runStateOf, type ChatStream } from './chatStream';
import { nextOptimisticCreatedAt } from './chatProjection';
import { canSubmit, composeTurn, sameIds, turnTargets, validReferences, type ChatAdmission } from './chatTurn';

// Client-written processData is presentation only: explicitly project legacy fields.
function legacyProcessData(value: ProcessData): ProcessData {
  return {
    plan: value.plan ?? null,
    thinkingLog: Array.isArray(value.thinkingLog) ? value.thinkingLog : [],
    toolCalls: Array.isArray(value.toolCalls) ? value.toolCalls.map(tc => ({
      toolCallId: tc.toolCallId, toolName: tc.toolName, toolArgs: tc.toolArgs, toolResult: tc.toolResult,
    })) : [],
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

function settledHistory(run: ChatRunSnapshot, history: AiChatMessage[]) {
  if (!settledRun(run) || ['INTERRUPTED', 'UNKNOWN'].includes(run.status)) return false;
  const saved = findTerminalAssistant(history, run.sessionId, run.assistantMessageId);
  return !!saved && (!!saved.content || !!saved.segments?.length || !run.content);
}

const CHAT_HISTORY_PAGE_SIZE = 50;
const COMPACTION_POLL_INTERVAL_MS = 2_000;

function historyPage(messages: AiChatMessage[], { revision, appendBaseRevision, nextBeforeId: cursor }: {
  revision: number; appendBaseRevision?: number | null; nextBeforeId?: number | null;
}, hasMore: boolean): HistoryPage {
  if (!Array.isArray(messages) || (hasMore && (!Number.isSafeInteger(revision) || revision < 0
    || !Number.isSafeInteger(cursor) || cursor == null || cursor <= 0 || cursor !== messages[0]?.id))) throw new Error('Invalid history page');
  return { messages, revision, appendBaseRevision, nextBeforeId: hasMore ? cursor ?? null : null };
}

function historyProcesses(sessionId: string, messages: AiChatMessage[]) {
  const processes: Record<number, ProcessData> = {};
  for (const msg of messages) {
    if (msg.role !== 'assistant' || msg.sessionId !== sessionId) continue;
    const parsed = historyProcessData(msg);
    if (parsed) processes[msg.id] = parsed;
  }
  return processes;
}

function cacheSessionTranscript(
  sessionId: string,
  epoch: number,
  page: HistoryPage,
  processDataMap: Record<number, ProcessData>,
) {
  runtime.transcripts.delete(sessionId);
  runtime.transcripts.set(sessionId, { ...page, epoch, processDataMap });
  if (runtime.transcripts.size > 30) {
    const oldest = runtime.transcripts.keys().next().value;
    if (oldest) runtime.transcripts.delete(oldest);
  }
}

function mergeCachedOlderPages(sessionId: string, epoch: number, page: HistoryPage): HistoryPage {
  const cached = runtime.transcripts.get(sessionId);
  if (!cached || cached.epoch !== epoch || page.nextBeforeId == null) return page;
  if (cached.revision !== page.revision) {
    // The server certifies an unbroken run of appends after this base. A
    // revert, restore or commit moves the base past the previously read page.
    const base = page.appendBaseRevision;
    if (base == null || !Number.isSafeInteger(base) || base < 0 || !Number.isSafeInteger(cached.revision)
      || base > cached.revision || cached.revision >= page.revision
      || cached.messages.some(row => row.sessionId !== sessionId) || page.messages.some(row => row.sessionId !== sessionId)) return page;
  }
  // Even an append-only history can advance by more than one page. Require
  // the entire cached suffix to overlap the incoming prefix in server order.
  const boundary = cached.messages.findIndex(row => row.id === page.nextBeforeId);
  if (boundary <= 0 || cached.messages.length - boundary > page.messages.length) return page;
  for (let index = boundary; index < cached.messages.length; index++) {
    const previous = cached.messages[index];
    const incoming = page.messages[index - boundary];
    if (previous.id !== incoming.id || previous.sessionId !== incoming.sessionId
      || previous.contextOrdinal !== incoming.contextOrdinal) return page;
  }
  return { ...page, messages: [...cached.messages.slice(0, boundary), ...page.messages], nextBeforeId: cached.nextBeforeId };
}

async function requestHistoryPage(sessionId: string, cursor?: { beforeId: number; expectedRevision: number }) {
  const { code, data } = await aiApi.getChatMessagesPage(sessionId, { ...cursor, limit: CHAT_HISTORY_PAGE_SIZE });
  if (code !== 200 || !data) throw { code };
  return historyPage(data.items, data, data.hasMore);
}

async function loadNewestHistoryPage(sessionId: string): Promise<HistoryPage | null> {
  try {
    return await requestHistoryPage(sessionId);
  } catch (error) { if (denied(readStatus(error))) throw error; }
  try {
    const recovery = await aiApi.getChatRecovery(sessionId, CHAT_HISTORY_PAGE_SIZE);
    if (denied(recovery?.code)) throw recovery;
    if (recovery?.code === 200 && recovery.data?.sessionId === sessionId
      && typeof recovery.data.hasMoreMessages === 'boolean') {
      return historyPage(recovery.data.messages, recovery.data, recovery.data.hasMoreMessages);
    }
  } catch (error) { if (denied(readStatus(error))) throw error; }
  return null;
}

const EMPTY_PLATFORM_OPERATIONS: PlatformOperationRequest[] = [];
const EMPTY_PARALLEL_PROGRESS: NonNullable<ChatStream['parallelProgress']> = [];

const { submission } = runtime;

function rememberReleasedFiles(draft: Pick<SubmissionDraft, 'accountId' | 'sessionId' | 'workspaceClusterId' | 'revision'>,
  ids: string[] | undefined) {
  if (!draft.accountId || !draft.revision || !ids?.length) return;
  const slot = draft.sessionId ?? draft.workspaceClusterId ?? null;
  const saved = readChatDraft(draft.accountId, slot);
  if (saved?.revision !== draft.revision) return;
  writeChatDraft(draft.accountId, slot, saved.value, saved.revision, saved.targetIds, ids);
}

type StreamStart = {
  request: AiChatRequest;
  userMessage: AiChatMessage;
  draft: SubmissionDraft;
  recovered?: never;
} | {
  recovered: ChatRunSnapshot;
  persistedAssistantId?: number;
  request?: never;
  draft?: never;
};

export function useAiChat(options?: { resourceSession?: ChatAdmission; draftRoute?: string; projectId?: number | null }) {
  // Read admission at dispatch time, including from callbacks retained by children.
  const resourceSessionRef = useRef(options?.resourceSession);
  const draftRoute = useRef(options?.draftRoute);
  useLayoutEffect(() => {
    resourceSessionRef.current = options?.resourceSession;
    draftRoute.current = options?.draftRoute;
  }, [options?.resourceSession, options?.draftRoute]);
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
      afterLiveReply: pendingState === 'queued' || runtime.active?.sessionId === sessionId,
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
  const [accountRevision, setAccountRevision] = useState(0);
  const deferredSelection = useRef<string | null>(null);
  const accountId = useChatAccount(sessionEpoch);
  const [, refreshTargets] = useState(0);
  useLayoutEffect(() => {
    const unsubscribe = runtime.targets.subscribe(() => refreshTargets(value => value + 1));
    if (accountId && sessionEpoch === getSessionEpoch()) runtime.bind(accountId);
    return unsubscribe;
  }, [sessionEpoch, accountId]);
  const session = sessions.find(item => item.id === currentSessionId);
  const [recoveryLinks, setRecoveryLinks] = useReducer(mergeRecoveryLinks, undefined);
  const recoveredLinks = recoveryLinks?.epoch === sessionEpoch && recoveryLinks.sessionId === currentSessionId
    ? recoveryLinks : undefined;
  const opsSession = recoveredLinks?.opsSession ?? session?.opsSession;
  const rememberOpsSession = useCallback((sessionId: string, binding: NonNullable<AiChatSession['opsSession']>) => {
    if (currentSessionIdRef.current !== sessionId || sessionEpoch !== getSessionEpoch()) return;
    setRecoveryLinks({ sessionId, epoch: sessionEpoch, opsSession: binding });
  }, [sessionEpoch]);
  const targetPreferencesLoaded = !!accountId && accountId === runtime.targets.accountId;
  const { draftSlot, inputValue, inputVersion, inputRevision, getDraft, setInputValue, setTransientInputValue, selectDraft, pinDraft,
    detachDraft, restoreDraft, forgetDraft, isCurrentEditor } = useChatComposerDraft(sessionEpoch, accountId, currentSessionId,
    options?.resourceSession?.sessionId ?? options?.projectId ?? null, runtime.targets);
  const activeWorkspaceClusterId = currentSessionId
    ? session?.workspaceClusterId ?? null
    : typeof draftSlot === 'number' ? draftSlot : null;
  const [editor] = useState(() => Symbol());
  const { state: submissionState, check } = useSyncExternalStore(submission.subscribe, submission.read);
  const submitting = targetPreferencesLoaded && submissionState.phase === 'sending';
  const submittedRun = targetPreferencesLoaded && submissionState.phase === 'associated' ? submissionState : undefined;
  const submissionPending = targetPreferencesLoaded && (submissionState.phase === 'pending'
    || (!!submittedRun && submittedRun.sessionId !== currentSessionId));
  const submissionCanRetire = targetPreferencesLoaded && submissionState.phase === 'pending' && submissionState.canRetire;
  const submissionChecking = targetPreferencesLoaded && !!check;
  const [loading, setLoading] = useState(false);
  const [loadingMessages, setLoadingMessages] = useState(false);
  const [history, setHistory] = useState<HistoryPage>();
  const [historyVersion, setHistoryVersion] = useState(0);
  const [loadingOlderMessages, setLoadingOlderMessages] = useState(false);
  const [compaction, setCompaction] = useState<AiChatCompaction | null>(null);
  const paginationRef = useRef<{
    sessionId: string | null;
    page?: HistoryPage;
    loading: boolean;
    request: number;
  }>({ sessionId: null, loading: false, request: 0 });
  const setMessagePagination = useCallback((sessionId: string | null, page?: HistoryPage) => {
    const previous = paginationRef.current;
    const keepRequest = previous.loading && previous.sessionId === sessionId && page != null
      && previous.page?.revision === page.revision && previous.page?.nextBeforeId === page.nextBeforeId;
    paginationRef.current = {
      sessionId, page, loading: keepRequest, request: previous.request + (keepRequest ? 0 : 1),
    };
    setHistory(page);
    setLoadingOlderMessages(keepRequest);
  }, []);

  const { provider, model, reasoningEffort, handleProviderChange, setModel, setReasoningEffort,
    settleModel, observeModelRun, clearModelRun } = useChatModelSelection();
  const [connector, setConnector] = useState<{
    view: number; sessionId: string | null; accountId: string | null; epoch: number;
    id: string; queryIds: readonly string[];
  }>();
  const [reviewSessions, setReviewSessions] = useState<ReadonlySet<string>>(() => new Set());
  const [preferredMode, setExecutionMode] = useState<'PLAN' | 'BUILD'>('BUILD');
  const reviewOnly = !!currentSessionId && (!!session?.reviewOnly || reviewSessions.has(currentSessionId));
  const executionMode = reviewOnly ? 'PLAN' : preferredMode;
  const contextRefreshBlocked = useRef(new Set<string>());
  const [loadingSessions, setLoadingSessions] = useState(true);
  const workspaceIdRef = useRef(activeWorkspaceClusterId);
  useLayoutEffect(() => { workspaceIdRef.current = activeWorkspaceClusterId; }, [activeWorkspaceClusterId]);
  const [selectedAgentKey, setSelectedAgentKey] = useState<WorkspaceAgentKey>();
  const [agentOptions, setAgentOptions] = useState<Array<{
    value: WorkspaceAgentKey; label: string; isDefault: boolean; binding?: { provider: string; model: string };
  }>>([]);
  const agentKey = selectedAgentKey ?? agentOptions.find(option => option.isDefault)?.value;
  const setAgentKey = useCallback((key: WorkspaceAgentKey | undefined) => {
    if (isCurrentEditor()) setSelectedAgentKey(key);
  }, [isCurrentEditor]);

  const targetSelection = !opsSession && targetPreferencesLoaded ? runtime.targets.get(draftSlot) : undefined;
  const selectionIds = targetSelection?.ids ?? null;
  const selectedTargetIds = selectionIds ?? [];
  const targetSelectionMode: 'default' | 'selected' | 'explicit-empty' = selectionIds === null
    ? 'default' : selectionIds.length ? 'selected' : 'explicit-empty';
  const canEditTargets = useCallback(() => isCurrentEditor() && !!accountId && accountId === runtime.targets.accountId,
    [isCurrentEditor, accountId]);
  const setSelectedTargetIds = useCallback((value: React.SetStateAction<string[]>, mode?: 'prefill') => {
    if (!canEditTargets()) return;
    const draft = getDraft();
    if (mode === 'prefill' && (draft.revision || draft.value || draft.dirty)) return;
    const key = draft.slot;
    const ids = typeof value === 'function' ? value(runtime.targets.get(key).ids ?? []) : value;
    runtime.targets.select(key, ids);
  }, [canEditTargets, getDraft]);
  const resetTargetSelection = useCallback(() => {
    if (canEditTargets()) runtime.targets.select(getDraft().slot, null);
  }, [canEditTargets, getDraft]);
  const { catalog, targetTreeData, loadingTargets, targetsStatus } = useChatTargets(sessionEpoch, accountId);
  const activeWorkspace = activeWorkspaceClusterId == null ? undefined : catalog?.clusters.get(activeWorkspaceClusterId);

  const [liveReplyStore] = useState(createLiveReplyStore);
  const [terminalReply, setTerminalReplyState] = useState<TerminalChatReply>();
  const terminalReplyRef = useRef<TerminalChatReply>(undefined);
  const setTerminalReply = useCallback((reply?: TerminalChatReply) => {
    terminalReplyRef.current = reply;
    setTerminalReplyState(reply);
  }, []);
  const [streamingPlan, setStreamingPlan] = useState<ExecutionPlan | null>(null);
  const [streamingStepIndex, setStreamingStepIndex] = useState(-1);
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
  const [parallelProgress, setParallelProgress] = useState<Array<{ group: number; completed: number; total: number }>>([]);
  const [processDataMap, setProcessDataMap] = useState<Record<number, ProcessData>>({});
  const viewVersionRef = useRef(0);
  const historyRequestRef = useRef(0);
  const acceptContext = useCallback((view: ChatContextView, reply?: TerminalChatReply, settle = false) => {
    const { sessionId, revision, activeMessages, hasMore } = view;
    const cached = runtime.transcripts.get(sessionId);
    if (!mountedRef.current || sessionEpoch !== getSessionEpoch() || currentSessionIdRef.current !== sessionId
      || runtime.active?.sessionId === sessionId || terminalReplyRef.current !== reply
      || (cached?.epoch === sessionEpoch && cached.revision > revision)) return false;
    const page = mergeCachedOlderPages(sessionId, sessionEpoch, historyPage(activeMessages, view, hasMore));
    const processes = historyProcesses(sessionId, page.messages);
    cacheSessionTranscript(sessionId, sessionEpoch, page, processes);
    setMessagePagination(sessionId, page);
    const provisional = !settle && reply?.message;
    const visible = provisional && !findTerminalAssistant(page.messages, sessionId, reply?.assistantMessageId)
      ? [...page.messages, provisional] : page.messages;
    setMessages(visible);
    setProcessDataMap(previous => provisional && previous[provisional.id]
      ? { ...processes, [provisional.id]: previous[provisional.id] } : processes);
    if (reply && runtime.completed?.terminalReply === reply) {
      if (settle) runtime.discard(sessionId);
      else runtime.completed.messages = visible;
    }
    if (settle) setTerminalReply();
    return true;
  }, [sessionEpoch, setMessagePagination, setMessages, setTerminalReply]);
  const titleTimers = useRef<number[]>([]);
  const clearTitleRefresh = useCallback(() => {
    titleTimers.current.forEach(timer => window.clearTimeout(timer));
    titleTimers.current = [];
  }, []);
  const attachedStreamRef = useRef<ChatStream | null>(null);
  // Only intentional view changes reset scrolling, not send/stop or draft association.
  const [chatView, setChatView] = useState(0);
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
  const setActiveWorkspaceClusterId = useCallback((id: number | null) => {
    if (!canEditTargets() || currentSessionIdRef.current || getDraft().slot === id) return;
    workspaceIdRef.current = id;
    selectDraft(id);
    clearAttachments();
    viewVersionRef.current++;
    setChatView(view => view + 1);
  }, [canEditTargets, clearAttachments, getDraft, selectDraft]);
  const consumeSubmissionDraft = useCallback(() => {
    const draft = submission.draft;
    submission.draft = undefined;
    if (draft?.accountId && draft.revision) consumeChatDraft(draft.accountId, draft.sessionId ?? draft.workspaceClusterId ?? null, draft.revision);
    if (draft?.editor !== editor || draft.generation !== attachmentGenerationRef.current || !mountedRef.current) return;
    if (draft.connector) setConnector(current => current === draft.connector ? undefined : current);
    if (!draft.revision && draft.inputVersion === getDraft().version && getDraft().value) setInputValue('');
    if (draft.attachmentKeys.size) updateAttachments(attachmentsRef.current.filter(item => !draft.attachmentKeys.has(item.key)));
  }, [editor, getDraft, setInputValue, updateAttachments]);
  const releaseSubmissionDraft = useCallback(() => {
    const draft = submission.draft;
    submission.draft = undefined;
    if (draft) rememberReleasedFiles(draft, draft.attachmentIds?.filter(id => !draft.fileEdits?.removed.has(id)));
    if (!mountedRef.current || draft?.editor !== editor || draft.generation !== attachmentGenerationRef.current) return;
    if (draft.hiddenText && draft.inputVersion === getDraft().version && restoreDraft(draft.hiddenText, draft.transient)) return;
    if (draft.connector) {
      // A replacement draft must not inherit consent from a rejected submission.
      setConnector(current => current === draft.connector ? undefined : current);
    }
  }, [editor, getDraft, restoreDraft]);
  const handleRemoveAttachment = useCallback((key: string) => {
    const file = attachmentsRef.current.find(item => item.key === key);
    if (!file) return;
    attachmentControllersRef.current.get(key)?.abort();
    attachmentControllersRef.current.delete(key);
    const draft = getDraft();
    const pending = submission.draft;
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
      || attachmentViewVersion !== viewVersionRef.current || runtime.active?.sessionId === (currentSessionId ?? '')
      || currentSessionIdRef.current !== currentSessionId || submitting || submissionPending || submissionChecking
      || splitDraftResources(getDraft().value).hasReference) return false;
    return canSubmit(currentSessionId, resourceSessionRef.current);
  }, [sessionEpoch, loading, currentSessionId, attachmentViewVersion, submitting, submissionPending, submissionChecking, getDraft]);
  const handleReuseAttachments = useCallback((files: LibraryUpload[]) => {
    if (!canAttach() || !files.length) return;
    const pending = attachmentsRef.current;
    const used = new Set(pending.map(item => item.attachment?.id));
    if (pending.length + files.length > MAX_CHAT_ATTACHMENTS || files.some(file => !hasStoredOriginal(file) || used.has(file.id))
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
        if (response.code !== 200 || !hasStoredOriginal(response.data) || response.data.messageId != null
          || (response.data.sessionId != null && response.data.sessionId !== currentSessionId)) throw new Error('Upload failed');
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
  const [sessionList] = useState(() => createChatSessionList(runtime.deleted, setSessions, () => setLoadingSessions(false)));
  const { loadSessions } = sessionList;
  useLayoutEffect(() => sessionList.reset, [sessionList]);
  const discoverSetup = useCallback((sessionId: string, epoch: number) => {
    if (mountedRef.current && epoch === sessionEpoch) sessionList.discoverSetup(sessionId, epoch);
  }, [sessionList, sessionEpoch]);
  const recoverRunRef = useRef<(run: ChatRunSnapshot, messages: AiChatMessage[], persistedAssistantId?: number) => void>(() => {});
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

  const inputRef = useRef<React.ComponentRef<typeof Input.TextArea>>(null);
  const stopReceipt = runState && runtime.stopReceipts.get(runState);
  useEffect(() => {
    if (!stopReceipt || !runState || runState.sessionId !== currentSessionId || runUnavailable) return;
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
          if (runtime.completed?.runState === runState) runtime.completed.runState = state;
          setRunIssue(undefined);
          setRunState(state);
          if (snapshot.status === 'RUNNING') {
            const history = runtime.latest?.runId === snapshot.runId ? runtime.latest.messages : messagesRef.current;
            recoverRunRef.current(snapshot, history);
          } else {
            const reply = terminalReplyRef.current;
            if (reply?.sessionId === snapshot.sessionId && reply.runId === snapshot.runId && snapshot.assistantMessageId != null) {
              const identified = { ...reply, assistantMessageId: snapshot.assistantMessageId };
              if (runtime.completed?.terminalReply === reply) runtime.completed.terminalReply = identified;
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
  const securityInvestigation = recoveredLinks?.securityInvestigation || session?.securityInvestigation;
  const findingGeneration = recoveredLinks?.findingGeneration || session?.findingGeneration;
  const connectorAllowed = executionMode === 'BUILD' && !opsSession
    && (!currentSessionId || (!!session && !securityInvestigation && !findingGeneration && !session.parentSessionId));
  const activeConnector = connector?.view === chatView && connector.sessionId === currentSessionId
    && connector.accountId === accountId && connector.epoch === sessionEpoch && connectorAllowed ? connector : undefined;
  const connectorRef = useRef({ chatView, activeConnector });
  useLayoutEffect(() => { connectorRef.current = { chatView, activeConnector }; });
  if (connector && !activeConnector) setConnector(undefined);
  const setConnectorId = useCallback((id?: string, queryIds?: readonly string[]) => {
    if (!isCurrentEditor() || connectorRef.current.chatView !== chatView) return;
    if (id && (!connectorAllowed || submitting || submissionPending || submissionChecking || isStreaming
      || attachmentsRef.current.length)) return;
    const next = id ? {
      view: chatView, sessionId: currentSessionId, accountId, epoch: sessionEpoch, id,
      queryIds: Object.freeze(validConnectorQuery(queryIds) ? [...queryIds] : []),
    } : undefined;
    connectorRef.current = { chatView, activeConnector: next };
    setConnector(next);
  }, [chatView, currentSessionId, sessionEpoch, connectorAllowed, accountId, isCurrentEditor, submitting, submissionPending, submissionChecking, isStreaming]);
  const consumeConnector = useCallback(() => {
    setConnector(current => current === connector ? undefined : current);
  }, [connector]);

  const resetStreamingUI = useCallback(() => {
    setRecovering(false);
    setIsStreaming(false);
    setLoading(false);
    setStreamingPlan(null);
    setStreamingStepIndex(-1);
    setStreamingAgent('');
    setStreamingStepDescription('');
    setStreamingToolCalls([]);
    setStreamingHasDelegate(false);
    setStreamingRunId(undefined);
    setPendingApprovals([]);
    setPendingPlatformOperations(EMPTY_PLATFORM_OPERATIONS);
    setApprovalLoading(false);
    setParallelProgress([]);
  }, []);

  const finalizeStream = useCallback(async (stream: ChatStream, version: number) => {
    const { sessionId, result } = stream;
    const stillViewing = () => mountedRef.current && sessionEpoch === getSessionEpoch() && viewVersionRef.current === version
      && currentSessionIdRef.current === sessionId && runtime.latest === stream && !runtime.deleted.has(sessionId);
    if (!result || !sessionId || !stillViewing()) return;
    const reply = result.terminalReply;
    void loadSessions();
    clearTitleRefresh();
    titleTimers.current = [5000, 11000].map(delay => window.setTimeout(() => {
      if (stillViewing()) void loadSessions();
    }, delay));
    window.setTimeout(() => {
      if (stillViewing() && document.activeElement === document.body) inputRef.current?.focus({ preventScroll: true });
    }, 100);
    await runtime.waitForDeletes(sessionId);
    if (!stillViewing()) return;
    try {
      const newest = await loadNewestHistoryPage(sessionId);
      await runtime.waitForDeletes(sessionId);
      if (!stillViewing() || !newest?.messages.length) return;
      const cached = runtime.transcripts.get(sessionId);
      if (cached?.epoch === sessionEpoch && cached.revision > newest.revision) return;
      // Only a context read can resolve a terminal assistant outside this page.
      if (reply?.message && !findTerminalAssistant(newest.messages, sessionId, reply.assistantMessageId)) return;
      const page = mergeCachedOlderPages(sessionId, sessionEpoch, newest);
      const processes = historyProcesses(sessionId, page.messages);
      cacheSessionTranscript(sessionId, sessionEpoch, page, processes);
      if (terminalReplyRef.current === reply) {
        setMessages(page.messages);
        setMessagePagination(sessionId, page);
        setProcessDataMap(processes);
      }
      result.messages = page.messages;
      result.processDataMap = processes;
    } catch (error) {
      if (stillViewing() && denied(readStatus(error))) setRunIssue('denied');
    }
  }, [sessionEpoch, clearTitleRefresh, loadSessions, setMessagePagination, setMessages]);

  const attachToActiveStream = useCallback(() => {
    if (!runtime.active) return;
    detachStream();
    const stream = runtime.active;
    const epoch = getSessionEpoch();
    const version = viewVersionRef.current;
    attachedStreamRef.current = stream;
    const syncControls = () => {
      setRunState(stream.runState);
      setRecovering(!!stream.recovering);
      setRunIssue(undefined);
      setStreamingPlan(stream.plan);
      setStreamingStepIndex(stream.stepIndex);
      setStreamingAgent(stream.agent);
      setStreamingStepDescription(stream.stepDescription);
      setStreamingToolCalls(stream.toolCalls);
      setStreamingHasDelegate(stream.segments.some(segment => segment.kind === 'tool' && segment.call.toolName === 'delegateTask'));
      setPendingApprovals(stream.pendingApprovals);
      setPendingPlatformOperations(stream.pendingPlatformOperations ?? EMPTY_PLATFORM_OPERATIONS);
      setParallelProgress(stream.parallelProgress ?? EMPTY_PARALLEL_PROGRESS);
    };
    syncControls();
    setApprovalLoading(stream.decidingOperations.size > 0);
    setStreamingRunId(stream.runId);
    setIsStreaming(true);
    setLoading(true);
    let publishedMessages = stream.messages;
    setMessages(publishedMessages);
    liveReplyStore.publish(stream.content, stream.segments, stream.reasoningActive, stream.actualModel);
    const listener = (controlsChanged: boolean) => {
      if (!mountedRef.current || epoch !== getSessionEpoch() || runtime.latest !== stream || attachedStreamRef.current !== stream) return;
      // Stop bumps the command/view fence before notifying this still-attached
      // run's terminal result. A real view change always detaches first.
      if (!stream.isStreaming) {
        setRunState(stream.runState);
        setRecovering(false);
        setRunIssue(stream.runIssue);
        const result = stream.result;
        if (result) {
          setMessages([...result.messages]);
          setProcessDataMap(prev => ({ ...prev, ...result.processDataMap }));
          setTerminalReply(result.terminalReply);
        }
        resetStreamingUI();
        detachStream();
        return;
      }
      if (version !== viewVersionRef.current) return;
      if (controlsChanged) {
        if (stream.sessionId && currentSessionIdRef.current !== stream.sessionId) {
          selectDraft(stream.sessionId, submission.draft?.inputVersion != null);
          currentSessionIdRef.current = stream.sessionId;
          setCurrentSessionId(stream.sessionId);
        }
        if (publishedMessages !== stream.messages) {
          publishedMessages = stream.messages;
          setMessages(publishedMessages);
        }
        setStreamingRunId(stream.runId);
        syncControls();
      }
      liveReplyStore.publish(stream.content, stream.segments, stream.reasoningActive, stream.actualModel);
    };
    unsubscribeStreamRef.current = stream.subscribe(listener, () => void finalizeStream(stream, version));
  }, [detachStream, finalizeStream, liveReplyStore, selectDraft, setMessages, setTerminalReply, resetStreamingUI]);

  useLayoutEffect(() => runtime.subscribeReset(replacement => {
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
    sessionList.reset();
    setLoadingSessions(true);
    setSessionEpoch(getSessionEpoch());
    contextRefreshBlocked.current.clear();
    setSelectedAgentKey(undefined);
    setExecutionMode('BUILD');
    setAgentOptions([]);
    if (replacement) {
      setAccountRevision(value => value + 1);
      deferredSelection.current = currentSessionIdRef.current;
    } else {
      deferredSelection.current = null;
      currentSessionIdRef.current = null;
      setCurrentSessionId(null);
    }
    setLoadingMessages(!!deferredSelection.current);
    setMessages([]);
    setMessagePagination(null);
    setCompaction(null);
    setTerminalReply();
    clearPendingOutgoing();
    clearModelRun();
    setSessions([]);
    setProcessDataMap({});
    resetStreamingUI();
  }), [clearAttachments, clearModelRun, clearPendingOutgoing, clearTitleRefresh, detachStream, setMessages,
    sessionList, setMessagePagination, setTerminalReply, resetStreamingUI]);

  const releaseView = useCallback(() => {
    clearTitleRefresh();
    submission.cancelCheck(editor);
    viewVersionRef.current++;
    detachStream();
  }, [clearTitleRefresh, detachStream, editor]);

  useEffect(() => releaseView, [releaseView]);
  const restoreStream = useCallback((stream: ChatStream) => {
    const id = stream.sessionId;
    if (stream.links?.sessionId === id) setRecoveryLinks(stream.links);
    currentSessionIdRef.current = id || null;
    setCurrentSessionId(id || null);
    setLoadingMessages(false);
    const cached = runtime.transcripts.get(id);
    if (cached?.epoch === getSessionEpoch()) setMessagePagination(id, cached);
    if (stream.isStreaming && attachedStreamRef.current !== stream) attachToActiveStream();
    else if (stream.result) {
      const result = stream.result;
      setRunState(result.runState);
      setMessages(result.messages);
      setTerminalReply(result.terminalReply);
      setProcessDataMap(prev => ({ ...prev, ...result.processDataMap }));
    }
  }, [attachToActiveStream, setMessagePagination, setMessages, setTerminalReply]);

  // A remount can resume the reader without a recovery GET. Keep the verified
  // session links with it, including when the session list has not caught up.
  useLayoutEffect(() => {
    const stream = runtime.latest;
    if (stream && stream.sessionId === currentSessionId && recoveredLinks) stream.links = recoveredLinks;
  }, [currentSessionId, recoveredLinks, isStreaming]);

  useEffect(() => {
    if (sessionEpoch === getSessionEpoch()) void loadSessions();
  }, [loadSessions, sessionEpoch, accountRevision]);

  useEffect(() => {
    let cancelled = false;
    const epoch = getSessionEpoch();
    const valid = () => !cancelled && epoch === getSessionEpoch();
    const load = async () => {
      try {
        const res = await agentApi.getAgentDefaults();
        if (!valid()) return;
        const settings = res.data;
        const keys: WorkspaceAgentKey[] = ['expert', 'operations', 'security'];
        if (res.code !== 200 || !settings || !keys.includes(settings.defaultAgentKey)
          || !Array.isArray(settings.slots) || settings.slots.length !== keys.length
          || keys.some(key => settings.slots.filter(slot => slot.key === key && slot.canBePrimary
            && typeof slot.displayName === 'string' && slot.displayName.trim()).length !== 1)) {
          return;
        }
        setAgentOptions(keys.map(key => {
          const slot = settings.slots.find(item => item.key === key)!;
          return {
            value: key, label: slot.displayName, isDefault: key === settings.defaultAgentKey,
            binding: slot.modelProvider ? { provider: slot.modelProvider, model: slot.modelName ?? '' } : undefined,
          };
        }));
      } catch { /* Leave the unselected executor to the server default. */ }
    };
    void load();
    return () => { cancelled = true; };
  }, [sessionEpoch, accountRevision]);

  const loadMessages = useCallback(async (
    sessionId: string,
    preservedReply?: TerminalChatReply,
    preserveOlder: boolean | 'afterConflict' = false,
    snapshot?: ChatRecoverySnapshot,
  ) => {
    const epoch = getSessionEpoch();
    const version = viewVersionRef.current;
    const request = ++historyRequestRef.current;
    const isCurrentView = () => mountedRef.current && epoch === getSessionEpoch() && version === viewVersionRef.current
      && request === historyRequestRef.current && !runtime.deleted.has(sessionId);
    setReadingHistory(true);
    try {
      let newest: HistoryPage | undefined;
      let run: aiApi.RecoverableChatRun | null = null;
      let persistedAssistantId: number | undefined;
      // Prefer the recovery read: it carries the live run plus only the newest page.
      try {
        const recovery = snapshot ? { code: 200, data: snapshot } : await aiApi.getChatRecovery(sessionId, CHAT_HISTORY_PAGE_SIZE);
        if (!isCurrentView()) return false;
        if (recovery?.code === 200 && verifiedRecovery(sessionId, recovery.data)) {
          const { messages, revision, hasMoreMessages } = recovery.data;
          newest = historyPage(messages, recovery.data, hasMoreMessages);
          const cached = runtime.transcripts.get(sessionId);
          if (cached?.epoch === epoch && cached.revision > revision) return false;
          run = recovery.data.run ?? null;
          if (recovery.data.responseSource === 'MESSAGE' && run?.assistantMessageId != null
            && recovery.data.assistantMessageId === run.assistantMessageId) persistedAssistantId = run.assistantMessageId;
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
      if (!newest) setRunIssue('unverified');
      newest ??= await requestHistoryPage(sessionId);
      if (!isCurrentView()) return false;
      const cached = runtime.transcripts.get(sessionId);
      if (cached?.epoch === epoch && cached.revision > newest.revision) return false;
      // A rejected cursor cannot be reused at the same revision. A newer
      // append-only revision can revalidate the cached prefix independently.
      const reusePrefix = preserveOlder === true || (preserveOlder === 'afterConflict' && cached?.revision !== newest.revision);
      const page = reusePrefix ? mergeCachedOlderPages(sessionId, epoch, newest) : newest;
      const history = page.messages;
      const currentReply = preservedReply && terminalReplyRef.current === preservedReply ? preservedReply : undefined;
      const sameTerminal = currentReply && (!run || (run.runId === currentReply.runId
        && (currentReply.assistantMessageId == null || currentReply.assistantMessageId === run.assistantMessageId)));
      const draft = currentReply?.message;
      const exact = draft && findTerminalAssistant(history, sessionId,
        currentReply?.assistantMessageId ?? (sameTerminal ? run?.assistantMessageId : undefined));
      const saved = run && persistedAssistantId != null && settledRun(run);
      setMessages(draft && !exact && !(saved && sameTerminal) ? [...history, draft] : history);
      setMessagePagination(sessionId, page);
      setHistoryVersion(request);
      contextRefreshBlocked.current.delete(sessionId);
      const processes = historyProcesses(sessionId, history);
      cacheSessionTranscript(sessionId, epoch, page, processes);
      setProcessDataMap(processes);
      if (run && (saved || settledHistory(run, history)
        || (run.status === 'FAILED' && settledRun(run) && findTerminalAssistant(history, sessionId, run.assistantMessageId)))) {
        if (sameTerminal) {
          if (runtime.completed?.terminalReply === preservedReply) runtime.discard(sessionId);
          setTerminalReply();
        }
        return true;
      }
      if (sameTerminal && (!run || (run.finalized !== false && !['RUNNING', 'STOPPING'].includes(run.status)))) return true;
      if (run && !['INTERRUPTED', 'UNKNOWN'].includes(run.status)) {
        // Attaching the recovered run advances the view version, so this read's
        // finally block no longer owns the history loading state.
        setLoadingMessages(false);
        setReadingHistory(false);
        recoverRunRef.current(run, history, persistedAssistantId);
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
    const cursor = state.page?.nextBeforeId;
    if (state.sessionId !== target || state.loading || !state.page || cursor == null) return false;
    const expectedRevision = state.page.revision;
    const epoch = getSessionEpoch();
    const request = state.request + 1;
    paginationRef.current = { ...state, loading: true, request };
    setLoadingOlderMessages(true);
    let page: HistoryPage;
    try {
      page = await requestHistoryPage(target, { beforeId: cursor, expectedRevision });
      if (page.revision !== expectedRevision || page.nextBeforeId === cursor) {
        throw { code: 409 };
      }
    } catch (error) {
      if (mountedRef.current && epoch === getSessionEpoch() && currentSessionIdRef.current === target
        && paginationRef.current.request === request) {
        if (readStatus(error) === 409) {
          if (runtime.active?.sessionId === target) {
            // The stream owns the next authoritative window.
            setMessagePagination(target);
          } else {
            // Keep the reader's rows and the in-flight cursor mounted until
            // recovery publishes a replacement. readingHistory fences edits.
            await loadMessages(target, terminalReplyRef.current, 'afterConflict');
          }
        } else if (denied(readStatus(error))) setRunIssue('denied');
        else message.error(t('workspace.history.loadFailed'));
        if (mountedRef.current && epoch === getSessionEpoch() && paginationRef.current.request === request) {
          paginationRef.current = { ...paginationRef.current, loading: false };
          setLoadingOlderMessages(false);
        }
      }
      return false;
    }
    if (epoch !== getSessionEpoch() || currentSessionIdRef.current !== target || !mountedRef.current
      || paginationRef.current.request !== request) return false;
    // Merge against the live list, not the list captured before the request.
    const current = messagesRef.current;
    const known = new Set(current.map(message => message.id));
    const older = page.messages.filter(message => {
      if (known.has(message.id)) return false;
      known.add(message.id);
      return true;
    });
    const merged = older.length ? [...older, ...current] : current;
    const persisted = paginationRef.current.page;
    const cached = runtime.transcripts.get(target);
    if (!persisted || (cached?.epoch === epoch && cached.revision > expectedRevision)) {
      setMessagePagination(target);
      return false;
    }
    const nextPage = { ...page, messages: [...older, ...persisted.messages] };
    setMessagePagination(target, nextPage);
    if (older.length) {
      // A running/terminal snapshot owns the next timeline write; keep the older
      // rows in that snapshot so finalization does not drop them.
      if (runtime.latest?.sessionId === target) runtime.latest.messages = merged;
      if (runtime.completed?.sessionId === target) runtime.completed.messages = merged;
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
    const olderProcessData = historyProcesses(target, older);
    const mergedProcessData = { ...(cached?.epoch === epoch && cached.revision === expectedRevision
      ? cached.processDataMap : historyProcesses(target, persisted.messages)), ...olderProcessData };
    if (Object.keys(olderProcessData).length) {
      setProcessDataMap(prev => ({ ...prev, ...olderProcessData }));
    }
    cacheSessionTranscript(target, epoch, nextPage, mergedProcessData);
    return true;
  }, [loadMessages, setMessagePagination, setMessages, setPendingOutgoing, t]);

  // A denied read withdraws the projection. A temporary lookup failure keeps
  // the last readable transcript, but cannot authorize a new turn.
  useLayoutEffect(() => {
    if (!runUnavailable || !currentSessionId || currentSessionIdRef.current !== currentSessionId) return;
    historyRequestRef.current++;
    viewVersionRef.current++;
    clearTitleRefresh();
    runtime.transcripts.delete(currentSessionId);
    runtime.discard(currentSessionId);
    detachStream();
    resetStreamingUI();
    setRunState(undefined);
    setLoadingMessages(false);
    setReadingHistory(false);
    setMessages([]);
    setTerminalReply();
    clearPendingOutgoing();
    setMessagePagination(currentSessionId);
    setProcessDataMap({});
    setCompaction(null);
  }, [runUnavailable, currentSessionId, chatView, clearTitleRefresh, detachStream, resetStreamingUI,
    setMessages, setTerminalReply, clearPendingOutgoing, setMessagePagination]);

  const loadMessagesRef = useRef(loadMessages);
  useLayoutEffect(() => { loadMessagesRef.current = loadMessages; }, [loadMessages]);
  useEffect(() => {
    if (!accountId || accountId !== runtime.targets.accountId) return;
    const pending = deferredSelection.current;
    deferredSelection.current = null;
    const requested = currentSessionIdRef.current ?? resourceSessionRef.current?.sessionId ?? null;
    const resumed = runtime.resume(accountId, requested, restoreStream, draftRoute.current);
    if (!resumed && pending && pending === currentSessionIdRef.current) void loadMessagesRef.current(pending);
  }, [accountId, accountRevision, restoreStream]);

  const handleSelectSession = useCallback((sessionId: string) => {
    const owner = getDraft().accountId;
    const verifying = !!runtime.targets.accountId && owner !== runtime.targets.accountId;
    if (!verifying && runtime.deleted.has(sessionId)) return false;
    deferredSelection.current = verifying ? sessionId : null;
    selectDraft(sessionId);
    const sessionChanged = currentSessionIdRef.current !== sessionId;
    if (sessionChanged || runtime.active?.sessionId !== sessionId) setRecoveryLinks(undefined);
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
    if (runtime.active?.sessionId !== sessionId) resetStreamingUI();
    setCurrentSessionId(sessionId);

    // A page fetch from the previous conversation must not prepend into this one.
    setMessagePagination(sessionId);
    if (!runtime.resume(owner, sessionId, restoreStream)) {
      // Only a fresh server window can authorize reuse of a cached prefix.
      setMessages([]);
      setProcessDataMap({});
      setLoadingMessages(true);
      if (!verifying) void loadMessages(sessionId, undefined, runtime.transcripts.has(sessionId));
    }
    return true;
  }, [getDraft, loadMessages, resetStreamingUI, restoreStream, clearPendingOutgoing, setTerminalReply, setMessagePagination,
    selectDraft, clearAttachments, clearTitleRefresh, detachStream, setMessages]);

  /** Context mutations invalidate completed-response caches; refresh remains GET-only. */
  const reloadCurrentSessionHistory = useCallback(async (preserveTerminal = false) => {
    const sessionId = currentSessionIdRef.current;
    if (!sessionId || sessionEpoch !== getSessionEpoch() || runtime.deleted.has(sessionId)) return false;
    if (runtime.active?.sessionId === sessionId || stopReceipt || runUnavailable) return false;
    contextRefreshBlocked.current.add(sessionId);
    const currentReply = terminalReplyRef.current;
    const preservedReply = preserveTerminal && currentReply?.sessionId === sessionId ? currentReply : undefined;
    if (!preservedReply && runtime.completed?.sessionId === sessionId) runtime.discard(sessionId);
    if (!preservedReply) setTerminalReply();
    viewVersionRef.current++;
    detachStream();
    resetStreamingUI();
    setProcessDataMap({});
    return await loadMessages(sessionId, preservedReply, true);
  }, [sessionEpoch, loadMessages, detachStream, resetStreamingUI, setTerminalReply, stopReceipt, runUnavailable]);

  // The checkpoint is presentation-only: a missing endpoint on older servers
  // leaves the transcript fully usable.
  useEffect(() => {
    const sessionId = currentSessionId;
    if (!sessionId || runUnavailable || isStreaming || loading) return;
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
    if (!currentSessionId || runUnavailable || compaction?.status !== 'RUNNING') return;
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

  const handleNewChat = useCallback((workspace: number | null = null, host?: string) => {
    deferredSelection.current = null;
    const sameSlot = getDraft().slot === workspace;
    selectDraft(workspace);
    const draft = getDraft();
    const hidden = sameSlot && draft.revision && draft.revision === (submission.draft?.revision ?? pendingChatDraft()?.revision);
    // A host shortcut is an explicit destination, never consent to retarget an existing message.
    const selected = runtime.targets.get(workspace).ids;
    if (hidden || (host && (selected?.length !== 1 || selected[0] !== host))) detachDraft();
    if (getDraft().accountId && !getDraft().value && !getDraft().revision) runtime.targets.openDraft(workspace);
    clearTitleRefresh();
    setReadingHistory(false);
    setRunState(undefined);
    setRunIssue(undefined);
    workspaceIdRef.current = workspace;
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
    setMessagePagination(null);
    setCompaction(null);
    setTerminalReply();
    clearPendingOutgoing();
    return !getDraft().value && !getDraft().revision;
  }, [resetStreamingUI, clearPendingOutgoing, setTerminalReply, setMessagePagination, selectDraft, detachDraft, getDraft,
    clearAttachments, clearTitleRefresh, detachStream, setMessages]);

  useEffect(() => {
    const onDelete = (sessionId: string) => {
      forgetDraft(sessionId);
      setSessions(prev => prev.filter(session => session.id !== sessionId));
      void loadSessions();
      if (currentSessionIdRef.current === sessionId) handleNewChat();
    };
    runtime.onDelete.add(onDelete);
    return () => { runtime.onDelete.delete(onDelete); };
  }, [forgetDraft, handleNewChat, loadSessions]);

  const handleDeleteSession = useCallback(async (sessionId: string, cancelIncidentAskRunId?: string) => {
    if (runtime.active && (!runtime.active.sessionId || runtime.active.sessionId === sessionId)) {
      message.warning(t('chat.stopStreamBeforeDelete'));
      return;
    }
    const epoch = getSessionEpoch();
    const currentOwner = runtime.captureOwner();
    const finishDeletion = runtime.beginDeletion(sessionId);
    try {
      const res = await (cancelIncidentAskRunId ? deleteChatSession(sessionId, cancelIncidentAskRunId) : deleteChatSession(sessionId));
      if (!currentOwner() || epoch !== getSessionEpoch()) return;
      if (res.code !== 200) {
        if (mountedRef.current) message.error(operationError(t, res, res.code === 409 ? 'chat.deleteBusy' : 'common.deleteFailed'));
        return;
      }
      runtime.retire(sessionId);
      if (!mountedRef.current) return;
      message.success(t('common.deleted'));
    } catch {
      if (currentOwner() && mountedRef.current && epoch === getSessionEpoch()) message.error(t('common.deleteFailed'));
    } finally {
      finishDeletion();
    }
  }, [t]);

  const handleUpdateSession = useCallback(async (sessionId: string,
          patch: { title?: string; archived?: boolean }) => {
    const epoch = getSessionEpoch();
    const currentOwner = runtime.captureOwner();
    try {
      const res = await updateChatSession(sessionId, patch);
      if (!currentOwner() || epoch !== getSessionEpoch()) return;
      if (res.code !== 200 || !res.data) {
        if (mountedRef.current) message.error(operationError(t, res, 'workspace.updateFailed'));
        return;
      }
      // A list request started before this mutation may still carry the old archivedAt/title.
      // Invalidate it before publishing the authoritative response.
      sessionList.invalidate();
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
      if (currentOwner() && mountedRef.current && epoch === getSessionEpoch()) message.error(t('workspace.updateFailed'));
    }
  }, [sessionList, t]);

  const handleCopyMessage = useCallback(async (content: string) => {
    if (await copyText(content)) message.success(t('common.copied'));
    else message.error(t('common.copyFailed'));
  }, [t]);

  const viewVersion = viewVersionRef.current;

  const recordLiveApproval = useCallback((taskId: string, decision: 'approved' | 'rejected', expected: ApprovalRequest) => {
    const stream = attachedStreamRef.current;
    const admission = resourceSessionRef.current;
    if (!isCurrentEditor() || !accountId || accountId !== runtime.targets.accountId || viewVersion !== viewVersionRef.current
      || !stream || stream !== runtime.active || !stream.sessionId || stream.sessionId !== currentSessionIdRef.current
      || (admission && (admission.status !== 'legacy' || admission.sessionId !== stream.sessionId))
      || expected.status !== 'pending' || expected.taskId !== taskId || expected.sessionId !== stream.sessionId
      || (expected.runId && stream.runId !== expected.runId)
      || !stream.pendingApprovals.some(a => a.taskId === taskId && a.status === 'pending')) return;
    stream.acknowledgeApproval(taskId, decision);
  }, [accountId, isCurrentEditor, viewVersion]);

  const failStream = useCallback((stream: ChatStream, err: Error) => {
    if (!stream.runId) {
      const failure = err instanceof aiApi.ChatSubmissionError ? err : undefined;
      const unresolved = failure?.outcome === 'unresolved';
      const unavailable = failure?.outcome === 'unavailable';
      if (unavailable) {
        consumeSubmissionDraft();
      } else if (!unresolved) {
        settleModel(false);
        releaseSubmissionDraft();
      }
      if (unresolved) submission.pending(failure.canRetire);
      else {
        submission.clear();
        if (stream.subscribed()) message.error(unavailable ? t('workspace.runAccess.denied') : visibleError(t, err.message, t('common.error')));
      }
      runtime.discard();
      return;
    }
    const status = readStatus(err);
    if ((err as { unavailable?: boolean }).unavailable || denied(status) || [404, 410].includes(status)) {
      if (denied(status)) runtime.transcripts.delete(stream.sessionId);
      stream.unavailable(denied(status) ? 'denied' : 'temporary');
      runtime.discard(stream.sessionId);
      return;
    }
    const visible = stream.subscribed();
    stream.finish('interrupted');
    if (visible) message.error(visibleError(t, err.message, t('common.error')));
  }, [consumeSubmissionDraft, releaseSubmissionDraft, settleModel, t]);

  const canStartStream = useCallback((sessionId: string | null, recovered?: ChatRunSnapshot) => {
    if (!mountedRef.current || sessionEpoch !== getSessionEpoch() || (sessionId && runtime.deleted.has(sessionId))) return false;
    const previous = runtime.latest;
    if (previous && previous.sessionId === (sessionId ?? '')) {
      if (recovered && recovered.runId === previous.runId && (previous.stopping || previous.isStreaming)) return false;
      if (!recovered && previous.isStreaming) {
        message.warning(t('workspace.otherSessionRunning'));
        return false;
      }
    }
    if (runtime.deleting) {
      message.warning(t('chat.waitForSessionDelete'));
      return false;
    }
    return true;
  }, [sessionEpoch, t]);

  const startStream = useCallback((start: StreamStart, history: AiChatMessage[]) => {
    const { recovered, draft, request } = start;
    const origin = recovered?.sessionId ?? request?.sessionId ?? null;
    const submissionView = ++viewVersionRef.current;
    const currentOwner = runtime.captureOwner();
    clearTitleRefresh();
    setTerminalReply();
    const stream = createChatStream(origin ?? '', history, t, recovered);
    if (recovered) stream.persistedAssistantId = start.persistedAssistantId;
    else stream.previousMessages = messagesRef.current;
    // Disconnect only the previous reader. Returning to it recovers the server run by GET.
    runtime.start(stream, draft);
    attachToActiveStream();
    const current = () => currentOwner() && sessionEpoch === getSessionEpoch() && runtime.active === stream;
    const viewing = () => mountedRef.current && attachedStreamRef.current === stream
      && (currentSessionIdRef.current || '') === stream.sessionId;
    const assignSession = (id: string) => {
      if (stream.sessionId && stream.sessionId !== id) return;
      if (!recovered && accountId === runtime.targets.accountId) markRecentSession(accountId, id, sessionEpoch);
      stream.sessionId = id;
      if (!mountedRef.current) return;
      setSessions(prev => prev.some(session => session.id === id) ? prev
        : [{ id, title: request?.message.slice(0, 50) ?? '', provider: 'default', messageCount: 1,
            createdAt: new Date().toISOString(), updatedAt: new Date().toISOString() }, ...prev]);
      if (!recovered && viewing()) void loadSessions();
    };
    const associate = (run: aiApi.RecoverableChatRun) => {
      if (!current()) return;
      const fork = !recovered && !stream.runId && isIncidentReviewFork(origin, run);
      if ((stream.sessionId && run.sessionId !== stream.sessionId && !fork) || (stream.runId && stream.runId !== run.runId)) return;
      if (fork && !recovered) {
        rememberReviewSession(run.sessionId);
        const viewingOriginal = viewing() && submissionView === viewVersionRef.current;
        if (!viewingOriginal && attachedStreamRef.current === stream) {
          detachStream();
          resetStreamingUI();
          setMessages(stream.previousMessages ?? []);
        }
        stream.sessionId = run.sessionId;
        stream.messages = [{ ...start.userMessage, sessionId: run.sessionId }];
        if (viewingOriginal) {
          currentSessionIdRef.current = run.sessionId;
          setCurrentSessionId(run.sessionId);
          setChatView(view => view + 1);
          setMessages(stream.messages);
          setMessagePagination(run.sessionId);
          setProcessDataMap({});
        }
        assignSession(run.sessionId);
      }
      const submitted = !recovered && !stream.runId;
      if (!stream.sessionId) assignSession(run.sessionId);
      observeModelRun(run, submitted ? settleModel : undefined);
      stream.bindIdentity(run);
      stream.runState = runStateOf(run);
      stream.announceIdentity();
      if (submitted) {
        if (!origin && !run.reviewFork) runtime.targets.acceptDraft(run.sessionId, draft);
        stream.previousMessages = undefined;
        consumeSubmissionDraft();
        submission.associate(run, draft.route);
      }
    };
    const controller = aiApi.sendChatRunStream(request ?? null, event => {
      if (!current()) return;
      if (event.type === 'SESSION' && event.sessionId) {
        if (stream.sessionId && event.sessionId !== stream.sessionId) return;
        assignSession(event.sessionId);
        stream.announceIdentity();
        return;
      }
      stream.event(event);
    }, err => {
      if (current()) failStream(stream, err);
    }, () => {
      if (!current()) return;
      stream.finish('complete');
    }, recovered, associate, run => {
      if (!current() || (stream.runId && stream.runId !== run.runId)
        || (stream.sessionId && stream.sessionId !== run.sessionId)) return;
      stream.restore(run);
    }, draft?.revision, reconnecting => {
      if (current()) stream.reconnect(reconnecting);
    }, draft?.fileEdits);
    if (stream.controller.signal.aborted) controller?.abort();
    stream.controller = controller;
  }, [sessionEpoch, clearTitleRefresh, setTerminalReply, t, attachToActiveStream, accountId, loadSessions,
    rememberReviewSession, detachStream, resetStreamingUI, setMessages, setMessagePagination, observeModelRun, settleModel,
    consumeSubmissionDraft, failStream]);

  useLayoutEffect(() => {
    recoverRunRef.current = (run, history, persistedAssistantId) => {
      if (run.sessionId === currentSessionIdRef.current && canStartStream(run.sessionId, run)) {
        startStream({ recovered: run, persistedAssistantId }, history);
      }
    };
  }, [canStartStream, startStream]);

  const turnScope = useCallback((text: string, kind: 'direct' | 'followUp') => {
    const editable = canEditTargets();
    const selection = !editable || opsSession || resourceSessionRef.current?.status === 'bound'
      ? undefined : runtime.targets.get(currentSessionId ?? activeWorkspaceClusterId);
    const targets = turnTargets(text, kind, selection, activeWorkspace?.agents.length === 0);
    const valid = editable && (!selection || (workspaceIdRef.current === activeWorkspaceClusterId
      && validChatTargets(activeWorkspaceClusterId, activeWorkspace, targets, catalog?.byId)));
    return { selection, targets, valid, sessionId: currentSessionId, workspaceId: activeWorkspaceClusterId };
  }, [canEditTargets, opsSession, currentSessionId, activeWorkspaceClusterId, activeWorkspace, catalog]);
  const prepareTurn = useCallback((text: string, kind: 'direct' | 'followUp', files: PendingChatAttachment[]) => {
    const scope = turnScope(text, kind);
    const request = composeTurn(text, {
      provider, model, reasoningEffort: reasoningEffort || undefined, executionMode,
      // Leave a direct default to the server. Freeze the visible executor for deferred delivery.
      agentKey: kind === 'direct' ? selectedAgentKey : agentKey,
    }, scope, files);
    return { request, scope };
  }, [turnScope, provider, model, reasoningEffort, executionMode, selectedAgentKey, agentKey]);
  const latestTurn = useRef({ prepareTurn, turnScope });
  useLayoutEffect(() => { latestTurn.current = { prepareTurn, turnScope }; }, [prepareTurn, turnScope]);
  const buildQueueRequest = useCallback((text: string) =>
    prepareTurn(text, 'followUp', isCurrentEditor() ? attachmentsRef.current : []).request, [prepareTurn, isCurrentEditor]);

  const doSend = useCallback((text: string, { composer, retryMessages, initialApproval, cancelQuestion }: {
    composer?: boolean;
    retryMessages?: AiChatMessage[];
    initialApproval?: AiChatRequest['autoApprove'];
    cancelQuestion?: AiChatRequest['cancelQuestion'];
  } = {}) => {
    if (!text?.trim() || !canEditTargets() || !targetPreferencesLoaded || loading || loadingMessages || readingHistory
      || runIssue || stopReceipt || submission.busy
      || viewVersion !== viewVersionRef.current || currentSessionIdRef.current !== currentSessionId || messages !== messagesRef.current
      || (runState?.sessionId === currentSessionId && !settledRun(runState))) return;
    if (currentSessionId && contextRefreshBlocked.current.has(currentSessionId)) {
      message.warning(t('workspace.contextRefreshRequired'));
      return;
    }
    const resourceSession = resourceSessionRef.current;
    if (!canSubmit(currentSessionId, resourceSession) || attachmentsRef.current.some(item => item.status !== 'ready')) return;
    const outgoingAttachments = retryMessages ? [] : attachmentsRef.current;
    const { request, scope: { selection, valid } } = latestTurn.current.prepareTurn(text, 'direct', outgoingAttachments);
    if (!valid || (selection && activeWorkspaceClusterId !== workspaceIdRef.current)) return;
    // A suggestion or retry may have identical text. Only the current composer can share terms.
    if (composer && activeConnector !== connectorRef.current.activeConnector) return;
    const submittedConnector = composer && !retryMessages ? activeConnector : undefined;
    const currentDraft = getDraft();
    if (submittedConnector && (!isConnectorSelection(submittedConnector.id) || !validConnectorQuery(submittedConnector.queryIds)
      || currentDraft.value !== text || hasResourceDirective(text)
      || attachmentsRef.current.length)) return;
    if (composer && !validReferences(request)) return;
    if (!canStartStream(currentSessionId)) return;
    if (currentSessionId && cancelQuestion) request.cancelQuestion = cancelQuestion;
    if (!currentSessionId && !retryMessages && resourceSession?.status !== 'bound' && initialApproval) request.autoApprove = initialApproval;
    if (submittedConnector) {
      request.connectorId = submittedConnector.id;
      request.connectorQueryIds = [...submittedConnector.queryIds];
    }
    let draftRevision: string | undefined;
    const sentAttachments = outgoingAttachments.flatMap(item => item.attachment ? [item.attachment] : []);
    const userMsg: AiChatMessage = {
      id: Date.now(),
      sessionId: currentSessionId || '',
      role: 'user',
      content: text,
      ...(sentAttachments.length ? { attachments: sentAttachments } : {}),
      createdAt: nextOptimisticCreatedAt(messages),
    };
    clearModelRun();
    const fromComposer = composer && (currentDraft.value === text
      || (!currentDraft.value.trim() && sentAttachments.length > 0));
    const draft: SubmissionDraft = {
      editor,
      route: currentSessionId ? undefined : draftRoute.current,
      generation: attachmentGenerationRef.current,
      accountId, sessionId: currentSessionId,
      workspaceClusterId: request.workspaceClusterId,
      attachmentIds: request.attachmentIds,
      targets: currentSessionId ? undefined : request.targetAgentIds,
      // A pre-existing marker belongs to an earlier send, even for revisionless prompts.
      settleModel: !pendingChatDraft() ? settleModel : undefined,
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
      draft.revision = draftRevision;
      pinDraft(draftRevision, !!composerText);
      if (composerText) {
        draft.inputVersion = getDraft().version;
        draft.hiddenText = composerText;
        draft.transient = transient;
      }
    }
    startStream({ request, userMessage: userMsg, draft }, retryMessages ?? [...messages, userMsg]);
  }, [canEditTargets, targetPreferencesLoaded, loading, loadingMessages, readingHistory, runIssue, runState, stopReceipt,
    editor, viewVersion, currentSessionId, messages, activeConnector, getDraft, canStartStream, clearModelRun,
    accountId, activeWorkspaceClusterId, settleModel, pinDraft, startStream, t]);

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
      && currentSessionIdRef.current === sessionId && !runtime.deleted.has(sessionId);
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
  const waitingSessionId = runState?.status === 'WAITING_INPUT' ? runState.sessionId : undefined;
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
      if (runtime.active?.sessionId === targetSessionId && (!runtime.active.runId || runtime.active.runId === detail.runId)) return;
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
          // Recovery can close the suspended origin without ever admitting a successor.
          const closedOrigin = waitingSessionId === targetSessionId && detail.afterRunId === settledRunId
            && run?.finalized === true && run.runId === settledRunId
            && (run.status === 'FAILED' || run.status === 'CANCELLED');
          const isNewRun = run != null && run.runId !== settledRunId && (detail.afterRunId
            ? run.runId !== detail.afterRunId
            : !!detail.runId || run.status !== 'WAITING_INPUT');
          if (recovery.code === 200 && verifiedRecovery(targetSessionId, recovery.data)
              && run?.sessionId === targetSessionId && (isNewRun || closedOrigin) && (!detail.runId || run.runId === detail.runId)) {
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
  }, [chatView, sessionEpoch, stopReceipt, runIssue, runUnavailable, settledRunId, waitingSessionId]);

  useEffect(() => {
    if (!submittedRun || submittedRun !== submission.read().state || accountId !== runtime.targets.accountId
      || currentSessionIdRef.current !== currentSessionId) return;
    // A verified background first send can settle without moving the newly selected project.
    const otherDraft = !currentSessionId && !resourceSessionRef.current?.sessionId && submittedRun.route !== draftRoute.current;
    if (submittedRun.sessionId === currentSessionId || otherDraft) submission.acknowledge(submittedRun.sessionId);
    if (otherDraft) void loadSessions();
  }, [accountId, currentSessionId, submittedRun, loadSessions]);

  const restoreFiles = useCallback(async (fileIds: string[], signal?: AbortSignal) => {
    const draft = getDraft();
    const session = currentSessionIdRef.current;
    const generation = attachmentGenerationRef.current;
    const ids = [...new Set(fileIds)].slice(0, MAX_CHAT_ATTACHMENTS);
    const originals = ids.map(id => id.replace(/^reuse:/, ''));
    // Revisionless legacy receipts are already guarded by the submission check.
    // A saved draft instead reserves each file in the composer before it is sendable.
    const placeholders = ids.map((_, index): PendingChatAttachment => ({
      key: newIdempotencyKey(), name: `#${index + 1}`, status: 'restoring',
    }));
    const controller = new AbortController();
    const key = newIdempotencyKey();
    if (!signal) {
      attachmentControllersRef.current.set(key, controller);
      updateAttachments(placeholders);
    }
    const uploads = await Promise.allSettled(originals.map(id => getChatAttachment(id, signal ?? controller.signal)));
    attachmentControllersRef.current.delete(key);
    const current = getDraft();
    if (controller.signal.aborted || signal?.aborted || draft.slot !== current.slot
      || (signal && (draft.version !== current.version || attachmentsRef.current.length))
      || (draft.accountId && draft.accountId !== current.accountId) || draft.epoch !== getSessionEpoch() || !mountedRef.current
      || generation !== attachmentGenerationRef.current) return;
    const restored = uploads.map((upload, index): PendingChatAttachment => {
      const attachment = upload.status === 'fulfilled' && upload.value?.code === 200 ? upload.value.data : undefined;
      const reused = originals[index] !== ids[index];
      return attachment?.id === originals[index] && hasStoredOriginal(attachment) && (reused || (attachment.messageId == null
        && (attachment.sessionId == null || attachment.sessionId === session)))
        ? { key: placeholders[index].key, name: attachment.name, status: 'ready', attachment, ...(reused ? { reused } : {}) }
        : { ...placeholders[index], status: 'failed', error: 'uploadFailed' };
    });
    updateAttachments(signal ? restored.filter(item => item.status === 'ready')
      : attachmentsRef.current.map(item => restored.find(file => file.key === item.key) ?? item));
    if (restored.some(item => item.status === 'failed')) message.warning(t('chat.attachments.uploadFailed'));
  }, [getDraft, t, updateAttachments]);

  useLayoutEffect(() => {
    if (!accountId || !inputRevision || submission.busy || attachmentsRef.current.length
      || (typeof draftSlot === 'string' ? draftSlot : null) !== currentSessionId
      || deliveryGeneration !== attachmentGenerationRef.current) return;
    const saved = readChatDraft(accountId, draftSlot);
    if (saved?.revision !== inputRevision || !saved.attachmentIds?.length) return;
    const ids = saved.attachmentIds;
    let disposed = false;
    queueMicrotask(() => {
      if (!disposed && !submission.busy && !attachmentsRef.current.length && getDraft().revision === inputRevision
        && deliveryGeneration === attachmentGenerationRef.current) void restoreFiles(ids);
    });
    return () => { disposed = true; };
  }, [accountId, draftSlot, inputRevision, submissionState, check, currentSessionId, deliveryGeneration, getDraft, restoreFiles]);

  const loadSubmission = useCallback(async (controller: AbortController, action: 'recover' | 'check' | 'retire') => {
    const epoch = getSessionEpoch();
    const version = viewVersionRef.current;
    const resolve = action !== 'recover';
    const pending = pendingChatDraft();
    const pendingSlot = pending?.sessionId ?? pending?.workspaceClusterId ?? null;
    const owner = getDraft().accountId;
    const settleSubmissionDraft = (revision?: string) => {
      const local = submission.draft;
      // An older marker can block a later POST before admission. Recovering the
      // older request must reveal the blocked draft, never consume it.
      if (local && pending && (pending.accountId !== local.accountId || pendingSlot !== (local.sessionId ?? local.workspaceClusterId ?? null)
        || pending.revision !== local.revision)) releaseSubmissionDraft();
      if (pending && revision !== pending.revision) return;
      if (submission.draft) {
        consumeSubmissionDraft();
        return local;
      }
      if (pending && revision) consumeChatDraft(pending.accountId, pendingSlot, revision);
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
      if (releasedDraft?.unavailable) {
        settleSubmissionDraft(releasedDraft.unavailable.draftRevision);
        submission.clear();
        if (version === viewVersionRef.current) message.info(t('workspace.runAccess.denied'));
        return;
      }
      if (!run) {
        // Same-view failures already have their files in memory. After reload, fetch
        // metadata by opaque ID and only restore files still available to this draft.
        const currentDraft = getDraft();
        const detached = submission.draft?.editor !== editor && !submission.draft?.revision;
        if (resolve || releasedDraft) releaseSubmissionDraft();
        if (pending?.revision && releasedDraft) rememberReleasedFiles(pending, releasedDraft.attachmentIds);
        else if (releasedDraft && detached && !attachmentsRef.current.length
          && (!pending || (pending.accountId === currentDraft.accountId && pendingSlot === currentDraft.slot
            && pending.revision === currentDraft.revision && (pending.revision || (!currentDraft.value && !currentDraft.dirty))))
          && (releasedDraft.sessionId ?? null) === currentSessionIdRef.current) {
          await restoreFiles(releasedDraft.attachmentIds, controller.signal);
          if (!valid()) return;
        }
        if (resolve || releasedDraft) {
          message.info(t(releasedDraft?.retired ? 'workspace.submission.retired' : 'workspace.submission.released'));
        }
        submission.clear();
        return;
      }
      const receipt = aiApi.associatedChatDraft(run);
      if (receipt && receipt.accountId !== getDraft().accountId) {
        submission.pending();
        return;
      }
      const submitted = settleSubmissionDraft(receipt?.revision);
      if (runtime.deleted.has(run.sessionId)) {
        aiApi.acknowledgeChatSubmission(run.sessionId, run.runId);
        submission.clear();
        return;
      }
      if (!run.reviewFork) runtime.targets.acceptDraft(run.sessionId, receipt ?? submitted);
      if (submitted?.settleModel && matchesSubmissionTarget(submitted.sessionId, run)) {
        observeModelRun(run, submitted.settleModel);
      }
      const current = currentSessionIdRef.current;
      const differentProject = !resolve && !current && (pending?.workspaceClusterId ?? null) !== getDraft().slot;
      submission.associate(run, submitted?.route ?? (differentProject ? undefined : draftRoute.current));
      // Automatic recovery must not change an explicit route or navigation that won the race.
      if (differentProject || version !== viewVersionRef.current && current !== run.sessionId
        || !resolve && current && current !== run.sessionId) return;
      if (run.reviewFork) rememberReviewSession(run.sessionId);
      if (current !== run.sessionId) {
        if (!current && submitted?.editor === editor && submitted.route === draftRoute.current
          && submitted.sessionId === null && submitted.inputVersion != null
          && submitted.generation === attachmentGenerationRef.current) selectDraft(run.sessionId, true);
        handleSelectSession(run.sessionId);
      } else if (runtime.active?.runId !== run.runId && !loadingMessages) {
        void loadMessages(run.sessionId, undefined, true);
      }
    } catch (error) {
      if (valid()) submission.pending(error instanceof aiApi.ChatSubmissionError && error.canRetire);
    } finally {
      submission.finishCheck(controller);
    }
  }, [consumeSubmissionDraft, editor, getDraft, handleSelectSession, loadMessages, loadingMessages, releaseSubmissionDraft,
    rememberReviewSession, observeModelRun, selectDraft, t, restoreFiles]);
  const loadSubmissionRef = useRef(loadSubmission);
  useLayoutEffect(() => { loadSubmissionRef.current = loadSubmission; }, [loadSubmission]);

  useEffect(() => {
    if (!accountId || accountId !== runtime.targets.accountId || runtime.active || submission.busy || !pendingChatDraft()) return;
    const controller = submission.startCheck(editor);
    if (!controller) return;
    void loadSubmissionRef.current(controller, 'recover');
  }, [accountId, editor, sessionEpoch]);

  const handleResolveSubmission = useCallback((action: 'check' | 'retire' = 'check') => {
    if (!isCurrentEditor() || attachedStreamRef.current || submission.read().check) return;
    if (action === 'retire' && !submissionCanRetire) return;
    if (submittedRun && submittedRun === submission.read().state) {
      handleSelectSession(submittedRun.sessionId);
      return;
    }
    const controller = submission.startCheck(editor);
    if (!controller) return;
    void loadSubmissionRef.current(controller, action);
  }, [editor, handleSelectSession, isCurrentEditor, submissionCanRetire, submittedRun]);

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

  const deliveryCurrent = useCallback(() => mountedRef.current && sessionEpoch === getSessionEpoch()
    && !!accountId && accountId === runtime.targets.accountId && deliveryGeneration === attachmentGenerationRef.current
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
    if (!sessionId || !accountId || submission.busy || !deliveryCurrent() || deliveryFlight.current?.generation === deliveryGeneration
      || !request.message?.trim() || request.connectorId !== undefined || request.connectorQueryIds !== undefined
      || request.cancelQuestion || request.autoApprove || request.incidentRef
      || (request.sessionId && request.sessionId !== sessionId) || runIssue || stopReceipt || readingHistory) return null;
    if (!request.deliveryKey && (renderedVersion.current !== inputVersion || attachmentsRef.current !== attachments)) return null;
    if (!canSubmit(sessionId, resourceSessionRef.current)) return null;
    const store = deliveryStore(accountId, sessionId);
    try {
      const saved = store.read();
      const currentDraft = getDraft();
      let intent = request.deliveryKey
        ? saved.find(item => item.request.deliveryKey === request.deliveryKey)
        : saved.find(item => item.revision === currentDraft.revision);
      if (!intent) {
        if (request.deliveryKey || currentDraft.transient || attachmentsRef.current.some(item => item.status !== 'ready')) return null;
        const own = runtime.active?.sessionId === sessionId ? runtime.active.runState : runState;
        const expectedRunId = own?.sessionId === sessionId && own.status === 'RUNNING' ? own.runId : workspaceRunId;
        if (mode === 'steer' && (!expectedRunId?.trim() || (workspaceRunId && workspaceRunId !== expectedRunId))) return null;
        if (request.expectedRunId !== undefined) return null;
        const text = currentDraft.value;
        if (text.trim() ? text !== request.message : !attachmentsRef.current.length) return null;
        const scope = latestTurn.current.turnScope(request.message, 'followUp');
        const files = submissionAttachmentIds(attachmentsRef.current);
        if (!scope.valid || !validReferences(request) || !sameIds(request.targetAgentIds, scope.targets)
          || !sameIds(request.attachmentIds, files.length ? files : undefined)) return null;
        intent = {
          mode, revision: newIdempotencyKey(), attachmentKeys: attachmentsRef.current.map(item => item.key),
          request: { ...request, sessionId, deliveryKey: newIdempotencyKey(),
            ...(mode === 'steer' ? { expectedRunId } : {}) },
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
      if (sessionEpoch !== getSessionEpoch() || accountId !== runtime.targets.accountId) return null;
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

  const handleRetry = useCallback((cancelQuestion?: AiChatRequest['cancelQuestion']) => {
    if (messages !== messagesRef.current) return;
    const lastUserIndex = messages.length - 1 - [...messages].reverse().findIndex(m => m.role === 'user');
    if (lastUserIndex < messages.length) {
      doSend(messages[lastUserIndex].content, { retryMessages: messages.slice(0, lastUserIndex + 1), cancelQuestion });
    }
  }, [messages, doSend]);

  const handleStop = useCallback(() => {
    if (!isCurrentEditor() || !runtime.active || attachedStreamRef.current !== runtime.active) return;
    const stoppedStream = runtime.active;
    const { runId } = stoppedStream;
    if (!runId) {
      // Without a run identity, a stop by session could target somebody else's run.
      // Detach the reader and let the ledger establish what happened to this send.
      runtime.discard();
      return;
    }
    const epoch = getSessionEpoch();
    const stoppedVersion = viewVersionRef.current + 1;
    if (stoppedStream.stopping) return;
    stoppedStream.stopping = true;
    const receipt = aiApi.stopChatRun(runId).then(res => {
      if (res.code !== 200) throw new Error(res.message);
      return true;
    }).catch(() => {
      if (epoch === getSessionEpoch() && mountedRef.current && stoppedVersion === viewVersionRef.current && runtime.latest === stoppedStream
        && currentSessionIdRef.current === stoppedStream.sessionId) message.error(t('common.error'));
      return false;
    }).finally(() => { stoppedStream.stopping = false; });
    stoppedStream.runState = { sessionId: stoppedStream.sessionId, runId, status: 'STOPPING', finalized: false };
    runtime.stopReceipts.set(stoppedStream.runState, receipt);
    viewVersionRef.current++;
    stoppedStream.finish('stopped');
    stoppedStream.controller?.abort();
  }, [isCurrentEditor, t]);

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
    if (!currentSessionId || !stream || runtime.active !== stream || stream.sessionId !== currentSessionId
      || currentSessionIdRef.current !== currentSessionId) return;
    const operation = stream.pendingPlatformOperations?.find(item => item.operationId === operationId);
    if (!operation) return;
    if (decision === 'confirm' && isNotificationReview(operation) && (!completeNotification(operation)
      || Date.parse(operation.expiresAt) <= Date.now() || (stream.runState && stream.runState.status !== 'RUNNING'))) return;
    const pendingDecisions = stream.decidingOperations;
    if (pendingDecisions.has(operationId)) return;
    pendingDecisions.add(operationId);
    const epoch = getSessionEpoch();
    const valid = () => epoch === getSessionEpoch() && runtime.active === stream;
    const visible = () => valid() && mountedRef.current && attachedStreamRef.current === stream
      && currentSessionIdRef.current === stream.sessionId;
    setApprovalLoading(true);
    try {
      const result = await decidePlatformOperation(currentSessionId, operationId, decision);
      if (!valid()) return;
      const retired = result.errorCode === 'PLATFORM_OPERATION_NOT_PENDING';
      if (result.code === 200 || retired) {
        stream.acknowledgeOperation(operationId);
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
    accountId, sessions, currentSessionId, loadingSessions, discoverSetup,
    activeWorkspaceClusterId, setActiveWorkspaceClusterId,
    messages, loading, loadingMessages, pendingMessages,
    runState, recovering, runIssue, runUnavailable, verifyingRun, retryRun, withdrawTranscript, readingHistory, stopPending: !!stopReceipt,
    history, historyVersion, hasOlderMessages: history?.nextBeforeId != null, loadingOlderMessages,
    loadOlderMessages, compaction,
    addPendingOutgoing, markPendingOutgoing, removePendingOutgoing, reconcileQueue,
    inputValue, setInputValue, setTransientInputValue,
    inputVersion, deliveries, draftDelivery, discardDelivery, buildQueueRequest, handleFollowUp,
    deliveryPending,
    submitting, submissionPending, submissionCanRetire, submissionChecking, handleResolveSubmission,
    attachments, attachmentsUploading: attachments.some(item => item.status === 'uploading'),
    handleAddAttachments, handleReuseAttachments, handleRemoveAttachment,
    provider, model, setModel, reasoningEffort, setReasoningEffort,
    connectorId: activeConnector?.id, connectorQueryIds: activeConnector?.queryIds,
    connectorAllowed, setConnectorId, consumeConnector,
    reviewOnly,
    opsSession, rememberOpsSession, securityInvestigation, findingGeneration,
    executionMode, setExecutionMode,
    agentKey, setAgentKey, agentOptions,
    selectedTargetIds, setSelectedTargetIds, targetTreeData, loadingTargets, hosts: catalog?.hosts ?? [], targetsStatus, activeWorkspace,
    targetSelectionMode, resetTargetSelection,
    targetPreferencesLoading: !targetPreferencesLoaded,
    liveReply: liveReplyStore.reader, terminalReply, acceptContext, streamingHasDelegate, streamingPlan, streamingStepIndex,
    streamingAgent, streamingStepDescription,
    streamingToolCalls, streamingRunId, isStreaming, pendingApprovals, pendingPlatformOperations, approvalLoading,
    parallelProgress,
    processDataMap,
    chatView, inputRef,
    handleSelectSession, handleNewChat, handleDeleteSession, handleUpdateSession,
    reloadCurrentSessionHistory,
    handleProviderChange, handleCopyMessage, handleSend, handleRetry,
    handleStop, handleSuggestedPrompt, handleKeyDown,
    recordLiveApproval, handlePlatformOperation,
  };
}
