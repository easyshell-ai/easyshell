import { useCallback, useEffect, useRef, useState } from 'react';
import {
  getSecurityScriptGeneration, startSecurityScriptGeneration,
  type SecurityScriptGeneration, type SecurityScriptKind, type SecurityScriptReceipt,
} from '../../api/security';
import { newIdempotencyKey } from '../../utils/idempotencyKey';

export interface Generation {
  phase: 'IDLE' | 'SUBMITTING' | 'DENIED' | SecurityScriptGeneration['status'];
  sessionId: string | null;
  runId: string | null;
  idempotencyKey: string | null;
  receipt?: SecurityScriptReceipt;
}

const idle: Generation = { phase: 'IDLE', sessionId: null, runId: null, idempotencyKey: null };

function pending({ phase }: Generation) {
  return phase === 'SUBMITTING' || phase === 'RUNNING' || phase === 'WAITING_INPUT' || phase === 'UNKNOWN';
}

export function matchesVersion(receipt: SecurityScriptReceipt | undefined, versions: readonly SecurityScriptReceipt[]) {
  return !!receipt && versions.some(version => version.id === receipt.id && version.findingId === receipt.findingId
    && version.kind === receipt.kind && version.version === receipt.version && version.sha256 === receipt.sha256);
}

function validId(value: unknown): value is string {
  return typeof value === 'string' && value.length > 0 && value.trim() === value;
}

export function applyGeneration(current: Generation, result: SecurityScriptGeneration, findingId: number,
                                kind: SecurityScriptKind): Generation {
  if (!pending(current)) return current;
  const { status, sessionId, runId, receipt } = result;
  if (result.findingId !== findingId || result.kind !== kind
    || (sessionId !== null && !validId(sessionId)) || (runId !== null && !validId(runId))
    || (current.sessionId && sessionId && current.sessionId !== sessionId)
    || (current.runId && runId && current.runId !== runId)) {
    return current.phase === 'SUBMITTING' ? { ...current, phase: 'UNKNOWN' } : current;
  }

  const bound = { ...current, sessionId: sessionId ?? current.sessionId, runId: runId ?? current.runId };
  switch (status) {
    case 'FAILED': case 'CANCELLED': case 'UNKNOWN':
      return { ...bound, phase: status };
    case 'RUNNING': case 'WAITING_INPUT': case 'COMPLETED': {
      if (!sessionId || !runId) return { ...bound, phase: 'UNKNOWN' };
      if (current.phase === status && current.sessionId === sessionId && current.runId === runId) return current;
      if (status !== 'COMPLETED' || !receipt) return { ...bound, phase: status };
      if (receipt.findingId !== findingId || receipt.kind !== kind
        || !Number.isSafeInteger(receipt.id) || receipt.id <= 0
        || !Number.isSafeInteger(receipt.version) || receipt.version <= 0
        || typeof receipt.sha256 !== 'string' || !/^[a-f0-9]{64}$/.test(receipt.sha256)) {
        return { ...bound, phase: 'COMPLETED' };
      }
      return { ...bound, phase: status, receipt };
    }
    default: return { ...current, phase: 'UNKNOWN' };
  }
}

type Failure = { code?: number; errorCode?: string | null };

function failureDetails(error: unknown) {
  const failure = error as (Failure & { status?: number; response?: { status?: number; data?: Failure } }) | null;
  const status = failure?.response?.status ?? failure?.status;
  const body = failure?.response?.data ?? failure;
  const denied = status === 401 || status === 403 || body?.code === 401 || body?.code === 403
    || body?.errorCode === 'ACCESS_DENIED' || body?.errorCode === 'UNAUTHORIZED' || body?.errorCode === 'FORBIDDEN';
  return { denied, code: status ?? body?.code };
}

export function versionListingError(error: unknown) {
  return failureDetails(error).denied ? 'DENIED' : 'FAILED';
}

export function generationFailure(current: Generation, error: unknown): Generation {
  if (!pending(current)) return current;
  const { denied, code } = failureDetails(error);
  if (denied) return { ...idle, phase: 'DENIED' };
  const rejected = current.phase === 'SUBMITTING' && typeof code === 'number' && [400, 404, 409, 422].includes(code);
  return { ...current, phase: rejected ? 'FAILED' : 'UNKNOWN' };
}

/** Each mounted finding has independent, single-flight requests for its two kinds. */
export function useFindingGeneration(findingId: number, kind: SecurityScriptKind) {
  const [generation, setGeneration] = useState(idle);
  const request = useRef<AbortController | null>(null);
  useEffect(() => () => request.current?.abort(), []);

  const load = useCallback(async (current: Generation) => {
    if (!current.idempotencyKey || request.current) return;
    const controller = new AbortController();
    request.current = controller;
    const send = current.phase === 'SUBMITTING' ? startSecurityScriptGeneration : getSecurityScriptGeneration;
    try {
      const response = await send(findingId, kind, current.idempotencyKey, controller.signal);
      if (controller.signal.aborted) return;
      setGeneration(previous => {
        if (previous !== current) return previous;
        if (response?.code !== 200 || response.errorCode || !response.data) return generationFailure(previous, response);
        return applyGeneration(previous, response.data, findingId, kind);
      });
    } catch (error) {
      if (!controller.signal.aborted) {
        setGeneration(previous => previous === current ? generationFailure(previous, error) : previous);
      }
    } finally {
      request.current = null;
    }
  }, [findingId, kind]);

  useEffect(() => {
    if (generation.phase !== 'RUNNING' && generation.phase !== 'WAITING_INPUT') return;
    const timer = window.setInterval(() => {
      if (document.visibilityState !== 'hidden') void load(generation);
    }, 3000);
    return () => window.clearInterval(timer);
  }, [generation, load]);

  const busy = pending(generation) || generation.phase === 'DENIED';
  function start() {
    if (busy || request.current) return;
    const current: Generation = { ...idle, phase: 'SUBMITTING', idempotencyKey: newIdempotencyKey() };
    setGeneration(current);
    void load(current);
  }
  function check() {
    if (generation.phase === 'UNKNOWN') void load(generation);
  }
  return { generation, busy, start, check };
}
