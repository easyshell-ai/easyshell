import { sendChatQueueNow, type AiChatQueueItem, type ChatQueueSendNowAction } from '../../../api/ai';
import type { AiChatRequest } from '../../../types';

/** Attach-only queue projection refresh after the server consumes a steer. */
export const CHAT_QUEUE_REFRESH_EVENT = 'easyshell:chat-queue-refresh';

export interface QueueSendNowDeps {
  /** Attach to the run the server started; this never sends a queue request. */
  notifyResumed: (detail: { sessionId: string; runId?: string }) => void;
  messageSteer: () => void;
  messageAfterRun: () => void;
  messageRejected: (reason: string) => void;
  messageFailed: () => void;
  refreshQueue: () => void | Promise<void>;
  /** Server decision for the optimistic row: retire it on rejection/failure, relabel otherwise. */
  onOutcome?: (action: ChatQueueSendNowAction | 'FAILED') => void;
}

export interface QueueSendNowGate {
  inFlight: { current: boolean };
  confirming: { current: boolean };
}

export interface QueueSendNowOptions {
  /** WAITING_INPUT or a pending question: cancelling it needs explicit consent. */
  requiresQuestionCancelConfirm?: boolean;
  cancelQuestion?: AiChatRequest['cancelQuestion'];
  confirmQuestionCancel?: () => Promise<boolean>;
  canDeliver?: () => boolean;
  isCurrent?: () => boolean;
  gate?: QueueSendNowGate;
}

/** Same predicate as useChatResumeSignals / the server's waiting-input gate. */
export function needsCancelQuestionConfirm(
  runStatus: string | null | undefined,
  pendingQuestions: number,
): boolean {
  return runStatus === 'WAITING_INPUT' || pendingQuestions > 0;
}

/**
 * Ask before cancelling a waiting question, then send at most once. The in-flight
 * flag is only held while the request runs; a cancelled confirmation releases the
 * separate confirming flag and never touches the in-flight flag.
 */
export async function requestQueueSendNow(
  item: AiChatQueueItem,
  deps: QueueSendNowDeps,
  options: QueueSendNowOptions = {},
): Promise<boolean> {
  const gate = options.gate;
  if (gate?.inFlight.current || gate?.confirming.current) return false;
  if (options.requiresQuestionCancelConfirm || options.cancelQuestion) {
    if (!options.cancelQuestion || !options.confirmQuestionCancel) return false;
    if (gate) gate.confirming.current = true;
    try {
      if (!(await options.confirmQuestionCancel())) return false;
    } finally {
      if (gate) gate.confirming.current = false;
    }
  }
  if (gate?.inFlight.current || options.isCurrent?.() === false || options.canDeliver?.() === false) return false;
  if (gate) gate.inFlight.current = true;
  try {
    await deliverQueueSendNow(item, deps, options.cancelQuestion, options.isCurrent);
    return true;
  } finally {
    if (gate) gate.inFlight.current = false;
  }
}

/**
 * MD-5 send-now: exactly one request. The server decides between steer, dispatch
 * and keeping the row queued; the client never steers, completes or dispatches.
 */
export async function deliverQueueSendNow(item: AiChatQueueItem, deps: QueueSendNowDeps,
  cancelQuestion?: AiChatRequest['cancelQuestion'], isCurrent?: () => boolean): Promise<void> {
  try {
    const response = cancelQuestion ? await sendChatQueueNow(item.id, cancelQuestion) : await sendChatQueueNow(item.id);
    if (isCurrent?.() === false) return;
    const result = response.data;
    if (result && (result.id !== item.id || (result.sessionId && result.sessionId !== item.sessionId))) throw new Error('Mismatched queue receipt');
    if (result?.action === 'STEER') {
      // The row stays in the queue panel until the server emits STEER_APPLIED.
      deps.onOutcome?.('STEER');
      deps.messageSteer();
    } else if (result?.action === 'DISPATCHED') {
      deps.onOutcome?.('DISPATCHED');
      deps.notifyResumed({
        sessionId: result.sessionId || item.sessionId,
        ...(result.runId ? { runId: result.runId } : {}),
      });
    } else if (result?.action === 'QUEUED_AFTER_RUN' || result?.action === 'QUEUED'
        || response.code === 202) {
      deps.onOutcome?.(result?.action === 'QUEUED' ? 'QUEUED' : 'QUEUED_AFTER_RUN');
      deps.messageAfterRun();
    } else if (result?.action === 'REJECTED' || response.code === 409) {
      deps.onOutcome?.('REJECTED');
      deps.messageRejected(result?.reason || response.message || '');
    } else {
      deps.onOutcome?.('REJECTED');
      deps.messageRejected(response.message || '');
    }
    await deps.refreshQueue();
  } catch {
    if (isCurrent?.() === false) return;
    deps.onOutcome?.('FAILED');
    deps.messageFailed();
    await deps.refreshQueue();
  }
}
