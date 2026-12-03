import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import ConnectionActions from './ConnectionActions';
import type { HostCredentialVO } from '../../types';
import { executeManagedOperation, prepareManagedOperation, takeoverProvision } from '../../api/provision';
vi.mock('../../api/provision', () => ({ executeManagedOperation: vi.fn(), prepareManagedOperation: vi.fn(), reconcileProvision: vi.fn(), takeoverProvision: vi.fn(), getProvisionAttempts: vi.fn(), getProvisionAttempt: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
afterEach(cleanup);
it('executes only the returned frozen confirmation ID after explicit review', async () => {
  const record = { id: 12, provisionStatus: 'EXISTING_INSTALLATION', archived: false, targetRevision: 2, eligibleRevision: null, inspectedAt: '2026-11-12T00:00:00Z', managedInstallAvailable: true } as HostCredentialVO;
  vi.mocked(prepareManagedOperation).mockResolvedValue({ code: 200, data: { id: 'confirmation-12', operation: 'REINSTALL', installId: 'install-12', installRevision: 3, targetRevision: 2, artifactSha256: 'approved-digest', expiresAt: '2099-11-12T00:00:00Z' } } as never);
  vi.mocked(executeManagedOperation).mockResolvedValue({ code: 200, data: { ...record, provisionStatus: 'QUEUED', latestAttemptId: 'attempt-12' } } as never);
  const updated = vi.fn();
  render(<ConnectionActions record={record} onDeploy={vi.fn()} onArchive={vi.fn()} onUpdated={updated} />);
  fireEvent.click(screen.getByRole('button', { name: /common\.actions/ }));
  fireEvent.click(await screen.findByText('host.managedReinstall'));
  const dialog = await screen.findByRole('dialog');
  expect(await screen.findByText('install-12')).toBeTruthy();
  expect(executeManagedOperation).not.toHaveBeenCalled();
  fireEvent.click(within(dialog).getByRole('button', { name: /OK/ }));
  await waitFor(() => expect(executeManagedOperation).toHaveBeenCalledExactlyOnceWith(12, 'confirmation-12'));
  expect(updated).toHaveBeenCalledOnce();
});
it('hides managed operations unless a proven managed install exists', async () => {
  const record = { id: 12, ip: '10.0.0.9', provisionStatus: 'EXISTING_INSTALLATION', archived: false, targetRevision: 2, eligibleRevision: null, inspectedAt: '2026-11-12T00:00:00Z', managedInstallAvailable: false } as HostCredentialVO;
  render(<ConnectionActions record={record} onDeploy={vi.fn()} onArchive={vi.fn()} />);
  fireEvent.click(screen.getByRole('button', { name: /common\.actions/ }));
  expect(await screen.findByText('host.attemptHistory')).toBeTruthy();
  expect(screen.queryByText('host.managedReinstall')).toBeNull();
  expect(screen.queryByText('host.managedUninstall')).toBeNull();
});
it('requires the exact host IP before taking over an existing installation', async () => {
  const record = { id: 12, ip: '10.0.0.9', provisionStatus: 'EXISTING_INSTALLATION', archived: false, targetRevision: 2, eligibleRevision: null, inspectedAt: '2026-11-12T00:00:00Z' } as HostCredentialVO;
  vi.mocked(takeoverProvision).mockResolvedValue({ code: 200, data: { ...record, provisionStatus: 'QUEUED', latestAttemptId: 'attempt-12' } } as never);
  const updated = vi.fn();
  render(<ConnectionActions record={record} onDeploy={vi.fn()} onArchive={vi.fn()} onUpdated={updated} />);
  fireEvent.click(screen.getByRole('button', { name: 'host.takeoverExisting' }));
  const dialog = await screen.findByRole('dialog');
  const ok = within(dialog).getByRole('button', { name: 'host.takeoverExisting' }) as HTMLButtonElement;
  expect(ok.disabled).toBe(true);
  fireEvent.change(within(dialog).getByPlaceholderText('10.0.0.9'), { target: { value: '10.0.0.9' } });
  await waitFor(() => expect(ok.disabled).toBe(false));
  fireEvent.click(ok);
  await waitFor(() => expect(takeoverProvision).toHaveBeenCalledExactlyOnceWith(12, '10.0.0.9'));
  expect(updated).toHaveBeenCalledOnce();
});
it.each(['QUEUED', 'PREFLIGHT', 'INSTALLED_UNVERIFIED', 'BLOCKED_EXISTING_INSTALLATION', 'INTERRUPTED_UNKNOWN', 'SUCCESS', 'CONNECTING'])('never offers deploy for %s without a safe eligible state', status => {
  render(<ConnectionActions record={{ id: 1, provisionStatus: status } as HostCredentialVO} onDeploy={vi.fn()} onArchive={vi.fn()} />);
  expect(screen.queryByRole('button', { name: 'host.deploy' })).toBeNull();
  expect((screen.getByRole('button', { name: 'host.inspectTarget' }) as HTMLButtonElement).disabled).toBe(true);
});
it('deploys by credential ID only for eligible nonarchived records', () => {
  const deploy = vi.fn();
  render(<ConnectionActions record={{ id: 12, provisionStatus: 'FRESH_INSTALL_ELIGIBLE', archived: false, targetRevision: 2, eligibleRevision: 2, inspectedAt: '2026-11-12T00:00:00Z' } as HostCredentialVO} onDeploy={deploy} onArchive={vi.fn()} />);
  fireEvent.click(screen.getByRole('button', { name: 'host.deploy' }));
  expect(deploy).toHaveBeenCalledExactlyOnceWith(12);
});
