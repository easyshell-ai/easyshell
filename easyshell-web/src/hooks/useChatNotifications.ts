import { useCallback, useEffect, useRef, useState } from 'react';
import {
  getChatNotifications,
  markAllChatNotificationsRead,
  markChatNotificationsRead,
  markSessionNotificationsRead,
  type ChatNotification,
} from '../api/notifications';
import { getSessionEpoch, subscribeSessionEpoch } from '../api/request';

/** Server-derived notification facts; the current session is excluded from badges and lists. */
export function useChatNotifications(currentSessionId?: string | null) {
  const [items, setItems] = useState<ChatNotification[]>([]);
  const [unread, setUnread] = useState(0);
  const [loaded, setLoaded] = useState(false);
  const epoch = useRef(getSessionEpoch());
  const busy = useRef(false);

  const refresh = useCallback(async () => {
    if (busy.current || document.visibilityState === 'hidden') return;
    busy.current = true;
    try {
      const response = await getChatNotifications(currentSessionId);
      if (response.code === 200 && response.data) {
        setItems(response.data.items || []);
        setUnread(response.data.unread || 0);
      }
      setLoaded(true);
    } catch {
      setLoaded(true);
    } finally {
      busy.current = false;
    }
  }, [currentSessionId]);

  useEffect(() => {
    busy.current = false;
    void refresh();
    const timer = window.setInterval(() => void refresh(), 15000);
    const visible = () => { if (document.visibilityState === 'visible') void refresh(); };
    document.addEventListener('visibilitychange', visible);
    const unsubscribe = subscribeSessionEpoch(() => {
      epoch.current = getSessionEpoch();
      setItems([]);
      setUnread(0);
      void refresh();
    });
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', visible);
      unsubscribe();
    };
  }, [refresh]);

  const markRead = useCallback(async (ids: string[]) => {
    if (!ids.length) return;
    setItems(previous => previous.map(item => ids.includes(item.id) ? { ...item, state: 'READ' } : item));
    setUnread(previous => Math.max(0, previous - ids.length));
    try { await markChatNotificationsRead(ids); } catch { /* refresh reconciles */ }
    void refresh();
  }, [refresh]);

  const markAllRead = useCallback(async () => {
    setItems(previous => previous.map(item => ({ ...item, state: 'READ' })));
    setUnread(0);
    try { await markAllChatNotificationsRead(); } catch { /* refresh reconciles */ }
    void refresh();
  }, [refresh]);

  const markSessionRead = useCallback(async (sessionId: string) => {
    setItems(previous => previous.map(item => item.sessionId === sessionId ? { ...item, state: 'READ' } : item));
    try { await markSessionNotificationsRead(sessionId); } catch { /* refresh reconciles */ }
    void refresh();
  }, [refresh]);

  return { items, unread, loaded, refresh, markRead, markAllRead, markSessionRead };
}
