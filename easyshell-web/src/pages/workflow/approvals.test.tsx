import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { renderWorkflow as render } from './renderWorkflow';
import { getSessionEpoch } from '../../api/request';
import { VerifiedSessionContext } from '../../contexts/verifiedSession';
import i18next from 'i18next';
import { initReactI18next } from 'react-i18next';
import enUS from '../../i18n/locales/en-US.json';
import { cleanupSystemTest } from '../system/cleanupSystemTest';

vi.mock('./api', () => ({ getWorkflowApprovals: vi.fn(), decideWorkflowApproval: vi.fn() }));
import WorkflowApprovalsPage from './approvals';
import { decideWorkflowApproval, getWorkflowApprovals } from './api';

i18next.use(initReactI18next).init({ resources: { 'en-US': { translation: enUS } }, lng: 'en-US', interpolation: { escapeValue: false } });
const restricted = { id: 1, status: 'pending', expiresAt: null, canReject: true, canApprove: false, title: 'secret title', detail: { secret: 'secret detail' }, riskLevel: 'LOW' };
const full = { id: 2, status: 'pending', canApprove: true, canReject: true, title: 'Visible title', runId: 'run-2', nodeType: 'approval', nodeKey: 'node', detail: { note: 'visible detail' }, riskLevel: 'HIGH', createdAt: '' };

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: (media: string) => ({ matches: false, media, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {}, dispatchEvent: () => false }) });
  (window as unknown as { ResizeObserver: unknown }).ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
beforeEach(() => { vi.resetAllMocks(); });
afterEach(cleanupSystemTest);

