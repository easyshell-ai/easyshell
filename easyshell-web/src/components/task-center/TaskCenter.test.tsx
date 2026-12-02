import { afterEach, beforeAll, describe, expect, it, vi } from 'vitest';
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import TaskCenter from './TaskCenter';
import { getTaskPage } from '../../api/task';
import { getPendingWorkflowApprovals, getWorkflowRuns } from '../../pages/workflow/api';

vi.mock('../../api/task', () => ({ getTaskPage: vi.fn() }));
vi.mock('../../pages/workflow/api', () => ({
  getPendingWorkflowApprovals: vi.fn(),
  getWorkflowRuns: vi.fn(),
}));
vi.mock('../../hooks/useChatNotifications', () => ({
  useChatNotifications: () => ({
    items: [],
    unread: 0,
    refresh: vi.fn(),
    markAllRead: vi.fn(),
    markRead: vi.fn(),
  }),
}));
vi.mock('../../api/notifications', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../../api/notifications')>();
  return { ...actual, resolveSecurityNotificationPath: () => null };
});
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
  vi.resetAllMocks();
});

describe('task center notification panel', () => {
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
