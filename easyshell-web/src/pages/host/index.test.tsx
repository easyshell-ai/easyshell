import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import Host from './index';
import { getAgentMetrics, getAgentTags, getHostList } from '../../api/host';
import { prepareHostRecovery } from '../../api/agentLifecycle';
import { getProvisionList } from '../../api/provision';
import { getServerInfo } from '../../api/system';

vi.mock('react-router-dom', () => ({ useNavigate: () => vi.fn(), useSearchParams: () => [new URLSearchParams(), vi.fn()] }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../api/host', () => ({ getHostList: vi.fn(), getAgentTags: vi.fn(), getAgentMetrics: vi.fn(), deleteHost: vi.fn(), deleteCredential: vi.fn() }));
vi.mock('../../api/agentLifecycle', async importOriginal => ({
  ...(await importOriginal<typeof import('../../api/agentLifecycle')>()), prepareHostRecovery: vi.fn(),
}));
vi.mock('../../api/cluster', () => ({ getClusterList: vi.fn().mockResolvedValue({ code: 200, data: [] }), getClusterDetail: vi.fn() }));
vi.mock('../../api/provision', () => ({ getProvisionList: vi.fn(), getProvisionAttempts: vi.fn(), getProvisionById: vi.fn(), provisionHost: vi.fn(), deleteProvision: vi.fn(), retryProvision: vi.fn(), resetProvisionHostKey: vi.fn(), batchDeploy: vi.fn(), importCsv: vi.fn(), downloadTemplate: vi.fn(), reinstallByCredentialId: vi.fn() }));
vi.mock('../../api/system', () => ({ getServerInfo: vi.fn() }));
vi.mocked(getAgentMetrics).mockResolvedValue({ code: 200, data: [] } as never);
vi.mock('../../hooks/useVersion', () => ({ useVersion: () => undefined }));
vi.mock('@ant-design/pro-components', async () => {
  const { Table } = await import('antd');
  return { ProTable: Table };
});

beforeEach(() => {
  vi.mocked(getProvisionList).mockResolvedValue({ code: 200, data: [] } as never);
  vi.mocked(getAgentTags).mockResolvedValue({ code: 200, data: [] } as never);
  vi.mocked(getServerInfo).mockResolvedValue({ code: 200, data: {
    configuredUrl: 'https://easyshell.example.com',
    effectiveUrl: 'https://easyshell.example.com',
    source: 'CONFIG',
    effectiveUrlSecure: true,
    localOnly: false,
  } } as never);
});
afterEach(cleanup);
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener: vi.fn(), removeListener: vi.fn(), addEventListener: vi.fn(), removeEventListener: vi.fn() }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
describe('connection records', () => {
  it('keeps an interrupted uninstall on the original card', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [
      { id: 'agent-a', ip: '192.0.2.1', hostname: 'Original host', status: 1, connected: false },
    ] } as never);
    vi.mocked(getProvisionList).mockResolvedValue({ code: 200, data: [
      { id: 46, agentId: 'agent-a', ip: '192.0.2.1', latestAttemptId: 'uninstall-1',
        latestAttemptOperation: 'UNINSTALL', provisionStatus: 'INTERRUPTED_UNKNOWN' },
    ] } as never);
    const { container } = render(<Host />);
    const inventory = within(container);
    await inventory.findByText('hostLifecycle.delete.uninstallFailedTitle');
    expect(container.querySelectorAll('.host-card')).toHaveLength(1);
    expect(within(container.querySelector('.host-card') as HTMLElement).getByText('status.host.offline')).toBeTruthy();
    expect(inventory.getByText('Original host')).toBeTruthy();
    expect(inventory.queryByRole('button', { name: 'host.deploy' })).toBeNull();
  });

  it('joins a saved connection by Agent identity and preserves unrelated setup records with the same IP', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [
      { id: 'agent-a', ip: '192.0.2.1', hostname: 'Runtime name', status: 1 },
    ] } as never);
    vi.mocked(getProvisionList).mockResolvedValue({ code: 200, data: [
      { id: 1, agentId: 'agent-a', hostName: 'Linked name', ip: '192.0.2.1', provisionStatus: 'INSTALLED_VERIFIED' },
      { id: 2, hostName: 'Pending setup', ip: '192.0.2.1', provisionStatus: 'SAVED', targetRevision: 1 },
      { id: 3, agentId: 'agent-a', archived: true, hostName: 'Archived setup', provisionStatus: 'UNINSTALLED' },
    ] } as never);
    render(<Host />);
    expect(await screen.findByText('Linked name')).toBeTruthy();
    expect(screen.getByText('Pending setup')).toBeTruthy();
    expect(screen.queryByText('Runtime name')).toBeNull();
    expect(screen.queryByText('Archived setup')).toBeNull();
    expect(within(screen.getByText('Linked name').closest('.host-card') as HTMLElement)
      .getAllByRole('button', { name: 'host.attemptHistory' })).toHaveLength(1);
    expect(screen.queryByRole('tab', { name: 'host.connectionRecords' })).toBeNull();
    fireEvent.click(screen.getByText('cluster.tableView'));
    const table = await screen.findByRole('table');
    expect(within(table).getByText('Linked name')).toBeTruthy();
    expect(within(table).getByText('Pending setup')).toBeTruthy();
  });
});

