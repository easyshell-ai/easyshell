import { createContext } from 'react';
import type { ReadFailure } from '../../../api/readFailure';
import type { Receipt } from './businessReceiptRead';

export const retryDelays = [2000, 4000, 8000, 15000, 30000];
const sampleDelays = [5000, 10000, 15000, 30000, 60000];

/** Only rejection criteria and budgets survive withdrawal. A mounted reader owns all display data. */
function receiptGuard() {
  let newest: number | null = null;
  let submittedVersion: number | undefined;
  let setupId: string | undefined;
  let failures = 0;
  let lookups = 0;
  let samples = 0;
  let stopped: ReadFailure | undefined;

  return {
    get newest() { return newest; },
    get stopped() { return stopped; },
    refresh() {
      failures = lookups = samples = 0;
      stopped = undefined;
    },
    accept(next: Receipt) {
      // Another rendering of this submission may have advanced the floor during the GET.
      if (newest != null && (next.version == null || next.version < newest)) throw new Error('Older receipt');
      if (next.submittedVersion != null) {
        if ((submittedVersion != null && submittedVersion !== next.submittedVersion)
          || (setupId && setupId !== next.session)) throw new Error('Changed setup');
        submittedVersion = next.submittedVersion;
        setupId ??= next.session;
      }
      newest = next.version ?? null;
      failures = 0;
      // Exhausting a successful poll series ends its timer, not verification on re-entry.
      if (next.setupPending) return retryDelays[lookups++];
      if (next.live) return 5000;
      if (next.enabled && next.monitoring && next.monitoring.activeRules > next.monitoring.sampledRules) {
        return sampleDelays[samples++];
      }
    },
    fail(reason: ReadFailure) {
      const delay = reason === 'temporary' ? retryDelays[failures++] : undefined;
      if (delay == null) stopped = reason;
      return delay;
    },
  };
}

/** One store per navigation, never shared across chat visits or account generations. */
export function receiptGuards(scope: string) {
  const entries = new Map<string, ReturnType<typeof receiptGuard>>();
  return {
    scope,
    stopped: (identity: string) => entries.get(identity)?.stopped,
    forReceipt(identity: string) {
      let entry = entries.get(identity);
      if (!entry) {
        entry = receiptGuard();
        entries.set(identity, entry);
      }
      return entry;
    },
  };
}

export const ReceiptGuards = createContext<ReturnType<typeof receiptGuards> | null>(null);
