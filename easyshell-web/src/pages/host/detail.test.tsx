import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import HostDetail from './detail';
import * as host from '../../api/host';
import type { HostInventoryEntry, HostInventorySnapshotView } from '../../api/host';
import { getAgentClusters } from '../../api/cluster';
import { listOpsPlans } from '../../api/aiOps';
import { getTagList, createTag, addTagToAgent, getAgentTags } from '../../api/tag';

const route = vi.hoisted(() => ({ id: 'a', hash: '', navigate: vi.fn() }));
const translate = vi.hoisted(() => ({ t: (key: string) => key }));
vi.mock('react-router-dom', () => ({ useParams: () => ({ agentId: route.id }), useLocation: () => ({ hash: route.hash }), useNavigate: () => route.navigate,
  Link: ({ to, children }: { to: string; children: string }) => <a href={to}>{children}</a> }));
vi.mock('../../api/aiOps', () => ({ listOpsPlans: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => translate }));
vi.mock('@ant-design/charts', () => ({ Line: () => null }));
vi.mock('../../api/host', () => ({
  getHostDetail: vi.fn(), getAgentTags: vi.fn(), getAgentJobs: vi.fn(), getAgentMetrics: vi.fn(),
  collectHostInventory: vi.fn(), getHostInventorySnapshot: vi.fn(), getHostInventoryEntries: vi.fn(),
  triggerDetection: vi.fn(), parseDetection: vi.fn(),
}));
vi.mock('../../api/agentLifecycle', () => ({ listHostActions: vi.fn().mockResolvedValue({ code: 200, data: [] }) }));
vi.mock('../../api/inventoryAppearance', async importOriginal => ({
  ...await importOriginal<typeof import('../../api/inventoryAppearance')>(),
  getAssetAppearance: vi.fn().mockResolvedValue({ code: 200, data: undefined }),
}));
vi.mock('../../api/cluster', () => ({
  getAgentClusters: vi.fn(),
  createCluster: vi.fn(),
  updateCluster: vi.fn(),
}));
vi.mock('../../api/tag', () => ({ getTagList: vi.fn(), createTag: vi.fn(), addTagToAgent: vi.fn(), getAgentTags: vi.fn() }));

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: (media: string) => ({ matches: false, media, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {}, dispatchEvent: () => false }) });
  window.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
beforeEach(() => {
  vi.clearAllMocks();
  route.id = 'a';
  route.hash = '';
  route.navigate.mockReset();
  vi.mocked(host.getHostDetail).mockImplementation(async (id) => ({
    code: 200, data: { id, hostname: id, status: 1, registeredAt: '2026-12-07T08:00:00Z' },
  }) as never);
  for (const fn of [host.getAgentTags, host.getAgentJobs, host.getAgentMetrics]) {
    vi.mocked(fn).mockResolvedValue({ code: 200, data: [] } as never);
  }
  vi.mocked(getAgentClusters).mockResolvedValue({ code: 200, data: [] } as never);
  vi.mocked(listOpsPlans).mockResolvedValue({ code: 200, data: [], message: '' });
  vi.mocked(host.getHostInventorySnapshot).mockReset().mockImplementation(async id => inventory(id));
  vi.mocked(host.getHostInventoryEntries).mockReset();
  vi.mocked(host.collectHostInventory).mockReset();
});
afterEach(() => { cleanup(); vi.useRealTimers(); });

const button = () => screen.getByRole('button', { name: /hostDetail\.webTerminal/ }) as HTMLButtonElement;

it('links direct, cluster and monitor-bound plans once per host, including paused plans', async () => {
  vi.mocked(getAgentClusters).mockResolvedValue({ code: 200, data: [{ id: 7, name: 'Database' }] } as never);
  vi.mocked(listOpsPlans).mockResolvedValue({ code: 200, data: [
    { id: 12, targetType: 'agent', targetIds: ['a'], name: 'Storage', enabled: true, networkProbes: [{ agentId: 'a' }] },
    { id: 15, targetType: 'cluster', targetIds: ['7'], name: 'Capacity', enabled: false },
    { id: 16, targetType: null, targetIds: [], name: 'Endpoint', enabled: true, networkProbes: [{ agentId: 'a' }] },
    { id: 17, targetType: 'agent', targetIds: ['b'], name: 'Unrelated', enabled: true },
  ] } as never);
  render(<HostDetail />);
  await screen.findByText('Capacity', { selector: 'a' }, { timeout: 5000 });
  const plans = screen.getAllByRole('link').filter(link => link.getAttribute('href')?.startsWith('/ai/ops/plans/'));
  expect(plans.map(link => [link.textContent, link.getAttribute('href')]).sort()).toEqual([
    ['Capacity', '/ai/ops/plans/15'], ['Endpoint', '/ai/ops/plans/16'], ['Storage', '/ai/ops/plans/12'],
  ]);
  expect(screen.queryByText('Unrelated')).toBeNull();
});

