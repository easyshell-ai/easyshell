import { useCallback, useLayoutEffect, useRef, useState, useSyncExternalStore } from 'react';
import { getSessionEpoch, subscribeSessionEpoch } from '../api/request';

export function useSessionEpoch() {
  return useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch, getSessionEpoch);
}

/** Async completions belong to the original account of an epoch-keyed view. */
export function useSessionOwner() {
  const [epoch] = useState(getSessionEpoch);
  const mounted = useRef(false);
  useLayoutEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);
  return useCallback(() => mounted.current && getSessionEpoch() === epoch, [epoch]);
}
