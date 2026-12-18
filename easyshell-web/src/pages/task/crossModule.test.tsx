import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { message } from 'antd';
import { createMemoryRouter, MemoryRouter, Route, RouterProvider, Routes } from 'react-router-dom';
import i18next from 'i18next';
import { initReactI18next } from 'react-i18next';
import enUS from '../../i18n/locales/en-US.json';

vi.mock('../../api/task', () => ({ getTaskPage: vi.fn(), getTaskStats: vi.fn(async () => ({ code: 200, data: null })), getTaskDetail: vi.fn(), createTask: vi.fn(), submitTaskForApproval: vi.fn() }));
vi.mock('../../api/script', () => ({ getScriptList: vi.fn(), getScriptParameters: vi.fn() }));
vi.mock('../../api/host', () => ({ getHostList: vi.fn() }));
vi.mock('../../api/cluster', () => ({ getClusterList: vi.fn() }));
vi.mock('../../api/tag', () => ({ getTagList: vi.fn() }));
vi.mock('../workflow/api', () => ({ getWorkflowPage: vi.fn(), getWorkflowDetail: vi.fn(), getWorkflowVersion: vi.fn(), triggerWorkflowRun: vi.fn(), getWorkflowRuns: vi.fn() }));
vi.mock('@uiw/react-codemirror', () => ({ default: () => null }));

import TaskPage from './index';
import { clearSession } from '../../api/request';
import { getTaskDetail, getTaskPage } from '../../api/task';
import { getScriptList } from '../../api/script';
import { getHostList } from '../../api/host';
import { getClusterList } from '../../api/cluster';
import { getTagList } from '../../api/tag';
import { getWorkflowPage, getWorkflowDetail, getWorkflowVersion, triggerWorkflowRun } from '../workflow/api';

i18next.use(initReactI18next).init({ resources: { 'en-US': { translation: enUS } }, lng: 'en-US', interpolation: { escapeValue: false } });
const workflow = { id: 2, name: 'Owned workflow', status: 'published', currentVersionId: 42, currentVersion: 1 };
const definition = { schemaVersion: 1, nodes: [], edges: [], variables: { published_input: { type: 'string' } } };

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: (media: string) => ({ matches: false, media, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {}, dispatchEvent: () => false }) });
  (window as unknown as { ResizeObserver: unknown }).ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
  globalThis.ResizeObserver = (window as unknown as { ResizeObserver: typeof ResizeObserver }).ResizeObserver;
});
beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(getTaskPage).mockResolvedValue({ code: 200, data: { content: [], totalElements: 0, totalPages: 0, size: 20, number: 0 } } as never);
  vi.mocked(getScriptList).mockResolvedValue({ code: 200, data: [] } as never);
  vi.mocked(getHostList).mockResolvedValue({ code: 200, data: [] } as never);
  vi.mocked(getClusterList).mockResolvedValue({ code: 200, data: [] } as never);
  vi.mocked(getTagList).mockResolvedValue({ code: 200, data: [] } as never);
  vi.mocked(getWorkflowPage).mockResolvedValue({ code: 200, data: { content: [workflow, { ...workflow, id: 3, name: 'Other public' }], number: 0, size: 20, totalElements: 2 } } as never);
  vi.mocked(getWorkflowDetail).mockImplementation(async (id) => (id === 3 ? { code: 403 } : { code: 200, data: { workflow } }) as never);
  vi.mocked(getWorkflowVersion).mockResolvedValue({ code: 200, data: { id: 42, version: 1, definition } } as never);
  vi.mocked(triggerWorkflowRun).mockResolvedValue({ code: 200, data: { id: 'run-1' } } as never);
});

