import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, useSyncExternalStore } from 'react';
import i18n from 'i18next';
import { getSessionEpoch, sanitizeErrorMessage, subscribeSessionEpoch } from '../../api/request';
import { visibleError } from '../../i18n/visibleError';
import type { ApiResponse } from '../../types';

export function checked<T>(response: ApiResponse<T>, fallback: string): T {
  if (response.code !== 200) throw new Error(visibleError(i18n.t, sanitizeErrorMessage(response.message), fallback, response.errorCode));
  return response.data;
}

export function failureMessage(error: unknown, fallback: string): string {
  return error instanceof Error ? visibleError(i18n.t, sanitizeErrorMessage(error.message), fallback) : fallback;
}

export type Remote<T> = ReturnType<typeof useRemote<T>>;

/** A callback from an earlier visit must stay obsolete even after returning to the same selection. */
export function useCurrentScope(scope: object, epoch: number) {
  const active = useRef<object | null>(null);
  useLayoutEffect(() => {
    active.current = scope;
    return () => { active.current = null; };
  }, [scope]);
  return useCallback(() => active.current === scope && epoch === getSessionEpoch(), [scope, epoch]);
}

export function useRemote<T>(load: () => Promise<T>, enabled: boolean, fallback: string) {
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  const scope = useMemo(() => ({ load, enabled, epoch }), [load, enabled, epoch]);
  const current = useCurrentScope(scope, epoch);
  const [result, setResult] = useState<{ scope: typeof scope; data?: T; error: string; loading: boolean }>();
  type Flight = { scope: typeof scope; promise?: Promise<void>; invalidated: boolean };
  const flight = useRef<Flight | null>(null);

  const read = useCallback(() => {
    if (!scope.enabled || !current()) return;
    if (flight.current?.scope === scope) return flight.current.promise;
    const request: Flight = { scope, invalidated: false };
    flight.current = request;
    const fetch = async () => {
      // Mutations need one read started after the write; ordinary refreshes can join.
      do {
        request.invalidated = false;
        try {
          const data = await scope.load();
          if (current() && !request.invalidated) setResult({ scope, data, error: '', loading: false });
        } catch (failure) {
          if (current() && !request.invalidated) {
            const error = failureMessage(failure, fallback);
            setResult(previous => ({ scope, data: previous?.scope === scope ? previous.data : undefined, error, loading: false }));
          }
        }
      } while (current() && request.invalidated);
      if (flight.current === request) flight.current = null;
    };
    request.promise = fetch();
    return request.promise;
  }, [scope, current, fallback]);

  useEffect(() => { void read(); }, [read]);

  const reload = useCallback(async (afterWrite = false) => {
    if (!scope.enabled || !current()) return;
    if (afterWrite && flight.current?.scope === scope) flight.current.invalidated = true;
    setResult(previous => ({ scope, data: previous?.scope === scope ? previous.data : undefined, error: '', loading: true }));
    await read();
  }, [scope, current, read]);

  const visible = result?.scope === scope ? result : undefined;
  return { data: visible?.data, loading: enabled && (!visible || visible.loading), error: visible?.error ?? '', reload };
}
