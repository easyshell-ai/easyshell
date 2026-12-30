import { afterEach, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { ApprovalCard, ApprovalInlineRow, ApprovalScriptDetails, ToolCallView } from './components';

const taskApiMocks = vi.hoisted(() => ({ getTaskDetail: vi.fn() }));
vi.mock('../../../api/task', () => ({ getTaskDetail: taskApiMocks.getTaskDetail }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
afterEach(() => { cleanup(); taskApiMocks.getTaskDetail.mockReset(); });
it('keeps approval separate from the outcome of a dispatched task', () => {
  const approved = { taskId: 'review', description: 'Disk', status: 'approved' as const, source: 'ai_chat' };
  const view = render(<ApprovalInlineRow approval={{ ...approved, taskState: 'SUCCESS' }} />);
  expect(screen.getByText('approval.filter.approved')).toBeTruthy();
  expect(screen.queryByText('workspace.shellStatus.success')).toBeNull();
  for (const [taskState, key] of [['DISPATCHED', 'workspace.dispatched'], ['FAILED', 'workspace.shellStatus.failed'],
    ['UNRECOGNIZED', 'workspace.shellStatus.unknown']]) {
    view.rerender(<ApprovalInlineRow approval={{ ...approved, dispatchedTaskId: 'exec', taskState }} />);
    expect(screen.getByText(key)).toBeTruthy();
    expect(screen.getByText('approval.filter.approved')).toBeTruthy();
  }
});
it('does not equate a result string with success', () => {
  render(<ToolCallView toolName="tool" toolArgs="{}" toolResult="error: failed" />);
  expect(screen.getByText('components.toolCall.received')).toBeTruthy();
  expect(document.querySelector('.anticon-check-circle')).toBeNull();
});
it('shows no-result for historical incomplete tool calls instead of a spinner', () => {
  render(<ToolCallView toolName="tool" toolArgs="{}" />);
  expect(screen.getByText('components.toolCall.noResult')).toBeTruthy();
  expect(document.querySelector('.anticon-spin')).toBeNull();
});
it('shows the verified execution state and receipt for old approved calls without a stored tool result', () => {
  render(<ToolCallView toolName="executeScript" toolArgs="{}" active
    approval={{ taskId: 'task-approval', status: 'approved', description: 'Shell check',
      dispatchedTaskId: 'task-exec', taskState: 'SUCCESS' }} />);
  expect(screen.queryByText('components.toolCall.noResult')).toBeNull();
  const execution = screen.getByRole('button', { name: /executeScript.*workspace\.shellStatus\.success/ });
  fireEvent.click(execution);
  expect(screen.getByRole('link', { name: /task-exec/ }).getAttribute('href')).toBe('/task?taskId=task-exec');
  expect(document.querySelector('.anticon-spin')).toBeNull();
});
it('lazily expands shell script details on pending confirmation cards and caches one-shot reads', async () => {
  taskApiMocks.getTaskDetail.mockResolvedValue({
    code: 200,
    data: {
      task: { id: 'task_shell_1', scriptContent: 'rm -rf /tmp/demo\ntoken=supersecret123', timeoutSeconds: 60 },
      jobs: [],
      confirmation: {
        id: 'conf-1',
        status: 'pending',
        dispatchedTaskId: null,
        expiresAt: '2026-11-24T13:00:00',
        confirmable: true,
        targets: [{ agentId: 'ag_host_1', generation: 2 }],
        scriptPreview: 'du -sh /var/log && rm -f /tmp/old.log',
        timeoutSeconds: 60,
      },
    },
  });
  render(<ApprovalCard
    approval={{ taskId: 'task_shell_1', description: '[AI] Clean logs', status: 'pending', canConfirm: true }}
    onApprove={vi.fn()}
    onReject={vi.fn()}
    loading={false}
  />);
  expect(taskApiMocks.getTaskDetail).not.toHaveBeenCalled();
  const toggle = screen.getByRole('button', { name: /approval\.col\.scriptContent/ });
  fireEvent.click(toggle);
  expect(await screen.findByText(/du -sh \/var\/log && rm -f \/tmp\/old\.log/)).toBeTruthy();
  expect(screen.getByText('ag_host_1')).toBeTruthy();
  expect(taskApiMocks.getTaskDetail).toHaveBeenCalledTimes(1);
  // Collapsing and reopening reuses the cached task detail without re-fetching.
  fireEvent.click(toggle);
  fireEvent.click(toggle);
  expect(taskApiMocks.getTaskDetail).toHaveBeenCalledTimes(1);
});

it('keeps a stale repair rejectable but disables both authorizations with a reason', () => {
  const onReject = vi.fn();
  render(<ApprovalCard approval={{ taskId: 'changed', description: 'Service', status: 'pending', source: 'ai_ops',
    canConfirm: false, repairReuseBlock: 'SCOPE_CHANGED' }} onApprove={vi.fn()} onReject={onReject} loading={false} />);
  expect(screen.getByRole<HTMLButtonElement>('button', { name: /aiOps.allowOnce/ }).disabled).toBe(true);
  expect(screen.getByRole<HTMLButtonElement>('button', { name: 'aiOps.alwaysAllow' }).disabled).toBe(true);
  expect(screen.getByText('aiOps.repairReuseBlock.SCOPE_CHANGED')).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: /components.approval.cancelExecute/ }));
  expect(onReject).toHaveBeenCalledExactlyOnceWith('changed');
});

it('rereads the signed scope for a grant and rejects a replaced confirmation despite a cached disclosure', async () => {
  const taskId = 'shared-task';
  const data = { task: { id: taskId }, confirmation: { id: 'first', confirmable: true, status: 'pending',
    targets: [{ agentId: 'host' }], scriptPreview: 'first preview' } };
  taskApiMocks.getTaskDetail.mockResolvedValueOnce({ code: 200, data })
    .mockResolvedValueOnce({ code: 200, data: { ...data, confirmation: { ...data.confirmation, id: 'replacement' } } });
  const view = render(<ApprovalScriptDetails taskId={taskId} />);
  fireEvent.click(screen.getByRole('button'));
  await screen.findByText('first preview');
  view.unmount();
  const onReady = vi.fn();
  render(<ApprovalScriptDetails taskId={taskId} review={{ confirmationId: 'first', onReady }} />);
  await screen.findByText('task.detailLoadFailed');
  expect(screen.queryByText('first preview')).toBeNull();
  expect(onReady).not.toHaveBeenCalledWith(true);
});
