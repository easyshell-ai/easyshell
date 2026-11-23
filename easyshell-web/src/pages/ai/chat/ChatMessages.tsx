import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, theme } from 'antd';
import { ArrowDownOutlined, ArrowUpOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import MarkdownContent from '../../../components/MarkdownContent';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { ApprovalCard, ExecutionPlanView, AgentStatusHeader } from './components';
import PlanCard from './PlanCard';
import ParallelTaskPanel from './ParallelTaskPanel';
import ReviewResultCard from './ReviewResultCard';
import { SUGGESTED_PROMPTS } from './constants';
import type { AiToolCall, ExecutionPlan } from '../../../types';
import MessageRow, { StreamingSegments, StreamingToolGroup } from './MessageRow';
import { uniqueWorkflowDraftResults } from './workflowToolResult';
import type { WorkflowDraftResultEnvelope } from './workflowToolResult';
import type { ApprovalRequest, PendingChatMessage, PlatformOperationRequest, ProcessData, StreamSegment } from './types';
import type { ChatContextMessage } from '../../../api/chatContext';
import type { ChatQuestion, ChatQuestionDecision } from '../../../api/questions';
import type { ApprovalHistoryItem } from '../../../api/sessionApprovals';
import { ChatQuestionTimelineCard } from './ChatQuestionsDock';
import { buildChatTimeline, sortChatMessages } from './timeline';
import './chat-workspace.css';

const PLATFORM_ACTION_KEYS: Record<string, string> = {
  ADD_CLUSTER_MEMBERS: 'add',
  REMOVE_CLUSTER_MEMBER: 'remove',
  CREATE_CLUSTER: 'create',
  UPDATE_CLUSTER: 'update',
  DELETE_CLUSTER: 'delete',
  ADD_HOST: 'addHost',
  REMOVE_HOST: 'removeHost',
  ADD_HOST_TAG: 'addTag',
  REMOVE_HOST_TAG: 'removeTag',
  CREATE_SCRIPT: 'createScript',
};

const EMPTY_DRAFT_RESULTS: WorkflowDraftResultEnvelope[] = [];

/** Keeps an always-stable callback that still invokes the latest prop value. */
function useLatestRef<T>(value: T) {
  const ref = useRef(value);
  useEffect(() => { ref.current = value; }, [value]);
  return ref;
}

interface ChatMessagesProps {
  contextActionsDisabled?: boolean;
  onRevertMessage?: (messageId: number) => void;
  onBranchMessage?: (messageId: number, boundary: 'BEFORE' | 'THROUGH') => void;
  messages: ChatContextMessage[];
  childSessions?: React.ReactNode;
  /** Creation time of the earliest visible child session; stable fallback for legacy turns. */
  childAnchorAt?: string | null;
  loading: boolean;
  processDataMap: Record<number, ProcessData>;
  streamingContent: string;
  streamingPlan: ExecutionPlan | null;
  streamingStepIndex: number;
  streamingThinkingLog: string[];
  streamingAgent: string;
  streamingStepDescription: string;
  streamingToolCalls: AiToolCall[];
  streamingSegments: StreamSegment[];
  isStreaming: boolean;
  pendingApprovals: ApprovalRequest[];
  approvalLoading: boolean;
  /** Server-approved/rejected/expired approvals for this session, hydrated with the snapshot. */
  approvalHistory?: ApprovalHistoryItem[];
  pendingPlatformOperations?: PlatformOperationRequest[];
  onPlatformOperation?: (operationId: string, decision: 'confirm' | 'reject') => void;
  planConfirmationStatus?: 'awaiting' | 'confirmed' | 'rejected';
  reviewResult?: string;
  parallelProgress: Array<{ group: number; completed: number; total: number }>;
  planConfirmLoading?: boolean;
  currentSessionId: string;
  pendingQuestions?: ChatQuestion[];
  questionHistory?: ChatQuestion[];
  answeringQuestionId?: string | null;
  onDecideQuestion?: (questionId: string, decision: ChatQuestionDecision) => Promise<boolean>;
  runEnded?: boolean;
  /** Optimistic user turns that the server has not persisted yet. */
  pendingMessages?: PendingChatMessage[];
  messagesEndRef: React.RefObject<HTMLDivElement | null>;
  userScrolledUp: boolean;
  onMessagesScroll: (e: React.UIEvent<HTMLDivElement>) => void;
  onForceScrollToBottom: () => void;
  onCopyMessage: (content: string) => void;
  /** Retained for caller compatibility; deliberately not exposed as an action. */
  onRetry: () => void;
  onSuggestedPrompt: (text: string) => void;
  onViewProcess: (msgId: number) => void;
  onApprove: (taskId: string) => void;
  onReject: (taskId: string) => void;
  onConfirmPlan: () => void;
  onRejectPlan: () => void;
  checkpointSteps: Set<number>;
  onApproveCheckpoint: (stepIndex: number) => void;
  onRejectCheckpoint: (stepIndex: number) => void;
  checkpointLoading?: number | null;
}

function messageStreamSegments(msg: ChatContextMessage): StreamSegment[] | null {
  if (!msg.segments?.length) return null;
  const segments: StreamSegment[] = [];
  for (const segment of msg.segments) {
    if (segment.kind === 'text') {
      if (segment.text?.trim()) segments.push({ kind: 'text', text: segment.text });
    } else if (segment.kind === 'tool' && segment.toolName) {
      segments.push({ kind: 'tool', call: {
        toolCallId: segment.toolCallId, toolName: segment.toolName,
        toolArgs: segment.toolArgs || '', toolResult: segment.toolResult,
      } });
    }
  }
  return segments.some(segment => segment.kind === 'tool') ? segments : null;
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
  contextActionsDisabled = false, onRevertMessage, onBranchMessage, isStreaming,
  messages, childSessions, childAnchorAt, loading, streamingContent, streamingPlan, streamingStepIndex,
  streamingThinkingLog, streamingAgent, streamingStepDescription, streamingToolCalls, streamingSegments,
  planConfirmationStatus, reviewResult, parallelProgress, pendingPlatformOperations = [], onPlatformOperation, approvalLoading,
  pendingApprovals, approvalHistory = [], planConfirmLoading, currentSessionId, pendingQuestions = [], questionHistory = [],
  answeringQuestionId = null, onDecideQuestion, runEnded = false, pendingMessages = [], messagesEndRef, userScrolledUp,
  onMessagesScroll, onForceScrollToBottom, onCopyMessage, onSuggestedPrompt,
  onViewProcess, onConfirmPlan, onRejectPlan, onApprove, onReject,
  checkpointSteps, onApproveCheckpoint, onRejectCheckpoint, checkpointLoading,
}) => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const [copiedMsgId, setCopiedMsgId] = useState<number | null>(null);
  const orderedMessages = useMemo(() => sortChatMessages(messages), [messages]);
  const timelineEntries = useMemo(() => buildChatTimeline({
    messages: orderedMessages,
    pendingMessages,
    pendingQuestions,
    questionHistory,
    approvals: pendingApprovals,
    approvalHistory,
  }), [orderedMessages, pendingMessages, pendingQuestions, questionHistory, pendingApprovals, approvalHistory]);
  const messageIndexById = useMemo(() => new Map(orderedMessages.map((message, index) => [message.id, index])), [orderedMessages]);
  const pendingMessageIds = useMemo(() => new Set(pendingMessages.map(message => message.id)), [pendingMessages]);
  const {
    resultsByMessage, storedSegmentsByMessage, shownCallIds, lastSegmentedDelegateId,
  } = useMemo(() => {
    const shown = new Set<string>();
    const results = new Map<number, WorkflowDraftResultEnvelope[]>();
    const segmentsByMessage = new Map<number, StreamSegment[]>();
    for (const msg of orderedMessages) {
      results.set(msg.id, msg.role === 'assistant' && msg.sessionId === currentSessionId
        ? uniqueWorkflowDraftResults(msg.toolResults).filter(result => {
          if (shown.has(result.callId)) return false;
          shown.add(result.callId);
          return true;
        })
        : []);
      const segments = messageStreamSegments(msg);
      if (segments) segmentsByMessage.set(msg.id, segments);
    }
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
    };
  }, [orderedMessages, currentSessionId]);
  const streamingResults = useMemo(() => new Map<string, unknown>(
    uniqueWorkflowDraftResults(streamingToolCalls.map(tc => tc.workflowDraftResult))
      .filter(result => !shownCallIds.has(result.callId))
      .map(result => [result.callId, result] as const)), [streamingToolCalls, shownCallIds]);
  const streamingHasDelegate = useMemo(() => hasDelegate(streamingSegments), [streamingSegments]);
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

  return (
    <div className="workspace-messages-shell" style={{ color: token.colorText }}>
      <div className="ai-chat-messages" onScroll={onMessagesScroll}>
        {timelineEntries.length === 0 && !loading ? (
          <div className="workspace-reading-column workspace-empty">
            <div className="workspace-empty-eyebrow" style={{ color: token.colorTextSecondary }}>EasyShell</div>
            <h2>{t('workspace.welcomeTitle')}</h2>
            <p className="workspace-empty-description" style={{ color: token.colorTextSecondary }}>
              {t('workspace.welcomeDescription')}
            </p>
            <div className="workspace-suggestions">
              {SUGGESTED_PROMPTS.map((item) => (
                <button
                  type="button" key={item.text} className="workspace-suggestion"
                  onClick={() => onSuggestedPrompt(t(item.text))}
                  style={{ color: token.colorText, background: token.colorBgContainer, border: `1px solid ${token.colorBorderSecondary}`, borderRadius: token.borderRadiusLG }}
                >
                  <span aria-hidden="true">{item.icon}</span>
                  <span style={{ flex: 1 }}>{t(item.text)}</span>
                  <ArrowUpOutlined aria-hidden="true" rotate={45} style={{ color: token.colorTextTertiary, marginTop: 5 }} />
                </button>
              ))}
            </div>
            {runEnded && <Alert type="warning" showIcon title={t('questions.runEnded')} />}
          </div>
        ) : (
          <div className="workspace-reading-column">
            {timelineEntries.map((entry) => {
              if (entry.kind === 'question') {
                return <ChatQuestionTimelineCard key={entry.key} question={entry.question}
                  currentSessionId={currentSessionId || null}
                  busy={answeringQuestionId === entry.question.id}
                  onDecide={onDecideQuestion || (async () => false)} />;
              }
              if (entry.kind === 'approval') {
                return <div className="workspace-timeline-card" key={entry.key} data-approval-task-id={entry.approval.taskId}>
                  <ApprovalCard approval={entry.approval} onApprove={onApprove} onReject={onReject}
                    loading={approvalLoading} />
                </div>;
              }
              const msg = entry.message;
              const isPending = pendingMessageIds.has(msg.id) || 'pendingState' in msg;
              const isUser = msg.role === 'user';
              const messageIndex = messageIndexById.get(msg.id);
              const nextMessage = messageIndex != null ? orderedMessages[messageIndex + 1] : undefined;
              const canBranch = !isPending && !!onBranchMessage && (isUser
                || (msg.role === 'assistant' && (!nextMessage || nextMessage.role === 'user')));
              const storedSegments = isPending ? undefined : storedSegmentsByMessage.get(msg.id);
              const showHistoricalChildren = !isPending && !storedSegments && !lastSegmentedDelegateId
                && (!loading || !streamingHasDelegate) && msg.id === fallbackChildMessageId;
              const rowChildSessions = !isPending && storedSegments && msg.id === lastSegmentedDelegateId
                && (!loading || !streamingHasDelegate) ? childSessions : undefined;
              const pendingState = 'pendingState' in msg ? (msg as PendingChatMessage).pendingState : null;
              return <React.Fragment key={entry.key}>
                <MessageRow
                  message={msg}
                  currentSessionId={currentSessionId}
                  canBranch={canBranch}
                  actionsDisabled={actionsDisabled}
                  copied={copiedMsgId === msg.id}
                  storedSegments={storedSegments}
                  draftResults={isPending ? [] : resultsByMessage.get(msg.id) ?? EMPTY_DRAFT_RESULTS}
                  userBubbleBackground={token.colorFillTertiary}
                  labelColor={token.colorTextTertiary}
                  childSessions={rowChildSessions}
                  pendingLabel={pendingState ? t(pendingState === 'queued' ? 'workspace.queue.queuedPending' : 'workspace.queue.sending') : undefined}
                  onViewProcess={handleViewProcess}
                  onCopy={handleCopy}
                  onBranch={isPending ? undefined : onBranchMessage ? handleBranchMessage : undefined}
                  onRevert={isPending ? undefined : onRevertMessage ? handleRevertMessage : undefined}
                />
                {showHistoricalChildren && childSessions}
              </React.Fragment>;
            })}
            {!!pendingPlatformOperations.length && <div className="workspace-approval-dock" aria-label={t('workspace.platformOperation.pendingAria')}>
              {pendingPlatformOperations.map(operation => <Alert key={operation.operationId} type="warning" showIcon
                message={t('workspace.platformOperation.title')} description={<div>
                  <div>{t(`workspace.platformOperation.action.${PLATFORM_ACTION_KEYS[operation.action] || 'update'}`)}: {operation.target}</div>
                  {operation.action === 'ADD_HOST' ? <div>
                    {t(`workspace.platformOperation.auth.${operation.authMethod === 'key' ? 'key' : 'password'}`)}
                    {operation.attachmentName ? ` · ${operation.attachmentName}` : ''}
                  </div> : operation.detail === 'platform-record-only' ? <div>
                    {t('workspace.platformOperation.recordOnly')}
                  </div> : (operation.action === 'ADD_HOST_TAG' || operation.action === 'REMOVE_HOST_TAG')
                    ? <div>{operation.tagName}</div>
                    : operation.action === 'CREATE_SCRIPT' && operation.description
                      ? <div>{operation.description}</div>
                      : (operation.agentIds?.length || operation.hostname || operation.agentId) ? <div>
                        {operation.agentIds?.join(', ') || operation.hostname || operation.agentId}
                      </div> : null}
                  <div>{operation.action === 'DELETE_CLUSTER'
                    ? t('workspace.platformOperation.riskDelete')
                    : operation.action === 'REMOVE_HOST'
                      ? t('workspace.platformOperation.riskRemoveHost')
                      : operation.action === 'ADD_HOST'
                        ? t('workspace.platformOperation.riskAddHost')
                        : t('workspace.platformOperation.risk')}</div>
                  <div style={{ display: 'flex', gap: 8, marginTop: 8 }}>
                    <Button type="primary" onClick={() => onPlatformOperation?.(operation.operationId, 'confirm')} loading={approvalLoading}>
                      {t('workspace.platformOperation.confirm')}
                    </Button>
                    <Button danger onClick={() => onPlatformOperation?.(operation.operationId, 'reject')} loading={approvalLoading}>
                      {t('workspace.platformOperation.cancel')}
                    </Button>
                  </div>
                </div>} />)}
            </div>}
            {loading && (
              <div className="workspace-message workspace-message-body" aria-busy="true">
                <div className="workspace-message-label" style={{ color: token.colorTextTertiary }}>EasyShell</div>
                {streamingPlan && (streamingPlan.requiresConfirmation ? (
                  <PlanCard plan={streamingPlan} currentStepIndex={streamingStepIndex} sessionId={currentSessionId} confirmationStatus={planConfirmationStatus} onConfirm={onConfirmPlan} onReject={onRejectPlan} confirmLoading={planConfirmLoading} checkpointSteps={checkpointSteps} onApproveCheckpoint={onApproveCheckpoint} onRejectCheckpoint={onRejectCheckpoint} checkpointLoading={checkpointLoading} />
                ) : <ExecutionPlanView plan={streamingPlan} currentStepIndex={streamingStepIndex} />)}
                <AgentStatusHeader agent={streamingAgent} stepDescription={maskChatSecrets(streamingStepDescription)} />
                {parallelProgress.length > 0 && <ParallelTaskPanel groups={parallelProgress} />}
                {reviewResult && <ReviewResultCard content={maskChatSecrets(reviewResult)} />}
                {streamingSegments.length > 0
                  ? <StreamingSegments segments={streamingSegments} results={streamingResults} childSessions={childSessions} />
                  : <>
                    <StreamingToolGroup calls={streamingToolCalls} results={streamingResults} />
                    {streamingContent ? <MarkdownContent content={maskChatSecrets(streamingContent)} /> : (
                      !streamingPlan && streamingThinkingLog.length === 0 && (
                        <div style={{ display: 'flex', alignItems: 'center', gap: 8, color: token.colorTextSecondary }}>
                          <span>{t('ai.chat.thinking')}</span>
                          <div className="typing-dots" aria-hidden="true"><span /><span /><span /></div>
                        </div>
                      )
                    )}
                  </>}
              </div>
            )}
            {runEnded && <Alert type="warning" showIcon title={t('questions.runEnded')} style={{ marginBottom: 16 }} />}
            {!loading && !orderedMessages.some(message => message.role === 'assistant') && childSessions}
            <div ref={messagesEndRef} />
          </div>
        )}
      </div>
      {userScrolledUp && <Button aria-label={t('workspace.jumpToLatest')} shape="circle" icon={<ArrowDownOutlined />} onClick={onForceScrollToBottom} style={{ position: 'absolute', bottom: 16, right: 24, zIndex: 10, boxShadow: 'none' }} />}
    </div>
  );
};

export default ChatMessages;
