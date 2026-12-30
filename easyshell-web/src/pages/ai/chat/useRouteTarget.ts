import { useState } from 'react';
import type { useAiChat } from '../../../hooks/useAiChat';

type Catalog = Pick<ReturnType<typeof useAiChat>, 'hosts' | 'targetTreeData' | 'targetsStatus'>;
type Target = {
  status: 'loading' | 'ready' | 'invalid' | 'error';
  label: string;
  ids: string[];
  clusterId: number | null;
  hostId?: string;
};

export function parseWorkspaceId(value: string | null) {
  const id = value && /^[1-9]\d*$/.test(value) ? Number(value) : NaN;
  return Number.isSafeInteger(id) ? id : null;
}

function resolveTarget(params: URLSearchParams, catalog: Catalog): Target {
  const hostIds = params.getAll('targetHost');
  const clusters = params.getAll('targetCluster');
  const host = hostIds.length === 1 && !clusters.length
    ? catalog.hosts.find(item => item.id === hostIds[0]) : undefined;
  const cluster = clusters.length === 1 && !hostIds.length && clusters[0]
    ? catalog.targetTreeData.find(item => item.value === `cluster_${clusters[0]}`) : undefined;
  const children = Array.isArray(cluster?.children) ? cluster.children : undefined;
  const ids = host ? [host.id] : children?.map(child => child.value) ?? [];
  const hosts = new Set(catalog.hosts.map(item => item.id));
  const id = cluster ? parseWorkspaceId(clusters[0]) : null;
  const valid = (ids.length > 0 || (children?.length === 0 && id !== null))
    && new Set(ids).size === ids.length && ids.every(id => hosts.has(id));
  return {
    status: catalog.targetsStatus === 'loading' ? 'loading' : catalog.targetsStatus === 'error' ? 'error'
      : valid ? 'ready' : 'invalid',
    ids, hostId: host?.id, label: host?.hostname || cluster?.title || '',
    clusterId: id,
  };
}

/** Keep the consumed selection after URL cleanup. A later catalog refresh cannot revive a rejected target. */
export function useRouteTarget(epoch: number, locationKey: string, params: URLSearchParams, catalog: Catalog) {
  const dashboard = params.has('targetHost') || params.has('targetCluster');
  const key = dashboard ? locationKey : null;
  const [snapshot, setSnapshot] = useState<{ epoch: number; key: string | null; target: Target | null }>(
    { epoch, key: null, target: null });
  const fresh = snapshot.epoch !== epoch || snapshot.key !== key;
  const loading = snapshot.target?.status === 'loading';
  let target = snapshot.target;
  if (dashboard && (fresh || (loading && catalog.targetsStatus !== 'loading'))) {
    target = resolveTarget(params, catalog);
  } else if (!dashboard && (loading || snapshot.epoch !== epoch || params.has('workspace') || params.has('session'))) {
    target = null;
  }
  if (fresh || snapshot.target !== target) setSnapshot({ epoch, key, target });
  const clear = () => setSnapshot({ epoch, key, target: null });
  return { dashboard, target, clear };
}
