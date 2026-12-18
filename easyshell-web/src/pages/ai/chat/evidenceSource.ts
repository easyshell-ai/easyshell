import { createContext, useEffect, useState, useSyncExternalStore } from 'react';
import { getSessionEpoch, subscribeSessionEpoch } from '../../../api/request';
import type { BlockReference } from '../../../api/chatEvidence';

export type EvidenceSource =
  | { incidentRef: string; zone?: string; reviewSessionId?: string }
  | { block: BlockReference }
  | { originalSession: string };

export const OpenEvidence = createContext<((source: EvidenceSource, opener: HTMLElement) => void) | null>(null);

/** Results belong to the exact request and account, even during a slow drawer transition. */
export function useEvidenceRead<T>(load: (signal: AbortSignal) => Promise<T>, enabled = true, retain?: (data: T) => boolean) {
  const epoch = useSyncExternalStore(subscribeSessionEpoch, getSessionEpoch);
  const [revision, setRevision] = useState(0);
  const [result, setResult] = useState<{ load: typeof load; revision: number; epoch: number; data?: T; cause?: unknown }>();
  const current = result?.epoch === epoch && result.load === load && result.revision === revision ? result : undefined;
  const shouldRead = enabled && !(current?.data && retain?.(current.data));
  useEffect(() => {
    if (!shouldRead) return;
    const controller = new AbortController();
    const settle = (data?: T, cause?: unknown) => {
      if (!controller.signal.aborted && epoch === getSessionEpoch()) setResult({ load, revision, epoch, data, cause });
    };
    void load(controller.signal).then(settle, cause => settle(undefined, cause));
    return () => controller.abort();
  }, [load, shouldRead, epoch, revision]);
  return {
    data: current?.data,
    loading: enabled && !current,
    error: !!current && current.data == null,
    cause: current?.cause,
    reload: () => setRevision(previous => previous + 1),
  };
}
