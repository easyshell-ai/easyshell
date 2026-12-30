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

interface ResumeCursor {
  sessionId: string | null;
  streaming?: boolean;
  reader?: string;
  requestedRun?: string;
  requestedAfter?: string;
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
  const cursor = useRef<ResumeCursor>({ sessionId });
  const afterApproval = resolvedApprovalRunId === settledRunId ? settledRunId : undefined;
  const running = workspaceStatus?.sessionId === sessionId && workspaceStatus.runId !== settledRunId
    && (workspaceStatus.runStatus === 'RUNNING' || workspaceStatus.runStatus === 'STOPPING')
    ? workspaceStatus.runId ?? undefined : undefined;

  useEffect(() => {
    if (cursor.current.sessionId !== sessionId) cursor.current = { sessionId };
    if (!sessionId || disabled) return;
    // The local decision response can signal a successor before history catches up.
    const remember = (event: Event) => {
      const detail = (event as CustomEvent<ResumeDetail>).detail;
      if (detail?.sessionId !== sessionId) return;
      if (detail.afterRunId) cursor.current.requestedAfter = detail.afterRunId;
      if (detail.runId) cursor.current.requestedRun = detail.runId;
    };
    window.addEventListener('easyshell:chat-resumed', remember);
    return () => window.removeEventListener('easyshell:chat-resumed', remember);
  }, [sessionId, disabled]);

  useEffect(() => {
    // Stop detaches the reader before the server has finished. Defer both the
    // same-run and the next-run decision until status verification completes.
    const state = cursor.current;
    if (!sessionId || disabled) {
      state.requestedRun = undefined;
      return;
    }
    if (isStreaming) {
      state.reader = streamingRunId || (state.streaming && state.reader) || running;
      state.streaming = true;
      state.requestedRun = state.reader;
      return;
    }
    const ended = state.streaming ? state.reader : undefined;
    if (state.streaming) state.requestedRun = undefined;
    state.streaming = false;
    const queued = ended && ended !== running && hasPendingQueue && !waitingForInput ? ended : undefined;
    // A server decision can complete between polls. A known running successor and
    // the end of its predecessor describe a single recovery read.
    const afterRunId = afterApproval || queued;
    if (afterRunId && state.requestedAfter === afterRunId) return;
    if (running && running === state.requestedRun) return;
    if (afterRunId || running) emitResume({ sessionId, ...(afterRunId && { afterRunId }), ...(running && { runId: running }) });
  }, [isStreaming, sessionId, hasPendingQueue, waitingForInput, running, streamingRunId, disabled, afterApproval]);

  // The attach GET has a bounded budget. A later poll or foreground wake may
  // need to attach the same run again if no reader ever became active.
  useEffect(() => {
    if (disabled || !sessionId || isStreaming) return;
    if (!afterApproval && !running) return;
    const wake = () => {
      if (!document.hidden) emitResume(afterApproval ? { sessionId, afterRunId: afterApproval } : { sessionId, runId: running });
    };
    const timer = window.setInterval(wake, 20_000);
    window.addEventListener('online', wake);
    document.addEventListener('visibilitychange', wake);
    return () => {
      window.clearInterval(timer);
      window.removeEventListener('online', wake);
      document.removeEventListener('visibilitychange', wake);
    };
  }, [sessionId, isStreaming, running, disabled, afterApproval]);
}
