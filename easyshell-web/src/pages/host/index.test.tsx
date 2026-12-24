import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import Host from './index';
import { getAgentMetrics, getHostInventoryTags, getHostList } from '../../api/host';
import { prepareHostRecovery } from '../../api/agentLifecycle';
import { getProvisionList, importCsv, provisionHost } from '../../api/provision';
import { getServerInfo } from '../../api/system';
import { AxiosError, type AxiosResponse } from 'axios';
import { applyTagSuggestions, generateTagSuggestions, readTagApplication, retryTagApplication } from '../../api/tagSuggestions';
import type { TagApplicationItem, TagSuggestionCandidate, TagSuggestionProposal } from '../../api/tagSuggestions';
import { addTagToAgent, getAgentTags as readTagsAfterWrite, getTagList } from '../../api/tag';
import { getMe } from '../../api/auth';
import type { ApiResponse } from '../../types';

vi.mock('react-router-dom', () => ({
  useNavigate: () => vi.fn(), useSearchParams: () => [new URLSearchParams(), vi.fn()],
  Link: ({ to, children }: { to: string; children: React.ReactNode }) => <a href={to}>{children}</a>,
}));
vi.mock('react-i18next', async () => {
  const { default: en } = await import('../../i18n/locales/en-US.json');
  const { inventoryAuditFor } = await import('../../i18n/inventoryAudit');
  const { createInstance } = await import('i18next');
  const i18n = createInstance();
  await i18n.init({ lng: 'en', resources: { en: { translation: {
    hostTagSuggestions: en.hostTagSuggestions,
    inventoryTable: en.inventoryTable,
    inventoryAudit: inventoryAuditFor('en-US'),
  } } } });
  return { useTranslation: () => ({ t: i18n.t, i18n }) };
});
vi.mock('../../api/tagSuggestions', async importOriginal => ({
  ...(await importOriginal<typeof import('../../api/tagSuggestions')>()),
  generateTagSuggestions: vi.fn(), applyTagSuggestions: vi.fn(), readTagApplication: vi.fn(), retryTagApplication: vi.fn(),
}));
vi.mock('../../api/tag', () => ({ getTagList: vi.fn(), addTagToAgent: vi.fn(), getAgentTags: vi.fn() }));
vi.mock('../../api/auth', () => ({ getMe: vi.fn() }));
vi.mock('../../api/host', () => ({ getHostList: vi.fn(), getHostInventoryTags: vi.fn(), getAgentMetrics: vi.fn(), deleteHost: vi.fn(), deleteCredential: vi.fn() }));
vi.mock('../../api/agentLifecycle', async importOriginal => ({
  ...(await importOriginal<typeof import('../../api/agentLifecycle')>()), prepareHostRecovery: vi.fn(),
}));
vi.mock('../../api/cluster', () => ({ getClusterList: vi.fn().mockResolvedValue({ code: 200, data: [] }), getClusterDetail: vi.fn() }));
vi.mock('../../api/provision', () => ({ getProvisionList: vi.fn(), getProvisionAttempts: vi.fn(), getProvisionById: vi.fn(), provisionHost: vi.fn(), deleteProvision: vi.fn(), retryProvision: vi.fn(), resetProvisionHostKey: vi.fn(), batchDeploy: vi.fn(), importCsv: vi.fn(), downloadTemplate: vi.fn(), reinstallByCredentialId: vi.fn() }));
vi.mock('../../api/system', () => ({ getServerInfo: vi.fn() }));
vi.mocked(getAgentMetrics).mockResolvedValue({ code: 200, data: [] } as never);
vi.mock('../../hooks/useVersion', () => ({ useVersion: () => undefined }));
beforeEach(() => {
  vi.mocked(getProvisionList).mockResolvedValue({ code: 200, data: [] } as never);
  vi.mocked(getHostInventoryTags).mockReset().mockResolvedValue({ code: 200, data: {} } as never);
  vi.mocked(getServerInfo).mockResolvedValue({ code: 200, data: {
    configuredUrl: 'https://easyshell.example.com',
    effectiveUrl: 'https://easyshell.example.com',
    source: 'CONFIG',
    effectiveUrlSecure: true,
    localOnly: false,
  } } as never);
});
afterEach(() => { cleanup(); sessionStorage.clear(); vi.useRealTimers(); });
Object.defineProperty(window, 'matchMedia', { writable: true, value: (media: string) => ({
  matches: media.startsWith('(min-width'), addListener: vi.fn(), removeListener: vi.fn(), addEventListener: vi.fn(), removeEventListener: vi.fn(),
}) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
describe('connection records', () => {
  it('validates the target and port, posts only the selected credential and protects a rejected draft', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [] } as never);
    let finish!: (response: never) => void;
    vi.mocked(provisionHost).mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
    render(<Host />);
    fireEvent.click(screen.getAllByRole('button', { name: 'host.addServer' })[0]);
    const dialog = within(await screen.findByRole('dialog'));
    const target = dialog.getByLabelText('host.targetAddress');
    const port = dialog.getByLabelText('host.sshPort');
    fireEvent.change(target, { target: { value: '999.999.999.999' } });
    fireEvent.change(port, { target: { value: '22.5' } });
    fireEvent.change(dialog.getByLabelText('host.password'), { target: { value: 'inactive' } });
    fireEvent.click(dialog.getByRole('button', { name: 'host.addOnly' }));
    expect(await dialog.findByText('host.invalidTargetAddress')).toBeTruthy();
    expect(await dialog.findByText('host.invalidSshPort')).toBeTruthy();
    expect(provisionHost).not.toHaveBeenCalled();
    fireEvent.change(target, { target: { value: ' 2001:db8::1 ' } });
    fireEvent.change(port, { target: { value: '2222' } });
    fireEvent.click(dialog.getByRole('radio', { name: 'host.sshPrivateKey' }));
    const key = await dialog.findByRole('textbox', { name: 'host.sshPrivateKey' });
    fireEvent.change(key, { target: { value: 'synthetic\nkey\n' } });
    fireEvent.click(dialog.getByRole('switch', { name: 'host.deployNow' }));
    expect(await dialog.findByText('host.tofuHint')).toBeTruthy();
    const submit = dialog.getByRole('button', { name: 'host.addAndDeploy' });
    fireEvent.click(submit);
    fireEvent.click(submit);
    await waitFor(() => expect(provisionHost).toHaveBeenCalledExactlyOnceWith({
      ip: '2001:db8::1', sshPort: 2222, sshUsername: 'root', authType: 'key',
      sshPrivateKey: 'synthetic\nkey\n', authMode: 'legacy', deployNow: true,
    }));
    const cancel = dialog.getByRole('button', { name: 'common.cancel' }) as HTMLButtonElement;
    expect(cancel.disabled).toBe(true);
    await act(async () => finish({ code: 409, message: 'TARGET_ALREADY_SAVED' } as never));
    expect((key as HTMLTextAreaElement).value).toBe('synthetic\nkey\n');
    fireEvent.click(cancel);
    fireEvent.click(await screen.findByRole('button', { name: 'script.discard' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    fireEvent.click(screen.getAllByRole('button', { name: 'host.addServer' })[0]);
    const fresh = within(await screen.findByRole('dialog'));
    expect((fresh.getByLabelText('host.targetAddress') as HTMLInputElement).value).toBe('');
    expect((fresh.getByLabelText('host.password') as HTMLInputElement).value).toBe('');
  });

  it('waits for explicit CSV submission and lists partial failures without replaying saved rows', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(importCsv).mockResolvedValueOnce({ code: 200, data: {
      saved: [{ id: 12, ip: '192.0.2.1', provisionStatus: 'SAVED' }],
      errors: [{ row: 3, code: 'INVALID_SSH_PORT' }, { row: 7, code: 'INVALID_COLUMNS' }],
    } } as never);
    render(<Host />);
    fireEvent.click(screen.getByRole('button', { name: 'host.importCSV' }));
    const dialog = await screen.findByRole('dialog');
    const file = new File(['synthetic'], 'hosts.csv', { type: 'text/csv' });
    fireEvent.change(dialog.querySelector('input[type=file]')!, { target: { files: [file] } });
    await within(dialog).findByText(file.name);
    expect(importCsv).not.toHaveBeenCalled();
    const submit = within(dialog).getByRole('button', { name: 'host.importCSV' }) as HTMLButtonElement;
    fireEvent.click(submit);
    const table = within(await within(dialog).findByRole('table'));
    expect(table.getByRole('row', { name: /3 INVALID_SSH_PORT/ })).toBeTruthy();
    expect(table.getByRole('row', { name: /7 INVALID_COLUMNS/ })).toBeTruthy();
    expect(importCsv).toHaveBeenCalledExactlyOnceWith(file);
    expect(submit.disabled).toBe(true);
  });

  it('polls opaque metric identities once while pending and aborts a pending list on unmount', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    const row = { id: 'host,with,commas', hostname: 'Comma host', status: 1, generation: 2 };
    let finishMetrics!: (value: never) => void;
    let finishList!: (value: never) => void;
    vi.mocked(getAgentMetrics).mockClear().mockImplementationOnce(() => new Promise(resolve => { finishMetrics = resolve; }));
    vi.mocked(getHostList).mockClear().mockResolvedValueOnce({ code: 200, data: [row] } as never)
      .mockImplementationOnce(() => new Promise(resolve => { finishList = resolve; }));
    const view = render(<Host />);
    await screen.findByText('Comma host');
    await act(async () => { await vi.advanceTimersByTimeAsync(121000); });
    expect(getAgentMetrics).toHaveBeenCalledExactlyOnceWith(row.id, '1h');
    expect(getHostList).toHaveBeenCalledTimes(2);
    const signal = vi.mocked(getHostList).mock.calls[1][0];
    view.unmount();
    expect(signal?.aborted).toBe(true);
    await act(async () => {
      finishMetrics({ code: 200, data: [] } as never);
      finishList({ code: 200, data: [row] } as never);
    });
    expect(getHostInventoryTags).toHaveBeenCalledTimes(1);
  });

  it('keeps an interrupted uninstall on the original card', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [
      { id: 'agent-a', ip: '192.0.2.1', hostname: 'Original host', status: 1, connected: false },
    ] } as never);
    vi.mocked(getProvisionList).mockResolvedValue({ code: 200, data: [
      { id: 46, agentId: 'agent-a', ip: '192.0.2.1', latestAttemptId: 'uninstall-1',
        latestAttemptOperation: 'UNINSTALL', provisionStatus: 'INTERRUPTED_UNKNOWN' },
    ] } as never);
    const { container } = render(<Host />);
    const inventory = within(container);
    await inventory.findByText('hostLifecycle.delete.uninstallFailedTitle');
    expect(container.querySelectorAll('.host-card')).toHaveLength(1);
    expect(within(container.querySelector('.host-card') as HTMLElement).getByText('status.host.offline')).toBeTruthy();
    expect(inventory.getByText('Original host')).toBeTruthy();
    expect(inventory.queryByRole('button', { name: 'host.deploy' })).toBeNull();
  });

  it('joins a saved connection by Agent identity and preserves unrelated setup records with the same IP', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [
      { id: 'agent-a', ip: '192.0.2.1', hostname: 'Runtime name', status: 1 },
    ] } as never);
    vi.mocked(getProvisionList).mockResolvedValue({ code: 200, data: [
      { id: 1, agentId: 'agent-a', hostName: 'Linked name', ip: '192.0.2.1', provisionStatus: 'INSTALLED_VERIFIED' },
      { id: 2, hostName: 'Pending setup', ip: '192.0.2.1', provisionStatus: 'SAVED', targetRevision: 1 },
      { id: 3, agentId: 'agent-a', archived: true, hostName: 'Archived setup', provisionStatus: 'UNINSTALLED' },
    ] } as never);
    render(<Host />);
    expect(await screen.findByText('Linked name')).toBeTruthy();
    expect(screen.getByText('Pending setup')).toBeTruthy();
    expect(screen.queryByText('Runtime name')).toBeNull();
    expect(screen.queryByText('Archived setup')).toBeNull();
    expect(within(screen.getByText('Linked name').closest('.host-card') as HTMLElement)
      .getAllByRole('button', { name: 'host.attemptHistory' })).toHaveLength(1);
    expect(screen.queryByRole('tab', { name: 'host.connectionRecords' })).toBeNull();
    fireEvent.click(screen.getByText('cluster.tableView'));
    const table = await screen.findByRole('table');
    expect(within(table).getByText('Linked name')).toBeTruthy();
    expect(within(table).getByText('Pending setup')).toBeTruthy();
  });
});

