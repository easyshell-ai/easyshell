import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Spin, theme } from 'antd';
import {
  ArrowDownOutlined, ArrowUpOutlined, CloseOutlined, DesktopOutlined, HistoryOutlined, LineChartOutlined, SearchOutlined, SecurityScanOutlined,
} from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { visibleError } from '../../../i18n/visibleError';
import { isOwnChatMessage, maskChatSecrets } from '../../../utils/chatDisplay';
import { backgroundMessage } from '../../../utils/chatBackground';
import { chatFactsText } from '../../../utils/chatFacts';
import { splitDraftResources } from '../../../utils/chatResources';
import { ApprovalCard } from './components';
import LiveReply from './LiveReply';
import type { LiveReplyReader } from './liveReplyStore';
import type { AiToolCall, ExecutionPlan } from '../../../types';
import MessageRow from './MessageRow';
import { uniqueWorkflowDraftResults } from './workflowToolResult';
import type { WorkflowDraftResultEnvelope } from './workflowToolResult';
import type { AiChatCompaction, ApprovalRequest, ChatRunState, PendingChatMessage, PlatformOperationRequest, ProcessData, StreamSegment, TerminalChatReply } from './types';
import { settledRun } from './chatLifecycle';
import { completeNotification, isNotificationReview } from './notificationReview';
import EvidenceCards from './EvidenceCards';
import ContextCompactionNotice from './ContextCompactionNotice';
import type { ChatContextMessage } from '../../../api/chatContext';
import type { ChatQuestion, ChatQuestionDecision } from '../../../api/questions';
import type { ApprovalHistoryItem } from '../../../api/sessionApprovals';
import type { ShellInvocation } from '../../../api/shellInvocations';
import { ChatQuestionTimelineCard } from './ChatQuestionsDock';
import { buildChatTimeline, sortChatMessages } from './timeline';
import { useChatScroll } from './useChatScroll';
import { useChatWindow } from './useChatWindow';
import { EMPTY_SHELL_INVOCATIONS } from './shellInvocations';
import './chat-workspace.css';

const suggestedPrompts = [
  { icon: DesktopOutlined, text: 'chat.prompt1' },
  { icon: HistoryOutlined, text: 'chat.prompt2' },
  { icon: LineChartOutlined, text: 'chat.prompt3' },
  { icon: SecurityScanOutlined, text: 'chat.prompt4' },
];

const PLATFORM_ACTION_KEYS: Record<string, string> = {
  ADD_CLUSTER_MEMBERS: 'add',
  REMOVE_CLUSTER_MEMBER: 'remove',
  CREATE_CLUSTER: 'create',
  UPDATE_CLUSTER: 'update',
  DELETE_CLUSTER: 'delete',
  CREATE_RULE_CLUSTER: 'createRule',
  UPDATE_RULE_CLUSTER: 'updateRule',
  DELETE_RULE_CLUSTER: 'deleteRule',
  ADD_HOST: 'addHost',
  REMOVE_HOST: 'removeHost',
  TAKEOVER_HOST: 'takeoverHost',
  ADD_HOST_TAG: 'addTag',
  REMOVE_HOST_TAG: 'removeTag',
  CREATE_SCRIPT: 'createScript',
};

const EMPTY_DRAFT_RESULTS: WorkflowDraftResultEnvelope[] = [];
const EMPTY_APPROVAL_HISTORY: ApprovalHistoryItem[] = [];
const EMPTY_QUESTIONS: ChatQuestion[] = [];
const EMPTY_PENDING_MESSAGES: PendingChatMessage[] = [];

function approvalDeadline(operation: PlatformOperationRequest) {
  return typeof operation.expiresAt === 'string' ? Date.parse(operation.expiresAt) : NaN;
}

const hasText = (value: unknown): value is string => typeof value === 'string' && value.trim().length > 0;

const positiveId = (value: unknown) => Number.isSafeInteger(value) && Number(value) > 0;
const validCount = (value: unknown) => Number.isSafeInteger(value) && Number(value) >= 0;

function incompleteClusterReview(op: PlatformOperationRequest): boolean {
  const validCluster = positiveId(op.clusterId) && hasText(op.target);
  const roster = validCluster && op.target === op.clusterName && positiveId(op.membershipRevision);
  const deletion = roster && validCount(op.fieldCount) && validCount(op.valueCount);
  const members = (ids: string[] | undefined) => Array.isArray(ids) && ids.length <= 500
    && op.generations && Object.keys(op.generations).length === ids.length
    && new Set(ids).size === ids.length && ids.every(id => hasText(id) && positiveId(op.generations?.[id]));
  switch (op.action) {
    case 'CREATE_CLUSTER': return !hasText(op.name) || op.target !== op.name || typeof op.description !== 'string';
    case 'UPDATE_CLUSTER': return !validCluster || !hasText(op.name) || !hasText(op.currentName)
      || typeof op.description !== 'string';
    case 'ADD_CLUSTER_MEMBERS': return !roster || !Array.isArray(op.agentIds) || !op.agentIds.length
      || !Array.isArray(op.existingAgentIds) || !members([...op.agentIds, ...op.existingAgentIds]);
    case 'REMOVE_CLUSTER_MEMBER': return !deletion || !hasText(op.hostname) || !hasText(op.agentId) || !positiveId(op.generation);
    case 'DELETE_CLUSTER': return !deletion || !members(op.memberIds);
    default: return false;
  }
}

/** Keeps an always-stable callback that still invokes the latest prop value. */
function useLatestRef<T>(value: T) {
  const ref = useRef(value);
  useEffect(() => { ref.current = value; }, [value]);
  return ref;
}

