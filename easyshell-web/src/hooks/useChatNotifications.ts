import { useCallback, useEffect, useRef, useState } from 'react';
import {
  CHAT_NOTIFICATIONS_CHANGED,
  getChatNotifications,
  markAllChatNotificationsRead,
  markChatNotificationsRead,
  type ChatNotification,
  type NotificationView,
} from '../api/notifications';
import { isGeneratingExperience } from '../api/memory';

interface Feed {
  session: string | null;
  view: NotificationView;
  items: ChatNotification[];
  nextCursor: string | null;
  extended: boolean;
}

// MainLayout mounts the bell only inside a verified account. Never mix pages
// across the excluded chat session, a filter change, or a read mutation.
export function useChatNotifications(session: string | null, view: NotificationView | null) {
  const [feed, setFeed] = useState<Feed | null>(null);
  const [unread, setUnread] = useState(0);
  const [pending, setPending] = useState<'first' | 'more' | null>(null);
  const [saving, setSaving] = useState(false);
  const [loadError, setLoadError] = useState<'first' | 'more' | null>(null);
  const [readError, setReadError] = useState(false);
  const request = useRef<AbortController | null>(null);
  const current = feed?.session === session && feed.view === view ? feed : null;
  const items = current?.items ?? [];
  const generating = items.some(item => item.kind === 'EXPERIENCE_GENERATION' && isGeneratingExperience(item.title));

  const load = useCallback(async (cursor: string | null = null, summaryOnly = false) => {
    if (saving || document.visibilityState === 'hidden') return;
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    const target = summaryOnly ? null : view;
    try {
      const response = await getChatNotifications(session, target, cursor, controller.signal);
      if (controller.signal.aborted) return;
      const data = response.data;
      if (response.code !== 200 || typeof data?.unread !== 'number') throw new Error('Notification request failed');
      setUnread(data.unread);
      if (!view) setFeed(null);
      if (!target) return;
      setLoadError(null);
      const rows = target === 'unread' ? data.items.filter(item => item.state === 'UNREAD') : data.items;
      setFeed(previous => {
        const earlier = cursor && previous?.session === session && previous.view === target ? previous.items : [];
        const merged = new Map([...earlier, ...rows].map(item => [item.id, item]));
        return { session, view: target, items: [...merged.values()], nextCursor: data.nextCursor ?? null, extended: !!cursor };
      });
    } catch {
      if (!controller.signal.aborted && target) setLoadError(cursor ? 'more' : 'first');
    } finally {
      if (request.current === controller) {
        request.current = null;
        setPending(null);
      }
    }
  }, [session, view, saving]);

  useEffect(() => {
    void load();
    return () => {
      request.current?.abort();
      request.current = null;
    };
  }, [load]);

  // Poll the count while browsing older pages so a refresh cannot reset the
  // scroll position or discard the cursor the user is about to follow.
  const summaryOnly = current?.extended || loadError === 'more';
  useEffect(() => {
    const refresh = () => {
      if (!request.current) void load(null, summaryOnly);
    };
    const timer = window.setInterval(refresh, generating && !summaryOnly ? 3000 : 15000);
    document.addEventListener('visibilitychange', refresh);
    window.addEventListener(CHAT_NOTIFICATIONS_CHANGED, refresh);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', refresh);
      window.removeEventListener(CHAT_NOTIFICATIONS_CHANGED, refresh);
    };
  }, [load, generating, summaryOnly]);

  const markRead = async (id?: string) => {
    if (saving) return;
    request.current?.abort();
    setSaving(true);
    setReadError(false);
    try {
      const response = id ? await markChatNotificationsRead([id], session) : await markAllChatNotificationsRead(session);
      if (response.code !== 200 || !response.data) throw new Error('Mark read failed');
      setUnread(response.data.unread);
      setFeed(previous => {
        if (!previous || previous.session !== session) return previous;
        const matches = (item: ChatNotification) => !id || item.id === id;
        const rows = previous.view === 'unread'
          ? previous.items.filter(item => !matches(item))
          : previous.items.map(item => matches(item) ? { ...item, state: 'READ' as const } : item);
        return { ...previous, items: rows, nextCursor: !id && previous.view === 'unread' ? null : previous.nextCursor };
      });
    } catch {
      setReadError(true);
    } finally {
      setSaving(false);
    }
  };

  return {
    items, unread, loading: !!pending || (!current && !loadError), appending: pending === 'more',
    saving, loaded: !!current, loadError, readError,
    hasMore: !!current?.nextCursor,
    refresh: () => {
      setPending('first');
      setReadError(false);
      return load();
    },
    loadMore: () => {
      if (!current?.nextCursor) return;
      setPending('more');
      return load(current.nextCursor);
    },
    markRead: (id: string) => markRead(id),
    markAllRead: () => markRead(),
  };
}
