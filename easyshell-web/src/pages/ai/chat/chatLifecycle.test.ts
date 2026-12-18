import { describe, expect, it } from 'vitest';
import type { WorkspaceSessionStatus } from '../../../api/workspaceStatus';
import { denied, readStatus, selectChatLifecycle, verifiedRecovery } from './chatLifecycle';

const sessionId = 'chat';
const run = { sessionId, runId: 'original', status: 'RUNNING' as const, finalized: false };
const workspace: WorkspaceSessionStatus = {
  sessionId, runId: run.runId, runStatus: 'RUNNING', active: true, finalized: false, statusVersion: 1,
  parentSessionId: null, workspaceClusterId: null, activeDescendantCount: 0, aggregateRunStatus: 'RUNNING',
};

describe('chat lifecycle authority', () => {
  it('never infers access withdrawal from the human-readable error', () => {
    expect(readStatus(new Error('HTTP 403'))).not.toBe(403);
    expect(readStatus({ response: { status: 403 }, message: 'HTTP 503' })).toBe(403);
    expect(readStatus({ status: 404, message: 'HTTP 403' })).toBe(404);
    expect(denied(readStatus({ status: 410, code: 403 }))).toBe(false);
    expect(denied(readStatus({ code: 401 }))).toBe(true);
    expect(denied(readStatus({ code: '403' }))).toBe(false);
  });

  it('distinguishes an outage from access withdrawal and from a reconnecting live reader', () => {
    const view = { sessionId, streaming: false };
    expect(selectChatLifecycle({ ...view, issue: 'unverified' })).toMatchObject({
      execution: 'unverified', transcript: 'readable', transport: 'detached', expectedRunId: undefined,
    });
    expect(selectChatLifecycle({ ...view, issue: 'denied', workspace })).toMatchObject({
      execution: 'unverified', transcript: 'withdrawn', expectedRunId: undefined,
    });
    expect(selectChatLifecycle({ ...view, run, streaming: true, recovering: true })).toMatchObject({
      execution: 'active', transcript: 'readable', transport: 'reconnecting', expectedRunId: 'original',
    });
  });

  it('requires own-run evidence and never treats a child or a stale same-run poll as a steer target', () => {
    const view = { sessionId, streaming: false };
    const descendant = { ...workspace, runStatus: 'IDLE' as const, runId: null, activeDescendantCount: 1 };
    expect(selectChatLifecycle({ ...view, workspace: descendant })).toMatchObject({ execution: 'idle', expectedRunId: undefined });
    expect(selectChatLifecycle({ ...view, workspace: { ...workspace, sessionId: 'child' } }).expectedRunId).toBeUndefined();
    const cancelled = { ...run, status: 'CANCELLED' as const, finalized: true };
    expect(selectChatLifecycle({ ...view, run: cancelled, workspace })).toMatchObject({ execution: 'idle', expectedRunId: undefined });
    expect(selectChatLifecycle({ ...view, run: cancelled, workspace: { ...workspace, runId: 'next' } })).toMatchObject({
      execution: 'active', expectedRunId: 'next',
    });
    expect(selectChatLifecycle({ ...view, run: { ...cancelled, finalized: false } })).toMatchObject({
      execution: 'active', settledRunId: undefined, expectedRunId: undefined,
    });
  });

  it('does not turn a history-only or contradictory recovery response into idle evidence', () => {
    const data = { sessionId, recoveryScope: 'PERSISTENT' as const, run: null, messages: [], revision: 0, hasMoreMessages: false };
    expect(verifiedRecovery(sessionId, { ...data, runtimeStatus: 'RUNNING' })).toBe(false);
    expect(verifiedRecovery(sessionId, { ...data, sessionId: 'other' })).toBe(false);
    expect(verifiedRecovery(sessionId, { ...data, runtimeStatus: 'IDLE', responseSource: 'NONE' })).toBe(true);
  });
});
