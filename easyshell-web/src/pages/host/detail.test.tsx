import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import HostDetail from './detail';
import * as host from '../../api/host';
import type { HostFactsRun, HostFactsSection } from '../../api/host';
import { getAgentClusters } from '../../api/cluster';
import { getTagList, createTag, addTagToAgent, getAgentTags } from '../../api/tag';

const route = vi.hoisted(() => ({ id: 'a', hash: '', navigate: vi.fn() }));
const translate = vi.hoisted(() => ({ t: (key: string) => key }));
vi.mock('react-router-dom', () => ({ useParams: () => ({ agentId: route.id }), useLocation: () => ({ hash: route.hash }), useNavigate: () => route.navigate }));
vi.mock('react-i18next', () => ({ useTranslation: () => translate }));
vi.mock('@ant-design/charts', () => ({ Line: () => null }));
vi.mock('../../api/host', () => ({
  getHostDetail: vi.fn(), getAgentTags: vi.fn(), getAgentJobs: vi.fn(), getAgentMetrics: vi.fn(),
  getHostSoftware: vi.fn(), getDockerContainers: vi.fn(), triggerDetection: vi.fn(), parseDetection: vi.fn(),
  getHostFacts: vi.fn(), detectHostFacts: vi.fn(),
}));
vi.mock('../../api/agentLifecycle', () => ({ listHostActions: vi.fn().mockResolvedValue({ code: 200, data: [] }) }));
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
  for (const fn of [host.getAgentTags, host.getAgentJobs, host.getAgentMetrics, host.getHostSoftware, host.getDockerContainers]) {
    vi.mocked(fn).mockResolvedValue({ code: 200, data: [] } as never);
  }
  vi.mocked(getAgentClusters).mockResolvedValue({ code: 200, data: [] } as never);
  vi.mocked(host.getHostFacts).mockReset().mockImplementation(async id => facts(id));
  vi.mocked(host.detectHostFacts).mockReset();
});
afterEach(() => { cleanup(); vi.useRealTimers(); });

