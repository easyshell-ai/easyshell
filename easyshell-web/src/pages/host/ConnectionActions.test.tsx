import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import ConnectionActions from './ConnectionActions';
import type { HostCredentialVO } from '../../types';
import { executeManagedOperation, prepareManagedOperation } from '../../api/provision';
vi.mock('../../api/provision', () => ({ executeManagedOperation: vi.fn(), prepareManagedOperation: vi.fn(), reconcileProvision: vi.fn(), getProvisionAttempts: vi.fn(), getProvisionAttempt: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
afterEach(cleanup);
it('executes only the returned frozen confirmation ID after explicit review', async () => {
  const record = { id: 12, provisionStatus: 'EXISTING_INSTALLATION', archived: false, targetRevision: 2, eligibleRevision: null, inspectedAt: '2026-11-12T00:00:00Z' } as HostCredentialVO;
  vi.mocked(prepareManagedOperation).mockResolvedValue({ code: 200, data: { id: 'confirmation-12', operation: 'REINSTALL', installId: 'install-12', installRevision: 3, targetRevision: 2, artifactSha256: 'approved-digest', expiresAt: '2099-11-12T00:00:00Z' } } as never);
  vi.mocked(executeManagedOperation).mockResolvedValue({ code: 200, data: { ...record, provisionStatus: 'QUEUED', latestAttemptId: 'attempt-12' } } as never);
  const updated = vi.fn();
  render(<ConnectionActions record={record} onDeploy={vi.fn()} onArchive={vi.fn()} onUpdated={updated} />);
  fireEvent.click(screen.getByRole('button', { name: 'host.reviewReinstall' }));
  const dialog = await screen.findByRole('dialog');
  expect(await screen.findByText('install-12')).toBeTruthy();
  expect(executeManagedOperation).not.toHaveBeenCalled();
  fireEvent.click(within(dialog).getByRole('button', { name: /OK/ }));
  await waitFor(() => expect(executeManagedOperation).toHaveBeenCalledExactlyOnceWith(12, 'confirmation-12'));
  expect(updated).toHaveBeenCalledOnce();
});
it.each(['QUEUED', 'PREFLIGHT', 'INSTALLED_UNVERIFIED', 'BLOCKED_EXISTING_INSTALLATION', 'INTERRUPTED_UNKNOWN', 'SUCCESS', 'CONNECTING'])('never deploys %s without a safe eligible state', status => {
  render(<ConnectionActions record={{ id: 1, provisionStatus: status } as HostCredentialVO} onDeploy={vi.fn()} onArchive={vi.fn()} />);
  expect((screen.getByRole('button', { name: 'host.deploy' }) as HTMLButtonElement).disabled).toBe(true);
});
it('deploys by credential ID only for eligible nonarchived records', () => {
  const deploy = vi.fn();
  render(<ConnectionActions record={{ id: 12, provisionStatus: 'FRESH_INSTALL_ELIGIBLE', archived: false, targetRevision: 2, eligibleRevision: 2, inspectedAt: '2026-11-12T00:00:00Z' } as HostCredentialVO} onDeploy={deploy} onArchive={vi.fn()} />);
  fireEvent.click(screen.getByRole('button', { name: 'host.deploy' }));
  expect(deploy).toHaveBeenCalledExactlyOnceWith(12);
});
