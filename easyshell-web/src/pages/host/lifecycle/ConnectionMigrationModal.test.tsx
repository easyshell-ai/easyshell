import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import ConnectionMigrationModal from './ConnectionMigrationModal';
import { getConnectionMigrationStatus, migrateConnection } from '../../../api/agentLifecycle';
import { clearSession } from '../../../api/request';
import { getServerInfo } from '../../../api/system';
import type { LifecycleHost } from './actionAvailability';

vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../../i18n/testTranslate');
  return { useTranslation: () => ({ t: (key: string, options?: Record<string, unknown>) => translateForTest('en-US', key, options) }) };
});
vi.mock('../../../api/agentLifecycle', async importOriginal => ({
  ...await importOriginal<typeof import('../../../api/agentLifecycle')>(),
  migrateConnection: vi.fn(), getConnectionMigrationStatus: vi.fn(),
}));
vi.mock('../../../api/system', () => ({ getServerInfo: vi.fn() }));

const writeText = vi.fn();
const host: LifecycleHost = { agentId: 'ag_url', hostname: 'url-host', generation: 4, status: 1, mode: 'legacy', runtime: null, capabilities: null };
const receipt = {
  id: 'migrate-1', agentId: host.agentId, generation: 4, mode: 'legacy', fromMode: 'legacy', operation: 'MIGRATE_URL',
  status: 'WAITING', serverUrl: 'https://new.example.com', autoExecuted: true, expiresAt: '2026-12-05T00:00:00Z',
} as const;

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
    data: { configuredUrl: 'https://old.example.com', effectiveUrl: 'https://old.example.com', source: 'CONFIG', effectiveUrlSecure: true },
  } as never);
});
afterEach(() => { cleanup(); vi.useRealTimers(); });

