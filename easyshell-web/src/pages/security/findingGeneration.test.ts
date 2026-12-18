import { expect, it } from 'vitest';
import type { SecurityScriptGeneration } from '../../api/security';
import { applyGeneration, generationFailure, matchesVersion, type Generation } from './findingGeneration';

const current: Generation = { phase: 'RUNNING', sessionId: 's', runId: 'first', idempotencyKey: 'key' };
const version = { id: 12, findingId: 3, kind: 'VERIFY' as const, version: 4, sha256: 'a'.repeat(64) };
const completed: SecurityScriptGeneration = {
  sessionId: 's', runId: 'first', findingId: 3, kind: 'VERIFY', status: 'COMPLETED', receipt: version,
};

it('binds a lost response to the first attempt and keeps it across waits and unknown reads', () => {
  const lost = generationFailure({ ...current, phase: 'SUBMITTING', sessionId: null, runId: null }, new Error());
  expect(lost).toMatchObject({ phase: 'UNKNOWN', idempotencyKey: 'key' });
  const waiting = applyGeneration(lost, { ...completed, status: 'WAITING_INPUT' }, 3, 'VERIFY');
  expect(waiting).toEqual({ ...current, phase: 'WAITING_INPUT' });
  const uncertain = applyGeneration(waiting, { ...completed, sessionId: null, runId: null, status: 'UNKNOWN' }, 3, 'VERIFY');
  expect(uncertain).toEqual({ ...current, phase: 'UNKNOWN' });
  for (const state of [waiting, uncertain, current]) {
    for (const mismatch of [{ sessionId: 'other' }, { runId: 'next' }, { findingId: 4 }, { kind: 'REMEDIATE' as const }]) {
      expect(applyGeneration(state, { ...completed, ...mismatch }, 3, 'VERIFY')).toBe(state);
    }
  }
  const resumed = applyGeneration(uncertain, { ...completed, status: 'RUNNING' }, 3, 'VERIFY');
  expect(resumed).toEqual(current);
  const saved = applyGeneration(resumed, completed, 3, 'VERIFY');
  expect(matchesVersion(saved.receipt, [version])).toBe(true);
  expect(matchesVersion(saved.receipt, [])).toBe(false);
  for (const change of [{ id: 11 }, { version: 5 }, { sha256: 'b'.repeat(64) }, { findingId: 2 }, { kind: 'REMEDIATE' as const }]) {
    expect(matchesVersion(saved.receipt, [{ ...version, ...change }])).toBe(false);
  }
});

it('ignores every late outcome after completion, failure, cancellation or access denial', () => {
  for (const status of ['FAILED', 'CANCELLED', 'COMPLETED'] as const) {
    const terminal = applyGeneration(current, { ...completed, status }, 3, 'VERIFY');
    expect(terminal.phase).toBe(status);
    expect(terminal.receipt).toEqual(status === 'COMPLETED' ? version : undefined);
    expect(applyGeneration(terminal, completed, 3, 'VERIFY')).toBe(terminal);
    expect(generationFailure(terminal, new Error())).toBe(terminal);
  }
  for (const error of [{ code: 401 }, { code: 403 }, { errorCode: 'ACCESS_DENIED' },
    { response: { status: 403, data: { code: 200, data: completed } } }]) {
    const denied = generationFailure(current, error);
    expect(denied).toMatchObject({ phase: 'DENIED', sessionId: null, runId: null });
    expect(applyGeneration(denied, completed, 3, 'VERIFY')).toBe(denied);
  }
});

it('rejects malformed or foreign receipts and ignores presentation evidence', () => {
  const prose = { ...completed, receipt: null, content: JSON.stringify(version), presentationEvents: [version] };
  expect(applyGeneration(current, prose, 3, 'VERIFY').receipt).toBeUndefined();
  for (const change of [{ findingId: 1 }, { kind: 'REMEDIATE' as const }, { id: 0 }, { version: 1.5 },
    { id: Number.MAX_SAFE_INTEGER + 1 }, { sha256: 'x'.repeat(64) }, { sha256: 'a'.repeat(63) }]) {
    const receipt = { ...version, ...change };
    expect(applyGeneration(current, { ...completed, receipt }, 3, 'VERIFY').receipt).toBeUndefined();
  }
  for (const change of [{ runId: null }, { sessionId: null }, { sessionId: ' ' }]) {
    expect(applyGeneration(current, { ...completed, ...change }, 3, 'VERIFY').receipt).toBeUndefined();
  }
});
