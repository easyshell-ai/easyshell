import { useCallback, useEffect, useState } from 'react';
import { actOnChatWork, getChatWork, type ChatWorkAction, type ChatWorkView } from '../api/work';
import { getSessionEpoch } from '../api/request';

/** Server-authoritative personal work state; run status stays separate. */
export function useChatWork() {
  const [states, setStates] = useState<Record<string, ChatWorkView>>({});
  const [loaded, setLoaded] = useState(false);
  const refresh = useCallback(async () => {
    const epoch = getSessionEpoch();
    try {
      const response = await getChatWork();
      if (epoch !== getSessionEpoch()) return;
      if (response.code === 200) {
        setStates(Object.fromEntries((response.data || []).map(item => [item.sessionId, item])));
        setLoaded(true);
      }
    } catch {
      if (epoch === getSessionEpoch()) setLoaded(true);
    }
  }, []);
  useEffect(() => {
    void refresh();
    const timer = setInterval(() => { if (!document.hidden) void refresh(); }, 8000);
    const onVisible = () => { if (!document.hidden) void refresh(); };
    document.addEventListener('visibilitychange', onVisible);
    return () => { clearInterval(timer); document.removeEventListener('visibilitychange', onVisible); };
  }, [refresh]);
  const act = useCallback(async (sessionId: string, action: ChatWorkAction) => {
    try {
      const response = await actOnChatWork(sessionId, action);
      if (response.code === 200) await refresh();
      return response.code === 200;
    } catch {
      return false;
    }
  }, [refresh]);
  return { states, loaded, refresh, act };
}
