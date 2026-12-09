import { useCallback, useEffect, useState } from 'react';
import { getAssetAppearance, getHostAppearances, type AssetAppearanceView, type HostAppearances } from '../api/inventoryAppearance';
import type { AssetTarget } from '../types/inventoryAppearance';

const emptyHosts: HostAppearances = { agents: {}, credentials: {} };

export function useHostAppearances() {
  const [appearances, setAppearances] = useState(emptyHosts);
  const [attempt, setAttempt] = useState(0);
  const reload = useCallback(() => setAttempt(value => value + 1), []);
  useEffect(() => {
    const controller = new AbortController();
    void (async () => {
      try {
        const result = await getHostAppearances(controller.signal);
        if (!controller.signal.aborted && result.code === 200 && result.data?.agents && result.data.credentials) {
          setAppearances(result.data);
        }
      } catch {
        // Preserve the last appearance snapshot; asset browsing remains available.
      }
    })();
    return () => controller.abort();
  }, [attempt]);
  return { appearances, reload };
}

export function useAssetAppearance(target: AssetTarget | null) {
  const kind = target?.kind;
  const id = target?.id;
  const key = kind === undefined ? null : `${kind}/${id}`;
  const [attempt, setAttempt] = useState(0);
  const [result, setResult] = useState<{ key: string; attempt: number; data?: AssetAppearanceView }>();
  const reload = useCallback(() => setAttempt(value => value + 1), []);

  useEffect(() => {
    if (!key || kind === undefined || id === undefined) return;
    const controller = new AbortController();
    const value = kind === 'agents' ? { kind, id: String(id) } : { kind, id: Number(id) };
    void (async () => {
      try {
        const response = await getAssetAppearance(value, controller.signal);
        if (!controller.signal.aborted) setResult({ key, attempt, data: response.code === 200 ? response.data : undefined });
      } catch {
        if (!controller.signal.aborted) setResult({ key, attempt });
      }
    })();
    return () => controller.abort();
  }, [attempt, id, key, kind]);

  const settled = key !== null && result?.key === key && result.attempt === attempt;
  return { data: settled ? result.data : undefined, failed: settled && !result.data, loading: key !== null && !settled, reload };
}
