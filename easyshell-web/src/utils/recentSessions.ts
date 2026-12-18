import { getSessionEpoch } from '../api/request';

const keyFor = (owner: string) => `easyshell-recent-sessions-v2:${owner}`;
const EVENT = 'easyshell:recent-sessions';
const MAX_ENTRIES = 30;
const MAX_AGE_MS = 30 * 86_400_000;

export interface RecentSessionEntry {
  id: string;
  at: number;
}

export function readRecentSessions(owner: string | null): RecentSessionEntry[] {
  if (!owner) return [];
  try {
    const parsed = JSON.parse(localStorage.getItem(keyFor(owner)) || '[]');
    if (!Array.isArray(parsed)) return [];
    const now = Date.now();
    return parsed.filter((entry): entry is RecentSessionEntry =>
      entry && typeof entry.id === 'string' && typeof entry.at === 'number'
      && entry.at <= now && now - entry.at < MAX_AGE_MS && entry.id.length <= 128)
      .sort((a, b) => b.at - a.at).slice(0, MAX_ENTRIES);
  } catch {
    return [];
  }
}

export function markRecentSession(owner: string | null, sessionId: string | null, epoch: number): void {
  if (!owner || !sessionId || epoch !== getSessionEpoch()) return;
  const entries = readRecentSessions(owner).filter(entry => entry.id !== sessionId);
  entries.unshift({ id: sessionId, at: Date.now() });
  try {
    localStorage.setItem(keyFor(owner), JSON.stringify(entries.slice(0, MAX_ENTRIES)));
  } catch {
    // A full or disabled store must not break conversation navigation.
  }
  if (typeof window !== 'undefined') window.dispatchEvent(new CustomEvent(EVENT, { detail: owner }));
}

export function subscribeRecentSessions(owner: string | null, listener: () => void): () => void {
  if (!owner || typeof window === 'undefined') return () => {};
  const local = (event: Event) => { if ((event as CustomEvent).detail === owner) listener(); };
  const otherTab = (event: StorageEvent) => { if (!event.key || event.key === keyFor(owner)) listener(); };
  window.addEventListener(EVENT, local);
  window.addEventListener('storage', otherTab);
  return () => {
    window.removeEventListener(EVENT, local);
    window.removeEventListener('storage', otherTab);
  };
}
