import type { AiChatRequest } from '../types';
import { consumeChatDraft } from '../utils/chatDraft';
import { newIdempotencyKey } from '../utils/idempotencyKey';

export type FollowUpMode = 'queue' | 'steer';
export interface FollowUpDelivery {
  mode: FollowUpMode;
  revision: string;
  attachmentKeys: string[];
  request: AiChatRequest & { sessionId: string; deliveryKey: string };
}

// This is an editable draft's retry record, never an automatic outbox. The
// original endpoint and parameters must survive a lost response and reload.
const PREFIX = 'easyshell.chat.followup:';
const GENERATION = `${PREFIX}generation`;
const uuid = /^[a-f\d]{8}-(?:[a-f\d]{4}-){3}[a-f\d]{12}$/i;

export function clearDeliveries(accountId?: string) {
  const prefix = accountId ? `${PREFIX}[${JSON.stringify(accountId)},` : PREFIX;
  try {
    for (let i = sessionStorage.length - 1; i >= 0; i--) {
      const key = sessionStorage.key(i);
      if (key?.startsWith(prefix)) sessionStorage.removeItem(key);
    }
  } catch { /* Logout must still invalidate the in-memory view. */ }
}

export function deliveryStore(accountId: string, sessionId: string) {
  const key = `${PREFIX}${JSON.stringify([accountId, sessionId])}`;
  const read = (): FollowUpDelivery[] => {
    try {
      const saved = JSON.parse(sessionStorage.getItem(key) || 'null');
      if (!saved?.generation || saved.generation !== sessionStorage.getItem(GENERATION) || !Array.isArray(saved.items)) return [];
      return saved.items.filter((item: FollowUpDelivery) => {
        const request = item?.request;
        return (item?.mode === 'queue' || item?.mode === 'steer') && typeof item.revision === 'string' && uuid.test(item.revision)
          && request?.sessionId === sessionId && typeof request.deliveryKey === 'string' && uuid.test(request.deliveryKey)
          && typeof request.message === 'string' && !!request.message.trim()
          && !request.cancelQuestion && request.connectorId === undefined && request.connectorQueryIds === undefined
          && !request.autoApprove && !request.incidentRef
          && Array.isArray(item.attachmentKeys) && item.attachmentKeys.every(id => typeof id === 'string')
          && (!request.attachmentIds || (Array.isArray(request.attachmentIds) && request.attachmentIds.every(id => typeof id === 'string')));
      });
    } catch { return []; }
  };
  const save = (items: FollowUpDelivery[]) => {
    if (!items.length) {
      sessionStorage.removeItem(key);
      return;
    }
    let generation = sessionStorage.getItem(GENERATION);
    if (!generation) {
      generation = newIdempotencyKey();
      sessionStorage.setItem(GENERATION, generation);
    }
    sessionStorage.setItem(key, JSON.stringify({ generation, items }));
  };
  return {
    read,
    add(item: FollowUpDelivery) { save([...read(), item]); },
    remove(deliveryKey: string) { save(read().filter(item => item.request.deliveryKey !== deliveryKey)); },
    // A receipt belongs to its frozen intent even if the originating editor
    // unmounted. Only a reader still showing this revision can consume its text.
    settle(delivery: FollowUpDelivery) {
      const saved = read();
      const match = saved.find(item => item.request.deliveryKey === delivery.request.deliveryKey
        && item.mode === delivery.mode && item.revision === delivery.revision);
      if (!match) return;
      save(saved.filter(item => item !== match));
      consumeChatDraft(accountId, sessionId, match.revision);
    },
    clear() {
      try { sessionStorage.removeItem(key); } catch { /* Deletion still retires the view. */ }
    },
  };
}
