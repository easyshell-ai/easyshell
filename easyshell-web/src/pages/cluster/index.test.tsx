import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { I18nextProvider } from 'react-i18next';
import { createInstance } from 'i18next';
import en from '../../i18n/locales/en-US.json';
import ClusterPage from './index';
import { createCluster, getClusterDetail, getClusterList } from '../../api/cluster';
vi.mock('../../api/cluster', () => ({ getClusterList: vi.fn(), getClusterDetail: vi.fn(), createCluster: vi.fn(), updateCluster: vi.fn(), deleteCluster: vi.fn(), addClusterAgents: vi.fn(), removeClusterAgent: vi.fn() }));
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
const i18n = createInstance();
await i18n.init({ lng: 'en-US', resources: { 'en-US': { translation: en } } });
beforeEach(() => { vi.resetAllMocks(); vi.mocked(getClusterList).mockResolvedValue({ code: 200, data: [{ id: 1, name: 'First', agentCount: 7 }, { id: 2, name: 'Second', agentCount: 3 }] } as never); });
afterEach(cleanup);
function show() { render(<I18nextProvider i18n={i18n}><ClusterPage /></I18nextProvider>); }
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
it('uses authoritative card counts without inferred health', async () => {
  show(); await screen.findByText('First');
  fireEvent.click(screen.getByText('Cards'));
  expect(screen.getByText('Host members (7)')).toBeTruthy();
  expect(screen.queryByText(/healthy/i)).toBeNull();
});
it('ignores stale details and never renders a failed detail as an empty cluster', async () => {
  let resolve!: (value: never) => void;
  vi.mocked(getClusterDetail).mockReturnValueOnce(new Promise(done => { resolve = done; })).mockResolvedValueOnce({ code: 500 } as never);
  show();
  fireEvent.click(await screen.findByRole('button', { name: /First$/ }));
  const drawer = screen.getByRole('dialog');
  fireEvent.click(within(drawer).getByRole('button', { name: 'Close' }));
  fireEvent.click(screen.getByRole('button', { name: /Second$/ }));
  await screen.findByText(en.cluster.detailLoadFailed);
  await act(async () => resolve({ code: 200, data: { id: 1, name: 'Wrong old cluster', agents: [] } } as never));
  expect(screen.queryByText('Wrong old cluster')).toBeNull();
  expect(screen.queryByText(en.cluster.noAgentsAssign)).toBeNull();
  expect((screen.getByRole('button', { name: /Assign Hosts/ }) as HTMLButtonElement).disabled).toBe(true);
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
it('renders cluster field definitions and member values in the detail drawer', async () => {
  vi.mocked(getClusterDetail).mockResolvedValue({ code: 200, data: {
    id: 1, name: 'First', agents: [{ id: 'a', hostname: 'Alpha', ip: '1', status: 1 }],
    customFields: [{ id: 10, label: 'Environment', type: 'text', options: [], required: true, sortOrder: 0 }],
    memberFieldValues: { a: { '10': 'production' } },
  } } as never);
  show();
  fireEvent.click(await screen.findByRole('button', { name: /First$/ }));
  expect(await screen.findByText('Environment')).toBeTruthy();
  expect(await screen.findByText('production')).toBeTruthy();
});
