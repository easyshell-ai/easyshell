import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import Host from './index';
import { getAgentMetrics, getHostList, recoverHostIdentity } from '../../api/host';
import { getProvisionList, getProvisionById, retryProvision, resetProvisionHostKey } from '../../api/provision';
import { getServerInfo } from '../../api/system';

vi.mock('react-router-dom', () => ({ useNavigate: () => vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../api/host', () => ({ getHostList: vi.fn(), getAgentTags: vi.fn(), getAgentMetrics: vi.fn(), deleteHost: vi.fn(), deleteCredential: vi.fn(), recoverHostIdentity: vi.fn() }));
vi.mock('../../api/cluster', () => ({ getClusterList: vi.fn().mockResolvedValue({ code: 200, data: [] }), getClusterDetail: vi.fn() }));
vi.mock('../../api/provision', () => ({ getProvisionList: vi.fn(), getProvisionById: vi.fn(), provisionHost: vi.fn(), deleteProvision: vi.fn(), retryProvision: vi.fn(), resetProvisionHostKey: vi.fn(), batchDeploy: vi.fn(), importCsv: vi.fn(), downloadTemplate: vi.fn(), reinstallByCredentialId: vi.fn() }));
vi.mock('../../api/system', () => ({ getServerInfo: vi.fn() }));
vi.mocked(getAgentMetrics).mockResolvedValue({ code: 200, data: [] } as never);
vi.mock('../../hooks/useVersion', () => ({ useVersion: () => undefined }));

beforeEach(() => {
  vi.mocked(getServerInfo).mockResolvedValue({ code: 200, data: {
    configuredUrl: 'https://easyshell.example.com',
    effectiveUrl: 'https://easyshell.example.com',
    source: 'CONFIG',
    effectiveUrlSecure: true,
    localOnly: false,
  } } as never);
});
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener: vi.fn(), removeListener: vi.fn(), addEventListener: vi.fn(), removeEventListener: vi.fn() }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
vi.mock('@ant-design/pro-components', async () => {
  const React = await import('react');
  return { ProTable: ({ request, toolBarRender }: { request: (params: object) => Promise<{ data: { agentId: string }[]; total: number }>; toolBarRender: () => React.ReactNode }) => {
    const [result, setResult] = React.useState<{ data: { agentId: string }[]; total: number }>();
    React.useEffect(() => { request({ current: 2, pageSize: 2 }).then(setResult); }, [request]);
    return <div>{result && `${result.total}:${result.data.map((row) => row.agentId).join(',')}`}{toolBarRender()}</div>;
  } };
});

async function openDeploymentHistory() {
  fireEvent.click(await screen.findByRole('button', { name: 'common.actions' }));
  fireEvent.click(await screen.findByRole('menuitem', { name: /host.deployHistory/ }));
}

describe('deployment history', () => {
  it('replaces a timer when an authoritative reload returns a newer attempt', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [] } as never);
    const record = { id: 10, ip: '192.0.2.10', provisionStatus: 'QUEUED', latestAttemptId: 'attempt-1' };
    vi.mocked(getProvisionList).mockReset().mockResolvedValueOnce({ code: 200, data: [record] } as never)
      .mockResolvedValueOnce({ code: 200, data: [{ ...record, latestAttemptId: 'attempt-2' }] } as never);
    vi.mocked(getProvisionById).mockReset().mockResolvedValue({ code: 200, data: { ...record, latestAttemptId: 'attempt-2', provisionStatus: 'INSTALLED_UNVERIFIED' } } as never);
    render(<Host />);
    await openDeploymentHistory();
    await screen.findByText('192.0.2.10');
    fireEvent.click(screen.getByRole('button', { name: /common.refresh/ }));
    await screen.findByText(/attempt-2/);
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 3100)); });
    expect(getProvisionById).toHaveBeenCalledExactlyOnceWith(10);
    expect(screen.getByText('host.provisionStates.INSTALLED_UNVERIFIED')).toBeTruthy();
    expect(retryProvision).not.toHaveBeenCalled();
  });
  it('shows registered-Agent refresh failures independently from connection records', async () => {
    vi.mocked(getHostList).mockRejectedValueOnce(new Error('offline'));
    render(<Host />);
    expect(await screen.findByText('host.agentsLoadFailed')).toBeTruthy();
    expect(screen.getByRole('button', { name: 'common.refresh' })).toBeTruthy();
  });
  it('clears stale history on failure and retries to a genuinely empty result', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(getProvisionList).mockReset().mockResolvedValueOnce({ code: 200, data: [{ id: 1, ip: '192.0.2.1', sshPort: 22, sshUsername: 'root', provisionStatus: 'SUCCESS' }] } as never)
      .mockRejectedValueOnce(new Error('offline')).mockResolvedValueOnce({ code: 200, data: [] } as never);
    render(<Host />);
    await openDeploymentHistory();
    expect(await screen.findByText('192.0.2.1')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: /common.refresh/ }));
    expect(await screen.findByText('host.loadHistoryFailed')).toBeTruthy();
    expect(screen.queryByText('192.0.2.1')).toBeNull();
    expect(screen.queryByText('host.noDeployRecords')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: /common.retry/ }));
    expect(await screen.findByText('host.noDeployRecords')).toBeTruthy();
    expect(screen.getByText('host.credentialOwnershipUnknown')).toBeTruthy();
  });

  it('shows the pinned SSH fingerprint and resets it explicitly', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [] } as never);
    const fingerprint = 'a'.repeat(64);
    const record = { id: 7, ip: '192.0.2.7', sshPort: 22, sshUsername: 'root', provisionStatus: 'FAILED', attemptSummary: 'SSH_HOST_KEY_CHANGED', hostKeySha256: fingerprint };
    vi.mocked(getProvisionList).mockReset().mockResolvedValue({ code: 200, data: [record] } as never);
    vi.mocked(resetProvisionHostKey).mockResolvedValue({ code: 200, data: { ...record, hostKeySha256: null } } as never);
    render(<Host />);
    await openDeploymentHistory();
    expect(await screen.findByText(fingerprint)).toBeTruthy();
    expect(screen.getByText('host.provisionCodes.hostKeyChanged')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: /host.hostKeyReset/ }));
    fireEvent.click(await screen.findByRole('button', { name: 'common.confirm' }));
    await waitFor(() => expect(resetProvisionHostKey).toHaveBeenCalledWith(7));
  });

  it('ignores an older response after a newer request succeeds', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [] } as never);
    let resolveOld!: (value: never) => void;
    vi.mocked(getProvisionList).mockReset().mockImplementationOnce(() => new Promise((resolve) => { resolveOld = resolve; }))
      .mockResolvedValueOnce({ code: 200, data: [] } as never);
    render(<Host />);
    await openDeploymentHistory();
    expect(screen.queryByText('host.noDeployRecords')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: /common.refresh/ }));
    expect(await screen.findByText('host.noDeployRecords')).toBeTruthy();
    await act(async () => resolveOld({ code: 200, data: [{ id: 2, ip: '192.0.2.2', provisionStatus: 'SUCCESS' }] } as never));
    expect(screen.queryByText('192.0.2.2')).toBeNull();
    expect(screen.getByText('host.noDeployRecords')).toBeTruthy();
  });
});

