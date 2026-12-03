import type { Agent, AgentAuthMode, AgentRuntimeInfo, HostCredentialVO } from '../../../types';

export type LifecycleAction =
  | 'details'
  | 'terminal'
  | 'reinstall'
  | 'restartAgent'
  | 'rebootHost'
  | 'shutdownHost'
  | 'sendConfig'
  | 'updateServerUrl'
  | 'switchMode'
  | 'deleteHost';

export interface LifecycleHost {
  agentId: string;
  hostname: string;
  status: number;
  mode: AgentAuthMode;
  runtime: AgentRuntimeInfo | null;
  capabilities: string[] | null;
  generation?: number | null;
  /** A pending install has no completed registration yet. */
  pending?: boolean;
  lifecyclePending?: boolean;
  deleting?: boolean;
}

export interface ActionAvailability {
  enabled: boolean;
  reasonKey?: string;
  reasonOptions?: Record<string, string>;
}

export const ACTION_LABEL_KEYS: Record<LifecycleAction, string> = {
  details: 'hostLifecycle.actions.details',
  terminal: 'hostLifecycle.actions.terminal',
  reinstall: 'hostLifecycle.actions.reinstall',
  restartAgent: 'hostLifecycle.actions.restartAgent',
  rebootHost: 'hostLifecycle.actions.rebootHost',
  shutdownHost: 'hostLifecycle.actions.shutdownHost',
  sendConfig: 'hostLifecycle.actions.sendConfig',
  updateServerUrl: 'hostLifecycle.actions.updateServerUrl',
  switchMode: 'hostLifecycle.actions.switchMode',
  deleteHost: 'hostLifecycle.actions.deleteHost',
};

export function lifecycleHostFromAgent(agent: Agent): LifecycleHost {
  return {
    agentId: agent.id,
    hostname: agent.hostname || agent.ip || agent.id,
    status: agent.connected === false ? 0 : agent.status,
    mode: agent.authMode === 'bound' ? 'bound' : 'legacy',
    runtime: agent.runtime ?? null,
    capabilities: agent.runtime?.capabilities ?? null,
    generation: agent.generation ?? null,
    deleting: agent.lifecycleState === 'DELETING',
    lifecyclePending: !!agent.lifecyclePending,
    pending: agent.status === 0 && !agent.registeredAt && !agent.lastHeartbeat && !agent.agentVersion,
  };
}

export function lifecycleHostFromRecord(record: HostCredentialVO): LifecycleHost | null {
  if (!record.agentId) return null;
  return {
    agentId: record.agentId,
    hostname: record.hostname || record.hostName || record.ip || record.agentId,
    status: record.agentStatus ?? 0,
    mode: record.authMode === 'bound' ? 'bound' : 'legacy',
    runtime: record.runtime ?? null,
    capabilities: record.runtime?.capabilities ?? null,
    generation: record.generation ?? null,
    deleting: record.lifecycleState === 'DELETING',
    lifecyclePending: !!record.lifecyclePending,
    pending: record.agentStatus === 0 && !record.registeredAt && !record.lastHeartbeat && !record.agentVersion,
  };
}

function offline(): ActionAvailability {
  return { enabled: false, reasonKey: 'hostLifecycle.reasons.offline' };
}

function capability(host: LifecycleHost, name: string): ActionAvailability {
  if (!host.runtime) {
    return { enabled: false, reasonKey: 'hostLifecycle.reasons.upgrade' };
  }
  if (!(host.capabilities || []).includes(name)) {
    return {
      enabled: false,
      reasonKey: 'hostLifecycle.reasons.capability',
      reasonOptions: { capability: name },
    };
  }
  return { enabled: true };
}

/**
 * Resolve one action against the authoritative host status and the capabilities reported by
 * the current Agent. Command-based actions keep working offline; live host/Agent actions do not.
 */
export function getActionAvailability(host: LifecycleHost, action: LifecycleAction): ActionAvailability {
  const isOnline = host.status === 1;
  if (host.deleting && action !== 'details') {
    return { enabled: false, reasonKey: 'host.deleting' };
  }
  if (host.lifecyclePending && action !== 'details' && action !== 'deleteHost') {
    return { enabled: false, reasonKey: 'host.lifecycleInProgress' };
  }
  // A pending install can have an Agent row for identity allocation only. It must be
  // finished through its install command; live operations and identity rotation would
  // invalidate the pending session.
  if (host.pending && action !== 'details' && action !== 'deleteHost') {
    return { enabled: false, reasonKey: 'hostLifecycle.reasons.pending' };
  }
  switch (action) {
    case 'details':
    case 'reinstall':
    case 'deleteHost':
      return { enabled: true };
    case 'terminal':
      return isOnline ? { enabled: true } : offline();
    case 'restartAgent':
      return isOnline ? capability(host, 'restart_agent') : offline();
    case 'rebootHost':
    case 'shutdownHost':
      return isOnline ? capability(host, 'host_power') : offline();
    case 'sendConfig':
      // Configuration can be written while offline and applies on the next contact.
      return capability(host, 'config_v2');
    case 'updateServerUrl':
      return { enabled: true };
    case 'switchMode':
      // bound->legacy rotates the identity and briefly disconnects the Agent. Keep the
      // action available online; the modal requires explicit acknowledgement and explains
      // the out-of-band recovery requirement.
      return { enabled: true };
    default:
      return { enabled: true };
  }
}