describe('host list', () => {
  it('uses the effective server address instead of a settings group filter', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [] } as never);
    render(<Host />);
    await waitFor(() => expect(getServerInfo).toHaveBeenCalled());
    expect(screen.queryByText('host.serverUrlNotConfiguredTitle')).toBeNull();
  });

  it('warns when no effective server address is available', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(getServerInfo).mockResolvedValue({ code: 200, data: {
      configuredUrl: null,
      effectiveUrl: null,
      source: 'NONE',
      effectiveUrlSecure: false,
      localOnly: false,
    } } as never);
    render(<Host />);
    expect(await screen.findByText('host.serverUrlNotConfiguredTitle')).toBeTruthy();
  });

  it('does not poll historical or terminal unverified records', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [] } as never);
    vi.mocked(getProvisionList).mockReset().mockResolvedValue({ code: 200, data: [
      { id: 5, ip: '192.0.2.5', provisionStatus: 'INSTALLED_UNVERIFIED', latestAttemptId: 'attempt-5' },
      { id: 6, ip: '192.0.2.6', provisionStatus: 'CONNECTING', latestAttemptId: null },
    ] } as never);
    const { getProvisionById } = await import('../../api/provision');
    vi.mocked(getProvisionById).mockClear();
    render(<Host />);
    await screen.findByText('192.0.2.5');
    expect(getProvisionById).not.toHaveBeenCalled();
    expect(screen.queryByRole('button', { name: 'host.reinstall' })).toBeNull();
  });
  it.each(['legacy', 'bound'] as const)('offers a recovery command for an offline %s host', async (mode) => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [{
      id: 'ag_offline', hostname: 'offline.local', ip: '192.0.2.9', status: 0, authMode: mode,
      agentVersion: '1.2.1', lastHeartbeat: '2026-11-19T10:00:00', os: 'linux', arch: 'amd64',
      memTotal: 0, cpuUsage: 0, memUsage: 0, diskUsage: 0,
    }] } as never);
    vi.mocked(prepareHostRecovery).mockResolvedValue({ code: 200, data: {
      agentId: 'ag_offline', generation: 2, mode, operation: 'REBIND', status: 'WAITING',
      command: 'fixture recovery command', expiresAt: '2026-11-21T18:00:00Z',
    } } as never);
    render(<Host />);
    fireEvent.click(await screen.findByRole('button', { name: /host\.updateAgent$/ }));
    expect(await screen.findByText('host.updateAgentTitle')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: 'hostLifecycle.reinstall.prepare' }));
    expect(await screen.findByDisplayValue('fixture recovery command')).toBeTruthy();
    expect(prepareHostRecovery).toHaveBeenCalledWith('ag_offline');
  });

  it('filters already-loaded hosts across names, tags and OS below resource trends', async () => {
    vi.mocked(getHostList).mockClear().mockResolvedValue({ code: 200, data: [
      { id: 'a', hostname: 'Production', status: 1, os: 'Ubuntu' },
      { id: 'b', hostname: 'Staging', status: 1, os: 'Alpine' },
    ] } as never);
    vi.mocked(getHostInventoryTags).mockResolvedValue({ code: 200, data: { a: [{ id: 1, name: 'payments' }] } } as never);
    const { container } = render(<Host />);
    await screen.findByText('payments');
    const trend = container.querySelector('.host-trend-title')!;
    const search = within(container).getByRole('textbox', { name: 'host.searchRecords' });
    expect(trend.compareDocumentPosition(search) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    fireEvent.change(search, { target: { value: 'Payments ubuntu' } });
    expect(screen.getByText('Production')).toBeTruthy();
    expect(screen.queryByText('Staging')).toBeNull();
    expect(getHostList).toHaveBeenCalledTimes(1);
    expect(getHostInventoryTags).toHaveBeenCalledTimes(1);
  });

  it('keeps the last tag mapping when a bulk tag refresh fails', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [{ id: 'a', hostname: 'Production', status: 1 }] } as never);
    vi.mocked(getHostInventoryTags)
      .mockResolvedValueOnce({ code: 200, data: { a: [{ id: 1, name: 'payments' }] } } as never)
      .mockRejectedValueOnce(new Error('unavailable'));
    render(<Host />);
    await screen.findByText('payments');
    fireEvent.click(screen.getByRole('button', { name: 'host.refreshHosts' }));
    expect(await screen.findByText(/Unable to refresh host tags/)).toBeTruthy();
    fireEvent.change(screen.getByRole('textbox', { name: 'host.searchRecords' }), { target: { value: 'payments' } });
    expect(screen.getByRole('link', { name: 'Production' })).toBeTruthy();
  });

  it('applies live CPU ranges from the header and keeps sorting and filters across the views and a remount', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [
      { id: 'stale', hostname: 'Stale CPU', status: 0, cpuUsage: 100 },
      { id: 'zero', hostname: 'Zero CPU', status: 1, cpuUsage: 0 },
      { id: 'latest', hostname: 'Live CPU', status: 1, cpuUsage: 80 },
    ] } as never);
    const mounted = render(<Host />);
    await screen.findByText('Live CPU');
    fireEvent.click(screen.getByText('cluster.tableView'));
    const filter = screen.getByRole('button', { name: 'Filter CPU' });
    expect(filter.tabIndex).toBe(0);
    const header = filter.closest('th')!;
    fireEvent.click(header);
    fireEvent.click(header);
    expect(header.getAttribute('aria-sort')).toBe('descending');
    filter.focus();
    fireEvent.click(filter);
    let dialog = within(await screen.findByRole('dialog', { name: 'Filter CPU' }));
    let bound = dialog.getByRole('spinbutton', { name: 'CPU · Minimum' });
    fireEvent.change(bound, { target: { value: '50' } });
    fireEvent.keyDown(bound, { key: 'Escape' });
    expect(document.activeElement).toBe(filter);
    expect(screen.getByText('Stale CPU')).toBeTruthy();
    fireEvent.click(filter);
    dialog = within(await screen.findByRole('dialog', { name: 'Filter CPU' }));
    bound = dialog.getByRole('spinbutton', { name: 'CPU · Minimum' });
    expect((bound as HTMLInputElement).value).toBe('');
    fireEvent.change(bound, { target: { value: '50' } });
    fireEvent.click(dialog.getByRole('button', { name: 'Apply' }));
    expect(header.getAttribute('aria-sort')).toBe('descending');
    expect(screen.queryByText('Stale CPU')).toBeNull();
    expect(screen.queryByText('Zero CPU')).toBeNull();
    fireEvent.click(screen.getByText('cluster.cardView'));
    expect(screen.getByRole('link', { name: 'Live CPU' })).toBeTruthy();
    mounted.unmount();
    render(<Host />);
    expect(await screen.findByRole('link', { name: 'Live CPU' })).toBeTruthy();
    expect(screen.queryByText('Stale CPU')).toBeNull();
    fireEvent.click(screen.getByText('cluster.tableView'));
    expect(screen.getByRole('button', { name: 'Filter CPU' }).closest('th')!.getAttribute('aria-sort')).toBe('descending');
  }, 40_000);
});

