import { useCallback, useEffect, useMemo, useState, useSyncExternalStore } from 'react';
import { getAiReadiness, isAiReadiness } from '../api/ai';
import type { AiReadiness } from '../api/ai';
import { getSessionEpoch, subscribeSessionEpoch } from '../api/request';
import { AI_READINESS_CHANGED_EVENT } from '../utils/settingsNavigation';
import { useChatRead } from './chatRead';

interface AiReadinessState {
  epoch: number;
  readiness: AiReadiness | null;
  error: boolean;
}

/**
 * Value-free provider readiness for chat entry points. A failed probe never blocks
 * sending: the server remains the authority on whether a request can run.
 */
export function useAiReadiness() {
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  const account = useMemo(() => ({ epoch }), [epoch]);
  const read = useChatRead(account);
  const [state, setState] = useState<AiReadinessState>();

  const load = useCallback(() => read(async current => {
    try {
      const response = await getAiReadiness();
      if (!current()) return;
      if (response.code === 200 && isAiReadiness(response.data)) {
        setState({ epoch, readiness: response.data, error: false });
        return;
      }
    } catch {
      if (!current()) return;
    }
    setState(previous => ({ epoch, readiness: previous?.epoch === epoch ? previous.readiness : null, error: true }));
  }, 'invalidate'), [epoch, read]);

  useEffect(() => {
    let disposed = false;
    void Promise.resolve().then(() => { if (!disposed) void load(); });
    const refresh = () => { void load(); };
    window.addEventListener(AI_READINESS_CHANGED_EVENT, refresh);
    document.addEventListener('visibilitychange', refresh);
    return () => {
      disposed = true;
      window.removeEventListener(AI_READINESS_CHANGED_EVENT, refresh);
      document.removeEventListener('visibilitychange', refresh);
    };
  }, [load]);

  const current = state?.epoch === epoch ? state : undefined;
  return { readiness: current?.readiness ?? null, loading: !current, error: current?.error ?? false, refresh: load };
}
