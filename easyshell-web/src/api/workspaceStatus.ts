import request from './request';
import type { ApiResponse } from '../types';

export type WorkspaceRunStatus = 'IDLE' | 'RUNNING' | 'STOPPING' | 'FAILED' | 'COMPLETED' | 'CANCELLED' | 'UNKNOWN' | 'INTERRUPTED' | 'WAITING_INPUT';

/** Execution facts only. User In work/closed requires its own persisted lifecycle. */
export interface WorkspaceSessionStatus {
  sessionId: string;
  parentSessionId: string | null;
  workspaceClusterId: number | null;
  runId: string | null;
  runStatus: WorkspaceRunStatus;
  finalized: boolean;
  /** Event watermark within runId, not a global monotonic revision. */
  statusVersion: number;
  active: boolean;
  activeDescendantCount: number;
  aggregateRunStatus: WorkspaceRunStatus;
  /** Epoch millis of the selected run; null when there is no persisted run. */
  startedAtEpochMs?: number | null;
  /** Authoritative turn when the server has one; runStatus is already projected from it. */
  turnId?: string | null;
  pendingAsk?: boolean;
  turnStatus?: 'RUNNING' | 'WAITING_APPROVAL' | 'WAITING_QUESTION' | 'RESUMING'
    | 'COMPLETED' | 'FAILED' | 'CANCELLED' | 'UNKNOWN' | null;
}

export interface WorkspaceStatusSnapshot {
  serverTime: string;
  sessions: WorkspaceSessionStatus[];
}

export function getWorkspaceStatus(signal?: AbortSignal): Promise<ApiResponse<WorkspaceStatusSnapshot>> {
  return request.get('/v1/ai/workspace/status', { signal });
}
