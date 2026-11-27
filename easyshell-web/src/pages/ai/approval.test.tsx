import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import AiApproval from './approval';
import { getPendingApprovals } from '../../api/ai';
import { getTaskDetail } from '../../api/task';
import { getMe } from '../../api/auth';

vi.mock('../../api/ai', () => ({ getPendingApprovals: vi.fn(), approveExecution: vi.fn(), rejectExecution: vi.fn() }));
vi.mock('../../api/task', () => ({ getTaskDetail: vi.fn() }));
vi.mock('../../api/auth', () => ({ getMe: vi.fn() }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }) });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});
afterEach(() => { cleanup(); vi.resetAllMocks(); });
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
