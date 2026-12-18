import { useCallback, useEffect, useMemo, useState } from 'react';
import { getClusterDetail, getClusterList } from '../api/cluster';
import { getSessionEpoch } from '../api/request';
import { useVerifiedSession } from '../contexts/verifiedSession';
import type { ClusterVO } from '../types';

/**
 * Optional cluster filter shared by host lists. Cluster membership is resolved only
 * for the selected cluster; search itself stays local and covers hostname/IP/Agent ID.
 */
export function useClusterFilter() {
  const session = useVerifiedSession();
  const epoch = session?.epoch ?? getSessionEpoch();
  const userId = session?.userId;
  const account = useMemo(() => ({ epoch, userId }), [epoch, userId]);
  const [catalog, setCatalog] = useState<{ account: typeof account; clusters: ClusterVO[] }>();
  const clusters = catalog?.account === account ? catalog.clusters : [];
  const [selection, setSelection] = useState<{ account: typeof account; id?: number }>();
  const clusterId = selection?.account === account ? selection.id : undefined;
  const setClusterId = useCallback((id?: number) => setSelection({ account, id }), [account]);
  const [attempt, setAttempt] = useState(0);
  const request = useMemo(() => ({ account, clusterId, attempt }), [account, clusterId, attempt]);
  const [result, setResult] = useState<{ request: typeof request; memberIds: Set<string> | null }>();

  useEffect(() => {
    let cancelled = false;
    getClusterList()
      .then((response) => {
        if (!cancelled && account.epoch === getSessionEpoch() && response.code === 200 && Array.isArray(response.data)) {
          setCatalog({ account, clusters: response.data });
        }
      })
      .catch(() => {
        // Cluster filtering stays optional; the host list remains usable.
      });
    return () => {
      cancelled = true;
    };
  }, [account]);

  useEffect(() => {
    const { clusterId } = request;
    if (clusterId == null) return;
    const controller = new AbortController();
    const current = () => !controller.signal.aborted && request.account.epoch === getSessionEpoch();
    getClusterDetail(clusterId, controller.signal)
      .then((response) => {
        if (!current()) return;
        if (response.code !== 200 || response.data?.id !== clusterId || !Array.isArray(response.data.agents)) throw new Error('members');
        setResult({ request, memberIds: new Set(response.data.agents.map(agent => agent.id)) });
      })
      .catch(() => {
        if (current()) setResult({ request, memberIds: null });
      });
    return () => controller.abort();
  }, [request]);

  const current = result?.request === request ? result : undefined;
  const memberIds = current?.memberIds ?? null;
  const loading = clusterId != null && !current;
  const error = !!current && !memberIds;
  const matches = useCallback(
    (agentId: string | null | undefined) =>
      clusterId == null || (!!agentId && !!memberIds?.has(agentId)),
    [clusterId, memberIds],
  );

  return { clusters, clusterId, setClusterId, memberIds, loading, error, matches, retry: () => setAttempt(value => value + 1) };
}
