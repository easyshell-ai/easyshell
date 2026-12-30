import type { TFunction } from 'i18next';
import type { RecoverableChatRun } from '../api/ai';
import type { AgentEvent, AiChatMessage, AiToolCall } from '../types';
import type { ActiveStreamState, ApprovalRequest, ChatRunSnapshot, CompletedStreamResult, ProcessData } from '../pages/ai/chat/types';
import { platformOperationReader } from '../pages/ai/chat/notificationReview';
import { findTerminalAssistant } from '../pages/ai/chat/terminalReply';
import { CHAT_QUEUE_REFRESH_EVENT } from '../pages/ai/chat/queueSendNow';
import { CHAT_SNAPSHOT_REFRESH_EVENT } from './useChatSnapshot';
import { appendSteerApplied, applySteerAdmitted } from '../pages/ai/chat/steerTimeline';
import { parseChatTimestamp } from '../pages/ai/chat/timeline';
import { parseWorkflowDraftResult, uniqueWorkflowDraftResults } from '../pages/ai/chat/workflowToolResult';
import { matchingToolOutcome } from '../pages/ai/chat/toolOutcome';
import { THINKING_MARKERS } from '../pages/ai/chat/thinkingMarkers';
import { maskChatSecrets } from '../utils/chatDisplay';
import { isShellTool } from '../pages/ai/chat/shellInvocations';

function hasPersistedRunMessage(stream: ActiveStreamState) {
  return (stream.persistedAssistantId != null && stream.persistedAssistantId === stream.assistantMessageId)
    || !!findTerminalAssistant(stream.messages, stream.sessionId, stream.assistantMessageId);
}
function eventBelongsToSession(event: AgentEvent, sessionId: string) {
  return event.type === 'SESSION' || !event.sessionId || event.sessionId === sessionId;
}

function replyText(event: AgentEvent) {
  return event.type === 'CONTENT' || event.type === 'PLAN_SUMMARY' ? event.content || '' : '';
}

function canReplaySnapshot(run: ChatRunSnapshot) {
  if (run.contentTruncated || run.oldestSequence !== 1 || !Array.isArray(run.events)
    || run.events.length !== run.latestSequence) return false;
  let content = '';
  for (const [index, item] of run.events.entries()) {
    if (item?.sequence !== index + 1 || !item.event) return false;
    if (eventBelongsToSession(item.event, run.sessionId)) {
      if (item.event.type === 'STEER_ADMITTED') content = '';
      else content += replyText(item.event);
    }
  }
  return content === run.content;
}

function projectedSegments({ segments }: ActiveStreamState): AiChatMessage['segments'] {
  if (!segments.some(s => s.kind === 'tool' || s.kind === 'facts')) return undefined;
  return segments.filter(s => s.kind !== 'platformOperation').map(segment => {
    if (segment.kind !== 'tool') return segment;
    const { call, approvalTaskId } = segment;
    return {
      kind: 'tool', toolCallId: call.toolCallId, toolName: call.toolName,
      toolArgs: call.toolArgs, toolResult: call.toolResult,
      toolOutcome: call.toolOutcome,
      questionId: call.questionId, partStatus: call.partStatus, approvalTaskId,
    };
  });
}

/**
 * Optimistic client timestamps must never sort before already-loaded server rows.
 * Persisted LocalDateTime strings carry no timezone offset, so a server in a
 * different timezone (e.g. +09:00 vs browser +08:00) can parse ahead of UTC now.
 */
export function nextOptimisticCreatedAt(existing: ReadonlyArray<{ createdAt?: string | null }>): string {
  let latest = Date.now();
  for (const item of existing) {
    const parsed = parseChatTimestamp(item.createdAt);
    if (Number.isFinite(parsed) && parsed >= latest) {
      latest = parsed + 1;
    }
  }
  return new Date(latest).toISOString();
}