describe('workflow approval visibility', () => {
  it('ignores a late result after the verified account changes', async () => {
    let resolve!: (value: never) => void;
    vi.mocked(getWorkflowApprovals).mockReturnValueOnce(new Promise(done => { resolve = done; }))
      .mockResolvedValue({ code: 200, data: [{ ...full, title: 'Current account' }] } as never);
    const loaded = vi.fn();
    const inbox = (userId: number) => <VerifiedSessionContext.Provider value={{ userId, epoch: getSessionEpoch() }}>
      <WorkflowApprovalsPage embedded onListLoaded={loaded} />
    </VerifiedSessionContext.Provider>;
    const view = render(inbox(1));
    await waitFor(() => expect(getWorkflowApprovals).toHaveBeenCalledTimes(1));
    view.rerender(inbox(2));
    await screen.findByText('Current account');
    await act(async () => resolve({ code: 200, data: [full] } as never));
    expect(loaded).toHaveBeenCalledTimes(1);
    expect(screen.queryByText(full.title)).toBeNull();
  });

  it('keeps a decision locked across reads and defers reconciliation while its tab is inactive', async () => {
    let resolve!: (value: never) => void;
    vi.mocked(getWorkflowApprovals).mockResolvedValue({ code: 200, data: [full] } as never);
    vi.mocked(decideWorkflowApproval).mockReturnValue(new Promise(done => { resolve = done; }));
    const loaded = vi.fn();
    const tab = (active: boolean) => <WorkflowApprovalsPage embedded active={active} onListLoaded={loaded} />;
    const view = render(tab(true));
    fireEvent.click(within((await screen.findByText(full.title)).closest('tr')!).getByRole('button', { name: i18next.t('common.detail') }));
    const approve = within(await screen.findByRole('dialog')).getByRole('button', { name: i18next.t('workflow.approval.approve') });
    fireEvent.click(approve);
    fireEvent.click(screen.getByRole('button', { name: name => name.endsWith(i18next.t('common.refresh')) }));
    await waitFor(() => expect(loaded).toHaveBeenCalledTimes(2));
    expect(approve).toHaveProperty('disabled', true);
    view.rerender(tab(false));
    await act(async () => resolve({ code: 200 } as never));
    expect(getWorkflowApprovals).toHaveBeenCalledTimes(2);
    expect(loaded).toHaveBeenCalledTimes(2);
    view.rerender(tab(true));
    await waitFor(() => expect(loaded).toHaveBeenCalledTimes(3));
    expect(decideWorkflowApproval).toHaveBeenCalledTimes(1);
  });

  it('keeps details readable independently from explicit action capabilities', async () => {
    vi.mocked(getWorkflowApprovals).mockResolvedValue({ code: 200, data: [restricted, full] } as never);
    vi.mocked(decideWorkflowApproval).mockResolvedValue({ code: 200 } as never);
    render(<WorkflowApprovalsPage />);
    const restrictedRow = (await screen.findByText(i18next.t('workflow.approval.missingContext'))).closest('tr')!;
    expect(within(restrictedRow).queryByText('secret title')).toBeNull();
    expect(within(restrictedRow).getByText('LOW')).toBeTruthy();
    expect((within(restrictedRow).getByRole('button', { name: (name) => name.endsWith(i18next.t('workflow.approval.approve')) }) as HTMLButtonElement).disabled).toBe(true);
    expect((within(restrictedRow).getByRole('button', { name: i18next.t('common.detail') }) as HTMLButtonElement).disabled).toBe(false);
    fireEvent.click(within(restrictedRow).getByRole('button', { name: (name) => name.endsWith(i18next.t('workflow.approval.reject')) }));
    fireEvent.click(await screen.findByRole('button', { name: i18next.t('common.confirm') }));
    await waitFor(() => expect(decideWorkflowApproval).toHaveBeenCalledWith(1, { decision: 'rejected' }));
    await waitFor(() => expect(getWorkflowApprovals).toHaveBeenCalledTimes(2));
    await screen.findByText(i18next.t('workflow.approval.rejectSuccess'));
    const fullRow = screen.getByText('Visible title').closest('tr')!;
    expect(within(fullRow).getByText('HIGH')).toBeTruthy();
    fireEvent.click(within(fullRow).getByRole('button', { name: i18next.t('common.detail') }));
    expect(await screen.findByText(/visible detail/)).toBeTruthy();
  });

  it.each([{ code: 403 }, { code: 409 }, new Error('network')])('preserves context and other rows when a decision fails with %s', async (failure) => {
    vi.mocked(getWorkflowApprovals).mockResolvedValueOnce({ code: 200, data: [full, { ...full, id: 3, title: 'Other item' }] } as never).mockRejectedValue(new Error('refresh unavailable'));
    if (failure instanceof Error) vi.mocked(decideWorkflowApproval).mockRejectedValue(failure);
    else vi.mocked(decideWorkflowApproval).mockResolvedValue(failure as never);
    render(<WorkflowApprovalsPage />);
    fireEvent.click(within((await screen.findByText('Visible title')).closest('tr')!).getByRole('button', { name: (name) => name.endsWith(i18next.t('workflow.approval.approve')) }));
    fireEvent.click(within(await screen.findByRole('dialog')).getByRole('button', { name: i18next.t('workflow.approval.approve') }));
    await screen.findByText(i18next.t('workflow.approval.dataUnavailable'));
    expect(screen.getAllByText('Visible title').length).toBeGreaterThan(0);
    expect(screen.getByText('Other item')).toBeTruthy();
    expect((within(screen.getAllByText('Visible title').find(element => element.closest('tr'))!.closest('tr')!).getByRole('button', { name: name => name.endsWith(i18next.t('workflow.approval.approve')) }) as HTMLButtonElement).disabled).toBe(true);
  });
  it('fails closed for missing capability booleans without hiding detail', async () => {
    vi.mocked(getWorkflowApprovals).mockResolvedValue({ code: 200, data: [{ ...full, canApprove: undefined, canReject: undefined }] } as never);
    render(<WorkflowApprovalsPage />);
    const row = (await screen.findByText('Visible title')).closest('tr')!;
    expect((within(row).getByRole('button', { name: name => name.endsWith(i18next.t('workflow.approval.approve')) }) as HTMLButtonElement).disabled).toBe(true);
    fireEvent.click(within(row).getByRole('button', { name: i18next.t('common.detail') }));
    expect(await screen.findByText(/visible detail/)).toBeTruthy();
  });
  it('keeps successful decisions disabled if the authoritative refresh fails', async () => {
    vi.mocked(getWorkflowApprovals).mockResolvedValueOnce({ code: 200, data: [full] } as never).mockRejectedValue(new Error('offline'));
    vi.mocked(decideWorkflowApproval).mockResolvedValue({ code: 200 } as never);
    render(<WorkflowApprovalsPage />);
    fireEvent.click(within((await screen.findByText('Visible title')).closest('tr')!).getByRole('button', { name: name => name.endsWith(i18next.t('workflow.approval.approve')) }));
    const dialog = await screen.findByRole('dialog');
    fireEvent.click(within(dialog).getByRole('button', { name: i18next.t('workflow.approval.approve') }));
    await screen.findByText(i18next.t('workflow.approval.dataUnavailable'));
    expect((within(dialog).getByRole('button', { name: i18next.t('workflow.approval.approve') }) as HTMLButtonElement).disabled).toBe(true);
  });
});
