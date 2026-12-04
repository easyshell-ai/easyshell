import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import ModeSwitchModal from './ModeSwitchModal';
import { getModeSwitchOptions, getModeSwitchStatus, prepareModeSwitch } from '../../../api/agentLifecycle';
import { getServerInfo } from '../../../api/system';
import type { LifecycleHost } from './actionAvailability';

vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../../i18n/testTranslate');
  return { useTranslation: () => ({ t: (key: string, options?: Record<string, unknown>) => translateForTest('en-US', key, options) }) };
});
vi.mock('../../../api/agentLifecycle', () => ({ getModeSwitchOptions: vi.fn(), prepareModeSwitch: vi.fn(), getModeSwitchStatus: vi.fn() }));
vi.mock('../../../api/system', () => ({ getServerInfo: vi.fn() }));

const writeText = vi.fn();
const host: LifecycleHost = {
  agentId: 'ag_mode', hostname: 'mode-host', status: 1, mode: 'legacy', runtime: null, capabilities: null,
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
    data: { configuredUrl: 'https://shell.example.com', effectiveUrl: 'https://shell.example.com', source: 'CONFIG', effectiveUrlSecure: true },
  } as never);
  vi.mocked(getModeSwitchStatus).mockResolvedValue({ code: 404 } as never);
  vi.mocked(getModeSwitchOptions).mockResolvedValue({ code: 200, data: { automatic: false } } as never);
});
afterEach(() => cleanup());

