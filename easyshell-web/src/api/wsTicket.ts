import request from './request';
import type { ApiResponse } from '../types';

/**
 * Short-lived, one-time WebSocket ticket. The access token must not travel in a
 * WebSocket URL: proxies and access logs keep query strings long after the socket
 * closes. The server exchanges the bearer token for a ticket bound to the current
 * session generation and consumes it once during the handshake.
 */
export function getWsTicket(): Promise<ApiResponse<{ ticket: string; expiresInSeconds?: number } | string>> {
  return request.post('/v1/ws/ticket');
}

/** Accept both the documented object envelope and a bare string for compatibility. */
export function readWsTicket(response: ApiResponse<{ ticket?: string } | string> | null | undefined): string | null {
  if (!response || response.code !== 200) return null;
  if (typeof response.data === 'string') return response.data || null;
  return typeof response.data?.ticket === 'string' && response.data.ticket ? response.data.ticket : null;
}
