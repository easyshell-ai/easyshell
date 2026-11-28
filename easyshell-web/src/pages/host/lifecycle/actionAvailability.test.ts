import { describe, expect, it } from 'vitest';
import { getActionAvailability, lifecycleHostFromRecord, type LifecycleHost } from './actionAvailability';
import type { HostCredentialVO } from '../../../types';

const runtime = {
  capabilities: ['terminal', 'file', 'config_v2', 'connection_update', 'host_power', 'restart_agent'],
};

function host(overrides: Partial<LifecycleHost> = {}): LifecycleHost {
  return {
    agentId: 'ag_1',
    hostname: 'host-1',
    status: 1,
    mode: 'legacy',
    runtime,
    capabilities: runtime.capabilities,
    ...overrides,
  };
}

describe('host lifecycle action availability', () => {
  it('enables live actions only with a live Agent and the reported capability', () => {
    const online = host();
    for (const action of ['terminal', 'restartAgent', 'rebootHost', 'shutdownHost', 'sendConfig', 'updateServerUrl', 'switchMode', 'reinstall', 'details', 'deleteHost'] as const) {
      expect(getActionAvailability(online, action).enabled, action).toBe(true);
    }
  });

  it('disables live actions when the host is offline but keeps command-based actions', () => {
    const offline = host({ status: 0 });
    expect(getActionAvailability(offline, 'terminal')).toMatchObject({ enabled: false, reasonKey: 'hostLifecycle.reasons.offline' });
    expect(getActionAvailability(offline, 'restartAgent').reasonKey).toBe('hostLifecycle.reasons.offline');
    expect(getActionAvailability(offline, 'rebootHost').reasonKey).toBe('hostLifecycle.reasons.offline');
    expect(getActionAvailability(offline, 'shutdownHost').reasonKey).toBe('hostLifecycle.reasons.offline');
    // Legacy URL migration is command-based and can be prepared while offline.
    expect(getActionAvailability(offline, 'updateServerUrl').enabled).toBe(true);
    expect(getActionAvailability(offline, 'reinstall').enabled).toBe(true);
    expect(getActionAvailability(offline, 'deleteHost').enabled).toBe(true);
    expect(getActionAvailability(offline, 'details').enabled).toBe(true);
  });

  it('points at an Agent upgrade when capabilities are missing', () => {
    const oldAgent = host({ runtime: null, capabilities: null });
    expect(getActionAvailability(oldAgent, 'restartAgent')).toMatchObject({ enabled: false, reasonKey: 'hostLifecycle.reasons.upgrade' });
    expect(getActionAvailability(oldAgent, 'rebootHost').reasonKey).toBe('hostLifecycle.reasons.upgrade');
    expect(getActionAvailability(oldAgent, 'sendConfig').reasonKey).toBe('hostLifecycle.reasons.upgrade');
    // The legacy migration command does not require the new Agent capability.
    expect(getActionAvailability(oldAgent, 'updateServerUrl').enabled).toBe(true);
    expect(getActionAvailability(oldAgent, 'reinstall').enabled).toBe(true);

    const partial = host({ capabilities: ['terminal'], runtime: { capabilities: ['terminal'] } });
    expect(getActionAvailability(partial, 'rebootHost')).toMatchObject({
      enabled: false,
      reasonKey: 'hostLifecycle.reasons.capability',
      reasonOptions: { capability: 'host_power' },
    });
  });

  it('requires an offline host to leave bound mode or rebind', () => {
    const onlineBound = host({ mode: 'bound' });
    // The modal opens for bound online and explains the offline requirement; submit stays blocked.
    expect(getActionAvailability(onlineBound, 'switchMode').enabled).toBe(true);
    expect(getActionAvailability(onlineBound, 'updateServerUrl').reasonKey).toBe('hostLifecycle.reasons.requiresOffline');
    expect(getActionAvailability(host({ mode: 'bound', status: 0 }), 'switchMode').enabled).toBe(true);
    expect(getActionAvailability(host({ mode: 'bound', status: 0 }), 'updateServerUrl').enabled).toBe(true);
  });

  it('builds lifecycle hosts from list records without inventing an Agent identity', () => {
    const record = {
      agentId: 'ag_record', hostname: null, hostName: 'fallback', ip: '192.0.2.8',
      agentStatus: 1, authMode: 'bound', generation: 3, runtime,
    } as HostCredentialVO;
    expect(lifecycleHostFromRecord(record)).toMatchObject({
      agentId: 'ag_record', hostname: 'fallback', status: 1, mode: 'bound', generation: 3,
    });
    expect(lifecycleHostFromRecord({ ...record, agentId: null })).toBeNull();
  });
});
