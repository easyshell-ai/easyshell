import type { ComponentProps } from 'react';
import { Modal } from 'antd';
import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { searchChatSessions } from '../../../api/sessionSearch';
import type { WorkspaceSessionStatus } from '../../../api/workspaceStatus';
import type { AiChatSession } from '../../../types';
import ChatSidebar from './ChatSidebar';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../../api/sessionSearch', () => ({ searchChatSessions: vi.fn() }));

beforeEach(() => {
  localStorage.clear();
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
});
afterEach(() => { cleanup(); vi.useRealTimers(); vi.unstubAllGlobals(); });

function session(id: string, overrides: Partial<AiChatSession> = {}): AiChatSession {
  return { id, title: id, provider: '', messageCount: 1, createdAt: '', updatedAt: '', ...overrides };
}

function props(sessions: AiChatSession[]): ComponentProps<typeof ChatSidebar> {
  return { sessions, currentSessionId: null, loadingSessions: false,
    onSelectSession: vi.fn(), onNewChat: vi.fn(), onDeleteSession: vi.fn(), onUpdateSession: vi.fn() };
}

function running(sessionId: string, startedAtEpochMs: number): WorkspaceSessionStatus {
  return { sessionId, startedAtEpochMs, parentSessionId: null, workspaceClusterId: null, runId: 'run',
    runStatus: 'RUNNING', aggregateRunStatus: 'RUNNING', active: true, activeDescendantCount: 0,
    finalized: false, statusVersion: 1 };
}

it('confirms cancellation of the displayed incident question without following a new run', async () => {
  const input = props([session('incident', { opsSession: 'INCIDENT' })]);
  const status = { ...running('incident', Date.now()), runStatus: 'WAITING_INPUT', turnStatus: 'WAITING_QUESTION', pendingAsk: true } as const;
  const sidebar = (runId: string) => <ChatSidebar {...input} workspaceStatus={{ serverTime: '', sessions: [{ ...status, runId }] }} />;
  const confirm = vi.spyOn(Modal, 'confirm').mockReturnValue({ destroy: vi.fn(), update: vi.fn() });
  try {
    const view = render(sidebar('original'));
    fireEvent.click(screen.getByLabelText('workspace.moreActions'));
    fireEvent.click(await screen.findByText('common.delete'));
    const dialog = confirm.mock.calls[0][0];
    expect(dialog.content).toBe('chat.deleteIncidentAsk');
    expect(input.onDeleteSession).not.toHaveBeenCalled();
    view.rerender(sidebar('next'));
    dialog.onOk?.();
    expect(input.onDeleteSession).toHaveBeenCalledExactlyOnceWith('incident', 'original');
  } finally {
    confirm.mockRestore();
  }
});

it('updates elapsed labels across minute and hour boundaries without re-reading idle rows', () => {
  vi.useFakeTimers();
  const now = Date.now();
  const readTitle = vi.fn(() => 'Idle');
  const input = props([session('short'), session('long'), { ...session('idle'), get title() { return readTitle(); } }]);
  const snapshot = { serverTime: '', sessions: [running('short', now - 59_000), running('long', now - 3_599_000)] };
  render(<ChatSidebar {...input} workspaceStatus={snapshot} />);
  const labels = () => screen.getAllByLabelText('workspace.runStatus.RUNNING').map(node => node.textContent);
  expect(labels()).toEqual(['59s', '59m 59s']);
  const idle = screen.getByRole('button', { name: 'Idle' });
  idle.focus();
  readTitle.mockClear();
  act(() => { vi.advanceTimersByTime(1000); });
  expect(labels()).toEqual(['1m 0s', '1h 0m']);
  expect(readTitle).not.toHaveBeenCalled();
  expect(document.activeElement).toBe(idle);
});

it('uses the current clock after idle and replaces elapsed time on a new run or a wait', () => {
  vi.useFakeTimers();
  const input = props([session('one')]);
  const view = render(<ChatSidebar {...input} />);
  act(() => { vi.advanceTimersByTime(60_000); });
  const status = running('one', Date.now() - 5000);
  const update = (changes: Partial<WorkspaceSessionStatus>) => view.rerender(
    <ChatSidebar {...input} workspaceStatus={{ serverTime: '', sessions: [{ ...status, ...changes }] }} />,
  );
  const elapsed = () => screen.getByLabelText('workspace.runStatus.RUNNING').textContent;
  update({});
  expect(elapsed()).toBe('5s');
  update({ runId: 'next', startedAtEpochMs: Date.now() + 500 });
  expect(elapsed()).toBe('0s');
  update({ startedAtEpochMs: Date.now() - 7 * 86_400_000 });
  expect(elapsed()).toBe('168h 0m');
  act(() => { vi.advanceTimersByTime(1000); });
  expect(elapsed()).toBe('');
  update({ runStatus: 'WAITING_INPUT' });
  expect(screen.queryByLabelText('workspace.runStatus.RUNNING')).toBeNull();
  expect(screen.getByText('workspace.waitingForYou')).toBeTruthy();
});

