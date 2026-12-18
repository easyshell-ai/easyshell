import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { message } from 'antd';
import { clearSession } from '../../../api/request';
import HostActionConfirmModal from './HostActionConfirmModal';
import DeleteHostModal from './DeleteHostModal';
import { performHostAction, listHostActions, listPendingHostCommands, cancelPendingHostCommand } from '../../../api/agentLifecycle';
import { deleteHost, getHostUninstallInfo, uninstallAndDeleteHost } from '../../../api/host';
import type { LifecycleHost } from './actionAvailability';

vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../../i18n/testTranslate');
  return { useTranslation: () => ({ t: (key: string, options?: Record<string, unknown>) => translateForTest('en-US', key, options) }) };
});
vi.mock('../../../api/agentLifecycle', async importOriginal => ({
  ...await importOriginal<typeof import('../../../api/agentLifecycle')>(),
  performHostAction: vi.fn(), listHostActions: vi.fn(), listPendingHostCommands: vi.fn(), cancelPendingHostCommand: vi.fn(),
}));
vi.mock('../../../api/host', () => ({ deleteHost: vi.fn(), getHostUninstallInfo: vi.fn(), uninstallAndDeleteHost: vi.fn() }));

const host: LifecycleHost = {
  agentId: 'ag_power', hostname: 'power-host', generation: 4, status: 1, mode: 'bound', runtime: null, capabilities: null,
};

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
beforeEach(() => {
  vi.resetAllMocks();
  vi.spyOn(message, 'success').mockImplementation(vi.fn());
  vi.mocked(listPendingHostCommands).mockResolvedValue({ code: 200, message: '', data: [] });
});
afterEach(() => { cleanup(); vi.useRealTimers(); vi.restoreAllMocks(); });

