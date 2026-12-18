import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { I18nextProvider } from 'react-i18next';
import { createInstance } from 'i18next';
import en from '../../i18n/locales/en-US.json';
import ClusterMemberEditor from './ClusterMemberEditor';
import { addClusterAgents, getClusterDetail, removeClusterAgent } from '../../api/cluster';
import { getHostList } from '../../api/host';
import { getSessionEpoch } from '../../api/request';
import { VerifiedSessionContext } from '../../contexts/verifiedSession';
vi.mock('../../api/cluster', () => ({ addClusterAgents: vi.fn(), getClusterDetail: vi.fn(), removeClusterAgent: vi.fn() }));
vi.mock('../../api/host', () => ({ getHostList: vi.fn() }));
Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
const hosts = [{ id: 'a', hostname: 'Alpha', ip: '1' }, { id: 'b', hostname: 'Beta', ip: '2' }];
const detail = (id = 1, agents = [hosts[0]]) => ({ code: 200, data: { id, name: 'Cluster', agents } });
const i18n = createInstance();
await i18n.init({ lng: 'en-US', resources: { 'en-US': { translation: en } }, interpolation: { escapeValue: false } });
beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(getHostList).mockResolvedValue({ code: 200, data: hosts } as never);
  vi.mocked(getClusterDetail).mockResolvedValue(detail() as never);
});
afterEach(cleanup);
function show(id = 1, close = vi.fn(), reconciled = vi.fn()) {
  return render(<I18nextProvider i18n={i18n}><ClusterMemberEditor clusterId={id} onClose={close} onReconciled={reconciled} /></I18nextProvider>);
}
describe('authoritative member editor', () => {
  it('does not reconcile or close the next account’s editor when a write completes late', async () => {
    let finish!: (value: never) => void;
    vi.mocked(addClusterAgents).mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
    const close = vi.fn(), reconciled = vi.fn();
    const editor = (userId: number) => <VerifiedSessionContext.Provider value={{ userId, epoch: getSessionEpoch() }}>
      <I18nextProvider i18n={i18n}><ClusterMemberEditor clusterId={1} onClose={close} onReconciled={reconciled} /></I18nextProvider>
    </VerifiedSessionContext.Provider>;
    const view = render(editor(7));
    fireEvent.click(await screen.findByRole('checkbox', { name: 'Beta · 2' }));
    fireEvent.click(screen.getByRole('button', { name: /Save$/ }));
    expect(addClusterAgents).toHaveBeenCalledOnce();
    view.rerender(editor(8));
    const beta = await screen.findByRole('checkbox', { name: 'Beta · 2' }) as HTMLInputElement;
    expect(beta.checked).toBe(false);
    await act(async () => finish({ code: 200 } as never));
    expect(getClusterDetail).toHaveBeenCalledTimes(2);
    expect(reconciled).toHaveBeenCalledTimes(2);
    expect(close).not.toHaveBeenCalled();
    expect(beta.disabled).toBe(false);
  });

  it('rejects a stale reconciliation even if its roster matches the requested change', async () => {
    vi.mocked(addClusterAgents).mockResolvedValue({ code: 200 } as never);
    vi.mocked(getClusterDetail)
      .mockResolvedValueOnce({ code: 200, data: { ...detail().data, membershipRevision: 7 } } as never)
      .mockResolvedValueOnce({ code: 200, data: { ...detail(1, hosts).data, membershipRevision: 6 } } as never);
    const close = vi.fn(), reconciled = vi.fn();
    show(1, close, reconciled);
    fireEvent.click(await screen.findByRole('checkbox', { name: 'Beta · 2' }));
    fireEvent.click(screen.getByRole('button', { name: /Save$/ }));
    await screen.findByText(en.cluster.reconcileFailed);
    expect(reconciled).toHaveBeenCalledOnce();
    expect(close).not.toHaveBeenCalled();
  });
  it('shows a newly discovered member and its pending removal after reconciliation', async () => {
    const unknown = { id: 'c', hostname: 'Concurrent host', ip: '3' };
    vi.mocked(addClusterAgents).mockResolvedValue({ code: 500 } as never);
    vi.mocked(getClusterDetail).mockResolvedValueOnce(detail() as never).mockResolvedValue(detail(1, [...hosts, unknown]) as never);
    show();
    fireEvent.click(await screen.findByRole('checkbox', { name: 'Beta · 2' }));
    fireEvent.click(screen.getByRole('button', { name: /Save$/ }));
    expect(await screen.findByText('Remove: Concurrent host · 3')).toBeTruthy();
    expect(screen.getByRole('checkbox', { name: 'Concurrent host · 3' })).toBeTruthy();
  });
  it('captures the target and blocks a second submit while writes are pending', async () => {
    let resolve!: (value: never) => void;
    vi.mocked(addClusterAgents).mockReturnValue(new Promise(done => { resolve = done; }));
    vi.mocked(getClusterDetail).mockResolvedValueOnce(detail() as never).mockResolvedValue(detail(1, hosts) as never);
    show();
    fireEvent.click(await screen.findByRole('checkbox', { name: 'Beta · 2' }));
    const save = screen.getByRole('button', { name: /Save$/ });
    fireEvent.click(save); fireEvent.click(save);
    expect(addClusterAgents).toHaveBeenCalledExactlyOnceWith(1, ['b']);
    await act(async () => resolve({ code: 200 } as never));
  });
  it('preserves selected hosts hidden by search', async () => {
    show();
    await screen.findByText('Alpha · 1');
    fireEvent.change(screen.getByRole('textbox'), { target: { value: 'Beta' } });
    fireEvent.click(screen.getByRole('checkbox', { name: 'Beta · 2' }));
    fireEvent.change(screen.getByRole('textbox'), { target: { value: '' } });
    expect((screen.getByRole('checkbox', { name: 'Alpha · 1' }) as HTMLInputElement).checked).toBe(true);
    expect((screen.getByRole('checkbox', { name: 'Beta · 2' }) as HTMLInputElement).checked).toBe(true);
  });
  it('blocks saving after failed catalog load', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 500 } as never);
    show();
    await screen.findByText(en.cluster.membersLoadFailed);
    expect((screen.getByRole('button', { name: /Save$/ }) as HTMLButtonElement).disabled).toBe(true);
  });
  it('checks non-200 envelopes and blocks blind resubmit after failed reconciliation', async () => {
    vi.mocked(addClusterAgents).mockResolvedValue({ code: 500 } as never);
    vi.mocked(getClusterDetail).mockResolvedValueOnce(detail() as never).mockRejectedValue(new Error('offline'));
    const close = vi.fn(); show(1, close);
    fireEvent.click(await screen.findByRole('checkbox', { name: 'Beta · 2' }));
    fireEvent.click(screen.getByRole('button', { name: /Save$/ }));
    await screen.findByText(en.cluster.reconcileFailed);
    await waitFor(() => expect((screen.getByRole('button', { name: /Save$/ }) as HTMLButtonElement).disabled).toBe(true));
    expect(close).not.toHaveBeenCalled();
  });
  it('reconciles partial additions/removals, keeps intent and retries only unresolved changes', async () => {
    vi.mocked(addClusterAgents).mockResolvedValue({ code: 200 } as never);
    vi.mocked(removeClusterAgent).mockResolvedValue({ code: 500 } as never);
    vi.mocked(getClusterDetail).mockResolvedValueOnce(detail() as never).mockResolvedValue(detail(1, hosts) as never);
    show();
    fireEvent.click(await screen.findByRole('checkbox', { name: 'Alpha · 1' }));
    fireEvent.click(screen.getByRole('checkbox', { name: 'Beta · 2' }));
    fireEvent.click(await screen.findByRole('button', { name: /Save$/ }));
    await screen.findByText(en.cluster.partial);
    await waitFor(() => expect((screen.getByRole('button', { name: /Save$/ }) as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByRole('button', { name: /Save$/ }));
    await waitFor(() => expect(removeClusterAgent).toHaveBeenCalledTimes(2));
    expect(addClusterAgents).toHaveBeenCalledOnce();
  });
  it('ignores old-cluster loads when the target changes', async () => {
    let resolve!: (value: never) => void;
    vi.mocked(getClusterDetail).mockReturnValueOnce(new Promise(done => { resolve = done; })).mockResolvedValue(detail(2, [hosts[1]]) as never);
    const close = vi.fn(), reconciled = vi.fn();
    const view = show(1, close, reconciled);
    view.rerender(<I18nextProvider i18n={i18n}><ClusterMemberEditor clusterId={2} onClose={close} onReconciled={reconciled} /></I18nextProvider>);
    await screen.findByRole('checkbox', { name: 'Beta · 2' });
    await act(async () => resolve(detail() as never));
    expect((screen.getByRole('checkbox', { name: 'Beta · 2' }) as HTMLInputElement).checked).toBe(true);
    expect(reconciled).toHaveBeenCalledTimes(1);
  });

  it('shows a batch custom-field form, validates required values and sends shared values', async () => {
    const fields = [
      { id: 10, label: 'Environment', type: 'text', options: [], required: true, sortOrder: 0 },
      { id: 11, label: 'Tier', type: 'single_select', options: ['prod', 'test'], required: false, sortOrder: 1 },
      { id: 12, label: 'Tags', type: 'multi_select', options: ['a', 'b'], required: false, sortOrder: 2 },
    ];
    vi.mocked(getClusterDetail).mockResolvedValue({ code: 200, data: { id: 1, name: 'Cluster', agents: [hosts[0]], customFields: fields } } as never);
    show();
    fireEvent.click(await screen.findByRole('checkbox', { name: 'Beta · 2' }));
    expect(await screen.findByText('Values for new hosts')).toBeTruthy();
    expect(screen.getByText('These values apply to all 1 newly added hosts.')).toBeTruthy();
    expect(screen.getByLabelText('Environment')).toBeTruthy();
    expect(screen.getByLabelText('Tier')).toBeTruthy();
    expect(screen.getByLabelText('Tags')).toBeTruthy();
    fireEvent.click(screen.getByRole('button', { name: /Save$/ }));
    expect(await screen.findByText('Fill required fields: Environment')).toBeTruthy();
    expect(addClusterAgents).not.toHaveBeenCalled();
    fireEvent.change(screen.getByLabelText('Environment'), { target: { value: 'prod' } });
    fireEvent.click(screen.getByRole('button', { name: /Save$/ }));
    await waitFor(() => expect(addClusterAgents).toHaveBeenCalledWith(1, ['b'], { 10: 'prod' }));
  });
});
