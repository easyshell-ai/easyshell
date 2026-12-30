import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type SetStateAction } from 'react';
import { getSessionEpoch } from '../api/request';
import { finishDraftMove, flushChatDrafts, readChatDraft, subscribeDraftReceipts, writeChatDraft, type DraftSlot } from '../utils/chatDraft';
import { newIdempotencyKey } from '../utils/idempotencyKey';
import type { ChatTargetPreferences } from './chatTargetPreferences';

type Editor = {
  epoch: number;
  accountId: string | null;
  slot: DraftSlot;
  value: string;
  version: number;
  revision?: string;
  baseRevision?: string;
  dirty: boolean;
  transient: boolean;
};

function open(epoch: number, accountId: string | null, slot: DraftSlot, version: number): Editor {
  const saved = accountId ? readChatDraft(accountId, slot) : null;
  return { epoch, accountId, slot, version, value: saved?.value ?? '', revision: saved?.revision,
    dirty: false, transient: false };
}

export function useChatComposerDraft(epoch: number, accountId: string | null, sessionId: string | null, initialSlot: DraftSlot,
  targets: ChatTargetPreferences) {
  const [input, setInput] = useState(() => open(epoch, accountId, initialSlot, 0));
  const editor = useRef(input);
  const getDraft = useCallback((): Readonly<Editor> => editor.current, []);
  const persisted = useRef<{ draft: Editor; revision?: string } | null>(null);
  const unverified = useRef(new Map<DraftSlot, Editor>());
  const publish = useCallback((next: Editor) => {
    editor.current = next;
    setInput(next);
  }, []);
  const flush = useCallback((draft: Editor) => {
    if (draft.epoch !== getSessionEpoch() || draft.transient || !draft.dirty || persisted.current?.draft === draft) return;
    let revision = draft.revision;
    if (draft.accountId && draft.value && !revision) {
      try { revision = newIdempotencyKey(); } catch { /* Keep this edit in memory. */ }
    }
    if (!draft.accountId || targets.accountId !== draft.accountId || (draft.value && !revision)) {
      unverified.current.set(draft.slot, draft);
      return;
    }
    targets.saveDraft(draft.accountId, draft.slot, draft.value, revision);
    persisted.current = { draft, revision };
    unverified.current.delete(draft.slot);
  }, [targets]);

  const openEditor = useCallback((previous: Editor, slot: DraftSlot) => {
    const local = unverified.current.get(slot);
    const next = local ? { ...local, accountId: previous.accountId, version: previous.version + 1 }
      : open(previous.epoch, previous.accountId, slot, previous.version + 1);
    targets.openDraft(slot, next.revision);
    return next;
  }, [targets]);

  const detachDraft = useCallback(() => {
    const previous = editor.current;
    flush(previous);
    publish({ epoch: previous.epoch, accountId: previous.accountId, slot: previous.slot, version: previous.version + 1,
      value: '', transient: false, dirty: false });
  }, [flush, publish]);

  // Select synchronously: callers can select a session and apply a starter in
  // the same event. A superseded debounce must never write to the next editor.
  const selectDraft = useCallback((slot: DraftSlot, associate = false) => {
    const previous = editor.current;
    if (previous.epoch !== getSessionEpoch()) return;
    if (previous.slot === slot) return;
    const destination = associate && typeof slot === 'string' && typeof previous.slot !== 'string'
      && previous.dirty && previous.value && !previous.transient ? openEditor(previous, slot) : null;
    if (typeof slot === 'string' && destination && !destination.dirty && !destination.value) {
      // A new session was assigned while the user was typing their next message.
      // Only this handoff can move an edit; explicit navigation always selects.
      // The last successful save may precede the final keystroke.
      const saved = persisted.current;
      const source = saved?.draft === previous ? saved.revision : previous.baseRevision ?? previous.revision;
      const moved = { ...destination, value: previous.value, dirty: true };
      targets.moveDraft(previous.accountId, previous.slot, slot);
      flush(moved);
      if (source && previous.accountId) finishDraftMove(previous.accountId, previous.slot, source, slot);
      unverified.current.delete(previous.slot);
      publish(moved);
      return;
    }
    flush(previous);
    publish(destination ?? openEditor(previous, slot));
  }, [flush, openEditor, publish, targets]);

  useLayoutEffect(() => {
    const previous = editor.current;
    if (previous.epoch !== epoch || (previous.accountId && previous.accountId !== accountId)) {
      unverified.current.clear();
      persisted.current = null;
      publish(open(epoch, accountId, sessionId ?? initialSlot, previous.version + 1));
    } else if (previous.accountId !== accountId) {
      // Initial verification is not a user edit. Preserve text typed during
      // lookup and allow same-draft upload metadata to finish restoring.
      for (const local of unverified.current.values()) {
        if (local.slot !== previous.slot) flush({ ...local, accountId });
      }
      publish(previous.dirty || previous.transient
        ? { ...previous, accountId } : open(epoch, accountId, previous.slot, previous.version));
    }
    // Mounting a restored stream or adopting a server-assigned session does not
    // necessarily pass through the explicit navigation handlers.
    if (sessionId) selectDraft(sessionId);
    const current = editor.current;
    if (accountId && current.revision) targets.openDraft(current.slot, current.revision);
  }, [accountId, epoch, flush, initialSlot, publish, selectDraft, sessionId, targets]);

  useEffect(() => {
    if (!input.dirty || input.transient) return;
    const timer = window.setTimeout(() => { if (input === editor.current) flush(input); }, 250);
    return () => window.clearTimeout(timer);
  }, [input, flush]);

  useEffect(() => {
    // The final keystroke may still be batched when the tab or route closes.
    const persist = () => {
      flush(editor.current);
      flushChatDrafts();
    };
    window.addEventListener('pagehide', persist);
    return () => {
      window.removeEventListener('pagehide', persist);
      persist();
    };
  }, [flush]);

  const view = useMemo(() => ({ epoch, accountId, sessionId, slot: input.slot }), [epoch, accountId, sessionId, input.slot]);
  const visible = useRef<typeof view | null>(view);
  useLayoutEffect(() => {
    visible.current = view;
    return () => { visible.current = null; };
  }, [view]);
  const isCurrentEditor = useCallback(() => view === visible.current && view.epoch === getSessionEpoch(), [view]);
  const edit = useCallback((update: SetStateAction<string>, transient?: boolean) => {
    const prior = editor.current;
    if (!isCurrentEditor()) return;
    const value = typeof update === 'function' ? update(prior.value) : update;
    const version = prior.version + 1;
    if (!(transient ?? prior.transient)) targets.editDraft(prior.accountId, prior.slot);
    const baseRevision = persisted.current?.draft === prior ? persisted.current.revision : prior.revision ?? prior.baseRevision;
    publish({ ...prior, value, version, revision: undefined, baseRevision, dirty: true,
      transient: !!value && (transient ?? prior.transient) });
    return version;
  }, [isCurrentEditor, publish, targets]);
  const setInputValue = useCallback((update: SetStateAction<string>) => edit(update), [edit]);
  const setTransientInputValue = useCallback((value: string) => {
    const version = edit(value, true);
    return () => {
      const current = editor.current;
      if (current.version === version && current.transient && current.epoch === getSessionEpoch()) {
        publish({ ...current, value: '', version: current.version + 1, dirty: false, transient: false });
      }
    };
  }, [edit, publish]);

  // A hidden ordinary submission remains recoverable until its exact receipt.
  // Neither the blank controlled input nor the previous debounce owns the record.
  const pinDraft = useCallback((revision: string | undefined, hide: boolean) => {
    const prior = editor.current;
    const saved = { ...prior, revision, dirty: true };
    flush(saved);
    flushChatDrafts();
    publish({ ...saved, dirty: false, ...(hide ? { value: '', version: prior.version + 1, transient: false } : {}) });
  }, [flush, publish]);

  const restoreDraft = useCallback((value: string, transient = false) => {
    const current = editor.current;
    // Rejection reveals a pinned record; it is not an edit. In particular it
    // must not schedule a write over another editor's more recent revision.
    const saved = current.accountId ? readChatDraft(current.accountId, current.slot) : null;
    if (saved && current.revision && saved.revision !== current.revision) {
      targets.openDraft(current.slot, saved.revision);
      publish({ ...current, value: saved.value, revision: saved.revision, version: current.version + 1 });
      return false;
    }
    publish({ ...current, value, transient, version: current.version + 1 });
    return true;
  }, [publish, targets]);

  useLayoutEffect(() => subscribeDraftReceipts((owner, session, revision) => {
    const current = editor.current;
    if (current.epoch !== getSessionEpoch() || current.accountId !== owner) return;
    if (session === current.slot && current.revision === revision) {
      publish({ ...current, revision: undefined, baseRevision: undefined, value: '', dirty: false, version: current.version + 1 });
    }
  }), [publish]);

  const forgetDraft = useCallback((id: string) => {
    const current = editor.current;
    if (current.slot === id) publish(openEditor(current, null));
    if (current.accountId) writeChatDraft(current.accountId, id, '');
    unverified.current.delete(id);
  }, [openEditor, publish]);

  return { draftSlot: input.slot, inputValue: input.value, inputVersion: input.version, inputRevision: input.revision, getDraft, setInputValue, setTransientInputValue,
    selectDraft, detachDraft, pinDraft, restoreDraft, forgetDraft, isCurrentEditor };
}
