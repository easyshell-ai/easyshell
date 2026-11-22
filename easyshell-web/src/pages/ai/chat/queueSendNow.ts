import { sendChatQueueNow, type AiChatQueueItem } from '../../../api/ai';

export interface QueueSendNowDeps {
  /** Attach to the run the server started; this never sends a queue request. */
  notifyResumed: (detail: { sessionId: string; runId?: string }) => void;
  messageAfterRun: () => void;
  messageRejected: (reason: string) => void;
  messageFailed: () => void;
  refreshQueue: () => void | Promise<void>;
}

/**
 * MD-1 send-now: exactly one request. The server keeps a busy row PENDING and
 * decides whether to dispatch; the client never steers, completes or dispatches.
 */
export async function deliverQueueSendNow(item: AiChatQueueItem, deps: QueueSendNowDeps): Promise<void> {
  try {
    const response = await sendChatQueueNow(item.id);
    const result = response.data;
    if (result?.action === 'DISPATCHED') {
      deps.notifyResumed({
        sessionId: result.sessionId || item.sessionId,
        ...(result.runId ? { runId: result.runId } : {}),
      });
    } else if (result?.action === 'QUEUED_AFTER_RUN' || result?.action === 'QUEUED'
        || response.code === 202 || result?.action === 'STEER') {
      // MD-1 never converts to steer; keep the row and do not attach.
      deps.messageAfterRun();
    } else if (result?.action === 'REJECTED' || response.code === 409) {
      deps.messageRejected(result?.reason || response.message || '');
    } else {
      deps.messageRejected(response.message || '');
    }
    await deps.refreshQueue();
  } catch {
    deps.messageFailed();
    await deps.refreshQueue();
  }
}