describe('global task targets', () => {
  const hosts = [{ id: 'yes', hostname: 'Allowed', ip: '1', status: 1 }, { id: 'no', hostname: 'View only', ip: '2', status: 1 }];

  it('offers all online hosts without ACL setup', async () => {
    vi.mocked(getHostList).mockResolvedValue({ code: 200, data: hosts } as never);
    showPage();
    fireEvent.click(screen.getByRole('button', { name: name => name.endsWith(i18next.t('task.composer.newTask')) }));
    fireEvent.mouseDown(screen.getByLabelText(i18next.t('task.scriptSource')));
    fireEvent.click(await screen.findByText(i18next.t('task.manualInput'), { selector: '.ant-select-item-option-content' }));
    fireEvent.change(screen.getByRole('textbox', { name: i18next.t('task.scriptContent') }), { target: { value: 'echo ok' } });
    fireEvent.click(screen.getByRole('button', { name: i18next.t('task.composer.next') }));
    await waitFor(() => expect(getHostList).toHaveBeenCalled());
    fireEvent.mouseDown(screen.getByLabelText(i18next.t('task.targetHost')));
    expect(await screen.findByText('View only (2)')).toBeTruthy();
    const available = screen.getByText('View only (2)').closest('.ant-select-item');
    expect(available?.classList.contains('ant-select-item-option-disabled')).toBe(false);
    expect(screen.getByText('Allowed (1)').closest('.ant-select-item')?.classList.contains('ant-select-item-option-disabled')).toBe(false);
  });

  it('blocks unavailable host catalogs and explains dynamic target identity validation', async () => {
    vi.mocked(getHostList).mockRejectedValue(new Error('offline'));
    showPage();
    fireEvent.click(screen.getByRole('button', { name: name => name.endsWith(i18next.t('task.composer.newTask')) }));
    await screen.findByText(i18next.t('task.composer.catalogFailed'));
    expect((screen.getByRole('button', { name: i18next.t('task.composer.next') }) as HTMLButtonElement).disabled).toBe(true);
  });

  it('retries failed host catalogs and excludes offline hosts', async () => {
    vi.mocked(getHostList).mockRejectedValueOnce(new Error('offline'))
      .mockResolvedValueOnce({ code: 200, data: [...hosts, { id: 'offline', hostname: 'Offline', ip: '3', status: 0 }] } as never);
    showPage();
    fireEvent.click(screen.getByRole('button', { name: name => name.endsWith(i18next.t('task.composer.newTask')) }));
    await screen.findByText(i18next.t('task.composer.catalogFailed'));
    fireEvent.click(screen.getByRole('button', { name: i18next.t('common.refresh') }));
    await waitFor(() => expect(getHostList).toHaveBeenCalledTimes(2));
    fireEvent.mouseDown(screen.getByLabelText(i18next.t('task.scriptSource')));
    fireEvent.click(await screen.findByText(i18next.t('task.manualInput'), { selector: '.ant-select-item-option-content' }));
    fireEvent.change(screen.getByRole('textbox', { name: i18next.t('task.scriptContent') }), { target: { value: 'echo ok' } });
    fireEvent.click(screen.getByRole('button', { name: i18next.t('task.composer.next') }));
    fireEvent.mouseDown(screen.getByLabelText(i18next.t('task.targetHost')));
    expect(await screen.findByText('Allowed (1)')).toBeTruthy();
    expect(screen.queryByText('Offline (3)')).toBeNull();
  });
});
afterEach(async () => {
  cleanup();
  // Ant Design's static messages live outside the React Testing Library root.
  await act(async () => message.destroy());
  if (document.querySelector('.ant-message-notice')) {
    await waitFor(() => expect(document.querySelector('.ant-message-fade-leave-active')).not.toBeNull());
    await act(async () => {
      document.querySelectorAll('.ant-message-notice').forEach((notice) => {
        fireEvent.animationEnd(notice);
        fireEvent.transitionEnd(notice);
      });
    });
    await waitFor(() => expect(document.querySelector('.ant-message-notice')).toBeNull());
  }
});

function showPage(path = '/task') {
  render(<MemoryRouter initialEntries={[path]}><Routes><Route path="/task" element={<TaskPage />} /><Route path="/workflow/run/:id" element={<div>run destination</div>} /></Routes></MemoryRouter>);
}