interface ChatMessagesProps {
  contextActionsDisabled?: boolean;
  /** Loaded active context in server order, including rows outside the DOM window. */
  trustedContextMessages?: ReadonlySet<ChatContextMessage>;
  onRevertMessage?: (messageId: number) => void;
  onBranchMessage?: (messageId: number, boundary: 'BEFORE' | 'THROUGH') => void;
  messages: ChatContextMessage[];
  showSuggestions?: boolean;
  setupDetails?: React.ReactNode;
  childSessions?: React.ReactNode;
  /** Creation time of the earliest visible child session; stable fallback for legacy turns. */
  childAnchorAt?: string | null;
  loading: boolean;
  /** True while fetching persisted history for an already-selected session. */
  loadingMessages?: boolean;
  /** Older persisted pages not yet loaded; the top control and top-edge auto-load use this. */
  hasOlderMessages?: boolean;
  loadingOlderMessages?: boolean;
  onLoadOlderMessages?: () => void;
  /** Latest model-context checkpoint; never hides transcript rows. */
  compaction?: AiChatCompaction | null;
  liveReplySelected?: boolean;
  processDataMap: Record<number, ProcessData>;
  liveReply: LiveReplyReader;
  streamingPlan: ExecutionPlan | null;
  streamingStepIndex: number;
  streamingRunId?: string;
  terminalReply?: TerminalChatReply;
  streamingAgent: string;
  streamingStepDescription: string;
  streamingToolCalls: AiToolCall[];
  streamingHasDelegate: boolean;
  isStreaming: boolean;
  pendingApprovals: ApprovalRequest[];
  /** Run-owned approvals, before the page merges in persisted snapshot cards. */
  liveApprovals?: ApprovalRequest[];
  approvalLoading: boolean;
  /** Per-task in-flight approval ids so cards in a multi-card dock disable independently. */
  decidingApprovalTaskIds?: ReadonlySet<string>;
  /** Server-approved/rejected/expired approvals for this session, hydrated with the snapshot. */
  approvalHistory?: ApprovalHistoryItem[];
  shellInvocations?: ShellInvocation[];
  pendingPlatformOperations?: PlatformOperationRequest[];
  onPlatformOperation?: (operationId: string, decision: 'confirm' | 'reject') => void;
  parallelProgress: Array<{ group: number; completed: number; total: number }>;
  currentSessionId: string;
  opsIncident?: boolean;
  pendingQuestions?: ChatQuestion[];
  questionHistory?: ChatQuestion[];
  answeringQuestionId?: string | null;
  onDecideQuestion?: (questionId: string, decision: ChatQuestionDecision) => Promise<boolean>;
  onQuestionMounted?: (question: ChatQuestion) => (() => void) | undefined;
  runEnded?: boolean;
  runState?: ChatRunState;
  /** Optimistic user turns that the server has not persisted yet. */
  pendingMessages?: PendingChatMessage[];
  chatView?: number;
  onCopyMessage: (content: string) => void;
  /** Retained for caller compatibility; deliberately not exposed as an action. */
  onRetry: () => void;
  onSuggestedPrompt: (text: string) => void;
  onViewProcess: (msgId: number) => void;
  onApprove: (taskId: string) => void;
  onAlwaysApprove?: (taskId: string) => void;
  onReject: (taskId: string) => void;
}

function messageStreamSegments(msg: ChatContextMessage): StreamSegment[] | null {
  if (!msg.segments?.length) return null;
  const segments: StreamSegment[] = [];
  for (const segment of msg.segments) {
    if (segment.kind === 'text') {
      if (segment.text?.trim()) segments.push({ kind: 'text', text: segment.text });
    } else if (segment.kind === 'facts' && segment.facts && msg.role === 'assistant') {
      segments.push({ kind: 'facts', facts: segment.facts });
    } else if (segment.kind === 'tool' && segment.toolName) {
      segments.push({
        kind: 'tool',
        call: {
          toolCallId: segment.toolCallId, toolName: segment.toolName,
          toolArgs: segment.toolArgs || '', toolResult: segment.toolResult,
          toolOutcome: msg.role === 'assistant' ? segment.toolOutcome : undefined,
          ...(segment.questionId ? { questionId: segment.questionId } : {}),
          ...(segment.partStatus ? { partStatus: segment.partStatus } : {}),
        },
        ...(segment.approvalTaskId ? { approvalTaskId: segment.approvalTaskId } : {}),
      });
    }
  }
  return segments.some(segment => segment.kind !== 'text') ? segments : null;
}

function hasDelegate(segments: StreamSegment[] | undefined): boolean {
  return !!segments?.some(segment => segment.kind === 'tool' && segment.call.toolName === 'delegateTask');
}

/** Server timestamps are local "YYYY-MM-DD HH:mm:ss"; normalize before parsing. */
function timestamp(value?: string | null): number {
  if (!value) return Number.NaN;
  return Date.parse(value.replace(' ', 'T'));
}

