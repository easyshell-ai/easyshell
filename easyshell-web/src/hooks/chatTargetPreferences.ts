import { migratePendingProject, pendingChatDraft, readChatDraft, readSessionTargets, validIds, writeChatDraft,
  type DraftSlot } from '../utils/chatDraft';

export type TargetSelection = { ids: string[] | null };
const LEGACY_PREFERENCES = 'easyshell-chat-target-preferences';

/** New-chat scope belongs to the editable draft, not the immutable submission receipt. */
export class ChatTargetPreferences {
  private readonly selections = new Map<DraftSlot, TargetSelection | undefined>();
  private readonly listeners = new Set<() => void>();
  private readonly revisions = new Map<DraftSlot, string>();
  private owner: string | null = null;

  get accountId() { return this.owner; }

  subscribe(listener: () => void) {
    this.listeners.add(listener);
    return () => { this.listeners.delete(listener); };
  }

  private publish() {
    this.listeners.forEach(listener => listener());
  }

  private persist(id: DraftSlot) {
    const account = this.owner;
    const selection = this.selections.get(id);
    if (!account || !selection) return false;
    const saved = readChatDraft(account, id);
    if (typeof id !== 'string' && (!saved || saved.revision !== this.revisions.get(id))) return false;
    return writeChatDraft(account, id, saved?.value ?? '', saved?.revision, selection.ids, saved?.attachmentIds);
  }

  reset() {
    this.owner = null;
    this.selections.clear();
    this.revisions.clear();
    try { sessionStorage.removeItem(LEGACY_PREFERENCES); } catch { /* Storage unavailable. */ }
    this.publish();
  }

  restore(accountId: string) {
    this.owner = accountId;
    migratePendingProject(accountId);
    const pending = pendingChatDraft();
    const slot = pending?.accountId === accountId && !pending.sessionId ? pending.workspaceClusterId ?? null : null;
    const draft = readChatDraft(accountId, slot);
    let migrated = true;
    let ids = draft?.targetIds;
    try {
      const stored = JSON.parse(sessionStorage.getItem(LEGACY_PREFERENCES) || 'null');
      if (stored?.accountId === accountId && Array.isArray(stored.sessions)) {
        // Migrate previously released drafts only when the stored revision still matches.
        if (draft && ids === undefined && stored.draft?.revision === draft.revision
          && validIds(stored.draft.ids)) {
          ids = stored.draft.ids;
        }
        for (const entry of stored.sessions) {
          if (!entry || typeof entry.sessionId !== 'string' || !entry.sessionId || entry.persistence !== 'session') continue;
          if (entry.ids !== null && !validIds(entry.ids)) continue;
          if (this.selection(entry.sessionId)) continue;
          this.selections.set(entry.sessionId, { ids: entry.ids });
          if (!this.persist(entry.sessionId)) migrated = false;
        }
      }
    } catch { /* Preferences are optional; verification already established the owner. */ }
    if (draft && ids === undefined && pending?.accountId === accountId && pending.revision === draft.revision) ids = pending.targetIds;
    if (draft && ids !== undefined) {
      this.revisions.set(slot, draft.revision);
      this.selections.set(slot, { ids });
      if (draft.targetIds === undefined && !this.persist(slot)) migrated = false;
    }
    if (migrated) {
      try { sessionStorage.removeItem(LEGACY_PREFERENCES); } catch { /* Storage unavailable. */ }
    }
    this.publish();
  }

  private selection(id: DraftSlot) {
    if (this.owner && !this.selections.has(id)) {
      const draft = typeof id === 'string' ? null : readChatDraft(this.owner, id);
      if (draft) this.revisions.set(id, draft.revision);
      const ids = typeof id === 'string' ? readSessionTargets(this.owner, id) : draft?.targetIds;
      this.selections.set(id, ids === undefined ? undefined : { ids });
    }
    return this.selections.get(id);
  }

  get(id: DraftSlot): TargetSelection {
    return this.selection(id) ?? { ids: null };
  }

  select(id: DraftSlot, ids: string[] | null) {
    // An explicit default is still an edit that a late association must respect.
    this.selections.set(id, { ids: ids && [...ids] });
    this.persist(id);
    this.publish();
  }

  saveDraft(accountId: string, id: DraftSlot, value: string, revision?: string) {
    if (accountId !== this.owner) return false;
    const saved = writeChatDraft(accountId, id, value, revision, this.selection(id)?.ids);
    if (typeof id !== 'string' && revision) this.revisions.set(id, revision);
    else this.revisions.delete(id);
    return saved;
  }

  editDraft(accountId: string | null, slot: DraftSlot) {
    // The next keystroke owns the selection even before the debounced write.
    if (this.owner === accountId) this.revisions.delete(slot);
  }

  moveDraft(accountId: string | null, slot: DraftSlot, sessionId: string) {
    const selection = this.selections.get(slot);
    if (!accountId || this.owner !== accountId || !selection) return;
    // An explicit reset also takes precedence over the earlier receipt.
    this.selections.set(sessionId, selection);
    this.forget(slot);
  }

  openDraft(slot: DraftSlot, revision?: string) {
    if (typeof slot === 'string' || (revision && this.revisions.get(slot) === revision)) return;
    this.forget(slot);
    if (revision) this.selection(slot);
    else this.selections.set(slot, undefined);
  }

  forget(id: DraftSlot) {
    this.revisions.delete(id);
    if (this.selections.delete(id)) this.publish();
  }

  consumeDraft(accountId: string, slot: DraftSlot, revision: string) {
    if (this.owner === accountId && this.revisions.get(slot) === revision) this.forget(slot);
  }

  acceptDraft(sessionId: string, receipt?: { accountId: string | null; targets?: string[] }) {
    // A recovered receipt can predate the current editor and any later session edits.
    if (!receipt?.accountId || receipt.accountId !== this.owner || receipt.targets === undefined || this.selection(sessionId)) return;
    this.select(sessionId, validIds(receipt.targets) ? receipt.targets : []);
  }
}
