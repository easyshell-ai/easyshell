import { useCallback, useLayoutEffect, useRef, useState, useSyncExternalStore } from 'react';
import { getSessionEpoch, subscribeSessionEpoch } from '../../api/request';

export function useSettingsEpoch() {
  return useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch, getSessionEpoch);
}

/** Use inside an epoch-keyed panel. A session can change before React commits the new tree. */
export function useSettingsSession() {
  const [epoch] = useState(getSessionEpoch);
  const mounted = useRef(false);
  useLayoutEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);
  return useCallback(() => mounted.current && epoch === getSessionEpoch(), [epoch]);
}

/** A new navigation target overrides the local selection without remounting an edited form. */
export function useHighlightedSetting<T>(highlight: string | undefined, target: T, initial: T) {
  const [view, setView] = useState({ highlight, value: highlight ? target : initial });
  if (highlight !== view.highlight) setView({ highlight, value: highlight ? target : view.value });
  return [view.value, (value: T) => setView({ highlight, value })] as const;
}
