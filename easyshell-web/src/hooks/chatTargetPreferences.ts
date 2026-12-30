import { readChatDraft, validTargetIds, writeChatDraft } from '../utils/chatDraft';

export type TargetSelection = { ids: string[] | null };
const TARGET_PREFERENCES_KEY = 'easyshell-chat-target-preferences';

/** New-chat scope belongs to the editable draft, not the immutable submission receipt. */
export class ChatTargetPreferences {
  private readonly selections = new Map<string | null, TargetSelection>();
  private readonly listeners = new Set<() => void>();
  private pending?: TargetSelection;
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
    this.pending = undefined;
    this.draftRevision = undefined;
    try { sessionStorage.removeItem(TARGET_PREFERENCES_KEY); } catch { /* Storage unavailable. */ }
    this.publish();
  }

  restore(accountId: string) {
    this.owner = accountId;
    const draft = readChatDraft(accountId, null);
    this.draftRevision = draft?.revision;
    if (draft?.targetIds !== undefined) this.selections.set(null, { ids: draft.targetIds });
    try {
      const stored = JSON.parse(sessionStorage.getItem(TARGET_PREFERENCES_KEY) || 'null');
      if (stored?.accountId === accountId && Array.isArray(stored.sessions)) {
        // Migrate previously released drafts only when the stored revision still matches.
        if (draft && draft.targetIds === undefined && stored.draft?.revision === draft.revision
          && validTargetIds(stored.draft.ids)) {
          this.selections.set(null, { ids: stored.draft.ids });
          this.saveDraft(accountId, draft.value, draft.revision);
        }
        for (const entry of stored.sessions) {
          if (!entry || typeof entry.sessionId !== 'string' || !entry.sessionId || entry.persistence !== 'session') continue;
          if (!validTargetIds(entry.ids)) continue;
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

  openDraft(revision?: string) {
    if (revision && this.draftRevision === revision) return;
    const draft = this.owner && revision ? readChatDraft(this.owner, null) : null;
    this.draftRevision = revision;
    if (draft && draft.revision === revision && draft.targetIds !== undefined) {
      this.selections.set(null, { ids: draft.targetIds });
      this.publish(false);
    } else this.forget(null);
  }

  forget(id: string | null) {
    if (this.selections.delete(id)) this.publish(id !== null);
  }

  submitDraft(selection: TargetSelection) {
    if (selection.ids) this.pending = selection;
  }

  release(draft?: { accountId: string | null; sessionId: string | null; revision?: string }, targets = this.pending?.ids) {
    this.pending = undefined;
    if (!targets || this.selections.has(null) || !draft?.accountId || draft.sessionId !== null
      || draft.accountId !== this.owner || !draft.revision || draft.revision !== this.draftRevision
      || readChatDraft(draft.accountId, null)?.revision !== draft.revision) return;
    this.select(null, validTargetIds(targets) ? targets : []);
  }

  acceptDraft(sessionId: string, receipt?: { accountId: string; targets?: string[] }) {
    const pending = this.pending;
    this.release();
    // A recovered receipt can predate the current editor and any later session edits.
    if (this.selections.has(sessionId)) return;
    if (receipt) {
      if (receipt.accountId !== this.owner || receipt.targets === undefined) return;
      this.selections.set(sessionId, { ids: validTargetIds(receipt.targets) ? receipt.targets : [] });
    } else if (pending) this.selections.set(sessionId, { ids: pending.ids });
    else return;
    if (pending && this.selections.get(null) === pending) this.selections.delete(null);
    this.publish();
  }
}
