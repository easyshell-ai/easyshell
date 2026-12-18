import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { message } from 'antd';
import ManualInstallModal from './ManualInstallModal';
import { clearSession } from '../../../api/request';
import { cancelInstallSession, createInstallSession, listInstallSessions } from '../../../api/agentLifecycle';
import { getServerInfo, type ServerInfo } from '../../../api/system';
import type { ApiResponse, HostBootstrapSession } from '../../../types';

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
const legacy: HostBootstrapSession = { ...session, mode: 'legacy', hostname: null };

function ok<T>(data: T): ApiResponse<T> {
  return { code: 200, message: 'OK', data };
}

function deferred<T>() {
  let resolve!: (value: ApiResponse<T>) => void;
  const promise = new Promise<ApiResponse<T>>(done => { resolve = done; });
  return { promise, finish: (data: T) => resolve(ok(data)) };
}

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
  Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } });
});

beforeEach(() => {
  vi.resetAllMocks();
  vi.spyOn(message, 'success').mockImplementation(vi.fn());
  vi.spyOn(message, 'error').mockImplementation(vi.fn());
  writeText.mockResolvedValue(undefined);
  vi.mocked(getServerInfo).mockResolvedValue(ok<ServerInfo>({
    configuredUrl: 'http://shell.example.com', effectiveUrl: 'http://shell.example.com', source: 'CONFIG',
    effectiveUrlSecure: false, localOnly: false,
  }));
  vi.mocked(listInstallSessions).mockResolvedValue(ok([]));
});
afterEach(() => {
  cleanup();
  vi.useRealTimers();
  vi.restoreAllMocks();
});

