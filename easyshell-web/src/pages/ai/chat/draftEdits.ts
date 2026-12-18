import {
  DraftConflict, DraftSelectionError, draftFields, getBusinessDraft, saveBusinessDraft,
  type BusinessDraft, type DraftFields,
} from '../../../api/businessDrafts';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import type { VerifiedSession } from '../../../contexts/verifiedSession';

export type EditState = 'draft' | 'saving' | 'saved' | 'failed' | 'conflict' | 'checking' | 'checkFailed' | 'verified'
  | DraftSelectionError['reason'];

// Remounts wait for the previous editor's final save. Only retain the version promise, never cached fields.
const draining = new Map<string, Promise<number>>();
const writeKey = (actor: VerifiedSession, draft: BusinessDraft) => `${actor.epoch}:${actor.userId}:${draft.type}:${draft.id}`;

export async function readAfterEdits(draft: BusinessDraft, actor: VerifiedSession, signal: AbortSignal) {
  const last = draining.get(writeKey(actor, draft));
  const version = last ? Math.max(await last, draft.version) : draft.version;
  if (signal.aborted || actor.epoch !== getSessionEpoch()) throw new DraftConflict();
  return getBusinessDraft({ ...draft, version }, signal);
}

/** One writer per mounted editor. Only an explicit reload replaces the form's initial values. */
export function draftEdits(initial: BusinessDraft, actor: VerifiedSession, sameOwner: () => boolean,
  report: (state: EditState, saved?: BusinessDraft) => void,
  replace: (next: BusinessDraft) => void, recheck: (expected: BusinessDraft) => void, close: (saved: BusinessDraft) => void) {
  let controller: AbortController;
  let writer: AbortController;
  let unsubscribe: () => void;
  let current = initial;
  let pending: DraftFields | undefined;
  let writing: Promise<void> | undefined;
  let timer: number | undefined;
  let changes = 0;
  let conflict = false;
  let failed = false;
  let checking = false;

  const canWrite = () => !writer.signal.aborted && getSessionEpoch() === actor.epoch && sameOwner();
  const active = () => !controller.signal.aborted && canWrite();
  const detach = () => {
    window.clearTimeout(timer);
    controller.abort();
    writer.abort();
    unsubscribe();
  };
  const onAccepted = (id: number) => {
    if (!active()) return;
    detach();
    recheck({ ...current, businessId: id });
  };
  const replaceWith = (next: BusinessDraft) => {
    if (!active()) return;
    detach();
    replace(next);
  };
  const check = async () => {
    if (!active()) throw new DraftConflict();
    const next = await getBusinessDraft(current, controller.signal);
    if (next.businessId != null || next.cancelled) replaceWith(next);
    if (!active()) throw new DraftConflict();
    return next;
  };

  const onConflict = async () => {
    if (!active()) return;
    conflict = true;
    report('conflict');
    // Only a terminal decision replaces local input without an explicit reload.
    await check().catch(() => undefined);
  };

  const write = async () => {
    try {
      while (canWrite() && pending) {
        const snapshot = pending;
        const saved = await saveBusinessDraft(current, snapshot, writer.signal).catch(error => {
          // A rejected selection consumed no version. The user may already have corrected it.
          if (error instanceof DraftSelectionError && pending !== snapshot) return;
          throw error;
        });
        if (!saved) continue;
        if (!canWrite()) return;
        if (saved.businessId != null || saved.cancelled) return replaceWith(saved);
        current = saved;
        if (pending === snapshot) pending = undefined;
      }
      if (active()) report('saved', current);
    } catch (error) {
      failed = true;
      if (!active()) return;
      if (error instanceof DraftConflict) return onConflict();
      report(error instanceof DraftSelectionError ? error.reason : 'failed');
    }
  };
  const persist = () => {
    if (pending && !writing && canWrite() && !conflict) {
      failed = false;
      if (active()) report('saving');
      writing = write().finally(() => { writing = undefined; });
    }
    return writing;
  };
  const flush = async () => {
    window.clearTimeout(timer);
    if (!active() || conflict) return false;
    await persist();
    return active() && !pending && !conflict;
  };
  const onEdit = (fields: DraftFields) => {
    if (!active()) return;
    changes++;
    if (conflict) return;
    failed = false;
    pending = draftFields(fields);
    if (fields.expectedGenerations) pending.expectedGenerations = { ...fields.expectedGenerations };
    report('saving');
    window.clearTimeout(timer);
    if (!writing) timer = window.setTimeout(() => { void flush(); }, 350);
  };
  const onCancel = async () => {
    if (!active() || checking) return;
    const revision = changes;
    if (!conflict && !await flush()) return;
    if (!active() || revision !== changes) return;
    detach();
    close(current);
  };
  const beforeSubmit = async () => {
    if (!active() || checking || conflict) throw new DraftConflict();
    checking = true;
    const revision = changes;
    try {
      if (!await flush() || !active() || changes !== revision) throw new DraftConflict();
      report('checking');
      try {
        const verified = await check();
        if (!active() || changes !== revision) throw new DraftConflict();
        if (verified.version !== current.version || verified.staleTargets) throw new DraftConflict();
        report('verified');
        return { id: verified.id, version: verified.version };
      } catch (error) {
        if (active() && changes === revision) {
          conflict = error instanceof DraftConflict;
          report(conflict ? 'conflict' : 'checkFailed');
        }
        throw error;
      }
    } finally {
      checking = false;
    }
  };
  const reload = async () => {
    if (!active() || checking || !conflict) return;
    checking = true;
    const revision = changes;
    report('checking');
    try {
      const next = await check();
      if (changes !== revision) throw new DraftConflict();
      replaceWith(next);
    } catch {
      if (active()) report('conflict');
    } finally {
      checking = false;
    }
  };
  const attach = () => {
    controller = new AbortController();
    writer = new AbortController();
    unsubscribe = subscribeSessionEpoch(detach);
    const leaving = () => {
      if (pending && !failed && !checking) void flush();
    };
    const visibility = () => {
      if (!active() || checking || writing) return;
      if (document.hidden) return leaving();
      // A second tab may have consumed the draft while this editor was in the background.
      const revision = changes;
      void check().then(next => {
        if (active() && revision === changes && !writing && next.version > current.version) {
          conflict = true;
          report('conflict');
        }
      }).catch(() => undefined);
    };
    document.addEventListener('visibilitychange', visibility);
    window.addEventListener('pagehide', leaving);
    return () => {
      document.removeEventListener('visibilitychange', visibility);
      window.removeEventListener('pagehide', leaving);
      window.clearTimeout(timer);
      controller.abort();
      if (!pending || failed || conflict || writer.signal.aborted) return detach();
      // React commits the next viewer before this microtask. An ordinary navigation drains the
      // existing writer; a changed account cancels it. Detached editors never report or submit.
      const key = writeKey(actor, initial);
      const drain = Promise.resolve().then(async () => {
        if (canWrite() && !failed) await persist();
        return current.version;
      }).finally(() => {
        detach();
        if (draining.get(key) === drain) draining.delete(key);
      });
      draining.set(key, drain);
    };
  };
  return { attach, flush, onEdit, beforeSubmit, onConflict, onAccepted, onCancel, reload };
}
