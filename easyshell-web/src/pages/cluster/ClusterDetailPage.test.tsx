import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { I18nextProvider } from 'react-i18next';
import { createInstance } from 'i18next';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import en from '../../i18n/locales/en-US.json';
import ClusterDetailPage from './ClusterDetailPage';
import { deleteCluster, getClusterDetail, removeClusterAgents, updateCluster } from '../../api/cluster';

vi.mock('../../api/cluster', () => ({
  getClusterDetail: vi.fn(),
  createCluster: vi.fn(),
  updateCluster: vi.fn(),
  deleteCluster: vi.fn(),
  removeClusterAgent: vi.fn(),
  removeClusterAgents: vi.fn(),
  addClusterAgents: vi.fn(),
  updateClusterAgentFields: vi.fn(),
}));
vi.mock('../../api/host', () => ({ getHostList: vi.fn() }));
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };

const i18n = createInstance();
await i18n.init({ lng: 'en-US', resources: { 'en-US': { translation: en } } });

const detail = {
  code: 200,
  data: {
    id: 3, name: 'Real cluster', description: 'Summary', createdBy: 1,
    createdAt: '2026-11-28T10:00:00',
    agents: [
      { id: 'a', hostname: 'host-a', ip: '10.0.0.1', status: 1, cpuUsage: 20, memUsage: 40, diskUsage: 60, agentVersion: '1.2.2' },
      { id: 'b', hostname: 'host-b', ip: '10.0.0.2', status: 0, agentVersion: '1.2.2' },
    ],
    customFields: [{ id: 10, label: 'Environment', type: 'text', options: [], required: true, sortOrder: 0 }],
    memberFieldValues: { a: { '10': 'production' }, b: { '10': 'staging' } },
  },
};

beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(getClusterDetail).mockResolvedValue(detail as never);
  vi.mocked(removeClusterAgents).mockResolvedValue({ code: 200 } as never);
  vi.mocked(deleteCluster).mockResolvedValue({ code: 200 } as never);
  vi.mocked(updateCluster).mockResolvedValue({ code: 200 } as never);
});
afterEach(cleanup);

function show() {
  render(<I18nextProvider i18n={i18n}><MemoryRouter initialEntries={['/cluster/3']}><Routes>
    <Route path="/cluster/:id" element={<ClusterDetailPage />} />
    <Route path="/cluster" element={<div>cluster-list</div>} />
  </Routes></MemoryRouter></I18nextProvider>);
}

it('shows cluster statistics, summary, custom fields and per-host resource bars', async () => {
  show();
  expect((await screen.findAllByText('Real cluster')).length).toBeGreaterThan(0);
  expect(screen.getByText('Summary')).toBeTruthy();
  expect(screen.getByText('production')).toBeTruthy();
  expect(screen.getByText('staging')).toBeTruthy();
  expect(screen.getAllByText('CPU').length).toBeGreaterThan(0);
  expect(screen.getByText('host-a')).toBeTruthy();
  expect(screen.getByText('host-b')).toBeTruthy();
});

it('edits the cluster from its detail page', async () => {
  show();
  fireEvent.click(await screen.findByRole('button', { name: new RegExp(en.cluster.edit) }));
  const dialog = await screen.findByRole('dialog');
  fireEvent.change(within(dialog).getByLabelText(en.cluster.field.name), { target: { value: 'Renamed cluster' } });
  fireEvent.click(within(dialog).getByRole('button', { name: en.common.confirm }));
  await waitFor(() => expect(updateCluster).toHaveBeenCalledWith(3, expect.objectContaining({ name: 'Renamed cluster' })));
});

it('batch-removes selected hosts and deletes the cluster from the detail page', async () => {
  show();
  await screen.findByText('host-a');
  const checks = screen.getAllByRole('checkbox');
  fireEvent.click(checks[1]);
  fireEvent.click(screen.getByRole('button', { name: new RegExp(en.cluster.detail.removeSelected) }));
  fireEvent.click((await screen.findAllByRole('button', { name: en.common.confirm })).at(-1)!);
  await waitFor(() => expect(removeClusterAgents).toHaveBeenCalledWith(3, ['a']));

  fireEvent.click(screen.getByRole('button', { name: new RegExp(en.cluster.detail.delete) }));
  fireEvent.click((await screen.findAllByRole('button', { name: en.common.confirm })).at(-1)!);
  await waitFor(() => expect(deleteCluster).toHaveBeenCalledWith(3));
  expect(await screen.findByText('cluster-list')).toBeTruthy();
});

it('filters cluster member hosts by hostname query', async () => {
  show();
  await screen.findByText('host-a');
  const search = screen.getByLabelText(en.cluster.addHosts.search);
  fireEvent.change(search, { target: { value: 'host-b' } });
  expect(screen.queryByText('host-a')).toBeNull();
  expect(screen.getByText('host-b')).toBeTruthy();
});