function upsertPendingApproval(
  existing: ApprovalRequest[],
  incoming: ApprovalRequest,
): ApprovalRequest[] {
  const index = existing.findIndex(item => item.taskId === incoming.taskId);
  if (index < 0) return [...existing, incoming];
  const current = existing[index];
  const status = current.status !== 'pending' ? current.status : incoming.status;
  const merged: ApprovalRequest = {
    ...current,
    ...incoming,
    description: incoming.awaitingDetails && !current.awaitingDetails && current.description
      ? current.description
      : incoming.description || current.description,
    status,
    canConfirm: status === 'pending'
      ? (incoming.canConfirm ?? current.canConfirm)
      : false,
    createdAt: current.createdAt ?? incoming.createdAt,
    sessionId: incoming.sessionId ?? current.sessionId,
    runId: incoming.runId ?? current.runId,
    toolCallId: incoming.toolCallId ?? current.toolCallId,
    awaitingDetails: status === 'pending'
      ? (current.awaitingDetails === false ? false : incoming.awaitingDetails)
      : false,
  };
  if (
    merged.description === current.description
    && merged.status === current.status
    && merged.canConfirm === current.canConfirm
    && merged.sessionId === current.sessionId
    && merged.runId === current.runId
    && merged.toolCallId === current.toolCallId
    && merged.awaitingDetails === current.awaitingDetails
  ) {
    return existing;
  }
  const next = [...existing];
  next[index] = merged;
  return next;
}

function thinkingLine(event: AgentEvent, t: TFunction): string | undefined {
  const content = event.content || '';
  switch (event.type) {
    case 'THINKING': return event.agent === 'system' ? undefined : content;
    case 'ITERATION_START': return `--- ${t('ai.chat.iteration', { current: event.iteration ?? '?', max: event.maxIterations ?? '?' })} ---`;
    case 'REFLECTION': return `${THINKING_MARKERS.reflection} ${t('ai.chat.reflection')} ${content}`;
    case 'SUBTASK_STARTED': return `${THINKING_MARKERS.subtaskStarted} ${t('ai.chat.subtask_started', {
      agent: event.metadata?.agentName || event.agent || '', description: content,
    })}`;
    case 'SUBTASK_COMPLETED': return `${THINKING_MARKERS.subtaskCompleted} ${t('ai.chat.subtask_completed')} ${content}`;
    case 'SUBTASK_PROGRESS': return `${THINKING_MARKERS.subtaskProgress} ${t('ai.chat.subtask_progress')} ${content}`;
    case 'PLAN_CONFIRMED': return `${THINKING_MARKERS.planConfirmed} ${t('ai.chat.plan_confirmed')}`;
    case 'PLAN_REJECTED': return `${THINKING_MARKERS.planRejected} ${t('ai.chat.plan_rejected')}`;
    case 'STEP_RETRY': return `${THINKING_MARKERS.stepRetry} ${t('ai.chat.step_retry')} ${event.stepIndex ?? '?'}: ${content}`;
    case 'REVIEW_START':
    case 'REVIEW_COMPLETE': {
      const marker = event.type === 'REVIEW_START' ? THINKING_MARKERS.reviewStart : THINKING_MARKERS.reviewComplete;
      const text = typeof event.content === 'string' ? maskChatSecrets(event.content) : '';
      return text ? `${marker} ${text}` : marker;
    }
    case 'PARALLEL_START': return `${THINKING_MARKERS.parallelStart} ${t('ai.chat.parallel_start')} ${event.parallelGroup ?? 0}: ${event.totalTasks ?? 0}`;
    case 'PARALLEL_COMPLETE': return `${THINKING_MARKERS.parallelComplete} ${t('ai.chat.parallel_complete')} ${event.parallelGroup ?? 0}`;
    case 'MEMORY_RETRIEVED': return `[${t('ai.chat.memory_retrieved')}] ${content}`;
    case 'SOP_MATCHED': return `[${t('ai.chat.sop_matched')}] ${content}`;
    case 'SOP_APPLIED': return `[${t('ai.chat.sop_applied')}] SOP #${content}`;
    case 'TASK_CLASSIFIED': return `[${t('ai.chat.task_classified')}] ${content}`;
    case 'STEP_CHECKPOINT': return `[${t('ai.chat.step_checkpoint')}] Step ${event.stepIndex}: ${event.stepDescription || ''}`;
    case 'STEP_CONDITION_EVAL': return `[${t('ai.chat.step_condition_eval')}] Step ${event.stepIndex}: ${content} → ${event.metadata?.result === 'true' ? '✓' : '✗'}`;
    case 'VARIABLE_SET': return `[${t('ai.chat.variable_set')}] ${event.metadata?.varName || ''} = ${content}`;
  }
}

