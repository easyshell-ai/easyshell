import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ConfigProvider } from 'antd';
import type { AxiosAdapter, InternalAxiosRequestConfig } from 'axios';
import request, { setToken } from '../../api/request';
import { getChildChatSessions } from '../../api/ai';
import type { AgentEvent, AiChatSession } from '../../types';
import ChildSessionsPanel from './ChildSessionsPanel';

const transport = vi.hoisted(() => ({ subscribe: vi.fn() }));
vi.mock('../../api/ai', async importOriginal => ({ ...await importOriginal<typeof import('../../api/ai')>(), sendChatRunStream: transport.subscribe }));
vi.mock('react-i18next', async importOriginal => ({ ...await importOriginal<typeof import('react-i18next')>(), useTranslation: () => ({ t: (_key: string, options: { defaultValue: string }) => options.defaultValue }) }));
vi.mock('../MarkdownContent', () => ({ default: ({ content }: { content: string }) => <div>{content}</div> }));
const originalAdapter = request.defaults.adapter;
const session = (id: string, parentSessionId?: string): AiChatSession => ({ id, parentSessionId, agentName: `Agent ${id}`, title: `Task ${id}`, provider: '', messageCount: 0, createdAt: '', updatedAt: '' });
let calls: InternalAxiosRequestConfig[];
let controllers: AbortController[];
let eventHandler: (event: AgentEvent) => void;
let handler: (config: InternalAxiosRequestConfig) => unknown | Promise<unknown>;
const run = { runId: 'run-child', sessionId: 'child', status: 'RUNNING', oldestSequence: 1, latestSequence: 0, content: '', contentTruncated: false, events: [], recoveryScope: 'PROCESS_LOCAL' };
beforeEach(() => {
  calls = [];
  controllers = [];
  transport.subscribe.mockReset().mockImplementation((_data, onEvent) => {
    eventHandler = onEvent;
    const controller = new AbortController();
    controllers.push(controller);
    return controller;
  });
  handler = config => {
    if (config.url === '/v1/ai/chat/sessions') return [session('parent'), session('child', 'parent'), session('other', 'elsewhere')];
    if (config.url?.endsWith('/recovery')) return { sessionId: 'child', messages: [{ id: 1, sessionId: 'child', role: 'user', content: 'delegated task', createdAt: '' }], run };
    return null;
  };
  request.defaults.adapter = (async config => {
    calls.push(config);
    return { status: 200, statusText: 'OK', headers: {}, config, data: { code: 200, data: await handler(config) } };
  }) satisfies AxiosAdapter;
});
afterEach(() => { cleanup(); vi.useRealTimers(); request.defaults.adapter = originalAdapter; });
const view = (parentSessionId: string | null = 'parent') => <ConfigProvider theme={{ token: { motion: false } }}><ChildSessionsPanel parentSessionId={parentSessionId} /></ConfigProvider>;

