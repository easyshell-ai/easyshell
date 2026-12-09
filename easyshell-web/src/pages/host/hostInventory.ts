import type { HostCredentialVO } from '../../types';

export const isRegisteredHost = (record: HostCredentialVO) => Boolean(record.agentId && record.agentStatus != null);

type RegistrationEvidence = Pick<HostCredentialVO, 'registeredAt' | 'registeredEpochMs' | 'lastHeartbeat' | 'lastHeartbeatEpochMs' | 'agentVersion'>;

export function hasHostRegistrationEvidence(host: RegistrationEvidence): boolean {
  return host.registeredEpochMs != null || host.lastHeartbeatEpochMs != null
    || Boolean(host.registeredAt?.trim() || host.lastHeartbeat?.trim() || host.agentVersion?.trim());
}

export function buildHostInventory(agents: HostCredentialVO[], connections: HostCredentialVO[]): HostCredentialVO[] {
  const activeConnections = new Map<string, HostCredentialVO[]>();
  const retiringConnections = new Map<string, HostCredentialVO[]>();
  for (const record of connections) {
    if (!record.agentId || (record.archived && record.provisionStatus !== 'UNINSTALLED')) continue;
    const byAgent = record.archived ? retiringConnections : activeConnections;
    const records = byAgent.get(record.agentId) ?? [];
    records.push(record);
    byAgent.set(record.agentId, records);
  }

  const linked = new Set<number>();
  const inventory = agents.map(agent => {
    const matches = agent.agentId ? activeConnections.get(agent.agentId) ?? retiringConnections.get(agent.agentId) : undefined;
    if (matches?.length !== 1 || matches[0].id == null) return agent;
    const connection = matches[0];
    linked.add(matches[0].id);
    return {
      ...agent,
      id: connection.id,
      hostName: connection.hostName,
      sshPort: connection.sshPort,
      sshUsername: connection.sshUsername,
      authType: connection.authType,
      provisionStatus: connection.provisionStatus,
      attemptSummary: connection.attemptSummary,
      latestAttemptId: connection.latestAttemptId,
      latestAttemptOperation: connection.latestAttemptOperation,
      hostKeySha256: connection.hostKeySha256,
    };
  });

  for (const connection of connections) {
    if (connection.id != null && !linked.has(connection.id)) {
      // Only the Agent inventory authorizes live-host controls. Keep the saved link for history.
      inventory.push({ ...connection, agentStatus: null });
    }
  }
  return inventory;
}
