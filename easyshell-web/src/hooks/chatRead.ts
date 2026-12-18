import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useSyncExternalStore } from 'react';
import { getSessionEpoch, subscribeSessionEpoch } from '../api/request';

type Scope = { epoch: number };
type ReadOwner = {
  scope: Scope;
  sequence: number;
  pending: boolean;
  flight?: Promise<void>;
};

// A poll joins an active read. Events need a read started *after* the event;
// a mutation or foreground reconciliation also invalidates the earlier result.
export type ChatReadReason = 'poll' | 'hint' | 'invalidate';

/** A new login must select its own locator, even if the panel stays mounted. */
export function useChatSessionScope(sessionId: string | null) {
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  const view = useMemo(() => ({ sessionId, epoch: getSessionEpoch() }), [sessionId]);
  return useMemo(() => view.epoch === epoch ? view : { epoch, sessionId: null }, [epoch, view]);
}

/** One flight and at most one trailing read per resource and view. */
export function useChatRead(scope: Scope) {
  const ownerRef = useRef<ReadOwner | null>(null);
  const flights = useRef(new Set<Promise<void>>());
  useLayoutEffect(() => {
    ownerRef.current = { scope, sequence: 0, pending: false };
    return () => { ownerRef.current = null; };
  }, [scope]);

  return useCallback((read: (current: () => boolean) => Promise<void>, reason: ChatReadReason) => {
    const owner = ownerRef.current;
    const visible = () => ownerRef.current === owner && scope.epoch === getSessionEpoch() && !document.hidden;
    if (!owner || owner.scope !== scope || !visible()) return Promise.resolve();
    if (owner.flight) {
      if (reason !== 'poll') owner.pending = true;
      if (reason === 'invalidate') owner.sequence++;
      return owner.flight;
    }
    const drain = async () => {
      const active = flights.current;
      // Allow navigation past slow reads, but cap even obsolete requests during rapid switching.
      if (active.size >= 3) await Promise.race(active);
      while (visible()) {
        owner.pending = false;
        const sequence = ++owner.sequence;
        const request = read(() => visible() && owner.sequence === sequence)
          .catch(() => { /* Keep the last good projection until the next visible read. */ });
        active.add(request);
        await request;
        active.delete(request);
        if (!owner.pending) break;
      }
      owner.flight = undefined;
    };
    owner.flight = drain();
    return owner.flight;
  }, [scope]);
}

/** Reconcile once on foregrounding, then restart the full polling interval. */
export function useVisibleChatPoll(read: (reason: ChatReadReason) => void, interval: number | null) {
  const previous = useRef<{ read: typeof read; interval: number; resumedAt?: number } | null>(null);
  useEffect(() => {
    if (!interval) {
      previous.current = null;
      return;
    }
    const prior = previous.current?.read === read ? previous.current : null;
    const schedule: NonNullable<typeof previous.current> = { read, interval };
    previous.current = schedule;
    let timer: number | undefined;
    let disposed = false;
    const start = (reason: ChatReadReason) => {
      if (disposed || document.hidden || timer !== undefined) return;
      timer = window.setInterval(() => read('poll'), interval);
      if (reason === 'invalidate') schedule.resumedAt = performance.now();
      // Foreground reconciliation can itself discover an active run. Re-arm the
      // faster timer without issuing a second initial read for the same view.
      if (reason === 'poll' && prior?.resumedAt !== undefined && prior.interval > interval
          && performance.now() - prior.resumedAt < interval) return;
      read(reason);
    };
    const onVisibilityChange = () => {
      if (document.hidden) {
        window.clearInterval(timer);
        timer = undefined;
      } else {
        start('invalidate');
      }
    };
    // Let a superseded mount or StrictMode replay clean up before issuing requests.
    const ended = prior && prior.interval < interval;
    void Promise.resolve().then(() => start(ended ? 'hint' : 'poll'));
    document.addEventListener('visibilitychange', onVisibilityChange);
    return () => {
      disposed = true;
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisibilityChange);
    };
  }, [interval, read]);
}
