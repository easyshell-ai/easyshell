import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import SessionShellInline from './SessionShellInline';

const getChatTrace = vi.fn();
const getChildChatSessions = vi.fn();
const getShellInvocations = vi.fn();

vi.mock('react-i18next', () => ({
  useTranslation: () => ({ t: (key: string) => key, i18n: { language: 'zh-CN' } }),
}));
vi.mock('../../../api/ai', () => ({
  getChatTrace: (...args: unknown[]) => getChatTrace(...args),
  getChildChatSessions: (...args: unknown[]) => getChildChatSessions(...args),
}));
vi.mock('../../../api/shellInvocations', () => ({
  getShellInvocations: (...args: unknown[]) => getShellInvocations(...args),
}));
vi.mock('../../../api/task', () => ({
  getTaskDetail: vi.fn(async () => ({ code: 200, data: {
    task: { id: 'repair' }, confirmation: { id: 'signed', status: 'pending', confirmable: true,
      scriptPreview: 'check service', targets: [{ agentId: 'host-1' }] },
  } })),
}));

beforeEach(() => {
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  getShellInvocations.mockResolvedValue({ code: 404 });
});

afterEach(() => {
  cleanup();
  vi.useRealTimers();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  vi.clearAllMocks();
});

describe('SessionShellInline', () => {
  it('uses known child metadata without polling all sessions or restarting on each workspace snapshot', async () => {
    vi.useFakeTimers();
    getChatTrace.mockResolvedValue({ code: 200, data: [] });
    const parent = { sessionId: 'known', parentSessionId: null, workspaceClusterId: null, runId: null, runStatus: 'IDLE' as const,
      finalized: true, statusVersion: 0, active: false, activeDescendantCount: 0, aggregateRunStatus: 'IDLE' as const };
    const child = { id: 'known-child', parentSessionId: 'known', title: 'Child', provider: '', messageCount: 0, createdAt: '', updatedAt: '' };
    const panel = () => <SessionShellInline sessionId="known" approvals={[]} approvalLoading={false} sessions={[child]}
      workspaceStatus={{ serverTime: '', sessions: [parent, { ...parent, sessionId: child.id, parentSessionId: 'known' }] }}
      onApprove={vi.fn()} onReject={vi.fn()} />;
    const view = render(panel());
    await act(() => vi.advanceTimersByTimeAsync(5000));
    view.rerender(panel());
    await act(() => vi.advanceTimersByTimeAsync(10000));
    expect(getChildChatSessions).not.toHaveBeenCalled();
    expect(getChatTrace.mock.calls).toEqual([['known'], ['known-child'], ['known'], ['known-child']]);
  });

  it('suspends hidden reads and discards the old child list before starting any child requests', async () => {
    vi.useFakeTimers();
    const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(true);
    let release!: () => void;
    getChildChatSessions.mockImplementationOnce(() => new Promise(resolve => {
      release = () => resolve({ code: 200, data: [{ id: 'late-child' }] });
    })).mockResolvedValue({ code: 200, data: [] });
    getChatTrace.mockResolvedValue({ code: 200, data: [] });
    const view = render(<SessionShellInline sessionId="suspended" approvals={[]} approvalLoading={false}
      onApprove={vi.fn()} onReject={vi.fn()} />);
    await act(() => vi.advanceTimersByTimeAsync(30000));
    expect(getChatTrace).not.toHaveBeenCalled();
    hidden.mockReturnValue(false);
    fireEvent(document, new Event('visibilitychange'));
    expect(getChatTrace).toHaveBeenCalledOnce();
    hidden.mockReturnValue(true);
    fireEvent(document, new Event('visibilitychange'));
    hidden.mockReturnValue(false);
    fireEvent(document, new Event('visibilitychange'));
    fireEvent(document, new Event('visibilitychange'));
    await act(async () => { release(); });
    expect(getShellInvocations).not.toHaveBeenCalled();
    expect(getChatTrace.mock.calls).toEqual([['suspended'], ['suspended']]);
    view.unmount();
    await act(() => vi.advanceTimersByTimeAsync(30000));
    expect(getChildChatSessions).toHaveBeenCalledTimes(2);
  });

  it('renders two same-name child calls from the projection and de-duplicates exact trace IDs', async () => {
    getChildChatSessions.mockResolvedValue({ code: 200, data: [{ id: 'child-1', title: 'Child', agentName: 'operations' }] });
    getShellInvocations.mockResolvedValue({ code: 200, data: [
      { invocationId: 'shell-1', toolName: 'executeScript', command: 'echo first',
        executionStatus: 'SUCCESS', receiptAvailable: true, dispatchedTaskId: 'task_521f62988efd41a9' },
      { invocationId: 'shell-2', toolName: 'executeScript', command: 'echo second',
        executionStatus: 'REJECTED', approvalStatus: 'rejected', receiptAvailable: false },
    ] });
    getChatTrace.mockImplementation(async (id: string) => ({ code: 200, data: id === 'child-1' ? [
      { id: 1, iteration: 2, role: 'tool_call', invocationId: 'shell-1', toolName: 'executeScript' },
      { id: 2, iteration: 2, role: 'tool_call', invocationId: 'shell-2', toolName: 'executeScript' },
    ] : [] }));

    const view = render(
      <SessionShellInline
        sessionId="projection-parent"
        approvals={[]}
        approvalLoading={false}
        onApprove={vi.fn()}
        onReject={vi.fn()}
      />,
    );

    expect(view.container.querySelector('.ant-spin')).toBeNull();
    const first = (await screen.findByText('echo first')).closest<HTMLElement>('.workspace-shell-item')!;
    const second = screen.getByText('echo second').closest<HTMLElement>('.workspace-shell-item')!;
    expect(within(first).getByText('workspace.shellStatus.success')).toBeTruthy();
    expect(within(first).getByRole('link').getAttribute('href')).toBe('/task?taskId=task_521f62988efd41a9');
    expect(within(second).getByText('workspace.shellStatus.rejected')).toBeTruthy();
    expect(within(second).queryByRole('link')).toBeNull();
    expect(screen.getByText('workspace.commandsTab 2')).toBeTruthy();
  });

  it('keeps both ambiguous legacy calls unknown and never links a task from result text', async () => {
    getChildChatSessions.mockResolvedValue({ code: 200, data: [] });
    getChatTrace.mockResolvedValue({ code: 200, data: [
      ...['echo first legacy', 'echo second legacy'].map((scriptContent, id) => ({
        id, iteration: 2, role: 'tool_call', toolName: 'executeScript', toolArgs: JSON.stringify({ scriptContent }),
      })),
      { id: 2, iteration: 2, role: 'tool_result', toolName: 'executeScript',
        toolResult: JSON.stringify({ status: 'DISPATCHED', taskId: 'task_521f62988efd41a9' }) },
      { id: 3, iteration: 2, role: 'tool_result', toolName: 'executeScript',
        toolResult: 'task_07b74b4846e14f4c' },
    ] });
    render(<SessionShellInline sessionId="legacy-parent" approvals={[]} approvalLoading={false}
      onApprove={vi.fn()} onReject={vi.fn()} />);
    expect(await screen.findByText('workspace.commandsTab 2')).toBeTruthy();
    expect(screen.getAllByText('workspace.shellStatus.unknown')).toHaveLength(2);
    expect(screen.queryByRole('link')).toBeNull();
  });

  it('uses the saved approval id for one legacy segment without changing its same-name sibling', async () => {
    getChildChatSessions.mockResolvedValue({ code: 200, data: [] });
    getChatTrace.mockResolvedValue({ code: 200, data: [] });
    render(<SessionShellInline sessionId="legacy-segments" approvals={[]} approvalLoading={false}
      onApprove={vi.fn()} onReject={vi.fn()} completeMessages
      approvalHistory={[{ taskId: 'approval-id', state: 'SUCCESS', approvalStatus: 'approved', dispatchedTaskId: 'real-task' }]}
      messages={[{ id: 1, sessionId: 'legacy-segments', role: 'assistant', content: 'Done', createdAt: '2026-11-01T12:00:00Z',
        segments: [
          { kind: 'tool', toolName: 'executeScript', toolCallId: 'old-a', toolArgs: '{"command":"echo approved"}',
            approvalTaskId: 'approval-id' },
          { kind: 'tool', toolName: 'executeScript', toolCallId: 'old-b', toolArgs: '{"command":"echo unlinked"}',
            toolResult: '{"taskId":"real-task","status":"SUCCESS"}' },
        ],
      }]} />);
    const approved = (await screen.findByText('echo approved')).closest<HTMLElement>('.workspace-shell-item')!;
    const unlinked = screen.getByText('echo unlinked').closest<HTMLElement>('.workspace-shell-item')!;
    expect(within(approved).getByRole('link').getAttribute('href')).toBe('/task?taskId=real-task');
    expect(within(unlinked).getByText('workspace.shellStatus.unknown')).toBeTruthy();
    expect(within(unlinked).queryByRole('link')).toBeNull();
  });

  it('ignores a stale trace when switching sessions while a load is pending', async () => {
    getChildChatSessions.mockResolvedValue({ code: 200, data: [] });
    let resolveOldTrace!: (value: unknown) => void;
    getChatTrace.mockImplementation((id: string) => id === 'before-switch' ? new Promise(resolve => {
      resolveOldTrace = resolve;
    }) : Promise.resolve({ code: 200, data: [{
      id: 2, role: 'tool_call', toolName: 'executeScript', toolArgs: '{"command":"echo current"}',
    }] }));
    const props = { approvals: [], approvalLoading: false, onApprove: vi.fn(), onReject: vi.fn() };
    const view = render(<SessionShellInline sessionId="before-switch" {...props} />);
    await act(async () => {});
    expect(getChatTrace).toHaveBeenCalledWith('before-switch');
    view.rerender(<SessionShellInline sessionId="after-switch" {...props} />);
    expect(await screen.findByText('echo current')).toBeTruthy();
    await act(async () => resolveOldTrace({ code: 200, data: [{
      id: 1, role: 'tool_call', toolName: 'executeScript', toolArgs: '{"command":"echo stale"}',
    }] }));
    expect(screen.queryByText('echo stale')).toBeNull();
  });

  it('keeps terminal approvals out of the pending dock', async () => {
    getChildChatSessions.mockResolvedValue({ code: 200, data: [] });
    getChatTrace.mockResolvedValue({ code: 200, data: [] });
    const pending = { id: 'task-pending', name: 'pending command', canConfirm: true, approvalStatus: 'pending' };
    const terminal = { id: 'task-done', name: 'already approved', canConfirm: false, approvalStatus: 'approved' };
    render(
      <SessionShellInline
        sessionId="parent-1"
        approvals={[pending, terminal] as never}
        approvalLoading={false}
        onApprove={vi.fn()}
        onReject={vi.fn()}
      />,
    );
    fireEvent.click(await screen.findByText('workspace.approvalsTab 1'));
    await waitFor(() => expect(screen.getByText('pending command')).toBeTruthy());
    expect(screen.queryByText('already approved')).toBeNull();
  });

  it('keeps only applicable decisions on the inline incident approval and rejects the original task', async () => {
    getChildChatSessions.mockResolvedValue({ code: 200, data: [] });
    getChatTrace.mockResolvedValue({ code: 200, data: [] });
    const approval = { id: 'incident-task', sessionId: 'incident', name: 'Recovery', opsSession: 'INCIDENT' as const,
      approvalStatus: 'pending', eligible: true, canConfirm: false };
    const onReject = vi.fn();
    render(<SessionShellInline sessionId={approval.sessionId} approvals={[approval]} approvalLoading={false}
      onApprove={vi.fn()} onAlwaysApprove={vi.fn()} onReject={onReject} />);
    fireEvent.click(await screen.findByText('workspace.approvalsTab 1'));
    const card = within((await screen.findByText(approval.name)).closest<HTMLElement>('.workspace-approval-card')!);
    expect(card.queryByRole('button', { name: 'aiOps.alwaysAllow' })).toBeNull();
    expect(card.getByRole<HTMLButtonElement>('button', { name: 'aiOps.allowOnce' }).disabled).toBe(true);
    fireEvent.click(card.getByRole('button', { name: 'workspace.reject' }));
    expect(onReject).toHaveBeenCalledExactlyOnceWith(approval.id);
  });

  it('distinguishes reviewed repair reuse from a blocked repair and its read-only receipt', async () => {
    getChildChatSessions.mockResolvedValue({ code: 200, data: [] });
    getChatTrace.mockResolvedValue({ code: 200, data: [] });
    const repair = { id: 'repair', sessionId: 'incident', name: 'Repair', source: 'ai_ops', eligible: true, confirmationId: 'signed',
      approvalStatus: 'pending', canConfirm: true };
    const blocked = { ...repair, id: 'high', name: 'Other repair', eligible: false, riskLevel: 'HIGH',
      repairReuseBlock: 'RISK_NOT_REUSABLE' as const };
    const onAlwaysApprove = vi.fn();
    const onApprove = vi.fn();
    render(<SessionShellInline sessionId={repair.sessionId} approvals={[repair, blocked]} approvalLoading={false}
      approvalHistory={[{ taskId: 'old', name: 'Old repair', state: 'SUCCESS', approvalStatus: 'approved',
        source: 'ai_ops', repairReuseBlock: 'RISK_NOT_REUSABLE' }]}
      onApprove={onApprove} onAlwaysApprove={onAlwaysApprove} onReject={vi.fn()} />);
    fireEvent.click(await screen.findByText('workspace.approvalsTab 3'));
    const card = (name: string) => within(screen.getByText(name).closest<HTMLElement>('.workspace-approval-card')!);
    const always = (name: string) => card(name).getByRole<HTMLButtonElement>('button', { name: 'aiOps.alwaysAllow' });
    expect(always(blocked.name).disabled).toBe(true);
    const reason = 'aiOps.repairReuseBlock.RISK_NOT_REUSABLE';
    expect(always(blocked.name).getAttribute('aria-describedby')).toBe(card(blocked.name).getByText(reason).id);
    const receipt = within(screen.getByText('Old repair').closest<HTMLElement>('.workspace-shell-item')!);
    expect(receipt.getByText(reason)).toBeTruthy();
    expect(receipt.queryByRole('button')).toBeNull();
    fireEvent.click(card(blocked.name).getByRole('button', { name: 'aiOps.allowOnce' }));
    expect(onApprove).toHaveBeenCalledExactlyOnceWith(blocked.id);
    fireEvent.click(always(repair.name));
    const dialog = within(screen.getByRole('dialog'));
    expect(await dialog.findByText('check service')).toBeTruthy();
    expect(onAlwaysApprove).not.toHaveBeenCalled();
    const confirm = dialog.getByRole<HTMLButtonElement>('button', { name: 'common.confirm' });
    await waitFor(() => expect(confirm.disabled).toBe(false));
    fireEvent.click(confirm);
    expect(onAlwaysApprove).toHaveBeenCalledExactlyOnceWith(repair.id);
  });

  it('renders one pending approval card per task even when the server projection duplicates it', async () => {
    getChildChatSessions.mockResolvedValue({ code: 200, data: [] });
    getChatTrace.mockResolvedValue({ code: 200, data: [] });
    const approval = {
      id: 'task-duplicate', name: 'echo duplicate', canConfirm: true,
      approvalStatus: 'pending', confirmationStatus: 'PENDING',
    };
    render(
      <SessionShellInline
        sessionId="parent-1"
        approvals={[approval, { ...approval }] as never}
        approvalLoading={false}
        onApprove={vi.fn()}
        onReject={vi.fn()}
      />,
    );
    fireEvent.click(await screen.findByText('workspace.approvalsTab 1'));
    await waitFor(() => expect(screen.getAllByText('echo duplicate')).toHaveLength(1));
  });
});