function emptyProjection() {
  return {
    content: '', segments: [], reasoningActive: undefined, actualModel: undefined,
    plan: null, thinkingLog: [], toolCalls: [], pendingApprovals: [], pendingPlatformOperations: [],
    agent: '', stepDescription: '', stepIndex: -1, parallelProgress: [],
  };
}

export function initialProjection(sessionId: string, messages: AiChatMessage[], controller: AbortController): ActiveStreamState {
  return { ...emptyProjection(), sessionId, messages, controller, isStreaming: true };
}

// Update both tool surfaces with the same identity check, even across a snapshot rebuild.
function patchTools(stream: ActiveStreamState, matches: (call: AiToolCall) => boolean, patch: Partial<AiToolCall>) {
  stream.toolCalls = stream.toolCalls.map(call => matches(call) ? { ...call, ...patch } : call);
  stream.segments = stream.segments.map(segment => segment.kind === 'tool' && matches(segment.call)
    ? { ...segment, call: { ...segment.call, ...patch } } : segment);
}

/** Run-local evidence survives presentation resets, but never crosses a run boundary. */
export class ChatProjection {
  readonly approvals = new Map<string, 'approved' | 'rejected'>();
  readonly platformOperations = new Set<string>();
  private readonly readOperation = platformOperationReader();
  // Legacy aliases can correlate display text, but cannot establish invocation identity.
  private readonly outcomeCalls = new Map<string, string | null>();
  private readonly stream: ActiveStreamState;
  private readonly t: TFunction;

  constructor(stream: ActiveStreamState, t: TFunction) {
    this.stream = stream;
    this.t = t;
  }

  private recordOutcome(event: AgentEvent) {
    const { stream, outcomeCalls } = this;
    if (!event.callId || !event.toolName || outcomeCalls.get(event.callId) !== event.toolName) return;
    const outcome = matchingToolOutcome(event.toolOutcome, event.callId, event.toolName);
    const verifiedWait = outcome?.status === 'WAITING' && outcome.code === event.waitKind
      && (event.waitKind === 'QUESTION' || event.waitKind === 'RISK_CONFIRMATION')
      && typeof event.waitRef === 'string' && event.waitRef.trim().length > 0;
    if (outcome && (event.type === 'TOOL_RESULT' || verifiedWait)) {
      const matches = (call: AiToolCall) => call.toolCallId === outcome.invocationId && call.toolName === outcome.toolName;
      patchTools(stream, matches, { toolOutcome: outcome });
      if (event.type === 'TOOL_RESULT') outcomeCalls.set(event.callId, null);
    }
  }

