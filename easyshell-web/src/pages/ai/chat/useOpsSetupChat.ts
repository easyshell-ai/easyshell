import { useCallback, useEffect, useRef } from 'react';
import { getOpsConfigurationSession, isOpsConfigurationSession } from '../../../api/aiOps';
import { getSessionEpoch } from '../../../api/request';
import { useOpsResource } from '../../../hooks/useOpsResource';

interface ChatSetupView {
  currentSessionId: string | null;
  loadingMessages: boolean;
  isStreaming: boolean;
  streamingRunId?: string | null;
  reloadCurrentSessionHistory: (preserveTerminal?: boolean) => Promise<boolean>;
}

/** Configuration starts on the server. This hook only attaches the existing chat reader. */
export function useOpsSetupChat(routeSessionId: string | null, chat: ChatSetupView, epoch: number) {
  const selectedId = routeSessionId ?? chat.currentSessionId;
  const sessionId = isOpsConfigurationSession(selectedId) ? selectedId : null;
  const load = useCallback(() => {
    if (!sessionId || getSessionEpoch() !== epoch) throw new Error('Configuration session is no longer selected');
    return getOpsConfigurationSession(sessionId);
  }, [sessionId, epoch]);
  const { data, error, reload } = useOpsResource(load, 2000, !!sessionId);
  const context = data?.configuration.sessionId === sessionId ? data : undefined;
  const start = context?.configuration;
  const runId = start?.runId;
  const status = start?.status;
  const composerLocked = !!sessionId && (status !== 'COMPLETED' || !runId);
  const preparing = !!sessionId && !error && (!status || status === 'PENDING' || status === 'STARTING');
  const synchronized = useRef<string | null>(null);
  const { currentSessionId, loadingMessages, isStreaming, streamingRunId, reloadCurrentSessionHistory } = chat;

  useEffect(() => {
    if (!sessionId || currentSessionId !== sessionId || !runId || loadingMessages) return;
    const key = `${epoch}:${sessionId}:${runId}`;
    if (synchronized.current === key) return;
    if (isStreaming) {
      if (streamingRunId === runId) synchronized.current = key;
      return;
    }
    synchronized.current = key;
    void reloadCurrentSessionHistory(true).then(loaded => {
      if (!loaded && synchronized.current === key) synchronized.current = null;
    });
  }, [epoch, sessionId, currentSessionId, context, runId, loadingMessages, isStreaming, streamingRunId, reloadCurrentSessionHistory]);

  return { sessionId, context, status, composerLocked, preparing, error: !!sessionId && error, reload };
}
