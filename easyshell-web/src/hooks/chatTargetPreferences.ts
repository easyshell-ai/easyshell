import { readChatDraft } from '../utils/chatDraft';

export type TargetSelection = { ids: string[] | null; revision?: string };
const TARGET_PREFERENCES_KEY = 'easyshell-chat-target-preferences';

function validIds(ids: unknown): ids is string[] {
  return Array.isArray(ids) && ids.every(id => typeof id === 'string' && id.length > 0);
}

/** Persist session preferences and the exact draft returned by a verified release. */
export class ChatTargetPreferences {
  private readonly selections = new Map<string | null, TargetSelection>();
  private readonly listeners = new Set<() => void>();
  private pending?: TargetSelection;
  private owner: string | null = null;

  get accountId() { return this.owner; }

  subscribe(listener: () => void) {
    this.listeners.add(listener);
    return () => { this.listeners.delete(listener); };
  }

  private publish() {
    const accountId = this.owner;
    if (accountId) {
      const sessions = [...this.selections].flatMap(([sessionId, { ids }]) => sessionId
        ? [{ sessionId, ids, persistence: 'session' }] : []);
      const released = this.selections.get(null);
      const draft = released?.revision ? released : undefined;
      try { sessionStorage.setItem(TARGET_PREFERENCES_KEY, JSON.stringify({ accountId, sessions, draft })); }
      catch { /* Browser storage is optional. */ }
    }
    this.listeners.forEach(listener => listener());
  }

  reset() {
    this.owner = null;
    this.selections.clear();
    this.pending = undefined;
    try { sessionStorage.removeItem(TARGET_PREFERENCES_KEY); } catch { /* Storage unavailable. */ }
    this.publish();
  }

  restore(accountId: string) {
    this.owner = accountId;
    try {
      const stored = JSON.parse(sessionStorage.getItem(TARGET_PREFERENCES_KEY) || 'null');
      if (stored?.accountId === accountId && Array.isArray(stored.sessions)) {
        if (stored.draft?.revision && stored.draft.revision === readChatDraft(accountId, null)?.revision
          && validIds(stored.draft.ids)) this.selections.set(null, stored.draft);
        for (const entry of stored.sessions) {
          if (!entry || typeof entry.sessionId !== 'string' || !entry.sessionId || entry.persistence !== 'session') continue;
          if (!validIds(entry.ids)) continue;
          if (!this.selections.has(entry.sessionId)) this.selections.set(entry.sessionId, { ids: entry.ids });
        }
      }
    } catch { /* Preferences are optional; verification already established the owner. */ }
    this.publish();
  }

  get(id: string | null): TargetSelection {
    return this.selections.get(id) ?? { ids: null };
  }

  select(id: string | null, ids: string[] | null) {
    if (ids === null && id !== null) return this.forget(id);
    this.selections.set(id, { ids: ids && [...ids], revision: this.selections.get(id)?.revision });
    this.publish();
  }

  openDraft(revision?: string) {
    if (!revision || this.selections.get(null)?.revision !== revision) this.forget(null);
  }

  forget(id: string | null) {
    if (this.selections.delete(id)) this.publish();
  }

  submitDraft(selection: TargetSelection) {
    if (selection.ids) this.pending = selection;
  }

  release(draft?: { accountId: string | null; sessionId: string | null; revision?: string }, targets = this.pending?.ids) {
    this.pending = undefined;
    if (!draft?.accountId || draft.sessionId !== null || draft.accountId !== this.owner || !draft.revision
      || readChatDraft(draft.accountId, null)?.revision !== draft.revision) return;
    // The editor may have narrowed the selection or explicitly restored the default.
    const selection = this.selections.get(null);
    const ids = selection ? selection.ids : targets;
    if (!ids) return;
    this.selections.set(null, { ids: validIds(ids) ? ids : [], revision: draft.revision });
    this.publish();
  }

  acceptDraft(sessionId: string, receipt?: { accountId: string; targets?: string[] }) {
    const pending = this.pending;
    this.release();
    // A recovered receipt can predate the current editor and any later session edits.
    if (this.selections.has(sessionId)) return;
    if (receipt) {
      if (receipt.accountId !== this.owner || receipt.targets === undefined) return;
      this.selections.set(sessionId, { ids: validIds(receipt.targets) ? receipt.targets : [] });
    } else if (pending) this.selections.set(sessionId, { ids: pending.ids });
    else return;
    if (pending && this.selections.get(null) === pending) this.selections.delete(null);
    this.publish();
  }
}
