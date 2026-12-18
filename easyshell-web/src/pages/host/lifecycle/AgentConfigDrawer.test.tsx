import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { message } from 'antd';
import { clearSession } from '../../../api/request';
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
vi.mock('../../../api/agentLifecycle', async importOriginal => ({
  ...await importOriginal<typeof import('../../../api/agentLifecycle')>(),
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
  vi.spyOn(message, 'success').mockImplementation(vi.fn());
  vi.spyOn(message, 'error').mockImplementation(vi.fn());
  vi.mocked(getAgentConfig).mockResolvedValue({ code: 200, data: structuredClone(config) } as never);
  vi.mocked(getServerInfo).mockResolvedValue({
    code: 200, data: { effectiveUrl: 'https://recommended.test', effectiveUrlSecure: true, source: 'CONFIG' },
  } as never);
});
afterEach(() => { cleanup(); vi.restoreAllMocks(); });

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

    await waitFor(() => expect(updateAgentConfig).toHaveBeenCalledWith('ag_config', { heartbeatInterval: 45, logLevel: 'info' }, 4));
    expect(await screen.findByText('Pending application')).toBeTruthy();
  });

  it('offers a restart when the applied configuration requires one', async () => {
    vi.mocked(getAgentConfig).mockResolvedValue({ code: 200, data: { ...config, restartRequired: true } } as never);
    vi.mocked(performHostAction).mockResolvedValue({ code: 200, data: { id: 'action-1', agentId: 'ag_config', generation: 4, action: 'RESTART_AGENT', status: 'SENT', createdAt: '2026-11-27T22:00:00Z' } } as never);
    const changed = vi.fn();
    render(<AgentConfigDrawer open host={host} onClose={vi.fn()} onChanged={changed} />);

    expect(await screen.findByText('Agent restart required')).toBeTruthy();
    const restart = screen.getByRole('button', { name: /Restart Agent service/ });
    expect((restart as HTMLButtonElement).disabled).toBe(false);
    fireEvent.click(restart);
    await waitFor(() => expect(changed).toHaveBeenCalledOnce());
    expect(performHostAction).toHaveBeenCalledExactlyOnceWith('ag_config', {
      action: 'RESTART_AGENT', expectedGeneration: 4, confirm: true,
    });
  });

  it.each([undefined, null, 0, -1, 1.5, Number.MAX_SAFE_INTEGER + 1])('blocks save and restart for invalid generation %s', async generation => {
    vi.mocked(getAgentConfig).mockResolvedValue({ code: 200, data: { ...config, restartRequired: true } } as never);
    render(<AgentConfigDrawer open host={{ ...host, generation }} onClose={vi.fn()} />);
    const restart = await screen.findByRole<HTMLButtonElement>('button', { name: /Restart Agent service/ });
    expect(restart.disabled).toBe(true);
    fireEvent.click(restart);
    const save = screen.getByRole<HTMLButtonElement>('button', { name: /Save configuration/ });
    expect(save.disabled).toBe(true);
    fireEvent.click(save);
    expect(updateAgentConfig).not.toHaveBeenCalled();
    expect(performHostAction).not.toHaveBeenCalled();
  });

  it('stops editing and restarting after a generation conflict on save', async () => {
    vi.mocked(getAgentConfig).mockResolvedValue({ code: 200, message: '', data: { ...config, restartRequired: true } });
    vi.mocked(updateAgentConfig).mockResolvedValue({ code: 409, message: '', errorCode: 'HOST_GENERATION_CHANGED', data: null } as never);
    const changed = vi.fn();
    render(<AgentConfigDrawer open host={host} onClose={vi.fn()} onChanged={changed} />);
    fireEvent.click(await screen.findByRole('button', { name: /Save configuration/ }));
    await screen.findByText('Host generation has changed');
    expect(screen.getByRole<HTMLButtonElement>('button', { name: /Save configuration/ }).disabled).toBe(true);
    expect(screen.getByRole<HTMLButtonElement>('button', { name: /Restart Agent service/ }).disabled).toBe(true);
    expect(changed).not.toHaveBeenCalled();
    expect(message.success).not.toHaveBeenCalled();
  });

  it.each([{ generation: undefined }, { generation: 5 }, { agentId: 'AG_CONFIG' }, { action: 'REBOOT_HOST' }])(
    'does not claim restart success for a mismatched receipt: %j', async mismatch => {
      vi.mocked(getAgentConfig).mockResolvedValue({ code: 200, data: { ...config, restartRequired: true } } as never);
      vi.mocked(performHostAction).mockResolvedValue({ code: 200, message: 'OK', data: {
        id: 'action-1', agentId: host.agentId, generation: 4, action: 'RESTART_AGENT', status: 'SENT', ...mismatch,
      } } as never);
      const changed = vi.fn();
      render(<AgentConfigDrawer open host={host} onClose={vi.fn()} onChanged={changed} />);
      fireEvent.click(await screen.findByRole('button', { name: /Restart Agent service/ }));
      await waitFor(() => expect(message.error).toHaveBeenCalledWith('Could not send the restart request'));
      expect(message.success).not.toHaveBeenCalled();
      expect(changed).not.toHaveBeenCalled();
    },
  );

  it('aborts a superseded config read and ignores its late restart requirement', async () => {
    let finish!: (value: never) => void;
    vi.mocked(getAgentConfig).mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
    const view = render(<AgentConfigDrawer open host={host} onClose={vi.fn()} />);
    const signal = vi.mocked(getAgentConfig).mock.calls[0][1];
    view.rerender(<AgentConfigDrawer open host={{ ...host, generation: 5 }} onClose={vi.fn()} />);
    expect(signal?.aborted).toBe(true);
    await screen.findByText('desired-hash');
    await act(async () => { finish({ code: 200, data: { ...config, restartRequired: true, desiredHash: 'old-hash' } } as never); });
    expect(screen.queryByText('old-hash')).toBeNull();
    expect(screen.queryByText('Agent restart required')).toBeNull();
  });

  it('disables the stale restart control after a generation conflict', async () => {
    vi.mocked(getAgentConfig).mockResolvedValue({ code: 200, message: '', data: { ...config, restartRequired: true } });
    vi.mocked(performHostAction).mockResolvedValue({ code: 409, errorCode: 'HOST_GENERATION_CHANGED', data: null } as never);
    const changed = vi.fn();
    render(<AgentConfigDrawer open host={host} onClose={vi.fn()} onChanged={changed} />);
    const restart = await screen.findByRole<HTMLButtonElement>('button', { name: /Restart Agent service/ });
    fireEvent.click(restart);
    await waitFor(() => expect(message.error).toHaveBeenCalledWith('Host generation has changed'));
    expect(restart.disabled).toBe(true);
    expect(changed).not.toHaveBeenCalled();
  });

  it('ignores a late configuration save after the host is replaced', async () => {
    let finish!: (value: never) => void;
    vi.mocked(updateAgentConfig).mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
    const changed = vi.fn();
    const view = render(<AgentConfigDrawer open host={host} onClose={vi.fn()} onChanged={changed} />);
    fireEvent.click(await screen.findByRole('button', { name: /Save configuration/ }));
    await waitFor(() => expect(updateAgentConfig).toHaveBeenCalledOnce());
    view.rerender(<AgentConfigDrawer open host={{ ...host, generation: 5 }} onClose={vi.fn()} onChanged={changed} />);
    await act(async () => { finish({ code: 200, data: { ...config, desiredHash: 'old-save', pending: true } } as never); });
    expect(screen.queryByText('old-save')).toBeNull();
    expect(changed).not.toHaveBeenCalled();
    expect(message.success).not.toHaveBeenCalled();
  });

  it.each(['epoch', 'generation'])('drops an exact restart receipt after a change of %s', async change => {
    let finish!: (value: never) => void;
    const changed = vi.fn();
    vi.mocked(getAgentConfig).mockResolvedValueOnce({ code: 200, data: { ...config, restartRequired: true } } as never);
    vi.mocked(performHostAction).mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
    const view = render(<AgentConfigDrawer open host={host} onClose={vi.fn()} onChanged={changed} />);
    fireEvent.click(await screen.findByRole('button', { name: /Restart Agent service/ }));
    if (change === 'epoch') await act(async () => { clearSession(); });
    else view.rerender(<AgentConfigDrawer open host={{ ...host, generation: 5 }} onClose={vi.fn()} onChanged={changed} />);
    await act(async () => { finish({ code: 200, data: { id: 'action-1', agentId: host.agentId,
      generation: 4, action: 'RESTART_AGENT', status: 'SENT' } } as never); });
    expect(changed).not.toHaveBeenCalled();
    expect(message.success).not.toHaveBeenCalled();
    expect(message.error).not.toHaveBeenCalled();
    expect(screen.queryByText('Agent restart required')).toBeNull();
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
    expect(getServerInfo).toHaveBeenCalledOnce();
    expect(updateAgentConfig).not.toHaveBeenCalled();
  });
});