afterEach(() => cleanup());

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
    fireEvent.click(await screen.findByRole('tab', { name: 'host.connectionRecords' }));
    await screen.findByText('192.0.2.5');
    expect(getProvisionById).not.toHaveBeenCalled();
    expect(screen.queryByRole('button', { name: 'host.reinstall' })).toBeNull();
  });
  it('shows an expired-key reason and issues a reinstall token for an offline host', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [{
      id: 'ag_offline', hostname: 'offline.local', ip: '192.0.2.9', status: 0, authMode: 'bound',
      agentVersion: '1.2.1', lastHeartbeat: '2026-11-19T10:00:00', os: 'linux', arch: 'amd64',
      memTotal: 0, cpuUsage: 0, memUsage: 0, diskUsage: 0,
    }] } as never);
    const { getAgentTags } = await import('../../api/host');
    vi.mocked(getAgentTags).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(recoverHostIdentity).mockResolvedValue({ code: 200, data: {
      agentId: 'ag_offline', generation: 2, enrollmentToken: 'TOKEN_ABC', expiresAt: '2026-11-21T18:00:00Z',
    } } as never);
    render(<Host />);
    expect(await screen.findByText('host.keyExpiredReinstall')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: /host.updateAgent/ }));
    expect(await screen.findByText('host.updateAgentTitle')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'host.generateReinstallToken' }));
    expect(await screen.findByDisplayValue('TOKEN_ABC')).toBeTruthy();
    expect(recoverHostIdentity).toHaveBeenCalledWith('ag_offline');
  });

  it('loads authorized agents independently of credentials and slices the requested page', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: Array.from({ length: 5 }, (_, i) => ({ id: `agent-${i}` })) } as never);
    const { getAgentTags } = await import('../../api/host');
    vi.mocked(getAgentTags).mockResolvedValue({ code: 200, data: [] } as never);
    render(<Host />);
    await waitFor(() => expect(screen.getByText('5:agent-2,agent-3')).toBeTruthy());
    expect(screen.queryByText('host.separateIdentity')).toBeNull();
  });
});
