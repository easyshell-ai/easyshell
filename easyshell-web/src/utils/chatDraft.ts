import { newIdempotencyKey } from './idempotencyKey';

const PREFIX = 'easyshell.chat.draft:';
const MAX_LENGTH = 32_000;
const revisionId = /^[a-f\d]{8}-(?:[a-f\d]{4}-){3}[a-f\d]{12}$/i;

export interface ChatDraft {
  value: string;
  revision: string;
  targetIds?: string[] | null;
}

export function validTargetIds(ids: unknown): ids is string[] {
  return Array.isArray(ids) && ids.every(id => typeof id === 'string' && id.length > 0);
}

// sessionStorage supplies the tab boundary and survives reload. JSON keeps a new
// conversation (null) distinct from every possible server session identifier.
function draftKey(accountId: string, sessionId: string | null) {
  return PREFIX + JSON.stringify([accountId, sessionId]);
}

export function readChatDraft(accountId: string, sessionId: string | null): ChatDraft | null {
  try {
    const draft = JSON.parse(sessionStorage.getItem(draftKey(accountId, sessionId)) ?? 'null');
    if (!accountId || draft?.accountId !== accountId || draft.sessionId !== sessionId
      || typeof draft.value !== 'string' || draft.value.length > MAX_LENGTH
      || typeof draft.revision !== 'string' || !revisionId.test(draft.revision)) return null;
    const result: ChatDraft = { value: draft.value, revision: draft.revision };
    if (sessionId === null && draft.targetIds !== undefined) {
      result.targetIds = draft.targetIds === null || validTargetIds(draft.targetIds) ? draft.targetIds : [];
    }
    return result;
  } catch { return null; }
}

export function writeChatDraft(accountId: string, sessionId: string | null, value: string, revision?: string, targetIds?: string[] | null): boolean {
  if (!accountId) return false;
  try {
    const key = draftKey(accountId, sessionId);
    // Attachment-only submissions pin an empty editor to a specific receipt.
    if (!value && revision === undefined) sessionStorage.removeItem(key);
    else {
      const id = revision ?? newIdempotencyKey();
      if (!revisionId.test(id)) return false;
      sessionStorage.setItem(key, JSON.stringify({ accountId, sessionId, value: value.slice(0, MAX_LENGTH), revision: id,
        targetIds: sessionId === null ? targetIds : undefined }));
    }
    return true;
  } catch { return false; }
}

type ReceiptListener = (accountId: string, sessionId: string | null, revision: string) => void;
const receipts = new Set<ReceiptListener>();

export function subscribeDraftReceipts(listener: ReceiptListener) {
  receipts.add(listener);
  return () => { receipts.delete(listener); };
}

// A pending command can outlive its originating editor. Even if it settled
// during navigation, notify only readers of the exact submitted revision.
export function consumeChatDraft(accountId: string, sessionId: string | null, revision: string) {
  if (readChatDraft(accountId, sessionId)?.revision === revision) writeChatDraft(accountId, sessionId, '');
  receipts.forEach(listener => listener(accountId, sessionId, revision));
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
      targetIds: marker.requestedSessionId || marker.targetAgentIds === undefined ? undefined
        : validTargetIds(marker.targetAgentIds) ? marker.targetAgentIds : [],
    };
  } catch { return null; }
}

export function clearChatDrafts(accountId?: string): void {
  const prefix = accountId ? `${PREFIX}[${JSON.stringify(accountId)},` : PREFIX;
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
