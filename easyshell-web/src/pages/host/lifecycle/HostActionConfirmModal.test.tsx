import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import HostActionConfirmModal from './HostActionConfirmModal';
import DeleteHostModal from './DeleteHostModal';
import { performHostAction } from '../../../api/agentLifecycle';
import { deleteHost } from '../../../api/host';
import type { LifecycleHost } from './actionAvailability';

vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../../i18n/testTranslate');
  return { useTranslation: () => ({ t: (key: string, options?: Record<string, unknown>) => translateForTest('en-US', key, options) }) };
});
vi.mock('../../../api/agentLifecycle', () => ({ performHostAction: vi.fn() }));
vi.mock('../../../api/host', () => ({ deleteHost: vi.fn() }));

const host: LifecycleHost = {
  agentId: 'ag_power', hostname: 'power-host', status: 1, mode: 'bound', runtime: null, capabilities: null,
};

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
beforeEach(() => vi.resetAllMocks());
afterEach(() => cleanup());

describe('high-risk host actions', () => {
  it('requires the exact hostname before rebooting and shows the Agent result', async () => {
    vi.mocked(performHostAction).mockResolvedValue({
      code: 200,
      data: { id: 'action-1', agentId: 'ag_power', action: 'REBOOT_HOST', status: 'SENT', createdAt: '2026-11-27T22:00:00Z' },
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
      action: 'REBOOT_HOST', confirm: true, force: undefined, reason: undefined,
    }));
    expect(await screen.findByText('Sent')).toBeTruthy();
  });

  it('states that shutdown cannot be reversed remotely', async () => {
    render(<HostActionConfirmModal open host={host} action="SHUTDOWN_HOST" onClose={vi.fn()} />);
    expect(screen.getByText('There is no remote power-on. You must have console or physical access to start this host again.')).toBeTruthy();
  });

  it('warns that deleting a host does not uninstall the local Agent', async () => {
    vi.mocked(deleteHost).mockResolvedValue({ code: 200, data: undefined } as never);
    const onChanged = vi.fn();
    render(<DeleteHostModal open host={host} onClose={vi.fn()} onChanged={onChanged} />);
    expect(await screen.findByText('The Agent is not uninstalled')).toBeTruthy();
    expect(screen.getByText(/remain running on the host/)).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'Delete host' }));
    await waitFor(() => expect(deleteHost).toHaveBeenCalledWith('ag_power'));
    expect(onChanged).toHaveBeenCalled();
  });
});
