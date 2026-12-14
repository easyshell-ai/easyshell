import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import TaskCenter from './TaskCenter';
import { getTaskPage } from '../../api/task';
import { getPendingWorkflowApprovals, getWorkflowRuns } from '../../pages/workflow/api';
import type { ChatNotification } from '../../api/notifications';

const notificationState = vi.hoisted(() => ({ items: [] as ChatNotification[] }));

vi.mock('../../api/task', () => ({ getTaskPage: vi.fn() }));
vi.mock('../../pages/workflow/api', () => ({
  getPendingWorkflowApprovals: vi.fn(),
  getWorkflowRuns: vi.fn(),
}));
vi.mock('../../hooks/useChatNotifications', () => ({
  useChatNotifications: () => ({
    items: notificationState.items,
    unread: notificationState.items.length,
    refresh: vi.fn(),
    markAllRead: vi.fn(),
    markRead: vi.fn(),
  }),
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

afterEach(() => {
  cleanup();
  notificationState.items = [];
  vi.resetAllMocks();
});

describe('task center notification panel', () => {
  it('shows a running experience job in the bell and links to Experience', async () => {
    notificationState.items = [{
      id: 'experience-job', kind: 'EXPERIENCE_GENERATION', title: 'RUNNING',
      body: '3,1,0,0', state: 'UNREAD', createdAt: '2026-12-03T05:10:28Z',
    }];
    render(<MemoryRouter><TaskCenter /></MemoryRouter>);
    fireEvent.click(screen.getByRole('button', { name: 'nav.taskCenter.title' }));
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
    fireEvent.click(screen.getByRole('button', { name: 'nav.taskCenter.title' }));
    const link = await screen.findByRole('link', { name: /host\.history\.uninstall.*Test host.*host\.history\.finalized/ });
    expect(link.getAttribute('href')).toBe('/host?credentialId=46&attemptId=uninstall-1');
  });
  it('opens operations waits in their chat and outcomes at the exact operations record', async () => {
    const notice = { kind: 'AI_OPS' as const, state: 'UNREAD' as const, createdAt: '2026-12-12T05:10:28Z' };
    notificationState.items = [
      { ...notice, id: 'wait', title: 'Awaiting approval', requestId: 'ai-ops-wait:91', sessionId: 'ops/id' },
      { ...notice, id: 'outcome', title: 'Recovery confirmed', requestId: 'ai-ops:91', sessionId: 'ops/id' },
      { ...notice, id: 'no-session', title: 'Session unavailable', requestId: 'ai-ops-wait:92' },
    ];
    render(<MemoryRouter><TaskCenter /></MemoryRouter>);
    fireEvent.click(screen.getByRole('button', { name: 'nav.taskCenter.title' }));
    expect((await screen.findByRole('link', { name: /Awaiting approval/ })).getAttribute('href')).toBe('/ai/chat?session=ops%2Fid');
    expect(screen.getByRole('link', { name: /Recovery confirmed/ }).getAttribute('href')).toBe('/ai/inspection?tab=operations&incident=91');
    expect(screen.getByRole('link', { name: /Session unavailable/ }).getAttribute('href')).toBe('/ai/inspection?tab=operations&incident=92');
  });
  it('keeps the footer actions reachable and closes only on an explicit outside click', async () => {
    vi.mocked(getTaskPage).mockResolvedValue({ code: 200, data: emptyTaskPage } as never);
    vi.mocked(getWorkflowRuns).mockResolvedValue({ code: 200, data: emptyRunPage } as never);
    vi.mocked(getPendingWorkflowApprovals).mockResolvedValue({ code: 200, data: [] } as never);
    render(<MemoryRouter><TaskCenter /></MemoryRouter>);

    fireEvent.click(screen.getByRole('button', { name: 'nav.taskCenter.title' }));
    expect(await screen.findByRole('dialog', { name: 'nav.taskCenter.title' })).toBeTruthy();
    const taskCenterLink = screen.getByRole('link', { name: 'nav.taskCenter.title' });
    expect(taskCenterLink.getAttribute('href')).toBe('/task');
    expect(screen.queryByRole('link', { name: 'nav.taskCenter.viewAll' })).toBeNull();

    const overlay = document.querySelector('.task-center-overlay');
    expect(overlay).toBeTruthy();
    fireEvent.mouseDown(overlay!);
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
  });
});
