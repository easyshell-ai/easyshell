import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import HostDetail from './detail';
import * as host from '../../api/host';
import { getAgentClusters } from '../../api/cluster';

const route = vi.hoisted(() => ({ id: 'a', navigate: vi.fn() }));
const translate = vi.hoisted(() => ({ t: (key: string) => key }));
vi.mock('react-router-dom', () => ({ useParams: () => ({ agentId: route.id }), useNavigate: () => route.navigate }));
vi.mock('react-i18next', () => ({ useTranslation: () => translate }));
vi.mock('@ant-design/charts', () => ({ Line: () => null }));
vi.mock('../../api/host', () => ({
  getHostDetail: vi.fn(), getAgentTags: vi.fn(), getAgentJobs: vi.fn(), getAgentMetrics: vi.fn(),
  getHostSoftware: vi.fn(), getDockerContainers: vi.fn(), triggerDetection: vi.fn(), parseDetection: vi.fn(),
}));
vi.mock('../../api/agentLifecycle', () => ({ listHostActions: vi.fn().mockResolvedValue({ code: 200, data: [] }) }));
vi.mock('../../api/cluster', () => ({
  getAgentClusters: vi.fn(),
  createCluster: vi.fn(),
  updateCluster: vi.fn(),
}));

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: (media: string) => ({ matches: false, media, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {}, dispatchEvent: () => false }) });
  window.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
beforeEach(() => {
  route.id = 'a';
  route.navigate.mockReset();
  vi.mocked(host.getHostDetail).mockImplementation(async (id) => ({ code: 200, data: { id, hostname: id, status: 1 } }) as never);
  for (const fn of [host.getAgentTags, host.getAgentJobs, host.getAgentMetrics, host.getHostSoftware, host.getDockerContainers]) {
    vi.mocked(fn).mockResolvedValue({ code: 200, data: [] } as never);
  }
  vi.mocked(getAgentClusters).mockResolvedValue({ code: 200, data: [] } as never);
});
afterEach(() => cleanup());

const button = () => screen.getByRole('button', { name: /hostDetail\.webTerminal/ }) as HTMLButtonElement;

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