describe('manual host tagging', () => {
  const tag = { id: 5, name: 'env:manual', color: 'blue', agentCount: 0 };
  const manualDialog = async () => {
    const confirm = await screen.findByRole('button', { name: 'hostTagSuggestions.addTag' });
    return within(confirm.closest<HTMLElement>('[role="dialog"]')!);
  };

  it('focuses the manual entry from the fallback route and reuses a same-name tag without AI', async () => {
    route.hash = '#host-tags';
    vi.mocked(host.getHostDetail).mockResolvedValueOnce({
      code: 200, data: { id: 'a', hostname: 'Legacy host', status: 0, authMode: 'legacy', lastHeartbeatEpochMs: 1796620800000 },
    } as never);
    vi.mocked(getTagList).mockResolvedValue({ code: 200, message: 'ok', data: [tag] });
    vi.mocked(addTagToAgent).mockResolvedValue({ code: 200, message: 'ok', data: undefined });
    render(<HostDetail />);
    const entry = await screen.findByRole('button', { name: 'hostTagSuggestions.manualAdd' });
    expect(document.activeElement).toBe(entry);
    fireEvent.click(entry);
    const dialog = await manualDialog();
    fireEvent.change(await dialog.findByRole('textbox', { name: 'hostTagSuggestions.tagName' }), { target: { value: tag.name } });
    fireEvent.click(dialog.getByRole('button', { name: 'hostTagSuggestions.addTag' }));
    await waitFor(() => expect(addTagToAgent).toHaveBeenCalledExactlyOnceWith(tag.id, 'a', tag.name));
    expect(await screen.findByText(tag.name, { selector: '.ant-tag' })).toBeTruthy();
    expect(createTag).not.toHaveBeenCalled();
  });

  it('omits the manual tag entry for a pending Bound host with no registration evidence', async () => {
    route.hash = '#host-tags';
    vi.mocked(host.getHostDetail).mockResolvedValueOnce({
      code: 200, data: { id: 'a', hostname: 'Pending Bound', status: 0, authMode: 'bound',
        registeredAt: null, lastHeartbeat: null, agentVersion: ' ' },
    } as never);
    render(<HostDetail />);
    await screen.findByText('hostDetail.noTags');
    expect(screen.queryByRole('button', { name: 'hostTagSuggestions.manualAdd' })).toBeNull();
    expect(getTagList).not.toHaveBeenCalled();
  });

  it('creates a tag manually and reconciles a lost attachment response through the host tags', async () => {
    vi.mocked(getTagList).mockResolvedValue({ code: 200, message: 'ok', data: [] });
    vi.mocked(createTag).mockResolvedValue({ code: 200, message: 'ok', data: tag });
    vi.mocked(addTagToAgent).mockRejectedValue(new Error('lost response'));
    vi.mocked(getAgentTags).mockResolvedValue({ code: 200, message: 'ok', data: [tag] });
    render(<HostDetail />);
    fireEvent.click(await screen.findByRole('button', { name: 'hostTagSuggestions.manualAdd' }));
    const dialog = await manualDialog();
    fireEvent.change(await dialog.findByRole('textbox', { name: 'hostTagSuggestions.tagName' }), { target: { value: tag.name } });
    fireEvent.click(dialog.getByRole('button', { name: 'hostTagSuggestions.addTag' }));
    expect(await screen.findByText(tag.name, { selector: '.ant-tag' })).toBeTruthy();
    expect(createTag).toHaveBeenCalledExactlyOnceWith({ name: tag.name });
    expect(addTagToAgent).toHaveBeenCalledExactlyOnceWith(tag.id, 'a', tag.name);
    expect(getAgentTags).toHaveBeenCalledExactlyOnceWith('a');
  });

  it('refreshes renamed tag choices and requires another explicit confirmation after the bind conflict', async () => {
    const renamed = { ...tag, name: 'env:renamed' };
    vi.mocked(getTagList).mockResolvedValueOnce({ code: 200, message: 'ok', data: [tag] })
      .mockResolvedValueOnce({ code: 200, message: 'ok', data: [renamed] });
    vi.mocked(addTagToAgent).mockResolvedValueOnce({ code: 409, errorCode: 'TAG_NAME_CHANGED', message: 'renamed', data: undefined })
      .mockResolvedValueOnce({ code: 200, message: 'ok', data: undefined });
    render(<HostDetail />);
    fireEvent.click(await screen.findByRole('button', { name: 'hostTagSuggestions.manualAdd' }));
    const dialog = await manualDialog();
    const input = () => dialog.findByRole<HTMLInputElement>('textbox', { name: 'hostTagSuggestions.tagName' });
    const submit = () => dialog.getByRole<HTMLButtonElement>('button', { name: 'hostTagSuggestions.addTag' });
    fireEvent.change(await input(), { target: { value: tag.name } });
    fireEvent.click(submit());
    await dialog.findByText('hostTagSuggestions.nameChanged');
    expect((await input()).value).toBe('');
    expect(submit().disabled).toBe(true);
    expect(getTagList).toHaveBeenCalledTimes(2);
    expect(getAgentTags).not.toHaveBeenCalled();
    expect(createTag).not.toHaveBeenCalled();
    expect(addTagToAgent).toHaveBeenCalledExactlyOnceWith(tag.id, 'a', tag.name);
    fireEvent.change(await input(), { target: { value: renamed.name } });
    fireEvent.click(submit());
    expect(await screen.findByText(renamed.name, { selector: '.ant-tag' })).toBeTruthy();
    expect(addTagToAgent).toHaveBeenNthCalledWith(2, tag.id, 'a', renamed.name);
  });

  it('does not attach a create response with an unexpected name', async () => {
    vi.mocked(getTagList).mockResolvedValue({ code: 200, message: 'ok', data: [] });
    vi.mocked(createTag).mockResolvedValue({ code: 200, message: 'ok', data: { ...tag, name: 'unexpected' } });
    render(<HostDetail />);
    fireEvent.click(await screen.findByRole('button', { name: 'hostTagSuggestions.manualAdd' }));
    const dialog = await manualDialog();
    fireEvent.change(await dialog.findByRole('textbox', { name: 'hostTagSuggestions.tagName' }), { target: { value: tag.name } });
    fireEvent.click(dialog.getByRole('button', { name: 'hostTagSuggestions.addTag' }));
    await dialog.findByText('hostTagSuggestions.nameChanged');
    expect(addTagToAgent).not.toHaveBeenCalled();
  });

  it('does not accept a same-ID association with a different name after a lost response', async () => {
    vi.mocked(getTagList).mockResolvedValue({ code: 200, message: 'ok', data: [tag] });
    vi.mocked(addTagToAgent).mockRejectedValue(new Error('lost response'));
    vi.mocked(getAgentTags).mockResolvedValue({ code: 200, message: 'ok', data: [{ ...tag, name: 'env:renamed' }] });
    render(<HostDetail />);
    fireEvent.click(await screen.findByRole('button', { name: 'hostTagSuggestions.manualAdd' }));
    const dialog = await manualDialog();
    fireEvent.change(await dialog.findByRole('textbox', { name: 'hostTagSuggestions.tagName' }), { target: { value: tag.name } });
    fireEvent.click(dialog.getByRole('button', { name: 'hostTagSuggestions.addTag' }));
    await dialog.findByText('lost response');
    expect(screen.queryByText(tag.name, { selector: '.ant-tag' })).toBeNull();
    expect(getAgentTags).toHaveBeenCalledExactlyOnceWith('a');
  });
});

