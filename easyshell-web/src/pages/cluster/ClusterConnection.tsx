import { useTranslation } from 'react-i18next';
import type { Agent } from '../../types';

export type Connection = 'online' | 'offline' | 'unknown';

// eslint-disable-next-line react-refresh/only-export-components
export function connectionOf(host: Pick<Agent, 'connected' | 'status'>): Connection {
  if (typeof host.connected === 'boolean') return host.connected ? 'online' : 'offline';
  if (host.status === 1) return 'online';
  if (host.status === 0) return 'offline';
  return 'unknown';
}

export function HostConnection({ host }: { host: Agent }) {
  const { t } = useTranslation();
  const connection = connectionOf(host);
  return <span className={`cluster-connection cluster-connection--${connection}`}>
    <span className="cluster-connection-dot" aria-hidden />
    {t(connection === 'unknown' ? 'clusterWorkspace.unknownStatus' : `cluster.agent.${connection}`)}
  </span>;
}

export function ClusterConnections({ total, online, unknown = 0 }: {
  total: number;
  online?: number | null;
  unknown?: number;
}) {
  const { t } = useTranslation();
  if (!total) return null;
  if (online == null) return <span className="cluster-connection-unknown">{t('clusterWorkspace.connectionUnknown')}</span>;
  return <span className="cluster-connectivity">
    <span className="cluster-connection cluster-connection--online">
      <span className="cluster-connection-dot" aria-hidden />{t('clusterWorkspace.online', { count: online })}
    </span>
    <span className="cluster-connection cluster-connection--offline">
      <span className="cluster-connection-dot" aria-hidden />{t('clusterWorkspace.offline', { count: total - online - unknown })}
    </span>
    {unknown > 0 && <span className="cluster-connection--unknown">{t('clusterWorkspace.unknown', { count: unknown })}</span>}
  </span>;
}

export function RosterConnections({ agents }: { agents: Agent[] }) {
  let online = 0;
  let unknown = 0;
  for (const agent of agents) {
    const state = connectionOf(agent);
    if (state === 'online') online++;
    if (state === 'unknown') unknown++;
  }
  return <ClusterConnections total={agents.length} online={online} unknown={unknown} />;
}
