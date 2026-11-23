import { useState, useEffect, useLayoutEffect, useRef, useCallback, useMemo } from 'react';
import { Input, message, theme } from 'antd';
import { useTranslation } from 'react-i18next';
import { getChatSessions, getChatMessages, deleteChatSession, updateChatSession, sendChatStream, steerChat, approveExecution, rejectExecution, saveProcessData, confirmPlan, rejectPlan, approveCheckpoint, rejectCheckpoint, decidePlatformOperation } from '../api/ai';
import * as aiApi from '../api/ai';
import * as agentApi from '../api/agent';
import { getMe } from '../api/auth';
import { newIdempotencyKey } from '../utils/idempotencyKey';
import { markRecentSession } from '../utils/recentSessions';
import { clearChatDrafts, readChatDraft, writeChatDraft } from '../utils/chatDraft';
import { MAX_CHAT_ATTACHMENTS, uploadChatAttachment, validateChatAttachment } from '../api/chatAttachments';
import type { PendingChatAttachment } from '../api/chatAttachments';
import type { WorkspaceAgentKey } from '../api/agent';
import { getClusterList, getClusterDetail } from '../api/cluster';
import { getHostList } from '../api/host';
import { getSessionEpoch, subscribeSessionEpoch } from '../api/request';
import type { AiChatSession, AiChatMessage, AiChatRequest, AiToolCall, ClusterDetailVO, Agent, AgentEvent, ExecutionPlan } from '../types';
import type { ApprovalRequest, PendingChatMessage, PlatformOperationRequest, ProcessData, ActiveStreamState, CompletedStreamResult, TreeNode, ChatRunSnapshot, StreamSegment } from '../pages/ai/chat/types';
import type { AiChatQueueItem } from '../api/ai';
import { CHAT_QUEUE_REFRESH_EVENT } from '../pages/ai/chat/queueSendNow';
import { appendSteerApplied } from '../pages/ai/chat/steerTimeline';
import { filterPendingMessages, sortChatMessages } from '../pages/ai/chat/timeline';
import { parseWorkflowDraftResult, uniqueWorkflowDraftResults } from '../pages/ai/chat/workflowToolResult';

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
  return stream.assistantMessageId != null && stream.messages.some(msg =>
    msg.id === stream.assistantMessageId && msg.role === 'assistant' && msg.sessionId === stream.sessionId);
}