describe('global host terminal', () => {
  it('shows the lifecycle action menu and recent action status on the detail header', async () => {
    render(<HostDetail />);
    await waitFor(() => expect(button().disabled).toBe(false));
    expect(screen.getByRole('button', { name: /hostLifecycle\.menu/ })).toBeTruthy();
    expect(await screen.findByText('hostLifecycle.hostAction.recentTitle')).toBeTruthy();
  });

  it('enables an online host without ACL setup', async () => {
    render(<HostDetail />);
    await waitFor(() => expect(button().disabled).toBe(false));
    fireEvent.click(button());
    expect(route.navigate).toHaveBeenCalledWith('/terminal/a');
  });

  it('keeps an offline host disabled', async () => {
    vi.mocked(host.getHostDetail).mockResolvedValue({ code: 200, data: { id: 'a', hostname: 'a', status: 0 } } as never);
    render(<HostDetail />);
    expect(await screen.findByText('hostDetail.terminalOffline')).toBeTruthy();
    expect(button().disabled).toBe(true);
  });

  it('ignores a late host response after changing hosts', async () => {
    let resolveOld!: (value: never) => void;
    vi.mocked(host.getHostDetail).mockImplementationOnce(() => new Promise((resolve) => { resolveOld = resolve; }))
      .mockResolvedValueOnce({ code: 200, data: { id: 'b', hostname: 'b', status: 0 } } as never);
    const view = render(<HostDetail />);
    const signal = vi.mocked(host.getHostDetail).mock.calls[0][1];
    route.id = 'b';
    view.rerender(<HostDetail />);
    expect(signal?.aborted).toBe(true);
    await screen.findByText('hostDetail.terminalOffline');
    await act(async () => resolveOld({ code: 200, data: { id: 'a', hostname: 'a', status: 1 } } as never));
    expect(screen.getByText('hostDetail.terminalOffline')).toBeTruthy();
    expect(button().disabled).toBe(true);
  });

  it('keeps only one detail read pending and rejects a different case host response', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] });
    let finish!: (value: never) => void;
    vi.mocked(host.getHostDetail).mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
    render(<HostDetail />);
    await act(async () => { await vi.advanceTimersByTimeAsync(21000); });
    expect(host.getHostDetail).toHaveBeenCalledTimes(1);
    await act(async () => { finish({ code: 200, data: { id: 'A', hostname: 'Wrong host', status: 1 } } as never); });
    expect(screen.getByText('hostDetail.notFound')).toBeTruthy();
    expect(host.getAgentJobs).not.toHaveBeenCalled();
    expect(host.getAgentTags).not.toHaveBeenCalled();
    expect(host.getAgentMetrics).not.toHaveBeenCalled();
  });

  it('does not replace a newer metrics range with a late result or another host’s points', async () => {
    let finish!: (value: never) => void;
    vi.mocked(host.getAgentMetrics).mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }))
      .mockResolvedValueOnce({ code: 200, data: [{ agentId: 'a', cpuUsage: 53 }, { agentId: 'A', cpuUsage: 92 }] } as never);
    render(<HostDetail />);
    fireEvent.click(await screen.findByText('6h'));
    await screen.findByText(/hostDetail\.peak: 53\.0%/);
    await act(async () => { finish({ code: 200, data: [{ agentId: 'a', cpuUsage: 98 }] } as never); });
    expect(screen.getByText(/hostDetail\.peak: 53\.0%/)).toBeTruthy();
  });

  it('opens the owning cluster editor from the host detail header', async () => {
    vi.mocked(getAgentClusters).mockResolvedValue({
      code: 200,
      data: [{ id: 3, name: 'Real cluster', agentCount: 1 }],
    } as never);
    render(<HostDetail />);
    const edit = await screen.findByRole('button', { name: /hostDetail\.editCluster/ });
    fireEvent.click(edit);
    expect(await screen.findByText('cluster.editTitle')).toBeTruthy();
    expect(await screen.findByDisplayValue('Real cluster')).toBeTruthy();
  });

  it('lists all memberships with their types and keeps failures distinct from having no cluster', async () => {
    vi.mocked(getAgentClusters).mockResolvedValue({
      code: 200, data: [
        { id: 3, name: 'Manual members' },
        { id: 4, name: 'Rule members', ruleSummary: { type: 'RULE' } },
      ],
    } as never);
    const view = render(<HostDetail />);
    expect(await screen.findByRole('button', { name: /Manual members.*ruleCluster.type.MANUAL/ })).toBeTruthy();
    const rule = screen.getByRole('button', { name: /Rule members.*ruleCluster.type.RULE/ });
    fireEvent.click(rule);
    expect(route.navigate).toHaveBeenCalledWith('/cluster/4');
    vi.mocked(getAgentClusters).mockRejectedValue(new Error('unavailable'));
    route.id = 'b';
    view.rerender(<HostDetail />);
    expect(await screen.findByText('inventoryDetailExperience.membershipUnavailable')).toBeTruthy();
    expect(screen.queryByText('Manual members')).toBeNull();
    expect(screen.queryByText('hostDetail.noCluster')).toBeNull();
  });

  it('renders every job status with the shared job status map', async () => {
    vi.mocked(host.getAgentJobs).mockResolvedValue({
      code: 200,
      data: [0, 1, 2, 3, 4, 5, 6].map((status) => ({
        id: `job-${status}`, agentId: 'a', taskId: `task-${status}`, status, output: `output-${status}`,
      })),
    } as never);
    render(<HostDetail />);
    const expected = [
      'status.task.pending', 'status.task.running', 'status.task.success',
      'status.task.failed', 'status.task.timeout', 'status.task.cancelled',
      'status.task.unknown',
    ];
    for (const key of expected) {
      expect(await screen.findByText(key)).toBeTruthy();
    }
  });
});

