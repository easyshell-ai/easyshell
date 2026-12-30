import { cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import WorkspaceSidebar from './WorkspaceSidebar';
import { markRecentSession } from '../../../utils/recentSessions';
import { getSessionEpoch } from '../../../api/request';
import { searchChatSessions } from '../../../api/sessionSearch';
import type { ComponentProps } from 'react';
import type { WorkspaceSessionStatus } from '../../../api/workspaceStatus';


vi.mock('react-i18next', async () => {
  const bundle = (await import('../../../i18n/locales/zh-CN.json')).default as Record<string, unknown>;
  const translate = (key: string, options?: Record<string, unknown>) => {
    let value: unknown = bundle;
    for (const part of key.split('.')) value = value && typeof value === 'object' ? (value as Record<string, unknown>)[part] : undefined;
    const fallback = typeof options?.defaultValue === 'string' ? options.defaultValue : key;
    if (typeof value !== 'string') return fallback;
    return Object.entries(options || {}).reduce((text, [name, item]) => name === 'defaultValue' ? text : text.replaceAll(`{{${name}}}`, String(item)), value);
  };
  return { useTranslation: () => ({ t: translate }) };
});
vi.mock('../../../api/sessionSearch', () => ({ searchChatSessions: vi.fn() }));
beforeEach(() => {
  localStorage.clear();
  vi.mocked(searchChatSessions).mockResolvedValue({ code: 200, data: [] } as never);
});
afterEach(cleanup);

function props(): ComponentProps<typeof WorkspaceSidebar> {
  return {
    sessions: [
      { id: 'global', title: 'Global conversation', provider: 'default', messageCount: 2, createdAt: '', updatedAt: '' },
      { id: 'direct', title: 'Direct conversation', provider: 'default', messageCount: 1, createdAt: '', updatedAt: '' },
    ],
    accountId: '1', currentSessionId: 'global', loadingSessions: false,
    onSelectSession: vi.fn(), onNewChat: vi.fn(), onDeleteSession: vi.fn(), onSelectCluster: vi.fn(),
    hosts: [{ id: 'h1' }], targetsStatus: 'ready',
    targetTreeData: [
      { title: 'Production (1)', key: 'cluster_42', value: 'cluster_42', children: [{ title: 'Host', key: 'h1', value: 'h1' }] },
      { title: 'Ungrouped hosts', key: 'ungrouped', value: 'ungrouped', children: [{ title: 'Host', key: 'h1', value: 'h1' }] },
    ],
  };
}

it('opens a cluster draft using its real ID and keeps historical sessions independent', () => {
  const input = props();
  render(<WorkspaceSidebar {...input} />);
  fireEvent.click(screen.getByRole('button', { name: 'Production (1)' }));
  expect(input.onSelectCluster).toHaveBeenCalledWith('42');
  expect(input.onNewChat).not.toHaveBeenCalled();
  expect(input.onSelectSession).not.toHaveBeenCalled();
  expect(screen.queryByRole('button', { name: 'Ungrouped hosts' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: 'Global conversation' }));
  expect(input.onSelectSession).toHaveBeenCalledWith('global');
  expect(screen.getByRole('button', { name: /Direct conversation/ })).toBeTruthy();
});

it('searches titles and message content in a dialog and opens the selected conversation', async () => {
  const input = props();
  vi.mocked(searchChatSessions).mockResolvedValue({ code: 200, data: [{
    sessionId: 'global', title: 'Global conversation', snippet: 'matched message content', archived: false,
  }] } as never);
  render(<WorkspaceSidebar {...input} />);
  fireEvent.click(screen.getByRole('button', { name: '搜索会话' }));
  fireEvent.change(screen.getByRole('textbox', { name: '搜索会话' }), { target: { value: 'matched' } });
  expect(await screen.findByText('matched message content')).toBeTruthy();
  expect(searchChatSessions).toHaveBeenCalledWith('matched', expect.any(AbortSignal));
  fireEvent.click(document.querySelector(".workspace-search-result")!);
  expect(input.onSelectSession).toHaveBeenCalledWith('global');
});

it('distinguishes authored titles and discards stale hits on a query change', async () => {
  vi.mocked(searchChatSessions).mockResolvedValueOnce({ code: 200, data: [
    { sessionId: 'global', title: 'New chat', titlePending: false, archived: false },
    { sessionId: 'direct', title: 'placeholder', titlePending: true, archived: false },
  ] } as never);
  render(<WorkspaceSidebar {...props()} />);
  fireEvent.click(screen.getByRole('button', { name: '搜索会话' }));
  const field = screen.getByRole('textbox', { name: '搜索会话' });
  fireEvent.change(field, { target: { value: 'first' } });
  expect(await screen.findByText('New chat')).toBeTruthy();
  expect(within(screen.getByRole('dialog')).getByText('新对话')).toBeTruthy();
  fireEvent.change(field, { target: { value: 'second' } });
  expect(screen.queryByText('New chat')).toBeNull();
});

it('disables a cluster containing targets absent from the authoritative host catalog', () => {
  const input = props();
  input.hosts = [];
  render(<WorkspaceSidebar {...input} />);
  const cluster = screen.getByRole('button', { name: 'Production (1)' }) as HTMLButtonElement;
  expect(cluster.disabled).toBe(true);
  fireEvent.click(cluster);
  expect(input.onSelectCluster).not.toHaveBeenCalled();
});

it('shows a catalog failure without offering stale cluster shortcuts', () => {
  render(<WorkspaceSidebar {...props()} targetsStatus="error" />);
  expect(screen.getByText('目标加载失败，请重新选择有效主机后发送。')).toBeTruthy();
  expect(screen.queryByRole('button', { name: 'Production (1)' })).toBeNull();
  expect(screen.getByRole('button', { name: 'Global conversation' })).toBeTruthy();
});

it('nests sessions under their server projects while global conversations remain visible', () => {
  const input = props();
  input.sessions.push({ ...input.sessions[0], id: 'bound', title: 'Cluster conversation', workspaceClusterId: 42 });
  const view = render(<WorkspaceSidebar {...input} activeWorkspaceClusterId={42} />);
  expect(screen.getByRole('button', { name: 'Cluster conversation' })).toBeTruthy();
  expect(within(screen.getByRole('region', { name: 'Production (1)' })).getByRole('button', { name: 'Cluster conversation' })).toBeTruthy();
  expect(within(screen.getByRole('region', { name: '全局会话' })).getByRole('button', { name: 'Global conversation' })).toBeTruthy();
  view.rerender(<WorkspaceSidebar {...input} activeWorkspaceClusterId={null} />);
  expect(screen.getByRole('button', { name: 'Cluster conversation' })).toBeTruthy();
  expect(screen.getByRole('button', { name: 'Global conversation' })).toBeTruthy();
});

it('only shows in-progress conversations supplied by real runtime state and removes the legacy entrance', () => {
  const input = props();
  const view = render(<WorkspaceSidebar {...input} />);
  expect(screen.queryByRole('region', { name: '最近会话' })).toBeNull();
  expect(screen.queryByRole('button', { name: /旧版记录|Legacy history/ })).toBeNull();
  markRecentSession('1', 'direct', getSessionEpoch());
  view.rerender(<WorkspaceSidebar {...input} />);
  const running = screen.getByRole('region', { name: '最近会话' });
  fireEvent.click(within(running).getByRole('button', { name: /Direct conversation/ }));
  expect(input.onSelectSession).toHaveBeenCalledWith('direct');
  expect(within(running).queryByText('Global conversation')).toBeNull();
});

it('keeps a recent project conversation inside its project instead of moving it to recent', () => {
  const input = props();
  input.sessions.push({ ...input.sessions[0], id: 'bound', title: 'Project recent', workspaceClusterId: 42 });
  markRecentSession('1', 'bound', getSessionEpoch());
  render(<WorkspaceSidebar {...input} activeWorkspaceClusterId={42} />);
  const project = screen.getByRole('region', { name: 'Production (1)' });
  expect(within(project).getByRole('button', { name: /Project recent/ })).toBeTruthy();
  expect(screen.queryByRole('region', { name: '最近会话' })).toBeNull();
});

it('starts a new conversation inside a project from the project action', () => {
  const input = props();
  input.onNewChatInProject = vi.fn();
  render(<WorkspaceSidebar {...input} />);
  fireEvent.click(screen.getByRole('button', { name: '在此项目新建会话' }));
  expect(input.onNewChatInProject).toHaveBeenCalledWith('42');
});

it('expands and collapses a project conversation list again', () => {
  const input = props();
  for (let index = 0; index < 7; index += 1) {
    input.sessions.push({ ...input.sessions[0], id: `project-${index}`, title: `Project ${index}`,
      workspaceClusterId: 42 });
  }
  render(<WorkspaceSidebar {...input} />);
  const project = screen.getByRole('region', { name: 'Production (1)' });
  expect(within(project).getAllByRole('button', { name: /Project \d/ })).toHaveLength(5);
  fireEvent.click(within(project).getByRole('button', { name: '加载更多' }));
  expect(within(project).getAllByRole('button', { name: /Project \d/ })).toHaveLength(7);
  fireEvent.click(within(project).getByRole('button', { name: '收起' }));
  expect(within(project).getAllByRole('button', { name: /Project \d/ })).toHaveLength(5);
});

it('keeps conversation order and focus when a view makes the selected work record newest', () => {
  const input = props();
  const work = { state: 'IN_WORK' as const, unreadCount: 0, failedRunCount: 0,
    aggregateUnreadCount: 0, aggregateFailedRunCount: 0, activeDescendantCount: 0 };
  const global = { ...work, sessionId: 'global' };
  const direct = { ...work, sessionId: 'direct' };
  const view = render(<WorkspaceSidebar {...input} workStates={{ global, direct }} />);
  const recent = screen.getByRole('region', { name: '最近会话' });
  const rows = () => within(recent).getAllByRole('button', { name: /conversation/ });
  const original = rows();
  const selected = original[1];
  selected.focus();
  fireEvent.click(selected);
  view.rerender(<WorkspaceSidebar {...input} currentSessionId="direct"
    workStates={{ direct: { ...direct, viewedAt: '2026-12-30T05:43:20Z' }, global }} />);
  expect(rows()).toEqual(original);
  expect(document.activeElement).toBe(selected);
  expect(selected.getAttribute('aria-current')).toBe('page');
  view.rerender(<WorkspaceSidebar {...input} currentSessionId="direct"
    sessions={[...input.sessions].reverse()} workStates={{ global, direct }} />);
  expect(rows()[0]).toBe(selected);
});

it('preserves the expanded window after opening a deep link beyond the first page', () => {
  const input = props();
  input.sessions = Array.from({ length: 15 }, (_, i) => ({ ...input.sessions[0], id: `row-${i}`, title: `Row ${i}` }));
  const view = render(<WorkspaceSidebar {...input} currentSessionId="row-10" />);
  const row = screen.getByRole('button', { name: 'Row 9' });
  fireEvent.click(row);
  view.rerender(<WorkspaceSidebar {...input} currentSessionId="row-9" />);
  expect(screen.getByRole('button', { name: 'Row 10' })).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: '加载更多' }));
  expect(screen.getByRole('button', { name: 'Row 14' })).toBeTruthy();
});

