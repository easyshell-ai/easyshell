import { useCallback, useEffect, useRef, useState } from 'react';
import { getClusterDetail, getClusterList } from '../api/cluster';
import type { ClusterVO } from '../types';

/**
 * Optional cluster filter shared by host lists. Cluster membership is resolved only
 * for the selected cluster; search itself stays local and covers hostname/IP/Agent ID.
 */
export function useClusterFilter() {
  const [clusters, setClusters] = useState<ClusterVO[]>([]);
  const [clusterId, setClusterId] = useState<number | undefined>();
  const [result, setResult] = useState<{ clusterId: number; attempt: number; memberIds: Set<string> | null }>();
  const [attempt, setAttempt] = useState(0);
  const requestRef = useRef(0);

  useEffect(() => {
    let cancelled = false;
    getClusterList()
      .then((response) => {
        if (!cancelled && response.code === 200 && Array.isArray(response.data)) {
          setClusters(response.data);
        }
      })
      .catch(() => {
        // Cluster filtering stays optional; the host list remains usable.
      });
    return () => {
      cancelled = true;
    };
  }, []);

  useEffect(() => {
    const request = ++requestRef.current;
    if (clusterId == null) return;
    getClusterDetail(clusterId)
      .then((response) => {
        if (request !== requestRef.current) return;
        if (response.code !== 200 || !response.data) throw new Error('members');
        setResult({ clusterId, attempt, memberIds: new Set((response.data.agents ?? []).map(agent => agent.id)) });
      })
      .catch(() => {
        if (request === requestRef.current) setResult({ clusterId, attempt, memberIds: null });
      });
    return () => {
      requestRef.current++;
    };
  }, [clusterId, attempt]);

  const current = clusterId != null && result?.clusterId === clusterId && result.attempt === attempt ? result : undefined;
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
