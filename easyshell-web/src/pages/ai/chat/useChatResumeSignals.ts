import { useEffect, useRef } from 'react';
import type { WorkspaceSessionStatus } from '../../../api/workspaceStatus';

interface ChatResumeSignalOptions {
  sessionId: string | null;
  isStreaming: boolean;
  hasPendingQueue: boolean;
  waitingForInput: boolean;
  streamingRunId?: string;
  settledRunId?: string;
  resolvedApprovalRunId?: string;
  disabled?: boolean;
  workspaceStatus?: Pick<WorkspaceSessionStatus, 'sessionId' | 'runId' | 'runStatus'>;
}

interface ResumeDetail {
  sessionId: string;
  runId?: string;
  afterRunId?: string;
}

function emitResume(detail: ResumeDetail) {
  window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', { detail }));
}

/**
 * MD-1 attach-only signals for the server-owned queue:
 * - a new RUNNING run that the page is not streaming gets attached by runId;
 * - when a streamed answer ends, a non-WAITING_INPUT run with PENDING queue items
 *   emits one afterRunId signal so the page can attach to the next run.
 *
 * This hook never sends a queue request. It only lets useAiChat recover/attach.
 */
export function useChatResumeSignals({
  sessionId, isStreaming, hasPendingQueue, waitingForInput, workspaceStatus, streamingRunId, settledRunId,
  resolvedApprovalRunId, disabled,
}: ChatResumeSignalOptions) {
  const previousSession = useRef<string | null>(null);
  const wasStreaming = useRef(false);
  const lastRunId = useRef<string | null>(null);
  const attachedRunId = useRef<string | null>(null);
  const endedRunId = useRef<string | null>(null);

  useEffect(() => {
    if (previousSession.current === sessionId) return;
    previousSession.current = sessionId;
    wasStreaming.current = false;
    lastRunId.current = null;
    attachedRunId.current = null;
    endedRunId.current = null;
  }, [sessionId]);

  useEffect(() => {
    // Stop detaches the reader before the server has finished. Defer both the
    // same-run and the next-run decision until status verification completes.
    if (disabled) {
      attachedRunId.current = null;
      return;
    }
    const endedRunAfterStream = wasStreaming.current && !isStreaming;
    if (endedRunAfterStream) {
      const afterRunId = lastRunId.current;
      attachedRunId.current = null;
      const disconnected = workspaceStatus?.runId === afterRunId && afterRunId !== settledRunId
        && (workspaceStatus?.runStatus === 'RUNNING' || workspaceStatus?.runStatus === 'STOPPING');
      const key = sessionId && afterRunId ? `${sessionId}:${afterRunId}` : null;
      if (!disconnected && sessionId && hasPendingQueue && !waitingForInput && afterRunId
          && endedRunId.current !== key) {
        endedRunId.current = key;
        emitResume({ sessionId, afterRunId });
      }
    }
    if (isStreaming && streamingRunId) lastRunId.current = streamingRunId;
    wasStreaming.current = isStreaming;
  }, [isStreaming, sessionId, hasPendingQueue, waitingForInput, workspaceStatus, streamingRunId, settledRunId, disabled]);

  // A server-approved continuation may start and finish entirely between workspace polls.
  // Ask recovery for a successor, never replay the submission or decide the task here.
  const afterApproval = resolvedApprovalRunId && settledRunId === resolvedApprovalRunId ? settledRunId : undefined;
  useEffect(() => {
    if (disabled || !sessionId || !afterApproval || isStreaming) return;
    const key = `${sessionId}:${afterApproval}`;
    if (endedRunId.current === key) return;
    endedRunId.current = key;
    emitResume({ sessionId, afterRunId: afterApproval });
  }, [afterApproval, disabled, isStreaming, sessionId]);

  useEffect(() => {
    if (disabled || afterApproval || !sessionId || !workspaceStatus?.runId || workspaceStatus.sessionId !== sessionId) return;
    const running = workspaceStatus.runStatus === 'RUNNING' || workspaceStatus.runStatus === 'STOPPING';
    if (!running || settledRunId === workspaceStatus.runId) return;
    if (isStreaming) {
      lastRunId.current = streamingRunId || workspaceStatus.runId;
      attachedRunId.current = lastRunId.current;
      return;
    }
    lastRunId.current = workspaceStatus.runId;
    if (attachedRunId.current === workspaceStatus.runId) return;
    attachedRunId.current = workspaceStatus.runId;
    emitResume({ sessionId, runId: workspaceStatus.runId });
  }, [sessionId, isStreaming, workspaceStatus, streamingRunId, settledRunId, disabled, afterApproval]);

  // The attach GET has a bounded budget. A later poll or foreground wake may
  // need to attach the same run again if no reader ever became active.
  useEffect(() => {
    if (disabled || !sessionId || isStreaming) return;
    const runId = workspaceStatus?.sessionId === sessionId && workspaceStatus.runId !== settledRunId
      && ['RUNNING', 'STOPPING'].includes(workspaceStatus.runStatus) ? workspaceStatus.runId ?? undefined : undefined;
    if (!afterApproval && !runId) return;
    const wake = () => {
      if (!document.hidden) emitResume(afterApproval ? { sessionId, afterRunId: afterApproval } : { sessionId, runId });
    };
    const timer = window.setInterval(wake, 20_000);
    window.addEventListener('online', wake);
    document.addEventListener('visibilitychange', wake);
    return () => {
      window.clearInterval(timer);
      window.removeEventListener('online', wake);
      document.removeEventListener('visibilitychange', wake);
    };
  }, [sessionId, isStreaming, workspaceStatus?.sessionId, workspaceStatus?.runId, workspaceStatus?.runStatus, settledRunId, disabled, afterApproval]);
}