it('expands for a deep link, keeps the window on selection and collapses only to the visible selection', () => {
  const input = props(Array.from({ length: 13 }, (_, i) => session(`chat-${i}`)));
  const view = render(<ChatSidebar {...input} />);
  const rows = () => view.container.querySelectorAll('.workspace-session-select');
  expect(rows()).toHaveLength(5);
  fireEvent.click(screen.getByText('workspace.loadMore'));
  expect(rows()).toHaveLength(10);
  view.rerender(<ChatSidebar {...input} currentSessionId="chat-11" />);
  expect(screen.getByRole('button', { name: 'chat-11' }).getAttribute('aria-current')).toBe('page');
  view.rerender(<ChatSidebar {...input} currentSessionId="chat-6" />);
  expect(rows()).toHaveLength(12);
  fireEvent.click(screen.getByText('workspace.showLess'));
  expect(rows()).toHaveLength(7);
  expect(rows()[6].getAttribute('aria-current')).toBe('page');
});

it('masks session titles and selects by ID', () => {
  const input = props([session('one', { title: 'password=title-secret' })]);
  render(<ChatSidebar {...input} />);
  fireEvent.click(screen.getByRole('button', { name: 'password=***' }));
  expect(input.onSelectSession).toHaveBeenCalledWith('one');
  expect(document.body.innerHTML).not.toContain('title-secret');
});

it('retains search, project fold, selection and scroll on setup discovery until a result is chosen', async () => {
  const original = session('original');
  const project = session('project', { workspaceClusterId: 7 });
  const input = props([original, project]);
  vi.mocked(searchChatSessions).mockResolvedValueOnce({ code: 200, message: '', data: [
    { sessionId: 'other', title: 'Release', snippet: 'token=snippet-secret', archived: false },
  ] });
  const sidebar = (global: AiChatSession[]) => <ChatSidebar {...input} currentSessionId="original"
    sessions={[...global, project]} groups={[
      { key: 'global', title: 'Global', sessions: global },
      { key: 'cluster_7', title: 'Project', sessions: [project], onSelect: vi.fn() },
    ]} />;
  const view = render(sidebar([original]));
  const list = view.container.querySelector<HTMLElement>('.ai-chat-sidebar-list')!;
  const toggle = screen.getByRole('button', { name: 'workspace.projects: Project' });
  fireEvent.click(toggle);
  fireEvent.click(screen.getByRole('button', { name: 'workspace.searchTitle' }));
  const field = screen.getByRole('textbox', { name: 'workspace.searchTitle' });
  fireEvent.change(field, { target: { value: 'release' } });
  list.scrollTop = 73;
  view.rerender(sidebar([session('setup'), original]));
  expect(screen.getByDisplayValue('release')).toBe(field);
  expect(toggle.getAttribute('aria-expanded')).toBe('false');
  expect(within(list).getByRole('button', { current: 'page' }).textContent?.trim()).toBe('original');
  expect(within(list).getByText('setup')).toBeTruthy();
  expect(view.container.querySelector('.ai-chat-sidebar-list')?.scrollTop).toBe(73);
  const result = await screen.findByRole('button', { name: 'Release token=***' });
  expect(input.onSelectSession).not.toHaveBeenCalled();
  expect(input.onDeleteSession).not.toHaveBeenCalled();
  fireEvent.click(result);
  expect(input.onSelectSession).toHaveBeenCalledExactlyOnceWith('other');
});

it('keeps archived conversations separate and restores them from the row menu', async () => {
  const input = props([session('active'), session('archived', { archivedAt: '2026-11-17 12:00:00' })]);
  render(<ChatSidebar {...input} />);
  const archive = within(screen.getByRole('region', { name: 'workspace.archived' }));
  expect(within(screen.getByRole('region', { name: 'workspace.globalSessions' })).getByText('active')).toBeTruthy();
  expect(archive.getByText('archived')).toBeTruthy();
  fireEvent.click(archive.getByRole('button', { name: 'workspace.moreActions' }));
  fireEvent.click(await screen.findByRole('menuitem', { name: 'workspace.restoreArchived' }));
  expect(input.onUpdateSession).toHaveBeenCalledWith('archived', { archived: false });
});
