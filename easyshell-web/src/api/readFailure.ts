export type ReadFailure = 'denied' | 'missing' | 'temporary' | 'invalid';

type Envelope = { code?: unknown; errorCode?: unknown };
type Failure = Envelope & { status?: unknown; response?: { status?: unknown; data?: Envelope } };

function retryable(code: number) {
  return code === 408 || code === 425 || code === 429 || (code >= 500 && code <= 599);
}

/** Treat an explicit refusal in either the transport or API envelope as authoritative. */
export function readFailure(error: unknown): ReadFailure {
  const failure = error as Failure | null;
  const status = failure?.response?.status ?? failure?.status;
  const body = failure?.response?.data ?? failure;
  const codes = [status, body?.code].filter((code): code is number => typeof code === 'number');
  const reason = body?.errorCode;
  if (codes.includes(401) || codes.includes(403) || reason === 'ACCESS_DENIED'
    || reason === 'FORBIDDEN' || reason === 'UNAUTHORIZED') return 'denied';
  if (codes.includes(404) || codes.includes(410) || reason === 'NOT_FOUND' || reason === 'SESSION_NOT_FOUND') return 'missing';
  if (codes.length) return codes.every(retryable) ? 'temporary' : 'invalid';
  if (!failure?.response && status == null && !reason && (failure?.code === 'ERR_NETWORK'
    || failure?.code === 'ETIMEDOUT' || failure?.code === 'ECONNABORTED')) return 'temporary';
  return 'invalid';
}
