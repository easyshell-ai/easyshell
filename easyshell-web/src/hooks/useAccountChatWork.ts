import { useCallback, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { getSessionEpoch } from '../api/request';
import { actOnChatWork, getChatWork, type ChatWorkAction, type ChatWorkView } from '../api/work';
import { useChatRead, useVisibleChatPoll, type ChatReadReason } from './chatRead';

const EMPTY_WORK: Record<string, ChatWorkView> = {};
const WORK_POLL_MS = 15_000;
const VIEW_SETTLE_MS = 3_000;

/** The sidebar belongs to the account, including while the selected chat is a draft. */
export function useAccountChatWork(epoch: number) {
  const account = useMemo(() => ({ epoch }), [epoch]);
  const owner = useRef<typeof account | null>(null);
  const [loaded, setLoaded] = useState<{ account: typeof account; states: Record<string, ChatWorkView> }>();
  const timer = useRef<number | undefined>(undefined);
  const read = useChatRead(account);
  useLayoutEffect(() => {
    owner.current = account;
    return () => {
      owner.current = null;
      window.clearTimeout(timer.current);
      timer.current = undefined;
    };
  }, [account]);

  const refresh = useCallback((reason: ChatReadReason) => {
    if (owner.current !== account) return Promise.resolve();
    // A scheduled poll or foreground reconciliation can also satisfy a pending invalidation.
    if (timer.current !== undefined) {
      window.clearTimeout(timer.current);
      timer.current = undefined;
      reason = 'invalidate';
    }
    return read(async current => {
      const response = await getChatWork();
      // A successful mutation can supersede this GET before its settling timer fires.
      if (!current() || timer.current !== undefined || response.code !== 200 || !Array.isArray(response.data)) return;
      const states = Object.fromEntries(response.data.map(item => [item.sessionId, item]));
      setLoaded(previous => previous?.account === account && JSON.stringify(previous.states) === JSON.stringify(states)
        ? previous : { account, states });
    }, reason);
  }, [account, read]);
  useVisibleChatPoll(refresh, WORK_POLL_MS);

  const act = useCallback(async (sessionId: string, action: ChatWorkAction) => {
    const current = () => owner.current === account && account.epoch === getSessionEpoch();
    if (!current()) return false;
    try {
      const response = await actOnChatWork(sessionId, action);
      if (!current() || response.code !== 200) return false;
      // VIEW often completes after navigation. Coalesce read watermarks without
      // refreshing either chat, and let explicit lifecycle actions take priority.
      if (!document.hidden && (action !== 'VIEW' || timer.current === undefined)) {
        window.clearTimeout(timer.current);
        timer.current = window.setTimeout(() => void refresh('invalidate'), action === 'VIEW' ? VIEW_SETTLE_MS : 100);
      }
      return true;
    } catch {
      return false;
    }
  }, [account, refresh]);

  const workStates = loaded?.account === account && epoch === getSessionEpoch() ? loaded.states : EMPTY_WORK;
  return { workStates, refresh, act };
}