it('expands the recent conversation list beyond the first five', () => {
  const input = props();
  for (let index = 0; index < 7; index += 1) {
    const id = `recent-${index}`;
    input.sessions.push({ id, title: `Recent ${index}`, provider: 'default', messageCount: 1, createdAt: '', updatedAt: '' });
    markRecentSession('1', id, getSessionEpoch());
  }
  render(<WorkspaceSidebar {...input} />);
  const recent = screen.getByRole('region', { name: '最近会话' });
  expect(within(recent).getAllByRole('button', { name: /Recent \d/ })).toHaveLength(5);
  fireEvent.click(within(recent).getByRole('button', { name: '加载更多' }));
  expect(within(recent).getAllByRole('button', { name: /Recent \d/ })).toHaveLength(7);
});

it('expands a delegated child session under its parent in the sidebar', () => {
  const input = props();
  input.sessions.push({ ...input.sessions[1], id: 'child', parentSessionId: 'direct', title: 'Delegated task', agentName: 'operations' });
  render(<WorkspaceSidebar {...input} />);
  expect(screen.queryByRole('button', { name: 'Delegated task' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: '展开子会话' }));
  expect(screen.getByRole('button', { name: /Delegated task/ })).toBeTruthy();
});

it('allows an empty cluster to be selected as a workspace', () => {
  const input = props();
  input.targetTreeData[0].children = [];
  render(<WorkspaceSidebar {...input} />);
  fireEvent.click(screen.getByRole('button', { name: 'Production (1)' }));
  expect(input.onSelectCluster).toHaveBeenCalledWith('42');
});