describe('Agent server address migration', () => {
  it.each([undefined, 0, 1.5, Number.MAX_SAFE_INTEGER + 1])('requires a valid host generation %s', generation => {
    render(<ConnectionMigrationModal open host={{ ...host, generation }} recommendedUrl={receipt.serverUrl} onClose={vi.fn()} />);
    const submit = screen.getByRole<HTMLButtonElement>('button', { name: 'Confirm address update' });
    expect(submit.disabled).toBe(true);
    fireEvent.click(submit);
    expect(migrateConnection).not.toHaveBeenCalled();
  });

  it.each([{ agentId: 'AG_URL' }, { generation: 5 }, { operation: 'SWITCH_MODE' }, { id: '' },
    { serverUrl: 'https://other.example.com' }])('never displays a mismatched command: %j', async mismatch => {
    vi.mocked(migrateConnection).mockResolvedValue({ code: 200, data: {
      ...receipt, autoExecuted: false, command: 'wrong-command', ...mismatch,
    } } as never);
    const changed = vi.fn();
    render(<ConnectionMigrationModal open host={host} recommendedUrl={receipt.serverUrl} onClose={vi.fn()} onChanged={changed} />);
    fireEvent.click(screen.getByRole('button', { name: 'Confirm address update' }));
    await screen.findByText('Could not prepare the address migration');
    expect(screen.queryByDisplayValue('wrong-command')).toBeNull();
    expect(changed).not.toHaveBeenCalled();
    expect(getConnectionMigrationStatus).not.toHaveBeenCalled();
  });

  it('does not use a message as the business code', async () => {
    vi.mocked(migrateConnection).mockResolvedValue({ code: 409, message: 'AGENT_MIGRATION_TARGET_UNVERIFIED' } as never);
    render(<ConnectionMigrationModal open host={host} recommendedUrl={receipt.serverUrl} onClose={vi.fn()} />);
    fireEvent.click(screen.getByRole('button', { name: 'Confirm address update' }));
    await screen.findByText('Could not prepare the address migration');
    expect(screen.queryByText(/The address was not changed/)).toBeNull();
  });

  it('keeps the previous status for a foreign session, serializes polling and aborts on account change', async () => {
    const changed = vi.fn();
    let finish!: (value: never) => void;
    vi.mocked(migrateConnection).mockResolvedValue({ code: 200, message: '', data: receipt });
    vi.mocked(getConnectionMigrationStatus)
      .mockResolvedValueOnce({ code: 200, message: '', data: { ...receipt, id: 'other', status: 'COMPLETED' } })
      .mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
    render(<ConnectionMigrationModal open host={host} recommendedUrl={receipt.serverUrl} onClose={vi.fn()} onChanged={changed} />);
    vi.useFakeTimers();
    await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'Confirm address update' })); });
    await act(async () => { await vi.advanceTimersByTimeAsync(20000); });
    expect(getConnectionMigrationStatus).toHaveBeenCalledTimes(2);
    expect(screen.getByText(/New address applied/)).toBeTruthy();
    const signal = vi.mocked(getConnectionMigrationStatus).mock.calls[1][2];
    await act(async () => { clearSession(); });
    expect(signal?.aborted).toBe(true);
    await act(async () => { finish({ code: 200, data: { ...receipt, status: 'COMPLETED' } } as never); });
    expect(changed).toHaveBeenCalledTimes(1);
    expect(screen.queryByText(/registered through the new address/)).toBeNull();
  });

  it('prepares and copies a legacy migration command', async () => {
    vi.mocked(migrateConnection).mockResolvedValue({
      code: 200,
      data: {
        ...receipt, autoExecuted: false,
        command: 'curl -fsSL -H \'X-EasyShell-Bootstrap: T\' https://new.example.com/install.sh | sudo bash',
        expiresAt: '2026-11-27T22:00:00Z', serverUrl: 'https://new.example.com',
      },
    } as never);
    render(<ConnectionMigrationModal open host={host} onClose={vi.fn()} />);

    const input = await screen.findByLabelText('New address');
    await waitFor(() => expect((input as HTMLInputElement).value).toBe('https://old.example.com'));
    fireEvent.change(input, { target: { value: 'https://new.example.com' } });
    fireEvent.click(screen.getByRole('button', { name: 'Confirm address update' }));

    await waitFor(() => expect(migrateConnection).toHaveBeenCalledWith('ag_url', { targetUrl: 'https://new.example.com', confirm: true, expectedGeneration: 4 }));
    expect(await screen.findByDisplayValue(/X-EasyShell-Bootstrap/)).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: /Copy command/ }));
    await waitFor(() => expect(writeText).toHaveBeenCalled());
  });

  it.each([0, 1])('allows a bound host to request a migration while status is %s', async (status) => {
    vi.mocked(migrateConnection).mockResolvedValue({ code: 409 } as never);
    render(<ConnectionMigrationModal open host={{ ...host, mode: 'bound', status }} onClose={vi.fn()} />);
    const input = await screen.findByLabelText('New address');
    fireEvent.change(input, { target: { value: 'https://new.example.com' } });
    const submit = screen.getByRole('button', { name: 'Confirm address update' }) as HTMLButtonElement;
    expect(submit.disabled).toBe(false);
    fireEvent.click(submit);
    await waitFor(() => expect(migrateConnection).toHaveBeenCalledWith('ag_url', { targetUrl: 'https://new.example.com', confirm: true, expectedGeneration: 4 }));
  });

  it('shows that the address was not changed when the target check fails', async () => {
    vi.mocked(migrateConnection).mockResolvedValue({ code: 409, errorCode: 'AGENT_MIGRATION_TARGET_UNVERIFIED' } as never);
    const changed = vi.fn();
    render(<ConnectionMigrationModal open host={host} onClose={vi.fn()} onChanged={changed} />);
    const input = await screen.findByLabelText('New address');
    fireEvent.change(input, { target: { value: 'https://unreachable.example.test' } });
    fireEvent.click(screen.getByRole('button', { name: 'Confirm address update' }));
    expect(await screen.findByText(/The address was not changed/)).toBeTruthy();
    expect(changed).toHaveBeenCalledOnce();
  });

  it('does not claim the address changed when SSH lost the operation outcome', async () => {
    vi.mocked(migrateConnection).mockResolvedValue({
      code: 200,
      message: 'success',
      data: {
        ...receipt, id: 'migrate-uncertain', executionStatus: 'UNKNOWN',
      },
    });
    render(<ConnectionMigrationModal open host={host} onClose={vi.fn()} />);
    const input = await screen.findByLabelText('New address');
    fireEvent.change(input, { target: { value: 'https://new.example.com' } });
    fireEvent.click(screen.getByRole('button', { name: 'Confirm address update' }));
    expect(await screen.findByText(/Registration through the new address could not be confirmed/)).toBeTruthy();
    expect(screen.queryByText(/New address applied/)).toBeNull();
  });
});
