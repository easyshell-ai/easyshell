import { act, cleanup, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ConfigProvider } from 'antd';
import type { AxiosAdapter, InternalAxiosRequestConfig } from 'axios';
import request from '../../api/request';
import { getChildChatSessions } from '../../api/ai';
import type { AiChatSession } from '../../types';
import ChildSessionsPanel from './ChildSessionsPanel';

vi.mock('react-i18next', async importOriginal => ({
  ...await importOriginal<typeof import('react-i18next')>(),
  useTranslation: () => ({ t: (_key: string, options: { defaultValue: string }) => options.defaultValue }),
}));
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
afterEach(() => { cleanup(); vi.useRealTimers(); request.defaults.adapter = originalAdapter; });

const status = (sessionId: string) => ({ sessionId, parentSessionId: 'parent', workspaceClusterId: null,
  runId: `run-${sessionId}`, runStatus: 'RUNNING' as const, finalized: false, statusVersion: 1, active: true,
  activeDescendantCount: 0, aggregateRunStatus: 'RUNNING' as const });
const workspaceStatus = { serverTime: '', sessions: [status('child'), status('late-child')] };
const view = (onOpenSession = vi.fn(), parentSessionId: string | null = 'parent') =>
  <ConfigProvider theme={{ token: { motion: false } }}>
    <ChildSessionsPanel parentSessionId={parentSessionId} workspaceStatus={workspaceStatus} onOpenSession={onOpenSession} />
  </ConfigProvider>;

describe('child session list boundaries', () => {
  it('filters the real GET session response by exact parent id', async () => {
    const response = await getChildChatSessions('parent');
    expect(response.data.map(item => item.id)).toEqual(['child']);
    expect(calls.map(call => [call.method, call.url])).toEqual([['get', '/v1/ai/chat/sessions']]);
  });

  it('keeps children in a collapsed section and opens the main conversation on click', async () => {
    const open = vi.fn();
    render(view(open));
    const heading = await screen.findByText('子 Agent 任务');
    expect(screen.queryByRole('button', { name: /Task child/ })).toBeNull();
    fireEvent.click(heading);
    const child = await screen.findByRole('button', { name: /Task child.*Agent child/ });
    expect(screen.queryByRole('button', { name: /Task other/ })).toBeNull();
    expect(screen.getAllByText('Working').length).toBeGreaterThan(0);
    fireEvent.click(child);
    expect(open).toHaveBeenCalledWith('child');
    expect(calls.every(call => call.method === 'get')).toBe(true);
  });

  it('hides completed children while their parent message keeps the delegation result', async () => {
    const completed = { ...workspaceStatus, sessions: [status('child'), status('late-child')]
      .map(item => ({ ...item, active: false, finalized: true, runStatus: 'COMPLETED' as const, aggregateRunStatus: 'COMPLETED' as const })) };
    render(<ConfigProvider theme={{ token: { motion: false } }}>
      <ChildSessionsPanel parentSessionId="parent" workspaceStatus={completed} onOpenSession={vi.fn()} />
    </ConfigProvider>);
    await act(async () => {});
    expect(screen.queryByText('子 Agent 任务')).toBeNull();
  });

  it('renders nothing without a parent or children', async () => {
    render(view(vi.fn(), null));
    await act(async () => {});
    expect(screen.queryByText('子 Agent 任务')).toBeNull();
    cleanup();
    handler = () => [];
    render(view());
    await act(async () => {});
    expect(screen.queryByText('子 Agent 任务')).toBeNull();
  });

  it('discovers children created after the first list read through GET polling', async () => {
    vi.useFakeTimers();
    let added = false;
    handler = () => added ? [session('late-child', 'parent')] : [];
    await act(async () => { render(view()); });
    expect(calls).toHaveLength(1);
    added = true;
    await act(async () => { await vi.advanceTimersByTimeAsync(8000); });
    expect(screen.getByText('子 Agent 任务')).toBeTruthy();
    fireEvent.click(screen.getByText('子 Agent 任务'));
    expect(screen.getByRole('button', { name: /Task late-child.*Agent late-child/ })).toBeTruthy();
    expect(calls.filter(call => call.url === '/v1/ai/chat/sessions')).toHaveLength(2);
    expect(calls.every(call => call.method === 'get')).toBe(true);
  });
});
