import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import AgentConfigDrawer from './AgentConfigDrawer';
import { getAgentConfig, performHostAction, updateAgentConfig } from '../../../api/agentLifecycle';
import { getServerInfo } from '../../../api/system';
import type { AgentConfigState } from '../../../types';
import type { LifecycleHost } from './actionAvailability';

vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../../i18n/testTranslate');
  const batch = (await import('../../../i18n/inventoryBatchExperience')).inventoryBatchExperienceFor('en-US');
  return { useTranslation: () => ({ t: (key: string, options?: Record<string, unknown>) =>
    batch[key.split('.')[1] as keyof typeof batch] && key.startsWith('inventoryBatchExperience.')
      ? batch[key.split('.')[1] as keyof typeof batch]
      : translateForTest('en-US', key, options) }) };
});
vi.mock('../../../api/agentLifecycle', () => ({
  getAgentConfig: vi.fn(), updateAgentConfig: vi.fn(), performHostAction: vi.fn(),
  migrateConnection: vi.fn(), getConnectionMigrationStatus: vi.fn(),
}));
vi.mock('../../../api/system', () => ({ getServerInfo: vi.fn() }));

const host: LifecycleHost = {
  agentId: 'ag_config',
  hostname: 'config-host',
  status: 1,
  mode: 'bound',
  generation: 4,
  runtime: {
    capabilities: ['config_v2', 'restart_agent'],
    heartbeatInterval: 30,
    logLevel: 'info',
    metricsInterval: 60,
    fileRoot: '/srv/data',
    fileReadOnly: true,
    fileMaxSizeMb: 32,
    fileMaxListEntries: 500,
    allowSystemRoot: false,
    uptimeSeconds: 7200,
    serverUrl: 'https://shell.example.com',
  },
  capabilities: ['config_v2', 'restart_agent'],
};

const config: AgentConfigState = {
  desired: { heartbeatInterval: 30, logLevel: 'info' },
  applied: { heartbeatInterval: 30, logLevel: 'info' },
  desiredHash: 'desired-hash',
  appliedHash: 'applied-hash',
  pending: false,
  editable: ['heartbeatInterval', 'logLevel'],
  restartRequired: false,
};

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(getAgentConfig).mockResolvedValue({ code: 200, data: structuredClone(config) } as never);
  vi.mocked(getServerInfo).mockResolvedValue({
    code: 200, data: { effectiveUrl: 'https://recommended.test', effectiveUrlSecure: true, source: 'CONFIG' },
  } as never);
});
afterEach(() => cleanup());

describe('Agent configuration drawer', () => {
  it('shows desired/applied hashes and saves editable values as pending', async () => {
    vi.mocked(updateAgentConfig).mockResolvedValue({
      code: 200,
      data: {
        ...config,
        desired: { heartbeatInterval: 45, logLevel: 'info' },
        pending: true,
      },
    } as never);
    render(<AgentConfigDrawer open host={host} onClose={vi.fn()} />);

    expect(await screen.findByText('Desired configuration')).toBeTruthy();
    expect(screen.getByText('Applied by Agent')).toBeTruthy();
    expect(screen.getByText('desired-hash')).toBeTruthy();
    expect(screen.getByText('applied-hash')).toBeTruthy();
    expect(screen.getByText('/srv/data')).toBeTruthy();

    const heartbeat = screen.getByRole('spinbutton');
    fireEvent.change(heartbeat, { target: { value: '45' } });
    fireEvent.click(screen.getByRole('button', { name: /Save configuration/ }));

    await waitFor(() => expect(updateAgentConfig).toHaveBeenCalledWith('ag_config', { heartbeatInterval: 45, logLevel: 'info' }));
    expect(await screen.findByText('Pending application')).toBeTruthy();
  });

  it('offers a restart when the applied configuration requires one', async () => {
    vi.mocked(getAgentConfig).mockResolvedValue({ code: 200, data: { ...config, restartRequired: true } } as never);
    vi.mocked(performHostAction).mockResolvedValue({ code: 200, data: { id: 'action-1', agentId: 'ag_config', action: 'RESTART_AGENT', status: 'SENT', createdAt: '2026-11-27T22:00:00Z' } } as never);
    render(<AgentConfigDrawer open host={host} onClose={vi.fn()} />);

    expect(await screen.findByText('Agent restart required')).toBeTruthy();
    const restart = screen.getByRole('button', { name: /Restart Agent service/ });
    expect((restart as HTMLButtonElement).disabled).toBe(false);
    fireEvent.click(restart);
    await waitFor(() => expect(performHostAction).toHaveBeenCalledWith('ag_config', { action: 'RESTART_AGENT', confirm: true }));
  });

  it('keeps the reported and recommended addresses distinct, and opens a separate migration confirmation', async () => {
    render(<AgentConfigDrawer open host={host} onClose={vi.fn()} />);
    expect(await screen.findByText('Desired configuration')).toBeTruthy();
    expect(screen.queryByText('Platform-recommended address')).toBeNull();

    fireEvent.click(screen.getByRole('tab', { name: 'Connection settings' }));
    expect(await screen.findByText('https://recommended.test')).toBeTruthy();
    expect(screen.getByText('Last address reported by Agent')).toBeTruthy();
    expect(screen.getByText('https://shell.example.com')).toBeTruthy();
    expect(screen.getByText('Not verified')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Migrate Agent service address' }));
    const target = await screen.findByLabelText('New address');
    await waitFor(() => expect((target as HTMLInputElement).value).toBe('https://recommended.test'));
    expect(updateAgentConfig).not.toHaveBeenCalled();
  });
});
