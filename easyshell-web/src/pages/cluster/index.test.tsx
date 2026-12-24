import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { ConfigProvider } from 'antd';
import { I18nextProvider } from 'react-i18next';
import { createInstance } from 'i18next';
import { MemoryRouter, Route, Routes } from 'react-router-dom';
import en from '../../i18n/locales/en-US.json';
import ClusterPage from './index';
import ClusterFormModal from './ClusterFormModal';
import { confirmClusterDelete, createCluster, getClusterDeletePreview, getClusterList } from '../../api/cluster';
import { inventoryAuditFor } from '../../i18n/inventoryAudit';
import { getSessionEpoch } from '../../api/request';
import { VerifiedSessionContext } from '../../contexts/verifiedSession';
vi.mock('../../api/cluster', () => ({ getClusterList: vi.fn(), getClusterDetail: vi.fn(), createCluster: vi.fn(), updateCluster: vi.fn(), getClusterDeletePreview: vi.fn(), confirmClusterDelete: vi.fn(), addClusterAgents: vi.fn(), removeClusterAgent: vi.fn() }));
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
const i18n = createInstance();
await i18n.init({ lng: 'en-US', resources: { 'en-US': { translation: { ...en, inventoryAudit: inventoryAuditFor('en-US') } } } });
beforeEach(() => { vi.resetAllMocks(); vi.mocked(getClusterList).mockResolvedValue({ code: 200, data: [{ id: 1, name: 'First', agentCount: 7 }, { id: 2, name: 'Second', agentCount: 3 }] } as never); });
afterEach(() => { cleanup(); sessionStorage.clear(); });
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
  fireEvent.click(within(dialog).getByRole('button', { name: en.common.cancel }));
  fireEvent.click(await screen.findByRole('button', { name: en.script.discard }));
  await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
});

it('keeps new field definitions through validation and a cancelled discard', async () => {
  const onClose = vi.fn();
  render(<I18nextProvider i18n={i18n}><ConfigProvider theme={{ token: { motion: false } }}>
    <ClusterFormModal open cluster={null} onClose={onClose} onSaved={vi.fn()} />
  </ConfigProvider></I18nextProvider>);
  const dialog = within(screen.getByRole('dialog'));
  fireEvent.click(dialog.getByRole('button', { name: new RegExp(en.cluster.customFields.addField) }));
  const label = dialog.getByLabelText(en.cluster.customFields.label);
  fireEvent.change(label, { target: { value: '   ' } });
  fireEvent.click(dialog.getByRole('button', { name: en.common.confirm }));
  expect(await dialog.findByText(en.cluster.customFields.labelRequired)).toBeTruthy();
  expect(createCluster).not.toHaveBeenCalled();
  fireEvent.change(label, { target: { value: 'Environment' } });
  fireEvent.click(dialog.getByRole('checkbox', { name: en.cluster.customFields.required }));
  fireEvent.click(dialog.getByRole('button', { name: en.common.cancel }));
  const discard = await screen.findByRole('button', { name: en.script.discard });
  fireEvent.click(within(discard.closest<HTMLElement>('[role="dialog"]')!).getByRole('button', { name: en.common.cancel }));
  await waitFor(() => expect(screen.queryByRole('button', { name: en.script.discard })).toBeNull());
  expect(onClose).not.toHaveBeenCalled();
  expect(dialog.getByDisplayValue('Environment')).toBeTruthy();
  expect(dialog.getByRole('checkbox', { name: en.cluster.customFields.required, checked: true })).toBeTruthy();
});
it('shows online and offline counts in both views of a rule cluster', async () => {
  vi.mocked(getClusterList).mockResolvedValue({ code: 200, data: [{ id: 1, name: 'First', agentCount: 7,
    onlineAgentCount: 3, ruleSummary: { type: 'RULE', status: 'ENABLED' } }] } as never);
  show(); await screen.findByText('First');
  expect(screen.getByText('Host members (7)')).toBeTruthy();
  expect(screen.getByText('3 online')).toBeTruthy();
  expect(screen.getByText('4 offline')).toBeTruthy();
  expect(screen.getByRole('link', { name: 'First' })).toBeTruthy();
  expect(screen.getAllByRole('button', { name: new RegExp(en.ruleCluster.pin) }).length).toBeGreaterThan(0);
  expect(screen.queryByText(/healthy/i)).toBeNull();
  showTable();
  expect(screen.getByText('3 online')).toBeTruthy();
  expect(screen.getByText('4 offline')).toBeTruthy();
});
it('opens the dedicated detail page by selecting a cluster in the default list', async () => {
  show();
  fireEvent.click(await screen.findByRole('link', { name: 'First' }));
  expect(await screen.findByText('detail-page')).toBeTruthy();
});
it('names the deletion target and refuses a second check with changed membership', async () => {
  const preview = { clusterId: 1, name: 'First', rule: false, visibleMemberCount: 1, customFieldCount: 0 };
  vi.mocked(getClusterDeletePreview)
    .mockResolvedValueOnce({ code: 200, data: { ...preview, confirmation: 'first-membership' } } as never)
    .mockResolvedValueOnce({ code: 200, data: { ...preview, confirmation: 'changed-membership' } } as never);
  show();
  await screen.findByText('First');
  showTable();
  fireEvent.click(await screen.findByRole('button', { name: `${en.common.actions} · First` }));
  fireEvent.click(await screen.findByRole('menuitem', { name: 'Delete cluster' }));
  const dialog = within(await screen.findByRole('dialog'));
  expect(await dialog.findByText('First · #1')).toBeTruthy();
  expect(dialog.getByText(/1 visible members/)).toBeTruthy();
  fireEvent.click(dialog.getByRole('button', { name: 'Delete cluster' }));
  expect(await dialog.findByText(/cluster has changed/)).toBeTruthy();
  expect(confirmClusterDelete).not.toHaveBeenCalled();
});

