import React, { useState, useCallback, useMemo } from 'react';
import { Alert, Button, Dropdown, Tag, theme } from 'antd';
import { ArrowDownOutlined, ArrowUpOutlined, BranchesOutlined, CaretRightOutlined, CheckOutlined, CopyOutlined, EyeOutlined, MoreOutlined, UndoOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import MarkdownContent from '../../../components/MarkdownContent';
import MessageAttachments from '../../../components/conversation/MessageAttachments';
import MessageTargetRefs from '../../../components/conversation/MessageTargetRefs';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { ExecutionPlanView, ToolCallView, AgentStatusHeader } from './components';
import PlanCard from './PlanCard';
import ParallelTaskPanel from './ParallelTaskPanel';
import ReviewResultCard from './ReviewResultCard';
import { SUGGESTED_PROMPTS } from './constants';
import type { AiToolCall, ExecutionPlan } from '../../../types';
import type { MenuProps } from 'antd';
import WorkflowDraftResultCard from './WorkflowDraftResultCard';
import { uniqueWorkflowDraftResults } from './workflowToolResult';
import type { ApprovalRequest, PlatformOperationRequest, ProcessData, StreamSegment } from './types';
import type { ChatContextMessage } from '../../../api/chatContext';
import type { ChatQuestion } from '../../../api/questions';
import { ChatQuestionsHistory } from './ChatQuestionsDock';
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

function formatMessageTime(value?: string | null): string {
  if (!value) return '';
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return '';
  const sameDay = date.toDateString() === new Date().toDateString();
  return sameDay
    ? date.toLocaleTimeString(undefined, { hour: '2-digit', minute: '2-digit' })
    : date.toLocaleString(undefined, { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' });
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
  pendingPlatformOperations?: PlatformOperationRequest[];
  onPlatformOperation?: (operationId: string, decision: 'confirm' | 'reject') => void;
  planConfirmationStatus?: 'awaiting' | 'confirmed' | 'rejected';
  reviewResult?: string;
  parallelProgress: Array<{ group: number; completed: number; total: number }>;
  planConfirmLoading?: boolean;
  currentSessionId: string;
  questionHistory?: ChatQuestion[];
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

const StreamingToolGroup: React.FC<{
  calls: AiToolCall[];
  results: Map<string, unknown>;
}> = ({ calls, results }) => {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  if (calls.length === 0) return null;
  const seen = new Set<string>();
  const pending = calls.some(call => call.toolResult === undefined);
  return <div className="workspace-tool-group">
    <button type="button" className="workspace-disclosure" aria-expanded={open} onClick={() => setOpen(value => !value)}>
      <CaretRightOutlined className="workspace-disclosure-caret" rotate={open ? 90 : 0} />
      <span>{t('workspace.toolExecutions', { defaultValue: '工具执行' })}</span>
      <Tag>{calls.length}</Tag>
      <span className="workspace-disclosure-summary">
        {Array.from(new Set(calls.map(call => call.toolName))).slice(0, 3).join(' · ')}
      </span>
      {pending && <Tag color="processing">{t('workspace.toolRunning', { defaultValue: '执行中' })}</Tag>}
    </button>
    {open && <div className="workspace-tool-list">
      {calls.map((call, index) => {
        const result = call.toolCallId && !seen.has(call.toolCallId) ? results.get(call.toolCallId) : undefined;
        if (result && call.toolCallId) seen.add(call.toolCallId);
        return <ToolCallView key={`${call.toolCallId || index}`} active={call.toolResult === undefined}
          toolName={call.toolName} toolArgs={maskChatSecrets(call.toolArgs)}
          toolResult={call.toolResult === undefined ? undefined : maskChatSecrets(call.toolResult)}
          trustedWorkflowDraftResult={result} />;
      })}
    </div>}
  </div>;
};

const actionIcon = (icon: React.ReactNode) => <span aria-hidden="true">{icon}</span>;

type SegmentGroup =
  | { kind: 'text'; text: string }
  | { kind: 'tools'; calls: AiToolCall[] }
  | { kind: 'delegate' };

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

function groupStreamSegments(segments: StreamSegment[]): SegmentGroup[] {
  const groups: SegmentGroup[] = [];
  for (const segment of segments) {
    if (segment.kind === 'text') {
      if (segment.text.trim()) groups.push({ kind: 'text', text: segment.text });
      continue;
    }
    if (segment.call.toolName === 'delegateTask') {
      groups.push({ kind: 'delegate' });
      continue;
    }
    const last = groups[groups.length - 1];
    if (last?.kind === 'tools') last.calls.push(segment.call);
    else groups.push({ kind: 'tools', calls: [segment.call] });
  }
  return groups;
}

const StreamingSegments: React.FC<{
  segments: StreamSegment[];
  results: Map<string, unknown>;
  childSessions?: React.ReactNode;
}> = ({ segments, results, childSessions }) => {
  const groups = groupStreamSegments(segments);
  const lastDelegate = groups.reduce((last, group, index) => group.kind === 'delegate' ? index : last, -1);
  return <>
    {groups.map((group, index) => <React.Fragment key={`${group.kind}-${index}`}>
      {group.kind === 'text' ? <div style={{ whiteSpace: 'pre-wrap' }}>{maskChatSecrets(group.text)}</div>
        : group.kind === 'tools' ? (group.calls.length === 1
          ? <ToolCallView active={group.calls[0].toolResult === undefined}
              toolName={group.calls[0].toolName} toolArgs={maskChatSecrets(group.calls[0].toolArgs)}
              toolResult={group.calls[0].toolResult === undefined ? undefined : maskChatSecrets(group.calls[0].toolResult)}
              trustedWorkflowDraftResult={group.calls[0].toolCallId ? results.get(group.calls[0].toolCallId) : undefined} />
          : <StreamingToolGroup calls={group.calls} results={results} />)
        : null}
      {index === lastDelegate && childSessions}
    </React.Fragment>)}
  </>;
};

const ChatMessages: React.FC<ChatMessagesProps> = ({
  contextActionsDisabled = false, onRevertMessage, onBranchMessage, isStreaming,
  messages, childSessions, childAnchorAt, loading, streamingContent, streamingPlan, streamingStepIndex,
  streamingThinkingLog, streamingAgent, streamingStepDescription, streamingToolCalls, streamingSegments,
  planConfirmationStatus, reviewResult, parallelProgress, pendingPlatformOperations = [], onPlatformOperation, approvalLoading,
  planConfirmLoading, currentSessionId, questionHistory = [], messagesEndRef, userScrolledUp,
  onMessagesScroll, onForceScrollToBottom, onCopyMessage, onSuggestedPrompt,
  onViewProcess, onConfirmPlan, onRejectPlan,
  checkpointSteps, onApproveCheckpoint, onRejectCheckpoint, checkpointLoading,
}) => {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const [copiedMsgId, setCopiedMsgId] = useState<number | null>(null);
  const shownCallIds = new Set<string>();
  const resultsByMessage = new Map(messages.map(msg => {
    const results = msg.role === 'assistant' && msg.sessionId === currentSessionId
      ? uniqueWorkflowDraftResults(msg.toolResults).filter(result => {
        if (shownCallIds.has(result.callId)) return false;
        shownCallIds.add(result.callId);
        return true;
      }) : [];
    return [msg.id, results] as const;
  }));
  const streamingResults = new Map(uniqueWorkflowDraftResults(streamingToolCalls.map(tc => tc.workflowDraftResult))
    .filter(result => !shownCallIds.has(result.callId)).map(result => [result.callId, result]));
  const handleCopy = useCallback((msgId: number, content: string) => {
    onCopyMessage(maskChatSecrets(content));
    setCopiedMsgId(msgId);
    setTimeout(() => setCopiedMsgId(null), 2000);
  }, [onCopyMessage]);

  const storedSegmentsByMessage = new Map<number, StreamSegment[]>();
  for (const msg of messages) {
    const segments = messageStreamSegments(msg);
    if (segments) storedSegmentsByMessage.set(msg.id, segments);
  }
  const lastSegmentedDelegateId = [...messages].reverse()
    .find(message => hasDelegate(storedSegmentsByMessage.get(message.id)))?.id;
  const streamingHasDelegate = hasDelegate(streamingSegments);
  const fallbackChildMessageId = useMemo(() => {
    if (!childAnchorAt) return null;
    const createdAt = timestamp(childAnchorAt);
    if (!Number.isFinite(createdAt)) return null;
    return messages.find(message => message.role === 'assistant' && timestamp(message.createdAt) >= createdAt)?.id ?? null;
  }, [messages, childAnchorAt]);

  return (
    <div className="workspace-messages-shell" style={{ color: token.colorText }}>
      <div className="ai-chat-messages" onScroll={onMessagesScroll}>
        {messages.length === 0 && !loading ? (
          <div className="workspace-reading-column workspace-empty">
            <div className="workspace-empty-eyebrow" style={{ color: token.colorTextSecondary }}>EasyShell</div>
            <h2>{t('workspace.welcomeTitle', { defaultValue: '今天，想一起解决什么？' })}</h2>
            <p className="workspace-empty-description" style={{ color: token.colorTextSecondary }}>
              {t('workspace.welcomeDescription', { defaultValue: '从一个问题开始。梳理思路、检查主机，或把复杂的运维任务拆成清晰的下一步。' })}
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
          </div>
        ) : (
          <div className="workspace-reading-column">
            {messages.map((msg, index) => {
              const isUser = msg.role === 'user';
              const canBranch = !!onBranchMessage && (isUser
                || (msg.role === 'assistant' && (!messages[index + 1] || messages[index + 1].role === 'user')));
              const actionsDisabled = contextActionsDisabled || loading || isStreaming;
              const copied = copiedMsgId === msg.id;
              const menuItems: MenuProps['items'] = [
                ...(msg.role === 'assistant' ? [{
                  key: 'process', label: t('chat.viewProcess'), icon: actionIcon(<EyeOutlined />),
                  onClick: () => onViewProcess(msg.id),
                }] : []),
                {
                  key: 'copy', label: copied ? t('common.copied') : t('chat.copy'),
                  icon: actionIcon(copied ? <CheckOutlined /> : <CopyOutlined />),
                  onClick: () => handleCopy(msg.id, msg.content),
                },
                ...(canBranch ? [{
                  key: 'branch', label: t(`workspace.context.${isUser ? 'branchBefore' : 'branchThrough'}`),
                  icon: actionIcon(<BranchesOutlined />), disabled: actionsDisabled,
                  onClick: () => onBranchMessage?.(msg.id, isUser ? 'BEFORE' : 'THROUGH'),
                }] : []),
                ...(isUser && onRevertMessage ? [{
                  key: 'revert', label: t('workspace.context.revert'), icon: actionIcon(<UndoOutlined />),
                  disabled: actionsDisabled, onClick: () => onRevertMessage(msg.id),
                }] : []),
              ];
              const menu = { items: menuItems };
              const time = formatMessageTime(msg.createdAt);
              const actions = <div className="workspace-message-actions">
                {time && <time className="workspace-message-time" dateTime={msg.createdAt}
                  title={new Date(msg.createdAt).toLocaleString()}>{time}</time>}
                <Dropdown menu={menu} trigger={['click']} placement={isUser ? 'bottomRight' : 'bottomLeft'}>
                  <Button type="text" size="small" aria-label={t('workspace.messageMore', { defaultValue: '更多操作' })}
                    title={t('workspace.messageMore', { defaultValue: '更多操作' })} icon={<MoreOutlined />} />
                </Dropdown>
              </div>;
              const storedSegments = storedSegmentsByMessage.get(msg.id);
              const storedResults = new Map<string, unknown>(
                (resultsByMessage.get(msg.id) || []).map(result => [result.callId, result]));
              const showHistoricalChildren = !storedSegments && !lastSegmentedDelegateId
                && (!loading || !streamingHasDelegate) && msg.id === fallbackChildMessageId;
              const article = isUser
                ? <article className="workspace-message workspace-user-message">
                    <div className="workspace-user-row">
                      <div className="workspace-user-bubble" style={{ background: token.colorFillTertiary }}>
                        <div className="workspace-message-body">
                          <span style={{ whiteSpace: 'pre-wrap' }}>{maskChatSecrets(msg.content)}</span>
                        </div>
                        {(!msg.sessionId || msg.sessionId === currentSessionId) && <MessageAttachments
                          attachments={msg.attachments} sessionId={msg.sourceSessionId || currentSessionId} />}
                        {msg.sessionId === currentSessionId && <MessageTargetRefs refs={msg.refs} />}
                        {resultsByMessage.get(msg.id)?.map(result => <WorkflowDraftResultCard key={result.callId} trustedWorkflowDraftResult={result} />)}
                      </div>
                    </div>
                    {actions}
                  </article>
                : <article className="workspace-message workspace-assistant-message">
                    <div className="workspace-message-label" style={{ color: token.colorTextTertiary }}>EasyShell</div>
                    <div className="workspace-message-body">
                      {storedSegments
                        ? <StreamingSegments segments={storedSegments} results={storedResults}
                            childSessions={msg.id === lastSegmentedDelegateId && (!loading || !streamingHasDelegate)
                              ? childSessions : undefined} />
                        : <MarkdownContent content={maskChatSecrets(msg.content)} />}
                    </div>
                    {!storedSegments && resultsByMessage.get(msg.id)?.map(result => <WorkflowDraftResultCard key={result.callId} trustedWorkflowDraftResult={result} />)}
                    {actions}
                  </article>;
              return <React.Fragment key={msg.id}>
                <Dropdown menu={menu} trigger={['contextMenu']} placement="bottomLeft">{article}</Dropdown>
                {showHistoricalChildren && childSessions}
              </React.Fragment>;
            })}
            {!!questionHistory.length && <ChatQuestionsHistory questions={questionHistory} currentSessionId={currentSessionId} />}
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
                    {streamingContent ? <div style={{ whiteSpace: 'pre-wrap' }}>{maskChatSecrets(streamingContent)}</div> : (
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
            {!loading && !messages.some(message => message.role === 'assistant') && childSessions}
            <div ref={messagesEndRef} />
          </div>
        )}
      </div>
      {userScrolledUp && <Button aria-label={t('workspace.jumpToLatest', { defaultValue: '回到最新消息' })} shape="circle" icon={<ArrowDownOutlined />} onClick={onForceScrollToBottom} style={{ position: 'absolute', bottom: 16, right: 24, zIndex: 10, boxShadow: 'none' }} />}
    </div>
  );
};

export default ChatMessages;