const ChatMessages: React.FC<ChatMessagesProps> = ({
  contextActionsDisabled = false, trustedContextMessages, onRevertMessage, onBranchMessage, isStreaming,
  messages, showSuggestions = true, setupDetails, childSessions, childAnchorAt, loading, loadingMessages = false, liveReplySelected = true, liveReply, streamingPlan, streamingStepIndex,
  hasOlderMessages = false, loadingOlderMessages = false, onLoadOlderMessages,
  compaction,
  streamingRunId, terminalReply, streamingAgent, streamingStepDescription, streamingToolCalls, streamingHasDelegate,
  parallelProgress, pendingPlatformOperations = [], onPlatformOperation, approvalLoading,
  decidingApprovalTaskIds, pendingApprovals, liveApprovals, approvalHistory = EMPTY_APPROVAL_HISTORY,
  shellInvocations = EMPTY_SHELL_INVOCATIONS, currentSessionId, opsIncident = false,
  pendingQuestions = EMPTY_QUESTIONS, questionHistory = EMPTY_QUESTIONS,
  answeringQuestionId = null, onDecideQuestion, onQuestionMounted, runEnded = false, runState, pendingMessages = EMPTY_PENDING_MESSAGES, chatView,
  onCopyMessage, onSuggestedPrompt,
  onViewProcess, onApprove, onAlwaysApprove, onReject,
}) => {
  const { token } = theme.useToken();
  const { t, i18n } = useTranslation();
  const view = JSON.stringify([currentSessionId, chatView]);
  const { viewportRef, columnRef, detached, isDetached, onScroll, onWheel, onKeyDown, onTouchStart, onTouchMove, jumpToLatest, suspendFollow } = useChatScroll(view);
  const [copiedMsgId, setCopiedMsgId] = useState<number | null>(null);
  const liveActive = loading && liveReplySelected;
  const orderedMessages = useMemo(() => sortChatMessages(messages), [messages]);
  const terminal = terminalReply?.sessionId === currentSessionId ? terminalReply : undefined;
  const shellInvocationsById = useMemo(
    () => new Map(shellInvocations.map(item => [item.invocationId, item])),
    [shellInvocations],
  );
  const { beforeLivePending, afterLivePending } = useMemo(() => {
    if (!pendingMessages.length) {
      return { beforeLivePending: EMPTY_PENDING_MESSAGES, afterLivePending: EMPTY_PENDING_MESSAGES };
    }
    if (!liveActive) {
      return { beforeLivePending: pendingMessages, afterLivePending: EMPTY_PENDING_MESSAGES };
    }
    const before: PendingChatMessage[] = [];
    const after: PendingChatMessage[] = [];
    for (const item of pendingMessages) {
      if (item.afterLiveReply || item.pendingState === 'queued') after.push(item);
      else before.push(item);
    }
    return { beforeLivePending: before, afterLivePending: after };
  }, [liveActive, pendingMessages]);
  const timelineEntries = useMemo(() => buildChatTimeline({
    messages: orderedMessages,
    pendingMessages: beforeLivePending,
    pendingQuestions,
    questionHistory,
    approvals: pendingApprovals,
    approvalHistory,
  }), [orderedMessages, beforeLivePending, pendingQuestions, questionHistory, pendingApprovals, approvalHistory]);
  const messageIndexById = useMemo(() => new Map(orderedMessages.map((message, index) => [message.id, index])), [orderedMessages]);
  const pendingMessageIds = useMemo(() => new Set(pendingMessages.map(message => message.id)), [pendingMessages]);
  const tailCovered = loading || isStreaming || !!terminal?.runId || terminal?.assistantMessageId != null;
  const unansweredTurns = useMemo(() => {
    const unanswered = new Set<ChatContextMessage>();
    if (!currentSessionId || !trustedContextMessages || loadingMessages || !liveReplySelected) return unanswered;
    // Only a new submission or a settled tail can close an unanswered turn.
    // A page boundary, tool row or interleaved timeline card cannot.
    let question: ChatContextMessage | undefined;
    for (const message of trustedContextMessages) {
      if (message.role === 'assistant') question = undefined;
      if (message.role !== 'user' || !isOwnChatMessage(message, currentSessionId) || message.toolName != null
        || !Number.isSafeInteger(message.id) || message.id <= 0
        || 'pendingState' in message || pendingMessageIds.has(message.id)) continue;
      if (question) unanswered.add(question);
      question = message;
    }
    if (question && !tailCovered) unanswered.add(question);
    return unanswered;
  }, [currentSessionId, trustedContextMessages, loadingMessages, liveReplySelected, pendingMessageIds, tailCovered]);
  const {
    resultsByMessage, storedSegmentsByMessage, shownCallIds, lastSegmentedDelegateId,
    storedToolCallIdsByMessage, storedAnchorByApprovalTaskId, storedQuestionOwner,
  } = useMemo(() => {
    const shown = new Set<string>();
    const results = new Map<number, WorkflowDraftResultEnvelope[]>();
    const segmentsByMessage = new Map<number, StreamSegment[]>();
    const callIdsByMessage = new Map<number, Set<string>>();
    const anchorByTaskId = new Map<string, { messageId: number; toolCallId: string }>();
    const questionOwner = new Map<string, number>();
    const ambiguousTaskIds = new Set<string>();
    for (const msg of orderedMessages) {
      if (msg.role === 'background') continue;
      results.set(msg.id, msg.role === 'assistant' && msg.sessionId === currentSessionId
        ? uniqueWorkflowDraftResults(msg.toolResults).filter(result => {
          if (shown.has(result.callId)) return false;
          shown.add(result.callId);
          return true;
        })
        : []);
      const segments = messageStreamSegments(msg);
      if (segments) {
        segmentsByMessage.set(msg.id, segments);
        if (msg.role === 'assistant' && isOwnChatMessage(msg, currentSessionId)) {
          let callIds: Set<string> | undefined;
          for (const segment of segments) {
            if (segment.kind !== 'tool') continue;
            const questionId = segment.call.questionId;
            if (questionId && !questionOwner.has(questionId)) questionOwner.set(questionId, msg.id);
            if (!segment.call.toolCallId) continue;
            if (!callIds) {
              callIds = new Set();
              callIdsByMessage.set(msg.id, callIds);
            }
            callIds.add(segment.call.toolCallId);
            if (segment.approvalTaskId) {
              if (anchorByTaskId.has(segment.approvalTaskId)) ambiguousTaskIds.add(segment.approvalTaskId);
              else anchorByTaskId.set(segment.approvalTaskId, { messageId: msg.id, toolCallId: segment.call.toolCallId });
            }
          }
        }
      }
    }
    for (const taskId of ambiguousTaskIds) anchorByTaskId.delete(taskId);
    let lastDelegateId: number | undefined;
    for (let index = orderedMessages.length - 1; index >= 0; index -= 1) {
      if (hasDelegate(segmentsByMessage.get(orderedMessages[index].id))) {
        lastDelegateId = orderedMessages[index].id;
        break;
      }
    }
    return {
      resultsByMessage: results, storedSegmentsByMessage: segmentsByMessage,
      shownCallIds: shown, lastSegmentedDelegateId: lastDelegateId,
      storedToolCallIdsByMessage: callIdsByMessage, storedAnchorByApprovalTaskId: anchorByTaskId,
      storedQuestionOwner: questionOwner,
    };
  }, [orderedMessages, currentSessionId]);
  const questionsById = useMemo(() => new Map(timelineEntries.flatMap(entry => entry.kind === 'question'
    && (!entry.question.sessionId || entry.question.sessionId === currentSessionId)
    ? [[entry.id, entry.question] as const] : [])), [timelineEntries, currentSessionId]);
  const liveQuestionIds = useMemo(() => new Set(liveActive ? streamingToolCalls.flatMap(call =>
    call.questionId && !storedQuestionOwner.has(call.questionId) ? [call.questionId] : []) : []),
    [liveActive, storedQuestionOwner, streamingToolCalls]);
  const liveEndQuestions = useMemo(() => liveActive && streamingRunId
    ? [...questionsById.values()].filter(question => question.runId === streamingRunId
      && !storedQuestionOwner.has(question.id) && !liveQuestionIds.has(question.id)) : [],
    [liveActive, liveQuestionIds, questionsById, storedQuestionOwner, streamingRunId]);
  const renderQuestion = useCallback((id: string) => {
    const question = questionsById.get(id);
    return question && <ChatQuestionTimelineCard key={id} question={question}
      currentSessionId={currentSessionId || null} busy={answeringQuestionId === id}
      onDecide={onDecideQuestion || (async () => false)} onMounted={onQuestionMounted} />;
  }, [answeringQuestionId, currentSessionId, onDecideQuestion, onQuestionMounted, questionsById]);
  const renderLiveQuestion = useCallback((id: string) => liveQuestionIds.has(id) ? renderQuestion(id) : null,
    [liveQuestionIds, renderQuestion]);
  const { historyEntries, approvalDock, liveApprovalsByCallId, historicalApprovalsByMessage } = useMemo(() => {
    const history: typeof timelineEntries = [];
    const pending: ApprovalRequest[] = [];
    let liveAnchored: Map<string, ApprovalRequest> | undefined;
    let historicalAnchored: Map<number, Map<string, ApprovalRequest>> | undefined;
    // A resumed run has a new run id while the approval still points at the suspended
    // run. The live tool call id is the stable anchor across that handoff.
    const liveToolCallIds = new Set(streamingToolCalls
      .map(call => call.toolCallId)
      .filter((callId): callId is string => !!callId));
    const liveAnchorsByTaskId = new Map((liveApprovals ?? [])
      .filter(approval => !approval.sessionId || approval.sessionId === currentSessionId)
      .map(approval => [approval.taskId, approval]));
    for (const entry of timelineEntries) {
      if (entry.kind === 'approval') {
        const { approval } = entry;
        const belongsToCurrentSession = !approval.sessionId || approval.sessionId === currentSessionId;
        if (!belongsToCurrentSession) continue;
        let historicalAnchor: { messageId: number; toolCallId: string } | undefined;
        if (approval.assistantMessageId != null && approval.toolCallId
            && storedToolCallIdsByMessage.get(approval.assistantMessageId)?.has(approval.toolCallId)) {
          historicalAnchor = { messageId: approval.assistantMessageId, toolCallId: approval.toolCallId };
        } else {
          historicalAnchor = storedAnchorByApprovalTaskId.get(approval.taskId);
        }
        if (historicalAnchor) {
          if (!historicalAnchored) historicalAnchored = new Map();
          let byCall = historicalAnchored.get(historicalAnchor.messageId);
          if (!byCall) {
            byCall = new Map();
            historicalAnchored.set(historicalAnchor.messageId, byCall);
          }
          byCall.set(historicalAnchor.toolCallId, approval);
        }
        // The suspended run can outlive its rendered tools. Keep a standalone
        // receipt until a visible call owns it, preferring persisted history.
        const liveAnchor = liveAnchorsByTaskId.get(approval.taskId);
        const toolCallId = approval.toolCallId ?? liveAnchor?.toolCallId;
        const runId = approval.runId ?? liveAnchor?.runId;
        const liveMatch = liveActive && !historicalAnchor && toolCallId && (liveToolCallIds.has(toolCallId)
          || (approval.status === 'pending' && streamingRunId && runId === streamingRunId));
        if (liveMatch && toolCallId) {
          if (!liveAnchored) liveAnchored = new Map();
          liveAnchored.set(toolCallId, approval);
        }
        // The dock is a per-conversation decision queue, never a cross-session inbox.
        if (approval.status === 'pending') {
          pending.push(approval);
        } else if (!historicalAnchor && !liveMatch) {
          history.push(entry);
        }
      } else {
        history.push(entry);
      }
    }
    return {
      historyEntries: history,
      approvalDock: pending,
      liveApprovalsByCallId: liveAnchored,
      historicalApprovalsByMessage: historicalAnchored,
    };
  }, [currentSessionId, liveActive, liveApprovals, storedAnchorByApprovalTaskId, storedToolCallIdsByMessage, streamingRunId, streamingToolCalls, timelineEntries]);
  const { visibleHistory, pinned } = useMemo(() => {
    const pinned = new Set<string>();
    const tail = orderedMessages.at(-1);
    if (tail) pinned.add(`message:${tail.id}`);
    const liveIds = new Set(liveEndQuestions.map(question => question.id));
    const visibleHistory = historyEntries.filter(entry => {
      if (entry.kind !== 'question') return true;
      if (!questionsById.has(entry.id) || liveQuestionIds.has(entry.id) || liveIds.has(entry.id)) return false;
      const owner = storedQuestionOwner.get(entry.id);
      // Keep unfinished forms mounted, including forms in a stored tool slot.
      if (entry.question.state === 'PENDING') pinned.add(owner == null ? entry.key : `message:${owner}`);
      return owner == null;
    });
    return { visibleHistory, pinned };
  }, [historyEntries, liveEndQuestions, liveQuestionIds, orderedMessages, questionsById, storedQuestionOwner]);
  const { historyRef, rows, windowed, onHistoryScroll, reveal, pinReader } = useChatWindow(
    view, visibleHistory, pinned, viewportRef, detached, suspendFollow, isDetached,
  );
  const beginLoadOlder = () => {
    pinReader();
    onLoadOlderMessages?.();
  };
  const handleScroll = (event: React.UIEvent<HTMLDivElement>) => {
    if (event.target !== event.currentTarget) return;
    onScroll(event);
    onHistoryScroll(event.currentTarget);
    if (hasOlderMessages && !loadingOlderMessages && event.currentTarget.scrollTop <= 8) beginLoadOlder();
  };
  const searchInput = useRef<HTMLInputElement>(null);
  const [find, setFind] = useState<{ view: string; query: string; key?: string }>();
  const searching = windowed && find != null && find.view === view;
  // Browser find cannot see unmounted rows. Index only the same public, masked
  // fields shown by the transcript, never raw task inputs or tool payloads.
  const searchable = useMemo(() => {
    if (!searching) return [];
    return visibleHistory.map(entry => {
      let text: string;
      if (entry.kind === 'question') text = entry.question.question;
      else if (entry.kind === 'approval') text = entry.approval.description;
      else {
        const msg = entry.message;
        const segments = storedSegmentsByMessage.get(msg.id);
        if (msg.role === 'background') text = backgroundMessage(msg, t).content;
        else if (msg.role === 'user') text = splitDraftResources(msg.content).body;
        else if (segments) text = segments.map(segment => {
          if (segment.kind === 'text') return maskChatSecrets(segment.text);
          if (segment.kind === 'facts') return chatFactsText(segment.facts, t);
          if (segment.kind === 'tool' && segment.call.questionId && storedQuestionOwner.get(segment.call.questionId) === msg.id) {
            return questionsById.get(segment.call.questionId)?.question;
          }
        }).filter(Boolean).join('\n');
        else text = msg.content;
      }
      return { key: entry.key, text: maskChatSecrets(text).toLowerCase() };
    });
  }, [questionsById, searching, storedQuestionOwner, storedSegmentsByMessage, t, visibleHistory]);
  const matches = (query: string) => {
    const needle = query.trim().toLowerCase();
    return needle ? searchable.filter(item => item.text.includes(needle)) : [];
  };
  const results = searching ? matches(find.query) : [];
  const selected = results.findIndex(item => item.key === find?.key);
  const selectMatch = (query: string, key?: string) => {
    setFind({ view, query, key });
    if (key) reveal(key);
  };
  const moveMatch = (step: number) => {
    if (find && results.length) selectMatch(find.query, results[(selected + step + results.length) % results.length].key);
  };
  const closeFind = () => {
    setFind(undefined);
    viewportRef.current?.focus({ preventScroll: true });
  };
  const openFind = () => {
    if (searching) searchInput.current?.select();
    else setFind({ view, query: '' });
  };
  const streamingResults = useMemo(() => new Map<string, unknown>(
    uniqueWorkflowDraftResults(streamingToolCalls.map(tc => tc.workflowDraftResult))
      .filter(result => !shownCallIds.has(result.callId))
      .map(result => [result.callId, result] as const)), [streamingToolCalls, shownCallIds]);
  const fallbackChildMessageId = useMemo(() => {
    if (!childAnchorAt) return null;
    const createdAt = timestamp(childAnchorAt);
    if (!Number.isFinite(createdAt)) return null;
    return orderedMessages.find(message => message.role === 'assistant' && timestamp(message.createdAt) >= createdAt)?.id ?? null;
  }, [orderedMessages, childAnchorAt]);

  const onCopyMessageRef = useLatestRef(onCopyMessage);
  const handleCopy = useCallback((msgId: number, content: string) => {
    onCopyMessageRef.current(maskChatSecrets(content));
    setCopiedMsgId(msgId);
    setTimeout(() => setCopiedMsgId(null), 2000);
  }, [onCopyMessageRef]);
  const onViewProcessRef = useLatestRef(onViewProcess);
  const handleViewProcess = useCallback((msgId: number) => {
    onViewProcessRef.current(msgId);
  }, [onViewProcessRef]);
  const onBranchMessageRef = useLatestRef(onBranchMessage);
  const handleBranchMessage = useCallback((msgId: number, boundary: 'BEFORE' | 'THROUGH') => {
    onBranchMessageRef.current?.(msgId, boundary);
  }, [onBranchMessageRef]);
  const onRevertMessageRef = useLatestRef(onRevertMessage);
  const handleRevertMessage = useCallback((msgId: number) => {
    onRevertMessageRef.current?.(msgId);
  }, [onRevertMessageRef]);

  const actionsDisabled = contextActionsDisabled || loading || isStreaming;
  const settled = !liveActive && !loading && !loadingMessages && runState?.sessionId === currentSessionId
    && settledRun(runState) ? runState : undefined;
  const failed = settled?.status === 'FAILED';
  const interrupted = settled?.status === 'INTERRUPTED' || settled?.status === 'UNKNOWN';
  // Never flash the New Chat welcome view while switching/hydrating an existing session.
  const showWelcome = showSuggestions && !hasOlderMessages && timelineEntries.length === 0 && afterLivePending.length === 0
    && !loading && !loadingMessages && !failed && !interrupted;
  const liveOwnsChildren = liveActive && streamingHasDelegate;
  // Only a rendered interactive card tied to this run can replace the status.
  // Neither session-level WAITING_INPUT nor snapshot-only approvals prove that.
  const canMatchQuestion = !!streamingRunId && !!onDecideQuestion;
  const hasCurrentRunWait = useMemo(() => {
    if (!canMatchQuestion && !liveApprovals?.length) return false;
    return timelineEntries.some(entry => {
      if (entry.kind === 'question') {
        const { state, sessionId, runId } = entry.question;
        return canMatchQuestion && state === 'PENDING' && sessionId === currentSessionId && runId === streamingRunId;
      }
      return entry.kind === 'approval' && entry.approval.status === 'pending'
        && liveApprovals?.some(approval => approval.taskId === entry.approval.taskId && approval.status === 'pending');
    });
  }, [canMatchQuestion, currentSessionId, liveApprovals, streamingRunId, timelineEntries]);
  const waitingForInput = !!(onPlatformOperation && pendingPlatformOperations.length > 0) || hasCurrentRunWait;
  const [approvalClock, setApprovalClock] = useState(Date.now);
  useEffect(() => {
    const deadline = pendingPlatformOperations.map(approvalDeadline)
      .filter(value => Number.isFinite(value) && value > approvalClock)
      .sort((first, second) => first - second)[0];
    if (deadline === undefined) return;
    const delay = Math.max(0, deadline - Date.now());
    const timer = window.setTimeout(() => setApprovalClock(Date.now()), Math.min(2_147_483_647, delay));
    return () => window.clearTimeout(timer);
  }, [approvalClock, pendingPlatformOperations]);

  const renderPlatformOperation = (id: string) => {
    const operation = pendingPlatformOperations.find(item => item.operationId === id);
    if (!operation) return null;
    const notification = isNotificationReview(operation);
    const incompleteNotification = notification && !completeNotification(operation);
    const retiredNotification = notification && runState && runState.status !== 'RUNNING';
    const rulePublish = operation.action === 'CREATE_RULE_CLUSTER' || operation.action === 'UPDATE_RULE_CLUSTER';
    const ruleDelete = operation.action === 'DELETE_RULE_CLUSTER';
    const ruleChange = rulePublish || ruleDelete;
    const incompleteCluster = incompleteClusterReview(operation);
    const displayTarget = operation.action === 'UPDATE_CLUSTER' && !incompleteCluster
      ? `${operation.currentName} → ${operation.name}` : operation.target;
    const deadline = approvalDeadline(operation);
    const conditions = Array.isArray(operation.ruleConditions) ? operation.ruleConditions.filter(hasText) : [];
    const visibleMemberCount = operation.visibleMemberCount ?? -1;
    const incompleteRule = ruleChange && (!Number.isFinite(deadline) || !hasText(operation.target)
      || typeof operation.taskReferencesComplete !== 'boolean'
      || (rulePublish && (conditions.length !== operation.ruleConditions?.length || !conditions.length || !hasText(operation.schedule)
        || typeof operation.description !== 'string'
        || !Number.isSafeInteger(operation.executorId) || !operation.ruleCounts
        || ![operation.ruleCounts.add, operation.ruleCounts.remove, operation.ruleCounts.retain, operation.ruleCounts.unknown]
          .every(value => Number.isSafeInteger(value) && value >= 0)))
      || (operation.action !== 'CREATE_RULE_CLUSTER'
        && (!Number.isSafeInteger(operation.clusterId) || !Number.isSafeInteger(operation.ruleVersion)))
      || (ruleDelete && (!Number.isSafeInteger(visibleMemberCount) || visibleMemberCount < 0)));
    const expired = (ruleChange || notification) && Number.isFinite(deadline) && deadline <= approvalClock;
    const inventoryAction = operation.action === 'DELETE_SOFTWARE_INVENTORY_ENTRY' ? 'deleteEntry'
      : operation.action === 'UPDATE_SOFTWARE_INVENTORY_ENTRY' ? 'updateEntry' : undefined;
    const incompleteInventory = Boolean(inventoryAction && (!hasText(operation.entryId) || !Number.isSafeInteger(operation.revision)
      || Number(operation.revision) < 1));
    return <div key={id} className="workspace-timeline-card" aria-label={t('workspace.platformOperation.pendingAria')}>
      <Alert type="warning" showIcon title={t('workspace.platformOperation.title')} description={<>
        {notification ? <div className="workspace-notification-approval">
          <div>{t('workspace.platformOperation.action.sendNotification')}{!incompleteNotification && `: ${operation.target}`}</div>
          <div>{t('workspace.platformOperation.riskExternalDelivery')}</div>
          {!incompleteNotification && <>
            <div>{t('workspace.confirmationExpiry')}: <time dateTime={operation.expiresAt}>
              {new Date(deadline).toLocaleString(i18n?.resolvedLanguage)}
            </time></div>
            <div className="workspace-notification-message" role="region" tabIndex={0}
              aria-label={t('workspace.platformOperation.notificationMessage')} dir="auto">{operation.notificationMessage}</div>
          </>}
          {(expired || retiredNotification || incompleteNotification) && <div role="status">{t(expired
            ? 'workspace.platformOperation.rulePreviewExpired' : retiredNotification
              ? 'workspace.platformOperation.noLongerPending' : 'workspace.platformOperation.rulePreviewUnavailable')}</div>}
        </div> : <>
        <div>{inventoryAction
          ? t(`aiInventoryCapabilities.${inventoryAction}`)
          : t(`workspace.platformOperation.action.${PLATFORM_ACTION_KEYS[operation.action] || 'update'}`)}: {displayTarget}</div>
        {inventoryAction === 'updateEntry' && operation.description && <div>{operation.description}</div>}
        {inventoryAction && !incompleteInventory && <div>
          {t('aiInventoryCapabilities.entryRevision', { id: operation.entryId, revision: operation.revision })}
        </div>}
        {operation.action === 'ADD_HOST' && <div>
          {t(`workspace.platformOperation.auth.${operation.authMethod === 'key' ? 'key' : 'password'}`)}
          {operation.attachmentName ? ` · ${operation.attachmentName}` : ''}
        </div>}
        {operation.detail === 'managed-uninstall' && <div>{t('workspace.platformOperation.managedUninstall')}</div>}
        {operation.detail === 'platform-record-only' && <div>{t('workspace.platformOperation.recordOnly')}</div>}
        {operation.action === 'TAKEOVER_HOST' && <div>{t('workspace.platformOperation.replaceExisting')}</div>}
        {operation.tagName && <div>{operation.tagName}</div>}
        {operation.action === 'CREATE_SCRIPT' && operation.description && <div>{operation.description}</div>}
        {(operation.action === 'CREATE_CLUSTER' || operation.action === 'UPDATE_CLUSTER')
          && typeof operation.description === 'string' && <div>
            {t('cluster.field.description')}: {operation.description || t('workspace.platformOperation.ruleEmptyDescription')}
          </div>}
        {operation.action === 'DELETE_CLUSTER' && !incompleteCluster && Array.isArray(operation.memberIds) && <div>
          {t('workspace.platformOperation.ruleVisibleMembers', { count: operation.memberIds.length })}
          {operation.memberIds.length > 0 && <div>{operation.memberIds.join(', ')}</div>}
        </div>}
        {ruleChange && <div className="workspace-rule-approval">
          {rulePublish && (operation.description || operation.action === 'UPDATE_RULE_CLUSTER') && <div>
            {t('cluster.field.description')}: {operation.description || t('workspace.platformOperation.ruleEmptyDescription')}
          </div>}
          {operation.ruleVersion != null && <div>{t('ruleCluster.version', { version: operation.ruleVersion })}</div>}
          {conditions.length > 0 && <ul>
            {conditions.map((condition, index) => <li key={index}>{condition}</li>)}
          </ul>}
          {operation.schedule && <div>{t('ruleCluster.schedule.title')}: {operation.schedule}</div>}
          {operation.executorId != null && <div>{t('ruleCluster.executorAccount', { id: operation.executorId })}</div>}
          {rulePublish && operation.ruleCounts && <ul className="workspace-rule-approval-counts">
            <li>{t('workspace.platformOperation.ruleExpectedAdds')}: {operation.ruleCounts.add}</li>
            <li>{t('workspace.platformOperation.ruleExpectedRemoves')}: {operation.ruleCounts.remove}</li>
            <li>{t('workspace.platformOperation.ruleExpectedRetains')}: {operation.ruleCounts.retain}</li>
            <li>{t('ruleCluster.actual.UNKNOWN')}: {operation.ruleCounts.unknown}</li>
          </ul>}
          {ruleDelete && operation.visibleMemberCount != null && <div>
            {t('workspace.platformOperation.ruleVisibleMembers', { count: operation.visibleMemberCount })}
          </div>}
          {Number.isFinite(deadline) && <div>
            {t('workspace.platformOperation.ruleExpires')} <time dateTime={operation.expiresAt}>{new Date(deadline).toLocaleString()}</time>
          </div>}
          {operation.taskReferencesComplete === false && <div>{t('workspace.platformOperation.ruleReferencesIncomplete')}</div>}
          {(expired || incompleteRule) && <div role="status">{t(expired
            ? 'workspace.platformOperation.rulePreviewExpired' : 'workspace.platformOperation.rulePreviewUnavailable')}</div>}
        </div>}
        {incompleteCluster && <div role="status">{t('workspace.platformOperation.rulePreviewUnavailable')}</div>}
        {!incompleteCluster && (operation.action === 'REMOVE_CLUSTER_MEMBER' || operation.action === 'DELETE_CLUSTER')
          && <div>{t('workspace.platformOperation.removedFields', { fields: operation.fieldCount, values: operation.valueCount })}</div>}
        {!incompleteCluster && (operation.agentIds?.length || operation.hostname || operation.agentId) ? <div>
          {operation.agentIds?.join(', ') || (operation.hostname && operation.agentId
            ? `${operation.hostname} (${operation.agentId})` : operation.hostname || operation.agentId)}
        </div> : null}
        <div>{t(operation.action === 'DELETE_CLUSTER' || ruleDelete ? 'workspace.platformOperation.riskDelete'
          : rulePublish ? 'workspace.platformOperation.rulePublish'
          : operation.action === 'REMOVE_HOST' ? (operation.detail === 'managed-uninstall'
            ? 'workspace.platformOperation.riskManagedUninstall' : 'workspace.platformOperation.riskRemoveHost')
          : operation.action === 'ADD_HOST' ? 'workspace.platformOperation.riskAddHost'
          : operation.action === 'TAKEOVER_HOST' ? 'workspace.platformOperation.riskTakeoverHost'
          : 'workspace.platformOperation.risk')}</div>
        </>}
        <div className="workspace-platform-actions">
          <Button type="primary" disabled={incompleteRule || expired || incompleteInventory || incompleteCluster || incompleteNotification || retiredNotification}
            onClick={() => {
              if ((ruleChange || notification) && deadline <= Date.now()) {
                setApprovalClock(Date.now());
                return;
              }
              onPlatformOperation?.(id, 'confirm');
            }} loading={approvalLoading}>
            {t('workspace.platformOperation.confirm')}
          </Button>
          <Button danger onClick={() => onPlatformOperation?.(id, 'reject')} loading={approvalLoading}>
            {t('workspace.platformOperation.cancel')}
          </Button>
        </div>
      </>} />
    </div>;
  };

  return (
    <div className="workspace-messages-shell" style={{ color: token.colorText }} onKeyDown={event => {
      if (windowed && (event.ctrlKey || event.metaKey) && !event.altKey && event.key.toLowerCase() === 'f') {
        event.preventDefault();
        openFind();
      } else if (searching && event.key === 'Escape') closeFind();
    }}>
      {searching && <div role="search" style={{ display: 'flex', alignItems: 'center', gap: 6, padding: '4px 12px' }}>
        <input ref={searchInput} type="search" autoFocus aria-label={t('terminal.toolbar.search')}
          placeholder={t('terminal.search.placeholder')} style={{ flex: 1, minWidth: 0, color: token.colorText,
            background: token.colorBgContainer, border: `1px solid ${token.colorBorder}`, borderRadius: token.borderRadius, padding: 6 }}
          value={find.query} onChange={event => selectMatch(event.target.value, matches(event.target.value)[0]?.key)}
          onKeyDown={event => {
            if (event.key === 'Enter' && !event.nativeEvent.isComposing) moveMatch(event.shiftKey ? -1 : 1);
          }} />
        <span aria-live="polite">{selected + 1} / {results.length}</span>
        <Button type="text" icon={<ArrowUpOutlined />} aria-label={t('common.back')} disabled={!results.length} onClick={() => moveMatch(-1)} />
        <Button type="text" icon={<ArrowDownOutlined />} aria-label={t('task.composer.next')} disabled={!results.length} onClick={() => moveMatch(1)} />
        <Button type="text" icon={<CloseOutlined />} aria-label={t('common.close')} onClick={closeFind} />
      </div>}
      <div className="workspace-message-viewport">
      <div className="ai-chat-messages" ref={viewportRef} tabIndex={0} style={{ overflowAnchor: 'none' }}
        data-following={!detached} onScroll={handleScroll} onWheel={onWheel}
        onKeyDown={onKeyDown} onTouchStart={onTouchStart} onTouchMove={onTouchMove}>
        <div ref={columnRef} className={`workspace-reading-column${showWelcome ? ' workspace-empty' : ''}`}>
          {showWelcome ? <>
            <div className="workspace-empty-eyebrow" style={{ color: token.colorTextSecondary }}>EasyShell</div>
            <h2>{t('workspace.welcomeTitle')}</h2>
            <p className="workspace-empty-description" style={{ color: token.colorTextSecondary }}>
              {t('workspace.welcomeDescription')}
            </p>
            <div className="workspace-suggestions">
              {suggestedPrompts.map(({ icon: Icon, text }) => (
                <button
                  type="button" key={text} className="workspace-suggestion"
                  onClick={() => onSuggestedPrompt(t(text))}
                  style={{ color: token.colorText, background: token.colorBgContainer, border: `1px solid ${token.colorBorderSecondary}`, borderRadius: token.borderRadiusLG }}
                >
                  <Icon aria-hidden className="workspace-suggestion-icon" />
                  <span style={{ flex: 1 }}>{t(text)}</span>
                  <ArrowUpOutlined aria-hidden="true" rotate={45} style={{ color: token.colorTextTertiary, marginTop: 5 }} />
                </button>
              ))}
            </div>
          </> : <>
            {hasOlderMessages && (
              <div className="workspace-history-control">
                {loadingOlderMessages
                  ? <><Spin size="small" aria-hidden="true" /><span role="status">{t('workspace.history.loadingEarlier')}</span></>
                  : <Button type="text" size="small" onClick={beginLoadOlder}>{t('workspace.history.loadEarlier')}</Button>}
              </div>
            )}
            {compaction && (
              <ContextCompactionNotice
                key={compaction.id}
                compaction={compaction}
              />
            )}
            <div key={view} ref={historyRef}>
            {rows.map(({ entry, index, gapStart }) => {
              const row = (content: React.ReactNode) => <React.Fragment key={entry.key}>
                {index > gapStart && <div aria-hidden="true" />}
                <div data-history-row={entry.key} style={{ display: 'flow-root',
                  outline: searching && find.key === entry.key ? `2px solid ${token.colorPrimary}` : undefined }}>{content}</div>
              </React.Fragment>;
              if (entry.kind === 'question') {
                return row(renderQuestion(entry.id));
              }
              if (entry.kind === 'approval') {
                return row(<div className="workspace-timeline-card" data-approval-task-id={entry.approval.taskId}>
                  <ApprovalCard approval={entry.approval} onApprove={onApprove} onAlwaysApprove={onAlwaysApprove} onReject={onReject}
                    loading={decidingApprovalTaskIds ? decidingApprovalTaskIds.has(entry.approval.taskId) : approvalLoading} />
                </div>);
              }
              const msg = entry.message;
              const isPending = pendingMessageIds.has(msg.id) || 'pendingState' in msg;
              const isUser = msg.role === 'user';
              const messageIndex = messageIndexById.get(msg.id);
              const nextMessage = messageIndex != null ? orderedMessages[messageIndex + 1] : undefined;
              const trusted = !isPending && (!trustedContextMessages || trustedContextMessages.has(msg));
              // A display-only assistant row doesn't make the last persisted
              // assistant ineligible as a branch boundary.
              const nextIsTrusted = nextMessage && (!trustedContextMessages || trustedContextMessages.has(nextMessage));
              const canBranch = trusted && !!onBranchMessage && (isUser
                || (msg.role === 'assistant' && (!nextIsTrusted || nextMessage.role === 'user')));
              const provisional = terminal?.message?.id === msg.id && msg.sessionId === currentSessionId;
              const storedSegments = isPending ? undefined : storedSegmentsByMessage.get(msg.id);
              const showHistoricalChildren = !isPending && !storedSegments && !lastSegmentedDelegateId
                 && !liveOwnsChildren && msg.id === fallbackChildMessageId;
              const rowChildSessions = !isPending && storedSegments && msg.id === lastSegmentedDelegateId
                 && !liveOwnsChildren ? childSessions : undefined;
              const pendingState = 'pendingState' in msg ? (msg as PendingChatMessage).pendingState : null;
              return row(<>
                <MessageRow
                  message={msg}
                  currentSessionId={currentSessionId}
                  canBranch={canBranch}
                  actionsDisabled={actionsDisabled}
                  copied={copiedMsgId === msg.id}
                  storedSegments={storedSegments}
                  renderQuestion={storedSegments?.some(segment => segment.kind === 'tool' && segment.call.questionId
                    && storedQuestionOwner.get(segment.call.questionId) === msg.id)
                    ? id => storedQuestionOwner.get(id) === msg.id ? renderQuestion(id) : null : undefined}
                  approvalsByCallId={isPending ? undefined : historicalApprovalsByMessage?.get(msg.id)}
                   shellInvocationsById={isOwnChatMessage(msg, currentSessionId) ? shellInvocationsById : undefined}
                  draftResults={isPending ? [] : resultsByMessage.get(msg.id) ?? EMPTY_DRAFT_RESULTS}
                  userBubbleBackground={token.colorFillTertiary}
                  labelColor={token.colorTextTertiary}
                  childSessions={rowChildSessions}
                  pendingLabel={pendingState ? t(pendingState === 'queued' ? 'workspace.queue.queuedPending' : 'workspace.queue.sending') : undefined}
                  onViewProcess={handleViewProcess}
                  onCopy={handleCopy}
                   onBranch={trusted && onBranchMessage ? handleBranchMessage : undefined}
                   onRevert={trusted && onRevertMessage ? handleRevertMessage : undefined}
                  evidenceRunId={provisional ? terminal?.runId : undefined}
                  evidenceMessageId={provisional ? terminal?.assistantMessageId ?? undefined
                    : trustedContextMessages?.has(msg) && !isPending ? msg.id : undefined}
                  evidenceView={chatView}
                  readOnlyEvidence={!liveReplySelected}
                  latestEvidence={!liveActive && !loadingMessages && !nextMessage && !(provisional && terminal?.assistantMessageId)}
                  onExpandEvidence={suspendFollow}
                />
                {unansweredTurns.has(msg) && <EvidenceCards key={`${currentSessionId}:${msg.id}`}
                  sessionId={currentSessionId} messageId={msg.id} actionsOnly onExpand={suspendFollow} />}
                {showHistoricalChildren && childSessions}
              </>);
            })}
            </div>
          </>}
          <LiveReply active={liveActive} reply={liveReply} waitingForInput={waitingForInput}
            childSessions={liveOwnsChildren ? childSessions : undefined} opsIncident={opsIncident}
            streamingPlan={streamingPlan} streamingStepIndex={streamingStepIndex}
            streamingAgent={streamingAgent} streamingStepDescription={streamingStepDescription}
            streamingToolCalls={streamingToolCalls} streamingResults={streamingResults}
            approvalsByCallId={liveApprovalsByCallId}
            renderQuestion={renderLiveQuestion}
            shellInvocationsById={shellInvocationsById}
            renderPlatformOperation={renderPlatformOperation}
            platformOperationIds={pendingPlatformOperations.map(operation => operation.operationId)}
            parallelProgress={parallelProgress} />
          {currentSessionId && liveActive && streamingRunId &&
            <EvidenceCards key={streamingRunId} sessionId={currentSessionId} runId={streamingRunId} readOnly onExpand={suspendFollow} />}
          {!liveActive && terminal?.runId && !terminal.message && !terminal.assistantMessageId &&
            <EvidenceCards key={terminal.runId} sessionId={currentSessionId} runId={terminal.runId} readOnly latest onExpand={suspendFollow} />}
          {liveEndQuestions.map(question => renderQuestion(question.id))}
          {!liveActive && pendingPlatformOperations.map(operation => renderPlatformOperation(operation.operationId))}
          {afterLivePending.map(pendingMsg => (
            <MessageRow
              key={`pending-after-${pendingMsg.id}`}
              message={pendingMsg}
              currentSessionId={currentSessionId}
              canBranch={false}
              actionsDisabled={actionsDisabled}
              copied={copiedMsgId === pendingMsg.id}
              draftResults={EMPTY_DRAFT_RESULTS}
              userBubbleBackground={token.colorFillTertiary}
              labelColor={token.colorTextTertiary}
              pendingLabel={t(pendingMsg.pendingState === 'queued' ? 'workspace.queue.queuedPending' : 'workspace.queue.sending')}
              onViewProcess={handleViewProcess}
              onCopy={handleCopy}
            />
          ))}
          {runEnded && <Alert type="warning" showIcon title={t('questions.runEnded')} style={showWelcome ? undefined : { marginBottom: 16 }} />}
          {failed && <Alert type="error" showIcon className="workspace-run-failure"
            title={opsIncident ? t('workspace.investigationFailed') : t('common.error')}
            description={settled.errorCode ? visibleError(t, '', t('common.requestFailed'), settled.errorCode) : undefined} />}
          {interrupted && <Alert type="warning" showIcon className="workspace-run-failure" title={t('workspace.streamInterrupted')} />}
          {setupDetails}
          {!showWelcome && <>
            {!loading && !orderedMessages.some(message => message.role === 'assistant') && childSessions}
          </>}
        </div>
      </div>
      {windowed && !searching && <Button aria-label={t('terminal.toolbar.search')} shape="circle" icon={<SearchOutlined />} onClick={openFind}
        style={{ position: 'absolute', top: 8, right: 24, zIndex: 10 }} />}
      {detached && <Button aria-label={t('workspace.jumpToLatest')} shape="circle" icon={<ArrowDownOutlined />} onClick={jumpToLatest} style={{ position: 'absolute', bottom: 16, right: 24, zIndex: 10, boxShadow: 'none' }} />}
      </div>
      {approvalDock.length > 0 && <section className="workspace-approval-dock workspace-shell-approval-dock" aria-label={t('workspace.pendingApprovalsTitle')}>
        {approvalDock.map(approval => <div key={`${currentSessionId}:${approval.taskId}`} data-approval-task-id={approval.taskId}>
          <ApprovalCard approval={approval} onApprove={onApprove} onAlwaysApprove={onAlwaysApprove} onReject={onReject}
            loading={decidingApprovalTaskIds ? decidingApprovalTaskIds.has(approval.taskId) : approvalLoading} />
        </div>)}
      </section>}
    </div>
  );
};

export default ChatMessages;
