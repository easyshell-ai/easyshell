import { useCallback, useEffect, useRef, useState } from 'react';
import { getWsTicket, readWsTicket } from '../api/wsTicket';

export type ReconnectingWebSocketStatus =
  | 'idle'
  | 'connecting'
  | 'connected'
  | 'reconnecting'
  | 'disconnected';

export interface ReconnectingWebSocketOptions {
  /** Disable the connection entirely; an active socket closes when this turns false. */
  enabled?: boolean;
  /** Reconnect when this value changes (for example a task or run id). */
  connectKey?: string | number | null;
  /** Terminal sessions must keep their PTY: reconnect manually instead. */
  autoReconnect?: boolean;
  /** Reconnect attempts after the first failure. Defaults to 10. */
  maxRetries?: number;
  onOpen?: (socket: WebSocket) => void;
  onMessage?: (event: MessageEvent) => void;
  onClose?: () => void;
  /** Transport error or ticket request failure. */
  onError?: () => void;
  onStatusChange?: (status: ReconnectingWebSocketStatus) => void;
}

const BASE_DELAY_MS = 1000;
const MAX_DELAY_MS = 16000;

/**
 * WebSocket connection that fetches a fresh one-time ticket before every attempt and
 * reconnects with 1/2/4/8/16 second backoff. Reconnection pauses while the document is
 * hidden and resumes immediately when it becomes visible again.
 */
