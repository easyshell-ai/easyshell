import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import SessionShellInline from './SessionShellInline';

const getChatTrace = vi.fn();
const getChildChatSessions = vi.fn();
const getSessionApprovalHistory = vi.fn();
const getTaskDetail = vi.fn();

vi.mock('react-i18next', () => ({
  useTranslation: () => ({ t: (key: string) => key, i18n: { language: 'zh-CN' } }),
}));
vi.mock('../../../api/ai', () => ({
  getChatTrace: (...args: unknown[]) => getChatTrace(...args),
  getChildChatSessions: (...args: unknown[]) => getChildChatSessions(...args),
}));
vi.mock('../../../api/sessionApprovals', () => ({
  getSessionApprovalHistory: (...args: unknown[]) => getSessionApprovalHistory(...args),
}));
vi.mock('../../../api/task', () => ({
  getTaskDetail: (...args: unknown[]) => getTaskDetail(...args),
}));
vi.mock('./components', () => ({
  ApprovalScriptDetails: () => null,
}));

beforeEach(() => {
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
});

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  vi.clearAllMocks();
});

describe('SessionShellInline', () => {
  it('prefers DISPATCHED taskId over trailing NOT_EXECUTED, resolves live task status, and renders without Spin overlay', async () => {
    getChildChatSessions.mockResolvedValue({ code: 200, data: [{ id: 'child-1', title: 'Child', agentName: 'operations' }] });
    getSessionApprovalHistory.mockResolvedValue({ code: 200, data: [] });
    getChatTrace.mockImplementation(async (sessionId: string) => {
      if (sessionId === 'parent-1') return { code: 200, data: [] };
      return {
        code: 200,
        data: [
          {
            id: 1973,
            iteration: 2,
            role: 'tool_call',
            toolName: 'executeScript',
            toolArgs: JSON.stringify({ scriptContent: 'df -h /' }),
          },
          {
            id: 1974,
            iteration: 2,
            role: 'tool_result',
            toolName: 'executeScript',
            toolResult: JSON.stringify({
              status: 'DISPATCHED',
              taskId: 'task_521f62988efd41a9',
              confirmationTaskId: 'task_07b74b4846e14f4c',
            }),
          },
          {
            id: 1975,
            iteration: 2,
            role: 'tool_result',
            toolName: 'executeScript',
            toolResult: JSON.stringify({ status: 'NOT_EXECUTED', reason: 'WAITING_FOR_USER' }),
          },
        ],
      };
    });
    getTaskDetail.mockResolvedValue({
      code: 200,
      data: {
        task: { id: 'task_521f62988efd41a9', status: 2, scriptContent: 'df -h /' },
        jobs: [],
      },
    });

    const view = render(
      <SessionShellInline
        sessionId="parent-1"
        approvals={[]}
        approvalLoading={false}
        onApprove={vi.fn()}
        onReject={vi.fn()}
      />,
    );

    expect(view.container.querySelector('.ant-spin')).toBeNull();
    await waitFor(() => {
      expect(screen.getByText('df -h /')).toBeTruthy();
      expect(screen.getByText('workspace.shellStatus.success')).toBeTruthy();
    });
    expect(screen.queryByText('NOT_EXECUTED')).toBeNull();
    expect(screen.queryByText('DISPATCHED')).toBeNull();
  });

  it('keeps terminal approvals out of the pending dock', async () => {
    getChildChatSessions.mockResolvedValue({ code: 200, data: [] });
    getSessionApprovalHistory.mockResolvedValue({ code: 200, data: [] });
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

  it('renders one pending approval card per task even when the server projection duplicates it', async () => {
    getChildChatSessions.mockResolvedValue({ code: 200, data: [] });
    getSessionApprovalHistory.mockResolvedValue({ code: 200, data: [] });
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