it('keeps project conversations readable when the project catalog is unavailable', () => {
  const input = props();
  input.sessions.push({ ...input.sessions[0], id: 'bound', title: 'Unavailable project conversation', workspaceClusterId: 42 });
  render(<WorkspaceSidebar {...input} targetsStatus="error" />);
  const retained = screen.getByRole('region', { name: '暂不可用项目的会话' });
  fireEvent.click(within(retained).getByRole('button', { name: 'Unavailable project conversation' }));
  expect(input.onSelectSession).toHaveBeenCalledWith('bound');
  expect(input.onSelectCluster).not.toHaveBeenCalled();
});

function status(sessionId: string, changes: Partial<WorkspaceSessionStatus> = {}): WorkspaceSessionStatus {
  return { sessionId, parentSessionId: null, workspaceClusterId: null, runId: 'run-1',
    runStatus: 'COMPLETED', finalized: true, statusVersion: 1, active: false,
    activeDescendantCount: 0, aggregateRunStatus: 'COMPLETED', ...changes };
}

it('uses global authoritative activity, deduplicates roots, and hides delegated children from project groups', () => {
  const input = props();
  input.sessions.push({ ...input.sessions[0], id: 'child', parentSessionId: 'direct', title: 'Delegated task', workspaceClusterId: 42 });
  markRecentSession('1', 'direct', getSessionEpoch());
  render(<WorkspaceSidebar {...input} workspaceStatusState="ready"
    workspaceStatus={{ serverTime: 'now', sessions: [status('global'), status('direct', {
      active: true, activeDescendantCount: 1, aggregateRunStatus: 'RUNNING',
    }), status('child', { parentSessionId: 'direct', runStatus: 'RUNNING', finalized: false, active: true, aggregateRunStatus: 'RUNNING' })] }} />);
  const running = screen.getByRole('region', { name: '进行中' });
  expect(within(running).getByRole('button', { name: /Direct conversation/ })).toBeTruthy();
  expect(within(running).queryByText('Global conversation')).toBeNull();
  expect(screen.getAllByText('Direct conversation')).toHaveLength(1);
  expect(screen.queryByText('Delegated task')).toBeNull();
});

