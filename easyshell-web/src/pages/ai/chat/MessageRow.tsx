import React, { useCallback, useMemo, useState } from 'react';
import { Button, Dropdown, Tag } from 'antd';
import type { MenuProps } from 'antd';
import { BranchesOutlined, CaretRightOutlined, CheckOutlined, CopyOutlined, EyeOutlined, MoreOutlined, ProfileOutlined, TeamOutlined, UndoOutlined } from '@ant-design/icons';
import { backgroundMessage } from '../../../utils/chatBackground';
import { chatFactsText, chatMessageText } from '../../../utils/chatFacts';
import { useTranslation } from 'react-i18next';
import MarkdownContent from '../../../components/MarkdownContent';
import MessageAttachments from '../../../components/conversation/MessageAttachments';
import MessageTargetRefs from '../../../components/conversation/MessageTargetRefs';
import { isOwnChatMessage, maskChatSecrets } from '../../../utils/chatDisplay';
import { splitDraftResources } from '../../../utils/chatResources';
import { ApprovalInlineRow, ToolCallView } from './components';
import { matchingToolOutcome } from './toolOutcome';
import WorkflowDraftResultCard from './WorkflowDraftResultCard';
import EvidenceCards from './EvidenceCards';
import type { AiToolCall } from '../../../types';
import type { ShellInvocation } from '../../../api/shellInvocations';
import type { ChatContextMessage } from '../../../api/chatContext';
import type { ApprovalRequest, StreamSegment } from './types';
import type { WorkflowDraftResultEnvelope } from './workflowToolResult';
import { parseChatTimestamp } from './timeline';
import i18next from 'i18next';
import { normalizeLanguage } from '../../../i18n/localeResources';

