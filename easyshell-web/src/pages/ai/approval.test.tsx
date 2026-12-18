import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { createMemoryRouter, RouterProvider } from 'react-router-dom';
import AiApproval from './approval';
import ApprovalCenter from '../approval';
import { getWorkflowApprovals } from '../workflow/api';
import { approveExecution, getPendingApprovals, rejectExecution } from '../../api/ai';
import { getTaskDetail } from '../../api/task';
import { clearSession, getSessionEpoch } from '../../api/request';
import { VerifiedSessionContext } from '../../contexts/verifiedSession';

vi.mock('../../api/ai', () => ({ getPendingApprovals: vi.fn(), approveExecution: vi.fn(), rejectExecution: vi.fn() }));
vi.mock('../../api/task', () => ({ getTaskDetail: vi.fn() }));
vi.mock('../workflow/api', () => ({ getWorkflowApprovals: vi.fn(), decideWorkflowApproval: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
afterEach(() => { cleanup(); vi.resetAllMocks(); });

function verified(children: React.ReactNode, userId = 1) {
  return <VerifiedSessionContext.Provider value={{ userId, epoch: getSessionEpoch() }}>{children}</VerifiedSessionContext.Provider>;
}

describe('approval center task links', () => {
  const task = { id: 'run+1', name: 'Scheduled run', approvalStatus: 'pending', riskLevel: 'HIGH', createdBy: 1 };
  const confirmation = { id: 'proof', status: 'pending', confirmable: true, submittedBy: 1 };
  const other = { ...task, id: 'run+10', name: 'Other run+1' };

  function openCenter(search: string) {
    vi.mocked(getWorkflowApprovals).mockResolvedValue({ code: 200, data: [] } as never);
    const router = createMemoryRouter([{ path: '/approvals', element: <ApprovalCenter /> }], {
      initialEntries: [`/approvals${search}`],
    });
    render(verified(<RouterProvider router={router} />));
    return router;
  }

  it('loads only the exact pending request beyond the history cap and resets to the ordinary inbox', async () => {
    const history = { ...other, name: 'Previous decision', approvalStatus: 'approved' };
    vi.mocked(getPendingApprovals).mockResolvedValue({ code: 200, data: [history] } as never);
    vi.mocked(getTaskDetail).mockResolvedValue({ code: 200, data: { task, confirmation } } as never);
    const router = openCenter('?kind=task&taskId=run%2B1');
    await screen.findByText(task.name);
    expect(screen.getByRole('tab', { name: 'nav.task_confirmations' }).getAttribute('aria-selected')).toBe('true');
    expect(screen.getByText('hostDetail.taskId: run+1')).toBeTruthy();
    expect(screen.queryByText(other.name)).toBeNull();
    expect(getPendingApprovals).not.toHaveBeenCalled();
    expect(getWorkflowApprovals).not.toHaveBeenCalled();
    expect(getTaskDetail).toHaveBeenCalledExactlyOnceWith(task.id, expect.any(AbortSignal));
    expect(approveExecution).not.toHaveBeenCalled();
    expect(rejectExecution).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole('button', { name: 'common.reset' }));
    await screen.findByText(history.name);
    expect(router.state.location.search).toBe('?kind=task');
    expect(screen.getByLabelText('approval.searchPlaceholder')).toBeTruthy();
    expect(getPendingApprovals).toHaveBeenCalledExactlyOnceWith('all', expect.any(AbortSignal));
    expect(getWorkflowApprovals).toHaveBeenCalledExactlyOnceWith('all');
    expect(getTaskDetail).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getByRole('button', { name: /common\.refresh/ }));
    await waitFor(() => expect(getWorkflowApprovals).toHaveBeenCalledTimes(2));
    expect(getPendingApprovals).toHaveBeenCalledTimes(2);
  });

  it.each(['run%2B1', '', 'run%2B10&taskId=another'])('never substitutes an unrelated task for taskId=%s', async value => {
    vi.mocked(getTaskDetail).mockResolvedValue({ code: 404 } as never);
    openCenter(`?taskId=${value}`);
    await screen.findByText('task.confirmation.unavailable');
    expect(screen.queryByText(other.name)).toBeNull();
    expect(screen.getByRole('button', { name: 'common.reset' })).toBeTruthy();
    expect(getTaskDetail).toHaveBeenCalledTimes(value === 'run%2B1' ? 1 : 0);
    expect(getPendingApprovals).not.toHaveBeenCalled();
    expect(approveExecution).not.toHaveBeenCalled();
    expect(rejectExecution).not.toHaveBeenCalled();
  });

  it.each([
    { reason: 'mismatched task', data: { task: other, confirmation } },
    { reason: 'expired confirmation', data: { task, confirmation: { ...confirmation, status: 'expired', confirmable: false } } },
    { reason: 'missing submitter proof', data: { task, confirmation: { ...confirmation, submittedBy: null } } },
  ])('shows an unavailable review for $reason', async ({ data }) => {
    vi.mocked(getTaskDetail).mockResolvedValue({ code: 200, data } as never);
    openCenter('?kind=task&taskId=run%2B1');
    await screen.findByText('task.confirmation.unavailable');
    expect(getTaskDetail).toHaveBeenCalledExactlyOnceWith(task.id, expect.any(AbortSignal));
    expect(screen.queryByText(other.name)).toBeNull();
    expect(screen.queryByRole('button', { name: /approval.approve|approval.reject/ })).toBeNull();
  });

  it('rechecks the submitter before approval and stays scoped when the proof changes', async () => {
    vi.mocked(getTaskDetail)
      .mockResolvedValueOnce({ code: 200, data: { task, confirmation } } as never)
      .mockResolvedValue({ code: 200, data: { task, confirmation: { ...confirmation, submittedBy: 2 } } } as never);
    openCenter('?kind=task&taskId=run%2B1');
    fireEvent.click(await screen.findByRole('button', { name: /approval.approve/ }));
    expect(approveExecution).not.toHaveBeenCalled();
    fireEvent.click(await screen.findByText('common.confirm'));
    await screen.findByText('#2');
    expect(approveExecution).not.toHaveBeenCalled();
    expect(screen.queryByText(other.name)).toBeNull();
    for (const button of screen.getAllByRole('button', { name: /approval.approve|approval.reject/ })) {
      expect((button as HTMLButtonElement).disabled).toBe(true);
    }
  });

  it.each(['inactive', 'account', 'replacement', 'double click'])('owns late decision preflight: %s', async mode => {
    type Review = Awaited<ReturnType<typeof getTaskDetail>>;
    let resolve!: (review: Review) => void;
    const pending = new Promise<Review>(done => { resolve = done; });
    const row = { ...task, confirmation };
    vi.mocked(getPendingApprovals).mockResolvedValue({ code: 200, data: [row] } as never);
    vi.mocked(getTaskDetail).mockReturnValue(pending);
    vi.mocked(approveExecution).mockResolvedValue({ code: 200 } as never);
    const view = render(verified(<AiApproval />));
    fireEvent.click(await screen.findByRole('button', { name: /approval.approve/ }));
    const confirm = await screen.findByText('common.confirm');
    fireEvent.click(confirm);
    if (mode === 'double click') fireEvent.click(confirm);
    expect(getTaskDetail).toHaveBeenCalledExactlyOnceWith(task.id, expect.any(AbortSignal));
    if (mode === 'inactive') view.rerender(verified(<AiApproval active={false} />));
    if (mode === 'account') act(() => clearSession());
    const proof = mode === 'replacement' ? { ...confirmation, id: 'new' } : confirmation;
    await act(async () => resolve({ code: 200, data: { task, confirmation: proof } } as never));
    expect(approveExecution).toHaveBeenCalledTimes(mode === 'double click' ? 1 : 0);
    expect(rejectExecution).not.toHaveBeenCalled();
  });
});

describe('task risk confirmation eligibility', () => {
  const task = { id: 'collector', approvalStatus: 'pending', source: 'ai_ops_collector',
    name: '[AI Ops recurring collection / Every 77s] Fake', riskLevel: 'HIGH' };
  const proof = { id: 'approval-1', status: 'pending', confirmable: true, source: task.source, submittedBy: 1,
    scriptPreview: 'printf 5', timeoutSeconds: 10, targets: [{ agentId: 'target', generation: 1 }],
    collector: { ruleName: 'Disk', intervalSeconds: 15 } };

  it('disables a collector with missing review facts without looking up individual inbox rows', async () => {
    vi.mocked(getPendingApprovals).mockResolvedValue({ code: 200, data: [
      { ...task, confirmation: { ...proof, collector: null } },
      { ...task, id: 'same-title', confirmation: proof },
    ] } as never);
    render(verified(<AiApproval />));
    await screen.findByText('Disk');
    const buttons = screen.getAllByRole<HTMLButtonElement>('button', { name: /aiOps.planView.approveCollector/ });
    expect(buttons.map(button => button.disabled)).toEqual([true, false]);
    expect(screen.queryByText(task.name)).toBeNull();
    expect(getTaskDetail).not.toHaveBeenCalled();
  });

  it('requires the same collector facts on the signed decision preflight', async () => {
    vi.mocked(getPendingApprovals).mockResolvedValue({ code: 200, data: [{ ...task, confirmation: proof }] } as never);
    vi.mocked(getTaskDetail).mockResolvedValue({ code: 200, data: { task, confirmation: {
      ...proof, collector: { ...proof.collector, intervalSeconds: 25 },
    } } } as never);
    render(verified(<AiApproval />));
    fireEvent.click(await screen.findByRole('button', { name: /aiOps.planView.approveCollector/ }));
    expect(await screen.findByText('aiOps.planView.frequency')).toBeTruthy();
    fireEvent.click(await screen.findByText('common.confirm'));
    await waitFor(() => expect(getPendingApprovals).toHaveBeenCalledTimes(2));
    expect(getTaskDetail).toHaveBeenCalledExactlyOnceWith(task.id, expect.any(AbortSignal));
    expect(approveExecution).not.toHaveBeenCalled();
  });

  it.each([
    ['HIGH', true, false], ['HIGH', false, true], ['BANNED', true, true],
  ])('risk %s confirmable=%s disables=%s', async (riskLevel, confirmable, disabled) => {
    vi.mocked(getPendingApprovals).mockResolvedValue({ code: 200, data: [{ id: 'request', name: 'Request', riskLevel,
      approvalStatus: 'pending', confirmation: { id: 'proof', status: 'pending', confirmable, submittedBy: 1 } }] } as never);
    render(verified(<AiApproval />));
    await waitFor(() => expect((screen.getByRole('button', { name: /approval.approve/ }) as HTMLButtonElement).disabled).toBe(disabled));
  });
  it.each([1, 2])('account %s reads frozen targets but only submitter can decide', async (id) => {
    const confirmation = { id: 'proof', status: 'pending', confirmable: true, submittedBy: 1,
      targets: [{ agentId: 'frozen-host', generation: 7 }], timeoutSeconds: 90,
      scriptPreview: 'echo frozen-preview', expiresAt: '2026-11-12T12:00:00' };
    vi.mocked(getPendingApprovals).mockResolvedValue({ code: 200, data: [{ id: 'request', name: 'Request',
      riskLevel: 'HIGH', approvalStatus: 'pending', createdBy: 1, confirmation }] } as never);
    render(verified(<AiApproval />, id));
    fireEvent.click(await screen.findByText('common.detail'));
    expect(await screen.findByText(/frozen-host/)).toBeTruthy();
    expect(screen.getByText(/approval.targetGeneration/)).toBeTruthy();
    await waitFor(() => expect((screen.getByRole('button', { name: /approval.approve/ }) as HTMLButtonElement).disabled).toBe(id !== 1));
    expect((screen.getByRole('button', { name: /approval.reject/ }) as HTMLButtonElement).disabled).toBe(id !== 1);
  });
  it('does not fan out per-task detail requests for history rows', async () => {
    vi.mocked(getPendingApprovals).mockResolvedValue({
      code: 200,
      data: Array.from({ length: 100 }, (_, index) => ({
        id: `history-${index}`,
        name: `History ${index}`,
        riskLevel: 'HIGH',
        approvalStatus: index % 2 ? 'pending' : 'approved',
        createdBy: 1,
      })),
    } as never);
    render(verified(<AiApproval />));
    expect(await screen.findByText('History 0')).toBeTruthy();
    expect(getTaskDetail).not.toHaveBeenCalled();
  });

  it('keeps confirmation disabled when evidence cannot be loaded', async () => {
    vi.mocked(getPendingApprovals).mockResolvedValue({ code: 200, data: [{ id: 'request', createdBy: 1, approvalStatus: 'pending', riskLevel: 'HIGH' }] } as never);
    render(verified(<AiApproval />));
    expect((await screen.findByRole('button', { name: /approval.approve/ }) as HTMLButtonElement).disabled).toBe(true);
    expect((screen.getByRole('button', { name: /approval.reject/ }) as HTMLButtonElement).disabled).toBe(true);
  });
});
