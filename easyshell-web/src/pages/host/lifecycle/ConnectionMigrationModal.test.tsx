import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import ConnectionMigrationModal from './ConnectionMigrationModal';
import { migrateConnection } from '../../../api/agentLifecycle';
import { getServerInfo } from '../../../api/system';
import type { LifecycleHost } from './actionAvailability';

vi.mock('react-i18next', async () => {
  const { translateForTest } = await import('../../../i18n/testTranslate');
  return { useTranslation: () => ({ t: (key: string, options?: Record<string, unknown>) => translateForTest('en-US', key, options) }) };
});
vi.mock('../../../api/agentLifecycle', () => ({ migrateConnection: vi.fn(), getConnectionMigrationStatus: vi.fn() }));
vi.mock('../../../api/system', () => ({ getServerInfo: vi.fn() }));

const writeText = vi.fn();
const host: LifecycleHost = { agentId: 'ag_url', hostname: 'url-host', status: 1, mode: 'legacy', runtime: null, capabilities: null };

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
afterEach(() => cleanup());

describe('Agent server address migration', () => {
  it('prepares and copies a legacy migration command', async () => {
    vi.mocked(migrateConnection).mockResolvedValue({
      code: 200,
      data: {
        id: 'migrate-1', agentId: 'ag_url', mode: 'legacy', operation: 'MIGRATE_URL', status: 'WAITING',
        command: 'curl -fsSL -H \'X-EasyShell-Bootstrap: T\' https://new.example.com/install.sh | sudo bash',
        expiresAt: '2026-11-27T22:00:00Z', serverUrl: 'https://new.example.com',
      },
    } as never);
    render(<ConnectionMigrationModal open host={host} onClose={vi.fn()} />);

    const input = await screen.findByLabelText('New address');
    expect((input as HTMLInputElement).value).toBe('https://old.example.com');
    fireEvent.change(input, { target: { value: 'https://new.example.com' } });
    fireEvent.click(screen.getByRole('button', { name: 'Confirm address update' }));

    await waitFor(() => expect(migrateConnection).toHaveBeenCalledWith('ag_url', { targetUrl: 'https://new.example.com', confirm: true }));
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
    await waitFor(() => expect(migrateConnection).toHaveBeenCalledWith('ag_url', { targetUrl: 'https://new.example.com', confirm: true }));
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
        id: 'migrate-uncertain', agentId: 'ag_url', mode: 'legacy', operation: 'MIGRATE_URL', status: 'WAITING',
        expiresAt: '2026-12-05T00:00:00Z', autoExecuted: true, executionStatus: 'UNKNOWN',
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