it('retains the running row and focus on a failed refresh but stops claiming live activity until recovery', () => {
  const input = props();
  markRecentSession('1', 'direct', getSessionEpoch());
  const snapshot = { serverTime: 'old', sessions: [status('direct', { active: true, runStatus: 'RUNNING', finalized: false })] };
  const view = render(<WorkspaceSidebar {...input} workspaceStatusState="ready" workspaceStatus={snapshot} />);
  const running = screen.getByRole('region', { name: '进行中' });
  const row = within(running).getByRole('button', { name: /Direct conversation/ });
  expect(within(row).getByLabelText('运行中')).toBeTruthy();
  fireEvent.click(screen.getByRole('button', { name: /项目.*\d/ }));
  row.focus();
  view.rerender(<WorkspaceSidebar {...input} workspaceStatusState="error" workspaceStatus={snapshot} />);
  expect(screen.getByRole('status').textContent).toContain('暂时无法获取运行状态，会话可能仍在运行。');
  expect(screen.queryByRole('region', { name: '最近会话' })).toBeNull();
  expect(screen.getAllByText('Direct conversation')).toHaveLength(1);
  expect(document.activeElement).toBe(row);
  expect(within(row).getByRole('img', { name: '状态未知' })).toBeTruthy();
  expect(running.querySelector('.workspace-running-dot')).toBeNull();
  view.rerender(<WorkspaceSidebar {...input} workspaceStatusState="ready" workspaceStatus={snapshot} />);
  expect(document.activeElement).toBe(row);
  expect(within(row).getByLabelText('运行中')).toBeTruthy();
  expect(screen.queryByRole('status')).toBeNull();
  view.rerender(<WorkspaceSidebar {...input} workspaceStatusState="ready"
    workspaceStatus={{ serverTime: 'new', sessions: [status('direct')] }} />);
  expect(screen.queryByRole('region', { name: '进行中' })).toBeNull();
  const recent = screen.getByRole('region', { name: '最近会话' });
  expect(within(recent).getByRole('img', { name: '已完成' })).toBeTruthy();
});

it('keeps a confirmed local stream live on failure without promoting unrelated sessions', () => {
  const input = props();
  const view = render(<WorkspaceSidebar {...input} runningSessionIds={['direct']} workspaceStatusState="error" />);
  const running = screen.getByRole('region', { name: '进行中' });
  expect(within(running).getByLabelText('运行中')).toBeTruthy();
  expect(within(running).queryByText('Global conversation')).toBeNull();
  view.rerender(<WorkspaceSidebar {...input} runningSessionIds={['direct']} workspaceStatusState="error"
    workspaceStatus={{ serverTime: 'old', sessions: [status('direct')] }} />);
  expect(within(running).getByLabelText('运行中')).toBeTruthy();
  expect(within(running).queryByRole('img', { name: '已完成' })).toBeNull();
});

it('keeps delegated sessions out of ordinary roots even without a loaded status snapshot', () => {
  const input = props();
  input.sessions.push({ ...input.sessions[0], id: 'child', parentSessionId: 'direct', title: 'Delegated task' });
  render(<WorkspaceSidebar {...input} runningSessionIds={['child']} />);
  expect(screen.queryByText('Delegated task')).toBeNull();
  expect(screen.queryByRole('region', { name: '最近会话' })).toBeNull();
});
