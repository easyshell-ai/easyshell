import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import ManualInstallModal from './ManualInstallModal';
import { cancelInstallSession, createInstallSession, listInstallSessions } from '../../../api/agentLifecycle';
import { getServerInfo } from '../../../api/system';
import type { HostBootstrapSession } from '../../../types';

vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../../i18n/testTranslate');
  return { useTranslation: () => ({ t: (key: string, options?: Record<string, unknown>) => translateForTest('en-US', key, options) }) };
});
vi.mock('../../../api/agentLifecycle', () => ({
  createInstallSession: vi.fn(), listInstallSessions: vi.fn(), cancelInstallSession: vi.fn(),
}));
vi.mock('../../../api/system', () => ({ getServerInfo: vi.fn() }));

const writeText = vi.fn();
const session: HostBootstrapSession = {
  id: 'session-1',
  agentId: 'ag_new',
  mode: 'bound',
  operation: 'INSTALL',
  status: 'WAITING',
  command: "curl -fsSL -H 'X-EasyShell-Bootstrap: TOKEN' https://shell.example.com/api/v1/agent/bootstrap/install.sh | sudo bash",
  expiresAt: '2026-11-27T22:00:00Z',
  serverUrl: 'http://shell.example.com',
  hostname: 'edge-1',
};

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
  Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });
});

beforeEach(() => {
  vi.resetAllMocks();
  writeText.mockResolvedValue(undefined);
  vi.mocked(getServerInfo).mockResolvedValue({
    code: 200,
    data: { configuredUrl: 'http://shell.example.com', effectiveUrl: 'http://shell.example.com', source: 'CONFIG', effectiveUrlSecure: false },
  } as never);
  vi.mocked(listInstallSessions).mockResolvedValue({ code: 200, data: [] } as never);
});
afterEach(() => cleanup());

describe('manual Agent installation', () => {
  it('allows HTTP bound, warns that first binding may be intercepted, and displays a copyable command', async () => {
    vi.mocked(createInstallSession).mockResolvedValue({ code: 200, data: session } as never);
    const onRefreshHosts = vi.fn();
    render(<ManualInstallModal open onClose={vi.fn()} onRefreshHosts={onRefreshHosts} />);

    await screen.findByText('Manual Agent installation');
    fireEvent.click(screen.getByRole('radio', { name: /bound \(host private key\)/ }));
    expect(await screen.findByText('bound over HTTP is insecure')).toBeTruthy();
    expect(screen.getByText(/first binding can be intercepted/)).toBeTruthy();

    fireEvent.change(screen.getByLabelText('Hostname (optional)'), { target: { value: 'edge-1' } });
    fireEvent.click(screen.getByRole('button', { name: 'Create install command' }));

    await waitFor(() => expect(createInstallSession).toHaveBeenCalledWith({ mode: 'bound', hostname: 'edge-1', operation: 'INSTALL' }));
    expect(await screen.findByDisplayValue(session.command!)).toBeTruthy();
    expect(screen.getByText('Install session created')).toBeTruthy();
    expect(onRefreshHosts).toHaveBeenCalled();

    fireEvent.click(screen.getAllByRole('button', { name: /Copy command/ })[0]);
    await waitFor(() => expect(writeText).toHaveBeenCalledWith(session.command));
  });

  it('distinguishes same-name Agents by operation and identity and cancels only the selected session', async () => {
    vi.mocked(listInstallSessions).mockResolvedValue({ code: 200, data: [
      { ...session, id: 'rebind-session', agentId: 'ag_legacy_identity_11112222', mode: 'legacy', operation: 'REBIND' },
      { ...session, id: 'reinstall-session', agentId: 'ag_bound_identity_33334444', operation: 'REINSTALL' },
    ] } as never);
    vi.mocked(cancelInstallSession).mockResolvedValue({ code: 200, data: undefined } as never);
    render(<ManualInstallModal open onClose={vi.fn()} />);

    const rebind = await screen.findByRole('row', { name: /rebind.*edge-1.*11112222/i });
    const reinstall = screen.getByRole('row', { name: /reinstall.*edge-1.*33334444/i });
    fireEvent.click(within(rebind).getByRole('button', { name: 'Cancel session' }));
    fireEvent.click(await screen.findByRole('button', { name: 'Confirm' }));

    await waitFor(() => expect(cancelInstallSession).toHaveBeenCalledExactlyOnceWith('rebind-session'));
    expect(await within(rebind).findByText('Cancelled')).toBeTruthy();
    expect(within(reinstall).getByText('Waiting')).toBeTruthy();
  });
});