const now = '2026-12-08T06:00:00Z';

const collect = () => screen.getByRole<HTMLButtonElement>('button', { name: /inventoryDetailExperience\.collect$/ });

function inventory(agentId: string, data: Partial<HostInventorySnapshotView> = {}) {
  return { code: 200, message: '', data: { agentId, generation: 1, snapshot: null, run: null, ...data } };
}

const collected = {
  taskId: 'inventory-task', observedAt: now,
  sections: [
    { source: 'OS', state: 'COMPLETE', items: [{ name: 'debian', version: '13' }] },
    { source: 'DPKG', state: 'LIMITED', items: [{ name: 'curl', version: '8' }] },
    { source: 'PROCESS', state: 'COMPLETE', items: [] },
    { source: 'PODMAN', state: 'UNSUPPORTED', items: [] },
    { source: 'DOCKER', state: 'FAILED', items: [] },
  ],
} satisfies NonNullable<HostInventorySnapshotView['snapshot']>;

const recordedEntry: HostInventoryEntry = {
  id: 'one', name: 'Recorded service', kind: 'SERVICE', createdOrigin: 'AI', updatedOrigin: 'AI', revision: 1,
  deleted: false, rediscovered: false, confirmed: false, observationSource: null, observationTaskId: null,
  updatedAt: now, evidence: { sessionId: 'chat-123', taskId: 'task-evidence' }, actorId: 5,
};
const editedEntry: HostInventoryEntry = {
  ...recordedEntry, id: 'two', name: 'Edited service', createdOrigin: 'AUTOMATIC', updatedOrigin: 'AI',
  observationSource: 'SYSTEMD', observationTaskId: 'inventory-task', revision: 2,
};

