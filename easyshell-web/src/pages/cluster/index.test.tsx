import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { I18nextProvider } from 'react-i18next';
import { createInstance } from 'i18next';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import en from '../../i18n/locales/en-US.json';
import ClusterPage from './index';
import { createCluster, getClusterList } from '../../api/cluster';
vi.mock('../../api/cluster', () => ({ getClusterList: vi.fn(), getClusterDetail: vi.fn(), createCluster: vi.fn(), updateCluster: vi.fn(), deleteCluster: vi.fn(), addClusterAgents: vi.fn(), removeClusterAgent: vi.fn() }));
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
const i18n = createInstance();
await i18n.init({ lng: 'en-US', resources: { 'en-US': { translation: en } } });
beforeEach(() => { vi.resetAllMocks(); vi.mocked(getClusterList).mockResolvedValue({ code: 200, data: [{ id: 1, name: 'First', agentCount: 7 }, { id: 2, name: 'Second', agentCount: 3 }] } as never); });
afterEach(cleanup);
function show() { render(<I18nextProvider i18n={i18n}><MemoryRouter initialEntries={['/cluster']}><Routes><Route path="/cluster" element={<ClusterPage />} /><Route path="/cluster/:id" element={<div>detail-page</div>} /></Routes></MemoryRouter></I18nextProvider>); }
function showTable() {
  fireEvent.click(screen.getByText(en.cluster.tableView));
}
it('locks create against duplicate submit and close/reopen until failure is visible', async () => {
  let reject!: (error: Error) => void;
  vi.mocked(createCluster).mockReturnValue(new Promise((_, fail) => { reject = fail; }));
  show();
  fireEvent.click(await screen.findByRole('button', { name: new RegExp(en.cluster.create + '$') }));
  const dialog = screen.getByRole('dialog');
  fireEvent.change(within(dialog).getByLabelText(en.cluster.field.name), { target: { value: 'Draft A' } });
  const confirm = within(dialog).getByRole('button', { name: en.common.confirm });
  fireEvent.click(confirm); fireEvent.click(confirm);
  await screen.findByDisplayValue('Draft A');
  expect((within(dialog).getByRole('button', { name: en.common.cancel }) as HTMLButtonElement).disabled).toBe(true);
  fireEvent.keyDown(dialog, { key: 'Escape', keyCode: 27 });
  expect(screen.getByDisplayValue('Draft A')).toBeTruthy();
  await act(async () => reject(new Error('offline')));
  expect(createCluster).toHaveBeenCalledOnce();
  expect(await screen.findByText(en.common.operationFailed)).toBeTruthy();
  expect(screen.getByDisplayValue('Draft A')).toBeTruthy();
});
it('shows online and offline counts in both views of a rule cluster', async () => {
  vi.mocked(getClusterList).mockResolvedValue({ code: 200, data: [{ id: 1, name: 'First', agentCount: 7,
    onlineAgentCount: 3, ruleSummary: { type: 'RULE', status: 'ENABLED' } }] } as never);
  show(); await screen.findByText('First');
  expect(screen.getByText('Host members (7)')).toBeTruthy();
  expect(screen.getByText('3 online')).toBeTruthy();
  expect(screen.getByText('4 offline')).toBeTruthy();
  expect(screen.getAllByRole('button', { name: new RegExp(en.cluster.viewDetail) }).length).toBeGreaterThan(0);
  expect(screen.getAllByRole('button', { name: new RegExp(en.ruleCluster.pin) }).length).toBeGreaterThan(0);
  expect(screen.queryByText(/healthy/i)).toBeNull();
  showTable();
  expect(screen.getByText('3 online')).toBeTruthy();
  expect(screen.getByText('4 offline')).toBeTruthy();
});
it('opens the dedicated detail page by selecting a cluster in the default list', async () => {
  show();
  fireEvent.click(await screen.findByRole('button', { name: 'First' }));
  expect(await screen.findByText('detail-page')).toBeTruthy();
});
it('exposes the Detail action in the row menu', async () => {
  show();
  await screen.findByText('First');
  showTable();
  fireEvent.click(await screen.findByRole('button', { name: `${en.common.actions} · First` }));
  fireEvent.click(await screen.findByRole('menuitem', { name: en.common.detail }));
  expect(await screen.findByText('detail-page')).toBeTruthy();
});
it('submits cluster custom field definitions from the create form', async () => {
  vi.mocked(createCluster).mockResolvedValue({ code: 200, data: { id: 1 } } as never);
  show();
  fireEvent.click(await screen.findByRole('button', { name: new RegExp(en.cluster.create + '$') }));
  const dialog = screen.getByRole('dialog');
  fireEvent.change(within(dialog).getByLabelText(en.cluster.field.name), { target: { value: 'Fields cluster' } });
  fireEvent.click(within(dialog).getByRole('button', { name: new RegExp(en.cluster.customFields.addField) }));
  fireEvent.change(within(dialog).getByPlaceholderText(en.cluster.customFields.labelPlaceholder), { target: { value: 'Environment' } });
  fireEvent.click(within(dialog).getByRole('button', { name: en.common.confirm }));
  await waitFor(() => expect(createCluster).toHaveBeenCalledWith(expect.objectContaining({
    name: 'Fields cluster',
    customFields: [expect.objectContaining({ label: 'Environment', type: 'text' })],
  })));
});