describe('task cross-module entry', () => {
  it('deduplicates visible refreshes and discards a late poll when the task changes', async () => {
    let resolve!: (value: never) => void;
    const detail = (id: string, name: string, status: number) => ({ code: 200, data: { task: { id, name, status }, jobs: [] } });
    vi.mocked(getTaskDetail).mockResolvedValueOnce(detail('a', 'Pending task', 7) as never)
      .mockReturnValueOnce(new Promise(done => { resolve = done; }))
      .mockResolvedValueOnce(detail('b', 'Current task', 2) as never);
    const router = createMemoryRouter([{ path: '/task', element: <TaskPage /> }], { initialEntries: ['/task?taskId=a'] });
    render(<RouterProvider router={router} />);
    await screen.findByText('Pending task');
    const refresh = screen.getByRole('button', { name: name => name.endsWith(i18next.t('task.refresh')) });
    fireEvent.click(refresh);
    fireEvent.click(refresh);
    fireEvent(document, new Event('visibilitychange'));
    expect(getTaskDetail).toHaveBeenCalledTimes(2);
    const signal = vi.mocked(getTaskDetail).mock.calls[1][1];
    await act(async () => { await router.navigate('/task?taskId=b'); });
    await screen.findByText('Current task');
    expect(signal?.aborted).toBe(true);
    await act(async () => resolve(detail('a', 'Late result', 2) as never));
    expect(screen.queryByText('Late result')).toBeNull();
    expect(screen.getByText('Current task')).toBeTruthy();
    expect(getTaskPage).toHaveBeenCalledOnce();
  });

  it('does not navigate on a workflow trigger receipt after an account switch', async () => {
    let resolve!: (value: never) => void;
    vi.mocked(triggerWorkflowRun).mockReturnValueOnce(new Promise(done => { resolve = done; }));
    showPage();
    fireEvent.click(screen.getByRole('button', { name: name => name.endsWith(i18next.t('task.runWorkflow')) }));
    const row = (await screen.findByText('Owned workflow')).closest('tr')!;
    fireEvent.click(within(row).getByRole('button', { name: i18next.t('workflow.trigger.action') }));
    const input = await screen.findByTestId('trigger-variable-published_input');
    fireEvent.click(within(input.closest('[role="dialog"]') as HTMLElement).getByRole('button', { name: i18next.t('workflow.trigger.submit') }));
    await waitFor(() => expect(triggerWorkflowRun).toHaveBeenCalledOnce());
    await act(async () => { clearSession(); });
    await act(async () => resolve({ code: 200, data: { id: 'previous-run' } } as never));
    expect(screen.queryByText('run destination')).toBeNull();
    expect(screen.queryByTestId('trigger-variable-published_input')).toBeNull();
    expect(screen.queryByText(i18next.t('workflow.trigger.success'))).toBeNull();
  });

  it('keeps UNKNOWN readable and queryable until a trusted late result resolves it', async () => {
    vi.mocked(getTaskDetail).mockResolvedValueOnce({ code: 200, data: { task: { id: 'unknown', name: 'Unresolved dispatch', status: 7 }, jobs: [{ id: 'job', taskId: 'unknown', agentId: 'host', status: 6 }] } } as never)
      .mockResolvedValue({ code: 200, data: { task: { id: 'unknown', name: 'Resolved dispatch', status: 2 }, jobs: [{ id: 'job', taskId: 'unknown', agentId: 'host', status: 2 }] } } as never);
    showPage('/task?taskId=unknown');
    expect(await screen.findByText(i18next.t('task.unknownHint'))).toBeTruthy();
    expect(screen.getAllByText(i18next.t('status.task.unknown')).length).toBeGreaterThan(1);
    fireEvent.click(screen.getByRole('button', { name: name => name.endsWith(i18next.t('task.refresh')) }));
    expect(await screen.findByText('Resolved dispatch')).toBeTruthy();
    expect(screen.queryByText(i18next.t('task.unknownHint'))).toBeNull();
    expect(getTaskDetail).toHaveBeenCalledTimes(2);
  });
  it('rejects a detail response for a different task ID', async () => {
    vi.mocked(getTaskDetail).mockResolvedValue({ code: 200, data: { task: { id: 'wrong', name: 'Wrong detail', status: 2 }, jobs: [] } } as never);
    showPage('/task?taskId=requested');
    await waitFor(() => expect(getTaskDetail).toHaveBeenCalledWith('requested', expect.any(AbortSignal)));
    await screen.findByText(i18next.t('task.detailLoadFailed'));
    expect(screen.queryByText('Wrong detail')).toBeNull();
  });
  it('carries the pending task ID, not the confirmation ID, to the task review tab', async () => {
    const id = 'scheduled+run&1';
    vi.mocked(getTaskDetail).mockResolvedValue({ code: 200, data: {
      task: { id, name: 'Scheduled run', status: 6, approvalStatus: 'pending' }, jobs: [],
      confirmation: { id: 'confirmation-1', status: 'pending', confirmable: true, expiresAt: '2030-01-01T00:00:00' },
    } } as never);
    const router = createMemoryRouter([
      { path: '/task', element: <TaskPage /> },
      { path: '/approvals', element: <div>Approval center</div> },
    ], { initialEntries: [`/task?taskId=${encodeURIComponent(id)}`] });
    render(<RouterProvider router={router} />);
    fireEvent.click(await screen.findByRole('button', { name: i18next.t('task.confirmation.review') }));
    await screen.findByText('Approval center');
    expect(router.state.location.search).toBe('?kind=task&taskId=scheduled%2Brun%261');
  });
  it('shows a confirmed request and opens its actual dispatched task', async () => {
    vi.mocked(getTaskDetail).mockResolvedValueOnce({ code: 200, data: { task: { id: 'request-1', name: 'Risk request', status: 0 }, jobs: [], confirmation: { id: 'c1', status: 'consumed', dispatchedTaskId: 'actual-1', expiresAt: '2026-11-12T12:00:00', confirmable: false } } } as never)
      .mockResolvedValue({ code: 200, data: { task: { id: 'actual-1', name: 'Real dispatch', status: 2 }, jobs: [] } } as never);
    showPage('/task?taskId=request-1');
    fireEvent.click(await screen.findByRole('button', { name: i18next.t('task.confirmation.openDispatched') }));
    await waitFor(() => expect(getTaskDetail).toHaveBeenCalledWith('actual-1', expect.any(AbortSignal)));
    expect(await screen.findByText('Real dispatch')).toBeTruthy();
  });

  it('shows expired confirmation without an actionable confirmation button', async () => {
    vi.mocked(getTaskDetail).mockResolvedValue({ code: 200, data: { task: { id: 'expired', name: 'Expired request', status: 0 }, jobs: [], confirmation: { id: 'c2', status: 'expired', dispatchedTaskId: null, expiresAt: '2020-01-01T00:00:00', confirmable: false } } } as never);
    showPage('/task?taskId=expired');
    expect(await screen.findByText(i18next.t('task.confirmation.unavailable'))).toBeTruthy();
    expect(screen.queryByRole('button', { name: i18next.t('task.confirmation.review') })).toBeNull();
  });
  it('offers global workflows and pins the displayed published version', async () => {
    showPage();
    fireEvent.click(screen.getByRole('button', { name: (name) => name.endsWith(i18next.t('task.runWorkflow')) }));
    await screen.findByText('Owned workflow');
    expect(screen.getByText('Other public')).toBeTruthy();
    fireEvent.click(within(screen.getByText('Owned workflow').closest('tr')!).getByRole('button', { name: i18next.t('workflow.trigger.action') }));
    const publishedInput = await screen.findByTestId('trigger-variable-published_input');
    vi.mocked(getWorkflowDetail).mockResolvedValue({ code: 200, data: { workflow: { ...workflow, currentVersionId: 43 } } } as never);
    fireEvent.click(within(publishedInput.closest('[role="dialog"]') as HTMLElement).getByRole('button', { name: i18next.t('workflow.trigger.submit') }));
    await waitFor(() => expect(triggerWorkflowRun).toHaveBeenCalledWith(2, expect.objectContaining({ versionId: 42 })));
    await screen.findByText('run destination');
    await screen.findByText(i18next.t('workflow.trigger.success'));
  });

  it.each(['forbidden', 'missing', 'version failure'])('does not trigger on %s', async (failure) => {
    showPage();
    fireEvent.click(screen.getByRole('button', { name: (name) => name.endsWith(i18next.t('task.runWorkflow')) }));
    await screen.findByText('Owned workflow');
    if (failure === 'forbidden') vi.mocked(getWorkflowDetail).mockResolvedValueOnce({ code: 403 } as never);
    if (failure === 'missing') vi.mocked(getWorkflowDetail).mockResolvedValueOnce({ code: 200, data: { workflow: { ...workflow, currentVersionId: null } } } as never);
    if (failure === 'version failure') vi.mocked(getWorkflowVersion).mockResolvedValueOnce({ code: 403 } as never);
    fireEvent.click(within(screen.getByText('Owned workflow').closest('tr')!).getByRole('button', { name: i18next.t('workflow.trigger.action') }));
    await waitFor(() => expect(getWorkflowDetail).toHaveBeenCalledTimes(1));
    await screen.findByText(i18next.t(failure === 'missing' ? 'workflow.trigger.notPublished' : 'workflow.error.403'));
    expect(screen.queryByTestId('trigger-variable-published_input')).toBeNull();
    expect(triggerWorkflowRun).not.toHaveBeenCalled();
  });

  it('uses authorized task detail for deep links and ignores a forged run id', async () => {
    vi.mocked(getTaskDetail).mockResolvedValue({ code: 403 } as never);
    showPage('/task?taskId=task-1&runId=forged');
    await waitFor(() => expect(getTaskDetail).toHaveBeenCalledWith('task-1', expect.any(AbortSignal)));
    await screen.findByRole('alert');
    expect(screen.queryByText('forged')).toBeNull();
    expect(screen.queryByText('run destination')).toBeNull();
  });
});
