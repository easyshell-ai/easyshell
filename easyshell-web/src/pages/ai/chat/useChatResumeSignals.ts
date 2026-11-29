import { useEffect, useRef } from 'react';
import type { WorkspaceSessionStatus } from '../../../api/workspaceStatus';

interface ChatResumeSignalOptions {
  sessionId: string | null;
  isStreaming: boolean;
  hasPendingQueue: boolean;
  waitingForInput: boolean;
  workspaceStatus?: WorkspaceSessionStatus;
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
  sessionId, isStreaming, hasPendingQueue, waitingForInput, workspaceStatus,
}: ChatResumeSignalOptions) {
  const previousSession = useRef<string | null>(null);
  const wasStreaming = useRef(false);
  const streamingSession = useRef<string | null>(null);
  const lastRunId = useRef<string | null>(null);
  const attachedRunId = useRef<string | null>(null);
  const endedRunId = useRef<string | null>(null);

  useEffect(() => {
    if (previousSession.current === sessionId) return;
    previousSession.current = sessionId;
    wasStreaming.current = false;
    streamingSession.current = null;
    lastRunId.current = null;
    attachedRunId.current = null;
    endedRunId.current = null;
  }, [sessionId]);

  useEffect(() => {
    const endedRunAfterStream = wasStreaming.current && !isStreaming;
    if (endedRunAfterStream) {
      const afterRunId = lastRunId.current;
      if (afterRunId) attachedRunId.current = afterRunId;
      const key = sessionId && afterRunId ? `${sessionId}:${afterRunId}` : null;
      if (sessionId && hasPendingQueue && !waitingForInput && afterRunId
          && endedRunId.current !== key) {
        endedRunId.current = key;
        emitResume({ sessionId, afterRunId });
      }
      streamingSession.current = null;
    }
    if (isStreaming && sessionId) streamingSession.current = sessionId;
    wasStreaming.current = isStreaming;
  }, [isStreaming, sessionId, hasPendingQueue, waitingForInput]);

  useEffect(() => {
    if (!sessionId || !workspaceStatus?.runId) return;
    const running = workspaceStatus.runStatus === 'RUNNING' || workspaceStatus.runStatus === 'STOPPING';
    if (!running) return;
    lastRunId.current = workspaceStatus.runId;
    if (isStreaming) {
      streamingSession.current = sessionId;
      attachedRunId.current = workspaceStatus.runId;
      return;
    }
    if (streamingSession.current === sessionId) return;
    if (attachedRunId.current === workspaceStatus.runId) return;
    attachedRunId.current = workspaceStatus.runId;
    emitResume({ sessionId, runId: workspaceStatus.runId });
  }, [sessionId, isStreaming, workspaceStatus]);
}
