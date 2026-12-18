import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import TaskCenter from './TaskCenter';
import { getTaskPage } from '../../api/task';
import { getPendingWorkflowApprovals, getWorkflowRuns } from '../../pages/workflow/api';
import { getChatNotifications, markAllChatNotificationsRead, markChatNotificationsRead, type ChatNotification } from '../../api/notifications';
import { localizeMonitorNotice, localizeOperationsNotice } from './operationsNotifications';
import { translateForTest } from '../../i18n/testTranslate';
import { operationError } from '../../i18n/visibleError';

const notificationState = vi.hoisted(() => ({ items: [] as ChatNotification[] }));

vi.mock('../../api/task', () => ({ getTaskPage: vi.fn() }));
vi.mock('../../pages/workflow/api', () => ({
  getPendingWorkflowApprovals: vi.fn(),
  getWorkflowRuns: vi.fn(),
}));
vi.mock('../../api/notifications', async importOriginal => ({
  ...await importOriginal<typeof import('../../api/notifications')>(),
  getChatNotifications: vi.fn(),
  markAllChatNotificationsRead: vi.fn(),
  markChatNotificationsRead: vi.fn(),
}));
vi.mock('react-i18next', () => ({
  useTranslation: () => ({ t: (key: string) => key }),
}));

const emptyTaskPage = {
  content: [], page: 0, size: 5, totalElements: 0, totalPages: 1,
};
const emptyRunPage = { ...emptyTaskPage };

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: () => ({ matches: false, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {} }),
  });
  globalThis.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
});

beforeEach(() => {
  vi.mocked(getChatNotifications).mockImplementation(async (_, view) => ({
    code: 200, message: 'ok', data: {
      items: view ? notificationState.items : [],
      unread: notificationState.items.filter(item => item.state === 'UNREAD').length,
    },
  }));
});

afterEach(() => {
  cleanup();
  notificationState.items = [];
  vi.resetAllMocks();
});

