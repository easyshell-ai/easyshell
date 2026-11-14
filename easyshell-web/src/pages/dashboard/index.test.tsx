import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import Dashboard from './index';
import { getDashboardStats, getHostList } from '../../api/host';
import { getClusterDetail, getClusterList } from '../../api/cluster';
import type { Agent, ClusterVO } from '../../types';
import { MemoryRouter, useLocation } from 'react-router-dom';
import type { ResourceConversationPickerProps } from '../../components/resource-chat/ResourceConversationPicker';
import { useEffect } from 'react';
import { getHostGeo } from '../../api/hostGeo';
import { resolveResourceAgent } from '../../api/resourceAgent';

vi.mock('../../components/resource-chat/ResourceConversationPicker', () => ({ default: function Picker(props: ResourceConversationPickerProps) {
  const { open, onAfterClose } = props;
  useEffect(() => { if (!open) onAfterClose?.(); }, [open, onAfterClose]);
  return props.open ? <div role="dialog" aria-label="Resource picker">
  <output data-testid="resource-locator">{JSON.stringify(props.locator)}</output>
  <button onClick={props.onClose}>Close picker</button>
  <button onClick={() => props.onSelect('session/opaque?秘密', { displayName: 'password=private-title' } as never)}>Select history</button>
</div> : null; } }));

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
  it('resolves the selected resource before navigating to bound group creation', async () => {
    vi.mocked(resolveResourceAgent).mockResolvedValue(response({ id: 'opaque/id', resourceType: 'HOST', resourceId: 'h1' }) as never);
    mount();
    fireEvent.click(await screen.findByTestId('office-host-h1'));
    fireEvent.click(await screen.findByRole('button', { name: 'teamPage.createBound' }));
    await waitFor(() => expect(screen.getByTestId('location').textContent).toBe('/ai/team?resourceAgentId=opaque%2Fid&from=office'));
    expect(resolveResourceAgent).toHaveBeenCalledWith({ resourceType: 'HOST', resourceId: 'h1' });
  });
  it('does not navigate when resource resolution fails', async () => {
    vi.mocked(resolveResourceAgent).mockRejectedValue(new Error('unavailable'));
    mount();
    fireEvent.click(await screen.findByTestId('office-host-h1'));
    fireEvent.click(await screen.findByRole('button', { name: 'teamPage.createBound' }));
    await screen.findByText('teamPage.resourceUnavailable');
    expect(screen.getByTestId('location').textContent).toBe('/');
  });
  it.each([1280, 360])('draws real hosts and opens one HOST/CLUSTER picker at viewport width %s', async width => {
    const previousWidth = window.innerWidth;
    Object.defineProperty(window, 'innerWidth', { configurable: true, value: width });
    try {
    mount();
    const desk = await screen.findByTestId('office-host-h1');
    expect(screen.getAllByTestId('office-host-h1')).toHaveLength(1);
    expect(within(screen.getByTestId('office-zone-1')).getByTestId('office-host-h1')).toBeTruthy();
    expect(within(screen.getByTestId('office-zone-2')).getByText('office.emptyCluster')).toBeTruthy();
    expect(desk.getAttribute('data-tone')).toBe('hot');
    expect(desk.title).toContain('10.0.0.1');
    fireEvent.click(desk);
    const chatHost = await screen.findByRole('button', { name: /office.chatHost/ });
    expect(screen.getByTestId('location').textContent).toBe('/');
    expect(screen.queryByTestId('resource-locator')).toBeNull();
    fireEvent.click(chatHost);
    await screen.findByTestId('resource-locator');
    expect(screen.getByTestId('resource-locator').textContent).toBe(JSON.stringify({ type: 'HOST', id: 'h1' }));
    expect(screen.getAllByRole('dialog')).toHaveLength(1);
    expect(screen.queryByRole('button', { name: /office.chatHost/ })).toBeNull();
    fireEvent.click(screen.getByText('Close picker'));
    fireEvent.click(screen.getByRole('button', { name: 'Second · office.supervisor' }));
    fireEvent.click(await screen.findByRole('button', { name: /office.chatCluster/ }));
    await screen.findByTestId('resource-locator');
    expect(screen.getByTestId('resource-locator').textContent).toBe(JSON.stringify({ type: 'CLUSTER', id: '2' }));
    expect(screen.getAllByRole('dialog')).toHaveLength(1);
    fireEvent.click(screen.getByText('Select history'));
    await waitFor(() => expect(screen.queryByTestId('resource-locator')).toBeNull());
    const url = new URL(screen.getByTestId('location').textContent!, 'http://localhost');
    expect(url.pathname).toBe('/ai/chat');
    expect([...url.searchParams.entries()]).toEqual([['session', 'session/opaque?秘密'], ['from', 'office']]);
    expect(url.search).not.toContain('private-title');
    expect(url.search).not.toContain('targetCluster');
    expect(url.search).not.toContain('targetHost');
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
  it('shows real task records and marks failed membership explicitly', async () => {
    vi.mocked(getClusterDetail).mockRejectedValue(new Error('Unavailable'));
    vi.mocked(getDashboardStats).mockResolvedValue(response({ tasksAvailable: true, recentTasks: [{ id: 't/a', name: 'Real task', status: 4, createdAt: new Date().toISOString() }] }) as never);
    mount();
    expect(await screen.findByText('office.partial')).toBeTruthy();
    expect(screen.getByTestId('office-zone-ungrouped')).toBeTruthy();
    expect(screen.getByRole('link', { name: 'Real task' }).getAttribute('href')).toBe('/task?taskId=t%2Fa');
    expect(screen.getByText('office.taskFailed')).toBeTruthy();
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
