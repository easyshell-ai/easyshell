import { useSyncExternalStore } from 'react';
import type { ReactNode } from 'react';
import { theme } from 'antd';
import { useTranslation } from 'react-i18next';
import { isOpsIncidentSession } from '../../../api/aiOps';
import MarkdownContent from '../../../components/MarkdownContent';
import { maskChatSecrets } from '../../../utils/chatDisplay';
import type { AiToolCall, ExecutionPlan } from '../../../types';
import type { ShellInvocation } from '../../../api/shellInvocations';
import { AgentStatusHeader, ExecutionPlanView } from './components';
import { StreamingSegments, StreamingToolGroup } from './MessageRow';
import PlanCard from './PlanCard';
import ParallelTaskPanel from './ParallelTaskPanel';
import ReviewResultCard from './ReviewResultCard';
import type { LiveReplyReader, LiveReplySnapshot } from './liveReplyStore';
import type { ApprovalRequest } from './types';

const EMPTY_REPLY: LiveReplySnapshot = { content: '', segments: [] };
const readEmptyReply = () => EMPTY_REPLY;
const subscribeIdle = () => () => {};

interface LiveReplyProps {
  active: boolean;
  reply: LiveReplyReader;
  waitingForInput: boolean;
  childSessions?: ReactNode;
  currentSessionId: string;
  streamingPlan: ExecutionPlan | null;
  streamingStepIndex: number;
  streamingAgent: string;
  streamingStepDescription: string;
  streamingToolCalls: AiToolCall[];
  streamingResults: Map<string, unknown>;
  approvalsByCallId?: ReadonlyMap<string, ApprovalRequest>;
  shellInvocationsById?: ReadonlyMap<string, ShellInvocation>;
  renderPlatformOperation?: (id: string) => ReactNode;
  renderQuestion?: (id: string) => ReactNode;
  platformOperationIds?: string[];
  planConfirmationStatus?: 'awaiting' | 'confirmed' | 'rejected';
  reviewResult?: string;
  parallelProgress: Array<{ group: number; completed: number; total: number }>;
  planConfirmLoading?: boolean;
  onConfirmPlan: () => void;
  onRejectPlan: () => void;
  checkpointSteps: ReadonlySet<number>;
  onApproveCheckpoint: (stepIndex: number) => void;
  onRejectCheckpoint: (stepIndex: number) => void;
  checkpointLoading?: number | null;
}

export default function LiveReply({
  active, reply, waitingForInput, childSessions, currentSessionId, streamingPlan, streamingStepIndex,
  streamingAgent, streamingStepDescription, streamingToolCalls, streamingResults, approvalsByCallId, shellInvocationsById, planConfirmationStatus,
  reviewResult, parallelProgress, planConfirmLoading, onConfirmPlan, onRejectPlan, checkpointSteps,
  onApproveCheckpoint, onRejectCheckpoint, checkpointLoading, renderPlatformOperation, renderQuestion, platformOperationIds,
}: LiveReplyProps) {
  const { token } = theme.useToken();
  const { t } = useTranslation();
  const { content, segments, reasoningActive } = useSyncExternalStore(
    active ? reply.subscribe : subscribeIdle,
    active ? reply.getSnapshot : readEmptyReply,
    readEmptyReply,
  );
  const useSegments = segments.length > 0;
  const fallbackContent = !useSegments && content.trim() ? content : '';
  const modelReasoning = active && !waitingForInput && reasoningActive;
  const investigating = active && !waitingForInput && isOpsIncidentSession(currentSessionId);
  // CSS checks rendered Markdown output. Count only visible non-Markdown
  // progress here; a delegation marker itself has no row.
  const showWait = active && !modelReasoning && !investigating && !waitingForInput && !streamingPlan && !streamingAgent
    && parallelProgress.length === 0 && !reviewResult
    && !(useSegments ? segments.some(segment => segment.kind === 'facts' || segment.kind === 'tool' && segment.call.toolName !== 'delegateTask')
      : streamingToolCalls.length);

  return <>
    {active && (
      <div className="workspace-message workspace-message-body workspace-live-reply" aria-busy="true">
        <div className="workspace-message-label" style={{ color: token.colorTextTertiary }}>EasyShell</div>
        {streamingPlan && (streamingPlan.requiresConfirmation ? (
          <PlanCard plan={streamingPlan} currentStepIndex={streamingStepIndex} sessionId={currentSessionId} confirmationStatus={planConfirmationStatus} onConfirm={onConfirmPlan} onReject={onRejectPlan} confirmLoading={planConfirmLoading} checkpointSteps={checkpointSteps} onApproveCheckpoint={onApproveCheckpoint} onRejectCheckpoint={onRejectCheckpoint} checkpointLoading={checkpointLoading} />
        ) : <ExecutionPlanView plan={streamingPlan} currentStepIndex={streamingStepIndex} />)}
        <AgentStatusHeader agent={streamingAgent} stepDescription={maskChatSecrets(streamingStepDescription)} />
        {parallelProgress.length > 0 && <ParallelTaskPanel groups={parallelProgress} />}
        {reviewResult && <ReviewResultCard content={maskChatSecrets(reviewResult)} />}
        {useSegments
          ? <StreamingSegments live segments={segments} results={streamingResults} childSessions={childSessions} approvalsByCallId={approvalsByCallId}
              shellInvocationsById={shellInvocationsById} renderPlatformOperation={renderPlatformOperation} renderQuestion={renderQuestion} />
          : <>
            {streamingToolCalls.some(call => call.questionId) ? <StreamingSegments live
              segments={streamingToolCalls.map(call => ({ kind: 'tool', call }))}
              results={streamingResults} approvalsByCallId={approvalsByCallId}
              shellInvocationsById={shellInvocationsById} renderQuestion={renderQuestion} />
              : <StreamingToolGroup calls={streamingToolCalls} results={streamingResults} approvalsByCallId={approvalsByCallId}
                shellInvocationsById={shellInvocationsById} live />}
            {fallbackContent && <MarkdownContent content={maskChatSecrets(fallbackContent)} deferHighlight />}
          </>}
        {platformOperationIds?.filter(id => !segments.some(segment => segment.kind === 'platformOperation'
          && segment.operationId === id)).map(id => renderPlatformOperation?.(id))}
      </div>
    )}
    {/* Keep the live region mounted and outside aria-busy, adjacent for the CSS selector. */}
    <div role="status" aria-atomic="true" className="workspace-reply-status workspace-message-body">
      {(modelReasoning || investigating) && <div className="workspace-investigation-progress" style={{ color: token.colorTextSecondary }}>
        {modelReasoning ? t('workspace.modelReasoningRunning') : t('workspace.investigationRunning')}
      </div>}
      {showWait && (
        <div className="workspace-reply-wait" style={{ color: token.colorTextSecondary }}>
          <span>{t('ai.chat.thinking')}</span>
          <span className="typing-dots" aria-hidden="true"><span /><span /><span /></span>
        </div>
      )}
    </div>
  </>;
}
