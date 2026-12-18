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

function resolveTarget(params: URLSearchParams, catalog: Catalog, dashboard: boolean): Target {
  const hostIds = params.getAll('targetHost');
  const clusters = params.getAll(dashboard ? 'targetCluster' : 'workspace');
  const host = hostIds.length === 1 && !clusters.length
    ? catalog.hosts.find(item => item.id === hostIds[0]) : undefined;
  const cluster = clusters.length === 1 && !hostIds.length && clusters[0]
    ? catalog.targetTreeData.find(item => item.value === `cluster_${clusters[0]}`) : undefined;
  const children = Array.isArray(cluster?.children) ? cluster.children : undefined;
  const ids = host ? [host.id] : children?.map(child => child.value) ?? [];
  const hosts = new Set(catalog.hosts.map(item => item.id));
  const id = clusters.length === 1 && /^[1-9]\d*$/.test(clusters[0]) ? Number(clusters[0]) : NaN;
  const valid = (ids.length > 0 || (children?.length === 0 && Number.isSafeInteger(id)))
    && new Set(ids).size === ids.length && ids.every(id => hosts.has(id));
  return {
    status: catalog.targetsStatus === 'loading' ? 'loading' : catalog.targetsStatus === 'error' ? 'error'
      : valid && (dashboard || Number.isSafeInteger(id)) ? 'ready' : 'invalid',
    ids, hostId: host?.id, label: host?.hostname || cluster?.title || '',
    clusterId: Number.isSafeInteger(id) && (!dashboard || cluster) ? id : null,
  };
}

/** Keep the consumed selection after URL cleanup. A later catalog refresh cannot revive a rejected target. */
export function useRouteTarget(epoch: number, locationKey: string, params: URLSearchParams, catalog: Catalog) {
  const dashboard = params.has('targetHost') || params.has('targetCluster');
  const workspace = !params.get('session') && params.get('workspace');
  const key = dashboard ? `target:${locationKey}` : workspace ? `workspace:${workspace}` : null;
  const [snapshot, setSnapshot] = useState<{ epoch: number; key: string | null; target: Target | null }>(
    { epoch, key: null, target: null });
  const fresh = snapshot.epoch !== epoch || snapshot.key !== key;
  const target = key && (fresh || snapshot.target?.status === 'loading' && catalog.targetsStatus !== 'loading')
    ? resolveTarget(params, catalog, dashboard)
    : snapshot.epoch !== epoch || (!key && snapshot.target?.status === 'loading') ? null : snapshot.target;
  if (fresh || snapshot.target !== target) setSnapshot({ epoch, key, target });
  const clear = (project?: string) => setSnapshot({ epoch, key: project ? `workspace:${project}` : key, target: null });
  return { dashboard, target, clear };
}
