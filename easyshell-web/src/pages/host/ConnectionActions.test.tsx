import { afterEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import ConnectionActions from './ConnectionActions';
import type { HostCredentialVO } from '../../types';
import { executeManagedOperation, prepareManagedOperation, takeoverProvision } from '../../api/provision';
vi.mock('../../api/provision', () => ({ executeManagedOperation: vi.fn(), prepareManagedOperation: vi.fn(), reconcileProvision: vi.fn(), takeoverProvision: vi.fn(), getProvisionAttempts: vi.fn(), getProvisionAttempt: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
afterEach(() => { cleanup(); vi.clearAllMocks(); });

it.each(['TAKEOVER_SYSTEMD_DROP_IN', 'TAKEOVER_INIT_SCRIPT', 'TAKEOVER_LAYOUT_UNVERIFIED'])(
  'offers another inspection instead of repeating a blocked takeover: %s', async attemptSummary => {
    const record = { id: 12, provisionStatus: 'BLOCKED_EXISTING_INSTALLATION', targetRevision: 2, attemptSummary } as HostCredentialVO;
    render(<ConnectionActions record={record} onDeploy={vi.fn()} onArchive={vi.fn()} />);
    expect((screen.getByRole('button', { name: 'host.inspectTarget' }) as HTMLButtonElement).disabled).toBe(false);
    fireEvent.click(screen.getByRole('button', { name: /common\.actions/ }));
    await screen.findByText('host.archiveRecord');
    expect(screen.queryByText('host.takeoverExisting')).toBeNull();
    expect(screen.queryByText('host.deploy')).toBeNull();
  },
);

it('allows a new takeover after the legacy catch-all failure without another inspection', async () => {
  const record = { id: 12, ip: '10.0.0.9', targetRevision: 2, provisionStatus: 'FAILED',
    latestAttemptOperation: 'TAKEOVER', attemptSummary: 'TAKEOVER_UNSUPPORTED_INSTALLATION' } as HostCredentialVO;
  render(<ConnectionActions record={record} onDeploy={vi.fn()} onArchive={vi.fn()} />);
  fireEvent.click(screen.getByRole('button', { name: 'host.takeoverExisting' }));
  expect(await screen.findByRole('dialog')).toBeTruthy();
  expect(takeoverProvision).not.toHaveBeenCalled();
});

it('discards a delayed managed review after a target revision change, including an ABA change', async () => {
  const record = { id: 12, ip: '10.0.0.9', provisionStatus: 'EXISTING_INSTALLATION', targetRevision: 2,
    managedInstallAvailable: true } as HostCredentialVO;
  let finish!: (value: never) => void;
  vi.mocked(prepareManagedOperation).mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
  const actions = (targetRevision: number) => <ConnectionActions record={{ ...record, targetRevision }}
    onDeploy={vi.fn()} onArchive={vi.fn()} />;
  const view = render(actions(2));
  fireEvent.click(screen.getByRole('button', { name: /common\.actions/ }));
  fireEvent.click(await screen.findByText('host.managedReinstall'));
  await waitFor(() => expect(prepareManagedOperation).toHaveBeenCalledWith(12, 'REINSTALL'));
  view.rerender(actions(3));
  view.rerender(actions(2));
  await act(async () => { finish({ code: 200, data: { id: 'old', operation: 'REINSTALL', installId: 'old-install',
    installRevision: 3, targetRevision: 2, expiresAt: '2099-11-12T00:00:00Z' } } as never); });
  expect(screen.queryByRole('dialog')).toBeNull();
  expect(executeManagedOperation).not.toHaveBeenCalled();
});

it('does not publish takeover results for a replaced connection', async () => {
  const record = { id: 12, ip: '10.0.0.9', provisionStatus: 'EXISTING_INSTALLATION', targetRevision: 2 } as HostCredentialVO;
  let finish!: (value: never) => void;
  vi.mocked(takeoverProvision).mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
  const props = { onDeploy: vi.fn(), onArchive: vi.fn(), onUpdated: vi.fn(), onHistory: vi.fn() };
  const view = render(<ConnectionActions record={record} {...props} />);
  fireEvent.click(screen.getByRole('button', { name: 'host.takeoverExisting' }));
  const dialog = within(await screen.findByRole('dialog'));
  fireEvent.change(dialog.getByPlaceholderText(record.ip), { target: { value: record.ip } });
  fireEvent.click(dialog.getByRole('button', { name: 'host.takeoverExisting' }));
  await waitFor(() => expect(takeoverProvision).toHaveBeenCalledOnce());
  view.rerender(<ConnectionActions record={{ ...record, targetRevision: 3 }} {...props} />);
  await act(async () => { finish({ code: 200, data: { ...record, latestAttemptId: 'old' } } as never); });
  expect(props.onUpdated).not.toHaveBeenCalled();
  expect(props.onHistory).not.toHaveBeenCalled();
});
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
  expect(within(dialog).getAllByRole('alert')).toHaveLength(1);
  expect(within(dialog).getByText('host.takeoverWarning')).toBeTruthy();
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
