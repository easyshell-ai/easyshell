import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ConfigProvider } from 'antd';
import type { AxiosAdapter, InternalAxiosRequestConfig } from 'axios';
import request, { clearSession } from '../../api/request';
import { getChildChatSessions } from '../../api/ai';
import type { AiChatSession } from '../../types';
import ChildSessionsPanel, { RunningSubagentsStrip } from './ChildSessionsPanel';

vi.mock('react-i18next', async importOriginal => {
  const bundle = (await import('../../i18n/locales/zh-CN.json')).default as Record<string, unknown>;
  const translate = (key: string, options?: { defaultValue?: string }) => {
    let value: unknown = bundle;
    for (const part of key.split('.')) value = value && typeof value === 'object' ? (value as Record<string, unknown>)[part] : undefined;
    return typeof value === 'string' ? value : options?.defaultValue ?? key;
  };
  return {
    ...await importOriginal<typeof import('react-i18next')>(),
    useTranslation: () => ({ t: translate }),
  };
});
const originalAdapter = request.defaults.adapter;
const session = (id: string, parentSessionId?: string): AiChatSession => ({
  id, parentSessionId, agentName: `Agent ${id}`, title: `Task ${id}`, provider: '',
  messageCount: 0, createdAt: '', updatedAt: '',
});
const run = { runId: 'run-child', sessionId: 'child', status: 'RUNNING', oldestSequence: 1, latestSequence: 0,
  content: '', contentTruncated: false, events: [], recoveryScope: 'PROCESS_LOCAL' };
let calls: InternalAxiosRequestConfig[];
let handler: (config: InternalAxiosRequestConfig) => unknown | Promise<unknown>;
beforeEach(() => {
  calls = [];
  handler = config => {
    if (config.url === '/v1/ai/chat/sessions') return [session('parent'), session('child', 'parent'), session('other', 'elsewhere')];
    if (config.url?.endsWith('/recovery')) return { sessionId: 'child', messages: [], run };
    return null;
  };
  request.defaults.adapter = (async config => {
    calls.push(config);
    return { status: 200, statusText: 'OK', headers: {}, config, data: { code: 200, data: await handler(config) } };
  }) satisfies AxiosAdapter;
});
afterEach(() => { cleanup(); vi.useRealTimers(); vi.restoreAllMocks(); request.defaults.adapter = originalAdapter; });

const status = (sessionId: string) => ({ sessionId, parentSessionId: 'parent', workspaceClusterId: null,
  runId: `run-${sessionId}`, runStatus: 'RUNNING' as const, finalized: false, statusVersion: 1, active: true,
  activeDescendantCount: 0, aggregateRunStatus: 'RUNNING' as const });
const workspaceStatus = { serverTime: '', sessions: [status('child'), status('late-child')] };
const view = (onOpenSession = vi.fn(), parentSessionId: string | null = 'parent') =>
  <ConfigProvider theme={{ token: { motion: false } }}>
    <ChildSessionsPanel parentSessionId={parentSessionId} workspaceStatus={workspaceStatus} onOpenSession={onOpenSession} />
  </ConfigProvider>;

