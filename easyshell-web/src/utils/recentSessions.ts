const KEY = 'easyshell-recent-sessions-v1';
const EVENT = 'easyshell:recent-sessions';
const MAX_ENTRIES = 30;
const MAX_AGE_MS = 30 * 86_400_000;

export interface RecentSessionEntry {
  id: string;
  at: number;
}

function safeRead(): RecentSessionEntry[] {
  try {
    const parsed = JSON.parse(localStorage.getItem(KEY) || '[]');
    if (!Array.isArray(parsed)) return [];
    const now = Date.now();
    return parsed.filter((entry): entry is RecentSessionEntry =>
      entry && typeof entry.id === 'string' && typeof entry.at === 'number'
      && now - entry.at < MAX_AGE_MS && entry.id.length <= 128);
  } catch {
    return [];
  }
}

function write(entries: RecentSessionEntry[]): void {
  try {
    localStorage.setItem(KEY, JSON.stringify(entries.slice(0, MAX_ENTRIES)));
  } catch {
    // A full or disabled store must not break conversation navigation.
  }
  if (typeof window !== 'undefined') window.dispatchEvent(new Event(EVENT));
}

/** Mark a conversation as recently used by this browser; this is user work history, not run status. */
export function markRecentSession(sessionId: string | null | undefined): void {
  if (!sessionId) return;
  const now = Date.now();
  const entries = safeRead().filter(entry => entry.id !== sessionId);
  entries.unshift({ id: sessionId, at: now });
  write(entries);
}

export function readRecentSessions(): RecentSessionEntry[] {
  return safeRead().sort((a, b) => b.at - a.at);
}

export function readRecentSessionIds(): string[] {
  return readRecentSessions().map(entry => entry.id);
}

export function subscribeRecentSessions(listener: () => void): () => void {
  if (typeof window === 'undefined') return () => {};
  window.addEventListener(EVENT, listener);
  return () => window.removeEventListener(EVENT, listener);
}