describe('high-risk host actions', () => {
  it.each([undefined, null, 0, -1, 1.5, Number.MAX_SAFE_INTEGER + 1])('blocks an invalid generation: %s', generation => {
    render(<HostActionConfirmModal open host={{ ...host, generation }} action="RESTART_AGENT" onClose={vi.fn()} />);
    const submit = screen.getByRole<HTMLButtonElement>('button', { name: 'Confirm action' });
    expect(submit.disabled).toBe(true);
    fireEvent.click(submit);
    expect(performHostAction).not.toHaveBeenCalled();
  });

  it.each([{ generation: undefined }, { generation: 5 }, { agentId: 'AG_POWER' }, { action: 'REBOOT_HOST' }, { id: ' ' }])(
    'rejects a mismatched receipt: %j', async mismatch => {
      const changed = vi.fn();
      vi.mocked(performHostAction).mockResolvedValue({ code: 200, message: 'OK', data: {
        id: 'action-1', agentId: host.agentId, generation: 4, action: 'RESTART_AGENT', status: 'SENT', ...mismatch,
      } } as never);
      render(<HostActionConfirmModal open host={host} action="RESTART_AGENT" onClose={vi.fn()} onChanged={changed} />);
      fireEvent.click(screen.getByRole('button', { name: 'Confirm action' }));
      expect(await screen.findByText('Could not send the host action')).toBeTruthy();
      expect(changed).not.toHaveBeenCalled();
      expect(message.success).not.toHaveBeenCalled();
      expect(listHostActions).not.toHaveBeenCalled();
    },
  );

  it('blocks another submission after the server reports a generation change', async () => {
    vi.mocked(performHostAction).mockResolvedValue({ code: 409, errorCode: 'HOST_GENERATION_CHANGED', message: '', data: null } as never);
    render(<HostActionConfirmModal open host={host} action="RESTART_AGENT" onClose={vi.fn()} />);
    const submit = screen.getByRole<HTMLButtonElement>('button', { name: 'Confirm action' });
    fireEvent.click(submit);
    await screen.findByText('Host generation has changed');
    expect(submit.disabled).toBe(true);
    expect(performHostAction).toHaveBeenCalledTimes(1);
  });

  it('does not publish an exact receipt after the account epoch changes', async () => {
    let finish!: (value: never) => void;
    vi.mocked(performHostAction).mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
    const changed = vi.fn();
    render(<HostActionConfirmModal open host={host} action="RESTART_AGENT" onClose={vi.fn()} onChanged={changed} />);
    fireEvent.click(screen.getByRole('button', { name: 'Confirm action' }));
    await act(async () => { clearSession(); });
    await act(async () => { finish({ code: 200, data: { id: 'action-1', action: 'RESTART_AGENT',
      agentId: host.agentId, generation: 4, status: 'SENT' } } as never); });
    expect(changed).not.toHaveBeenCalled();
    expect(message.success).not.toHaveBeenCalled();
    expect(screen.queryByText('Sent')).toBeNull();
  });

  it('resets confirmation on replacement and discards a late action receipt', async () => {
    let finish!: (value: never) => void;
    vi.mocked(performHostAction).mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
    const changed = vi.fn();
    const modal = (generation: number) => <HostActionConfirmModal open host={{ ...host, generation }}
      action="REBOOT_HOST" onClose={vi.fn()} onChanged={changed} />;
    const view = render(modal(1));
    fireEvent.change(screen.getByLabelText(/Type the hostname to confirm/), { target: { value: host.hostname } });
    fireEvent.click(screen.getByRole('button', { name: 'Confirm action' }));
    view.rerender(modal(2));
    await act(async () => { finish({ code: 200, data: { id: 'action-1', action: 'REBOOT_HOST',
      agentId: host.agentId, generation: 1, status: 'SENT' } } as never); });
    expect(changed).not.toHaveBeenCalled();
    expect(message.success).not.toHaveBeenCalled();
    expect(screen.getByRole<HTMLButtonElement>('button', { name: 'Confirm action' }).disabled).toBe(true);
    expect(screen.queryByText('Sent')).toBeNull();
  });

  it('serializes status polls and ignores a different host generation with the same action ID', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    const receipt = { id: 'action-1', agentId: host.agentId, action: 'RESTART_AGENT', generation: 1, status: 'SENT' };
    vi.mocked(performHostAction).mockResolvedValue({ code: 200, data: receipt } as never);
    let finish!: (value: never) => void;
    vi.mocked(listHostActions).mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
    const view = render(<HostActionConfirmModal open host={{ ...host, generation: 1 }} action="RESTART_AGENT" onClose={vi.fn()} />);
    fireEvent.click(screen.getByRole('button', { name: 'Confirm action' }));
    await screen.findByText('Sent');
    await act(async () => { await vi.advanceTimersByTimeAsync(9000); });
    expect(listHostActions).toHaveBeenCalledTimes(1);
    await act(async () => { finish({ code: 200, data: [{ ...receipt, generation: 2, status: 'COMPLETED' }] } as never); });
    expect(screen.getByText('Sent')).toBeTruthy();
    view.unmount();
    await act(async () => { await vi.advanceTimersByTimeAsync(9000); });
    expect(listHostActions).toHaveBeenCalledTimes(1);
  });

  it('cannot carry managed uninstall or force consent across generations', async () => {
    vi.mocked(getHostUninstallInfo).mockResolvedValue({ code: 200, message: '', data: { managed: true, command: null } });
    const modal = (generation: number) => <DeleteHostModal open host={{ ...host, generation }} onClose={vi.fn()} />;
    const view = render(modal(1));
    fireEvent.click(await screen.findByRole('radio', { name: 'Uninstall Agent and remove host' }));
    fireEvent.click(screen.getByRole('checkbox', { name: /force/i }));
    view.rerender(modal(2));
    expect((await screen.findByRole<HTMLInputElement>('radio', { name: 'Uninstall Agent and remove host' })).checked).toBe(false);
    expect(screen.getByRole<HTMLInputElement>('checkbox', { name: /force/i }).checked).toBe(false);
    expect(uninstallAndDeleteHost).not.toHaveBeenCalled();
    expect(getHostUninstallInfo).toHaveBeenCalledTimes(2);
  });

  it('requires the exact hostname before rebooting and shows the Agent result', async () => {
    vi.mocked(performHostAction).mockResolvedValue({
      code: 200,
      data: { id: 'action-1', agentId: 'ag_power', generation: 4, action: 'REBOOT_HOST', status: 'SENT', createdAt: '2026-11-27T22:00:00Z' },
    } as never);
    render(<HostActionConfirmModal open host={host} action="REBOOT_HOST" onClose={vi.fn()} />);

    const confirm = screen.getByRole('button', { name: 'Confirm action' }) as HTMLButtonElement;
    expect(confirm.disabled).toBe(true);
    fireEvent.change(screen.getByLabelText(/Type the hostname to confirm/), { target: { value: 'wrong-host' } });
    expect(confirm.disabled).toBe(true);
    expect(screen.getByText('The hostname does not match.')).toBeTruthy();
    fireEvent.change(screen.getByLabelText(/Type the hostname to confirm/), { target: { value: 'power-host' } });
    expect(confirm.disabled).toBe(false);
    fireEvent.click(confirm);

    await waitFor(() => expect(performHostAction).toHaveBeenCalledWith('ag_power', {
      action: 'REBOOT_HOST', expectedGeneration: 4, confirm: true, force: undefined, reason: undefined,
    }));
    expect(await screen.findByText('Sent')).toBeTruthy();
  });

  it('states that shutdown cannot be reversed remotely', async () => {
    render(<HostActionConfirmModal open host={host} action="SHUTDOWN_HOST" onClose={vi.fn()} />);
    expect(screen.getByText('There is no remote power-on. You must have console or physical access to start this host again.')).toBeTruthy();
  });

  it('opens the managed uninstall attempt after the server queues it', async () => {
    vi.mocked(getHostUninstallInfo).mockResolvedValue({ code: 200, data: { managed: true, command: null } } as never);
    vi.mocked(uninstallAndDeleteHost).mockResolvedValue({ code: 200, data: { credentialId: 46, attemptId: 'uninstall-1' } } as never);
    const onChanged = vi.fn();
    const onUninstallQueued = vi.fn();
    render(<DeleteHostModal open host={host} onClose={vi.fn()} onChanged={onChanged} onUninstallQueued={onUninstallQueued} />);
    const remote = await screen.findByRole('radio', { name: 'Uninstall Agent and remove host' }) as HTMLInputElement;
    expect(remote.checked).toBe(false);
    fireEvent.click(remote);
    fireEvent.click(screen.getByRole('button', { name: 'Uninstall Agent and remove host' }));
    await waitFor(() => expect(uninstallAndDeleteHost).toHaveBeenCalledWith('ag_power', false));
    expect(deleteHost).not.toHaveBeenCalled();
    expect(onChanged).toHaveBeenCalled();
    expect(onUninstallQueued).toHaveBeenCalledWith(46, 'uninstall-1');
  });

  it('keeps platform-only deletion with a copyable command for manual installs', async () => {
    vi.mocked(getHostUninstallInfo).mockResolvedValue({ code: 200, data: { managed: false, command: '#!/bin/bash\necho manual' } } as never);
    vi.mocked(deleteHost).mockResolvedValue({ code: 200, data: undefined } as never);
    const onChanged = vi.fn();
    render(<DeleteHostModal open host={host} onClose={vi.fn()} onChanged={onChanged} />);
    expect(await screen.findByText('View manual uninstall command')).toBeTruthy();
    expect(screen.queryByRole('radio', { name: 'Uninstall Agent and remove host' })).toBeNull();
    fireEvent.click(screen.getByText('View manual uninstall command'));
    expect(screen.getByDisplayValue(/echo manual/)).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: /removes? the platform record only/i }));
    await waitFor(() => expect(deleteHost).toHaveBeenCalledWith('ag_power', false));
    expect(uninstallAndDeleteHost).not.toHaveBeenCalled();
    expect(onChanged).toHaveBeenCalled();
  });

  it.each([
    { errorCode: 'LIFECYCLE_SESSION_ACTIVE', message: 'Agent operation in progress' },
    { message: 'LIFECYCLE_SESSION_ACTIVE: finish or cancel the waiting lifecycle command first' },
  ])('explains why force cannot remove a host with a pending lifecycle session', async problem => {
    vi.mocked(getHostUninstallInfo).mockResolvedValue({ code: 200, data: { managed: false, command: null } } as never);
    vi.mocked(deleteHost).mockResolvedValue({ code: 409, data: undefined, ...problem });
    const onClose = vi.fn();
    render(<DeleteHostModal open host={{ ...host, lifecyclePending: true }} onClose={onClose} />);

    const help = /Manual install → Install sessions.*Force only bypasses running tasks/;
    expect(screen.getByText(help)).toBeTruthy();
    await screen.findByText('View manual uninstall command');
    fireEvent.click(screen.getByRole('checkbox', { name: /force/i }));
    fireEvent.click(screen.getByRole('button', { name: /removes? the platform record only/i }));

    await waitFor(() => expect(deleteHost).toHaveBeenCalledWith('ag_power', true));
    expect(await screen.findByText(help)).toBeTruthy();
    expect(screen.queryByText(problem.message, { exact: true })).toBeNull();
    expect(onClose).not.toHaveBeenCalled();
  });

  it('lets the user cancel the matching command and then retry removal separately', async () => {
    vi.mocked(getHostUninstallInfo).mockResolvedValue({ code: 200, message: '', data: { managed: false, command: null } });
    const session = { id: 'pending-rebind', agentId: host.agentId, operation: 'REBIND' as const,
      mode: 'legacy' as const, status: 'WAITING' as const, expiresAt: '2027-01-01T00:00:00Z' };
    vi.mocked(listPendingHostCommands).mockResolvedValue({ code: 200, message: '', data: [
      session, { ...session, id: 'other-rebind', agentId: 'ag_other' },
    ] });
    vi.mocked(cancelPendingHostCommand).mockResolvedValue({ code: 200, message: '', data: undefined });
    vi.mocked(deleteHost).mockResolvedValue({ code: 200, message: '', data: undefined });
    const closed = vi.fn();
    render(<DeleteHostModal open host={{ ...host, lifecyclePending: true }} onClose={closed} />);

    fireEvent.click(await screen.findByRole('button', { name: 'Cancel session' }));
    expect(await screen.findByText(/Only cancel if this command has not been run/)).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Confirm' }));
    await waitFor(() => expect(cancelPendingHostCommand).toHaveBeenCalledExactlyOnceWith(host.agentId, session.id));
    await waitFor(() => expect(screen.queryByRole('button', { name: 'Cancel session' })).toBeNull());
    expect(deleteHost).not.toHaveBeenCalled();
    const remove = screen.getByRole<HTMLButtonElement>('button', { name: /removes? the platform record only/i });
    await waitFor(() => expect(remove.disabled).toBe(false));
    fireEvent.click(remove);
    await waitFor(() => expect(deleteHost).toHaveBeenCalledExactlyOnceWith(host.agentId, false));
    await waitFor(() => expect(closed).toHaveBeenCalledOnce());
    expect(message.success).toHaveBeenCalledTimes(2);
  });
});
