import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type SetStateAction } from 'react';
import { getSessionEpoch } from '../api/request';
import { consumeChatDraft, readChatDraft, subscribeDraftReceipts, writeChatDraft } from '../utils/chatDraft';
import { newIdempotencyKey } from '../utils/idempotencyKey';
import type { ChatTargetPreferences } from './chatTargetPreferences';

type Session = string | null;
type Editor = {
  epoch: number;
  accountId: string | null;
  sessionId: Session;
  value: string;
  version: number;
  revision?: string;
  baseRevision?: string;
  dirty: boolean;
  transient: boolean;
};

function open(epoch: number, accountId: string | null, sessionId: Session, version: number): Editor {
  const saved = accountId ? readChatDraft(accountId, sessionId) : null;
  return { epoch, accountId, sessionId, version, value: saved?.value ?? '', revision: saved?.revision,
    dirty: false, transient: false };
}

export function useChatComposerDraft(epoch: number, accountId: string | null, sessionId: Session, initialSession: Session,
  targets: ChatTargetPreferences) {
  const [input, setInput] = useState(() => open(epoch, accountId, initialSession, 0));
  const editor = useRef(input);
  const getDraft = useCallback((): Readonly<Editor> => editor.current, []);
  const persisted = useRef<{ draft: Editor; revision?: string } | null>(null);
  // Keep typing and session switches usable while identity resolves or storage is full.
  const unsaved = useRef(new Map<Session, Editor & { targetIds?: string[] | null; movedFrom?: string }>());
  const publish = useCallback((next: Editor) => {
    editor.current = next;
    setInput(next);
  }, []);
  const flush = useCallback((draft: Editor, movedFrom = unsaved.current.get(draft.sessionId)?.movedFrom) => {
    if (draft.epoch !== getSessionEpoch() || draft.transient || !draft.dirty || persisted.current?.draft === draft) return;
    let revision = draft.revision;
    if (draft.accountId && draft.value && !revision) {
      try { revision = newIdempotencyKey(); } catch { /* Keep this edit in memory. */ }
    }
    const saved = draft.accountId && (!draft.value || revision)
      && targets.saveDraft(draft.accountId, draft.sessionId, draft.value, revision);
    if (saved) {
      persisted.current = { draft, revision };
      unsaved.current.delete(draft.sessionId);
      // Retire the source only after the destination write, including a retry.
      if (movedFrom && draft.accountId) consumeChatDraft(draft.accountId, null, movedFrom);
    } else {
      unsaved.current.set(draft.sessionId, { ...draft, revision, movedFrom,
        targetIds: draft.sessionId === null && draft.accountId ? targets.get(null).ids : undefined });
    }
  }, [targets]);

  const openEditor = useCallback((previous: Editor, session: Session) => {
    const local = unsaved.current.get(session);
    const next = local ? { ...local, accountId: previous.accountId, version: previous.version + 1 }
      : open(previous.epoch, previous.accountId, session, previous.version + 1);
    if (session === null) targets.openDraft(next.revision, local?.targetIds);
    return next;
  }, [targets]);

  // Select synchronously: callers can select a session and apply a starter in
  // the same event. A superseded debounce must never write to the next editor.
  const selectDraft = useCallback((nextSession: Session, associate = false) => {
    const previous = editor.current;
    if (previous.epoch !== getSessionEpoch()) return;
    if (previous.sessionId === nextSession) {
      // An empty editor on a new route is not the hidden, submitted revision.
      if (nextSession === null && !previous.value && !previous.dirty) {
        targets.openDraft();
        publish({ ...previous, revision: undefined, baseRevision: undefined, version: previous.version + 1 });
      }
      return;
    }
    const destination = associate && nextSession && !previous.sessionId && previous.dirty && previous.value && !previous.transient
      ? openEditor(previous, nextSession) : null;
    if (nextSession && destination && !destination.dirty && !destination.value) {
      // A new session was assigned while the user was typing their next message.
      // Only this handoff can move an edit; explicit navigation always selects.
      // The last successful save may precede the final keystroke.
      const saved = persisted.current;
      const source = saved?.draft === previous ? saved.revision : previous.baseRevision ?? previous.revision;
      const moved = { ...destination, value: previous.value, dirty: true };
      targets.moveDraft(previous.accountId, nextSession);
      flush(moved, source);
      unsaved.current.delete(null);
      publish(moved);
      return;
    }
    flush(previous);
    publish(destination ?? openEditor(previous, nextSession));
  }, [flush, openEditor, publish, targets]);

  useLayoutEffect(() => {
    const previous = editor.current;
    if (previous.epoch !== epoch || (previous.accountId && previous.accountId !== accountId)) {
      unsaved.current.clear();
      persisted.current = null;
      publish(open(epoch, accountId, sessionId, previous.version + 1));
    } else if (previous.accountId !== accountId) {
      // Initial verification is not a user edit. Preserve text typed during
      // lookup and allow same-draft upload metadata to finish restoring.
      for (const local of unsaved.current.values()) {
        if (local.sessionId !== previous.sessionId) flush({ ...local, accountId });
      }
      publish(previous.dirty || previous.transient
        ? { ...previous, accountId } : open(epoch, accountId, previous.sessionId, previous.version));
    }
    // Mounting a restored stream or adopting a server-assigned session does not
    // necessarily pass through the explicit navigation handlers.
    if (sessionId) selectDraft(sessionId);
  }, [accountId, epoch, flush, publish, selectDraft, sessionId]);

  useEffect(() => {
    if (!input.dirty || input.transient) return;
    const timer = window.setTimeout(() => { if (input === editor.current) flush(input); }, 250);
    return () => window.clearTimeout(timer);
  }, [input, flush]);

  useEffect(() => {
    // The final keystroke may still be batched when the tab or route closes.
    const persist = () => {
      flush(editor.current);
      targets.flush();
    };
    window.addEventListener('pagehide', persist);
    return () => {
      window.removeEventListener('pagehide', persist);
      persist();
    };
  }, [flush, targets]);

  const view = useMemo(() => ({ epoch, accountId, sessionId }), [epoch, accountId, sessionId]);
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
    if (prior.sessionId === null && !(transient ?? prior.transient)) targets.editDraft(prior.accountId);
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
    publish({ ...saved, dirty: false, ...(hide ? { value: '', version: prior.version + 1, transient: false } : {}) });
  }, [flush, publish]);

  const restoreDraft = useCallback((value: string, transient = false) => {
    const current = editor.current;
    // Rejection reveals a pinned record; it is not an edit. In particular it
    // must not schedule a write over another editor's more recent revision.
    const saved = current.accountId ? readChatDraft(current.accountId, current.sessionId) : null;
    if (saved && current.revision && saved.revision !== current.revision && !unsaved.current.has(current.sessionId)) {
      if (current.sessionId === null) targets.openDraft(saved.revision);
      publish({ ...current, value: saved.value, revision: saved.revision, version: current.version + 1 });
      return false;
    }
    publish({ ...current, value, transient, version: current.version + 1 });
    return true;
  }, [publish, targets]);

  useLayoutEffect(() => subscribeDraftReceipts((owner, session, revision) => {
    const current = editor.current;
    if (current.epoch !== getSessionEpoch() || current.accountId !== owner) return;
    if (unsaved.current.get(session)?.revision === revision) unsaved.current.delete(session);
    if (session === current.sessionId && current.revision === revision) {
      publish({ ...current, revision: undefined, baseRevision: undefined, value: '', dirty: false, version: current.version + 1 });
    }
  }), [publish]);

  const forgetDraft = useCallback((id: string) => {
    const current = editor.current;
    if (current.sessionId === id) publish(openEditor(current, null));
    if (current.accountId) writeChatDraft(current.accountId, id, '');
    unsaved.current.delete(id);
  }, [openEditor, publish]);

  return { inputValue: input.value, inputVersion: input.version, inputRevision: input.revision, getDraft, setInputValue, setTransientInputValue,
    selectDraft, pinDraft, restoreDraft, forgetDraft, isCurrentEditor };
}