const proposalId = '3d080e54-e943-4b70-806c-193442ccca7c';
const candidateId = '36d12f4a-e560-4c19-b13d-f6abeb671542';
const secondCandidateId = '2f6cb442-7dbf-4a7c-8fd7-453d6f306bea';
const recoveryKey = 'easyshell-host-tag-confirmation';
const expiresAt = '2026-12-08T16:00:00Z';
const fleet = [
  { id: 'agent-a', hostname: 'Alpha', status: 0, authMode: 'legacy', lastHeartbeat: '2026-12-07T08:00:00Z' },
  { id: 'agent-b', hostname: 'Bravo', status: 0, lastHeartbeatEpochMs: 1796620800000 },
  { id: 'agent-c', hostname: 'Charlie', status: 0, agentVersion: '1.2.58' },
  { id: 'agent-d', hostname: 'Delta', status: 0, registeredEpochMs: 1796620800000 },
];
const candidate: TagSuggestionCandidate = {
  candidateId, name: 'env:production', hosts: fleet.map(({ id, hostname }, index) => ({
    agentId: id, hostname, generation: 1,
    evidence: index === 0
      ? [{ kind: 'FACT', key: 'distributionId', value: 'ubuntu', source: 'OS_RELEASE', observedAt: '2026-12-08T08:00:00Z' }]
      : [{ kind: 'NAME_CLUE', key: 'hostname', value: 'production', source: 'HOSTNAME' }],
  })),
};
const ok = <T,>(data: T): ApiResponse<T> => ({ code: 200, message: 'ok', data });
const proposal = (candidates: TagSuggestionCandidate[]): ApiResponse<TagSuggestionProposal> => ok({ proposalId, expiresAt, candidates });
const suggestButton = () => screen.getByRole<HTMLButtonElement>('button', { name: 'Suggest tags with AI' });
const noSuggestion = () => expect(screen.queryByRole('button', { name: 'Suggest tags with AI' })).toBeNull();
const reviewSuggestionScope = async () => {
  fireEvent.click(screen.getByRole('button', { name: 'Batch actions' }));
  fireEvent.click(await screen.findByRole('menuitem', { name: 'Suggest tags with AI' }));
  const dialog = within(await screen.findByRole('dialog'));
  fireEvent.click(dialog.getByRole('radio', { name: /All selected rows/ }));
  return dialog.getByRole<HTMLButtonElement>('button', { name: 'OK' });
};
const include = (hostname: string) => screen.findByRole<HTMLInputElement>('checkbox', { name: `Select host: ${hostname}` });
const review = async () => {
  const title = await screen.findByText('Review AI tag suggestions');
  // Ant Design supplies the same mocked ID for all dialogs in its test environment.
  const dialog = title.closest<HTMLElement>('[role="dialog"]')!;
  expect(dialog.getAttribute('aria-labelledby')).toBe(title.id);
  return within(dialog);
};
const preview = (dialog: Awaited<ReturnType<typeof review>>) => dialog.getByRole<HTMLButtonElement>('button', { name: 'Preview tag application' });
const write = (dialog: Awaited<ReturnType<typeof review>>) => dialog.getByRole('button', { name: 'Confirm and apply tags' });
const receipt = (applicationId: string, items: TagApplicationItem[]) => ok({
  proposalId, applicationId, expiresAt, items,
  counts: {
    pending: items.filter(item => item.status === 'PENDING').length,
    applied: items.filter(item => item.status === 'APPLIED').length,
    alreadyPresent: items.filter(item => item.status === 'ALREADY_PRESENT').length,
    failed: items.filter(item => item.status === 'FAILED').length,
  },
});
const alphaItem = {
  itemId: 'e913d540-d9ec-458e-a52c-4adede10267c',
  candidateId, tagName: 'env:production', agentId: 'agent-a', hostname: 'Alpha',
} satisfies Partial<TagApplicationItem>;

