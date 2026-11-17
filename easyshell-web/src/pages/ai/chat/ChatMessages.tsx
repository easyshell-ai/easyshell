import React, { useState, useCallback } from 'react';
import { Button, Tooltip, theme } from 'antd';
import { CopyOutlined, CheckOutlined, EyeOutlined, ArrowDownOutlined, ArrowUpOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import MarkdownContent from '../../../components/MarkdownContent';
import MessageAttachments from '../../../components/conversation/MessageAttachments';
import MessageTargetRefs from '../../../components/conversation/MessageTargetRefs';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import { ExecutionPlanView, ToolCallView, AgentStatusHeader, ApprovalCard } from './components';
import PlanCard from './PlanCard';
import ParallelTaskPanel from './ParallelTaskPanel';
import ReviewResultCard from './ReviewResultCard';
import { SUGGESTED_PROMPTS } from './constants';
import type { AiToolCall, ExecutionPlan } from '../../../types';
import WorkflowDraftResultCard from './WorkflowDraftResultCard';
import { uniqueWorkflowDraftResults } from './workflowToolResult';
import type { ApprovalRequest, ProcessData } from './types';
import type { ChatContextMessage } from '../../../api/chatContext';
import './chat-workspace.css';

interface ChatMessagesProps {
  contextActionsDisabled?: boolean;
  onRevertMessage?: (messageId: number) => void;
  onBranchMessage?: (messageId: number, boundary: 'BEFORE' | 'THROUGH') => void;
  messages: ChatContextMessage[];
  loading: boolean;
  processDataMap: Record<number, ProcessData>;
  streamingContent: string;
  streamingPlan: ExecutionPlan | null;
  streamingStepIndex: number;
  streamingThinkingLog: string[];
  streamingAgent: string;
  streamingStepDescription: string;
  streamingToolCalls: AiToolCall[];
  isStreaming: boolean;
  pendingApprovals: ApprovalRequest[];
  approvalLoading: boolean;
  planConfirmationStatus?: 'awaiting' | 'confirmed' | 'rejected';
  reviewResult?: string;
  parallelProgress: Array<{ group: number; completed: number; total: number }>;
  planConfirmLoading?: boolean;
  currentSessionId: string;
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

const ChatMessages: React.FC<ChatMessagesProps> = ({
  contextActionsDisabled = false, onRevertMessage, onBranchMessage, isStreaming,
  messages, loading, processDataMap, streamingContent, streamingPlan, streamingStepIndex,
  streamingThinkingLog, streamingAgent, streamingStepDescription, streamingToolCalls,
  pendingApprovals, approvalLoading, planConfirmationStatus, reviewResult, parallelProgress,
  planConfirmLoading, currentSessionId, messagesEndRef, userScrolledUp,
  onMessagesScroll, onForceScrollToBottom, onCopyMessage, onSuggestedPrompt,
  onViewProcess, onApprove, onReject, onConfirmPlan, onRejectPlan,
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
  const renderedStreamIds = new Set<string>();
  const handleCopy = useCallback((msgId: number, content: string) => {
    onCopyMessage(maskChatSecrets(content));
    setCopiedMsgId(msgId);
    setTimeout(() => setCopiedMsgId(null), 2000);
  }, [onCopyMessage]);

  return (
    <div className="workspace-messages-shell" style={{ color: token.colorText }}>
      <div className="ai-chat-messages" onScroll={onMessagesScroll}>
        {messages.length === 0 && !loading && pendingApprovals.length === 0 ? (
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
            {messages.map((msg, index) => (
              <article key={msg.id} className={`workspace-message${msg.role === 'user' ? ' workspace-user-message' : ''}`} style={{ background: msg.role === 'user' ? token.colorFillTertiary : undefined }}>
                <div className="workspace-message-label" style={{ color: token.colorTextSecondary }}>
                  {msg.role === 'user' ? t('workspace.you', { defaultValue: '你' }) : 'EasyShell'}
                </div>
                <div className="workspace-message-body">
                  {msg.role === 'user' ? <span style={{ whiteSpace: 'pre-wrap' }}>{maskChatSecrets(msg.content)}</span> : <MarkdownContent content={maskChatSecrets(msg.content)} />}
                </div>
                {msg.role === 'user' && (!msg.sessionId || msg.sessionId === currentSessionId) && <MessageAttachments
                  attachments={msg.attachments} sessionId={msg.sourceSessionId || currentSessionId} />}
                {msg.role === 'user' && msg.sessionId === currentSessionId && <MessageTargetRefs refs={msg.refs} />}
                {resultsByMessage.get(msg.id)?.map(result => <WorkflowDraftResultCard key={result.callId} trustedWorkflowDraftResult={result} />)}
                {(msg.role === 'assistant' || msg.role === 'user') && (
                  <div className="workspace-message-actions" style={{ display: 'flex', flexWrap: 'wrap', gap: 4 }}>
                    {msg.role === 'assistant' && processDataMap[msg.id] && (
                      <Tooltip title={t('chat.viewProcess')}>
                        <Button type="text" size="small" aria-label={t('chat.viewProcess')} icon={<EyeOutlined />} onClick={() => onViewProcess(msg.id)} style={{ color: token.colorTextSecondary }} />
                      </Tooltip>
                    )}
                    <Tooltip title={copiedMsgId === msg.id ? t('common.copied') : t('chat.copy')}>
                      <Button type="text" size="small" aria-label={t('chat.copy')} icon={copiedMsgId === msg.id ? <CheckOutlined /> : <CopyOutlined />} onClick={() => handleCopy(msg.id, msg.content)} style={{ color: copiedMsgId === msg.id ? token.colorSuccess : token.colorTextTertiary }} />
                    </Tooltip>
                    {onBranchMessage && (msg.role === 'user' || (msg.role === 'assistant' && (!messages[index + 1] || messages[index + 1].role === 'user'))) && <Button
                      type="text" size="small" disabled={contextActionsDisabled || loading || isStreaming}
                      style={{ minHeight: 36, maxWidth: '100%', whiteSpace: 'normal', height: 'auto' }}
                      onClick={() => onBranchMessage(msg.id, msg.role === 'user' ? 'BEFORE' : 'THROUGH')}>
                      {t(`workspace.context.${msg.role === 'user' ? 'branchBefore' : 'branchThrough'}`)}
                    </Button>}
                    {msg.role === 'user' && onRevertMessage && <Button type="text" size="small"
                      disabled={contextActionsDisabled || loading || isStreaming}
                      style={{ minHeight: 36, maxWidth: '100%', whiteSpace: 'normal', height: 'auto' }}
                      onClick={() => onRevertMessage(msg.id)}>{t('workspace.context.revert')}</Button>}
                  </div>
                )}
              </article>
            ))}
            {loading && (
              <div className="workspace-message workspace-message-body" aria-busy="true">
                <div className="workspace-message-label" style={{ color: token.colorTextSecondary }}>EasyShell</div>
                {streamingPlan && (streamingPlan.requiresConfirmation ? (
                  <PlanCard plan={streamingPlan} currentStepIndex={streamingStepIndex} sessionId={currentSessionId} confirmationStatus={planConfirmationStatus} onConfirm={onConfirmPlan} onReject={onRejectPlan} confirmLoading={planConfirmLoading} checkpointSteps={checkpointSteps} onApproveCheckpoint={onApproveCheckpoint} onRejectCheckpoint={onRejectCheckpoint} checkpointLoading={checkpointLoading} />
                ) : <ExecutionPlanView plan={streamingPlan} currentStepIndex={streamingStepIndex} />)}
                <AgentStatusHeader agent={streamingAgent} stepDescription={maskChatSecrets(streamingStepDescription)} />
                 {streamingToolCalls.map((tc, i) => {
                   const result = tc.toolCallId && !renderedStreamIds.has(tc.toolCallId) ? streamingResults.get(tc.toolCallId) : undefined;
                   if (result) renderedStreamIds.add(result.callId);
                   return <ToolCallView active key={i} toolName={tc.toolName} toolArgs={maskChatSecrets(tc.toolArgs)} toolResult={tc.toolResult === undefined ? undefined : maskChatSecrets(tc.toolResult)} trustedWorkflowDraftResult={result} />;
                 })}
                {parallelProgress.length > 0 && <ParallelTaskPanel groups={parallelProgress} />}
                {reviewResult && <ReviewResultCard content={maskChatSecrets(reviewResult)} />}
                {pendingApprovals.map(approval => <ApprovalCard key={approval.taskId} approval={approval} onApprove={onApprove} onReject={onReject} loading={approvalLoading} />)}
                {streamingContent ? <MarkdownContent content={maskChatSecrets(streamingContent)} /> : (
                  !streamingPlan && streamingThinkingLog.length === 0 && (
                    <div style={{ display: 'flex', alignItems: 'center', gap: 8, color: token.colorTextSecondary }}>
                      <span>{t('ai.chat.thinking')}</span>
                      <div className="typing-dots" aria-hidden="true"><span /><span /><span /></div>
                    </div>
                  )
                )}
              </div>
            )}
            {!loading && pendingApprovals.map(approval => <ApprovalCard key={approval.taskId} approval={approval} onApprove={onApprove} onReject={onReject} loading={approvalLoading} />)}
            <div ref={messagesEndRef} />
          </div>
        )}
      </div>
      {userScrolledUp && <Button aria-label={t('workspace.jumpToLatest', { defaultValue: '回到最新消息' })} shape="circle" icon={<ArrowDownOutlined />} onClick={onForceScrollToBottom} style={{ position: 'absolute', bottom: 16, right: 24, zIndex: 10, boxShadow: 'none' }} />}
    </div>
  );
};

export default ChatMessages;
