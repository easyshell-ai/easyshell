import { useLayoutEffect, useState } from 'react';
import type { AiChatQueueItem } from '../../../api/ai';
import type { QueueSendNowGate } from './queueSendNow';

/** Only event handlers and committed effects acquire a gate. Late completions release their own gate. */
function createView(key: string, epoch: number) {
  let controller: AbortController | undefined;
  let evidence = 0;
  let reconcile = false;
  const gate: QueueSendNowGate = { inFlight: { current: false }, confirming: { current: false } };
  return {
    key, epoch, gate,
    activate() {
      const owner = new AbortController();
      controller = owner;
      return () => owner.abort();
    },
    active: () => !!controller && !controller.signal.aborted,
    signal: () => controller!.signal,
    busy: () => gate.inFlight.current || gate.confirming.current,
    setSending(value: boolean) { gate.inFlight.current = value; },
    setConfirming(value: boolean) { gate.confirming.current = value; },
    changed() { evidence++; },
    evidence: () => evidence,
    requestCheck() { reconcile = true; },
    takeCheck() {
      const requested = reconcile;
      reconcile = false;
      return requested;
    },
  };
}

export function useDeliveryView(epoch: number, session: string | null, view: number, location: string) {
  const key = JSON.stringify([epoch, session, view, location]);
  const [owner, setOwner] = useState(() => createView(key, epoch));
  const [queuedMessages, setQueuedMessages] = useState<AiChatQueueItem[]>([]);
  const [editingQueue, setEditingQueue] = useState<AiChatQueueItem | null>(null);
  const [queueDraft, setQueueDraft] = useState('');
  const [queueActionPending, setQueueActionPending] = useState(false);
  // Reset before children render. Returning to the same session creates a fresh owner.
  if (owner.key !== key) {
    setOwner(createView(key, epoch));
    setQueuedMessages([]);
    setEditingQueue(null);
    setQueueDraft('');
    setQueueActionPending(false);
  }
  useLayoutEffect(() => owner.activate(), [owner]);
  return { deliveryView: owner, queuedMessages, setQueuedMessages, editingQueue, setEditingQueue,
    queueDraft, setQueueDraft, queueActionPending, setQueueActionPending };
}