async function startConfirmingAlpha(offeredTag?: Pick<TagSuggestionCandidate, 'name' | 'existingTag'>) {
  vi.mocked(generateTagSuggestions).mockResolvedValue(proposal([{ ...candidate, ...offeredTag, hosts: candidate.hosts.slice(0, 1) }]));
  const view = render(<Host />);
  fireEvent.click(await include('Alpha'));
  fireEvent.click(suggestButton());
  const dialog = await review();
  fireEvent.click(await dialog.findByRole('checkbox', { name: 'Apply tag to Alpha' }));
  fireEvent.click(preview(dialog));
  fireEvent.click(write(dialog));
  await dialog.findByText(/outcome is unknown/i);
  const submitted = vi.mocked(applyTagSuggestions).mock.calls[0][1];
  return { ...view, dialog, submitted };
}

describe('host tag suggestions', () => {
  beforeEach(() => {
    vi.mocked(getHostList).mockResolvedValue(ok(fleet) as never);
    vi.mocked(getTagList).mockReset().mockResolvedValue(ok([]));
    vi.mocked(generateTagSuggestions).mockReset();
    vi.mocked(applyTagSuggestions).mockReset();
    vi.mocked(readTagApplication).mockReset();
    vi.mocked(retryTagApplication).mockReset();
    vi.mocked(getMe).mockReset().mockResolvedValue(ok({ id: 11 }) as never);
    sessionStorage.clear();
  });

  it('sends only an explicitly selected registered host across filters and the table view', async () => {
    vi.mocked(getHostList).mockResolvedValue(ok([...fleet,
      { id: 'bound-pending', hostname: 'Bound waiting for installation', status: 0, authMode: 'bound', agentVersion: '   ' },
    ]) as never);
    vi.mocked(getProvisionList).mockResolvedValue(ok([
      { id: 42, hostName: 'Unregistered setup', provisionStatus: 'SAVED' },
    ]) as never);
    vi.mocked(generateTagSuggestions).mockResolvedValue(proposal([]));
    render(<Host />);
    await screen.findByText('Unregistered setup');
    await screen.findByText('Bound waiting for installation');
    noSuggestion();
    fireEvent.click(await include('Unregistered setup'));
    fireEvent.click(await include('Bound waiting for installation'));
    noSuggestion();
    fireEvent.change(screen.getByRole('textbox', { name: 'host.searchRecords' }), { target: { value: 'Alpha' } });
    noSuggestion();
    expect(generateTagSuggestions).not.toHaveBeenCalled();
    fireEvent.click(screen.getByText('cluster.tableView'));
    fireEvent.click(await include('Alpha'));
    fireEvent.change(screen.getByRole('textbox', { name: 'host.searchRecords' }), { target: { value: 'Bravo' } });
    expect((await include('Bravo')).checked).toBe(false);
    noSuggestion();
    fireEvent.click(await reviewSuggestionScope());
    fireEvent.click(suggestButton());
    const dialog = await review();
    await dialog.findByText('There was not enough evidence to suggest tags for the selected hosts.');
    expect(generateTagSuggestions).toHaveBeenCalledExactlyOnceWith(['agent-a'], expect.any(AbortSignal));
    expect(dialog.queryByRole('button', { name: 'Preview tag application' })).toBeNull();
    expect(applyTagSuggestions).not.toHaveBeenCalled();
  });

  it('keeps the AI limit independent of general selection across filters', async () => {
    const hosts = Array.from({ length: 21 }, (_, index) => ({
      id: `agent-${index}`, hostname: `Fleet host ${index + 1}`, status: 0, registeredEpochMs: 1796620800000,
    }));
    vi.mocked(getHostList).mockResolvedValue(ok(hosts) as never);
    vi.mocked(generateTagSuggestions).mockResolvedValue(proposal([]));
    const { container } = render(<Host />);
    await screen.findByText('Fleet host 1');
    const rows = container.querySelectorAll<HTMLInputElement>('input[type="checkbox"][aria-label^="Select host: Fleet host "]');
    expect(rows).toHaveLength(20);
    act(() => { for (const row of rows) fireEvent.click(row); });
    fireEvent.change(screen.getByRole('textbox', { name: 'host.searchRecords' }), { target: { value: 'Fleet host 21' } });
    const extraHost = await include('Fleet host 21');
    expect(extraHost.disabled).toBe(false);
    fireEvent.click(extraHost);
    expect((await reviewSuggestionScope()).disabled).toBe(true);
    fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
    fireEvent.click(extraHost);
    fireEvent.click(await reviewSuggestionScope());
    fireEvent.click(suggestButton());
    expect(generateTagSuggestions).toHaveBeenCalledExactlyOnceWith(hosts.slice(0, 20).map(host => host.id), expect.any(AbortSignal));
  }, 60_000);

  it('applies an existing tag to the selected hosts and retries only failures', async () => {
    vi.mocked(getTagList).mockResolvedValue(ok([{ id: 9, name: 'ops' }]) as never);
    vi.mocked(addTagToAgent).mockResolvedValueOnce(ok(null) as never)
      .mockRejectedValueOnce(new Error('connection lost')).mockResolvedValueOnce(ok(null) as never);
    vi.mocked(readTagsAfterWrite).mockResolvedValue(ok([]) as never);
    render(<Host />);
    fireEvent.click(await include('Alpha'));
    fireEvent.click(await include('Bravo'));
    fireEvent.click(screen.getByRole('button', { name: 'Batch actions' }));
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Add tag to 2 hosts' }));
    const dialog = within(await screen.findByRole('dialog'));
    fireEvent.mouseDown(dialog.getByRole('combobox', { name: 'host.tags' }));
    fireEvent.click(await screen.findByText('ops', { selector: '.ant-select-item-option-content' }));
    fireEvent.click(dialog.getByRole('button', { name: 'common.confirm' }));
    expect(await dialog.findByText('Succeeded on 1 hosts; failed on 1')).toBeTruthy();
    fireEvent.click(await dialog.findByRole('button', { name: /common\.retry/ }));
    expect(await dialog.findByText('Succeeded on 2 hosts; failed on 0')).toBeTruthy();
    expect(vi.mocked(addTagToAgent).mock.calls).toEqual([[9, 'agent-a', 'ops'], [9, 'agent-b', 'ops'], [9, 'agent-b', 'ops']]);
  });

  it('shows the manual tag route when AI is disabled by a 503 envelope', async () => {
    vi.mocked(generateTagSuggestions).mockRejectedValue(new AxiosError('AI disabled', undefined, undefined, undefined, {
      status: 503, data: { errorCode: 'TAG_SUGGESTIONS_DISABLED' },
    } as AxiosResponse));
    render(<Host />);
    fireEvent.click(await include('Alpha'));
    fireEvent.click(suggestButton());
    const dialog = await review();
    await dialog.findByText('AI tag suggestions are disabled.');
    expect(dialog.getByRole('link', { name: 'Go to Alpha to add a tag manually' }).getAttribute('href')).toBe('/host/agent-a#host-tags');
    expect(applyTagSuggestions).not.toHaveBeenCalled();
  });

  it('prompts to generate again without forming a draft when the selected scope is busy', async () => {
    vi.mocked(generateTagSuggestions).mockResolvedValue({
      code: 409, errorCode: 'TAG_SUGGESTIONS_BUSY', message: 'Busy', data: null,
    } as never);
    render(<Host />);
    fireEvent.click(await include('Alpha'));
    fireEvent.click(suggestButton());
    const dialog = await review();
    await dialog.findByText('A selected host is busy. Try generating suggestions again.');
    expect(dialog.queryByRole('button', { name: 'Preview tag application' })).toBeNull();
    expect(applyTagSuggestions).not.toHaveBeenCalled();
  });

  it('cancels the browser wait when closing generation and never writes tags', async () => {
    vi.mocked(generateTagSuggestions).mockImplementation(() => new Promise(() => {}));
    render(<Host />);
    fireEvent.click(await include('Alpha'));
    fireEvent.click(suggestButton());
    const dialog = await review();
    await dialog.findByText(/generating suggestions/i);
    fireEvent.click(dialog.getByRole('button', { name: 'common.close' }));
    expect(vi.mocked(generateTagSuggestions).mock.calls[0][1].aborted).toBe(true);
    expect(applyTagSuggestions).not.toHaveBeenCalled();
  });

  it('previews only opted-in hosts and the renamed tag, then retries only the eligible failed item', async () => {
    const existingTag = { id: 7, name: 'env:reviewed', color: 'green', agentCount: 1 };
    vi.mocked(getTagList).mockResolvedValue(ok([existingTag]));
    vi.mocked(generateTagSuggestions).mockResolvedValue(proposal([
      candidate,
      { candidateId: secondCandidateId, name: 'role:api', hosts: candidate.hosts.slice(3),
        existingTag: { id: 8, name: 'role:api', color: 'blue' } },
    ]));
    const alpha = { ...alphaItem, tagName: 'env:reviewed', status: 'APPLIED', retryable: false } as const;
    const bravo = { ...alpha, itemId: '7582f890-3b2a-42c0-87e4-f5bcfd411220', hostname: 'Bravo', agentId: 'agent-b',
      status: 'FAILED', retryable: true, reason: 'TAG_SUGGESTIONS_BUSY' } as const;
    const charlie = { ...alpha, itemId: '44e6231e-e2d7-4f45-867d-866d83460dc8', hostname: null, agentId: null, status: 'FAILED',
      reason: 'TAG_SUGGESTIONS_HOST_CHANGED' } as const;
    vi.mocked(applyTagSuggestions).mockImplementation(async (_, { applicationId }) => receipt(applicationId, [alpha, bravo, charlie]));
    vi.mocked(retryTagApplication).mockImplementation(async (_, applicationId) => receipt(applicationId, [
      alpha, { ...bravo, status: 'APPLIED', reason: null, retryable: false }, charlie,
    ]));
    render(<Host />);
    for (const { hostname } of fleet) fireEvent.click(await include(hostname));
    fireEvent.click(suggestButton());
    const dialog = await review();
    const primary = within(await dialog.findByRole('group', { name: 'env:production' }));
    expect(preview(dialog).disabled).toBe(true);
    expect(primary.getByText('Verified fact · review required')).toBeTruthy();
    expect(primary.getAllByText('Naming clue · verify manually')).toHaveLength(3);
    expect(primary.getByText(/Source: \/etc\/os-release/)).toBeTruthy();
    fireEvent.change(primary.getByRole('textbox', { name: 'Tag to apply' }), { target: { value: ' env:reviewed ' } });
    await primary.findByText('Reuse existing tag');
    for (const { hostname } of fleet.slice(0, 3)) {
      const checkbox = primary.getByRole<HTMLInputElement>('checkbox', { name: `Apply tag to ${hostname}` });
      expect(checkbox.checked).toBe(false);
      fireEvent.click(checkbox);
    }
    const secondary = within(dialog.getByRole('group', { name: 'role:api' }));
    fireEvent.click(secondary.getByRole('checkbox', { name: 'Apply tag to Delta' }));
    fireEvent.click(secondary.getByRole('button', { name: 'Skip suggestion' }));
    fireEvent.click(preview(dialog));
    await dialog.findByRole('heading', { name: 'Confirm tag application' });
    expect(dialog.getByText('Tag assignments selected: 3. Omitted: 2.')).toBeTruthy();
    expect(dialog.getByText('env:reviewed')).toBeTruthy();
    expect(dialog.queryByText('Delta')).toBeNull();
    expect(applyTagSuggestions).not.toHaveBeenCalled();
    fireEvent.click(write(dialog));
    await dialog.findByText('Failed: 2');
    const submission = vi.mocked(applyTagSuggestions).mock.calls[0][1];
    expect(submission).toEqual({ applicationId: expect.stringMatching(/^[\da-f-]{36}$/i), selections: [{
      candidateId, tagName: 'env:reviewed', agentIds: ['agent-a', 'agent-b', 'agent-c'],
    }] });
    expect(dialog.queryByText('Charlie')).toBeNull();
    expect(dialog.getByText('Host unavailable')).toBeTruthy();
    expect(dialog.queryByRole('button', { name: 'Retry tag write for Alpha' })).toBeNull();
    fireEvent.click(dialog.getByRole('button', { name: 'Retry tag write for Bravo' }));
    await dialog.findByText('Applied: 2');
    expect(retryTagApplication).toHaveBeenCalledExactlyOnceWith(proposalId, submission.applicationId, [bravo.itemId]);
    expect(dialog.queryByRole('button', { name: /retry tag write/i })).toBeNull();
    expect(applyTagSuggestions).toHaveBeenCalledTimes(1);
  });

  it('reads the same receipt after a lost confirmation response and reload without resubmitting a committed item', async () => {
    vi.mocked(applyTagSuggestions).mockRejectedValue(new Error('response lost'));
    const { unmount, submitted } = await startConfirmingAlpha();
    vi.mocked(readTagApplication).mockResolvedValue(receipt(submitted.applicationId, [
      { ...alphaItem, status: 'ALREADY_PRESENT', retryable: false },
    ]));
    unmount();
    render(<Host />);
    fireEvent.click(await screen.findByRole('button', { name: 'Read application receipt' }));
    const dialog = await review();
    await dialog.findByText('Already present: 1');
    expect(readTagApplication).toHaveBeenCalledExactlyOnceWith(proposalId, submitted.applicationId);
    expect(dialog.queryByRole('button', { name: 'Continue this confirmation' })).toBeNull();
    expect(applyTagSuggestions).toHaveBeenCalledTimes(1);
    expect(retryTagApplication).not.toHaveBeenCalled();
  });

  it('does not expose, read or reuse another account’s confirmation after a cold login', async () => {
    vi.mocked(applyTagSuggestions).mockRejectedValue(new Error('response lost'));
    const { unmount, submitted } = await startConfirmingAlpha();
    expect(JSON.parse(sessionStorage.getItem(recoveryKey)!)).toMatchObject({ accountId: '11', ...submitted });
    unmount();
    // The login ran with no host module loaded: the previous marker remains until the new account is verified.
    vi.mocked(getMe).mockResolvedValue(ok({ id: 22 }) as never);
    render(<Host />);
    expect(screen.queryByRole('button', { name: 'Read application receipt' })).toBeNull();
    await waitFor(() => expect(sessionStorage.getItem(recoveryKey)).toBeNull());
    expect(screen.queryByRole('button', { name: 'Read application receipt' })).toBeNull();
    expect(readTagApplication).not.toHaveBeenCalled();
    expect(applyTagSuggestions).toHaveBeenCalledTimes(1);
    fireEvent.click(await include('Alpha'));
    expect(suggestButton().disabled).toBe(false);
  });

  it.each([
    { code: 403, errorCode: 'TAG_SUGGESTIONS_ACCESS_DENIED', text: 'This assignment is no longer authorized.' },
    { code: 404, errorCode: 'TAG_SUGGESTIONS_PROPOSAL_NOT_FOUND', text: 'This proposal is no longer available. Generate new suggestions.' },
  ])('clears recovery on terminal receipt error $errorCode without another confirmation', async ({ code, errorCode, text }) => {
    vi.mocked(applyTagSuggestions).mockRejectedValue(new Error('response lost'));
    vi.mocked(readTagApplication).mockResolvedValue({ code, errorCode, message: text, data: null } as never);
    const { dialog } = await startConfirmingAlpha();
    fireEvent.click(dialog.getByRole('button', { name: 'Read application receipt' }));
    await dialog.findByText(text);
    expect(dialog.queryByRole('button', { name: 'Continue this confirmation' })).toBeNull();
    expect(sessionStorage.getItem(recoveryKey)).toBeNull();
    expect(applyTagSuggestions).toHaveBeenCalledTimes(1);
  });

  it('shows how to resolve an exact-name conflict and offers no retry for the failed assignment', async () => {
    vi.mocked(applyTagSuggestions).mockRejectedValue(new Error('response lost'));
    const { dialog, submitted } = await startConfirmingAlpha({ name: 'Cafe', existingTag: { id: 42, name: 'Café', color: null } });
    expect(submitted.selections[0].tagName).toBe('Cafe');
    vi.mocked(readTagApplication).mockResolvedValue(receipt(submitted.applicationId, [{
      ...alphaItem, tagName: 'Cafe', status: 'FAILED', reason: 'TAG_SUGGESTIONS_TAG_NAME_CONFLICT', retryable: false,
    }]));
    fireEvent.click(dialog.getByRole('button', { name: 'Read application receipt' }));
    await dialog.findByText(/the tag’s exact name, including accents and capitalization/);
    expect(dialog.getByText('Cafe')).toBeTruthy();
    expect(dialog.queryByRole('button', { name: /retry tag write/i })).toBeNull();
    expect(retryTagApplication).not.toHaveBeenCalled();
  });

  it('does not resume on a generic 404, then reuses the original ID and selections when the receipt is specifically missing', async () => {
    vi.mocked(applyTagSuggestions).mockRejectedValueOnce(new Error('response lost'))
      .mockImplementation(async (_, { applicationId }) => receipt(applicationId, [{ ...alphaItem, status: 'APPLIED', retryable: false }]));
    vi.mocked(readTagApplication).mockResolvedValueOnce({ code: 404, message: 'Not found', data: null } as never)
      .mockResolvedValueOnce({ code: 404, errorCode: 'TAG_SUGGESTIONS_APPLICATION_NOT_FOUND', message: 'Not found', data: null } as never);
    const { dialog, submitted } = await startConfirmingAlpha();
    const read = () => dialog.getByRole<HTMLButtonElement>('button', { name: 'Read application receipt' });
    fireEvent.click(read());
    await waitFor(() => expect(read().disabled).toBe(false));
    expect(dialog.queryByRole('button', { name: 'Continue this confirmation' })).toBeNull();
    fireEvent.click(read());
    fireEvent.click(await dialog.findByRole('button', { name: 'Continue this confirmation' }));
    await dialog.findByText('Applied: 1');
    expect(applyTagSuggestions).toHaveBeenNthCalledWith(2, proposalId, submitted);
    expect(retryTagApplication).not.toHaveBeenCalled();
  });

  it('continues a pending receipt with the same immutable confirmation rather than issuing an item retry', async () => {
    vi.mocked(applyTagSuggestions).mockRejectedValueOnce(new Error('response lost'))
      .mockImplementation(async (_, { applicationId }) => receipt(applicationId, [{ ...alphaItem, status: 'APPLIED', retryable: false }]));
    const { dialog, submitted } = await startConfirmingAlpha();
    vi.mocked(readTagApplication).mockResolvedValue(receipt(submitted.applicationId, [{ ...alphaItem, status: 'PENDING', retryable: false }]));
    fireEvent.click(dialog.getByRole('button', { name: 'Read application receipt' }));
    await dialog.findByText('Pending: 1');
    fireEvent.click(dialog.getByRole('button', { name: 'Continue this confirmation' }));
    await dialog.findByText('Applied: 1');
    expect(applyTagSuggestions).toHaveBeenNthCalledWith(2, proposalId, submitted);
    expect(retryTagApplication).not.toHaveBeenCalled();
  });
});