describe('child session read-only boundaries', () => {
  it('filters the real GET session response by exact parent id', async () => {
    const response = await getChildChatSessions('parent');
    expect(response.data.map(item => item.id)).toEqual(['child']);
    expect(calls.map(call => [call.method, call.url])).toEqual([['get', '/v1/ai/chat/sessions']]);
  });

  it('recovers an existing run, renders local events and stops only on explicit click', async () => {
    render(view());
    fireEvent.click(await screen.findByRole('button', { name: /Task child.*Agent child/ }));
    await screen.findByText('delegated task');
    expect(screen.queryByRole('textbox')).toBeNull();
    expect(screen.queryByText('Agent other')).toBeNull();
    expect(transport.subscribe).toHaveBeenCalledWith(null, expect.any(Function), expect.any(Function), expect.any(Function), run);
    expect(calls.every(call => call.method === 'get')).toBe(true);
    expect(screen.getAllByText('Working').length).toBeGreaterThan(0);
    expect(screen.getByText('User')).toBeTruthy();
    act(() => eventHandler({ type: 'ITERATION_START' }));
    expect(screen.queryByText('Task activity')).toBeNull();
    act(() => eventHandler({ type: 'CONTENT', content: 'child result password=hidden' }));
    expect(screen.getByText('child result password=***')).toBeTruthy();
    expect(document.body.textContent).not.toContain('hidden');
    act(() => eventHandler({ type: 'TOOL_CALL', toolName: 'read_file' }));
    expect(screen.getByText('read_file')).toBeTruthy();
    expect(screen.getByText('Using tool')).toBeTruthy();
    expect(screen.getByText('Agent')).toBeTruthy();
    expect(document.body.textContent).not.toMatch(/RUNNING|TOOL_CALL|ITERATION_START|assistant/);
    fireEvent.click(screen.getByRole('button', { name: 'Stop child task' }));
    await waitFor(() => expect(calls.filter(call => call.method === 'post').map(call => call.url)).toEqual(['/v1/ai/chat/runs/run-child/stop']));
    fireEvent.click(screen.getByRole('button', { name: 'Close' }));
    await waitFor(() => expect(controllers[0].signal.aborted).toBe(true));
    expect(calls.filter(call => call.method === 'post')).toHaveLength(1);
  });

  it('aborts on parent change and ignores late events from the previous child', async () => {
    const mounted = render(view());
    fireEvent.click(await screen.findByRole('button', { name: /Task child.*Agent child/ }));
    await screen.findByText('delegated task');
    const oldEvent = eventHandler;
    mounted.rerender(view('elsewhere'));
    await screen.findByRole('button', { name: /Task other.*Agent other/ });
    expect(controllers[0].signal.aborted).toBe(true);
    act(() => oldEvent({ type: 'CONTENT', content: 'stale content' }));
    expect(screen.queryByText('stale content')).toBeNull();
    expect(screen.queryByText('delegated task')).toBeNull();
  });

  it('uses persisted history when recovery is unavailable without starting a run', async () => {
    const original = handler;
    handler = config => {
      if (config.url?.endsWith('/recovery')) throw new Error('Unavailable');
      if (config.url?.endsWith('/messages')) return [{ id: 2, sessionId: 'child', role: 'assistant', content: 'saved result', createdAt: '' }];
      return original(config);
    };
    render(view());
    fireEvent.click(await screen.findByRole('button', { name: /Task child.*Agent child/ }));
    await screen.findByText('saved result');
    expect(transport.subscribe).not.toHaveBeenCalled();
    expect(calls.every(call => call.method === 'get')).toBe(true);
  });

  it('clears the drawer and subscription on account epoch change', async () => {
    render(view());
    fireEvent.click(await screen.findByRole('button', { name: /Task child.*Agent child/ }));
    await screen.findByText('delegated task');
    const before = calls.length;
    act(() => setToken('child-panel-new-account'));
    expect(controllers[0].signal.aborted).toBe(true);
    expect(screen.queryByText('delegated task')).toBeNull();
    expect(calls).toHaveLength(before);
  });

  it('discovers children created after the first list read through GET polling', async () => {
    vi.useFakeTimers();
    let added = false;
    handler = () => added ? [session('late-child', 'parent')] : [];
    await act(async () => { render(view()); });
    expect(calls).toHaveLength(1);
    added = true;
    await act(async () => { await vi.advanceTimersByTimeAsync(8000); });
    expect(screen.getByRole('button', { name: /Task late-child.*Agent late-child/ })).toBeTruthy();
    expect(calls.filter(call => call.url === '/v1/ai/chat/sessions')).toHaveLength(2);
    expect(calls.every(call => call.method === 'get')).toBe(true);
  });

  it('reloads persisted messages on a recovery event gap without posting', async () => {
    const original = handler;
    handler = config => config.url?.endsWith('/messages')
      ? [{ id: 3, sessionId: 'child', role: 'assistant', content: 'persisted after gap', createdAt: '' }]
      : original(config);
    render(view());
    fireEvent.click(await screen.findByRole('button', { name: /Task child.*Agent child/ }));
    await screen.findByText('delegated task');
    act(() => transport.subscribe.mock.calls[0][2](new Error('Event gap')));
    await screen.findByText('persisted after gap');
    expect(calls.every(call => call.method === 'get')).toBe(true);
  });

  it('drills into grandchildren and returns within one drawer without creating a run', async () => {
    handler = config => {
      if (config.url === '/v1/ai/chat/sessions') return [session('child', 'parent'), session('grandchild', 'child')];
      const id = config.url?.includes('/grandchild/') ? 'grandchild' : 'child';
      return { sessionId: id, messages: [{ id: id === 'child' ? 1 : 2, sessionId: id, role: 'assistant', content: `${id} history`, createdAt: '' }], run: { ...run, sessionId: id, runId: `run-${id}`, status: 'COMPLETED' } };
    };
    render(view());
    fireEvent.click(await screen.findByRole('button', { name: /Task child.*Agent child/ }));
    await screen.findByText('child history');
    fireEvent.click(await screen.findByRole('button', { name: /Task grandchild.*Agent grandchild/ }));
    await screen.findByText('grandchild history');
    expect(screen.getAllByRole('dialog')).toHaveLength(1);
    expect(screen.queryByText('child history')).toBeNull();
    fireEvent.click(screen.getByRole('button', { name: 'Back to parent' }));
    await screen.findByText('child history');
    fireEvent.click(screen.getByRole('button', { name: 'Back to parent' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(calls.every(call => call.method === 'get')).toBe(true);
    expect(transport.subscribe).not.toHaveBeenCalled();
  });

  it('ignores a stop response after the account epoch changes', async () => {
    let finish!: (value: null) => void;
    const original = handler;
    handler = config => config.url?.endsWith('/stop') ? new Promise<null>(resolve => { finish = resolve; }) : original(config);
    render(view());
    fireEvent.click(await screen.findByRole('button', { name: /Task child.*Agent child/ }));
    await screen.findByText('delegated task');
    fireEvent.click(screen.getByRole('button', { name: 'Stop child task' }));
    await waitFor(() => expect(finish).toBeTypeOf('function'));
    act(() => setToken('new-account-during-child-stop'));
    await act(async () => { finish(null); });
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(controllers[0].signal.aborted).toBe(true);
    expect(calls.filter(call => call.method === 'post').map(call => call.url)).toEqual(['/v1/ai/chat/runs/run-child/stop']);
  });

  it('clears a recovery error after the next successful two-second snapshot read', async () => {
    render(view());
    fireEvent.click(await screen.findByRole('button', { name: /Task child.*Agent child/ }));
    await screen.findByText('delegated task');
    act(() => transport.subscribe.mock.calls[0][2](new Error('Event gap')));
    await screen.findByText('Some child conversation updates are unavailable. Showing the available history.');
    await waitFor(() => expect(screen.queryByText('Some child conversation updates are unavailable. Showing the available history.')).toBeNull(), { timeout: 3500 });
    expect(calls.every(call => call.method === 'get')).toBe(true);
  });
});