describe('child session list boundaries', () => {
  it('skips full-list reads for known children and reconciles newly advertised children once after foreground', async () => {
    vi.useFakeTimers();
    const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(false);
    const parent = { ...status('parent'), parentSessionId: null };
    const sessions = [session('parent'), session('child', 'parent')];
    const panel = (added: boolean) => <ChildSessionsPanel parentSessionId="parent" running sessions={sessions}
      workspaceStatus={{ serverTime: '', sessions: [parent, status('child'), ...(added ? [status('late-child')] : [])] }}
      onOpenSession={vi.fn()} />;
    const rendered = render(panel(false));
    await act(() => vi.advanceTimersByTimeAsync(60000));
    expect(calls).toHaveLength(0);
    expect(screen.getByRole('button', { name: /Agent child/ })).toBeTruthy();
    hidden.mockReturnValue(true);
    fireEvent(document, new Event('visibilitychange'));
    rendered.rerender(panel(true));
    await act(() => vi.advanceTimersByTimeAsync(60000));
    expect(calls).toHaveLength(0);
    handler = () => [...sessions, session('late-child', 'parent')];
    hidden.mockReturnValue(false);
    await act(async () => {
      document.dispatchEvent(new Event('visibilitychange'));
      document.dispatchEvent(new Event('visibilitychange'));
    });
    expect(screen.getByRole('button', { name: /Agent late-child/ })).toBeTruthy();
    await act(() => vi.advanceTimersByTimeAsync(60000));
    expect(calls).toHaveLength(1);
  });

  it('filters the real GET session response by exact parent id', async () => {
    const response = await getChildChatSessions('parent');
    expect(response.data.map(item => item.id)).toEqual(['child']);
    expect(calls.map(call => [call.method, call.url])).toEqual([['get', '/v1/ai/chat/sessions']]);
  });

  it('shares only the in-flight metadata read and separates parents, foreground and account changes', async () => {
    const first = getChildChatSessions('parent');
    const second = getChildChatSessions('elsewhere');
    document.dispatchEvent(new Event('visibilitychange'));
    const resumed = getChildChatSessions('parent');
    const results = await Promise.all([first, second, resumed]);
    expect(results.map(result => result.data.map(item => item.id))).toEqual([['child'], ['other'], ['child']]);
    expect(calls).toHaveLength(2);
    const prior = getChildChatSessions('parent');
    clearSession();
    const next = getChildChatSessions('parent');
    await expect(prior).rejects.toBeInstanceOf(Error);
    expect((await next).data.map(item => item.id)).toEqual(['child']);
    expect(calls).toHaveLength(4);
  });

  it('shows children in one line and opens the main conversation on click', async () => {
    const open = vi.fn();
    render(view(open));
    expect(await screen.findByText('子任务')).toBeTruthy();
    const child = await screen.findByRole('button', { name: /Agent child.*运行中/ });
    expect(screen.queryByRole('button', { name: /Task other/ })).toBeNull();
    expect(screen.getAllByText('运行中').length).toBeGreaterThan(0);
    fireEvent.click(child);
    expect(open).toHaveBeenCalledWith('child');
    expect(calls.every(call => call.method === 'get')).toBe(true);
  });

  it('does not lend an obsolete pending list to a new view after switching away and back', async () => {
    let release!: () => void;
    handler = () => new Promise(resolve => { release = () => resolve([session('stale', 'parent')]); });
    const rendered = render(view());
    await act(async () => {});
    expect(calls).toHaveLength(1);
    rendered.rerender(view(vi.fn(), null));
    handler = () => [session('current', 'parent')];
    rendered.rerender(view());
    await act(async () => {});
    expect(calls).toHaveLength(2);
    expect(screen.getByText('Agent current')).toBeTruthy();
    await act(async () => { release(); });
    expect(screen.queryByText('Agent stale')).toBeNull();
    expect(screen.getByText('Agent current')).toBeTruthy();
  });

  it('shows completed children with their final status', async () => {
    const completed = { ...workspaceStatus, sessions: [status('child'), status('late-child')]
      .map(item => ({ ...item, active: false, finalized: true, runStatus: 'COMPLETED' as const, aggregateRunStatus: 'COMPLETED' as const })) };
    render(<ConfigProvider theme={{ token: { motion: false } }}>
      <ChildSessionsPanel parentSessionId="parent" workspaceStatus={completed} onOpenSession={vi.fn()} />
    </ConfigProvider>);
    expect(await screen.findByText('子任务')).toBeTruthy();
    expect(screen.getAllByText('已完成').length).toBeGreaterThan(0);
  });

  it('renders nothing without a parent or children', async () => {
    render(view(vi.fn(), null));
    await act(async () => {});
    expect(screen.queryByText('子任务')).toBeNull();
    cleanup();
    handler = () => [];
    render(view());
    await act(async () => {});
    expect(screen.queryByText('子任务')).toBeNull();
  });

  it('discovers children created after the first list read through GET polling', async () => {
    vi.useFakeTimers();
    let added = false;
    handler = () => added ? [session('late-child', 'parent')] : [];
    await act(async () => { render(view()); });
    expect(calls).toHaveLength(1);
    added = true;
    await act(async () => { await vi.advanceTimersByTimeAsync(8000); });
    expect(screen.getByText('子任务')).toBeTruthy();
    expect(screen.getByRole('button', { name: /Agent late-child/ })).toBeTruthy();
    expect(calls.filter(call => call.url === '/v1/ai/chat/sessions')).toHaveLength(2);
    expect(calls.every(call => call.method === 'get')).toBe(true);
  });

  it('pins running sub-agents in RunningSubagentsStrip and hides completely once all finish', () => {
    const open = vi.fn();
    const sessions = [session('parent'), session('child', 'parent'), session('done-child', 'parent')];
    const mixedStatus = {
      serverTime: '',
      sessions: [
        status('child'),
        { ...status('done-child'), active: false, finalized: true, runStatus: 'COMPLETED' as const, aggregateRunStatus: 'COMPLETED' as const },
      ],
    };
    const { rerender } = render(<ConfigProvider theme={{ token: { motion: false } }}>
      <RunningSubagentsStrip parentSessionId="parent" sessions={sessions} workspaceStatus={mixedStatus} onOpenSession={open} />
    </ConfigProvider>);
    const runningBtn = screen.getByRole('button', { name: /Agent child.*运行中/ });
    expect(screen.queryByRole('button', { name: /done-child/ })).toBeNull();
    fireEvent.click(runningBtn);
    expect(open).toHaveBeenCalledWith('child');

    const allDone = {
      serverTime: '',
      sessions: mixedStatus.sessions.map(item => ({
        ...item, active: false, finalized: true, runStatus: 'COMPLETED' as const, aggregateRunStatus: 'COMPLETED' as const,
      })),
    };
    rerender(<ConfigProvider theme={{ token: { motion: false } }}>
      <RunningSubagentsStrip parentSessionId="parent" sessions={sessions} workspaceStatus={allDone} onOpenSession={open} />
    </ConfigProvider>);
    expect(screen.queryByRole('status', { name: '子任务' })).toBeNull();
  });
});