function formatMessageTime(value?: string | null): string {
  const ms = parseChatTimestamp(value);
  if (!Number.isFinite(ms)) return '';
  const locale = normalizeLanguage(i18next.resolvedLanguage || i18next.language);
  const date = new Date(ms);
  const sameDay = date.toDateString() === new Date().toDateString();
  return sameDay
    ? date.toLocaleTimeString(locale, { hour: '2-digit', minute: '2-digit' })
    : date.toLocaleString(locale, { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' });
}

export const StreamingToolGroup: React.FC<{
  calls: AiToolCall[];
  results: Map<string, unknown>;
  approvalsByCallId?: ReadonlyMap<string, ApprovalRequest>;
  shellInvocationsById?: ReadonlyMap<string, ShellInvocation>;
  live?: boolean;
}> = ({ calls, results, approvalsByCallId, shellInvocationsById, live }) => {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  if (calls.length === 0) return null;
  const seen = new Set<string>();
  const pending = calls.some(call => toolCallActive(call)
    && (!call.toolCallId || !approvalsByCallId?.has(call.toolCallId))
    && !shellCallFact(call, shellInvocationsById));
  return <div className="workspace-tool-group">
    <button type="button" className="workspace-disclosure" aria-expanded={open} onClick={() => setOpen(value => !value)}>
      <CaretRightOutlined className="workspace-disclosure-caret" rotate={open ? 90 : 0} />
      <span>{t('workspace.toolExecutions')}</span>
      <Tag>{calls.length}</Tag>
      <span className="workspace-disclosure-summary">
        {Array.from(new Set(calls.map(call => call.toolName))).slice(0, 3).join(' · ')}
      </span>
      {pending && <Tag color="processing">{t('workspace.toolRunning')}</Tag>}
    </button>
    {!open && approvalsByCallId && calls.map(call => {
      const approval = call.toolCallId && approvalsByCallId.get(call.toolCallId);
      if (!approval || approval.status === 'pending' || seen.has(approval.taskId)) return null;
      seen.add(approval.taskId);
      return <ApprovalInlineRow key={approval.taskId} approval={approval} />;
    })}
    {open && <div className="workspace-tool-list">
      {calls.map((call, index) => {
        const result = call.toolCallId && !seen.has(call.toolCallId) ? results.get(call.toolCallId) : undefined;
        if (result && call.toolCallId) seen.add(call.toolCallId);
        return <ToolCallView key={`${call.toolCallId || index}`} active={toolCallActive(call)}
          toolCallId={call.toolCallId} toolOutcome={call.toolOutcome}
          toolName={call.toolName} toolArgs={maskChatSecrets(call.toolArgs)}
          toolResult={call.toolResult === undefined ? undefined : maskChatSecrets(call.toolResult)}
          trustedWorkflowDraftResult={result}
          shellInvocation={shellCallFact(call, shellInvocationsById)} shellHistory={!live}
          approval={call.toolCallId ? approvalsByCallId?.get(call.toolCallId) : undefined} />;
      })}
    </div>}
  </div>;
};

const actionIcon = (icon: React.ReactNode) => <span aria-hidden="true">{icon}</span>;

type SegmentGroup =
  | Exclude<StreamSegment, { kind: 'tool' }>
  | { kind: 'tools'; calls: AiToolCall[] }
  | { kind: 'questionTool'; call: AiToolCall; question: React.ReactNode }
  | { kind: 'delegate' };

function toolCallActive(call: AiToolCall): boolean {
  if (matchingToolOutcome(call.toolOutcome, call.toolCallId, call.toolName)) return false;
  return call.partStatus ? call.partStatus === 'RUNNING' : call.toolResult === undefined;
}

function shellCallFact(call: AiToolCall, byId?: ReadonlyMap<string, ShellInvocation>): ShellInvocation | undefined {
  const fact = call.toolCallId ? byId?.get(call.toolCallId) : undefined;
  return fact?.toolName === call.toolName ? fact : undefined;
}

function groupStreamSegments(segments: readonly StreamSegment[], renderQuestion?: (id: string) => React.ReactNode): SegmentGroup[] {
  const groups: SegmentGroup[] = [];
  for (const segment of segments) {
    if (segment.kind === 'platformOperation' || segment.kind === 'facts') {
      groups.push(segment);
      continue;
    }
    if (segment.kind === 'text') {
      if (segment.text.trim()) groups.push({ kind: 'text', text: segment.text });
      continue;
    }
    if (segment.call.toolName === 'delegateTask') {
      groups.push({ kind: 'delegate' });
      continue;
    }
    const question = segment.call.questionId && renderQuestion?.(segment.call.questionId);
    if (question) {
      groups.push({ kind: 'questionTool', call: segment.call, question });
      continue;
    }
    const last = groups[groups.length - 1];
    if (last?.kind === 'tools') last.calls.push(segment.call);
    else groups.push({ kind: 'tools', calls: [segment.call] });
  }
  return groups;
}

/** Renders ordered text/tool groups. Shared by historical rows and the live streaming tail. */
export const StreamingSegments: React.FC<{
  segments: readonly StreamSegment[];
  results: Map<string, unknown>;
  childSessions?: React.ReactNode;
  live?: boolean;
  approvalsByCallId?: ReadonlyMap<string, ApprovalRequest>;
  shellInvocationsById?: ReadonlyMap<string, ShellInvocation>;
  renderPlatformOperation?: (id: string) => React.ReactNode;
  renderQuestion?: (id: string) => React.ReactNode;
}> = ({ segments, results, childSessions, live, approvalsByCallId, shellInvocationsById, renderPlatformOperation, renderQuestion }) => {
  const { t } = useTranslation();
  const groups = groupStreamSegments(segments, renderQuestion);
  const lastDelegate = groups.reduce((last, group, index) => group.kind === 'delegate' ? index : last, -1);
  const tool = (call: AiToolCall) => <ToolCallView active={toolCallActive(call)}
    toolCallId={call.toolCallId} toolOutcome={call.toolOutcome}
    toolName={call.toolName} toolArgs={maskChatSecrets(call.toolArgs)}
    toolResult={call.toolResult === undefined ? undefined : maskChatSecrets(call.toolResult)}
    trustedWorkflowDraftResult={call.toolCallId ? results.get(call.toolCallId) : undefined}
    shellInvocation={shellCallFact(call, shellInvocationsById)} shellHistory={!live}
    approval={call.toolCallId ? approvalsByCallId?.get(call.toolCallId) : undefined} />;
  return <>
    {groups.map((group, index) => <React.Fragment key={`${group.kind}-${index}`}>
      {group.kind === 'text' ? <MarkdownContent content={maskChatSecrets(group.text)} hideImages deferHighlight={live && index === groups.length - 1} />
        : group.kind === 'facts' ? <div dir="auto" style={{ whiteSpace: 'pre-wrap' }}>{chatFactsText(group.facts, t)}</div>
        : group.kind === 'questionTool' ? <>
            {group.call.toolName !== 'askUser' && tool(group.call)}
            {group.question}
          </>
        : group.kind === 'tools' ? (group.calls.length === 1
          ? tool(group.calls[0])
          : <StreamingToolGroup calls={group.calls} results={results} approvalsByCallId={approvalsByCallId}
              shellInvocationsById={shellInvocationsById} live={live} />)
        : group.kind === 'platformOperation' ? renderPlatformOperation?.(group.operationId) : null}
      {index === lastDelegate && childSessions}
    </React.Fragment>)}
  </>;
};

export interface MessageRowProps {
  message: ChatContextMessage;
  evidenceRunId?: string;
  evidenceMessageId?: number;
  evidenceView?: number;
  readOnlyEvidence?: boolean;
  latestEvidence?: boolean;
  onExpandEvidence?: () => void;
  currentSessionId: string;
  canBranch: boolean;
  actionsDisabled: boolean;
  copied: boolean;
  storedSegments?: StreamSegment[];
  approvalsByCallId?: ReadonlyMap<string, ApprovalRequest>;
  renderQuestion?: (id: string) => React.ReactNode;
  shellInvocationsById?: ReadonlyMap<string, ShellInvocation>;
  draftResults: WorkflowDraftResultEnvelope[];
  userBubbleBackground: string;
  labelColor: string;
  childSessions?: React.ReactNode;
  onViewProcess: (messageId: number) => void;
  onCopy: (messageId: number, content: string) => void;
  onBranch?: (messageId: number, boundary: 'BEFORE' | 'THROUGH') => void;
  onRevert?: (messageId: number) => void;
  /** Compact local delivery state for a user turn the server has not persisted yet. */
  pendingLabel?: string;
}

export function AssistantLabel({ color, actualModel }: { color: string; actualModel?: string | null }) {
  const model = typeof actualModel === 'string' ? maskChatSecrets(actualModel.trim()) : '';
  return <div className="workspace-message-label" style={{ color }}>
    EasyShell{model && <> · <bdi style={{ overflowWrap: 'anywhere' }}>{model}</bdi></>}
  </div>;
}

const MessageRow: React.FC<MessageRowProps> = ({
  message, currentSessionId, canBranch, actionsDisabled, copied, storedSegments, approvalsByCallId, shellInvocationsById, draftResults,
  userBubbleBackground, labelColor, childSessions, onViewProcess, onCopy, onBranch, onRevert,
  pendingLabel, renderQuestion, evidenceRunId, evidenceMessageId, evidenceView, readOnlyEvidence, latestEvidence, onExpandEvidence,
}) => {
  const { t } = useTranslation();
  const isUser = message.role === 'user';
  const handleCopy = useCallback(() => onCopy(message.id, chatMessageText(message, t)), [message, onCopy, t]);
  const menuItems = useMemo<MenuProps['items']>(() => [
    ...(message.role === 'assistant' ? [{
      key: 'process', label: t('chat.viewProcess'), icon: actionIcon(<EyeOutlined />),
      onClick: ({ domEvent }: { domEvent: React.SyntheticEvent }) => {
        // Enter would also activate the dialog's newly focused close button.
        if (domEvent.type === 'keydown') domEvent.preventDefault();
        onViewProcess(message.id);
      },
    }] : []),
    {
      key: 'copy', label: copied ? t('common.copied') : t('chat.copy'),
      icon: actionIcon(copied ? <CheckOutlined /> : <CopyOutlined />),
      onClick: handleCopy,
    },
    ...(canBranch ? [{
      key: 'branch', label: t(`workspace.context.${isUser ? 'branchBefore' : 'branchThrough'}`),
      icon: actionIcon(<BranchesOutlined />), disabled: actionsDisabled,
      onClick: () => onBranch?.(message.id, isUser ? 'BEFORE' : 'THROUGH'),
    }] : []),
    ...(isUser && onRevert && !pendingLabel ? [{
      key: 'revert', label: t('workspace.context.revert'), icon: actionIcon(<UndoOutlined />),
      disabled: actionsDisabled, onClick: () => onRevert(message.id),
    }] : []),
  ], [actionsDisabled, canBranch, copied, handleCopy, isUser, message.id, message.role, onBranch, onRevert, onViewProcess, pendingLabel, t]);
  const menu = useMemo<MenuProps>(() => ({ items: menuItems }), [menuItems]);
  const storedResults = useMemo(() => new Map<string, unknown>(
    draftResults.map(result => [result.callId, result])), [draftResults]);
  if (message.role === 'background') {
    const { label, content, isTask } = backgroundMessage(message, t);
    const Icon = isTask ? ProfileOutlined : TeamOutlined;
    return <article className="workspace-message workspace-background-message" aria-label={label}>
      <div className="workspace-message-label workspace-child-line-label"><Icon aria-hidden="true" />{label}</div>
      {(!isTask || content) && <div className="workspace-message-body" dir="auto">{maskChatSecrets(content)}</div>}
    </article>;
  }
  const time = formatMessageTime(message.createdAt);
  const canRevert = isUser && onRevert && !pendingLabel && !actionsDisabled;
  const actions = <div className={`workspace-message-actions${canRevert ? ' has-revert' : ''}`}>
    {time && <time className="workspace-message-time" dateTime={message.createdAt}
      title={new Date(message.createdAt).toLocaleString(normalizeLanguage(i18next.resolvedLanguage || i18next.language))}>{time}</time>}
    {canRevert && <Button type="text" size="small" aria-label={t('workspace.context.revert')}
      title={t('workspace.context.revert')} icon={<UndoOutlined />} onClick={() => onRevert(message.id)} />}
    <Dropdown menu={menu} trigger={['click']} placement={isUser ? 'bottomRight' : 'bottomLeft'}>
      <Button type="text" size="small" aria-label={t('workspace.messageMore')}
        title={t('workspace.messageMore')} icon={<MoreOutlined />} />
    </Dropdown>
  </div>;
  const article = isUser
    ? <article className="workspace-message workspace-user-message">
        <div className="workspace-user-row">
          <div className="workspace-user-bubble" style={{ background: userBubbleBackground }}>
            <div className="workspace-message-body">
              <span style={{ whiteSpace: 'pre-wrap' }}>{maskChatSecrets(splitDraftResources(message.content).body)}</span>
            </div>
            {(!message.sessionId || message.sessionId === currentSessionId) && <MessageAttachments
              attachments={message.attachments} sessionId={message.sourceSessionId || currentSessionId} />}
            {message.sessionId === currentSessionId && <MessageTargetRefs refs={message.refs} />}
            {draftResults.map(result => <WorkflowDraftResultCard key={result.callId} trustedWorkflowDraftResult={result} />)}
            {pendingLabel && <div className="workspace-message-pending"><Tag color="processing">{pendingLabel}</Tag></div>}
          </div>
        </div>
        {actions}
      </article>
    : <article className="workspace-message workspace-assistant-message">
        <AssistantLabel color={labelColor} actualModel={message.role === 'assistant' && isOwnChatMessage(message, currentSessionId)
          ? message.actualModel : undefined} />
        <div className="workspace-message-body">
          {storedSegments
            ? <StreamingSegments segments={storedSegments} results={storedResults} childSessions={childSessions}
                approvalsByCallId={approvalsByCallId} shellInvocationsById={shellInvocationsById} renderQuestion={renderQuestion} />
            : <MarkdownContent content={maskChatSecrets(message.content)} hideImages />}
        </div>
        {!storedSegments && draftResults.map(result => <WorkflowDraftResultCard key={result.callId} trustedWorkflowDraftResult={result} />)}
        {message.role === 'assistant' && currentSessionId && (evidenceRunId || (evidenceMessageId && evidenceMessageId > 0))
          ? <EvidenceCards key={`${evidenceView}:${currentSessionId}:${evidenceRunId || evidenceMessageId}`} sessionId={currentSessionId}
            {...(evidenceRunId ? { runId: evidenceRunId } : { messageId: evidenceMessageId! })}
            readOnly={readOnlyEvidence || !isOwnChatMessage(message, currentSessionId)}
            latest={latestEvidence} onExpand={onExpandEvidence} /> : null}
        {actions}
      </article>;
  return <Dropdown menu={menu} trigger={['contextMenu']} placement="bottomLeft">{article}</Dropdown>;
};

/** Historical rows only re-render when their own message or action state changes, not on each stream token. */
export default React.memo(MessageRow);
