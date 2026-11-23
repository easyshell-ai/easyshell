import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import Dashboard from './index';
import { getDashboardStats, getHostList } from '../../api/host';
import { getClusterDetail, getClusterList } from '../../api/cluster';
import type { Agent, ClusterVO } from '../../types';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { getHostGeo } from '../../api/hostGeo';
import { resolveResourceAgent } from '../../api/resourceAgent';
import { setToken } from '../../api/request';


function Location() {
  const location = useLocation();
  return <output data-testid="location">{location.pathname}{location.search}</output>;
}
function mount() { return render(<MemoryRouter><Dashboard /><Location /></MemoryRouter>); }

vi.mock('../../api/host', () => ({ getDashboardStats: vi.fn(), getHostList: vi.fn() }));
vi.mock('../../api/cluster', () => ({ getClusterList: vi.fn(), getClusterDetail: vi.fn() }));
vi.mock('../../api/hostGeo', () => ({ getHostGeo: vi.fn() }));
vi.mock('../../api/resourceAgent', () => ({ resolveResourceAgent: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
const host = { id: 'h1', hostname: 'Real host', ip: '10.0.0.1', status: 1, lastHeartbeat: new Date().toISOString(), cpuUsage: 93, memUsage: 40, diskUsage: 20 } as Agent;
const clusters = [{ id: 2, name: 'Second' }, { id: 1, name: 'First' }] as ClusterVO[];
const response = <T,>(data: T) => ({ code: 200, data, message: '' });
beforeEach(() => {
  vi.clearAllMocks();
  vi.mocked(getHostGeo).mockResolvedValue({ code: 503, data: null, message: '' } as never);
  vi.mocked(getHostList).mockResolvedValue(response([host]));
  vi.mocked(getClusterList).mockResolvedValue(response(clusters));
  vi.mocked(getClusterDetail).mockImplementation(async id => response({ id, name: String(id), agents: [host] }) as never);
  vi.mocked(getDashboardStats).mockResolvedValue(response({ tasksAvailable: false, recentTasks: null }) as never);
});
afterEach(() => { cleanup(); vi.useRealTimers(); });

describe('office dashboard', () => {
  it('preselects a host in the workspace without resolving a resource agent', async () => {
    mount();
    fireEvent.click(await screen.findByTestId('office-host-h1'));
    expect(screen.queryByRole('button', { name: /创建资源协作群|Create resource collaboration group/ })).toBeNull();
    fireEvent.click(await screen.findByRole('button', { name: /office.analyzeResource/ }));
    expect(screen.getByTestId('location').textContent).toBe('/ai/chat?targetHost=h1');
    expect(resolveResourceAgent).not.toHaveBeenCalled();
  });
  it('preselects a cluster with the same workspace entry', async () => {
    mount();
    fireEvent.click(await screen.findByRole('button', { name: 'Second · office.zoneDetails' }));
    fireEvent.click(await screen.findByRole('button', { name: /office.analyzeResource/ }));
    expect(screen.getByTestId('location').textContent).toBe('/ai/chat?targetCluster=2');
    expect(resolveResourceAgent).not.toHaveBeenCalled();
  });
  it.each([1280, 360])('draws real hosts and navigates with only the encoded target at viewport width %s', async width => {
    const previousWidth = window.innerWidth;
    Object.defineProperty(window, 'innerWidth', { configurable: true, value: width });
    try {
    mount();
    const desk = await screen.findByTestId('office-host-h1');
    expect(screen.getAllByTestId('office-host-h1')).toHaveLength(1);
    expect(within(screen.getByTestId('office-zone-1')).getByTestId('office-host-h1')).toBeTruthy();
    expect(within(screen.getByTestId('office-zone-2')).getByText('office.emptyZone')).toBeTruthy();
    expect(desk.getAttribute('data-tone')).toBe('hot');
    expect(desk.title).toContain('10.0.0.1');
    fireEvent.click(desk);
     const chatHost = await screen.findByRole('button', { name: /office.analyzeResource/ });
    expect(screen.getByTestId('location').textContent).toBe('/');
    expect(screen.queryByTestId('resource-locator')).toBeNull();
    fireEvent.click(chatHost);
    const url = new URL(screen.getByTestId('location').textContent!, 'http://localhost');
    expect(url.pathname).toBe('/ai/chat');
    expect([...url.searchParams.entries()]).toEqual([['targetHost', 'h1']]);
    expect(resolveResourceAgent).not.toHaveBeenCalled();
    } finally {
      Object.defineProperty(window, 'innerWidth', { configurable: true, value: previousWidth });
    }
  });
  it('keeps offline metrics unknown and unavailable events distinct from an empty history', async () => {
    vi.mocked(getHostList).mockResolvedValue(response([{ ...host, status: 0, cpuUsage: 0 }]));
    mount();
    const desk = await screen.findByTestId('office-host-h1');
    expect(desk.getAttribute('data-tone')).toBe('unknown');
    expect(within(desk).getAllByText('office.unavailable')).toHaveLength(3);
    expect(within(desk).queryByText('0.0%')).toBeNull();
    expect(within(screen.getByTestId('recent-tasks-card')).getByText('office.eventsUnavailable')).toBeTruthy();
  });
  it('limits visible workstations, hides paged-out zones, and searches all hosts', async () => {
    const many = Array.from({ length: 50 }, (_, index) => ({ ...host, id: `h${String(index).padStart(2, '0')}`, hostname: `Node ${index}` }));
    vi.mocked(getHostList).mockResolvedValue(response(many));
    vi.mocked(getClusterDetail).mockImplementation(async id => response({ id, agents: id === 1 ? many.slice(0, 48) : many.slice(48) }) as never);
    mount();
    await screen.findByTestId('office-host-h00');
    expect(screen.queryByTestId('office-zone-2')).toBeNull();
    expect(screen.getByTestId('office-host-h00').getAttribute('data-state')).toBe('online');
    fireEvent.change(screen.getByRole('searchbox', { name: 'office.searchHosts' }), { target: { value: 'Node 49' } });
    expect(screen.getByTestId('office-host-h49')).toBeTruthy();
    expect(screen.queryByTestId('office-host-h00')).toBeNull();
  });
  it('shows real task records and marks failed membership explicitly', async () => {
    vi.mocked(getClusterDetail).mockRejectedValue(new Error('Unavailable'));
    vi.mocked(getDashboardStats).mockResolvedValue(response({ tasksAvailable: true, recentTasks: [{ id: 't/a', name: 'Real task', status: 4, createdAt: new Date().toISOString() }] }) as never);
    mount();
    expect(await screen.findByText('office.partial')).toBeTruthy();
    expect(screen.getByTestId('office-zone-ungrouped')).toBeTruthy();
    expect(screen.getByRole('link', { name: 'Real task' }).getAttribute('href')).toBe('/task?taskId=t%2Fa');
    expect(screen.getByText('office.taskFailed')).toBeTruthy();
    expect(screen.getByText('office.taskFailed').closest('li')?.getAttribute('data-failed')).toBe('true');
  });
  it('retries task activity after a stats failure and renders the live mission feed', async () => {
    vi.mocked(getDashboardStats)
      .mockRejectedValueOnce(new Error('Stats unavailable'))
      .mockResolvedValueOnce(response({ tasksAvailable: true, todayTasks: 3, taskSuccessRate: 67.5, recentTasks: [{ id: 't1', name: 'Restored mission', status: 1, createdAt: new Date().toISOString() }] }) as never);
    mount();
    const card = await screen.findByTestId('recent-tasks-card');
    await waitFor(() => expect(within(card).getByText('office.eventsFailed')).toBeTruthy());
    fireEvent.click(within(card).getByTestId('task-activity-retry'));
    expect(await screen.findByRole('link', { name: 'Restored mission' })).toBeTruthy();
    expect(within(card).getByText('office.taskRunning')).toBeTruthy();
    expect(within(card).getByText('67.5%')).toBeTruthy();
    expect(within(card).queryByText('office.eventsFailed')).toBeNull();
    expect(getDashboardStats).toHaveBeenCalledTimes(2);
  });
  it('shows an empty mission log when stats are available without task records', async () => {
    vi.mocked(getDashboardStats).mockResolvedValue(response({ tasksAvailable: true, todayTasks: 0, taskSuccessRate: 0, recentTasks: [] }) as never);
    mount();
    const card = await screen.findByTestId('recent-tasks-card');
    expect(await within(card).findByText('office.noEvents')).toBeTruthy();
    expect(within(card).queryByText('office.eventsUnavailable')).toBeNull();
    expect(within(card).queryByTestId('task-activity-retry')).toBeNull();
  });
  it('clears account data and ignores old responses without requesting for an unverified epoch', async () => {
    let resolve!: (value: ReturnType<typeof response<Agent[]>>) => void;
    mount();
    fireEvent.click(await screen.findByTestId('office-host-h1'));
    await screen.findByRole('button', { name: /office.analyzeResource/ });
    await waitFor(() => expect(screen.getByRole('button', { name: /office.refreshBase/ }).className).not.toContain('loading'));
    vi.mocked(getHostList).mockReturnValueOnce(new Promise(done => { resolve = done; }));
    fireEvent.click(screen.getByRole('button', { name: /office.refresh/ }));
    act(() => setToken('different-session'));
    expect(screen.queryByTestId('office-host-h1')).toBeNull();
    expect(screen.queryByRole('button', { name: /office.analyzeResource/ })).toBeNull();
    await act(async () => resolve(response([host])));
    expect(screen.queryByTestId('office-host-h1')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: /office.refresh/ }));
    expect(getHostList).toHaveBeenCalledTimes(2);
  });
  it('does not reenter a pending refresh and discards responses after unmount', async () => {
    let resolve!: (value: ReturnType<typeof response<Agent[]>>) => void;
    vi.mocked(getHostList).mockReturnValue(new Promise(done => { resolve = done; }));
    const view = mount();
    fireEvent.click(screen.getByRole('button', { name: /office.refresh/ }));
    expect(getHostList).toHaveBeenCalledTimes(1);
    view.unmount();
    await act(async () => resolve(response([host])));
    expect(getClusterDetail).not.toHaveBeenCalled();
  });
  it('preserves the old snapshot with an error when refresh fails', async () => {
    mount();
    await screen.findByTestId('office-host-h1');
    await waitFor(() => expect(screen.getByRole('button', { name: /office.refresh/ }).className).not.toContain('loading'));
    vi.mocked(getHostList).mockRejectedValue(new Error('Unavailable'));
    fireEvent.click(screen.getByRole('button', { name: /office.refresh/ }));
    expect(await screen.findByText('office.error')).toBeTruthy();
    expect(screen.getByTestId('office-host-h1')).toBeTruthy();
  });
  it('starts its polling delay after completion and never overlaps a pending request', async () => {
    vi.useFakeTimers();
    let resolve!: (value: ReturnType<typeof response<Agent[]>>) => void;
    vi.mocked(getHostList).mockReturnValueOnce(new Promise(done => { resolve = done; }));
    mount();
    await act(async () => { await vi.advanceTimersByTimeAsync(30_000); });
    expect(getHostList).toHaveBeenCalledTimes(1);
    await act(async () => { resolve(response([host])); });
    await act(async () => { await vi.advanceTimersByTimeAsync(9_999); });
    expect(getHostList).toHaveBeenCalledTimes(1);
    await act(async () => { await vi.advanceTimersByTimeAsync(1); });
    expect(getHostList).toHaveBeenCalledTimes(2);
  });
});