  private recordTool(event: AgentEvent) {
    const { stream, outcomeCalls } = this;
    const toolCallId = event.callId ?? event.toolCallId ?? event.metadata?.callId;
    if (event.type === 'TOOL_CALL') {
      if (toolCallId && isShellTool(event.toolName)
          && stream.toolCalls.some(call => call.toolCallId === toolCallId)) return;
      if (toolCallId) outcomeCalls.set(toolCallId,
        event.callId && !outcomeCalls.has(toolCallId) ? event.toolName ?? null : null);
      const newCall: AiToolCall = { toolCallId, toolName: event.toolName || '', toolArgs: event.toolArgs || '' };
      stream.toolCalls = [...stream.toolCalls, newCall];
      stream.segments = [...stream.segments, { kind: 'tool', call: newCall }];
      return;
    }
    this.recordOutcome(event);
    if (!toolCallId && isShellTool(event.toolName)) return;
    const matches = (call: AiToolCall) => {
      if (!toolCallId && isShellTool(call.toolName)) return false;
      return toolCallId !== undefined ? call.toolCallId === toolCallId && (!event.toolName || call.toolName === event.toolName)
        : call.toolCallId === undefined && call.toolName === event.toolName;
    };
    const trusted = parseWorkflowDraftResult(event.workflowDraftResult);
    if (trusted && event.callId === trusted.callId && event.toolName === trusted.toolName) {
      const match = stream.toolCalls.findIndex(tc => tc.toolCallId === event.callId && tc.toolName === trusted.toolName);
      if (match >= 0 && !stream.toolCalls.some(tc => tc.workflowDraftResult?.callId === trusted.callId)) {
        stream.toolCalls = stream.toolCalls.map((tc, i) => i === match ? { ...tc, workflowDraftResult: trusted } : tc);
      }
    }
    const ridx = [...stream.toolCalls].reverse().findIndex(tc =>
      tc.toolResult === undefined && matches(tc)
    );
    if (ridx >= 0) {
      const realIdx = stream.toolCalls.length - 1 - ridx;
      stream.toolCalls = stream.toolCalls.map((tc, i) => i === realIdx ? { ...tc, toolResult: event.toolResult } : tc);
    }
    let segmentChanged = false;
    const segments = stream.segments.map(segment => {
      if (segment.kind !== 'tool') return segment;
      const match = matches(segment.call) && (toolCallId !== undefined || segment.call.toolResult === undefined);
      if (!match || segment.call.toolResult === event.toolResult) return segment;
      segmentChanged = true;
      return { ...segment, call: { ...segment.call, toolResult: event.toolResult } };
    });
    if (segmentChanged) stream.segments = segments;
  }

  private recordApproval(event: AgentEvent, taskId: string, live: boolean) {
    const { stream } = this;
    const awaitingDetails = event.type === 'AWAITING_INPUT';
    const data = awaitingDetails ? undefined : event.approvalData;
    const decision = this.approvals.get(taskId);
    const approval: ApprovalRequest = {
      taskId, awaitingDetails: !decision && awaitingDetails,
      description: (data?.description as string) || event.content || this.t('chat.needConfirmation'),
      status: decision ?? 'pending',
      createdAt: nextOptimisticCreatedAt(stream.messages),
      sessionId: stream.sessionId, runId: stream.runId ?? null,
      toolCallId: event.callId || event.toolCallId || (typeof data?.toolCallId === 'string' ? data.toolCallId : null),
      ...(decision || awaitingDetails ? { canConfirm: false } : {}),
    };
    stream.pendingApprovals = upsertPendingApproval(stream.pendingApprovals, approval);
    if (live && awaitingDetails && !decision) window.dispatchEvent(new CustomEvent(CHAT_SNAPSHOT_REFRESH_EVENT, {
      detail: {
        sessionId: stream.sessionId,
        optimisticApproval: { id: taskId, name: approval.description, approvalStatus: 'pending', sessionId: stream.sessionId,
          createdAt: approval.createdAt ?? undefined, canConfirm: false },
      },
    }));
  }