async function advancePoll() {
  await act(async () => { await vi.advanceTimersByTimeAsync(2_000); });
}

async function renderInventoryDetail() {
  let rendered!: ReturnType<typeof render>;
  await act(async () => { rendered = render(<HostDetail />); });
  return rendered;
}

describe('host inventory on the detail page', () => {
  it('reads on navigation and opens AI investigation in a regular new chat', async () => {
    route.id = 'a&next=other';
    await renderInventoryDetail();
    expect(screen.getByText('inventoryDetailExperience.noSnapshot')).toBeTruthy();
    expect(collect().disabled).toBe(false);
    expect(screen.queryByRole('button', { name: /hostFacts\.detect|hostDetail\.startDetect/ })).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'inventoryDetailExperience.investigate' }));
    expect(route.navigate).toHaveBeenCalledExactlyOnceWith('/ai/chat?targetHost=a%26next%3Dother&inventory=investigate');
    expect(host.getHostInventorySnapshot).toHaveBeenCalledExactlyOnceWith(route.id, expect.any(AbortSignal), undefined);
    expect(host.collectHostInventory).not.toHaveBeenCalled();
    expect(host.triggerDetection).not.toHaveBeenCalled();
  });

  it('does not display another generation’s inventory or infer the distribution from the kernel', async () => {
    vi.mocked(host.getHostDetail).mockResolvedValueOnce({
      code: 200, data: { id: 'a', hostname: 'a', status: 1, os: 'linux', kernel: '6.8.0-ubuntu', generation: 2 },
    } as never);
    vi.mocked(host.getHostInventorySnapshot).mockResolvedValue(inventory('a', { snapshot: collected }));
    await renderInventoryDetail();
    fireEvent.click(await screen.findByRole('button', { name: 'inventoryDetailExperience.distroUnobserved' }));
    expect(await screen.findByText('inventoryDetailExperience.status.readFailed')).toBeTruthy();
    expect(screen.queryByText('Ubuntu')).toBeNull();
    expect(screen.queryByText('Debian 13')).toBeNull();
    expect(host.collectHostInventory).not.toHaveBeenCalled();
  });

  it('tracks the submitted receipt and keeps the collected OS and receipt visible without a sources panel', async () => {
    vi.mocked(host.getHostDetail).mockResolvedValueOnce({
      code: 200, data: { id: 'a', hostname: 'a', status: 1, os: 'linux', generation: 1 },
    } as never);
    vi.mocked(host.collectHostInventory).mockResolvedValue({ code: 200, message: '', data: 'inventory-task' });
    vi.mocked(host.getHostInventorySnapshot).mockResolvedValueOnce(inventory('a'))
      .mockResolvedValueOnce(inventory('a', { run: { taskId: 'different-task', status: 'COMPLETED' } }))
      .mockResolvedValueOnce(inventory('a', { run: { taskId: 'inventory-task', status: 'UNKNOWN' } }))
      .mockResolvedValueOnce(inventory('a', { run: { taskId: 'inventory-task', status: 'COMPLETED' }, snapshot: collected }));
    await renderInventoryDetail();
    expect(screen.getByRole('button', { name: 'inventoryDetailExperience.distroUnobserved' })).toBeTruthy();
    vi.useFakeTimers();
    await act(async () => { fireEvent.click(collect()); });
    expect(screen.getByText('inventoryDetailExperience.run.PENDING')).toBeTruthy();
    expect(collect().disabled).toBe(true);
    await advancePoll();
    expect(screen.getByText('inventoryDetailExperience.status.runUnavailable')).toBeTruthy();
    await advancePoll();
    expect(screen.getByText('inventoryDetailExperience.run.UNKNOWN')).toBeTruthy();
    await advancePoll();
    expect(screen.getByText('inventoryDetailExperience.run.COMPLETED')).toBeTruthy();
    expect(screen.getByText('Debian 13')).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'inventoryDetailExperience.distroUnobserved' })).toBeNull();
    const receipt = screen.getByRole('link', { name: 'inventoryDetailExperience.collectionReceipt' });
    expect(receipt.getAttribute('href')).toBe('/task?taskId=inventory-task');
    expect(screen.queryByText('inventoryDetailExperience.collectionEvidence')).toBeNull();
    await advancePoll();
    expect(vi.mocked(host.getHostInventorySnapshot).mock.calls.map(([id, , taskId]) => [id, taskId])).toEqual([
      ['a', undefined], ['a', 'inventory-task'], ['a', 'inventory-task'], ['a', 'inventory-task'],
    ]);
    expect(host.collectHostInventory).toHaveBeenCalledExactlyOnceWith('a', expect.any(AbortSignal));
    expect(host.triggerDetection).not.toHaveBeenCalled();
  });

  it('marks the last successful snapshot historical when the newest collection failed', async () => {
    vi.mocked(host.getHostInventorySnapshot).mockResolvedValue(inventory('a', {
      snapshot: collected, run: { taskId: 'failed-task', status: 'FAILED' },
    }));
    await renderInventoryDetail();
    expect(screen.getByText('Debian 13')).toBeTruthy();
    expect(screen.getByText('inventoryDetailExperience.run.FAILED')).toBeTruthy();
    expect(screen.getByText('inventoryDetailExperience.staleSnapshot')).toBeTruthy();
    expect(screen.getByText('inventoryDetailExperience.lastObservedDistro')).toBeTruthy();
    expect(screen.getByRole('link', { name: 'failed-task' }).getAttribute('href')).toBe('/task?taskId=failed-task');
    expect(collect().disabled).toBe(false);
  });

  it('reconciles a lost collection response through the latest receipt before enabling another collection', async () => {
    vi.mocked(host.collectHostInventory).mockRejectedValue(new Error('response lost'));
    vi.mocked(host.getHostInventorySnapshot).mockResolvedValueOnce(inventory('a', {
      run: { taskId: 'earlier-task', status: 'UNKNOWN' },
    })).mockRejectedValueOnce(new Error('read failed')).mockResolvedValueOnce(inventory('a', {
      run: { taskId: 'new-task', status: 'PENDING' },
    }));
    await renderInventoryDetail();
    expect(screen.getByText('inventoryDetailExperience.run.UNKNOWN')).toBeTruthy();
    fireEvent.click(collect());
    await screen.findByText('inventoryDetailExperience.status.startUnknown');
    expect(collect().disabled).toBe(true);
    fireEvent.click(screen.getByRole('button', { name: 'hostFacts.checkStatus' }));
    await screen.findByText('inventoryDetailExperience.status.startUnknown');
    expect(collect().disabled).toBe(true);
    fireEvent.click(within(document.getElementById('host-inventory')!).getByRole('button', { name: 'common.refresh' }));
    expect(await screen.findByRole('link', { name: 'new-task' })).toBeTruthy();
    expect(collect().disabled).toBe(true);
    expect(host.getHostInventorySnapshot).toHaveBeenNthCalledWith(2, 'a', expect.any(AbortSignal), undefined);
    expect(host.getHostInventorySnapshot).toHaveBeenNthCalledWith(3, 'a', expect.any(AbortSignal), undefined);
    expect(host.collectHostInventory).toHaveBeenCalledTimes(1);
  });

  it('shows software and Docker records from the released inventory in the same searchable table as new entries', async () => {
    const previousSoftware = {
      id: '7', name: 'old-daemon', version: '2', softwareType: 'service', kind: 'SERVICE',
      processId: 42, ports: '8080', detectedAt: now, status: null,
    } as const;
    const container = { ...previousSoftware, id: '8', kind: 'CONTAINER', name: 'old-container',
      version: 'busybox:1', status: 'Up 2 hours', ports: '80/tcp', processId: null } as const;
    vi.mocked(host.getHostInventorySnapshot).mockResolvedValue(inventory('a', {
      entries: [recordedEntry], previousEntries: [previousSoftware, container],
    }));
    vi.mocked(host.getHostInventoryEntries).mockResolvedValue({
      code: 200, message: '', data: { entries: [], previousEntries: [container], snapshotTaskId: null, nextCursor: null },
    });
    await renderInventoryDetail();
    const softwareRow = within(await screen.findByRole('row', { name: /old-daemon/ }));
    expect(softwareRow.getByText('inventoryDetailExperience.previousObservation')).toBeTruthy();
    expect(softwareRow.getByText(/PID: 42.*8080/)).toBeTruthy();
    expect(softwareRow.getByText(/2026-12-08/)).toBeTruthy();
    const containerRow = within(screen.getByRole('row', { name: /old-container/ }));
    expect(containerRow.getByText('busybox:1')).toBeTruthy();
    expect(containerRow.getByText(/Up 2 hours.*80\/tcp/)).toBeTruthy();
    expect(screen.getByRole('row', { name: /Recorded service/ })).toBeTruthy();
    expect(screen.queryByText('inventoryDetailExperience.compatibilityEvidence')).toBeNull();
    fireEvent.change(screen.getByPlaceholderText('inventoryDetailExperience.searchInventory'), { target: { value: 'busybox' } });
    expect(await screen.findByText('old-container')).toBeTruthy();
    expect(host.getHostInventoryEntries).toHaveBeenCalledWith('a', 1, undefined, expect.any(AbortSignal), { query: 'busybox' });
    expect(screen.queryByText('old-daemon')).toBeNull();
    expect(screen.queryByText('Recorded service')).toBeNull();
    expect(host.parseDetection).not.toHaveBeenCalled();
  });

  it('stops and resumes exact status reads, aborting them when the host changes', async () => {
    let finish!: (value: ReturnType<typeof inventory>) => void;
    vi.mocked(host.collectHostInventory).mockResolvedValue({ code: 200, message: '', data: 'inventory-task' });
    vi.mocked(host.getHostInventorySnapshot).mockResolvedValueOnce(inventory('a'))
      .mockImplementationOnce(() => new Promise(() => {}))
      .mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
    const rendered = await renderInventoryDetail();
    expect(screen.getByText('inventoryDetailExperience.noRun')).toBeTruthy();
    vi.useFakeTimers();
    await act(async () => { fireEvent.click(collect()); });
    await advancePoll();
    fireEvent.click(screen.getByRole('button', { name: 'hostFacts.stopChecking' }));
    expect(vi.mocked(host.getHostInventorySnapshot).mock.calls[1][1].aborted).toBe(true);
    expect(screen.getByText('inventoryDetailExperience.status.paused')).toBeTruthy();
    await advancePoll();
    expect(host.getHostInventorySnapshot).toHaveBeenCalledTimes(2);
    fireEvent.click(screen.getByRole('button', { name: 'hostFacts.checkStatus' }));
    expect(host.getHostInventorySnapshot).toHaveBeenLastCalledWith('a', expect.any(AbortSignal), 'inventory-task');
    const signal = vi.mocked(host.getHostInventorySnapshot).mock.calls[2][1];
    route.id = 'b';
    await act(async () => { rendered.rerender(<HostDetail />); });
    expect(signal.aborted).toBe(true);
    await act(async () => { finish(inventory('a', { snapshot: collected, run: { taskId: 'inventory-task', status: 'COMPLETED' } })); });
    expect(host.getHostInventorySnapshot).toHaveBeenLastCalledWith('b', expect.any(AbortSignal), undefined);
    expect(screen.queryByText('Debian 13')).toBeNull();
    expect(host.collectHostInventory).toHaveBeenCalledTimes(1);
  });

  it('shows AI provenance, timestamps, and evidence alongside current entries', async () => {
    vi.mocked(host.getHostInventorySnapshot).mockResolvedValue(inventory('a', {
      entries: [recordedEntry, editedEntry],
    }));
    await renderInventoryDetail();
    const recorded = await screen.findByRole('row', { name: /Recorded service/ });
    const edited = screen.getByRole('row', { name: /Edited service/ });
    expect(within(recorded).getByText('inventoryDetailExperience.source.AI_RECORDED')).toBeTruthy();
    expect(within(recorded).getByRole('link', { name: 'task-evidence' }).getAttribute('href')).toBe('/task?taskId=task-evidence');
    expect(within(recorded).getByText('inventoryDetailExperience.entrySession')).toBeTruthy();
    expect(within(edited).getByText('inventoryDetailExperience.source.SYSTEMD')).toBeTruthy();
    expect(within(edited).getByText('inventoryDetailExperience.source.AI_EDITED')).toBeTruthy();
    expect(within(edited).getByText(/2026-12-08/)).toBeTruthy();
  });

  it('loads additional current records without merging different snapshot revisions', async () => {
    vi.mocked(host.getHostInventorySnapshot).mockResolvedValue(inventory('a', {
      entries: [recordedEntry], snapshot: collected, nextEntryCursor: recordedEntry.id,
    }));
    vi.mocked(host.getHostInventoryEntries).mockResolvedValueOnce({
      code: 200, message: '', data: { entries: [editedEntry], snapshotTaskId: collected.taskId, nextCursor: editedEntry.id },
    }).mockResolvedValueOnce({
      code: 200, message: '', data: {
        entries: [{ ...recordedEntry, id: 'three', name: 'Different snapshot' }],
        snapshotTaskId: 'changed', nextCursor: null,
      },
    });
    await renderInventoryDetail();
    const loadMore = () => screen.getByRole('button', { name: 'inventoryDetailExperience.loadMoreEntries' });
    await act(async () => { fireEvent.click(loadMore()); });
    expect(screen.getByText('Edited service')).toBeTruthy();
    await act(async () => { fireEvent.click(loadMore()); });
    expect(screen.getByText('inventoryDetailExperience.entriesChanged')).toBeTruthy();
    expect(screen.queryByText('Different snapshot')).toBeNull();
    expect(host.getHostInventoryEntries).toHaveBeenNthCalledWith(1, 'a', 1, 'one', expect.any(AbortSignal), undefined);
    expect(host.getHostInventoryEntries).toHaveBeenNthCalledWith(2, 'a', 1, 'two', expect.any(AbortSignal), undefined);
  });

  it('uses the column search to find entries outside the loaded page', async () => {
    vi.mocked(host.getHostInventorySnapshot).mockResolvedValue(inventory('a', { entries: [recordedEntry] }));
    vi.mocked(host.getHostInventoryEntries).mockResolvedValue({
      code: 200, message: '', data: { entries: [editedEntry], snapshotTaskId: null, nextCursor: null },
    });
    await renderInventoryDetail();
    const inventoryCard = within(document.getElementById('host-inventory')!);
    fireEvent.click(inventoryCard.getAllByRole('button', { name: 'inventoryAudit.filterField' })[0]);
    fireEvent.change(screen.getByRole('textbox', { name: 'inventoryDetailExperience.entryName' }), { target: { value: 'Edited' } });
    fireEvent.click(screen.getByRole('button', { name: 'inventoryListExperience.apply' }));
    expect(await screen.findByText('Edited service')).toBeTruthy();
    expect(screen.queryByText('Recorded service')).toBeNull();
    expect(host.getHostInventoryEntries).toHaveBeenCalledWith('a', 1, undefined, expect.any(AbortSignal), { name: 'Edited' });
  });
});
