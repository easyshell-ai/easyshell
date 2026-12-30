import type { TFunction } from 'i18next';
import type { RecoverableChatRun } from '../api/ai';
import type { AgentEvent, AiChatMessage, AiChatSession } from '../types';
import type { ChatRunSnapshot, ChatRunState, CompletedStreamResult } from '../pages/ai/chat/types';
import { scheduleChatPresentation } from './chatPresentationScheduler';
import { ChatProjection, initialProjection } from './chatProjection';

export type RecoveryLinks = {
  sessionId: string;
  epoch: number;
  opsSession?: AiChatSession['opsSession'];
  securityInvestigation?: boolean;
  findingGeneration?: boolean;
};

/** A partial stream restoration must not erase a binding learned from the session snapshot. */
export function mergeRecoveryLinks(previous: RecoveryLinks | undefined, next: RecoveryLinks | undefined) {
  if (!previous || !next || previous === next || previous.epoch !== next.epoch || previous.sessionId !== next.sessionId) {
    return next;
  }
  return { ...previous, ...next, opsSession: next.opsSession ?? previous.opsSession };
}

export function runStateOf({ sessionId, runId, status, finalized, errorCode }: ChatRunSnapshot): ChatRunState {
  return { sessionId, runId, status, finalized, errorCode };
}

/** The transport can synchronously emit a snapshot before returning its controller. */
export function createChatStream(sessionId: string, messages: AiChatMessage[], t: TFunction, recovered?: ChatRunSnapshot) {
  const state = initialProjection(sessionId, messages, new AbortController());
  if (recovered) {
    state.runId = recovered.runId;
    state.assistantMessageId = recovered.assistantMessageId;
    state.runState = runStateOf(recovered);
  }
  const projection = new ChatProjection(state, t);
  const listeners = new Map<(controlsChanged: boolean) => void, (() => void) | undefined>();
  let cancelFlush: (() => void) | undefined;
  let controlsChanged = false;

  function flush() {
    cancelFlush = undefined;
    const controls = controlsChanged;
    controlsChanged = false;
    listeners.forEach((_, listener) => listener(controls));
  }
  function notify(controls = true) {
    // A later token cannot erase a pending controls update in the same frame.
    controlsChanged ||= controls;
    if (cancelFlush) return;
    cancelFlush = scheduleChatPresentation(flush);
  }
  function publish(result: CompletedStreamResult) {
    cancelFlush?.();
    stream.result = result;
    state.isStreaming = false;
    controlsChanged = true;
    flush();
    listeners.clear();
    return result;
  }

  const stream = Object.assign(state, {
    links: undefined as RecoveryLinks | undefined,
    result: undefined as CompletedStreamResult | undefined,
    previousMessages: undefined as AiChatMessage[] | undefined,
    decidingOperations: new Set<string>(),
    stopping: false,
    subscribed: () => listeners.size > 0,
    subscribe(listener: (controlsChanged: boolean) => void, finalize?: () => void) {
      listeners.set(listener, finalize);
      return () => { listeners.delete(listener); };
    },
    disconnect() {
      cancelFlush?.();
      listeners.clear();
      state.controller?.abort();
    },
    withdraw() {
      publish({ sessionId: state.sessionId, messages: stream.previousMessages ?? state.messages, processDataMap: {} });
    },
    event(event: AgentEvent) {
      if (!projection.apply(event)) return false;
      notify(event.type !== 'CONTENT');
      return true;
    },
    restore(run: RecoverableChatRun) {
      projection.restore(run);
      notify();
    },
    reconnect(recovering: boolean) {
      if (!!state.recovering === recovering) return;
      state.recovering = recovering;
      notify();
    },
    bindIdentity(run: ChatRunSnapshot) {
      state.runId = run.runId;
      state.assistantMessageId = run.assistantMessageId;
    },
    // Session assignment must reach the current editor even if completion
    // cancels the next presentation frame.
    announceIdentity() { listeners.forEach((_, listener) => listener(true)); },
    acknowledgeApproval(taskId: string, decision: 'approved' | 'rejected') {
      projection.approvals.set(taskId, decision);
      state.pendingApprovals = state.pendingApprovals.map(a => a.taskId === taskId && a.status === 'pending'
        ? { ...a, status: decision, canConfirm: false, awaitingDetails: false } : a);
      notify();
    },
    acknowledgeOperation(operationId: string) {
      projection.platformOperations.add(operationId);
      state.pendingPlatformOperations = state.pendingPlatformOperations?.filter(item => item.operationId !== operationId) ?? [];
      notify();
    },
    finish(ending: 'complete' | 'interrupted' | 'stopped') {
      // Only one attached consumer refreshes the terminal history. Let the
      // synchronous publication and any navigation or deletion settle first.
      const finalize = ending === 'complete' && listeners.values().next().value;
      const result = publish(projection.finish(ending));
      if (finalize) queueMicrotask(finalize);
      return result;
    },
    unavailable(issue: 'denied' | 'temporary') {
      state.runIssue = issue;
      publish({ sessionId: state.sessionId, messages: issue === 'denied' ? [] : state.messages, processDataMap: {} });
    },
  });
  return stream;
}

export type ChatStream = ReturnType<typeof createChatStream>;