describe('manual Agent installation', () => {
  it('allows HTTP bound, warns that first binding may be intercepted, and displays a copyable command', async () => {
    vi.mocked(createInstallSession).mockResolvedValue(ok(session));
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

  it('discards server settings, sessions and draft input from an earlier opening', async () => {
    const info = deferred<ServerInfo>();
    const list = deferred<HostBootstrapSession[]>();
    vi.mocked(getServerInfo).mockReturnValueOnce(info.promise);
    vi.mocked(listInstallSessions).mockReturnValueOnce(list.promise);
    const modal = (open: boolean) => <ManualInstallModal open={open} onClose={vi.fn()} />;
    const view = render(modal(true));
    fireEvent.change(screen.getByLabelText('Hostname (optional)'), { target: { value: 'old-host' } });
    view.rerender(modal(false));
    view.rerender(modal(true));
    await screen.findByText('Agent callback uses HTTP');
    await act(async () => {
      info.finish({ configuredUrl: null, effectiveUrl: null, source: 'NONE', effectiveUrlSecure: false, localOnly: true });
      list.finish([session]);
    });
    expect(screen.queryByText('edge-1')).toBeNull();
    expect(screen.getByLabelText<HTMLInputElement>('Hostname (optional)').value).toBe('');
    expect(screen.getByRole<HTMLButtonElement>('button', { name: 'Create install command' }).disabled).toBe(false);
  });

  it('submits once and drops a successful creation after an account change', async () => {
    const request = deferred<HostBootstrapSession>();
    vi.mocked(createInstallSession).mockReturnValue(request.promise);
    const refresh = vi.fn();
    render(<ManualInstallModal open onClose={vi.fn()} onRefreshHosts={refresh} />);
    const create = screen.getByRole('button', { name: 'Create install command' });
    act(() => { fireEvent.click(create); fireEvent.click(create); });
    expect(createInstallSession).toHaveBeenCalledOnce();
    act(() => clearSession());
    await act(async () => { request.finish(legacy); });
    expect(listInstallSessions).toHaveBeenCalledTimes(2);
    expect(screen.queryByDisplayValue(legacy.command!)).toBeNull();
    expect(screen.getByRole('button', { name: 'Create install command' })).toBeTruthy();
    expect(message.success).not.toHaveBeenCalled();
    expect(refresh).not.toHaveBeenCalled();
  });

  it.each([{ mode: 'bound' }, { operation: 'REBIND' }, { hostname: 'other' }, { id: ' ' }, { agentId: '' }, { status: 'CANCELLED' }])(
    'does not offer a command for a mismatched receipt: %j', async mismatch => {
      vi.mocked(createInstallSession).mockResolvedValue(ok({ ...legacy, ...mismatch } as HostBootstrapSession));
      const refresh = vi.fn();
      render(<ManualInstallModal open onClose={vi.fn()} onRefreshHosts={refresh} />);
      fireEvent.click(screen.getByRole('button', { name: 'Create install command' }));
      expect(await screen.findByText('Could not create the installation command')).toBeTruthy();
      expect(screen.queryByDisplayValue(legacy.command!)).toBeNull();
      expect(message.success).not.toHaveBeenCalled();
      expect(refresh).not.toHaveBeenCalled();
    },
  );

  it('polls only while visible, serializes slow reads and stops refreshing after close', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(false);
    const slow = deferred<HostBootstrapSession[]>();
    vi.mocked(listInstallSessions).mockResolvedValueOnce(ok([session])).mockReturnValueOnce(slow.promise);
    const refresh = vi.fn();
    const modal = (open: boolean) => <ManualInstallModal open={open} onClose={vi.fn()} onRefreshHosts={refresh} />;
    const view = render(modal(true));
    await screen.findByText('Waiting');
    hidden.mockReturnValue(true);
    await act(async () => { await vi.advanceTimersByTimeAsync(20000); });
    expect(listInstallSessions).toHaveBeenCalledOnce();
    hidden.mockReturnValue(false);
    act(() => { document.dispatchEvent(new Event('visibilitychange')); });
    await act(async () => { await vi.advanceTimersByTimeAsync(30000); });
    expect(listInstallSessions).toHaveBeenCalledTimes(2);
    view.rerender(modal(false));
    await act(async () => { slow.finish([session]); await vi.advanceTimersByTimeAsync(20000); });
    expect(listInstallSessions).toHaveBeenCalledTimes(2);
    expect(refresh).not.toHaveBeenCalled();
  });

  it('removes a command when the same session ID is listed for a different Agent', async () => {
    vi.mocked(createInstallSession).mockResolvedValue(ok(legacy));
    vi.mocked(listInstallSessions).mockResolvedValueOnce(ok([])).mockResolvedValueOnce(ok([{ ...legacy, agentId: 'ag_other' }]));
    render(<ManualInstallModal open onClose={vi.fn()} />);
    fireEvent.click(screen.getByRole('button', { name: 'Create install command' }));
    await screen.findByText('ag_other');
    expect(screen.queryByDisplayValue(legacy.command!)).toBeNull();
    expect(screen.queryByRole('button', { name: /Copy command/ })).toBeNull();
  });

  it('uses the latest manual refresh for both the command and row when a poll arrives late', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    const slow = deferred<HostBootstrapSession[]>();
    vi.mocked(createInstallSession).mockResolvedValue(ok(legacy));
    vi.mocked(listInstallSessions).mockResolvedValueOnce(ok([])).mockResolvedValueOnce(ok([legacy]))
      .mockReturnValueOnce(slow.promise).mockResolvedValueOnce(ok<HostBootstrapSession[]>([{ ...legacy, status: 'COMPLETED' }]));
    render(<ManualInstallModal open onClose={vi.fn()} />);
    fireEvent.click(screen.getByRole('button', { name: 'Create install command' }));
    await screen.findByDisplayValue(legacy.command!);
    await act(async () => { await vi.advanceTimersByTimeAsync(10000); });
    fireEvent.click(screen.getByRole('button', { name: /Refresh sessions/ }));
    await waitFor(() => expect(screen.getAllByText('Completed')).toHaveLength(2));
    await act(async () => { slow.finish([legacy]); await vi.advanceTimersByTimeAsync(20000); });
    expect(listInstallSessions).toHaveBeenCalledTimes(4);
    expect(screen.getAllByText('Completed')).toHaveLength(2);
    expect(screen.queryByRole('button', { name: /Copy command/ })).toBeNull();
  });

  it('keeps the command and row cancelled after an older poll and a stale refresh', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    const slow = deferred<HostBootstrapSession[]>();
    vi.mocked(createInstallSession).mockResolvedValue(ok(legacy));
    vi.mocked(listInstallSessions).mockResolvedValue(ok([legacy])).mockResolvedValueOnce(ok([]))
      .mockResolvedValueOnce(ok([{ ...legacy, command: null }])).mockReturnValueOnce(slow.promise);
    vi.mocked(cancelInstallSession).mockResolvedValue(ok(undefined));
    const refresh = vi.fn();
    render(<ManualInstallModal open onClose={vi.fn()} onRefreshHosts={refresh} />);
    fireEvent.click(screen.getByRole('button', { name: 'Create install command' }));
    await screen.findByDisplayValue(legacy.command!);
    await act(async () => { await vi.advanceTimersByTimeAsync(10000); });
    expect(listInstallSessions).toHaveBeenCalledTimes(3);
    fireEvent.click(await screen.findByRole('button', { name: 'Cancel session' }));
    fireEvent.click(await screen.findByRole('button', { name: 'Confirm' }));
    await waitFor(() => expect(screen.getAllByText('Cancelled')).toHaveLength(2));
    await act(async () => { slow.finish([legacy]); });
    expect(refresh).toHaveBeenCalledTimes(2);
    expect(screen.getAllByText('Cancelled')).toHaveLength(2);
    await act(async () => { fireEvent.click(screen.getByRole('button', { name: /Refresh sessions/ })); });
    expect(listInstallSessions).toHaveBeenCalledTimes(4);
    expect(screen.getAllByText('Cancelled')).toHaveLength(2);
    expect(screen.queryByDisplayValue(legacy.command!)).toBeNull();
    expect(screen.queryByRole('button', { name: 'Cancel session' })).toBeNull();
  });

  it('does not apply an earlier cancellation to a reopened modal with the same session ID', async () => {
    const request = deferred<void>();
    vi.mocked(listInstallSessions).mockResolvedValue(ok([session]));
    vi.mocked(cancelInstallSession).mockReturnValueOnce(request.promise);
    const refresh = vi.fn();
    const modal = (open: boolean) => <ManualInstallModal open={open} onClose={vi.fn()} onRefreshHosts={refresh} />;
    const view = render(modal(true));
    fireEvent.click(await screen.findByRole('button', { name: 'Cancel session' }));
    const confirm = await screen.findByRole('button', { name: 'Confirm' });
    act(() => { fireEvent.click(confirm); fireEvent.click(confirm); });
    expect(cancelInstallSession).toHaveBeenCalledExactlyOnceWith(session.id);
    view.rerender(modal(false));
    view.rerender(modal(true));
    await screen.findByText('Waiting');
    await act(async () => { request.finish(); });
    expect(screen.getByText('Waiting')).toBeTruthy();
    expect(message.success).not.toHaveBeenCalled();
    expect(refresh).not.toHaveBeenCalled();
  });

  it('distinguishes same-name Agents by operation and identity and cancels only the selected session', async () => {
    vi.mocked(listInstallSessions).mockResolvedValue(ok<HostBootstrapSession[]>([
      { ...session, id: 'rebind-session', agentId: 'ag_legacy_identity_11112222', mode: 'legacy', operation: 'REBIND' },
      { ...session, id: 'reinstall-session', agentId: 'ag_bound_identity_33334444', operation: 'REINSTALL' },
    ]));
    vi.mocked(cancelInstallSession).mockResolvedValue(ok(undefined));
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
