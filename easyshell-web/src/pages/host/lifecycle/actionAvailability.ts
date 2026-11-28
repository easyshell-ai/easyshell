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
  /** A pending bound install has no completed registration yet. */
  pending?: boolean;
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
    status: agent.status,
    mode: agent.authMode === 'bound' ? 'bound' : 'legacy',
    runtime: agent.runtime ?? null,
    capabilities: agent.runtime?.capabilities ?? null,
    generation: agent.generation ?? null,
    pending: Boolean(agent.lifecyclePending) || (agent.authMode === 'bound' && !agent.registeredAt && !agent.lastHeartbeat && !agent.agentVersion),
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
    pending: Boolean(record.lifecyclePending) || (record.agentStatus === 0 && record.authMode === 'bound' && !record.registeredAt && !record.lastHeartbeat && !record.agentVersion),
  };
}

function offline(): ActionAvailability {
  return { enabled: false, reasonKey: 'hostLifecycle.reasons.offline' };
}

function requiresOffline(): ActionAvailability {
  return { enabled: false, reasonKey: 'hostLifecycle.reasons.requiresOffline' };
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
  // A pending bound install has an Agent row for identity allocation only. It must be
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
      if (host.mode === 'bound') {
        return isOnline ? requiresOffline() : { enabled: true };
      }
      // Legacy migration is command-based and can be prepared while offline or online.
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