describe('Agent mode switch', () => {
  it('requires explicit confirmation and displays the one-time switch command', async () => {
    vi.mocked(prepareModeSwitch).mockResolvedValue({
      code: 200,
      data: {
        id: 'switch-1', agentId: 'ag_mode', mode: 'bound', operation: 'SWITCH_MODE', fromMode: 'legacy',
        status: 'WAITING', command: 'curl -fsSL -H \'X-EasyShell-Bootstrap: T\' https://shell.example.com/install.sh | sudo bash',
        expiresAt: '2026-11-27T22:00:00Z', serverUrl: 'https://shell.example.com', warnings: ['The host will restart the Agent.'],
      },
    } as never);
    render(<ModeSwitchModal open host={host} onClose={vi.fn()} />);

    expect(await screen.findByText('Switch Agent authentication mode')).toBeTruthy();
    expect(screen.getByText(/Legacy authenticates with a bearer token/)).toBeTruthy();
    expect(screen.queryByText(/Resource-bound dispatch/)).toBeNull();
    const prepare = await screen.findByRole('button', { name: 'Generate switch command' }) as HTMLButtonElement;
    expect(prepare.disabled).toBe(true);
    fireEvent.click(screen.getByLabelText(/I confirm the switch/));
    expect(prepare.disabled).toBe(false);
    fireEvent.click(prepare);

    await waitFor(() => expect(prepareModeSwitch).toHaveBeenCalledWith('ag_mode', { targetMode: 'bound', confirm: true, expectedAutomatic: false }));
    expect(await screen.findByDisplayValue(/X-EasyShell-Bootstrap/)).toBeTruthy();
    expect(screen.getByText('The host will restart the Agent.')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: /Copy command/ }));
    await waitFor(() => expect(writeText).toHaveBeenCalled());
  });

  it('runs over SSH for a managed host and waits for reconnection instead of showing a command', async () => {
    vi.mocked(getModeSwitchOptions).mockResolvedValue({ code: 200, data: { automatic: true } } as never);
    vi.mocked(prepareModeSwitch).mockResolvedValue({ code: 200, data: {
      id: 'switch-auto', autoExecuted: true, status: 'WAITING',
    } } as never);
    render(<ModeSwitchModal open host={host} onClose={vi.fn()} />);
    const run = await screen.findByRole('button', { name: 'Run now' }) as HTMLButtonElement;
    expect(run.disabled).toBe(true);
    expect(screen.queryByRole('button', { name: 'Generate switch command' })).toBeNull();
    fireEvent.click(screen.getByLabelText(/I confirm the switch/));
    fireEvent.click(run);
    expect(await screen.findByText(/Waiting for the Agent to switch mode/)).toBeTruthy();
    expect(prepareModeSwitch).toHaveBeenCalledWith('ag_mode', { targetMode: 'bound', confirm: true, expectedAutomatic: true });
  });

  it('warns about HTTP and allows bound to legacy while online with a disconnect warning', async () => {
    vi.mocked(getServerInfo).mockResolvedValue({
      code: 200,
      data: { configuredUrl: 'http://shell.example.com', effectiveUrl: 'http://shell.example.com', source: 'CONFIG', effectiveUrlSecure: false },
    } as never);
    vi.mocked(prepareModeSwitch).mockResolvedValue({
      code: 200,
      data: {
        id: 'switch-online', agentId: 'ag_mode', mode: 'legacy', operation: 'SWITCH_MODE', fromMode: 'bound',
        status: 'WAITING', command: 'curl -fsSL -H \'X-EasyShell-Bootstrap: T\' https://shell.example.com/install.sh | sudo bash',
        expiresAt: '2026-11-27T22:00:00Z', serverUrl: 'https://shell.example.com', warnings: ['The Agent will briefly disconnect.'],
      },
    } as never);
    render(<ModeSwitchModal open host={{ ...host, mode: 'bound' }} onClose={vi.fn()} />);

    expect(await screen.findByText('The current connection is HTTP. Identity binding still works, but transport is not encrypted and the first bind may be intercepted.')).toBeTruthy();
    expect(await screen.findByText(/old bound credentials remain valid until the new Agent registers/)).toBeTruthy();
    expect(screen.getByText(/make sure you can log in through SSH or the host console/)).toBeTruthy();
    fireEvent.click(screen.getByLabelText(/I must run the command on the host/));
    const prepare = screen.getByRole('button', { name: 'Generate switch command' }) as HTMLButtonElement;
    expect(prepare.disabled).toBe(false);
    fireEvent.click(prepare);
    await waitFor(() => expect(prepareModeSwitch).toHaveBeenCalledWith('ag_mode', { targetMode: 'legacy', confirm: true, expectedAutomatic: false }));
  });

  it('keeps polling after an uncertain SSH result and refreshes the host on completion', async () => {
    vi.mocked(getModeSwitchOptions).mockResolvedValue({ code: 200, data: { automatic: true } } as never);
    vi.mocked(prepareModeSwitch).mockResolvedValue({ code: 200, data: {
      id: 'switch-auto', autoExecuted: true, status: 'WAITING', executionStatus: 'UNKNOWN',
    } } as never);
    vi.mocked(getModeSwitchStatus).mockResolvedValueOnce({ code: 200, data: { status: 'WAITING' } } as never)
      .mockResolvedValueOnce({ code: 200, data: { status: 'COMPLETED' } } as never);
    const onChanged = vi.fn();
    render(<ModeSwitchModal open host={host} onClose={vi.fn()} onChanged={onChanged} />);
    const run = await screen.findByRole('button', { name: 'Run now' });
    vi.useFakeTimers();
    try {
      fireEvent.click(screen.getByLabelText(/I confirm the switch/));
      await act(async () => { fireEvent.click(run); });
      expect(screen.getByText(/SSH did not confirm the outcome/)).toBeTruthy();
      expect(onChanged).toHaveBeenCalledTimes(1);
      await act(async () => { await vi.advanceTimersByTimeAsync(5000); });
      expect(getModeSwitchStatus).toHaveBeenCalledWith('ag_mode', 'switch-auto');
      expect(screen.getByText(/SSH did not confirm the outcome/)).toBeTruthy();
      await act(async () => { await vi.advanceTimersByTimeAsync(5000); });
      expect(screen.getByText('Mode switch completed.')).toBeTruthy();
      expect(onChanged).toHaveBeenCalledTimes(2);
      await act(async () => { await vi.advanceTimersByTimeAsync(5000); });
      expect(getModeSwitchStatus).toHaveBeenCalledTimes(2);
    } finally {
      vi.useRealTimers();
    }
  });

});