  private recordWait(event: AgentEvent, live: boolean) {
    this.recordOutcome(event);
    if (typeof event.waitRef !== 'string' || !event.waitRef) return;
    if (event.waitKind === 'RISK_CONFIRMATION') this.recordApproval(event, event.waitRef, live);
    else if (event.waitKind === 'QUESTION' || event.waitKind === 'REPEATED_CALL') {
      const callId = event.callId ?? event.toolCallId;
      if (callId) patchTools(this.stream, call => call.toolCallId === callId, { questionId: event.waitRef });
      if (live) window.dispatchEvent(new CustomEvent(CHAT_SNAPSHOT_REFRESH_EVENT, { detail: { sessionId: this.stream.sessionId } }));
    }
  }

  private recordSteer(event: AgentEvent, source: 'live' | 'replay' | 'compact') {
    const { stream } = this;
    const { messages, sessionId } = stream;
    const createdAt = nextOptimisticCreatedAt(messages);
    const admitted = event.type === 'STEER_ADMITTED';
    const next = admitted ? applySteerAdmitted(messages, event, sessionId, createdAt, stream.actualModel)
      : appendSteerApplied(messages, event, sessionId, createdAt);
    if (next.inserted) stream.messages = next.messages;
    // Compact presentation is already scoped to the tail after the sealed reply.
    if (admitted && source !== 'compact' && !hasPersistedRunMessage(stream)) {
      stream.content = '';
      stream.segments = [];
      stream.toolCalls = [];
      this.outcomeCalls.clear();
    }
    if (source === 'live') window.dispatchEvent(new CustomEvent(CHAT_QUEUE_REFRESH_EVENT, { detail: { sessionId } }));
  }

  apply(event: AgentEvent, source: 'live' | 'replay' | 'compact' = 'live') {
    const { stream } = this;
    if (!eventBelongsToSession(event, stream.sessionId)) return false;
    if (event.type === 'STEER_ADMITTED' || event.type === 'STEER_APPLIED') {
      this.recordSteer(event, source);
      return true;
    }
    // The persisted assistant owns the presentation while the server finalizes.
    if (hasPersistedRunMessage(stream)) return false;
    const value = source === 'compact' ? '' : replyText(event);
    if (value) {
      stream.content += value;
      const { segments } = stream;
      const last = segments[segments.length - 1];
      stream.segments = last?.kind === 'text'
        ? [...segments.slice(0, -1), { kind: 'text', text: last.text + value }]
        : [...segments, { kind: 'text', text: value }];
    }
    switch (event.type) {
      case 'PLAN':
      case 'PLAN_AWAIT_CONFIRMATION':
      case 'PLAN_SUMMARY':
        if (event.plan) stream.plan = event.plan;
        break;
      case 'FACTS':
        if (event.facts) stream.segments = [...stream.segments, { kind: 'facts', facts: event.facts }];
        break;
      case 'STEP_START':
        if (event.stepIndex !== undefined) {
          stream.stepIndex = event.stepIndex;
          stream.agent = event.agent || '';
          stream.stepDescription = event.stepDescription || '';
        }
        break;
      case 'STEP_COMPLETE':
        stream.agent = stream.stepDescription = '';
        break;
      case 'MODEL_REASONING':
        stream.reasoningActive = event.reasoningActive === true;
        break;
      case 'MODEL_USED':
        if (event.sessionId && event.sessionId === stream.sessionId && typeof event.actualModel === 'string') {
          stream.actualModel = event.actualModel;
        }
        break;
      case 'TOOL_CALL':
      case 'TOOL_RESULT': this.recordTool(event); break;
      case 'AWAITING_INPUT': this.recordWait(event, source === 'live'); break;
      case 'APPROVAL':
        if (typeof event.approvalData?.taskId === 'string') this.recordApproval(event, event.approvalData.taskId, source === 'live');
        break;
      case 'PLATFORM_OPERATION_CONFIRMATION': {
        const data = this.readOperation(event.platformOperationData);
        if (data && !this.platformOperations.has(data.operationId)) {
          if (!stream.segments.some(segment => segment.kind === 'platformOperation' && segment.operationId === data.operationId)) {
            stream.segments = [...stream.segments, { kind: 'platformOperation', operationId: data.operationId }];
          }
          stream.pendingPlatformOperations = [...(stream.pendingPlatformOperations ?? [])
            .filter(item => item.operationId !== data.operationId), data];
        }
        break;
      }
      case 'PARALLEL_START':
        stream.parallelProgress = [...(stream.parallelProgress ?? []), { group: event.parallelGroup ?? 0, completed: 0, total: event.totalTasks ?? 0 }];
        break;
      case 'PARALLEL_PROGRESS':
      case 'PARALLEL_COMPLETE':
        stream.parallelProgress = stream.parallelProgress?.map(p => p.group !== (event.parallelGroup ?? 0) ? p
          : event.type === 'PARALLEL_COMPLETE' ? { ...p, completed: p.total }
          : { ...p, completed: event.completedTasks ?? 0, total: event.totalTasks ?? 0 });
        break;
    }
    const line = thinkingLine(event, this.t);
    if (line !== undefined) stream.thinkingLog = [...stream.thinkingLog, line];
    return true;
  }

