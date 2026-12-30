import { newIdempotencyKey } from './idempotencyKey';

const PREFIX = 'easyshell.chat.draft:';
const MAX_LENGTH = 32_000;
const revisionId = /^[a-f\d]{8}-(?:[a-f\d]{4}-){3}[a-f\d]{12}$/i;

export interface ChatDraft {
  value: string;
  revision: string;
  targetIds?: string[] | null;
  attachmentIds?: string[];
}

// Session IDs are strings, project IDs are numbers and global drafts use null.
export type DraftSlot = string | number | null;

export function validIds(ids: unknown): ids is string[] {
  return Array.isArray(ids) && ids.every(id => typeof id === 'string' && id.length > 0);
}

// sessionStorage supplies the tab boundary and survives reload. JSON keeps a new
// conversation (null) distinct from every possible server session identifier.
function draftKey(accountId: string, slot: DraftSlot) {
  return PREFIX + JSON.stringify([accountId, slot]);
}

// Keep failed writes across route unmounts. A retry cannot replace a newer record.
type DeferredWrite = { previous: string | null; value: string | null; afterCommit?: () => void };
const deferred = new Map<string, DeferredWrite>();
let retry: ReturnType<typeof setTimeout> | undefined;

function commit(key: string, value: string | null) {
  if (value === null) sessionStorage.removeItem(key);
  else sessionStorage.setItem(key, value);
  const edit = deferred.get(key);
  deferred.delete(key);
  edit?.afterCommit?.();
}

export function flushChatDrafts() {
  clearTimeout(retry);
  retry = undefined;
  for (const [key, edit] of deferred) {
    try {
      if (sessionStorage.getItem(key) === edit.previous) commit(key, edit.value);
      else deferred.delete(key);
    } catch { /* Retry on the next lifecycle boundary. */ }
  }
}

function readRecord(accountId: string, slot: DraftSlot) {
  try {
    const key = draftKey(accountId, slot);
    const edit = deferred.get(key);
    const stored = sessionStorage.getItem(key);
    const draft = JSON.parse((edit && edit.previous === stored ? edit.value : stored) ?? 'null');
    if (!accountId || draft?.accountId !== accountId || draft.sessionId !== (typeof slot === 'string' ? slot : null)
      || (draft.workspaceClusterId ?? null) !== (typeof slot === 'number' ? slot : null)) return null;
    const targetIds: ChatDraft['targetIds'] = draft.targetIds == null || validIds(draft.targetIds) ? draft.targetIds : [];
    const text: ChatDraft | null = typeof draft.value === 'string' && draft.value.length <= MAX_LENGTH
      && typeof draft.revision === 'string' && revisionId.test(draft.revision)
      ? { value: draft.value, revision: draft.revision, targetIds,
        attachmentIds: validIds(draft.attachmentIds) ? draft.attachmentIds : undefined } : null;
    return { text, targetIds };
  } catch { return null; }
}

export function readChatDraft(accountId: string, slot: DraftSlot) {
  const saved = readRecord(accountId, slot)?.text ?? null;
  if (typeof slot === 'string') return saved;
  // Before project slots existed, only an exact pending receipt could identify a project draft.
  const pending = pendingChatDraft();
  if (pending?.accountId !== accountId || pending.sessionId || !pending.workspaceClusterId || !pending.revision) return saved;
  if (slot === null && saved?.revision === pending.revision) return null;
  if (slot !== pending.workspaceClusterId || saved) return saved;
  const legacy = readRecord(accountId, null)?.text;
  return legacy?.revision === pending.revision ? legacy : null;
}

export function readSessionTargets(accountId: string, sessionId: string) {
  return readRecord(accountId, sessionId)?.targetIds;
}

export function writeChatDraft(accountId: string, slot: DraftSlot, value: string, revision?: string,
  targetIds?: string[] | null, attachmentIds?: string[]): boolean {
  if (!accountId) return false;
  const key = draftKey(accountId, slot);
  const sessionId = typeof slot === 'string' ? slot : null;
  const workspaceClusterId = typeof slot === 'number' ? slot : undefined;
  try {
    let record: string | null = null;
    // Attachment-only submissions pin an empty editor to a specific receipt.
    if (!value && revision === undefined) {
      // Session scope outlives the text; new-chat scope belongs only to the draft.
      if (sessionId && targetIds !== undefined) record = JSON.stringify({ accountId, sessionId, targetIds });
    } else {
      const id = revision ?? newIdempotencyKey();
      if (!revisionId.test(id)) return false;
      record = JSON.stringify({ accountId, sessionId, workspaceClusterId, value: value.slice(0, MAX_LENGTH),
        revision: id, targetIds, attachmentIds });
    }
    try { commit(key, record); }
    catch {
      deferred.set(key, { previous: sessionStorage.getItem(key), value: record, afterCommit: deferred.get(key)?.afterCommit });
      retry ??= setTimeout(flushChatDrafts, 250);
      return false;
    }
    return true;
  } catch { return false; }
}

