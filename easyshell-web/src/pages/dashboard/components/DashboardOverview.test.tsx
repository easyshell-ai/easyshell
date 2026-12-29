import { cleanup, render, screen, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import type { Agent, DashboardStats } from '../../../types';
import DashboardOverview from './DashboardOverview';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));

const host = {
  id: 'slow', generation: 4, hostname: 'Slow heartbeat', ip: '192.0.2.1', status: 1,
  lastHeartbeat: '2026-03-04T11:28:20Z', cpuUsage: 99, memUsage: 98, diskUsage: 97,
} as Agent;

const stats: DashboardStats = {
  totalAgents: 1, onlineAgents: 1, offlineAgents: 0, unstableAgents: 0,
  scriptsAvailable: true, totalScripts: 0, tasksAvailable: true, totalTasks: 0,
  todayTasks: 0, todaySuccessTasks: 0, todayFailedTasks: 0, taskSuccessRate: null, recentTasks: [],
  avgCpuUsage: null, avgMemUsage: null, avgDiskUsage: null,
  highCpuAgents: 0, highMemAgents: 0, highDiskAgents: 0,
  onlineAgentDetails: [{ ...host, cpuUsage: null, memUsage: null, diskUsage: null }],
};

function show(snapshot: DashboardStats | null, hosts = [host], statsError = false) {
  render(<MemoryRouter><DashboardOverview
    stats={snapshot} statsError={statsError} hosts={hosts} filteredHosts={hosts} clusters={[]} details={new Map()}
    pendingApprovalsCount={null} securityOverview={null} onOpenHost={vi.fn()} onOpenSecurity={vi.fn()}
    onOpenApprovals={vi.fn()} onClearFilters={vi.fn()}
  /></MemoryRouter>);
}

afterEach(cleanup);

describe('DashboardOverview measurements', () => {
  it('uses the same execution window as the rate even when today has different outcomes', () => {
    show({ ...stats, todaySuccessTasks: 2, todayFailedTasks: 1, todayTaskSuccessRate: 200 / 3,
      taskSuccessRate: 75, successfulTasks: 6, terminalTasks: 8 });
    expect(screen.getByText('66.7%')).toBeTruthy();
    expect(screen.getByText('75.0%')).toBeTruthy();
    expect(screen.getByText('6 / 8')).toBeTruthy();
  });

  it('never applies earlier generation measurements to the new host card', () => {
    show({ ...stats, onlineAgentDetails: [host] }, [{ ...host, generation: 5 }]);
    expect(within(screen.getByTestId('dash-host-card-slow')).getAllByText('—')).toHaveLength(3);
  });

  it('keeps an online host visible without substituting host-list values for expired metrics', () => {
    show(stats);
    const card = screen.getByTestId('dash-host-card-slow');
    expect(card.dataset.status).toBe('online');
    expect(within(card).getAllByText('—')).toHaveLength(3);
    expect(screen.queryAllByText(/\d+%/)).toHaveLength(0);
    expect(screen.queryByText('dashboard.charts.balanced')).toBeNull();
    expect(screen.getByText('dashboard.charts.unavailable')).toBeTruthy();
  });

  it('uses only validated details for card ordering and preserves zero and partial averages', () => {
    const fresh = { ...host, id: 'fresh', hostname: 'Fresh', cpuUsage: 1, memUsage: 1, diskUsage: 1 };
    show({
      ...stats, totalAgents: 2, onlineAgents: 2, avgCpuUsage: 0, avgDiskUsage: 92, highDiskAgents: 1,
      onlineAgentDetails: [{ ...fresh, cpuUsage: 0, memUsage: null, diskUsage: 92 }],
    }, [host, fresh]);
    const [first, second] = screen.getAllByTestId(/^dash-host-card-/);
    expect(first.dataset.testid).toBe('dash-host-card-fresh');
    expect(within(second).queryByText(/\d+%/)).toBeNull();
    expect(screen.getAllByText('0%')).toHaveLength(2);
    expect(screen.getAllByText('92%')).toHaveLength(2);
    expect(screen.queryByText('98%')).toBeNull();
    expect(screen.getByText('dashboard.charts.highDisk')).toBeTruthy();
  });

  it('does not recover metrics from the host list when stats are missing', () => {
    show(null);
    expect(screen.queryAllByText(/\d+%/)).toHaveLength(0);
    expect(screen.queryByText('dashboard.charts.balanced')).toBeNull();
  });

  it('discards the previous measurements and alerts after a stats refresh error', () => {
    show({ ...stats, avgCpuUsage: 99, highCpuAgents: 1, onlineAgentDetails: [host] }, [host], true);
    expect(screen.queryAllByText(/\d+%/)).toHaveLength(0);
    expect(screen.queryByText('dashboard.charts.highCpu')).toBeNull();
    expect(screen.getByText('dashboard.charts.statsUnavailable')).toBeTruthy();
  });
});
