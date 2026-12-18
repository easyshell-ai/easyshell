import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { createMemoryRouter, RouterProvider } from 'react-router-dom';
import AiApproval from './approval';
import ApprovalCenter from '../approval';
import { getWorkflowApprovals } from '../workflow/api';
import { approveExecution, getPendingApprovals, rejectExecution } from '../../api/ai';
import { getTaskDetail } from '../../api/task';
import { getMe } from '../../api/auth';

vi.mock('../../api/ai', () => ({ getPendingApprovals: vi.fn(), approveExecution: vi.fn(), rejectExecution: vi.fn() }));
vi.mock('../../api/task', () => ({ getTaskDetail: vi.fn() }));
vi.mock('../../api/auth', () => ({ getMe: vi.fn() }));
vi.mock('../workflow/api', () => ({ getWorkflowApprovals: vi.fn(), decideWorkflowApproval: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
afterEach(() => { cleanup(); vi.resetAllMocks(); });

describe('approval center task links', () => {
  const task = { id: 'run+1', name: 'Scheduled run', approvalStatus: 'pending', riskLevel: 'HIGH', createdBy: 1 };
  const confirmation = { id: 'proof', status: 'pending', confirmable: true, submittedBy: 1 };
  const other = { ...task, id: 'run+10', name: 'Other run+1' };

  function openCenter(search: string) {
    vi.mocked(getMe).mockResolvedValue({ code: 200, data: { id: 1 } } as never);
    vi.mocked(getWorkflowApprovals).mockResolvedValue({ code: 200, data: [] } as never);
    const router = createMemoryRouter([{ path: '/approvals', element: <ApprovalCenter /> }], {
      initialEntries: [`/approvals${search}`],
    });
    render(<RouterProvider router={router} />);
    return router;
  }

  it('loads only the exact pending request beyond the history cap and resets to the ordinary inbox', async () => {
    const pending = [...Array.from({ length: 100 }, (_, i) => ({ ...other, id: `${other.id}-${i}` })), task];
    const history = { ...other, name: 'Previous decision', approvalStatus: 'approved' };
    vi.mocked(getPendingApprovals).mockImplementation(async status => ({ code: 200, data: status === 'pending' ? pending : [history] }) as never);
    vi.mocked(getTaskDetail).mockResolvedValue({ code: 200, data: { task, confirmation } } as never);
    const router = openCenter('?kind=task&taskId=run%2B1');
    await screen.findByText(task.name);
    expect(screen.getByRole('tab', { name: 'nav.task_confirmations' }).getAttribute('aria-selected')).toBe('true');
    expect(screen.getByText('hostDetail.taskId: run+1')).toBeTruthy();
    expect(screen.queryByText(other.name)).toBeNull();
    expect(getPendingApprovals).toHaveBeenCalledExactlyOnceWith('pending');
    expect(getWorkflowApprovals).not.toHaveBeenCalled();
    expect(getTaskDetail).toHaveBeenCalledExactlyOnceWith(task.id);
    expect(approveExecution).not.toHaveBeenCalled();
    expect(rejectExecution).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole('button', { name: 'common.reset' }));
    await screen.findByText(history.name);
    expect(router.state.location.search).toBe('?kind=task');
    expect(screen.getByLabelText('approval.searchPlaceholder')).toBeTruthy();
    expect(getPendingApprovals).toHaveBeenCalledTimes(2);
    expect(getPendingApprovals).toHaveBeenLastCalledWith('all');
    expect(getWorkflowApprovals).toHaveBeenCalledExactlyOnceWith('all');
    expect(getTaskDetail).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getByRole('button', { name: /common\.refresh/ }));
    await waitFor(() => expect(getWorkflowApprovals).toHaveBeenCalledTimes(2));
    expect(getPendingApprovals).toHaveBeenCalledTimes(3);
  });

  it.each(['run%2B1', '', 'run%2B10&taskId=another'])('never substitutes an unrelated task for taskId=%s', async value => {
    vi.mocked(getPendingApprovals).mockResolvedValue({ code: 200, data: [other] } as never);
    openCenter(`?taskId=${value}`);
    await screen.findByText('task.confirmation.unavailable');
    expect(screen.queryByText(other.name)).toBeNull();
    expect(screen.getByRole('button', { name: 'common.reset' })).toBeTruthy();
    expect(getTaskDetail).not.toHaveBeenCalled();
    expect(approveExecution).not.toHaveBeenCalled();
    expect(rejectExecution).not.toHaveBeenCalled();
  });

  it.each([
    { reason: 'mismatched task', data: { task: other, confirmation } },
    { reason: 'expired confirmation', data: { task, confirmation: { ...confirmation, status: 'expired', confirmable: false } } },
    { reason: 'missing submitter proof', data: { task, confirmation: { ...confirmation, submittedBy: null } } },
  ])('shows an unavailable review for $reason even if the pending list has a match', async ({ data }) => {
    vi.mocked(getPendingApprovals).mockResolvedValue({ code: 200, data: [other, task] } as never);
    vi.mocked(getTaskDetail).mockResolvedValue({ code: 200, data } as never);
    openCenter('?kind=task&taskId=run%2B1');
    await screen.findByText('task.confirmation.unavailable');
    expect(getTaskDetail).toHaveBeenCalledExactlyOnceWith(task.id);
    expect(screen.queryByText(other.name)).toBeNull();
    expect(screen.queryByRole('button', { name: /approval.approve|approval.reject/ })).toBeNull();
  });

  it('rechecks the submitter before approval and stays scoped when the proof changes', async () => {
    vi.mocked(getPendingApprovals).mockResolvedValue({ code: 200, data: [other, task] } as never);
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
});

describe('task risk confirmation eligibility', () => {
  it.each([
    ['HIGH', true, false], ['HIGH', false, true], ['BANNED', true, true],
  ])('risk %s confirmable=%s disables=%s', async (riskLevel, confirmable, disabled) => {
    vi.mocked(getMe).mockResolvedValue({ code: 200, data: { id: 1 } } as never);
    vi.mocked(getPendingApprovals).mockResolvedValue({ code: 200, data: [{ id: 'request', name: 'Request', riskLevel, approvalStatus: 'pending' }] } as never);
    vi.mocked(getTaskDetail).mockResolvedValue({ code: 200, data: { task: { riskLevel, createdBy: 1 }, confirmation: { confirmable, submittedBy: 1 } } } as never);
    render(<AiApproval />);
    await waitFor(() => expect(getTaskDetail).toHaveBeenCalledWith('request'));
    await waitFor(() => expect((screen.getByRole('button', { name: /approval.approve/ }) as HTMLButtonElement).disabled).toBe(disabled));
  });
  it.each([1, 2])('account %s reads frozen targets but only submitter can decide', async (id) => {
    vi.mocked(getMe).mockResolvedValue({ code: 200, data: { id } } as never);
    vi.mocked(getPendingApprovals).mockResolvedValue({ code: 200, data: [{ id: 'request', name: 'Request', riskLevel: 'HIGH', approvalStatus: 'pending', createdBy: 1 }] } as never);
    vi.mocked(getTaskDetail).mockResolvedValue({ code: 200, data: { task: { riskLevel: 'HIGH', createdBy: 1 }, confirmation: { confirmable: true, submittedBy: 1, targets: [{ agentId: 'frozen-host', generation: 7 }], timeoutSeconds: 90, scriptPreview: 'echo frozen-preview', expiresAt: '2026-11-12T12:00:00' } } } as never);
    render(<AiApproval />);
    await waitFor(() => expect(getTaskDetail).toHaveBeenCalledWith('request'));
    fireEvent.click(await screen.findByText('common.detail'));
    expect(await screen.findByText(/frozen-host/)).toBeTruthy();
    expect(screen.getByText(/approval.targetGeneration/)).toBeTruthy();
    await waitFor(() => expect((screen.getByRole('button', { name: /approval.approve/ }) as HTMLButtonElement).disabled).toBe(id !== 1));
    expect((screen.getByRole('button', { name: /approval.reject/ }) as HTMLButtonElement).disabled).toBe(id !== 1);
  });
  it('does not fan out per-task detail requests for history rows', async () => {
    vi.mocked(getMe).mockResolvedValue({ code: 200, data: { id: 1 } } as never);
    vi.mocked(getPendingApprovals).mockResolvedValue({
      code: 200,
      data: Array.from({ length: 100 }, (_, index) => ({
        id: `history-${index}`,
        name: `History ${index}`,
        riskLevel: 'HIGH',
        approvalStatus: 'approved',
        createdBy: 1,
      })),
    } as never);
    render(<AiApproval />);
    expect(await screen.findByText('History 0')).toBeTruthy();
    expect(getTaskDetail).not.toHaveBeenCalled();
  });

  it('keeps confirmation disabled when evidence cannot be loaded', async () => {
    vi.mocked(getMe).mockResolvedValue({ code: 200, data: { id: 1 } } as never);
    vi.mocked(getPendingApprovals).mockResolvedValue({ code: 200, data: [{ id: 'request', approvalStatus: 'pending', riskLevel: 'HIGH' }] } as never);
    vi.mocked(getTaskDetail).mockRejectedValue(new Error('offline'));
    render(<AiApproval />);
    await waitFor(() => expect(getTaskDetail).toHaveBeenCalled());
    expect((screen.getByRole('button', { name: /approval.approve/ }) as HTMLButtonElement).disabled).toBe(true);
  });
});
