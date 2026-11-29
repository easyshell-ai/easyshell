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
  const [memberIds, setMemberIds] = useState<Set<string> | null>(null);
  const [loading, setLoading] = useState(false);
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
    if (clusterId == null) {
      setMemberIds(null);
      setLoading(false);
      return undefined;
    }
    setLoading(true);
    getClusterDetail(clusterId)
      .then((response) => {
        if (request !== requestRef.current) return;
        setMemberIds(
          response.code === 200 && response.data
            ? new Set((response.data.agents ?? []).map((agent) => agent.id))
            : new Set(),
        );
      })
      .catch(() => {
        if (request === requestRef.current) setMemberIds(new Set());
      })
      .finally(() => {
        if (request === requestRef.current) setLoading(false);
      });
    return () => {
      requestRef.current++;
    };
  }, [clusterId]);

  const matches = useCallback(
    (agentId: string | null | undefined) =>
      memberIds == null || (!!agentId && memberIds.has(agentId)),
    [memberIds],
  );

  return { clusters, clusterId, setClusterId, memberIds, loading, matches };
}
