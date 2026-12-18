import { useCallback, useEffect, useEffectEvent, useLayoutEffect, useMemo, useRef, useState, useSyncExternalStore } from 'react';
import {
  CHAT_NOTIFICATIONS_CHANGED,
  getChatNotifications,
  markAllChatNotificationsRead,
  markChatNotificationsRead,
  type ChatNotification,
  type NotificationView,
} from '../api/notifications';
import { isGeneratingExperience } from '../api/memory';
import { getSessionEpoch, subscribeSessionEpoch } from '../api/request';

type Page = 'first' | 'more';

interface Feed {
  session: string | null;
  view: NotificationView | null;
  items: ChatNotification[] | null;
  nextCursor: string | null;
  extended: boolean;
  pending: Page | null;
  loadError: Page | null;
}

function emptyFeed(session: string | null, view: NotificationView | null): Feed {
  return { session, view, items: null, nextCursor: null, extended: false, pending: null, loadError: null };
}

// MainLayout mounts the bell only inside a verified account. Never mix pages
// across the excluded chat session, a filter change, or a read mutation.
export function useChatNotifications(session: string | null, view: NotificationView | null) {
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  const scope = useMemo(() => ({ epoch, session, view }), [epoch, session, view]);
  const active = useRef<typeof scope | null>(null);
  const [account, setAccount] = useState(epoch);
  const [feed, setFeed] = useState(() => emptyFeed(session, view));
  const [unread, setUnread] = useState(0);
  const [saving, setSaving] = useState(false);
  const [readError, setReadError] = useState(false);
  const request = useRef<AbortController | null>(null);
  const writing = useRef<object | null>(null);
  if (account !== epoch) {
    setAccount(epoch);
    setSaving(false);
  }
  if (account !== epoch || feed.session !== session) {
    setUnread(0);
    setReadError(false);
  }
  if (account !== epoch || feed.session !== session || feed.view !== view) setFeed(emptyFeed(session, view));
  const { pending, loadError, nextCursor } = feed;
  const items = feed.items ?? [];
  const generating = items.some(item => item.kind === 'EXPERIENCE_GENERATION' && isGeneratingExperience(item.title));

  useLayoutEffect(() => {
    active.current = scope;
    return () => {
      active.current = null;
      request.current?.abort();
      request.current = null;
    };
  }, [scope]);
  useLayoutEffect(() => () => { writing.current = null; }, [epoch]);
  const current = useCallback(() => active.current === scope && getSessionEpoch() === scope.epoch, [scope]);
  const load = useCallback(async (cursor: string | null = null, summaryOnly = false) => {
    if (!current() || writing.current || document.hidden) return;
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    const target = summaryOnly ? null : view;
    try {
      const response = await getChatNotifications(session, target, cursor, controller.signal);
      if (!current() || controller.signal.aborted) return;
      const data = response.data;
      if (response.code !== 200 || typeof data?.unread !== 'number') throw new Error('Notification request failed');
      setUnread(data.unread);
      if (!target) return;
      const rows = target === 'unread' ? data.items.filter(item => item.state === 'UNREAD') : data.items;
      setFeed(previous => {
        if (previous.session !== session || previous.view !== target) return previous;
        const earlier = cursor && previous.items ? previous.items : [];
        const merged = new Map([...earlier, ...rows].map(item => [item.id, item]));
        return {
          ...previous, items: [...merged.values()], nextCursor: data.nextCursor ?? null,
          extended: !!cursor, pending: null, loadError: null,
        };
      });
    } catch {
      if (current() && !controller.signal.aborted && target) {
        setFeed(previous => ({ ...previous, pending: null, loadError: cursor ? 'more' : 'first' }));
      }
    } finally {
      if (request.current === controller) request.current = null;
    }
  }, [current, session, view]);

  // A write may finish after switching views. Fetch a new view, but never
  // replace pages already on screen when the write succeeds or fails.
  const needsFirstPage = feed.items === null;
  const loadFirst = useEffectEvent(() => { if (!request.current) void load(); });
  useEffect(() => {
    if (needsFirstPage && !saving) loadFirst();
  }, [scope, needsFirstPage, saving]);

  // Poll the count while browsing older pages so a refresh cannot reset the
  // scroll position or discard the cursor the user is about to follow.
  const summaryOnly = feed.extended || loadError === 'more';
  useEffect(() => {
    const refresh = () => {
      if (!request.current) void load(null, summaryOnly);
    };
    let timer: number | undefined;
    const schedule = () => {
      window.clearInterval(timer);
      if (!document.hidden) timer = window.setInterval(refresh, generating && !summaryOnly ? 3000 : 15000);
    };
    const onVisibilityChange = () => {
      schedule();
      if (!document.hidden) refresh();
    };
    schedule();
    document.addEventListener('visibilitychange', onVisibilityChange);
    window.addEventListener(CHAT_NOTIFICATIONS_CHANGED, refresh);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisibilityChange);
      window.removeEventListener(CHAT_NOTIFICATIONS_CHANGED, refresh);
    };
  }, [load, generating, summaryOnly]);

  const markRead = async (id?: string) => {
    if (!current() || writing.current) return;
    const owner = {};
    writing.current = owner;
    request.current?.abort();
    request.current = null;
    if (pending) setFeed(previous => ({ ...previous, pending: null }));
    setSaving(true);
    setReadError(false);
    try {
      const response = id ? await markChatNotificationsRead([id], session) : await markAllChatNotificationsRead(session);
      if (!current() || writing.current !== owner) return;
      if (response.code !== 200 || !response.data) throw new Error('Mark read failed');
      setUnread(response.data.unread);
      setFeed(previous => {
        if (!previous.items || previous.session !== session) return previous;
        if (!id && previous.view === 'unread') return { ...emptyFeed(session, previous.view), items: [] };
        const matches = (item: ChatNotification) => !id || item.id === id;
        const rows = previous.view === 'unread'
          ? previous.items.filter(item => !matches(item))
          : previous.items.map(item => matches(item) ? { ...item, state: 'READ' as const } : item);
        return { ...previous, items: rows };
      });
    } catch {
      if (current() && writing.current === owner) setReadError(true);
    } finally {
      if (writing.current === owner) {
        writing.current = null;
        setSaving(false);
      }
    }
  };

  return {
    items, unread, loading: !!pending || (needsFirstPage && !loadError), appending: pending === 'more',
    saving, loaded: !needsFirstPage, loadError, readError,
    hasMore: !!nextCursor,
    refresh: () => {
      if (!current() || writing.current || document.hidden) return;
      setFeed(previous => ({ ...previous, pending: 'first' }));
      setReadError(false);
      return load();
    },
    loadMore: () => {
      if (!current() || writing.current || document.hidden || !nextCursor) return;
      setFeed(previous => ({ ...previous, pending: 'more' }));
      return load(nextCursor);
    },
    markRead: (id: string) => markRead(id),
    markAllRead: () => markRead(),
  };
}