// Module-level mutable state — survives React navigation (unmount/remount).
// These are intentionally NOT React state.
let activeStream: ActiveStreamState | null = null;
let completedStreamResult: CompletedStreamResult | null = null;
let completedStreamOwner: ActiveStreamState | null = null;
let latestStream: ActiveStreamState | null = null;
const pendingSessionDeletes = new Map<object, { sessionId: string; done: Promise<void> }>();
const deletedSessions = new Set<string>();
const deleteSubscribers = new Set<(sessionId: string) => void>();
const streamSubscribers = new WeakMap<ActiveStreamState, Set<() => void>>();
const scheduledStreams = new Set<ActiveStreamState>();
let streamFlushScheduled = false;
function flushStreams() {
  streamFlushScheduled = false;
  const pending = [...scheduledStreams];
  scheduledStreams.clear();
  for (const stream of pending) streamSubscribers.get(stream)?.forEach(listener => listener());
}
function notifyStream(stream: ActiveStreamState) {
  scheduledStreams.add(stream);
  if (streamFlushScheduled) return;
  streamFlushScheduled = true;
  if (import.meta.env.MODE === 'test') { flushStreams(); return; }
  // Re-parsing a growing Markdown tail on every animation frame makes long answers
  // stutter. 20fps keeps the text visibly streaming while letting each render finish.
  const delay = typeof document !== 'undefined' && document.hidden ? 250 : 50;
  setTimeout(flushStreams, delay);
}
function notifyStreamNow(stream: ActiveStreamState) {
  scheduledStreams.delete(stream);
  streamSubscribers.get(stream)?.forEach(listener => listener());
}
const streamCheckpoints = new WeakMap<ActiveStreamState, Set<number>>();
const streamResults = new WeakMap<ActiveStreamState, CompletedStreamResult>();
const stoppingStreams = new WeakSet<ActiveStreamState>();
const pendingRunStops = new WeakMap<ActiveStreamState, () => void>();
type TargetSelection = { ids: string[] | null; persistence: 'once' | 'session' };
const defaultTargetSelection = (): TargetSelection => ({ ids: null, persistence: 'once' });
// Per-conversation composer state survives navigation, but never an account change.
const targetSelections = new Map<string | null, TargetSelection>();
const targetSubscribers = new Set<() => void>();
const TARGET_PREFERENCES_KEY = 'easyshell-chat-target-preferences';
let targetAccountId: string | null = null;
let targetPreferencesLoaded = false;
let targetPreferencesLoad: Promise<void> | null = null;
function saveTargetPreferences() {
  if (!targetAccountId || !targetPreferencesLoaded) return;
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
function loadTargetPreferences() {
  if (targetPreferencesLoad) return targetPreferencesLoad;
  const epoch = getSessionEpoch();
  targetPreferencesLoad = (async () => {
    try {
      const response = await getMe();
      if (epoch !== getSessionEpoch()) return;
      const id = response.code === 200 ? response.data?.id : null;
      if ((typeof id !== 'string' && typeof id !== 'number') || !String(id).trim()) return;
      targetAccountId = String(id);
      const stored = JSON.parse(sessionStorage.getItem(TARGET_PREFERENCES_KEY) || 'null');
      if (stored?.accountId === targetAccountId && Array.isArray(stored.sessions)) {
        for (const entry of stored.sessions) {
          if (!entry || typeof entry.sessionId !== 'string' || !entry.sessionId || entry.persistence !== 'session') continue;
          if (entry.ids !== null && (!Array.isArray(entry.ids) || !entry.ids.every((id: unknown) => typeof id === 'string' && id.length > 0))) continue;
          if (!targetSelections.has(entry.sessionId)) targetSelections.set(entry.sessionId, {
            ids: entry.ids === null ? null : [...entry.ids], persistence: 'session',
          });
        }
      }
    } catch { /* Corrupt or unavailable preferences never become execution authority. */ }
    finally {
      if (epoch === getSessionEpoch()) {
        targetPreferencesLoaded = targetAccountId !== null;
        notifyTargets();
      }
    }
  })();
  return targetPreferencesLoad;
}
let pendingTargetSubmission: { sessionId: string | null; selection: TargetSelection } | null = null;
function acceptTargetSubmission(sessionId: string) {
  const pending = pendingTargetSubmission;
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
  targetAccountId = null;
  targetPreferencesLoaded = false;
  targetPreferencesLoad = null;
  try { sessionStorage.removeItem(TARGET_PREFERENCES_KEY); } catch { /* Storage unavailable. */ }
  targetSelections.clear();
  pendingTargetSubmission = null;
  notifyTargets();
  const previous = activeStream;
  activeStream = null;
  completedStreamResult = null;
  completedStreamOwner = null;
  latestStream = null;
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

  const [sessions, setSessions] = useState<AiChatSession[]>([]);
  const [currentSessionId, setCurrentSessionId] = useState<string | null>(null);
  const currentSessionIdRef = useRef<string | null>(null);
  const [draftWorkspaceClusterId, setDraftWorkspaceClusterId] = useState<number | null>(null);
  const activeWorkspaceClusterId = currentSessionId
    ? sessions.find(session => session.id === currentSessionId)?.workspaceClusterId ?? null
    : draftWorkspaceClusterId;
  const [messages, setMessagesState] = useState<AiChatMessage[]>([]);
  const messagesRef = useRef(messages);
  const setMessages = useCallback((next: AiChatMessage[]) => {
    messagesRef.current = next;
    setMessagesState(next);
  }, []);
  const [pendingOutgoing, setPendingOutgoingState] = useState<PendingChatMessage[]>([]);
  const pendingOutgoingId = useRef(-1_000_000_000);
  const setPendingOutgoing = useCallback((update: (previous: PendingChatMessage[]) => PendingChatMessage[]) => {
    setPendingOutgoingState(previous => update(previous));
  }, []);
  const addPendingOutgoing = useCallback((
    content: string,
    pendingState: PendingChatMessage['pendingState'] = 'sending',
    queueItemId?: number,
  ): PendingChatMessage | null => {
    const value = content.trim();
    const sessionId = currentSessionIdRef.current;
    if (!value || !sessionId) return null;
    const baselineMessageIds = messagesRef.current
      .map(message => message.id)
      .filter(id => id > 0);
    const item: PendingChatMessage = {
      id: pendingOutgoingId.current--,
      sessionId,
      role: 'user',
      content: value,
      createdAt: new Date().toISOString(),
      pendingState,
      ...(queueItemId != null ? { queueItemId } : {}),
      submittedAt: Date.now(),
      baselineMessageIds,
    };
    setPendingOutgoing(previous => [...previous, item]);
    return item;
  }, [setPendingOutgoing]);
  const markPendingOutgoing = useCallback((id: number | undefined,
    patch: { pendingState?: PendingChatMessage['pendingState']; queueItemId?: number }) => {
    if (id == null) return;
    setPendingOutgoing(previous => previous.map(item => item.id === id ? { ...item, ...patch } : item));
  }, [setPendingOutgoing]);
  const removePendingOutgoing = useCallback((id?: number, content?: string) => {
    if (id != null) {
      setPendingOutgoing(previous => previous.filter(item => item.id !== id));
      return;
    }
    if (!content) return;
    setPendingOutgoing(previous => {
      const match = [...previous]
        .filter(item => item.content === content)
        .sort((left, right) => {
          const sending = Number(right.pendingState === 'sending') - Number(left.pendingState === 'sending');
          return sending || left.submittedAt - right.submittedAt || left.id - right.id;
        })[0];
      return match ? previous.filter(item => item !== match) : previous;
    });
  }, [setPendingOutgoing]);
  const clearPendingOutgoing = useCallback(() => setPendingOutgoing(() => []), [setPendingOutgoing]);
  const pendingMessages = useMemo(() => filterPendingMessages(
    pendingOutgoing.filter(item => item.sessionId === currentSessionId), messages,
  ), [pendingOutgoing, currentSessionId, messages]);
  useEffect(() => {
    if (!pendingOutgoing.length) return;
    const reconciled = filterPendingMessages(pendingOutgoing, messages);
    // Persisted rows retire their optimistic copy permanently; they never reappear
    // if a later context view hides the authoritative row again.
    if (reconciled.length !== pendingOutgoing.length) setPendingOutgoingState(reconciled);
  }, [messages, pendingOutgoing]);
  // Restore an unsent composer draft after a refresh. The draft is not tied to one
  // conversation, matching the existing behavior where switching sessions keeps unsent text.
  const [inputValue, setInputValue] = useState(readChatDraft);
  const [loading, setLoading] = useState(false);

  // Persist typing with a short debounce so every keystroke does not hit localStorage.
  useEffect(() => {
    const timer = window.setTimeout(() => writeChatDraft(inputValue), 250);
    return () => window.clearTimeout(timer);
  }, [inputValue]);
  const [provider, setProvider] = useState('default');
  const [model, setModel] = useState('');
  const [enableTools, setEnableTools] = useState(true);
  const [executionMode, setExecutionMode] = useState<'PLAN' | 'BUILD'>('BUILD');
  const contextRefreshBlocked = useRef(new Set<string>());
  const [loadingSessions, setLoadingSessions] = useState(false);
  const [sessionEpoch, setSessionEpoch] = useState(getSessionEpoch);
  const setActiveWorkspaceClusterId = useCallback((id: number | null) => {
    if (sessionEpoch === getSessionEpoch()) setDraftWorkspaceClusterId(id);
  }, [sessionEpoch]);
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
  useEffect(() => {
    const listener = () => refreshTargets(value => value + 1);
    targetSubscribers.add(listener);
    void loadTargetPreferences();
    return () => { targetSubscribers.delete(listener); };
  }, [sessionEpoch]);
  const targetSelection = targetSelections.get(currentSessionId) ?? defaultTargetSelection();
  const selectedTargetIds = targetSelection.ids ?? [];
  const targetSelectionMode: 'default' | 'selected' | 'explicit-empty' = targetSelection.ids === null
    ? 'default' : targetSelection.ids.length ? 'selected' : 'explicit-empty';
  const setSelectedTargetIds = useCallback((value: React.SetStateAction<string[]>) => {
    if (sessionEpoch !== getSessionEpoch()) return;
    const key = currentSessionIdRef.current;
    const previous = targetSelections.get(key) ?? defaultTargetSelection();
    const ids = typeof value === 'function' ? value(previous.ids ?? []) : value;
    targetSelections.set(key, { ...previous, ids: [...ids], persistence: 'session' });
    notifyTargets();
  }, [sessionEpoch]);
  const resetTargetSelection = useCallback(() => {
    if (sessionEpoch !== getSessionEpoch()) return;
    const key = currentSessionIdRef.current;
    targetSelections.set(key, { ...(targetSelections.get(key) ?? defaultTargetSelection()), ids: null });
    notifyTargets();
  }, [sessionEpoch]);
  const setTargetPersistence = useCallback((persistence: 'once' | 'session') => {
    if (sessionEpoch !== getSessionEpoch()) return;
    const key = currentSessionIdRef.current;
    targetSelections.set(key, { ...(targetSelections.get(key) ?? defaultTargetSelection()), persistence });
    notifyTargets();
  }, [sessionEpoch]);
  const [clusters, setClusters] = useState<ClusterDetailVO[]>([]);
  const [hosts, setHosts] = useState<Agent[]>([]);
  const [loadingTargets, setLoadingTargets] = useState(true);
  const [targetsStatus, setTargetsStatus] = useState<'loading' | 'ready' | 'error'>('loading');

  const [streamingContent, setStreamingContent] = useState('');
  const [streamingPlan, setStreamingPlan] = useState<ExecutionPlan | null>(null);
  const [streamingStepIndex, setStreamingStepIndex] = useState(-1);
  const [streamingThinkingLog, setStreamingThinkingLog] = useState<string[]>([]);
  const [streamingAgent, setStreamingAgent] = useState('');
  const [streamingStepDescription, setStreamingStepDescription] = useState('');
  const [streamingToolCalls, setStreamingToolCalls] = useState<AiToolCall[]>([]);
  const [streamingSegments, setStreamingSegments] = useState<StreamSegment[]>([]);
  const [isStreaming, setIsStreaming] = useState(false);
  const [pendingApprovals, setPendingApprovals] = useState<ApprovalRequest[]>([]);
  const [pendingPlatformOperations, setPendingPlatformOperations] = useState<PlatformOperationRequest[]>([]);
  const pendingPlatformOperationsRef = useRef<PlatformOperationRequest[]>([]);
  const [approvalLoading, setApprovalLoading] = useState(false);
  const [planConfirmationStatus, setPlanConfirmationStatus] = useState<'awaiting' | 'confirmed' | 'rejected' | undefined>();
  const [planId, setPlanId] = useState<string | undefined>();
  const [reviewResult, setReviewResult] = useState<string | undefined>();
  const [parallelProgress, setParallelProgress] = useState<Array<{ group: number; completed: number; total: number }>>([]);
  const [planConfirmLoading, setPlanConfirmLoading] = useState(false);
  const [checkpointSteps, setCheckpointSteps] = useState<Set<number>>(new Set());
  const [checkpointLoading, setCheckpointLoading] = useState<number | null>(null);
  const [processDataMap, setProcessDataMap] = useState<Record<number, ProcessData>>({});
  const [processModalVisible, setProcessModalVisible] = useState(false);
  const [viewingProcessMsgId, setViewingProcessMsgId] = useState<number | null>(null);
  const abortRef = useRef<AbortController | null>(null);
  const initialSessionsLoadedRef = useRef(false);
  const viewVersionRef = useRef(0);
  const attachedStreamRef = useRef<ActiveStreamState | null>(null);
  const mountedRef = useRef(false);
  const [attachments, setAttachments] = useState<PendingChatAttachment[]>([]);
  const attachmentsRef = useRef<PendingChatAttachment[]>([]);
  const attachmentGenerationRef = useRef(0);
  const attachmentControllersRef = useRef(new Map<string, AbortController>());
  const updateAttachments = useCallback((next: PendingChatAttachment[]) => {
    attachmentsRef.current = next;
    setAttachments(next);
  }, []);
  const clearAttachments = useCallback(() => {
    attachmentGenerationRef.current++;
    attachmentControllersRef.current.forEach(controller => controller.abort());
    attachmentControllersRef.current.clear();
    updateAttachments([]);
  }, [updateAttachments]);
  const handleRemoveAttachment = useCallback((key: string) => {
    attachmentControllersRef.current.get(key)?.abort();
    attachmentControllersRef.current.delete(key);
    updateAttachments(attachmentsRef.current.filter(item => item.key !== key));
  }, [updateAttachments]);
  const attachmentViewVersion = viewVersionRef.current;
  const handleAddAttachments = useCallback((files: File[]) => {
    if (!mountedRef.current || sessionEpoch !== getSessionEpoch() || loading
      || attachmentViewVersion !== viewVersionRef.current || activeStream
      || currentSessionIdRef.current !== currentSessionId) return;
    const resource = resourceSessionRef.current;
    if (resource && (resource.sessionId !== currentSessionIdRef.current || resource.status === 'loading'
      || resource.status === 'blocked' || (resource.status === 'bound' && !resource.conversationAvailable))) return;
    const generation = attachmentGenerationRef.current;
    const epoch = getSessionEpoch();
    for (const file of files) {
      if (attachmentsRef.current.length >= MAX_CHAT_ATTACHMENTS) {
        message.warning(t('chat.attachments.tooMany'));
        break;
      }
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
  }, [sessionEpoch, loading, currentSessionId, attachmentViewVersion, t, updateAttachments]);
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

  // Refs to capture current streaming state inside callbacks (closures capture stale state)
  const streamingPlanRef = useRef<ExecutionPlan | null>(null);
  const streamingThinkingLogRef = useRef<string[]>([]);
  const streamingToolCallsRef = useRef<AiToolCall[]>([]);

  const messagesEndRef = useRef<HTMLDivElement>(null);
  const inputRef = useRef<React.ComponentRef<typeof Input.TextArea>>(null);
  const userScrolledUpRef = useRef(false);
  const [userScrolledUp, setUserScrolledUp] = useState(false);

  const scrollToBottom = useCallback(() => {
    if (userScrolledUpRef.current) return;
    messagesEndRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, []);

  const forceScrollToBottom = useCallback(() => {
    userScrolledUpRef.current = false;
    setUserScrolledUp(false);
    messagesEndRef.current?.scrollIntoView({ behavior: 'smooth' });
  }, []);

  const handleMessagesScroll = useCallback((e: React.UIEvent<HTMLDivElement>) => {
    const { scrollTop, scrollHeight, clientHeight } = e.currentTarget;
    const isNearBottom = scrollHeight - scrollTop - clientHeight < 50;
    const wasScrolledUp = userScrolledUpRef.current;
    userScrolledUpRef.current = !isNearBottom;
    if (wasScrolledUp !== !isNearBottom) {
      setUserScrolledUp(!isNearBottom);
    }
  }, []);

  useEffect(() => {
    scrollToBottom();
  }, [messages, scrollToBottom]);

  useEffect(() => { streamingPlanRef.current = streamingPlan; }, [streamingPlan]);
  useEffect(() => { streamingThinkingLogRef.current = streamingThinkingLog; }, [streamingThinkingLog]);
  useEffect(() => { streamingToolCallsRef.current = streamingToolCalls; }, [streamingToolCalls]);
  useEffect(() => { currentSessionIdRef.current = currentSessionId; }, [currentSessionId]);

  useEffect(() => {
    if (!isStreaming) return;
    const id = setInterval(() => {
      if (!userScrolledUpRef.current) {
        messagesEndRef.current?.scrollIntoView({ behavior: 'auto' });
      }
    }, 300);
    return () => clearInterval(id);
  }, [isStreaming]);

  const attachToActiveStream = useCallback(() => {
    if (!activeStream) return;
    detachStream();
    const stream = activeStream;
    attachedStreamRef.current = stream;
    setStreamingContent(activeStream.content);
    setStreamingPlan(activeStream.plan);
    setStreamingStepIndex(activeStream.stepIndex);
    setStreamingThinkingLog([...activeStream.thinkingLog]);
    setStreamingAgent(activeStream.agent);
    setStreamingStepDescription(activeStream.stepDescription);
    setStreamingToolCalls([...activeStream.toolCalls]);
    setStreamingSegments([...activeStream.segments]);
    setIsStreaming(true);
    setLoading(true);
    setPendingApprovals([...activeStream.pendingApprovals]);
    pendingPlatformOperationsRef.current = [...(activeStream.pendingPlatformOperations || [])];
    setPendingPlatformOperations([...pendingPlatformOperationsRef.current]);
    setCheckpointSteps(new Set(streamCheckpoints.get(activeStream) || []));
    setPlanConfirmationStatus(activeStream.planConfirmationStatus);
    setPlanId(activeStream.planId);
    setReviewResult(activeStream.reviewResult);
    setParallelProgress(activeStream.parallelProgress || []);
    if (activeStream.messages.length > 0) {
      setMessages([...activeStream.messages]);
    }
    abortRef.current = activeStream.controller;
    const listener = () => {
      if (!activeStream || attachedStreamRef.current !== activeStream) return;
      if (!activeStream.isStreaming) {
        const result = streamResults.get(activeStream);
        if (result) {
          setMessages([...result.messages]);
          setProcessDataMap(prev => ({ ...prev, ...result.processDataMap }));
        }
        setLoading(false);
        setIsStreaming(false);
        setStreamingContent('');
        setStreamingPlan(null);
        setStreamingThinkingLog([]);
        setStreamingToolCalls([]);
        setStreamingSegments([]);
        setPendingApprovals([]);
        pendingPlatformOperationsRef.current = [];
        setPendingPlatformOperations([]);
        setCheckpointSteps(new Set());
        setApprovalLoading(false);
        setCheckpointLoading(null);
        setPlanConfirmLoading(false);
        setPlanId(undefined);
        setPlanConfirmationStatus(undefined);
        detachStream();
        return;
      }
      if (activeStream.sessionId && currentSessionIdRef.current !== activeStream.sessionId) {
        currentSessionIdRef.current = activeStream.sessionId;
        setCurrentSessionId(activeStream.sessionId);
      }
      setStreamingContent(activeStream.content);
      setStreamingPlan(activeStream.plan);
      setStreamingStepIndex(activeStream.stepIndex);
      setStreamingThinkingLog([...activeStream.thinkingLog]);
      setStreamingSegments([...activeStream.segments]);
      setStreamingAgent(activeStream.agent);
      setStreamingStepDescription(activeStream.stepDescription);
      setStreamingToolCalls([...activeStream.toolCalls]);
      setPendingApprovals([...activeStream.pendingApprovals]);
      pendingPlatformOperationsRef.current = [...(activeStream.pendingPlatformOperations || [])];
      setPendingPlatformOperations([...pendingPlatformOperationsRef.current]);
      setCheckpointSteps(new Set(streamCheckpoints.get(activeStream) || []));
      setPlanConfirmationStatus(activeStream.planConfirmationStatus);
      setPlanId(activeStream.planId);
      setReviewResult(activeStream.reviewResult);
      setParallelProgress(activeStream.parallelProgress || []);
    };
    let subscribers = streamSubscribers.get(stream);
    if (!subscribers) {
      subscribers = new Set();
      streamSubscribers.set(stream, subscribers);
    }
    subscribers.add(listener);
    unsubscribeStreamRef.current = () => subscribers.delete(listener);
  }, [detachStream]);

  useEffect(() => {
    return subscribeSessionEpoch(() => {
      clearAttachments();
      viewVersionRef.current++;
      detachStream();
      sessionsRequestRef.current++;
      setLoadingSessions(false);
      setLoadingTargets(false);
      setTargetsStatus('loading');
      setSessionEpoch(getSessionEpoch());
      contextRefreshBlocked.current.clear();
      setSelectedAgentKey(undefined);
      setExecutionMode('BUILD');
      setDefaultAgentKey(undefined);
      setAgentOptions([]);
      setAgentSettingsStatus('loading');
      initialSessionsLoadedRef.current = false;
      abortRef.current = null;
      currentSessionIdRef.current = null;
      setCurrentSessionId(null);
      setMessages([]);
      clearPendingOutgoing();
      setInputValue('');
      setSessions([]);
      setProcessDataMap({});
      setProcessModalVisible(false);
      setViewingProcessMsgId(null);
      setHoveredMsgId(null);
      setStreamingContent('');
      setStreamingPlan(null);
      setStreamingStepIndex(-1);
      setStreamingThinkingLog([]);
      setStreamingAgent('');
      setStreamingStepDescription('');
      setStreamingToolCalls([]);
      setPendingApprovals([]);
      pendingPlatformOperationsRef.current = [];
      setPendingPlatformOperations([]);
      setPlanId(undefined);
      setPlanConfirmationStatus(undefined);
      setReviewResult(undefined);
      setParallelProgress([]);
      setCheckpointSteps(new Set());
      setClusters([]);
      setHosts([]);
      setDraftWorkspaceClusterId(null);
      setLoading(false);
      setIsStreaming(false);
      setApprovalLoading(false);
      setPlanConfirmLoading(false);
      setCheckpointLoading(null);
      clearChatDrafts();
    });
  }, [clearPendingOutgoing]);

  useEffect(() => {
    mountedRef.current = true;
    if (activeStream && activeStream.isStreaming) {
      currentSessionIdRef.current = activeStream.sessionId;
      setCurrentSessionId(activeStream.sessionId);
      attachToActiveStream();
    } else if (completedStreamResult) {
      const result = completedStreamResult;
      currentSessionIdRef.current = result.sessionId;
      setCurrentSessionId(result.sessionId);
      setMessages(result.messages);
      setProcessDataMap(prev => ({ ...prev, ...result.processDataMap }));
    }

    return () => {
      mountedRef.current = false;
      viewVersionRef.current++;
      detachStream();
    };
  }, []);

  const loadSessions = useCallback(async () => {
    const epoch = getSessionEpoch();
    const request = ++sessionsRequestRef.current;
    const valid = () => mountedRef.current && epoch === getSessionEpoch() && request === sessionsRequestRef.current;
    if (!initialSessionsLoadedRef.current) {
      setLoadingSessions(true);
    }
    try {
      const res = await getChatSessions();
      if (valid() && res.code === 200) {
        setSessions((res.data || []).filter(session => !deletedSessions.has(session.id)));
      }
    } catch {
      // ignore
    } finally {
      if (valid()) {
        setLoadingSessions(false);
        initialSessionsLoadedRef.current = true;
      }
    }
  }, []);

  useEffect(() => {
    loadSessions();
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

  useEffect(() => {
    let cancelled = false;
    const loadTargets = async () => {
      const epoch = getSessionEpoch();
      const current = () => !cancelled && epoch === getSessionEpoch();
      setLoadingTargets(true);
      setTargetsStatus('loading');
      try {
        const [clusterRes, hostRes] = await Promise.all([
          getClusterList(),
          getHostList(),
        ]);

        if (!current()) return;

        if (hostRes.code !== 200 || !Array.isArray(hostRes.data) || clusterRes.code !== 200 || !Array.isArray(clusterRes.data)) throw new Error('Target catalog unavailable');
        const allHosts = hostRes.data;

        if (clusterRes.code === 200 && clusterRes.data) {
          const detailPromises = clusterRes.data.map(c => getClusterDetail(c.id));
          const details = await Promise.all(detailPromises);
          if (!current()) return;
          if (details.some(d => d.code !== 200 || !d.data)) throw new Error('Cluster details unavailable');
          const clusterDetails = details.map(d => d.data as ClusterDetailVO);
          setClusters(clusterDetails);
        }
        setHosts(allHosts);
        setTargetsStatus('ready');
      } catch {
        if (current()) setTargetsStatus('error');
      } finally {
        if (current()) setLoadingTargets(false);
      }
    };
    loadTargets();
    return () => { cancelled = true; };
  }, [sessionEpoch]);

  const targetTreeData = useMemo<TreeNode[]>(() => {
    const clusteredAgentIds = new Set<string>();
    const treeNodes: TreeNode[] = [];

    for (const cluster of clusters) {
      {
        (cluster.agents || []).forEach(a => clusteredAgentIds.add(a.id));
        treeNodes.push({
          title: `${cluster.name} (${cluster.agents?.length || 0})`,
          value: `cluster_${cluster.id}`,
          key: `cluster_${cluster.id}`,
          selectable: false,
          children: (cluster.agents || []).map(agent => ({
            title: `${agent.hostname} (${agent.ip})`,
            value: agent.id,
            key: agent.id,
          })),
        });
      }
    }

    const ungrouped = hosts.filter(h => !clusteredAgentIds.has(h.id));
    if (ungrouped.length > 0) {
      treeNodes.push({
        title: t('chat.ungroupedHosts', { count: ungrouped.length }),
        value: 'ungrouped',
        key: 'ungrouped',
        selectable: false,
        children: ungrouped.map(agent => ({
          title: `${agent.hostname} (${agent.ip})`,
          value: agent.id,
          key: agent.id,
        })),
      });
    }

    return treeNodes;
  }, [clusters, hosts, t]);

  const loadMessages = useCallback(async (sessionId: string) => {
    const epoch = getSessionEpoch();
    const version = viewVersionRef.current;
    const isCurrentView = () => mountedRef.current && epoch === getSessionEpoch() && version === viewVersionRef.current && !deletedSessions.has(sessionId);
    try {
      // Older consumers/tests may provide only the legacy API module surface.
      const recovery = 'getChatRecovery' in aiApi ? await aiApi.getChatRecovery(sessionId) : null;
      if (!isCurrentView()) return;
      if (recovery && (recovery.code !== 200 || recovery.data?.sessionId !== sessionId)) throw new Error('Recovery unavailable');
      const res = recovery ? { code: 200, data: recovery.data.messages } : await getChatMessages(sessionId);
      if (isCurrentView() && res.code === 200) {
        const msgs = sortChatMessages(res.data || []);
        setMessages(msgs);
        contextRefreshBlocked.current.delete(sessionId);
        const newProcessDataMap: Record<number, ProcessData> = {};
        for (const msg of msgs) {
          if (msg.role === 'assistant' && msg.sessionId === sessionId) {
            const parsed = historyProcessData(msg);
            if (parsed) newProcessDataMap[msg.id] = parsed;
          }
        }
        setProcessDataMap(prev => ({ ...prev, ...newProcessDataMap }));
        if (recovery?.data.run && !['INTERRUPTED', 'UNKNOWN'].includes(recovery.data.run.status)) {
          recoverRunRef.current(recovery.data.run, msgs);
        } else if (recovery?.data.run && ['INTERRUPTED', 'UNKNOWN'].includes(recovery.data.run.status)) {
          const run = recovery.data.run;
          const persisted = run.assistantMessageId != null && msgs.some(msg => msg.id === run.assistantMessageId
            && msg.role === 'assistant' && msg.sessionId === sessionId);
          if (!persisted) setMessages([...msgs, {
            id: run.assistantMessageId ?? -1, sessionId, role: 'assistant',
            content: `${run.content}\n\n> ${t('workspace.streamInterrupted')}`, createdAt: '',
          }]);
          message.error(t('workspace.streamInterrupted'));
        }
      }
      return isCurrentView() && res.code === 200;
    } catch {
      if (isCurrentView()) message.error(t('chat.loadMessagesFailed'));
      return false;
    }
  }, [setMessages, t]);

  const resetStreamingUI = useCallback(() => {
    setIsStreaming(false);
    setLoading(false);
    setStreamingContent('');
    setStreamingPlan(null);
    setStreamingStepIndex(-1);
    setStreamingThinkingLog([]);
    setStreamingAgent('');
    setStreamingStepDescription('');
    setStreamingToolCalls([]);
    setStreamingSegments([]);
    setPendingApprovals([]);
    setApprovalLoading(false);
    userScrolledUpRef.current = false;
    setUserScrolledUp(false);
    setPlanConfirmationStatus(undefined);
    setPlanId(undefined);
    setReviewResult(undefined);
    setParallelProgress([]);
    setPlanConfirmLoading(false);
    setCheckpointSteps(new Set());
    setCheckpointLoading(null);
  }, []);

  const handleSelectSession = useCallback((sessionId: string) => {
    if (deletedSessions.has(sessionId)) return false;
    clearAttachments();
    viewVersionRef.current++;
    currentSessionIdRef.current = sessionId;
    detachStream();
    setMessages([]);
    clearPendingOutgoing();
    setProcessDataMap({});
    setApprovalLoading(false);
    setPlanConfirmLoading(false);
    setCheckpointLoading(null);
    if (activeStream && activeStream.sessionId !== sessionId) {
      resetStreamingUI();
    }

    setCurrentSessionId(sessionId);

    if (activeStream && activeStream.sessionId === sessionId) {
      attachToActiveStream();
    } else if (completedStreamResult && completedStreamResult.sessionId === sessionId) {
      const result = completedStreamResult;
      setMessages(result.messages);
      setProcessDataMap(prev => ({ ...prev, ...result.processDataMap }));
    } else {
      loadMessages(sessionId);
    }
    return true;
  }, [loadMessages, resetStreamingUI, attachToActiveStream, clearPendingOutgoing]);

  /** Context mutations invalidate completed-response caches; refresh remains GET-only. */
  const reloadCurrentSessionHistory = useCallback(async () => {
    const sessionId = currentSessionIdRef.current;
    if (!sessionId || sessionEpoch !== getSessionEpoch() || deletedSessions.has(sessionId)) return false;
    if (activeStream?.sessionId === sessionId) return false;
    contextRefreshBlocked.current.add(sessionId);
    if (completedStreamResult?.sessionId === sessionId) {
      completedStreamResult = null;
      completedStreamOwner = null;
    }
    viewVersionRef.current++;
    detachStream();
    resetStreamingUI();
    setProcessDataMap({});
    return await loadMessages(sessionId);
  }, [sessionEpoch, loadMessages, resetStreamingUI]);

  const handleNewChat = useCallback(() => {
    targetSelections.delete(null);
    notifyTargets();
    setDraftWorkspaceClusterId(null);
    clearAttachments();
    viewVersionRef.current++;
    currentSessionIdRef.current = null;
    detachStream();
    setProcessDataMap({});
    resetStreamingUI();
    setCurrentSessionId(null);
    setMessages([]);
    clearPendingOutgoing();
  }, [resetStreamingUI, clearPendingOutgoing]);

  useEffect(() => {
    const onDelete = (sessionId: string) => {
      targetSelections.delete(sessionId);
      notifyTargets();
      sessionsRequestRef.current++;
      setLoadingSessions(false);
      setSessions(prev => prev.filter(session => session.id !== sessionId));
      void loadSessions();
      if (currentSessionIdRef.current === sessionId) {
        clearAttachments();
        viewVersionRef.current++;
        currentSessionIdRef.current = null;
        detachStream();
        resetStreamingUI();
        setCurrentSessionId(null);
        setMessages([]);
        clearPendingOutgoing();
        setProcessDataMap({});
      }
    };
    deleteSubscribers.add(onDelete);
    return () => { deleteSubscribers.delete(onDelete); };
  }, [detachStream, resetStreamingUI, loadSessions, clearPendingOutgoing]);

  const handleDeleteSession = useCallback(async (sessionId: string) => {
    if (activeStream && (!activeStream.sessionId || activeStream.sessionId === sessionId)) {
      message.warning(t('chat.stopStreamBeforeDelete', 'Stop the active response before deleting this conversation.'));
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
  }, [loadSessions, resetStreamingUI, t]);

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

  const handleProviderChange = useCallback((val: string) => {
    setProvider(val);
    setModel('');
  }, []);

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

  const handleApprove = useCallback(async (taskId: string) => {
    const stream = attachedStreamRef.current;
    if (!stream || !canDecideLegacyApproval(stream) || !stream.pendingApprovals.some(a => a.taskId === taskId && a.status === 'pending')) return;
    const epoch = getSessionEpoch(), version = viewVersionRef.current;
    const valid = () => epoch === getSessionEpoch() && activeStream === stream;
    const visible = () => valid() && mountedRef.current && version === viewVersionRef.current && attachedStreamRef.current === stream;
    setApprovalLoading(true);
    try {
      const res = await approveExecution(taskId);
      if (!valid()) return;
      if (res.code === 200) {
        stream.pendingApprovals = stream.pendingApprovals.map(a => a.taskId === taskId && a.status === 'pending' ? { ...a, status: 'approved' as const } : a);
        notifyStream(stream);
        if (res.data?.suspended && currentSessionIdRef.current) window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', {
          detail: { sessionId: currentSessionIdRef.current, runId: res.data.resumedRunId || null },
        }));
        if (visible()) message.success(t('chat.executionConfirmed'));
      } else if (visible()) {
        message.error(res.message || t('common.error'));
      }
    } catch {
      if (visible()) message.error(t('common.error'));
    } finally {
      if (visible()) setApprovalLoading(false);
    }
  }, [canDecideLegacyApproval, t]);

  const handleReject = useCallback(async (taskId: string) => {
    const stream = attachedStreamRef.current;
    if (!stream || !canDecideLegacyApproval(stream) || !stream.pendingApprovals.some(a => a.taskId === taskId && a.status === 'pending')) return;
    const epoch = getSessionEpoch(), version = viewVersionRef.current;
    const valid = () => epoch === getSessionEpoch() && activeStream === stream;
    const visible = () => valid() && mountedRef.current && version === viewVersionRef.current && attachedStreamRef.current === stream;
    setApprovalLoading(true);
    try {
      const res = await rejectExecution(taskId);
      if (!valid()) return;
      if (res.code === 200) {
        stream.pendingApprovals = stream.pendingApprovals.map(a => a.taskId === taskId && a.status === 'pending' ? { ...a, status: 'rejected' as const } : a);
        notifyStream(stream);
        if (res.data?.suspended && currentSessionIdRef.current) window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', {
          detail: { sessionId: currentSessionIdRef.current, runId: res.data.resumedRunId || null },
        }));
        if (visible()) message.success(t('chat.executionCancelled'));
      } else if (visible()) {
        message.error(res.message || t('common.error'));
      }
    } catch {
      if (visible()) message.error(t('common.error'));
    } finally {
      if (visible()) setApprovalLoading(false);
    }
  }, [canDecideLegacyApproval, t]);

  const viewVersion = viewVersionRef.current;
  const doSend = useCallback(async (text: string, retryMessages?: AiChatMessage[], recovered?: ChatRunSnapshot) => {
    if (!mountedRef.current || sessionEpoch !== getSessionEpoch()) return;
    if (!recovered && currentSessionIdRef.current && contextRefreshBlocked.current.has(currentSessionIdRef.current)) return;
    if (!recovered && currentSessionIdRef.current && !targetPreferencesLoaded) return;
    if (recovered ? recovered.sessionId !== currentSessionIdRef.current
      : viewVersion !== viewVersionRef.current || currentSessionIdRef.current !== currentSessionId) return;
    if (!recovered && messages !== messagesRef.current) return;
    const resourceSession = resourceSessionRef.current;
    if (!recovered && resourceSession && (
      resourceSession.sessionId !== currentSessionIdRef.current
      || resourceSession.status === 'loading'
      || resourceSession.status === 'blocked'
      || (resourceSession.status === 'bound' && !resourceSession.conversationAvailable)
    )) return;
    if (!recovered && (!text || loading)) return;
    if (!recovered && attachmentsRef.current.some(item => item.status !== 'ready')) return;
    const activeSessionId = activeStream?.sessionId || '';
    const visibleSessionId = currentSessionIdRef.current || '';
    if (activeStream && (activeSessionId === visibleSessionId || (!visibleSessionId && !activeSessionId))) {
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
      message.warning(t('chat.waitForSessionDelete', 'Wait for the conversation deletion to finish before sending a message.'));
      return;
    }
    viewVersionRef.current++;
    const epoch = sessionEpoch;
    const isCurrentEpoch = () => epoch === getSessionEpoch();

    const sentAttachments = recovered || retryMessages ? [] : attachmentsRef.current.flatMap(item => item.attachment ? [item.attachment] : []);
    const userMsg: AiChatMessage = {
      id: Date.now(),
      sessionId: currentSessionId || '',
      role: 'user',
      content: text,
      ...(sentAttachments.length ? { attachments: sentAttachments } : {}),
      createdAt: new Date().toISOString(),
    };

    const currentMessages = retryMessages ?? [...messages, userMsg];
    setMessages(currentMessages);
    setInputValue('');
    writeChatDraft('');
    if (!recovered && !retryMessages) clearAttachments();
    setLoading(true);
    setIsStreaming(true);
    setStreamingContent('');
    setStreamingPlan(null);
    setStreamingStepIndex(-1);
    setStreamingThinkingLog([]);
    setStreamingAgent('');
    setStreamingStepDescription('');
    setStreamingToolCalls([]);
    setStreamingSegments([]);
    setPendingApprovals([]);

    setPlanId(undefined);
    setPlanConfirmationStatus(undefined);

    const submittedSelection = targetSelections.get(currentSessionId) ?? defaultTargetSelection();
    const actualTargetIds = submittedSelection.ids?.filter(id => !id.startsWith('cluster_') && id !== 'ungrouped');
    if (!recovered && resourceSession?.status !== 'bound' && !pendingTargetSubmission) {
      targetSelections.set(currentSessionId, submittedSelection);
      pendingTargetSubmission = { sessionId: currentSessionId, selection: submittedSelection };
    }

    const requestData = {
      executionMode,
      ...(!currentSessionId ? { workspaceClusterId: activeWorkspaceClusterId } : {}),
      ...(selectedAgentKey ? { agentKey: selectedAgentKey } : {}),
      sessionId: currentSessionId || undefined,
      message: text,
      ...(sentAttachments.length ? { attachmentIds: sentAttachments.map(item => item.id) } : {}),
      provider: provider === 'default' ? undefined : provider,
      model: model || undefined,
      enableTools: executionMode === 'PLAN' ? true : enableTools,
      ...(resourceSession?.status === 'bound' ? {} : {
        targetAgentIds: actualTargetIds,
      }),
    };

    let streamSessionId = recovered?.sessionId || currentSessionId || '';

    pendingPlatformOperationsRef.current = [];
    const singletonState: ActiveStreamState = {
      sessionId: streamSessionId,
      runId: recovered?.runId,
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
      pendingPlatformOperations: [],
      messages: currentMessages,
      onStateChange: undefined,
      planConfirmationStatus: undefined,
      reviewResult: undefined,
      parallelProgress: [],
    };
    completedStreamResult = null;
    completedStreamOwner = null;
    latestStream = singletonState;
    activeStream = singletonState;
    attachedStreamRef.current = singletonState;
    attachToActiveStream();

    const singletonCheckpoints = new Set<number>();
    streamCheckpoints.set(singletonState, singletonCheckpoints);
    let streamError: string | null = null;

    const transport: typeof aiApi.sendChatRunStream = 'sendChatRunStream' in aiApi
      ? aiApi.sendChatRunStream
      : (data, onEvent, onError, onComplete) => sendChatStream(data!, onEvent, onError, onComplete);
    const handleEvent = (event: AgentEvent & { toolCallId?: string }) => {
        if (!isCurrentEpoch() || activeStream !== singletonState) return;
        if (event.type !== 'SESSION' && event.sessionId && event.sessionId !== singletonState.sessionId) return;
        // Finalization may have persisted the assistant while the run still owns
        // cleanup. Observe its terminal waterline without replaying presentation/actions.
        // STEER_APPLIED still refreshes the queue projection and deduplicates by message id.
        if (event.type !== 'SESSION' && event.type !== 'STEER_APPLIED' && hasPersistedRunMessage(singletonState)) return;
        const appendTextSegment = (value?: string) => {
          if (!value) return;
          const segments = singletonState.segments;
          const last = segments[segments.length - 1];
          singletonState.segments = last?.kind === 'text'
            ? [...segments.slice(0, -1), { kind: 'text', text: last.text + value }]
            : [...segments, { kind: 'text', text: value }];
        };
        switch (event.type) {
          case 'SESSION':
            if (event.sessionId) {
              if (streamSessionId && event.sessionId !== streamSessionId) return;
              if (!('sendChatRunStream' in aiApi)) acceptTargetSubmission(event.sessionId);
              const assignedSessionId = event.sessionId;
              if (!recovered) markRecentSession(assignedSessionId);
              streamSessionId = assignedSessionId;
              singletonState.sessionId = assignedSessionId;
              if (!currentSessionIdRef.current) {
                currentSessionIdRef.current = assignedSessionId;
                setCurrentSessionId(assignedSessionId);
              }
              setSessions(prev => prev.some(session => session.id === assignedSessionId)
                ? prev
                : [{ id: assignedSessionId, title: text.slice(0, 50), provider: 'default', messageCount: 1,
                    createdAt: new Date().toISOString(), updatedAt: new Date().toISOString() }, ...prev]);
              void loadSessions();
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
          case 'TOOL_CALL': {
            const toolCallId = event.callId ?? event.toolCallId ?? event.metadata?.callId;
            const newCall: AiToolCall = { toolCallId, toolName: event.toolName || '', toolArgs: event.toolArgs || '' };
            singletonState.toolCalls = [...singletonState.toolCalls, newCall];
            singletonState.segments = [...singletonState.segments, { kind: 'tool', call: newCall }];
            break;
          }
          case 'TOOL_RESULT': {
            const toolCallId = event.callId ?? event.toolCallId ?? event.metadata?.callId;
            const trusted = parseWorkflowDraftResult(event.workflowDraftResult);
            if (trusted && event.callId === trusted.callId && event.toolName === trusted.toolName) {
              const match = singletonState.toolCalls.findIndex(tc => tc.toolCallId === event.callId && tc.toolName === trusted.toolName);
              if (match >= 0 && !singletonState.toolCalls.some(tc => tc.workflowDraftResult?.callId === trusted.callId)) {
                singletonState.toolCalls = singletonState.toolCalls.map((tc, i) => i === match ? { ...tc, workflowDraftResult: trusted } : tc);
              }
            }
            const ridx = [...singletonState.toolCalls].reverse().findIndex(tc =>
              tc.toolResult === undefined && (toolCallId !== undefined
                ? tc.toolCallId === toolCallId
                : tc.toolCallId === undefined && tc.toolName === event.toolName)
            );
            if (ridx >= 0) {
              const realIdx = singletonState.toolCalls.length - 1 - ridx;
              singletonState.toolCalls = singletonState.toolCalls.map((tc, i) => i === realIdx ? { ...tc, toolResult: event.toolResult } : tc);
            }
            singletonState.segments = singletonState.segments.map(segment => {
              if (segment.kind !== 'tool') return segment;
              const match = toolCallId !== undefined
                ? segment.call.toolCallId === toolCallId
                : segment.call.toolCallId === undefined && segment.call.toolName === event.toolName
                  && segment.call.toolResult === undefined;
              return match ? { ...segment, call: { ...segment.call, toolResult: event.toolResult } } : segment;
            });
            break;
          }
          case 'PLATFORM_OPERATION_CONFIRMATION': {
            const data = event.platformOperationData as unknown as PlatformOperationRequest | undefined;
            if (data?.operationId && data.action) {
              singletonState.pendingPlatformOperations = [...(singletonState.pendingPlatformOperations || []).filter(item => item.operationId !== data.operationId), data];
              pendingPlatformOperationsRef.current = singletonState.pendingPlatformOperations;
              setPendingPlatformOperations([...pendingPlatformOperationsRef.current]);
            }
            break;
          }
          case 'CONTENT':
            if (!hasPersistedRunMessage(singletonState)) {
              singletonState.content += (event.content || '');
              appendTextSegment(event.content);
            }
            break;
          case 'STEP_COMPLETE':
            singletonState.agent = '';
            singletonState.stepDescription = '';


            break;
          case 'ERROR':
            streamError = event.content || t('common.error');
            if (attachedStreamRef.current === singletonState) message.error(event.content || t('common.error'));
            break;
          case 'APPROVAL':
            if (event.approvalData && typeof event.approvalData.taskId === 'string') {
              const approval: ApprovalRequest = {
                taskId: event.approvalData.taskId as string,
                description: (event.approvalData.description as string) || event.content || t('chat.needConfirmation'),
                status: 'pending',
                createdAt: new Date().toISOString(),
              };
              singletonState.pendingApprovals = [...singletonState.pendingApprovals, approval];

            }
            break;
          case 'STEER_APPLIED': {
            // The optimistic placeholder has served its purpose; the persisted row
            // below is the only timeline entry once the server confirms delivery.
            removePendingOutgoing(undefined, event.content);
            const applied = appendSteerApplied(singletonState.messages, event, singletonState.sessionId);
            if (applied.inserted) {
              singletonState.messages = applied.messages;
              if (mountedRef.current && currentSessionIdRef.current === singletonState.sessionId
                  && attachedStreamRef.current === singletonState) {
                setMessages([...singletonState.messages]);
              }
            }
            window.dispatchEvent(new CustomEvent(CHAT_QUEUE_REFRESH_EVENT, {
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
            const refMsg = `[${t('ai.chat.reflection')}] ${event.content || ''}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, refMsg];

            break;
          }
          case 'SUBTASK_STARTED': {
            const stAgent = event.metadata?.agentName || event.agent || '';
            const stMsg = `[${t('ai.chat.subtask_started', { agent: stAgent, description: event.content || '' })}]`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, stMsg];

            break;
          }
          case 'SUBTASK_COMPLETED': {
            const scMsg = `[${t('ai.chat.subtask_completed')}] ${event.content || ''}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, scMsg];

            break;
          }
          case 'SUBTASK_PROGRESS': {
            const spMsg = `[${t('ai.chat.subtask_progress')}] ${event.content || ''}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, spMsg];

            break;
          }
          case 'PLAN_AWAIT_CONFIRMATION':
            singletonState.planId = event.planId;

            singletonState.planConfirmationStatus = 'awaiting';
            if (event.plan) {
              singletonState.plan = event.plan;

            }

            break;
          case 'PLAN_CONFIRMED':
            singletonState.planId = undefined;

            singletonState.planConfirmationStatus = 'confirmed';

            singletonState.thinkingLog = [...singletonState.thinkingLog, `[${t('ai.chat.plan_confirmed')}]`];

            break;
          case 'PLAN_REJECTED':
            singletonState.planId = undefined;

            singletonState.planConfirmationStatus = 'rejected';

            singletonState.thinkingLog = [...singletonState.thinkingLog, `[${t('ai.chat.plan_rejected')}]`];

            break;
          case 'STEP_RETRY': {
            const retryMsg = `[${t('ai.chat.step_retry')}] Step ${event.stepIndex ?? '?'}: ${event.content || ''}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, retryMsg];

            break;
          }
          case 'PLAN_SUMMARY':
            if (event.content && !hasPersistedRunMessage(singletonState)) {
              singletonState.content += event.content;
              appendTextSegment(event.content);
            }
            if (event.plan) {
              singletonState.plan = event.plan;

            }
            break;
          case 'REVIEW_START': {
            const rsMsg = `[${t('ai.chat.review_start')}]`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, rsMsg];

            break;
          }
          case 'REVIEW_COMPLETE': {
            singletonState.reviewResult = event.content || '';

            const rcMsg = `[${t('ai.chat.review_complete')}] ${event.content || ''}`;
            singletonState.thinkingLog = [...singletonState.thinkingLog, rcMsg];

            break;
          }
          case 'PARALLEL_START': {
            const pg = event.parallelGroup ?? 0;
            const total = event.totalTasks ?? 0;
            const newProgress = [...(singletonState.parallelProgress || []), { group: pg, completed: 0, total }];
            singletonState.parallelProgress = newProgress;

            const psMsg = `[${t('ai.chat.parallel_start')}] Group ${pg}: ${total} tasks`;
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

            const pcMsg = `[${t('ai.chat.parallel_complete')}] Group ${pcg}`;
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

            if (event.stepIndex !== undefined) {
              singletonCheckpoints.add(event.stepIndex);
            }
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
        notifyStream(singletonState);
      };
    const controller = transport(
      recovered ? null : requestData,
      handleEvent,
      (err: Error) => {
        if (!isCurrentEpoch() || activeStream !== singletonState) return;
        singletonState.isStreaming = false;
        const interruptedId = Date.now() + 1;
        const interruptedProcess: ProcessData = {
          plan: singletonState.plan,
          thinkingLog: [...singletonState.thinkingLog],
          toolCalls: [...singletonState.toolCalls],
          reviewResult: singletonState.reviewResult,
        };
        const result: CompletedStreamResult = {
          sessionId: streamSessionId,
          messages: hasPersistedRunMessage(singletonState) ? [...singletonState.messages] : [...singletonState.messages, {
            id: interruptedId, sessionId: streamSessionId, role: 'assistant',
            toolResults: liveToolResults(singletonState.toolCalls),
            content: `${singletonState.content}\n\n> ${t('workspace.streamInterrupted')}`, createdAt: new Date().toISOString(),
          }],
          processDataMap: { [interruptedId]: { ...interruptedProcess, toolResults: liveToolResults(singletonState.toolCalls) } },
        };
        streamResults.set(singletonState, result);
        completedStreamResult = result;
        completedStreamOwner = singletonState;
        if (streamSubscribers.get(singletonState)?.size) {
          notifyStreamNow(singletonState);
          message.error(err.message || t('common.error'));
        }
        activeStream = null;
      },
      () => {
        if (!isCurrentEpoch() || activeStream !== singletonState) return;
        singletonState.isStreaming = false;

        const tempMsgId = Date.now() + 1;
        if (!hasPersistedRunMessage(singletonState) && (singletonState.content || streamError || liveToolResults(singletonState.toolCalls).length)) {
          const assistantMsg: AiChatMessage = {
            id: tempMsgId,
            sessionId: streamSessionId,
            role: 'assistant',
            content: streamError ? `${singletonState.content}\n\n> ${streamError}` : singletonState.content,
            toolResults: liveToolResults(singletonState.toolCalls),
            createdAt: new Date().toISOString(),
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

        const result = { sessionId: streamSessionId, messages: [...singletonState.messages], processDataMap: localProcessData };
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
          completedStreamResult = {
            sessionId: streamSessionId,
            messages: [...singletonState.messages],
            processDataMap: localProcessData,
          };
        }

        activeStream = null;
        if (isViewingThisSession) attachedStreamRef.current = null;
        if (mountedRef.current) {
          loadSessions();
          // AI titles are generated just after the run finalizer commits; refresh once they settle.
          window.setTimeout(() => { void loadSessions(); }, 5000);
          window.setTimeout(() => { void loadSessions(); }, 11000);
        }

        const finalizeVersion = viewVersionRef.current;
        const finalize = async () => {
          const valid = () => isCurrentEpoch() && latestStream === singletonState && !!streamSessionId && !deletedSessions.has(streamSessionId);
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
              const res = await getChatMessages(streamSessionId);
              await waitForDeletes();
              if (valid() && res.code === 200) {
                const msgs = sortChatMessages(res.data || []);
                const newProcessDataMap: Record<number, ProcessData> = {};
                for (const msg of msgs) {
                  if (msg.role === 'assistant' && msg.sessionId === streamSessionId) {
                    const parsed = historyProcessData(msg);
                    if (parsed) newProcessDataMap[msg.id] = parsed;
                  }
                }
                if (mountedRef.current && viewVersionRef.current === finalizeVersion && currentSessionIdRef.current === streamSessionId && !activeStream) {
                  // Only update messages if server returned data, otherwise preserve local state
                  // This prevents conversation from disappearing when server returns empty array
                  if (msgs.length > 0) {
                    setMessages(msgs);
                  }
                  if (Object.keys(newProcessDataMap).length > 0) {
                    setProcessDataMap(prev => ({ ...prev, ...newProcessDataMap }));
                  }
                }
                if (!activeStream && completedStreamOwner === singletonState && completedStreamResult && completedStreamResult.sessionId === streamSessionId) {
                  completedStreamResult = {
                    sessionId: streamSessionId,
                    messages: msgs.length ? msgs : completedStreamResult.messages,
                    processDataMap: { ...completedStreamResult.processDataMap, ...newProcessDataMap },
                  };
                }
              }
            } catch { /* Ignore failed finalization. */ }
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

        setTimeout(() => { if (isCurrentEpoch()) inputRef.current?.focus(); }, 100);
      },
      recovered,
      (run: ChatRunSnapshot) => {
        if (!isCurrentEpoch() || activeStream !== singletonState) return;
        if (!recovered || pendingTargetSubmission?.sessionId === run.sessionId) acceptTargetSubmission(run.sessionId);
        singletonState.runId = run.runId;
        singletonState.assistantMessageId = run.assistantMessageId;
        streamError = (run as aiApi.RecoverableChatRun).error || (run.status === 'FAILED' ? t('common.error') : null);
        if (run.status === 'FAILED' && attachedStreamRef.current === singletonState)
          message.error(streamError || t('common.error'));
        pendingRunStops.get(singletonState)?.();
        pendingRunStops.delete(singletonState);
      },
      (run: aiApi.RecoverableChatRun) => {
        if (!isCurrentEpoch() || activeStream !== singletonState) return;
        singletonState.content = '';
        singletonState.plan = null;
        singletonState.thinkingLog = [];
        singletonState.toolCalls = [];
        singletonState.pendingApprovals = [];
        singletonState.agent = '';
        singletonState.stepDescription = '';
        singletonState.stepIndex = -1;
        singletonState.planId = undefined;
        singletonState.planConfirmationStatus = undefined;
        singletonState.reviewResult = undefined;
        singletonState.parallelProgress = [];
        singletonCheckpoints.clear();
        if (!hasPersistedRunMessage(singletonState)) {
          singletonState.content = run.content;
          for (const event of run.presentationEvents || []) handleEvent(event);
        }
        notifyStream(singletonState);
      },
    );

    singletonState.controller = controller;
    abortRef.current = controller;
  }, [sessionEpoch, viewVersion, loading, currentSessionId, activeWorkspaceClusterId, provider, model, enableTools, executionMode, selectedTargetIds, selectedAgentKey, loadSessions, resetStreamingUI, attachToActiveStream, messages, removePendingOutgoing, t]);

  useLayoutEffect(() => {
    recoverRunRef.current = (run, history) => {
      if (run.sessionId === currentSessionIdRef.current) void doSend('', history, run);
    };
  }, [doSend]);

  useEffect(() => {
    const handler = (native: Event) => {
      const detail = (native as CustomEvent<{ sessionId?: string; runId?: string | null; afterRunId?: string | null }>).detail;
      if (!detail?.sessionId || detail.sessionId !== currentSessionIdRef.current) return;
      let attempts = 20;
      const poll = () => {
        const epoch = getSessionEpoch();
        void aiApi.getChatRecovery(detail.sessionId as string).then(recovery => {
          if (epoch !== getSessionEpoch()) return;
          const run = recovery?.data?.run;
          // afterRunId only attaches to a *new* run. Polling again keeps the old run
          // from being reattached after the queue was handed to the server.
          const isNewRun = !detail.afterRunId || (run != null && run.runId !== detail.afterRunId);
          if (run && isNewRun && (!detail.runId || run.runId === detail.runId)
              && !['INTERRUPTED', 'UNKNOWN'].includes(run.status)) {
            recoverRunRef.current(run, recovery.data.messages);
          } else if (attempts-- > 0) {
            window.setTimeout(poll, 800);
          }
        }).catch(() => { if (attempts-- > 0) window.setTimeout(poll, 800); });
      };
      window.setTimeout(poll, 200);
    };
    window.addEventListener('easyshell:chat-resumed', handler);
    return () => window.removeEventListener('easyshell:chat-resumed', handler);
  }, []);

  useEffect(() => {
    if (currentSessionId && !isStreaming && 'acknowledgeChatSubmission' in aiApi) {
      // Keep the association throughout the run, including same-session sends
      // whose SESSION event does not change React state.
      aiApi.acknowledgeChatSubmission(currentSessionId);
    }
  }, [currentSessionId, isStreaming]);

  useEffect(() => {
    if (!('recoverChatSubmission' in aiApi) || currentSessionIdRef.current || activeStream) return;
    const epoch = getSessionEpoch();
    const version = viewVersionRef.current;
    let disposed = false;
    const valid = () => !disposed && mountedRef.current && epoch === getSessionEpoch()
      && version === viewVersionRef.current && !currentSessionIdRef.current && !activeStream;
    void aiApi.recoverChatSubmission().then(run => {
      if (!run || !valid()) return;
      acceptTargetSubmission(run.sessionId);
      currentSessionIdRef.current = run.sessionId;
      setCurrentSessionId(run.sessionId);
      recoverRunRef.current(run, []);
    }).catch(error => {
      if (valid()) message.error(error instanceof Error ? error.message : 'UNKNOWN');
    });
    return () => { disposed = true; };
  }, [sessionEpoch]);

  const handleSend = useCallback(() => {
    const text = inputValue.trim();
    const hasReadyAttachment = attachmentsRef.current.some(item => item.status === 'ready');
    if (!text && !hasReadyAttachment) return;
    doSend(text || t('chat.attachments.defaultPrompt'));
  }, [inputValue, doSend, t]);

  /** Send a captured composer text without waiting for the controlled input to re-render. */
  const handleSendText = useCallback((text: string) => {
    const value = text.trim();
    if (value) doSend(value);
  }, [doSend]);

  /**
   * Offer a follow-up to the server. A running turn may accept it as a steer; the
   * server otherwise persists it as a queue row. The timeline only changes when the
   * run emits STEER_APPLIED, never from this response.
   */
  const handleSteer = useCallback(async (request: AiChatRequest): Promise<AiChatQueueItem | null> => {
    const value = request.message?.trim();
    const sessionId = currentSessionIdRef.current;
    if (!value || !sessionId || (request.sessionId && request.sessionId !== sessionId)) return null;
    const epoch = getSessionEpoch();
    try {
      const response = await steerChat(sessionId, { ...request, sessionId, message: value });
      if (epoch !== getSessionEpoch()) return null;
      if (response.code !== 200 || !response.data) {
        message.error(response.message || t('workspace.steerFailed'));
        return null;
      }
      setInputValue('');
      writeChatDraft('');
      return response.data;
    } catch {
      if (epoch === getSessionEpoch()) {
        message.error(t('workspace.steerFailed'));
      }
      return null;
    }
  }, [t]);

  /** Explicit one-click continuation after a human approves a blocked shell action. */
  const handleContinueAfterApproval = useCallback(() => {
    if (!mountedRef.current || activeStream || loading || !currentSessionIdRef.current) return;
    void doSend(t('workspace.approvalContinuePrompt'));
  }, [doSend, loading, t]);

  const handleRetry = useCallback(() => {
    if (messages !== messagesRef.current) return;
    const lastUserIndex = messages.length - 1 - [...messages].reverse().findIndex(m => m.role === 'user');
    if (lastUserIndex < messages.length) {
      doSend(messages[lastUserIndex].content, messages.slice(0, lastUserIndex + 1));
    }
  }, [messages, doSend]);

  const handleStop = useCallback(() => {
    if (!activeStream || attachedStreamRef.current !== activeStream) return;
    const stoppedStream = activeStream;
    const epoch = getSessionEpoch();
    const finishStop = () => {
    if (epoch !== getSessionEpoch() || activeStream !== stoppedStream) return;
    viewVersionRef.current++;
    stoppedStream.isStreaming = false;
    const msgId = Date.now() + 1;
    const stoppedMessages = [...stoppedStream.messages];
    if (!hasPersistedRunMessage(stoppedStream)) stoppedMessages.push({
        id: msgId, sessionId: stoppedStream.sessionId, role: 'assistant',
        toolResults: liveToolResults(stoppedStream.toolCalls),
        content: (stoppedStream.content || '') + '\n\n*[' + t('chat.stopped') + ']*',
        createdAt: new Date().toISOString(),
      });
    const processDataMap: Record<number, ProcessData> = {};
    if (stoppedStream.plan || stoppedStream.thinkingLog.length || stoppedStream.toolCalls.length) {
      processDataMap[msgId] = { plan: stoppedStream.plan, thinkingLog: [...stoppedStream.thinkingLog], toolCalls: [...stoppedStream.toolCalls], toolResults: liveToolResults(stoppedStream.toolCalls) };
    }
    const result = { sessionId: stoppedStream.sessionId, messages: stoppedMessages, processDataMap };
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
    if (!stoppedStream.runId || epoch !== getSessionEpoch() || activeStream !== stoppedStream) return;
    void aiApi.stopChatRun(stoppedStream.runId).then(res => {
      if (res.code !== 200) throw new Error(res.message);
      finishStop();
    }).catch(() => {
      if (epoch === getSessionEpoch() && activeStream === stoppedStream) message.error(t('common.error'));
    }).finally(() => stoppingStreams.delete(stoppedStream));
    };
    if (stoppedStream.runId) requestStop();
    else pendingRunStops.set(stoppedStream, requestStop);
  }, [currentSessionId, resetStreamingUI, t]);

  const handleSuggestedPrompt = useCallback((text: string) => {
    doSend(text);
  }, [doSend]);

  const handleKeyDown = useCallback((e: React.KeyboardEvent) => {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      handleSend();
    }
  }, [handleSend]);

  const handleConfirmPlan = useCallback(async () => {
    const stream = attachedStreamRef.current;
    if (!currentSessionId || !planId || !stream || activeStream !== stream || stream.planId !== planId || stream.planConfirmationStatus !== 'awaiting') return;
    const epoch = getSessionEpoch(), version = viewVersionRef.current;
    const visible = () => epoch === getSessionEpoch() && activeStream === stream && mountedRef.current && version === viewVersionRef.current && attachedStreamRef.current === stream;
    setPlanConfirmLoading(true);
    try {
      const res = await confirmPlan(currentSessionId, planId);
      if (epoch === getSessionEpoch() && activeStream === stream && res.code === 200 && stream.planId === planId && stream.planConfirmationStatus === 'awaiting') {
        stream.planId = undefined;
        stream.planConfirmationStatus = 'confirmed';
        notifyStream(stream);
        if (res.data?.suspended && currentSessionIdRef.current) window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', {
          detail: { sessionId: currentSessionIdRef.current, runId: res.data.resumedRunId || null },
        }));
      }
      if (visible() && res.code !== 200) message.error(t('common.error'));
    } catch {
      if (visible()) message.error(t('common.error'));
    } finally {
      if (visible()) setPlanConfirmLoading(false);
    }
  }, [currentSessionId, planId, t]);

  const handleRejectPlan = useCallback(async () => {
    const stream = attachedStreamRef.current;
    if (!currentSessionId || !planId || !stream || activeStream !== stream || stream.planId !== planId || stream.planConfirmationStatus !== 'awaiting') return;
    const epoch = getSessionEpoch(), version = viewVersionRef.current;
    const visible = () => epoch === getSessionEpoch() && activeStream === stream && mountedRef.current && version === viewVersionRef.current && attachedStreamRef.current === stream;
    setPlanConfirmLoading(true);
    try {
      const res = await rejectPlan(currentSessionId, planId);
      if (epoch === getSessionEpoch() && activeStream === stream && res.code === 200 && stream.planId === planId && stream.planConfirmationStatus === 'awaiting') {
        stream.planId = undefined;
        stream.planConfirmationStatus = 'rejected';
        notifyStream(stream);
        if (res.data?.suspended && currentSessionIdRef.current) window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', {
          detail: { sessionId: currentSessionIdRef.current, runId: res.data.resumedRunId || null },
        }));
      }
      if (visible() && res.code !== 200) message.error(t('common.error'));
    } catch {
      if (visible()) message.error(t('common.error'));
    } finally {
      if (visible()) setPlanConfirmLoading(false);
    }
  }, [currentSessionId, planId, t]);

  const handlePlatformOperation = useCallback(async (operationId: string, decision: 'confirm' | 'reject') => {
    const stream = attachedStreamRef.current;
    if (!currentSessionId || !stream || activeStream !== stream || !pendingPlatformOperationsRef.current.some(item => item.operationId === operationId)) return;
    const epoch = getSessionEpoch();
    setApprovalLoading(true);
    try {
      const result = await decidePlatformOperation(currentSessionId, operationId, decision);
      if (epoch !== getSessionEpoch() || activeStream !== stream) return;
      if (result.code === 200) {
        pendingPlatformOperationsRef.current = pendingPlatformOperationsRef.current.filter(item => item.operationId !== operationId);
        stream.pendingPlatformOperations = pendingPlatformOperationsRef.current;
        setPendingPlatformOperations([...pendingPlatformOperationsRef.current]);
        notifyStream(stream);
      } else message.error(t('common.error'));
    } catch { message.error(t('common.error')); }
    finally { setApprovalLoading(false); }
  }, [currentSessionId, t]);

  const handleApproveCheckpoint = useCallback(async (stepIndex: number) => {
    const stream = attachedStreamRef.current;
    const checkpoints = stream && streamCheckpoints.get(stream);
    if (!currentSessionId || !stream || activeStream !== stream || !checkpoints?.has(stepIndex)) return;
    const epoch = getSessionEpoch(), version = viewVersionRef.current;
    const valid = () => epoch === getSessionEpoch() && activeStream === stream;
    const visible = () => valid() && mountedRef.current && version === viewVersionRef.current && attachedStreamRef.current === stream;
    setCheckpointLoading(stepIndex);
    try {
      const res = await approveCheckpoint(currentSessionId, stepIndex);
      if (!valid()) return;
      if (res.code === 200) {
        checkpoints.delete(stepIndex);
        notifyStream(stream);
      } else if (visible()) {
        message.error(t('dag.checkpoint.approveFailed', 'Approve failed'));
      }
    } catch {
      if (visible()) message.error(t('dag.checkpoint.approveFailed', 'Approve failed'));
    } finally {
      if (visible()) setCheckpointLoading(null);
    }
  }, [currentSessionId, t]);

  const handleRejectCheckpoint = useCallback(async (stepIndex: number) => {
    const stream = attachedStreamRef.current;
    const checkpoints = stream && streamCheckpoints.get(stream);
    if (!currentSessionId || !stream || activeStream !== stream || !checkpoints?.has(stepIndex)) return;
    const epoch = getSessionEpoch(), version = viewVersionRef.current;
    const valid = () => epoch === getSessionEpoch() && activeStream === stream;
    const visible = () => valid() && mountedRef.current && version === viewVersionRef.current && attachedStreamRef.current === stream;
    setCheckpointLoading(stepIndex);
    try {
      const res = await rejectCheckpoint(currentSessionId, stepIndex);
      if (!valid()) return;
      if (res.code === 200) {
        checkpoints.delete(stepIndex);
        notifyStream(stream);
      } else if (visible()) {
        message.error(t('dag.checkpoint.rejectFailed', 'Reject failed'));
      }
    } catch {
      if (visible()) message.error(t('dag.checkpoint.rejectFailed', 'Reject failed'));
    } finally {
      if (visible()) setCheckpointLoading(null);
    }
  }, [currentSessionId, t]);

  return {
    token,
    sessions, currentSessionId, loadingSessions,
    activeWorkspaceClusterId, setActiveWorkspaceClusterId,
    messages, loading, pendingMessages,
    addPendingOutgoing, markPendingOutgoing, removePendingOutgoing,
    inputValue, setInputValue,
    attachments, attachmentsUploading: attachments.some(item => item.status === 'uploading'),
    handleAddAttachments, handleRemoveAttachment,
    provider, model, setModel, enableTools, setEnableTools,
    executionMode, setExecutionMode,
    agentKey, setAgentKey, agentOptions, defaultAgentKey, agentSettingsStatus,
    selectedTargetIds, setSelectedTargetIds, targetTreeData, loadingTargets, hosts, targetsStatus,
    targetSelectionMode, resetTargetSelection, targetPersistence: targetSelection.persistence, setTargetPersistence,
    targetPreferencesLoading: !!currentSessionId && !targetPreferencesLoaded,
    streamingContent, streamingPlan, streamingStepIndex,
    streamingThinkingLog, streamingAgent, streamingStepDescription,
    streamingToolCalls, streamingSegments, isStreaming, pendingApprovals, pendingPlatformOperations, approvalLoading,
    planConfirmationStatus, reviewResult, parallelProgress, planConfirmLoading,
    processDataMap, processModalVisible, setProcessModalVisible,
    viewingProcessMsgId, setViewingProcessMsgId,
    messagesEndRef, inputRef,
    userScrolledUp, handleMessagesScroll, forceScrollToBottom,
    handleSelectSession, handleNewChat, handleDeleteSession, handleUpdateSession,
    reloadCurrentSessionHistory,
    handleProviderChange, handleCopyMessage, handleSend, handleSendText, handleSteer, handleContinueAfterApproval, handleRetry,
    handleStop, handleSuggestedPrompt, handleKeyDown,
    handleApprove, handleReject,
    handleConfirmPlan, handleRejectPlan,
    handlePlatformOperation,
    handleApproveCheckpoint, handleRejectCheckpoint,
    checkpointSteps, checkpointLoading,
    hoveredMsgId, setHoveredMsgId,
  };
}