it('does not send a deletion when the second preview completes after an account switch', async () => {
  const preview = { code: 200, data: { clusterId: 1, name: 'First', rule: false, visibleMemberCount: 1,
    customFieldCount: 0, confirmation: 'same-membership' } };
  let finish!: (value: never) => void;
  vi.mocked(getClusterDeletePreview).mockResolvedValueOnce(preview as never)
    .mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
  const page = (userId: number) => <VerifiedSessionContext.Provider value={{ userId, epoch: getSessionEpoch() }}>
    <I18nextProvider i18n={i18n}><MemoryRouter><ClusterPage /></MemoryRouter></I18nextProvider>
  </VerifiedSessionContext.Provider>;
  const view = render(page(7));
  await screen.findByText('First');
  showTable();
  fireEvent.click(await screen.findByRole('button', { name: `${en.common.actions} · First` }));
  fireEvent.click(await screen.findByRole('menuitem', { name: 'Delete cluster' }));
  const dialog = within(await screen.findByRole('dialog'));
  await dialog.findByText('First · #1');
  fireEvent.click(dialog.getByRole('button', { name: 'Delete cluster' }));
  expect(getClusterDeletePreview).toHaveBeenCalledTimes(2);
  vi.mocked(getClusterList).mockResolvedValue({ code: 200, data: [{ id: 2, name: 'New owner', agentCount: 1 }] } as never);
  view.rerender(page(8));
  await screen.findByText('New owner');
  await act(async () => finish(preview as never));
  expect(confirmClusterDelete).not.toHaveBeenCalled();
  expect(screen.queryByRole('dialog')).toBeNull();
});

it('appends to the card list without selecting new cards or restoring selections after remount', async () => {
  vi.mocked(getClusterList).mockResolvedValue({ code: 200, data: Array.from({ length: 21 }, (_, index) => ({
    id: index + 1, name: `Cluster ${index + 1}`, agentCount: 0,
  })) } as never);
  show();
  const initial = await screen.findByRole('link', { name: 'Cluster 1' });
  expect(screen.getByText('Showing 20 / 21')).toBeTruthy();
  fireEvent.click(screen.getByRole('checkbox', { name: 'Select the 20 displayed items' }));
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'Load more' })); });
  await screen.findByText('Showing all 21');
  expect(screen.getByRole('link', { name: 'Cluster 1' })).toBe(initial);
  expect((screen.getByRole('checkbox', { name: 'Select cluster Cluster 20' }) as HTMLInputElement).checked).toBe(true);
  expect((screen.getByRole('checkbox', { name: 'Select cluster Cluster 21' }) as HTMLInputElement).checked).toBe(false);
  expect(screen.queryByRole('button', { name: 'Load more' })).toBeNull();
  cleanup();
  show();
  await screen.findByText('Showing all 21');
  expect((screen.getByRole('checkbox', { name: 'Select cluster Cluster 20' }) as HTMLInputElement).checked).toBe(false);
}, 40_000);

it('filters zero online members and unscheduled clusters through the compact field panel', async () => {
  vi.mocked(getClusterList).mockResolvedValue({ code: 200, data: [
    { id: 1, name: 'Zero without schedule', agentCount: 1, onlineAgentCount: 0 },
    { id: 2, name: 'Unknown without schedule', agentCount: 1, onlineAgentCount: null },
    { id: 3, name: 'Zero scheduled', agentCount: 1, onlineAgentCount: 0,
      ruleSummary: { type: 'RULE', status: 'ENABLED', nextRefreshAt: '2026-12-09T11:00:00Z' } },
  ] } as never);
  show();
  await screen.findByRole('link', { name: 'Zero scheduled' });
  fireEvent.click(screen.getByRole('button', { name: en.security.console.filters }));
  fireEvent.click(screen.getByRole('button', { name: `Filter ${en.clusterCustomRule.members}` }));
  const members = within(await screen.findByRole('dialog'));
  fireEvent.change(members.getByRole('spinbutton', { name: 'Online members · Maximum' }), { target: { value: '0' } });
  fireEvent.click(members.getByRole('button', { name: 'Apply' }));
  expect(screen.queryByRole('link', { name: 'Unknown without schedule' })).toBeNull();
  expect(screen.getByRole('link', { name: 'Zero scheduled' })).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: `Filter ${en.clusterCustomRule.nextRefresh}` }));
  const refresh = within(await screen.findByRole('dialog'));
  fireEvent.click(refresh.getByRole('checkbox', { name: 'Unscheduled' }));
  fireEvent.click(refresh.getByRole('button', { name: 'Apply' }));
  expect(screen.getByRole('link', { name: 'Zero without schedule' })).toBeTruthy();
  expect(screen.queryByRole('link', { name: 'Zero scheduled' })).toBeNull();
  showTable();
  expect(screen.getByText('1 total')).toBeTruthy();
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
