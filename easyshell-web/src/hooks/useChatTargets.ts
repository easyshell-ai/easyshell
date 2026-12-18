import { useEffect, useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { getChatClusterTargets, type ChatClusterTarget } from '../api/cluster';
import { getHostList } from '../api/host';
import { getSessionEpoch } from '../api/request';
import type { TreeNode } from '../pages/ai/chat/types';
import type { Agent } from '../types';

type Cluster = Omit<ChatClusterTarget, 'agentIds'> & { agents: Agent[] };
type Catalog = { hosts: Agent[]; clusters: Map<number, Cluster>; ungrouped: Agent[]; byId: Map<string, Agent> };

export function validChatTargets(workspaceId: number | null, workspace: Cluster | undefined,
  ids: string[] | undefined, visible: Pick<ReadonlySet<string>, 'has'> | undefined) {
  if (workspaceId != null && (workspace?.id !== workspaceId || !Array.isArray(workspace.agents))) return false;
  if (!ids?.length) return true;
  if (new Set(ids).size !== ids.length || ids.some(id => !visible?.has(id))) return false;
  if (!workspace) return true;
  const members = new Set(workspace.agents.map(agent => agent.id));
  return ids.every(id => members.has(id));
}

async function loadCatalog(signal: AbortSignal): Promise<Catalog> {
  const [targets, hosts] = await Promise.all([getChatClusterTargets(signal), getHostList(signal)]);
  if (targets.code !== 200 || !Array.isArray(targets.data) || hosts.code !== 200 || !Array.isArray(hosts.data)) {
    throw new Error('Target catalog unavailable');
  }
  const byId = new Map<string, Agent>();
  for (const host of hosts.data) {
    const id = host?.id;
    if (typeof id !== 'string' || !id.trim() || byId.has(id)) throw new Error('Invalid host identity');
    byId.set(id, host);
  }
  const clusters = new Map<number, Cluster>();
  const grouped = new Set<string>();
  for (const { id, name, description, membershipRevision, agentIds } of targets.data) {
    if (!Number.isSafeInteger(id) || id < 1 || clusters.has(id) || typeof name !== 'string'
      || (description != null && typeof description !== 'string')
      || !Number.isSafeInteger(membershipRevision) || membershipRevision < 1
      || !Array.isArray(agentIds) || new Set(agentIds).size !== agentIds.length) {
      throw new Error('Invalid chat cluster');
    }
    const agents = agentIds.map(agentId => {
      const host = byId.get(agentId);
      if (!host) throw new Error('Incomplete cluster membership');
      grouped.add(agentId);
      return host;
    });
    clusters.set(id, { id, name, description, membershipRevision, agents });
  }
  return { hosts: hosts.data, clusters, byId, ungrouped: hosts.data.filter(host => !grouped.has(host.id)) };
}

function node(value: string, title: string, agents: Agent[]): TreeNode {
  return {
    title, key: value, value, selectable: false,
    children: agents.map(agent => ({
      title: `${agent.hostname} (${agent.ip})`, value: agent.id, key: JSON.stringify([value, agent.id]),
    })),
  };
}

export function useChatTargets(epoch: number, accountId: string | null) {
  const { t } = useTranslation();
  // Distinguish even a return to the same account after an intervening identity change.
  const owner = useMemo(() => ({ epoch, accountId }), [epoch, accountId]);
  const [result, setResult] = useState<{ owner: typeof owner; catalog: Catalog | null }>();
  useEffect(() => {
    if (!owner.accountId || owner.epoch !== getSessionEpoch()) return;
    const controller = new AbortController();
    const publish = (catalog: Catalog | null) => {
      if (!controller.signal.aborted && owner.epoch === getSessionEpoch()) setResult({ owner, catalog });
    };
    void loadCatalog(controller.signal).then(publish, () => publish(null));
    return () => controller.abort();
  }, [owner]);
  const catalog = result?.owner === owner && epoch === getSessionEpoch() ? result.catalog : undefined;
  const targetsStatus = catalog === undefined ? 'loading' : catalog === null ? 'error' : 'ready';
  const targetTreeData = useMemo(() => {
    if (!catalog) return [];
    const nodes = Array.from(catalog.clusters.values(), ({ id, name, agents }) =>
      node(`cluster_${id}`, `${name || `#${id}`} (${agents.length})`, agents));
    const { ungrouped } = catalog;
    if (ungrouped.length) nodes.push(node('ungrouped', t('chat.ungroupedHosts', { count: ungrouped.length }), ungrouped));
    return nodes;
  }, [catalog, t]);
  return { catalog, targetTreeData, targetsStatus, loadingTargets: targetsStatus === 'loading' } as const;
}