describe('host list', () => {
  it('uses the effective server address instead of a settings group filter', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [] } as never);
    render(<Host />);
    await waitFor(() => expect(getServerInfo).toHaveBeenCalled());
    expect(screen.queryByText('host.serverUrlNotConfiguredTitle')).toBeNull();
  });

  it('warns when no effective server address is available', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(getServerInfo).mockResolvedValue({ code: 200, data: {
      configuredUrl: null,
      effectiveUrl: null,
      source: 'NONE',
      effectiveUrlSecure: false,
      localOnly: false,
    } } as never);
    render(<Host />);
    expect(await screen.findByText('host.serverUrlNotConfiguredTitle')).toBeTruthy();
  });

  it('does not poll historical or terminal unverified records', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(getProvisionList).mockReset().mockResolvedValue({ code: 200, data: [
      { id: 5, ip: '192.0.2.5', provisionStatus: 'INSTALLED_UNVERIFIED', latestAttemptId: 'attempt-5' },
      { id: 6, ip: '192.0.2.6', provisionStatus: 'CONNECTING', latestAttemptId: null },
    ] } as never);
    const { getProvisionById } = await import('../../api/provision');
    vi.mocked(getProvisionById).mockClear();
    render(<Host />);
    await screen.findByText('192.0.2.5');
    expect(getProvisionById).not.toHaveBeenCalled();
    expect(screen.queryByRole('button', { name: 'host.reinstall' })).toBeNull();
  });
  it.each(['legacy', 'bound'] as const)('offers a recovery command for an offline %s host', async (mode) => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [{
      id: 'ag_offline', hostname: 'offline.local', ip: '192.0.2.9', status: 0, authMode: mode,
      agentVersion: '1.2.1', lastHeartbeat: '2026-11-19T10:00:00', os: 'linux', arch: 'amd64',
      memTotal: 0, cpuUsage: 0, memUsage: 0, diskUsage: 0,
    }] } as never);
    const { getAgentTags } = await import('../../api/host');
    vi.mocked(getAgentTags).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(prepareHostRecovery).mockResolvedValue({ code: 200, data: {
      agentId: 'ag_offline', generation: 2, mode, operation: 'REBIND', status: 'WAITING',
      command: 'fixture recovery command', expiresAt: '2026-11-21T18:00:00Z',
    } } as never);
    render(<Host />);
    fireEvent.click(await screen.findByRole('button', { name: /host\.updateAgent$/ }));
    expect(await screen.findByText('host.updateAgentTitle')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'hostLifecycle.reinstall.prepare' }));
    expect(await screen.findByDisplayValue('fixture recovery command')).toBeTruthy();
    expect(prepareHostRecovery).toHaveBeenCalledWith('ag_offline');
  });

  it('filters already-loaded hosts across names, tags and OS below resource trends', async () => {
    vi.mocked(getHostList).mockClear().mockResolvedValue({ code: 200, data: [
      { id: 'a', hostname: 'Production', status: 1, os: 'Ubuntu' },
      { id: 'b', hostname: 'Staging', status: 1, os: 'Alpine' },
    ] } as never);
    vi.mocked(getAgentTags).mockImplementation(async id => ({ code: 200, data: id === 'a' ? [{ id: 1, name: 'payments' }] : [] }) as never);
    const { container } = render(<Host />);
    await screen.findByText('payments');
    const trend = container.querySelector('.host-trend-title')!;
    const search = within(container).getByRole('textbox', { name: 'host.searchRecords' });
    expect(trend.compareDocumentPosition(search) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    fireEvent.change(search, { target: { value: 'Payments ubuntu' } });
    expect(screen.getByText('Production')).toBeTruthy();
    expect(screen.queryByText('Staging')).toBeNull();
    expect(getHostList).toHaveBeenCalledTimes(1);
  });
});
