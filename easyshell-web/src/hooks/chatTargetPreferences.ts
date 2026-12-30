import { pendingChatDraft, readChatDraft, validTargetIds, writeChatDraft } from '../utils/chatDraft';

export type TargetSelection = { ids: string[] | null };
const TARGET_PREFERENCES_KEY = 'easyshell-chat-target-preferences';

/** New-chat scope belongs to the editable draft, not the immutable submission receipt. */
export class ChatTargetPreferences {
  private readonly selections = new Map<string | null, TargetSelection>();
  private readonly listeners = new Set<() => void>();
  private draftRevision?: string;
  private owner: string | null = null;

  get accountId() { return this.owner; }

  subscribe(listener: () => void) {
    this.listeners.add(listener);
    return () => { this.listeners.delete(listener); };
  }

  private publish(saveSessions = true) {
    const accountId = this.owner;
    if (accountId && saveSessions) {
      const sessions = [...this.selections].flatMap(([sessionId, { ids }]) => sessionId
        ? [{ sessionId, ids, persistence: 'session' }] : []);
      try { sessionStorage.setItem(TARGET_PREFERENCES_KEY, JSON.stringify({ accountId, sessions })); }
      catch { /* Browser storage is optional. */ }
    }
    this.listeners.forEach(listener => listener());
  }

  reset() {
    this.owner = null;
    this.selections.clear();
    this.draftRevision = undefined;
    try { sessionStorage.removeItem(TARGET_PREFERENCES_KEY); } catch { /* Storage unavailable. */ }
    this.publish();
  }

  restore(accountId: string) {
    this.owner = accountId;
    const draft = readChatDraft(accountId, null);
    this.draftRevision = draft?.revision;
    let ids = draft?.targetIds;
    try {
      const stored = JSON.parse(sessionStorage.getItem(TARGET_PREFERENCES_KEY) || 'null');
      if (stored?.accountId === accountId && Array.isArray(stored.sessions)) {
        // Migrate previously released drafts only when the stored revision still matches.
        if (draft && ids === undefined && stored.draft?.revision === draft.revision
          && validTargetIds(stored.draft.ids)) {
          ids = stored.draft.ids;
        }
        for (const entry of stored.sessions) {
          if (!entry || typeof entry.sessionId !== 'string' || !entry.sessionId || entry.persistence !== 'session') continue;
          if (entry.ids !== null && !validTargetIds(entry.ids)) continue;
          if (!this.selections.has(entry.sessionId)) this.selections.set(entry.sessionId, { ids: entry.ids });
        }
      }
    } catch { /* Preferences are optional; verification already established the owner. */ }
    if (draft && ids === undefined) {
      const pending = pendingChatDraft();
      if (pending?.accountId === accountId && pending.revision === draft.revision) ids = pending.targetIds;
    }
    if (draft && ids !== undefined) {
      this.selections.set(null, { ids });
      if (draft.targetIds === undefined) this.saveDraft(accountId, draft.value, draft.revision);
    }
    this.publish();
  }

  get(id: string | null): TargetSelection {
    return this.selections.get(id) ?? { ids: null };
  }

  select(id: string | null, ids: string[] | null) {
    // An explicit default is still an edit that a late association must respect.
    this.selections.set(id, { ids: ids && [...ids] });
    if (id === null && this.owner && this.draftRevision) {
      const saved = readChatDraft(this.owner, null);
      if (saved?.revision === this.draftRevision) this.saveDraft(this.owner, saved.value, saved.revision);
    }
    this.publish(id !== null);
  }

  saveDraft(accountId: string, value: string, revision?: string) {
    if (accountId !== this.owner || !writeChatDraft(accountId, null, value, revision, this.selections.get(null)?.ids)) return false;
    this.draftRevision = revision;
    return true;
  }

  editDraft(accountId: string | null) {
    // The next keystroke owns the selection even before the debounced write.
    if (this.owner === accountId) this.draftRevision = undefined;
  }

  moveDraft(accountId: string | null, sessionId: string) {
    const selection = this.selections.get(null);
    if (!accountId || this.owner !== accountId || !selection) return;
    // An explicit reset also takes precedence over the earlier receipt.
    this.selections.set(sessionId, selection);
    this.selections.delete(null);
    this.draftRevision = undefined;
    this.publish();
  }

  openDraft(revision?: string, localIds?: string[] | null) {
    if (revision && this.draftRevision === revision && this.selections.has(null)) return;
    const draft = this.owner && revision ? readChatDraft(this.owner, null) : null;
    this.draftRevision = revision;
    const ids = localIds !== undefined ? localIds : draft?.revision === revision ? draft?.targetIds : undefined;
    if (ids !== undefined) {
      this.selections.set(null, { ids });
      this.publish(false);
    } else this.forget(null);
  }

  forget(id: string | null) {
    if (this.selections.delete(id)) this.publish(id !== null);
  }

  consumeDraft(accountId: string, revision: string) {
    if (this.owner !== accountId || this.draftRevision !== revision) return;
    this.draftRevision = undefined;
    this.forget(null);
  }

  acceptDraft(sessionId: string, receipt?: { accountId: string | null; targets?: string[] }) {
    // A recovered receipt can predate the current editor and any later session edits.
    if (!receipt?.accountId || receipt.accountId !== this.owner || receipt.targets === undefined || this.selections.has(sessionId)) return;
    this.selections.set(sessionId, { ids: validTargetIds(receipt.targets) ? receipt.targets : [] });
    this.publish();
  }
}