const button = () => screen.getByRole('button', { name: /hostDetail\.webTerminal/ }) as HTMLButtonElement;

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
    route.id = 'b';
    view.rerender(<HostDetail />);
    await screen.findByText('hostDetail.terminalOffline');
    await act(async () => resolveOld({ code: 200, data: { id: 'a', hostname: 'a', status: 1 } } as never));
    expect(screen.getByText('hostDetail.terminalOffline')).toBeTruthy();
    expect(button().disabled).toBe(true);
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

  it('renders every job status with the shared job status map', async () => {
    vi.mocked(host.getAgentJobs).mockResolvedValue({
      code: 200,
      data: [0, 1, 2, 3, 4, 5, 6].map((status) => ({
        taskId: `task-${status}`, status, output: `output-${status}`,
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
const run = (status: HostFactsRun['status'], runId = 27): HostFactsRun => ({
  runId, taskId: 'facts-task', status, reason: null, startedAt: now, finishedAt: null,
});
const noEvidence: HostFactsSection = {
  code: 'PACKAGES', state: 'UNOBSERVED', observedAt: null, lastAttemptAt: null, reason: null, facts: {},
};
const osEvidence: HostFactsSection = {
  code: 'OS', state: 'COMPLETE', observedAt: now, lastAttemptAt: now, reason: null, facts: { distributionId: 'ubuntu' },
};
function facts(agentId: string, latestRun: HostFactsRun | null = null, sections = [noEvidence]) {
  return { code: 200, message: '', data: { agentId, generation: 1, latestRun, sections } };
}

async function openFacts() {
  fireEvent.click(await screen.findByRole('button', { name: 'hostFacts.title' }));
  await screen.findByText('hostFacts.state.UNOBSERVED');
}

async function advancePoll() {
  await act(async () => { await vi.advanceTimersByTimeAsync(2_000); });
}

describe('host facts on the detail page', () => {
  it('tracks the specified run through missing and unknown results until verified facts arrive', async () => {
    vi.mocked(host.detectHostFacts).mockResolvedValue({ code: 200, message: '', data: run('PENDING') });
    vi.mocked(host.getHostFacts).mockResolvedValueOnce(facts('a'))
      .mockResolvedValueOnce(facts('a', run('COMPLETED', 28), [osEvidence]))
      .mockResolvedValueOnce(facts('a', run('UNKNOWN')))
      .mockResolvedValueOnce(facts('a', run('COMPLETED'), [osEvidence, noEvidence]));
    render(<HostDetail />);
    await screen.findByText('hostFacts.legacyHint');
    expect(host.getHostFacts).not.toHaveBeenCalled();
    await openFacts();
    expect(screen.getByRole('button', { name: /hostDetail\.startDetect/ })).toBeTruthy();
    vi.useFakeTimers();
    await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'hostFacts.detect' })); });
    expect(screen.getByText('hostFacts.run.PENDING')).toBeTruthy();
    await advancePoll();
    expect(screen.getByText('hostFacts.status.runUnavailable')).toBeTruthy();
    expect(screen.queryByText('hostFacts.state.COMPLETE')).toBeNull();
    await advancePoll();
    expect(screen.getByText('hostFacts.run.UNKNOWN')).toBeTruthy();
    expect(screen.getByText('hostFacts.state.UNOBSERVED')).toBeTruthy();
    await advancePoll();
    expect(screen.getByText('hostFacts.run.COMPLETED')).toBeTruthy();
    expect(screen.getByText('hostFacts.state.UNOBSERVED')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: /hostFacts.section.OS/ }));
    expect(screen.getByText('ubuntu')).toBeTruthy();
    await advancePoll();
    expect(vi.mocked(host.getHostFacts).mock.calls.map(([id, , runId]) => [id, runId])).toEqual([
      ['a', undefined], ['a', 27], ['a', 27], ['a', 27],
    ]);
    expect(host.triggerDetection).not.toHaveBeenCalled();
  });

  it('stops polling when the receipt window closes without verified facts', async () => {
    const expired = { ...run('UNKNOWN'), reason: 'DEADLINE_EXPIRED' };
    vi.mocked(host.detectHostFacts).mockResolvedValue({ code: 200, message: '', data: run('PENDING') });
    vi.mocked(host.getHostFacts).mockResolvedValueOnce(facts('a')).mockResolvedValueOnce(facts('a', expired));
    render(<HostDetail />);
    await openFacts();
    vi.useFakeTimers();
    await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'hostFacts.detect' })); });
    await advancePoll();
    expect(screen.getByText('hostFacts.runExpired')).toBeTruthy();
    expect((screen.getByRole('button', { name: 'hostFacts.detect' }) as HTMLButtonElement).disabled).toBe(false);
    await advancePoll();
    expect(host.getHostFacts).toHaveBeenCalledTimes(2);
    expect(host.detectHostFacts).toHaveBeenCalledTimes(1);
  });

  it('aborts a poll on route change and ignores a late result from the old host', async () => {
    let finish!: (value: ReturnType<typeof facts>) => void;
    vi.mocked(host.detectHostFacts).mockResolvedValue({ code: 200, message: '', data: run('PENDING') });
    vi.mocked(host.getHostFacts).mockResolvedValueOnce(facts('a'))
      .mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
    const screenView = render(<HostDetail />);
    await openFacts();
    vi.useFakeTimers();
    await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'hostFacts.detect' })); });
    await advancePoll();
    const signal = vi.mocked(host.getHostFacts).mock.calls[1][1];
    route.id = 'b';
    await act(async () => { screenView.rerender(<HostDetail />); });
    expect(signal.aborted).toBe(true);
    fireEvent.click(screen.getByRole('button', { name: 'hostFacts.title' }));
    await act(async () => { finish(facts('a', run('COMPLETED'), [osEvidence])); });
    expect(host.getHostFacts).toHaveBeenLastCalledWith('b', expect.any(AbortSignal), undefined);
    expect(screen.getByText('hostFacts.state.UNOBSERVED')).toBeTruthy();
    expect(screen.queryByText('hostFacts.run.COMPLETED')).toBeNull();
  });

  it('stops checking without replaying the task and ignores a canceled poll response', async () => {
    let finish!: (value: ReturnType<typeof facts>) => void;
    vi.mocked(host.detectHostFacts).mockResolvedValue({ code: 200, message: '', data: run('UNKNOWN') });
    vi.mocked(host.getHostFacts).mockResolvedValueOnce(facts('a'))
      .mockImplementationOnce(() => new Promise(resolve => { finish = resolve; }));
    const view = render(<HostDetail />);
    await openFacts();
    vi.useFakeTimers();
    await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'hostFacts.detect' })); });
    await advancePoll();
    fireEvent.click(screen.getByRole('button', { name: 'hostFacts.stopChecking' }));
    expect(vi.mocked(host.getHostFacts).mock.calls[1][1].aborted).toBe(true);
    await act(async () => { finish(facts('a', run('COMPLETED'), [osEvidence])); });
    expect(screen.getByText('hostFacts.status.paused')).toBeTruthy();
    await advancePoll();
    expect(host.getHostFacts).toHaveBeenCalledTimes(2);
    fireEvent.click(screen.getByRole('button', { name: 'hostFacts.checkStatus' }));
    await advancePoll();
    expect(host.getHostFacts).toHaveBeenLastCalledWith('a', expect.any(AbortSignal), 27);
    view.unmount();
    expect(vi.mocked(host.getHostFacts).mock.calls[2][1].aborted).toBe(true);
    expect(host.detectHostFacts).toHaveBeenCalledTimes(1);
  });

  it('keeps the old detect-and-parse action on the legacy software list', async () => {
    vi.mocked(host.triggerDetection).mockResolvedValue({ code: 200, message: '', data: 'legacy-task' });
    vi.mocked(host.parseDetection).mockResolvedValue({ code: 200, message: '', data: [] });
    render(<HostDetail />);
    const legacyDetect = await screen.findByRole('button', { name: /hostDetail\.startDetect/ });
    vi.useFakeTimers();
    await act(async () => { fireEvent.click(legacyDetect); });
    await advancePoll();
    expect(host.triggerDetection).toHaveBeenCalledWith('a');
    expect(host.parseDetection).toHaveBeenCalledWith('a', 'legacy-task');
    expect(host.getHostSoftware).toHaveBeenCalledTimes(2);
    expect(host.getHostFacts).not.toHaveBeenCalled();
    expect(host.detectHostFacts).not.toHaveBeenCalled();
  });
});
