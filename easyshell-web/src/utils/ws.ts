/**
 * Browsers cannot set headers on the WebSocket API, so a short-lived one-time ticket
 * travels in the query string; the server consumes it during the handshake. Kept as
 * pure functions (no window/document access) so the URL contract stays unit-testable.
 */
export function buildTaskLogWsUrl(
  taskId: string,
  ticket: string | null,
  location: { protocol: string; host: string }
): string {
  const protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
  const query = ticket ? `?ticket=${encodeURIComponent(ticket)}` : '';
  return `${protocol}//${location.host}/ws/task/log/${taskId}${query}`;
}

/** Workflow run event channel (§6.4: the one-time ticket also rides the query, authorization closes on connect) */
export function buildWorkflowRunWsUrl(
  runId: string,
  ticket: string | null,
  location: { protocol: string; host: string }
): string {
  const protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
  const query = ticket ? `?ticket=${encodeURIComponent(ticket)}` : '';
  return `${protocol}//${location.host}/ws/workflow/run/${runId}${query}`;
}

/** Interactive terminal channel; the ticket is consumed once, before the PTY is attached. */
export function buildTerminalWsUrl(
  agentId: string,
  ticket: string | null,
  location: { protocol: string; host: string }
): string {
  const protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
  const query = ticket ? `?ticket=${encodeURIComponent(ticket)}` : '';
  return `${protocol}//${location.host}/ws/terminal/${encodeURIComponent(agentId)}${query}`;
}
