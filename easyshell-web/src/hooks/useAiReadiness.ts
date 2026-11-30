import { useCallback, useEffect, useState } from 'react';
import { getAiReadiness, isAiReadiness } from '../api/ai';
import type { AiReadiness } from '../api/ai';
import { getSessionEpoch } from '../api/request';
import { AI_READINESS_CHANGED_EVENT } from '../utils/settingsNavigation';

interface AiReadinessState {
  readiness: AiReadiness | null;
  loading: boolean;
  error: boolean;
}

/**
 * Value-free provider readiness for chat entry points. A failed probe never blocks
 * sending: the server remains the authority on whether a request can run.
 */
export function useAiReadiness() {
  const [state, setState] = useState<AiReadinessState>({ readiness: null, loading: true, error: false });

  const load = useCallback(async () => {
    const epoch = getSessionEpoch();
    try {
      const response = await getAiReadiness();
      if (epoch !== getSessionEpoch()) return;
      if (response.code === 200 && isAiReadiness(response.data)) {
        setState({ readiness: response.data, loading: false, error: false });
      } else {
        setState(previous => ({ ...previous, loading: false, error: true }));
      }
    } catch {
      if (epoch !== getSessionEpoch()) return;
      setState(previous => ({ ...previous, loading: false, error: true }));
    }
  }, []);

  useEffect(() => {
    void load();
    const refresh = () => { void load(); };
    window.addEventListener(AI_READINESS_CHANGED_EVENT, refresh);
    return () => window.removeEventListener(AI_READINESS_CHANGED_EVENT, refresh);
  }, [load]);

  return { ...state, refresh: load };
}