  restore(run: RecoverableChatRun) {
    const { stream } = this;
    Object.assign(stream, emptyProjection());
    this.outcomeCalls.clear();
    if (hasPersistedRunMessage(stream)) return;
    if (canReplaySnapshot(run)) {
      for (const { event } of run.events) this.apply(event, 'replay');
      return;
    }
    stream.content = run.content;
    const presentation = run.presentationEvents ?? [];
    let cursor = 0;
    const appendTextThrough = (end: number) => {
      if (end > cursor) stream.segments = [...stream.segments,
        { kind: 'text', text: run.content.slice(cursor, end) }];
      cursor = end;
    };
    const ordered = presentation.some(event => Number.isInteger(event.replyTextOffset));
    if (!ordered) appendTextThrough(run.content.length);
    for (const event of presentation) {
      const offset = event.replyTextOffset;
      if (eventBelongsToSession(event, run.sessionId) && offset != null && Number.isInteger(offset)
        && offset >= cursor && offset <= run.content.length) appendTextThrough(offset);
      this.apply(event, 'compact');
    }
    appendTextThrough(run.content.length);
  }

  finish(ending: 'complete' | 'interrupted' | 'stopped'): CompletedStreamResult {
    const { stream } = this;
    const stopped = ending === 'stopped';
    if (stopped) patchTools(stream, call => call.toolResult === undefined && call.partStatus !== 'COMPLETED'
      && call.partStatus !== 'FAILED', { partStatus: 'CANCELLED' });
    const { sessionId, runId, runState, assistantMessageId, messages, actualModel, content, plan, thinkingLog, toolCalls } = stream;
    const segments = stopped ? undefined : projectedSegments(stream);
    const toolResults = uniqueWorkflowDraftResults(toolCalls.map(call => call.workflowDraftResult));
    const processDataMap: Record<number, ProcessData> = {};
    const id = Date.now() + 1;
    if (plan || thinkingLog.length || toolCalls.length) {
      processDataMap[id] = { plan, thinkingLog: [...thinkingLog], toolCalls: [...toolCalls], toolResults };
    }
    const hasBody = stopped || content || segments || toolResults.length || (ending === 'interrupted' && toolCalls.length);
    const local: AiChatMessage | undefined = !hasPersistedRunMessage(stream) && hasBody ? {
      id, sessionId, role: 'assistant', actualModel, toolResults, ...(segments ? { segments } : {}),
      content: stopped ? `${content}\n\n*[${this.t('chat.stopped')}]*` : content,
      createdAt: nextOptimisticCreatedAt(messages),
    } : undefined;
    return {
      sessionId, runState, messages: local ? [...messages, local] : [...messages], processDataMap,
      terminalReply: { sessionId, runId, assistantMessageId, message: local ?? findTerminalAssistant(messages, sessionId, assistantMessageId) },
    };
  }
}