describe('task center notification panel', () => {
  it('ignores a stale status batch and coalesces visibility refreshes during a read', async () => {
    let resolve!: (value: never) => void;
    const item = (name: string) => ({ id: name, name, status: 2, createdAt: '2026-01-02T00:00:00Z' });
    vi.mocked(getTaskPage).mockReturnValueOnce(new Promise(done => { resolve = done; }))
      .mockImplementation(async query => ({ code: 200, data: {
        ...emptyTaskPage, content: query.status === 2 ? [item('Completed task')] : [],
      } } as never));
    vi.mocked(getWorkflowRuns).mockResolvedValue({ code: 200, data: emptyRunPage } as never);
    vi.mocked(getPendingWorkflowApprovals).mockResolvedValue({ code: 200, data: [] } as never);
    render(<MemoryRouter><TaskCenter /></MemoryRouter>);
    fireEvent.click(screen.getByRole('button', { name: 'nav.taskCenter.notifications' }));
    fireEvent.click(await screen.findByRole('tab', { name: 'taskCenter.tasks' }));
    await waitFor(() => expect(getTaskPage).toHaveBeenCalledTimes(3));
    fireEvent(document, new Event('visibilitychange'));
    expect(getPendingWorkflowApprovals).toHaveBeenCalledOnce();
    fireEvent.click(screen.getByText('nav.taskCenter.completed'));
    await screen.findByText('Completed task');
    await act(async () => resolve({ code: 200, data: { ...emptyTaskPage, content: [item('Stale task')] } } as never));
    expect(screen.queryByText('Stale task')).toBeNull();
    expect(screen.getByText('Completed task')).toBeTruthy();
    expect(getPendingWorkflowApprovals).toHaveBeenCalledTimes(2);
  });
  it('opens the exact inspection report and marks only the sessionless decision notice read', async () => {
    const notice = { kind: 'INSPECTION_DECISION_UNKNOWN', title: 'INSPECTION_DECISION_UNKNOWN', state: 'UNREAD',
      createdAt: '2026-12-18T06:00:00Z', sessionId: null, requestId: '721', body: '306' } as const;
    notificationState.items = [
      { ...notice, id: 'issue' },
      { ...notice, id: 'invalid', requestId: 'security-scan:123' },
      { ...notice, id: 'unsafe', body: '9007199254740993' },
    ];
    vi.mocked(markChatNotificationsRead).mockResolvedValue({ code: 200, message: 'ok', data: { changed: 1, unread: 2 } });
    render(<MemoryRouter><TaskCenter /></MemoryRouter>);
    fireEvent.click(screen.getByRole('button', { name: 'nav.taskCenter.notifications' }));
    const links = await screen.findAllByRole('link', { name: /notifications\.inspectionDecisionUnknown\.title/ });
    expect(links.map(link => link.getAttribute('href'))).toEqual([
      '/ai/inspection?tab=schedules&history=306&reportId=721', '/ai/inspection?tab=reports', '/ai/inspection?tab=reports',
    ]);
    expect(links[0].textContent).toContain('reports.postprocessStates.decision_unknown');
    expect(document.body.textContent).not.toMatch(/INSPECTION_DECISION_UNKNOWN|306|9007199254740993/);
    fireEvent.click(links[0]);
    expect(markChatNotificationsRead).toHaveBeenCalledExactlyOnceWith(['issue'], null);
    expect(markAllChatNotificationsRead).not.toHaveBeenCalled();
    expect(screen.queryByRole('dialog')).toBeNull();
  });

  it('only polls the badge when closed and keeps unread notices if marking all read fails', async () => {
    const notice = { kind: 'AI_OPS', createdAt: '2026-12-13T06:00:00Z' } as const;
    notificationState.items = [
      { ...notice, id: '1', state: 'READ', title: 'Older notification' },
      { ...notice, id: '2', state: 'UNREAD', title: 'Unread notification' },
    ];
    vi.mocked(markAllChatNotificationsRead).mockResolvedValue({ code: 503, message: 'failed', data: { changed: 0, unread: 0 } });
    render(<MemoryRouter initialEntries={['/ai/chat?session=open']}><TaskCenter /></MemoryRouter>);
    const bell = screen.getByRole('button', { name: 'nav.taskCenter.notifications' });
    expect(getChatNotifications).toHaveBeenCalledWith('open', null, null, expect.any(AbortSignal));
    fireEvent.click(bell);
    expect(await screen.findByText('Unread notification')).toBeTruthy();
    expect(screen.queryByText('Older notification')).toBeNull();
    expect(getTaskPage).not.toHaveBeenCalled();
    expect(getWorkflowRuns).not.toHaveBeenCalled();
    expect(getPendingWorkflowApprovals).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: 'nav.taskCenter.readAll' }));
    expect(await screen.findByText('nav.taskCenter.readFailed')).toBeTruthy();
    expect(markAllChatNotificationsRead).toHaveBeenCalledWith('open');
    expect(screen.getByText('Unread notification')).toBeTruthy();
    fireEvent.click(screen.getByText('nav.taskCenter.all'));
    expect(await screen.findByText('Older notification')).toBeTruthy();
  });

  it('marks only the unread link and waits for its receipt before reopening the feed', async () => {
    const item = { kind: 'AI_OPS', createdAt: '2026-12-13T06:00:00Z', requestId: 'ai-ops:1' } as const;
    notificationState.items = [
      { ...item, id: '1', state: 'READ', title: 'Previous incident' },
      { ...item, id: '2', state: 'UNREAD', title: 'Current incident' },
    ];
    let acknowledge!: () => void;
    vi.mocked(markChatNotificationsRead).mockImplementation(() => new Promise(resolve => {
      acknowledge = () => resolve({ code: 200, message: 'ok', data: { changed: 1, unread: 0 } });
    }));
    render(<MemoryRouter><TaskCenter /></MemoryRouter>);
    const bell = screen.getByRole('button', { name: 'nav.taskCenter.notifications' });
    fireEvent.click(bell);
    fireEvent.click(await screen.findByText('Current incident'));
    expect(markChatNotificationsRead).toHaveBeenCalledWith(['2'], null);
    expect(screen.queryByRole('dialog')).toBeNull();
    fireEvent.click(bell);
    expect(screen.queryByText('Current incident')).toBeNull();
    notificationState.items[1].state = 'READ';
    acknowledge();
    fireEvent.click(await screen.findByText('nav.taskCenter.viewAll'));
    fireEvent.click(await screen.findByText('Previous incident'));
    expect(markChatNotificationsRead).toHaveBeenCalledTimes(1);
    expect(markAllChatNotificationsRead).not.toHaveBeenCalled();
  });

  it('routes risk notices to their exact pending tasks or their original chat session', async () => {
    const notice = {
      kind: 'APPROVAL_PENDING', state: 'UNREAD', title: 'Risk approval required',
      createdAt: '2026-12-03T05:10:28Z', requestState: 'pending',
    } as const;
    notificationState.items = [
      { ...notice, id: 'scheduled', requestId: 'confirmation-1', pendingTaskId: 'task_0123456789abcdef' },
      { ...notice, id: 'another', requestId: 'confirmation-2', pendingTaskId: 'task_0123456789abcdee' },
      { ...notice, id: 'chat', sessionId: 'session/1', pendingTaskId: 'task_0123456789abcdef' },
      { ...notice, id: 'missing', requestId: 'task_0123456789abcdef' },
      { ...notice, id: 'invalid', pendingTaskId: 'task_0123456789abcdef&kind=workflow' },
    ];
    render(<MemoryRouter><TaskCenter /></MemoryRouter>);
    fireEvent.click(screen.getByRole('button', { name: 'nav.taskCenter.notifications' }));
    const links = await screen.findAllByRole('link', { name: /notifications\.approvalPending\.title/ });
    expect(links.map(link => link.getAttribute('href'))).toEqual([
      '/approvals?kind=task&taskId=task_0123456789abcdef',
      '/approvals?kind=task&taskId=task_0123456789abcdee',
      '/ai/chat?session=session%2F1',
      '/approvals?kind=task&taskId=',
      '/approvals?kind=task&taskId=',
    ]);
  });

  it('shows a running experience job in the bell and links to Experience', async () => {
    notificationState.items = [{
      id: 'experience-job', kind: 'EXPERIENCE_GENERATION', title: 'RUNNING',
      body: '3,1,0,0', state: 'UNREAD', createdAt: '2026-12-03T05:10:28Z',
    }];
    render(<MemoryRouter><TaskCenter /></MemoryRouter>);
    fireEvent.click(screen.getByRole('button', { name: 'nav.taskCenter.notifications' }));
    const link = await screen.findByRole('link', { name: /knowledge\.generation\.RUNNING.*knowledge\.generation\.counts/ });
    expect(link.getAttribute('href')).toBe('/knowledge?section=experience');
  });

  it('links a localized uninstall notification to the exact attempt', async () => {
    notificationState.items = [{
      id: 'notice-1', kind: 'HOST_UNINSTALL', title: 'HOST_UNINSTALL',
      body: 'action=UNINSTALL target=Test host status=DONE', state: 'UNREAD',
      createdAt: '2026-12-03T05:10:28Z', requestId: 'hp:46:uninstall-1',
    }];
    render(<MemoryRouter><TaskCenter /></MemoryRouter>);
    fireEvent.click(screen.getByRole('button', { name: 'nav.taskCenter.notifications' }));
    const link = await screen.findByRole('link', { name: /host\.history\.uninstall.*Test host.*host\.history\.finalized/ });
    expect(link.getAttribute('href')).toBe('/host?credentialId=46&attemptId=uninstall-1');
  });
  it('opens operations waits in their chat and outcomes at the exact operations record', async () => {
    const notice = { kind: 'AI_OPS' as const, state: 'UNREAD' as const, createdAt: '2026-12-12T05:10:28Z' };
    notificationState.items = [
      { ...notice, id: 'wait', eventCode: 'OPS_APPROVAL_PENDING', title: 'AI Ops repair failed', requestId: 'ai-ops-wait:91', sessionId: 'ops/id' },
      { ...notice, id: 'outcome', eventCode: 'OPS_REPAIR_VERIFIED', title: 'AI Ops is awaiting approval', requestId: 'ai-ops:91', sessionId: 'ops/id' },
      { ...notice, id: 'no-session', title: 'Session unavailable', requestId: 'ai-ops-wait:92' },
    ];
    render(<MemoryRouter><TaskCenter /></MemoryRouter>);
    fireEvent.click(screen.getByRole('button', { name: 'nav.taskCenter.notifications' }));
    expect((await screen.findByRole('link', { name: /notifications\.operations\.approval/ })).getAttribute('href')).toBe('/ai/chat?session=ops%2Fid');
    expect(screen.getByRole('link', { name: /notifications\.operations\.repairVerified/ }).getAttribute('href')).toBe('/ai/ops?tab=operations&incident=91');
    expect(screen.getByRole('link', { name: /Session unavailable/ }).getAttribute('href')).toBe('/ai/ops?tab=operations&incident=92');
  });

  it('renders monitor edges from measured facts despite contradictory text and locale changes', () => {
    const base = { id: 'probe', kind: 'MONITOR_ALERT', state: 'UNREAD', createdAt: '2026-12-12T05:10:28Z' } as const;
    const t = (key: string, values?: Record<string, unknown>) => translateForTest('zh-CN', key, values);
    const params = { name: '原始名称', metric: 'custom_metric', comparator: 'LT', threshold: -2e-5, current: -1.2 } as const;
    const alert = localizeMonitorNotice({ ...base, eventCode: 'MONITOR_FIRING', eventParams: params,
      title: '监控恢复: other', body: 'custom_metric 已恢复到阈值内，当前 0.5' }, t);
    const item = { ...base, eventCode: 'MONITOR_RECOVERED', eventParams: { ...params, current: 0.5 },
      title: 'Monitor alert: other', body: 'other GT 20; current value: 21' };
    const recovery = localizeMonitorNotice(item, t);
    expect(alert.title).toBe('监控告警：原始名称');
    expect(alert.body).toContain('custom_metric < -0.00002');
    expect(alert.body).toContain('-1.2');
    expect(recovery).toEqual({ title: '监控已恢复：原始名称', body: 'custom_metric 已恢复到阈值范围内。当前值：0.5。' });
    expect(localizeMonitorNotice(item, (key, values) => translateForTest('en-US', key, values)).title)
      .toBe('Monitor recovered: 原始名称');
    for (const eventParams of [null, { ...params, current: Infinity }, { ...params, name: 'a'.repeat(201) }, { taskId: 'x' }]) {
      expect(localizeMonitorNotice({ ...item, eventParams }, key => key)).toEqual({
        title: 'notifications.monitor.recovered', body: 'notifications.monitor.recoveredGeneric',
      });
    }
  });

  it('keeps legacy and wrong-kind notices opaque and masks secrets', () => {
    const base = { id: 'old', state: 'UNREAD', createdAt: '2026-12-12T05:10:28Z' } as const;
    for (const eventCode of [undefined, 'MONITOR_FIRING', 'UNKNOWN', 'toString']) {
      const item = { ...base, kind: 'AI_OPS', title: 'AI Ops repair failed', body: 'Task: password=hidden', eventCode } as const;
      expect(localizeOperationsNotice(item, key => key)).toEqual({ title: item.title, body: 'Task: password=***' });
    }
    const old = { ...base, kind: 'MONITOR_ALERT', title: 'Monitor recovered: legacy', body: 'cpu GT 1; current value: 2' } as const;
    expect(localizeMonitorNotice(old, key => key)).toEqual({ title: old.title, body: old.body });
    expect(localizeMonitorNotice({ ...old, eventCode: 'OPS_START_FAILED' }, key => key)).toEqual({ title: old.title, body: old.body });
  });

  it('distinguishes failure subtypes and renders only the structured task reference for repairs', () => {
    const base = { id: 'ops', kind: 'AI_OPS', state: 'UNREAD', createdAt: '2026-12-12T05:10:28Z',
      title: 'AI Ops repair passed verification', body: 'Task: wrong' } as const;
    for (const [eventCode, key] of Object.entries({ OPS_START_FAILED: 'startFailed', OPS_INVESTIGATION_INTERRUPTED: 'interrupted',
      OPS_REPAIR_UNKNOWN: 'repairUnknown', OPS_REPAIR_NOT_VERIFIED: 'repairUnverified', OPS_REPAIR_FAILED: 'repairFailed' })) {
      expect(localizeOperationsNotice({ ...base, eventCode }, k => k).title).toBe(`notifications.operations.${key}`);
    }
    const repair = { ...base, eventCode: 'OPS_REPAIR_FAILED' };
    const t = (key: string, values?: Record<string, unknown>) => translateForTest('en-US', key, values);
    expect(localizeOperationsNotice({ ...repair, eventParams: { taskId: 'task-23' } }, t).body).toBe('Task: task-23');
    for (const taskId of ['task&bad', 'x'.repeat(65)]) {
      expect(localizeOperationsNotice({ ...repair, eventParams: { taskId } }, t).body).toBeNull();
    }
    expect(localizeOperationsNotice(repair, t).body).toBeNull();
  });

  it('leaves the question content intact and localizes system feedback', () => {
    const notice = { id: 'question', kind: 'AI_OPS', state: 'UNREAD', createdAt: '2026-12-12T05:10:28Z',
      eventCode: 'OPS_QUESTION_PENDING', title: 'AI Ops repair failed', body: 'Which host should I inspect?' } as const;
    const t = (key: string, values?: Record<string, unknown>) => {
      const text = translateForTest('en-US', key, values);
      return text === key && typeof values?.defaultValue === 'string' ? values.defaultValue : text;
    };
    expect(localizeOperationsNotice(notice, t)).toEqual({ title: 'AI Ops needs your answer', body: notice.body });
    expect(operationError(t, { code: 400, message: 'AI_OPS_HOST_UNAVAILABLE: details' }, 'aiOps.saveFailed'))
      .toBe('The selected target is unavailable. Refresh and select it again.');
    expect(operationError(t, { code: 400, message: 'unexpected server prose' }, 'aiOps.saveFailed'))
      .toBe('Could not save the duty plan');
  });
  it('keeps the footer actions reachable and closes only on an explicit outside click', async () => {
    vi.mocked(getTaskPage).mockResolvedValue({ code: 200, data: emptyTaskPage } as never);
    vi.mocked(getWorkflowRuns).mockResolvedValue({ code: 200, data: emptyRunPage } as never);
    vi.mocked(getPendingWorkflowApprovals).mockResolvedValue({ code: 200, data: [] } as never);
    render(<MemoryRouter><TaskCenter /></MemoryRouter>);

    fireEvent.click(screen.getByRole('button', { name: 'nav.taskCenter.notifications' }));
    expect(await screen.findByRole('dialog', { name: 'nav.taskCenter.notifications' })).toBeTruthy();
    fireEvent.click(screen.getByRole('tab', { name: 'taskCenter.tasks' }));
    expect(await screen.findByText('nav.taskCenter.empty')).toBeTruthy();
    const taskCenterLink = screen.getByRole('link', { name: 'nav.taskCenter.title' });
    expect(taskCenterLink.getAttribute('href')).toBe('/task');
    expect(screen.queryByRole('link', { name: 'nav.taskCenter.viewAll' })).toBeNull();

    const overlay = document.querySelector('.task-center-overlay');
    expect(overlay).toBeTruthy();
    fireEvent.mouseDown(overlay!);
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  });
});
