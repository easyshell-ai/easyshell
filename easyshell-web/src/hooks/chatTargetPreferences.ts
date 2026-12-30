import { pendingChatDraft, readChatDraft, readSessionTargets, validTargetIds, writeChatDraft } from '../utils/chatDraft';

export type TargetSelection = { ids: string[] | null };
const LEGACY_PREFERENCES = 'easyshell-chat-target-preferences';

/** New-chat scope belongs to the editable draft, not the immutable submission receipt. */
export class ChatTargetPreferences {
  private readonly selections = new Map<string | null, TargetSelection | undefined>();
  private readonly listeners = new Set<() => void>();
  private readonly dirty = new Set<string | null>();
  private retry?: ReturnType<typeof setTimeout>;
  private draftRevision?: string;
  private owner: string | null = null;

  get accountId() { return this.owner; }

  subscribe(listener: () => void) {
    this.listeners.add(listener);
    return () => { this.listeners.delete(listener); };
  }

  private publish() {
    this.listeners.forEach(listener => listener());
  }

  private persist(id: string | null) {
    const account = this.owner;
    const selection = this.selections.get(id);
    if (!account || !selection) return;
    const saved = readChatDraft(account, id);
    if (id === null && (!this.draftRevision || saved?.revision !== this.draftRevision)) return;
    if (!writeChatDraft(account, id, saved?.value ?? '', saved?.revision, selection.ids)) this.dirty.add(id);
    else this.dirty.delete(id);
  }

  flush() {
    clearTimeout(this.retry);
    this.retry = undefined;
    for (const id of [...this.dirty]) this.persist(id);
  }

  reset() {
    clearTimeout(this.retry);
    this.retry = undefined;
    this.dirty.clear();
    this.owner = null;
    this.selections.clear();
    this.draftRevision = undefined;
    try { sessionStorage.removeItem(LEGACY_PREFERENCES); } catch { /* Storage unavailable. */ }
    this.publish();
  }

  restore(accountId: string) {
    this.owner = accountId;
    const draft = readChatDraft(accountId, null);
    this.draftRevision = draft?.revision;
    let ids = draft?.targetIds;
    try {
      const stored = JSON.parse(sessionStorage.getItem(LEGACY_PREFERENCES) || 'null');
      if (stored?.accountId === accountId && Array.isArray(stored.sessions)) {
        // Migrate previously released drafts only when the stored revision still matches.
        if (draft && ids === undefined && stored.draft?.revision === draft.revision
          && validTargetIds(stored.draft.ids)) {
          ids = stored.draft.ids;
        }
        for (const entry of stored.sessions) {
          if (!entry || typeof entry.sessionId !== 'string' || !entry.sessionId || entry.persistence !== 'session') continue;
          if (entry.ids !== null && !validTargetIds(entry.ids)) continue;
          if (this.selection(entry.sessionId)) continue;
          this.selections.set(entry.sessionId, { ids: entry.ids });
          this.persist(entry.sessionId);
        }
      }
    } catch { /* Preferences are optional; verification already established the owner. */ }
    if (draft && ids === undefined) {
      const pending = pendingChatDraft();
      if (pending?.accountId === accountId && pending.revision === draft.revision) ids = pending.targetIds;
    }
    if (draft && ids !== undefined) {
      this.selections.set(null, { ids });
      if (draft.targetIds === undefined) this.persist(null);
    }
    if (!this.dirty.size) {
      try { sessionStorage.removeItem(LEGACY_PREFERENCES); } catch { /* Storage unavailable. */ }
    }
    this.publish();
  }

  private selection(id: string | null) {
    if (id && this.owner && !this.selections.has(id)) {
      const ids = readSessionTargets(this.owner, id);
      this.selections.set(id, ids === undefined ? undefined : { ids });
    }
    return this.selections.get(id);
  }

  get(id: string | null): TargetSelection {
    return this.selection(id) ?? { ids: null };
  }

  select(id: string | null, ids: string[] | null) {
    // An explicit default is still an edit that a late association must respect.
    this.selections.set(id, { ids: ids && [...ids] });
    this.persist(id);
    if (this.dirty.size && !this.retry) this.retry = setTimeout(() => this.flush(), 250);
    this.publish();
  }

  saveDraft(accountId: string, id: string | null, value: string, revision?: string) {
    if (accountId !== this.owner || !writeChatDraft(accountId, id, value, revision, this.selection(id)?.ids)) return false;
    this.dirty.delete(id);
    if (id === null) this.draftRevision = revision;
    return true;
  }

  editDraft(accountId: string | null) {
    // The next keystroke owns the selection even before the debounced write.
    if (this.owner === accountId) {
      this.dirty.delete(null);
      this.draftRevision = undefined;
    }
  }

  moveDraft(accountId: string | null, sessionId: string) {
    const selection = this.selections.get(null);
    if (!accountId || this.owner !== accountId || !selection) return;
    // An explicit reset also takes precedence over the earlier receipt.
    this.selections.set(sessionId, selection);
    this.selections.delete(null);
    this.dirty.delete(null);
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
      this.publish();
    } else this.forget(null);
  }

  forget(id: string | null) {
    this.dirty.delete(id);
    if (this.selections.delete(id)) this.publish();
  }

  consumeDraft(accountId: string, revision: string) {
    if (this.owner !== accountId || this.draftRevision !== revision) return;
    this.draftRevision = undefined;
    this.forget(null);
  }

  acceptDraft(sessionId: string, receipt?: { accountId: string | null; targets?: string[] }) {
    // A recovered receipt can predate the current editor and any later session edits.
    if (!receipt?.accountId || receipt.accountId !== this.owner || receipt.targets === undefined || this.selection(sessionId)) return;
    this.select(sessionId, validTargetIds(receipt.targets) ? receipt.targets : []);
  }
}