export function useReconnectingWebSocket(
  urlFactory: (ticket: string) => string,
  options: ReconnectingWebSocketOptions = {},
): {
  status: ReconnectingWebSocketStatus;
  reconnect: () => void;
  send: (data: string) => boolean;
} {
  const {
    enabled = true,
    connectKey = null,
    autoReconnect = true,
    maxRetries = 10,
  } = options;
  const [status, setStatus] = useState<ReconnectingWebSocketStatus>('idle');
  const socketRef = useRef<WebSocket | null>(null);
  const timerRef = useRef<ReturnType<typeof setTimeout> | null>(null);
  const retriesRef = useRef(0);
  const generationRef = useRef(0);
  const mountedRef = useRef(true);
  const optionsRef = useRef(options);
  const urlFactoryRef = useRef(urlFactory);
  const statusRef = useRef<ReconnectingWebSocketStatus>('idle');

  const publishStatus = useCallback((next: ReconnectingWebSocketStatus) => {
    if (!mountedRef.current || statusRef.current === next) return;
    statusRef.current = next;
    setStatus(next);
    optionsRef.current.onStatusChange?.(next);
  }, []);

  const clearTimer = useCallback(() => {
    if (timerRef.current !== null) {
      clearTimeout(timerRef.current);
      timerRef.current = null;
    }
  }, []);

  const closeSocket = useCallback(() => {
    const socket = socketRef.current;
    socketRef.current = null;
    if (!socket) return;
    socket.onopen = null;
    socket.onmessage = null;
    socket.onerror = null;
    socket.onclose = null;
    if (socket.readyState === WebSocket.OPEN || socket.readyState === WebSocket.CONNECTING) {
      socket.close();
    }
  }, []);

  const connectRef = useRef<() => void>(() => {});

  const scheduleReconnect = useCallback(() => {
    if (!enabled || !autoReconnect) return;
    // Stay quiet in a background tab; visibilitychange restarts immediately.
    if (typeof document !== 'undefined' && document.hidden) {
      publishStatus('disconnected');
      return;
    }
    if (retriesRef.current >= maxRetries) {
      publishStatus('disconnected');
      return;
    }
    const delay = Math.min(BASE_DELAY_MS * 2 ** retriesRef.current, MAX_DELAY_MS);
    retriesRef.current += 1;
    clearTimer();
    publishStatus('reconnecting');
    timerRef.current = setTimeout(() => {
      timerRef.current = null;
      void connectRef.current();
    }, delay);
  }, [autoReconnect, clearTimer, enabled, maxRetries, publishStatus]);

  const connect = useCallback(async () => {
    if (!enabled || !mountedRef.current) return;
    if (typeof document !== 'undefined' && document.hidden) return;
    const current = socketRef.current;
    if (current && (current.readyState === WebSocket.OPEN || current.readyState === WebSocket.CONNECTING)) return;

    const generation = ++generationRef.current;
    clearTimer();
    publishStatus('connecting');

    let ticket: string;
    try {
      const issued = readWsTicket(await getWsTicket());
      if (!issued) throw new Error('WS_TICKET_MISSING');
      ticket = issued;
    } catch {
      if (generation !== generationRef.current || !enabled || !mountedRef.current) return;
      publishStatus('disconnected');
      optionsRef.current.onError?.();
      scheduleReconnect();
      return;
    }
    if (generation !== generationRef.current || !enabled || !mountedRef.current) return;
    // The tab may have gone to the background while the ticket request was in flight.
    if (typeof document !== 'undefined' && document.hidden) return;

    let socket: WebSocket;
    try {
      socket = new WebSocket(urlFactoryRef.current(ticket));
    } catch {
      publishStatus('disconnected');
      optionsRef.current.onError?.();
      scheduleReconnect();
      return;
    }
    socketRef.current = socket;

    socket.onopen = () => {
      if (socketRef.current !== socket) return;
      retriesRef.current = 0;
      publishStatus('connected');
      optionsRef.current.onOpen?.(socket);
    };
    socket.onmessage = (event) => {
      if (socketRef.current === socket) optionsRef.current.onMessage?.(event);
    };
    socket.onerror = () => {
      if (socketRef.current !== socket) return;
      optionsRef.current.onError?.();
    };
    socket.onclose = () => {
      if (socketRef.current !== socket) return;
      socketRef.current = null;
      optionsRef.current.onClose?.();
      if (!enabled || !mountedRef.current) {
        publishStatus('idle');
        return;
      }
      scheduleReconnect();
    };
  }, [clearTimer, enabled, publishStatus, scheduleReconnect]);

  useEffect(() => {
    optionsRef.current = options;
    urlFactoryRef.current = urlFactory;
    connectRef.current = () => { void connect(); };
  });

  const reconnect = useCallback(() => {
    retriesRef.current = 0;
    generationRef.current += 1;
    clearTimer();
    closeSocket();
    void connectRef.current();
  }, [clearTimer, closeSocket]);

  const send = useCallback((data: string): boolean => {
    const socket = socketRef.current;
    if (!socket || socket.readyState !== WebSocket.OPEN) return false;
    socket.send(data);
    return true;
  }, []);

  useEffect(() => {
    mountedRef.current = true;
    if (!enabled) {
      generationRef.current += 1;
      clearTimer();
      closeSocket();
      publishStatus('idle');
      return;
    }
    retriesRef.current = 0;
    void connect();
    return () => {
      generationRef.current += 1;
      clearTimer();
      closeSocket();
    };
  }, [clearTimer, closeSocket, connect, connectKey, enabled, publishStatus]);

  useEffect(() => {
    if (!enabled) return;
    const onVisibilityChange = () => {
      if (document.hidden) {
        // Keep a live socket; only stop scheduling new attempts.
        clearTimer();
        return;
      }
      const socket = socketRef.current;
      if (socket && (socket.readyState === WebSocket.OPEN || socket.readyState === WebSocket.CONNECTING)) return;
      retriesRef.current = 0;
      void connect();
    };
    document.addEventListener('visibilitychange', onVisibilityChange);
    return () => document.removeEventListener('visibilitychange', onVisibilityChange);
  }, [clearTimer, connect, enabled]);

  useEffect(() => () => {
    mountedRef.current = false;
    generationRef.current += 1;
    clearTimer();
    closeSocket();
  }, [clearTimer, closeSocket]);

  return { status, reconnect, send };
}