// Retire the old revision only after the destination survives a reload.
export function finishDraftMove(accountId: string, from: DraftSlot, revision: string, to: string) {
  const retire = () => consumeChatDraft(accountId, from, revision);
  const edit = deferred.get(draftKey(accountId, to));
  if (!edit) return retire();
  edit.afterCommit = retire;
  flushChatDrafts();
}

type ReceiptListener = (accountId: string, slot: DraftSlot, revision: string) => void;
const receipts = new Set<ReceiptListener>();

export function subscribeDraftReceipts(listener: ReceiptListener) {
  receipts.add(listener);
  return () => { receipts.delete(listener); };
}

// A pending command can outlive its originating editor. Even if it settled
// during navigation, notify only readers of the exact submitted revision.
export function consumeChatDraft(accountId: string, slot: DraftSlot, revision: string) {
  const saved = readChatDraft(accountId, slot);
  if (saved?.revision === revision && !writeChatDraft(accountId, slot, '', undefined, saved.targetIds)) flushChatDrafts();
  receipts.forEach(listener => listener(accountId, slot, revision));
}

export function migratePendingProject(accountId: string) {
  const pending = pendingChatDraft();
  if (pending?.accountId !== accountId || pending.sessionId || !pending.workspaceClusterId || !pending.revision) return;
  const prior = readRecord(accountId, null)?.text;
  if (prior?.revision !== pending.revision) return;
  if (!readRecord(accountId, pending.workspaceClusterId)?.text) {
    writeChatDraft(accountId, pending.workspaceClusterId, prior.value, prior.revision, prior.targetIds, prior.attachmentIds);
  }
  writeChatDraft(accountId, null, '');
}

// A legacy draft can lack the scope held by its exact pending submission.
// The API verifies the owner and association independently before settlement.
export function pendingChatDraft() {
  try {
    const marker = JSON.parse(sessionStorage.getItem('easyshell-chat-submission') ?? 'null');
    if (!marker?.generation || marker.generation !== sessionStorage.getItem('easyshell-chat-submission-generation')
      || typeof marker.accountId !== 'string' || !marker.accountId
      || typeof marker.key !== 'string' || !revisionId.test(marker.key)
      || (marker.draftRevision !== undefined && (typeof marker.draftRevision !== 'string' || !revisionId.test(marker.draftRevision)))
      || (marker.requestedSessionId != null && (typeof marker.requestedSessionId !== 'string' || !marker.requestedSessionId))) return null;
    return {
      accountId: marker.accountId as string, sessionId: (marker.requestedSessionId ?? null) as string | null,
      revision: marker.draftRevision as string | undefined,
      workspaceClusterId: Number.isSafeInteger(marker.workspaceClusterId) ? marker.workspaceClusterId as number : undefined,
      targetIds: marker.requestedSessionId || marker.targetAgentIds === undefined ? undefined
        : validIds(marker.targetAgentIds) ? marker.targetAgentIds : [],
    };
  } catch { return null; }
}

export function clearChatDrafts(accountId?: string): void {
  const prefix = accountId ? `${PREFIX}[${JSON.stringify(accountId)},` : PREFIX;
  for (const key of deferred.keys()) if (key.startsWith(prefix)) deferred.delete(key);
  try {
    for (let i = sessionStorage.length - 1; i >= 0; i--) {
      const key = sessionStorage.key(i);
      if (key?.startsWith(prefix)) sessionStorage.removeItem(key);
    }
  } catch { /* Logout also invalidates the in-memory owner. */ }
  if (accountId) return;
  // The old shared text and revision were separate writes with no owner. Never
  // hydrate them into a signed-in account, even if a submission marker exists.
  try {
    localStorage.removeItem('easyshell.chat.draft');
    localStorage.removeItem('easyshell.chat.draft-revision');
    for (let i = localStorage.length - 1; i >= 0; i--) {
      const key = localStorage.key(i);
      if (key?.startsWith(PREFIX)) localStorage.removeItem(key);
    }
  } catch { /* Legacy storage may be disabled independently. */ }
}
