import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string, options?: { defaultValue?: string }) => options?.defaultValue || key }) }));
vi.mock('../../api/task', () => ({ getTaskPage: vi.fn(), getTaskStats: vi.fn(async () => ({ code: 200, data: null })), getTaskDetail: vi.fn(), createTask: vi.fn(), submitTaskForApproval: vi.fn() }));
vi.mock('../../api/script', () => ({ getScriptList: vi.fn(), getScriptParameters: vi.fn() }));
vi.mock('../../api/host', () => ({ getHostList: vi.fn() }));
vi.mock('../../api/cluster', () => ({ getClusterList: vi.fn() }));
vi.mock('../../api/tag', () => ({ getTagList: vi.fn() }));
vi.mock('../workflow/api', () => ({ getWorkflowPage: vi.fn(), getWorkflowDetail: vi.fn(), getWorkflowVersion: vi.fn(), triggerWorkflowRun: vi.fn(), getWorkflowRuns: vi.fn() }));
vi.mock('@uiw/react-codemirror', () => ({ default: () => null }));

import TaskPage from './index';
import { getTaskPage } from '../../api/task';
import { getWorkflowRuns } from '../workflow/api';
import { getScriptList } from '../../api/script';
import { getHostList } from '../../api/host';
import { getClusterList } from '../../api/cluster';
import { getTagList } from '../../api/tag';

beforeAll(() => {
  Object.defineProperty(window, 'matchMedia', { writable: true, value: (media: string) => ({ matches: false, media, addListener() {}, removeListener() {}, addEventListener() {}, removeEventListener() {}, dispatchEvent: () => false }) });
  window.ResizeObserver = class { observe() {} unobserve() {} disconnect() {} };
  globalThis.ResizeObserver = window.ResizeObserver;
});
beforeEach(() => {
  vi.resetAllMocks();
  for (const mock of [getScriptList, getHostList, getClusterList, getTagList]) vi.mocked(mock).mockResolvedValue({ code: 200, data: [] } as never);
});
afterEach(cleanup);

describe('task list failures', () => {
  const page = (content: unknown[]) => ({ code: 200, data: { content, totalElements: content.length, totalPages: content.length ? 1 : 0, size: 20, number: 0 } });

  it('does not replace a filtered page with a late failure of the initial request', async () => {
    let reject!: (error: Error) => void;
    vi.mocked(getTaskPage).mockReturnValueOnce(new Promise((_, fail) => { reject = fail; }))
      .mockResolvedValueOnce(page([{ id: 'matching', name: 'Current result', status: 2, successCount: 1, failedCount: 0, totalCount: 1 }]) as never);
    render(<MemoryRouter><TaskPage /></MemoryRouter>);
    const search = screen.getByPlaceholderText('taskCenter.filters.keywordPlaceholder');
    fireEvent.change(search, { target: { value: 'Current' } });
    fireEvent.keyDown(search, { key: 'Enter', code: 'Enter', keyCode: 13 });
    await screen.findByText('Current result');
    await act(async () => reject(new Error('offline')));
    expect(screen.queryByText('task.composer.listFailed')).toBeNull();
    expect(screen.getByText('Current result')).toBeTruthy();
    expect(getTaskPage).toHaveBeenCalledTimes(2);
  });

  it.each(['envelope', 'http', 'network'])('shows %s failure instead of an empty table and recovers', async (kind) => {
    if (kind === 'envelope') vi.mocked(getTaskPage).mockResolvedValueOnce({ code: 503 } as never);
    else vi.mocked(getTaskPage).mockRejectedValueOnce(kind === 'http' ? { response: { data: { code: 503 } } } : new Error('offline'));
    vi.mocked(getTaskPage).mockResolvedValueOnce(page([]) as never);
    render(<MemoryRouter><TaskPage /></MemoryRouter>);
    const error = 'task.composer.listFailed';
    const alert = (await screen.findByText(error)).closest('[role="alert"]') as HTMLElement;
    expect(alert).toBeTruthy();
    expect(screen.queryAllByRole('table')).toHaveLength(0);
    expect(screen.queryByText(/Historical tasks whose identity/)).toBeNull();
    fireEvent.click(within(alert).getByRole('button', { name: /refresh/i }));
    expect((await screen.findAllByRole('table')).length).toBeGreaterThan(0);
    expect(screen.queryByText(/Historical tasks whose identity/)).toBeNull();
    expect(getTaskPage).toHaveBeenCalledTimes(2);
    expect(screen.queryByText(error)).toBeNull();
  });

  it.each([
    ['empty', []],
    ['non-empty', [{ id: 'task-1', name: 'Visible task', status: 0, successCount: 0, failedCount: 0, totalCount: 1 }]],
  ])('shows global history without obsolete visibility claims for a successful %s list', async (_label, tasks) => {
    vi.mocked(getTaskPage).mockResolvedValue(page(tasks) as never);
    render(<MemoryRouter><TaskPage /></MemoryRouter>);
    expect((await screen.findAllByRole('table')).length).toBeGreaterThan(0);
    expect(screen.queryByText(/Historical tasks whose identity/)).toBeNull();
    if (tasks.length) expect(screen.getByText('Visible task')).toBeTruthy();
  });

  it('loads one server-paged task list and defers workflow history until its tab opens', async () => {
    vi.mocked(getTaskPage).mockResolvedValue(page([]) as never);
    vi.mocked(getWorkflowRuns).mockResolvedValue(page([]) as never);
    render(<MemoryRouter><TaskPage /></MemoryRouter>);
    await waitFor(() => expect(getTaskPage).toHaveBeenCalledWith({ page: 0, size: 20 }));
    expect(getWorkflowRuns).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('tab', { name: 'taskCenter.workflowRuns' }));
    await waitFor(() => expect(getWorkflowRuns).toHaveBeenCalledWith({ page: 0, size: 20 }));
  });
});
