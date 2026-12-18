import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { getSessionEpoch } from '../../api/request';
import {
  getSecurityScriptGeneration, startSecurityScriptGeneration,
  type SecurityScriptGeneration, type SecurityScriptKind, type SecurityScriptReceipt,
} from '../../api/security';
import { useVerifiedSession } from '../../contexts/verifiedSession';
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

// Only the key and first attempt identity survive navigation. Always recheck the outcome on the server.
function readPending(scope: string): Generation | null {
  const raw = sessionStorage.getItem(scope);
  if (raw === null) return null;
  const { idempotencyKey, sessionId, runId } = JSON.parse(raw);
  if (typeof idempotencyKey !== 'string' || !/^[a-f0-9-]{36}$/i.test(idempotencyKey)
    || (sessionId !== null && !validId(sessionId)) || (runId !== null && !validId(runId))) {
    throw new Error('Invalid generation reference');
  }
  return { phase: 'UNKNOWN', idempotencyKey, sessionId, runId };
}

function writePending(scope: string, { idempotencyKey, sessionId, runId }: Generation) {
  sessionStorage.setItem(scope, JSON.stringify({ idempotencyKey, sessionId, runId }));
}

/** Each verified account has one pending generation per finding and kind in this tab. */
export function useFindingGeneration(findingId: number, kind: SecurityScriptKind) {
  const session = useVerifiedSession();
  const scope = session ? `easyshell:finding-generation:${session.userId}:${findingId}:${kind}` : null;
  const epoch = session?.epoch;
  const initial = useMemo(() => {
    try {
      return { epoch, scope, generation: scope ? readPending(scope) ?? idle : idle };
    } catch {
      return { epoch, scope, generation: { ...idle, phase: 'FAILED' as const } };
    }
  }, [epoch, scope]);
  const [state, setState] = useState(initial);
  if (state.scope !== scope || state.epoch !== epoch) setState(initial);
  const generation = state.generation;
  const request = useRef<AbortController | null>(null);

  const load = useCallback((current: Generation) => {
    if (!scope || epoch !== getSessionEpoch() || !current.idempotencyKey || request.current) return;
    const controller = new AbortController();
    request.current = controller;
    const send = current.phase === 'SUBMITTING' ? startSecurityScriptGeneration : getSecurityScriptGeneration;
    void send(findingId, kind, current.idempotencyKey, controller.signal)
      .then(response => response?.code === 200 && !response.errorCode && response.data
        ? applyGeneration(current, response.data, findingId, kind) : generationFailure(current, response))
      .catch(error => generationFailure(current, error))
      .then(next => {
        if (controller.signal.aborted || epoch !== getSessionEpoch()) return;
        request.current = null;
        if (next === current) return;
        try {
          const stored = readPending(scope);
          if (stored?.idempotencyKey !== current.idempotencyKey) return;
          if (pending(next)) {
            if (stored.sessionId !== next.sessionId || stored.runId !== next.runId) writePending(scope, next);
          } else if (next.phase !== 'DENIED' || current.phase === 'SUBMITTING') {
            sessionStorage.removeItem(scope);
          }
        } catch {
          // The original key remains recoverable if updating its identity fails.
        }
        setState(previous => previous.generation === current ? { epoch, scope, generation: next } : previous);
      });
  }, [findingId, kind, scope, epoch]);

  useLayoutEffect(() => {
    if (initial.generation.phase === 'UNKNOWN') void load(initial.generation);
    return () => {
      request.current?.abort();
      request.current = null;
    };
  }, [initial, load]);

  useEffect(() => {
    if (generation.phase !== 'RUNNING' && generation.phase !== 'WAITING_INPUT') return;
    const timer = window.setInterval(() => {
      if (document.visibilityState !== 'hidden') void load(generation);
    }, 3000);
    return () => window.clearInterval(timer);
  }, [generation, load]);

  const busy = !scope || state.scope !== scope || pending(generation) || generation.phase === 'DENIED';
  function start() {
    if (!scope || busy || request.current || epoch !== getSessionEpoch()) return;
    try {
      const restored = readPending(scope);
      const current: Generation = restored ?? { ...idle, phase: 'SUBMITTING', idempotencyKey: newIdempotencyKey() };
      if (!restored) writePending(scope, current);
      setState({ scope, epoch, generation: current });
      void load(current);
    } catch {
      // Do not start work that cannot be recovered after leaving the finding.
      setState({ scope, epoch, generation: { ...idle, phase: 'FAILED' } });
    }
  }
  function check() {
    if (generation.phase === 'UNKNOWN') void load(generation);
  }
  return { generation, busy, start, check };
}
