import type { WorkspaceSessionStatus } from '../../../api/workspaceStatus';
import type { ChatRecoverySnapshot, ChatRunState, RunIssue } from './types';

const terminal = new Set(['COMPLETED', 'CANCELLED', 'FAILED', 'INTERRUPTED', 'WAITING_INPUT', 'UNKNOWN']);

export function settledRun(run: ChatRunState) {
  return run.finalized !== false && terminal.has(run.status);
}

export function verifiedRecovery(sessionId: string, data?: ChatRecoverySnapshot | null): data is ChatRecoverySnapshot {
  if (data?.sessionId !== sessionId || !Array.isArray(data.messages)) return false;
  const run = data.run;
  // Jackson can omit null run fields. Only an explicit no-run projection
  // (or the legacy null) is evidence; a partial response is not.
  if (run == null) return (data.responseSource === 'NONE' || (run === null && !data.responseSource))
    && (!data.runtimeStatus || data.runtimeStatus === 'IDLE' || data.runtimeStatus === 'UNKNOWN');
  return run.sessionId === sessionId && typeof run.runId === 'string' && !!run.runId.trim()
    && (terminal.has(run.status) || run.status === 'RUNNING' || run.status === 'STOPPING');
}

export function readStatus(error: unknown): number {
  const failure = error as { response?: { status?: unknown }; status?: unknown; code?: unknown };
  if (typeof failure?.response?.status === 'number') return failure.response.status;
  if (typeof failure?.status === 'number') return failure.status;
  return typeof failure?.code === 'number' ? failure.code : Number.NaN;
}

export function denied(status: number) {
  return status === 401 || status === 403;
}

interface LifecycleInput {
  sessionId: string | null;
  run?: ChatRunState;
  workspace?: WorkspaceSessionStatus;
  issue?: RunIssue;
  reading?: boolean;
  streaming: boolean;
  recovering?: boolean;
  stopPending?: boolean;
}

/** A history page is display data. Neither its availability nor a detached
 * reader can establish that execution ended. Descendants never own this turn. */
export function selectChatLifecycle(input: LifecycleInput) {
  const { sessionId, issue, streaming, recovering, reading, stopPending } = input;
  const run = input.run?.sessionId === sessionId ? input.run : undefined;
  const workspace = input.workspace?.sessionId === sessionId ? input.workspace : undefined;
  const settledRunId = run && settledRun(run) ? run.runId : undefined;
  const workspaceRunning = !!workspace && (!settledRunId || workspace.runId !== settledRunId)
    && (workspace.runStatus === 'RUNNING' || workspace.runStatus === 'STOPPING');
  // Aggregate activity may lock context changes, but never supplies a steer target.
  const sessionExecutionActive = !!workspace?.active && (!settledRunId || workspace.runId !== settledRunId
    || workspace.activeDescendantCount > 0 || !['RUNNING', 'STOPPING'].includes(workspace.runStatus));
  const active = streaming || workspaceRunning || (!!run && !settledRunId);
  const waiting = workspace?.runStatus === 'WAITING_INPUT' || workspace?.turnStatus === 'WAITING_QUESTION'
    || workspace?.turnStatus === 'WAITING_APPROVAL' || (run?.status === 'WAITING_INPUT' && !workspaceRunning);
  const execution = issue || reading ? 'unverified' : stopPending ? 'stopping' : waiting ? 'waiting'
    : active ? 'active' : 'idle';
  const transport = stopPending ? 'checking' : recovering || (active && !streaming) ? 'reconnecting'
    : streaming ? 'attached' : 'detached';
  const transcript = issue === 'denied' ? 'withdrawn' : reading ? 'loading' : 'readable';
  const expectedRunId = execution !== 'active' || run?.status === 'STOPPING' ? undefined
    : run?.status === 'RUNNING' ? run.runId
    : workspaceRunning && workspace?.runStatus === 'RUNNING' ? workspace.runId ?? undefined : undefined;
  const resumeStatus = run && !settledRunId && !workspaceRunning && !waiting
    ? { sessionId: run.sessionId, runId: run.runId, runStatus: run.status } : workspace;
  return { execution, transport, transcript, active, sessionExecutionActive, workspaceRunning, expectedRunId, resumeStatus, settledRunId };
}
