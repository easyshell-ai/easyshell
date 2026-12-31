import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react';
import { ConfigProvider, message } from 'antd';
import { Profiler } from 'react';
import { MemoryRouter, useLocation, useNavigate } from 'react-router-dom';
import { afterEach, expect, it, vi } from 'vitest';
import { sendChatRunStream } from '../../../api/ai';
import type { RecoverableChatRun } from '../../../api/ai';
import type { ChatSnapshot } from '../../../api/chatSnapshot';
import request from '../../../api/request';
import { clearSession, getSessionEpoch } from '../../../api/request';
import { VerifiedSessionContext } from '../../../contexts/verifiedSession';
import type { AiChatMessage, AiChatSession } from '../../../types';
import AiChat from './index';
import { buildChatTimeline } from './timeline';
import ChatInput from './ChatInput';
import ChatMessages from './ChatMessages';
import WorkspaceSidebar from './WorkspaceSidebar';
import { CHAT_QUEUE_REFRESH_EVENT } from './queueSendNow';
import { useAiChat } from '../../../hooks/useAiChat';
import { classificationGuideFor } from '../../../i18n/classificationGuide';
import { chatConnectorLabels } from '../../../i18n/chatConnectors';
import cardReads from '../../../i18n/chatCardReads.json';
import draftCopy from '../../../i18n/businessDrafts.json';
import { clearChatDrafts, readChatDraft, writeChatDraft } from '../../../utils/chatDraft';

vi.mock('../../../api/ai', async importOriginal => ({
  ...await importOriginal<typeof import('../../../api/ai')>(),
  sendChatRunStream: vi.fn(),
}));
vi.mock('./timeline', { spy: true });
vi.mock('./ChatInput', { spy: true });
vi.mock('./ChatMessages', { spy: true });
vi.mock('./WorkspaceSidebar', { spy: true });
vi.mock('../../../hooks/useAiChat', { spy: true });
vi.mock('react-i18next', async () => {
  const { classificationGuideFor } = await import('../../../i18n/classificationGuide');
  const t = (key: string, options?: { defaultValue?: string }) => key === 'classificationGuide.chatStarter'
    ? classificationGuideFor('zh-CN').chatStarter : options?.defaultValue || key;
  return { useTranslation: () => ({ t, i18n: { language: 'en-US' } }), initReactI18next: { type: '3rdParty', init: () => {} } };
});

afterEach(async () => {
  cleanup();
  // Finish real AntD notices on the same clock that scheduled their leave frames.
  if (vi.isFakeTimers()) {
    await act(async () => { message.destroy(); });
    for (let frame = 0; frame < 4 && document.querySelector('.ant-message-notice'); frame++) {
      await act(async () => { vi.advanceTimersToNextFrame(); });
    }
    document.querySelectorAll('.ant-message-notice').forEach(notice => fireEvent.animationEnd(notice));
  }
  clearSession();
  clearChatDrafts();
  vi.mocked(sendChatRunStream).mockClear();
  Reflect.deleteProperty(HTMLElement.prototype, 'scrollIntoView');
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

function setupTimeline() {
  vi.useFakeTimers();
  Object.defineProperty(HTMLElement.prototype, 'scrollIntoView', { configurable: true, value: vi.fn() });
  vi.stubGlobal('ResizeObserver', class { observe() {} unobserve() {} disconnect() {} });
  vi.stubGlobal('matchMedia', vi.fn(() => ({
    matches: false, addListener: vi.fn(), removeListener: vi.fn(),
    addEventListener: vi.fn(), removeEventListener: vi.fn(),
  })));
  vi.spyOn(document, 'hidden', 'get').mockReturnValue(false);

  const sessionId = 'timeline-session';
  const sessionsPath = '/v1/ai/chat/sessions';
  const sessionPath = `${sessionsPath}/${sessionId}`;
  const session: AiChatSession = {
    id: sessionId, title: 'Previous conversation', provider: 'default', messageCount: 2,
    createdAt: '2026-11-23 10:00:00', updatedAt: '2026-11-23 10:00:02',
  };
  const messages: AiChatMessage[] = [
    { id: 1, sessionId, role: 'user', content: 'Earlier prompt', createdAt: '2026-11-23 10:00:01' },
    { id: 2, sessionId, role: 'assistant', content: 'Earlier answer', createdAt: '2026-11-23 10:00:02' },
  ];
  const snapshot: ChatSnapshot = {
    securityInvestigation: false,
    approvals: [
      { id: 'expired', sessionId, name: 'Snapshot-only approval', confirmationStatus: 'expired' },
      { id: 'live', sessionId, name: 'Snapshot label', canConfirm: true, createdAt: '2026-11-23 10:00:03' },
    ],
    questions: [], history: [], workStates: [],
  };
  const reads: Record<string, unknown> = {
    '/v1/auth/me': { id: 1 },
    '/v1/host/list': [],
    '/v1/cluster/chat-targets': [],
    '/agents/defaults': { defaultAgentKey: 'operations', slots: ['expert', 'operations', 'security']
      .map(key => ({ key, displayName: key, canBePrimary: true })) },
    '/agents/available-providers': [],
    '/v1/ai/config': { providers: {} },
    '/v1/ai/config/readiness': { aiEnabled: true, chatProvider: '', chatModel: '', chatReady: true,
      embeddingProvider: '', embeddingModel: '', embeddingReady: false, sopReady: false, missing: [] },
    '/v1/ai/providers/chat-catalog': [],
    '/v1/ai/workspace/status': { serverTime: '', sessions: [] },
    '/v1/ai/chat/work': [],
    '/v1/ai/chat/queue': [],
    '/v1/ai/auto-approve': { mode: 'OFF', levels: [], version: 0 },
    '/ai/usage': null,
    [`/v1/ai/chat/context/${sessionId}`]: { sessionId, revision: 7, canRestore: false, activeMessages: messages, revertedMessages: [] },
    [sessionsPath]: [session],
    [sessionPath]: { session },
    [`${sessionPath}/recovery`]: { sessionId, messages, run: null },
    [`${sessionPath}/evidence`]: { items: [] },
    [`${sessionPath}/compaction`]: null,
    [`${sessionPath}/snapshot`]: snapshot,
    [`${sessionPath}/approval-history`]: [],
    [`${sessionPath}/shell-invocations`]: [],
    [`${sessionPath}/todos`]: [],
    [`${sessionPath}/turn-stats`]: null,
  };
  return { reads, sessionId, sessionPath, sessionsPath, session, messages };
}

it('retires the whole chat view when a different verified user restores the same URL in the same epoch', async () => {
  const { reads, sessionId, sessionPath } = setupTimeline();
  const epoch = getSessionEpoch();
  const question = { id: 'ask', sessionId, runId: 'old', version: 1, state: 'PENDING',
    question: 'Private question', options: ['one'], createdAt: '2026-11-23 10:00:04' };
  reads[`${sessionPath}/snapshot`] = { opsSession: 'INCIDENT', questions: [question],
    approvals: [{ id: 'pending', sessionId, name: 'Private operation', canConfirm: true, source: 'ai_ops' }],
    history: [{ ...question, id: 'prior', state: 'ANSWERED', question: 'Private history' }], workStates: [] };
  reads[`${sessionPath}/approval-history`] = [{ taskId: 'done', name: 'Private receipt', approvalStatus: 'approved', state: 'SUCCESS' }];
  reads[`${sessionPath}/shell-invocations`] = [{ invocationId: 'invocation', toolName: 'executeScript',
    command: 'private-command', executionStatus: 'SUCCESS', receiptAvailable: true }];
  reads[`${sessionPath}/trace`] = [{ id: 1, role: 'tool_call', toolName: 'executeScript', toolArgs: '{"command":"private-trace"}' }];
  let switched = false;
  let restore!: () => void;
  const restoring = new Promise<void>(resolve => { restore = resolve; });
  const nextMessages = [{ id: 3, sessionId, role: 'assistant', content: 'New owner reply', createdAt: '2026-11-23 10:00:12' }];
  const get = vi.spyOn(request, 'get').mockImplementation(async path => {
    if (switched && (path.startsWith(`${sessionPath}/`) || path === `/v1/ai/chat/context/${sessionId}`)) {
      await restoring;
      if (path.endsWith('/recovery')) return { code: 200, data: { sessionId, messages: nextMessages, run: null } };
      if (path.endsWith('/snapshot')) return { code: 200, data: { approvals: [], questions: [], history: [], workStates: [] } };
      if (path.endsWith('/' + sessionId)) return { code: 200, data: { sessionId, revision: 2, activeMessages: nextMessages } };
      return { code: 200, data: [] };
    }
    return Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 };
  });
  const post = vi.spyOn(request, 'post').mockResolvedValue({ code: 200 });
  const page = (userId: number) => <VerifiedSessionContext.Provider value={{ epoch, userId }}>
    <MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>
  </VerifiedSessionContext.Provider>;
  const mounted = await act(async () => render(page(1)));
  const openShell = async () => {
    if (!screen.queryByRole('complementary', { name: 'workspace.shellExecution' })) {
      await act(async () => { fireEvent.click(screen.getAllByRole('button', { name: 'workspace.shellExecution' })[0]); });
    }
  };
  await openShell();
  const privateText = ['Private operation', 'Private question', 'Private history', 'Private receipt',
    'private-command', 'private-trace', 'Earlier answer'];
  const visiblePrivate = () => privateText.filter(text => document.body.textContent?.includes(text));
  expect(visiblePrivate()).toEqual(privateText);
  const old = vi.mocked(ChatMessages).mock.calls.at(-1)![0];
  expect(old.opsIncident).toBe(true);
  const renderStart = vi.mocked(ChatMessages).mock.calls.length;
  switched = true;
  get.mockClear();
  await act(async () => mounted.rerender(page(2)));
  await openShell();
  expect(visiblePrivate()).toEqual([]);
  expect(get.mock.calls.some(([path]) => path === `${sessionPath}/recovery`)).toBe(true);
  for (const [props] of vi.mocked(ChatMessages).mock.calls.slice(renderStart)) {
    expect(props.opsIncident).toBe(false);
    expect(props.pendingApprovals).toEqual([]);
    expect(props.pendingQuestions).toEqual([]);
    expect(props.questionHistory).toEqual([]);
    expect(props.approvalHistory).toEqual([]);
    expect(props.shellInvocations).toEqual([]);
  }
  await act(async () => { old.onApprove('pending'); });
  expect(post).not.toHaveBeenCalled();
  await act(async () => restore());
  expect(visiblePrivate()).toEqual([]);
  expect(screen.getByText('New owner reply')).toBeTruthy();
  const current = vi.mocked(useAiChat).mock.results.at(-1);
  expect(current?.type).toBe('return');
  if (current?.type === 'return') expect(current.value.opsSession).toBeFalsy();
});

it('joins slow queue polls, defers hidden queue events and restarts the interval after one reconciliation', async () => {
  const { reads, sessionId } = setupTimeline();
  const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(false);
  const queue = '/v1/ai/chat/queue';
  let release!: () => void;
  const pending = new Promise<void>(resolve => { release = resolve; });
  let calls = 0;
  vi.spyOn(request, 'get').mockImplementation(async path => {
    if (path === queue && ++calls === 1) await pending;
    return { code: 200, data: reads[path] };
  });
  await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>); });
  await act(() => vi.advanceTimersByTimeAsync(12000));
  expect(calls).toBe(1);
  hidden.mockReturnValue(true);
  await act(async () => {
    document.dispatchEvent(new Event('visibilitychange'));
    window.dispatchEvent(new CustomEvent(CHAT_QUEUE_REFRESH_EVENT, { detail: { sessionId } }));
    release();
    await vi.advanceTimersByTimeAsync(12000);
  });
  expect(calls).toBe(1);
  reads[queue] = [{ id: 13, sessionId, state: 'PENDING', delivery: 'queue', message: 'queued in background' }];
  hidden.mockReturnValue(false);
  await act(async () => {
    document.dispatchEvent(new Event('visibilitychange'));
    document.dispatchEvent(new Event('visibilitychange'));
  });
  expect(screen.getByText('queued in background', { selector: '.workspace-queued-text' })).toBeTruthy();
  await act(() => vi.advanceTimersByTimeAsync(4999));
  expect(calls).toBe(2);
  await act(() => vi.advanceTimersByTimeAsync(1));
  expect(calls).toBe(3);
});

it('releases both info subscriptions when folded, including across foreground events', async () => {
  const { reads, sessionId, sessionPath } = setupTimeline();
  const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(false);
  const get = vi.spyOn(request, 'get').mockImplementation(async path => ({ code: 200, data: reads[path] }));
  const infoReads = () => get.mock.calls.filter(([path]) => path === '/ai/usage' || path === `${sessionPath}/turn-stats`);
  const key = 'easyshell-right-collapsed';
  const stored = localStorage.getItem(key);
  localStorage.setItem(key, 'true');
  try {
    await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>); });
    const toggle = document.querySelector<HTMLButtonElement>('.workspace-header-panel-tools [aria-label="workspace.sessionInfo"]')!;
    expect(infoReads()).toHaveLength(0);
    await act(async () => { fireEvent.click(toggle); });
    expect(infoReads()).toHaveLength(2);
    fireEvent.click(toggle);
    await act(async () => {
      hidden.mockReturnValue(true);
      document.dispatchEvent(new Event('visibilitychange'));
      hidden.mockReturnValue(false);
      document.dispatchEvent(new Event('visibilitychange'));
      await vi.advanceTimersByTimeAsync(16000);
    });
    expect(infoReads()).toHaveLength(2);
  } finally {
    if (stored === null) localStorage.removeItem(key);
    else localStorage.setItem(key, stored);
  }
});

it('reconciles Stop through the exact run before allowing a new turn despite a stale RUNNING workspace poll', async () => {
  const { reads, messages, sessionId, sessionPath } = setupTimeline();
  const run = { sessionId, runId: 'stopping', status: 'RUNNING', finalized: false, content: '', contentTruncated: false,
    oldestSequence: 1, latestSequence: 0, recoveryScope: 'PROCESS_LOCAL', events: [] };
  const runPath = `/v1/ai/chat/runs/${run.runId}`;
  reads[`${sessionPath}/recovery`] = { sessionId, messages, run };
  reads['/v1/ai/workspace/status'] = { sessions: [{ sessionId, runId: run.runId, runStatus: 'RUNNING', active: true }] };
  reads[runPath] = { ...run, status: 'CANCELLED', finalized: true };
  const get = vi.spyOn(request, 'get').mockImplementation(async path => ({ code: 200, data: reads[path] }));
  let release!: () => void;
  const ack = new Promise<void>(resolve => { release = resolve; });
  const post = vi.spyOn(request, 'post').mockImplementation(async () => { await ack; return { code: 200, data: null }; });
  const controller = new AbortController();
  const send = vi.mocked(sendChatRunStream).mockReturnValue(controller);
  await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>); });
  fireEvent.click(screen.getByRole('button', { name: 'ai.chat.stop' }));
  expect(controller.signal.aborted).toBe(true);
  expect(post).toHaveBeenCalledExactlyOnceWith(`${runPath}/stop`);
  await act(async () => vi.advanceTimersByTimeAsync(1500));
  expect(get.mock.calls.some(([path]) => path === runPath)).toBe(false);
  expect(screen.queryByRole('button', { name: 'workspace.sendMessage' })).toBeNull();
  expect(send).toHaveBeenCalledOnce();
  await act(async () => release());
  expect(get.mock.calls.filter(([path]) => path === runPath)).toHaveLength(1);
  expect(screen.getByRole('button', { name: 'workspace.sendMessage' })).toBeTruthy();
  await act(async () => vi.advanceTimersByTimeAsync(5500));
  expect(screen.getByRole('button', { name: 'workspace.sendMessage' })).toBeTruthy();
  expect(screen.queryByText('workspace.queue.reconnecting')).toBeNull();
  expect(send).toHaveBeenCalledOnce();
  expect(post).toHaveBeenCalledOnce();
});

it('keeps history readable while recovery is down and unlocks only after a verified retry', async () => {
  const { reads, messages, sessionId, sessionPath } = setupTimeline();
  const recoveryPath = `${sessionPath}/recovery`;
  const queued = { sessionId, id: 1, message: 'already queued', state: 'PENDING', delivery: 'queue' };
  reads['/v1/ai/chat/queue'] = [queued];
  reads[`${sessionPath}/messages/page`] = { items: messages, hasMore: false };
  let offline = true;
  const get = vi.spyOn(request, 'get').mockImplementation(async path => {
    if (path === recoveryPath && offline) throw new Error('offline');
    return { code: 200, data: reads[path] };
  });
  const send = vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());
  const post = vi.spyOn(request, 'post');
  await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>); });
  expect(screen.getByText('Earlier answer')).toBeTruthy();
  expect(screen.getByText('workspace.runAccess.unverified')).toBeTruthy();
  expect(screen.queryByText('workspace.resourceSessionUnavailable')).toBeNull();
  const input = screen.getByRole<HTMLTextAreaElement>('textbox', { name: 'workspace.messageInput' });
  fireEvent.change(input, { target: { value: 'new prompt' } });
  fireEvent.keyDown(input, { key: 'Enter' });
  for (const name of ['workspace.sendMessage', 'workspace.sendNow', 'workspace.removeQueued', 'common.edit']) {
    expect(screen.getByRole<HTMLButtonElement>('button', { name }).disabled).toBe(true);
  }
  const controls = vi.mocked(ChatMessages).mock.calls.at(-1)![0];
  act(() => { controls.onSuggestedPrompt('suggestion'); controls.onRetry(); });
  expect(send).not.toHaveBeenCalled();
  expect(post).not.toHaveBeenCalled();
  offline = false;
  // Production omits the nullable run when the session has no last run.
  reads[recoveryPath] = { sessionId, messages, runtimeStatus: 'UNKNOWN', responseSource: 'NONE' };
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'common.retry' })); });
  expect(get.mock.calls.filter(([path]) => path === recoveryPath)).toHaveLength(2);
  expect(screen.queryByText('workspace.runAccess.unverified')).toBeNull();
  expect(input.value).toBe('new prompt');
  expect(send).not.toHaveBeenCalled();
  fireEvent.keyDown(input, { key: 'Enter' });
  expect(send).toHaveBeenCalledOnce();
  expect(send.mock.calls[0][0]).toMatchObject({ message: 'new prompt', sessionId });
});

it('uses only queue IDs to reconcile identical steers after a server event', async () => {
  const { reads, messages, sessionId, sessionPath } = setupTimeline();
  const run = { sessionId, runId: 'running', status: 'RUNNING', content: '', contentTruncated: false,
    oldestSequence: 1, latestSequence: 0, recoveryScope: 'PROCESS_LOCAL', events: [] };
  const queuePath = '/v1/ai/chat/queue';
  reads[`${sessionPath}/recovery`] = { sessionId, messages, run };
  const rows = [18, 19].map(id => ({ id, sessionId, message: 'same steer', delivery: 'steer', state: 'PENDING' }));
  vi.spyOn(request, 'get').mockImplementation(async path => ({ code: 200, data: reads[path] }));
  const send = vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());
  let index = 0;
  vi.spyOn(request, 'post').mockImplementation(async () => {
    const data = rows[index++];
    reads[queuePath] = rows.slice(0, index);
    return { code: 200, data };
  });
  await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>); });
  const input = screen.getByRole<HTMLTextAreaElement>('textbox', { name: 'workspace.messageInput' });
  for (const row of rows) {
    fireEvent.change(input, { target: { value: row.message } });
    await act(async () => { fireEvent.keyDown(input, { key: 'Enter', ctrlKey: true }); });
  }
  const pending = () => vi.mocked(ChatMessages).mock.calls.at(-1)![0].pendingMessages?.map(item => item.queueItemId);
  expect(pending()).toEqual([18, 19]);
  reads[queuePath] = [rows[0]];
  await act(async () => {
    send.mock.calls[0][1]({ type: 'STEER_APPLIED', sessionId, messageId: 700, content: 'same steer' });
    vi.advanceTimersToNextFrame();
  });
  expect(pending()).toEqual([18]);
  expect(document.querySelectorAll('.workspace-queued-item')).toHaveLength(1);
  expect(screen.getAllByText('same steer').filter(node => node.closest('.workspace-user-message'))).toHaveLength(2);
});

it('rechecks a temporarily unreadable run in place and withdraws its transcript on explicit denial', async () => {
  const { reads, sessionId, sessionPath, messages } = setupTimeline();
  const run = { sessionId, runId: 'in-progress', status: 'RUNNING', content: '', contentTruncated: false,
    oldestSequence: 1, latestSequence: 0, recoveryScope: 'PROCESS_LOCAL', events: [] };
  reads[`${sessionPath}/recovery`] = { sessionId, messages, run };
  const get = vi.spyOn(request, 'get').mockImplementation(async path => ({ code: 200, data: reads[path] }));
  const post = vi.spyOn(request, 'post');
  const send = vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());
  await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>); });
  const input = screen.getByRole<HTMLTextAreaElement>('textbox', { name: 'workspace.messageInput' });
  fireEvent.change(input, { target: { value: 'Unsent draft' } });
  await act(async () => send.mock.calls[0][2](Object.assign(new Error('Unavailable'), { status: 404, unavailable: true })));
  expect(screen.getByText('workspace.runAccess.temporary')).toBeTruthy();
  expect(screen.getByText('Earlier answer')).toBeTruthy();
  expect(screen.queryByText('workspace.resourceSessionUnavailable')).toBeNull();
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'common.retry' })); });
  expect(send).toHaveBeenCalledTimes(2);
  expect(send.mock.calls.every(call => call[0] === null)).toBe(true);
  expect(get.mock.calls.filter(([path]) => path === sessionPath)).toHaveLength(1);
  expect(get.mock.calls.filter(([path]) => path === `${sessionPath}/recovery`)).toHaveLength(2);
  expect(input.value).toBe('Unsent draft');
  await act(async () => send.mock.calls[1][2](Object.assign(new Error('Unavailable'), { status: 403, unavailable: true })));
  expect(screen.getByText('workspace.runAccess.denied')).toBeTruthy();
  expect(screen.queryByText('Earlier answer')).toBeNull();
  expect(screen.queryByRole('button', { name: 'common.retry' })).toBeNull();
  expect(screen.queryByText('workspace.resourceSessionUnavailable')).toBeNull();
  fireEvent.keyDown(input, { key: 'Enter' });
  expect(send).toHaveBeenCalledTimes(2);
  expect(post).not.toHaveBeenCalled();
});

it.each([true, false])('drops stale request detail results, errors and prompt callbacks on A → B → A (success: %s)', async ok => {
  const { reads, sessionId, sessionPath, sessionsPath } = setupTimeline();
  const other = `${sessionsPath}/other`;
  reads[other] = { session: { id: 'other' } };
  reads[`${other}/recovery`] = { sessionId: 'other', messages: [], run: null };
  reads['/v1/ai/chat/context/other'] = { sessionId: 'other', activeMessages: [], revision: 1 };
  const failure = vi.spyOn(message, 'error').mockImplementation(vi.fn());
  let release!: () => void;
  const wait = new Promise<void>(resolve => { release = resolve; });
  const get = vi.spyOn(request, 'get').mockImplementation(async path => {
    if (path === `${sessionPath}/messages/2/requests`) {
      await wait;
      if (!ok) throw new Error('late error');
      return { code: 404, errorCode: 'CHAT_REQUEST_UNAVAILABLE' };
    }
    return { code: 200, data: reads[path] };
  });
  function Switch() {
    const navigate = useNavigate();
    return <><button onClick={() => navigate('/ai/chat?session=other')}>Other</button>
      <button onClick={() => navigate(-1)}>Back to chat</button></>;
  }
  await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /><Switch /></MemoryRouter>); });
  const previous = vi.mocked(ChatMessages).mock.calls.at(-1)![0];
  act(() => previous.onViewProcess(2));
  expect(get.mock.calls.filter(([path]) => path === `${sessionPath}/messages/2/requests`)).toHaveLength(1);
  expect(get.mock.calls.filter(([path]) => path === `${sessionPath}/trace`)).toHaveLength(0);
  await act(async () => { fireEvent.click(screen.getByText('Other')); });
  await act(async () => { fireEvent.click(screen.getByText('Back to chat')); });
  await act(async () => { release(); previous.onSuggestedPrompt('stale prompt'); });
  expect(screen.getByText('Earlier answer')).toBeTruthy();
  expect(screen.queryByRole('dialog')).toBeNull();
  expect(failure).not.toHaveBeenCalled();
  expect(sendChatRunStream).not.toHaveBeenCalled();
});

it.each([false, true])('closes the request reader when the same answer survives a history revision (pending: %s)', async pending => {
  const { reads, messages, sessionId, sessionPath } = setupTimeline();
  const path = `${sessionPath}/messages/2/requests`;
  let release!: () => void;
  const wait = new Promise<void>(resolve => { release = resolve; });
  const get = vi.spyOn(request, 'get').mockImplementation(async url => {
    if (url !== path) return { code: 200, data: reads[url] };
    if (pending) await wait;
    return { code: 200, data: {
      sessionId, messageId: 2, runId: 'run', turnId: 'turn', attemptNo: 1, step: 0, total: 1, iteration: 1, retry: 0,
      delivery: 'SENT', outcome: 'UNKNOWN', mode: 'PLAN', compacted: false, inputs: [], tools: [], schemaBytes: 0,
      offerDigest: 'a'.repeat(64), instructions: [{ content: 'Old request content', sources: [
        { module: 'base', id: 'role', version: 1, sha256: 'b'.repeat(64), visibility: 'INCLUDED' },
      ] }],
    } };
  });
  await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>); });
  const before = vi.mocked(ChatMessages).mock.calls.at(-1)![0];
  await act(async () => { before.onViewProcess(2); });
  const signal = get.mock.calls.find(([url]) => url === path)?.[1]?.signal;
  expect(signal?.aborted).toBe(false);
  expect(screen.getByRole('dialog')).toBeTruthy();
  if (!pending) expect(screen.getByText('Old request content')).toBeTruthy();

  // Publish through the real hook, retaining the exact row objects, session and chat view.
  const chat = vi.mocked(useAiChat).mock.results.at(-1)!.value as ReturnType<typeof useAiChat>;
  expect(chat.history?.revision).toBe(7);
  act(() => {
    expect(chat.acceptContext({ sessionId, revision: 8, activeMessages: messages, revertedMessages: [], hasMore: false,
      branchSourceSessionId: null, branchFromMessageId: null, branchBoundary: null, canRestore: false,
      externalOperationsReverted: false })).toBe(true);
  });
  expect(screen.getByText('Earlier answer')).toBeTruthy();
  expect(signal?.aborted).toBe(true);
  expect(screen.queryByRole('dialog')).toBeNull();
  await act(async () => { release(); before.onViewProcess(2); });
  expect(screen.queryByText('Old request content')).toBeNull();
  expect(screen.queryByRole('dialog')).toBeNull();
  expect(get.mock.calls.filter(([url]) => url === path)).toHaveLength(1);
});

it('keeps a positive provisional assistant ID local until the actual answer is persisted', async () => {
  const { reads, sessionId, sessionPath } = setupTimeline();
  const get = vi.spyOn(request, 'get').mockImplementation(async path => ({ code: 200, data: reads[path] }));
  const send = vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());
  await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>); });
  fireEvent.change(screen.getByRole('textbox', { name: 'workspace.messageInput' }), { target: { value: 'New prompt' } });
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'workspace.sendMessage' })); });
  const [, event, , complete, , bind] = send.mock.calls[0];
  await act(async () => {
    event({ type: 'SESSION', sessionId });
    bind?.({ sessionId, runId: 'provisional-run', status: 'RUNNING', content: '', contentTruncated: false,
      oldestSequence: 1, latestSequence: 0, recoveryScope: 'PROCESS_LOCAL', events: [], presentationEvents: [] });
    event({ type: 'CONTENT', sessionId, content: 'Pending persistence' });
    complete();
  });
  const transcript = vi.mocked(ChatMessages).mock.calls.at(-1)![0];
  const provisional = transcript.messages.at(-1)!;
  expect(provisional).toMatchObject({ sessionId, role: 'assistant', content: 'Pending persistence' });
  expect(provisional.id).toBeGreaterThan(0);
  await act(async () => { transcript.onViewProcess(provisional.id); });
  expect(screen.getByRole('dialog')).toBeTruthy();
  expect(screen.queryByText('Model request')).toBeNull();
  expect(get.mock.calls.filter(([url]) => url.endsWith('/requests') || url === `${sessionPath}/trace`)).toHaveLength(0);
});

it('accepts a persisted older answer, but not inherited or synthetic rows on the same page', async () => {
  const { reads, sessionId, sessionPath, messages } = setupTimeline();
  const latest = messages.map(row => ({ ...row, id: row.id + 10 }));
  reads[`${sessionPath}/recovery`] = { sessionId, run: null, messages: latest, revision: 7, hasMoreMessages: true, nextBeforeId: 11 };
  reads[`/v1/ai/chat/context/${sessionId}`] = { sessionId, activeMessages: latest, revision: 7, hasMore: true, nextBeforeId: 11 };
  reads[`${sessionPath}/messages/page`] = { revision: 7, hasMore: false, items: [...messages,
    { ...messages[1], id: 3, sourceSessionId: 'parent' }, { ...messages[1], id: 4, toolName: 'lookup' },
    { ...messages[1], id: -1 }] };
  const get = vi.spyOn(request, 'get').mockImplementation(async path => ({ code: 200, data: reads[path] }));
  await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>); });
  await act(async () => { vi.mocked(ChatMessages).mock.calls.at(-1)![0].onLoadOlderMessages?.(); });
  const transcript = vi.mocked(ChatMessages).mock.calls.at(-1)![0];
  expect(transcript.messages.map(row => row.id)).toEqual([1, 2, 3, 4, -1, 11, 12]);
  for (const id of [3, 4, -1]) {
    await act(async () => { transcript.onViewProcess(id); });
    expect(screen.queryByText('Model request')).toBeNull();
  }
  await act(async () => { transcript.onViewProcess(2); });
  expect(get.mock.calls.filter(([url]) => url.endsWith('/requests')).map(([url]) => url))
    .toEqual([`${sessionPath}/messages/2/requests`]);
});

it.each(['owner', 'inherited', 'read-only', 'reverted'] as const)('recovers only active %s cards with an inline context GET', async scope => {
  const { reads, messages, sessionId, sessionPath } = setupTimeline();
  const context = `/v1/ai/chat/context/${sessionId}`;
  const evidence = `${sessionPath}/evidence`;
  const copy = cardReads['en-US'];
  const source = scope === 'inherited' ? { ...messages[1], sourceSessionId: 'original' } : messages[1];
  const reverted = scope === 'reverted';
  reads[context] = { sessionId, revision: 8, canRestore: reverted, activeMessages: reverted ? [] : [messages[0], source],
    revertedMessages: reverted ? messages : [] };
  reads[evidence] = { items: [{ kind: 'FORM', value: { id: 'm', version: 1, type: 'MANUAL_PLAN', fields: {} } }] };
  let release!: () => void;
  const wait = new Promise<void>(resolve => { release = resolve; });
  let retry = false;
  const read = vi.spyOn(request, 'get').mockImplementation(async path => {
    if (path === context) {
      if (!retry) throw { code: 'ERR_NETWORK' };
      await wait;
    }
    return { code: 200, data: reads[path] };
  });
  const post = vi.spyOn(request, 'post');
  const put = vi.spyOn(request, 'put');
  await act(async () => { render(<VerifiedSessionContext.Provider value={{ epoch: getSessionEpoch(), userId: 1 }}>
    <MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}${scope === 'read-only' ? '&view=evidence' : ''}`]}>
      <AiChat />
    </MemoryRouter></VerifiedSessionContext.Provider>); });
  const input = screen.getByRole<HTMLTextAreaElement>('textbox', { name: 'workspace.messageInput' });
  fireEvent.change(input, { target: { value: 'Unsent question' } });
  expect(screen.getByText('Earlier answer')).toBeTruthy();
  expect(read.mock.calls.some(([url]) => url === evidence)).toBe(false);
  const alert = screen.getByText(copy.contextFailed).closest<HTMLElement>('[role="alert"]')!;
  read.mockClear();
  retry = true;
  await act(async () => { fireEvent.click(within(alert).getByRole('button', { name: 'common.retry' })); });
  expect(screen.getByText(copy.contextLoading)).toBeTruthy();
  expect(read.mock.calls.map(([url]) => url)).toEqual([context]);
  await act(async () => { release(); });
  expect(screen.queryByText(copy.contextFailed)).toBeNull();
  expect(screen.queryByText(copy.contextLoading)).toBeNull();
  expect(!!screen.queryByRole('link', { name: draftCopy['en-US'].manual })).toBe(scope === 'owner');
  expect(read.mock.calls.filter(([url]) => url === evidence).map(([, config]) => config?.params))
    .toEqual(reverted ? [] : [{ messageId: 2 }]);
  expect(input.value).toBe('Unsent question');
  expect(post).not.toHaveBeenCalled();
  expect(put).not.toHaveBeenCalled();
  expect(sendChatRunStream).not.toHaveBeenCalled();
});

async function openSubmittedReceipt(type: 'OPS_PLAN' | 'SECURITY_SCAN') {
  const { reads, sessionId, sessionPath, sessionsPath, session } = setupTimeline();
  const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(false);
  const draft = { id: 'submitted', type, version: 2, businessId: 45, fields: {} };
  const draftPath = `/v1/ai/chat/drafts/${draft.id}`;
  const domain = type === 'OPS_PLAN' ? `/v1/ai/ops/plans/submission/${draft.id}` : '/v1/security/scans/45';
  const snapshot = (version: number, linked = 'linked-45') => type === 'OPS_PLAN'
    ? { id: 45, actorId: 1, version, submittedVersion: 1, enabled: true, initializationSessionId: linked,
      configuration: { sessionId: linked, status: 'WAITING' } }
    : { id: 45, actorUserId: 1, version, scanType: 'MANUAL', status: 'WAITING', aiSessionId: linked };
  reads[sessionsPath] = [session, { ...session, id: 'linked-45', title: 'Linked conversation' }];
  reads[`${sessionPath}/evidence`] = { items: [{ kind: 'FORM', value: draft }] };
  reads[draftPath] = draft;
  reads[`${draftPath}/reply`] = { status: 'COMPLETED', content: 'Private receipt reply' };
  reads[domain] = snapshot(4);
  const get = vi.spyOn(request, 'get').mockImplementation(async path => {
    if (path === domain && reads[path] == null) return { code: 503 };
    return { code: 200, data: reads[path] };
  });
  const calls = (path: string) => get.mock.calls.filter(([url]) => url === path).length;
  const post = vi.spyOn(request, 'post');
  await act(async () => { render(<VerifiedSessionContext.Provider value={{ epoch: getSessionEpoch(), userId: 1 }}>
    <MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>
  </VerifiedSessionContext.Provider>); });
  const card = () => document.querySelector<HTMLElement>('.business-receipt')!;
  const retry = async () => {
    const name = type === 'OPS_PLAN' ? 'common.retry' : 'common.refresh';
    await act(async () => { fireEvent.click(within(card()).getByRole('button', { name })); });
  };
  const cycle = async (pause: 'hide' | 'offline') => {
    const admissionReads = calls(sessionPath);
    const draftReads = calls(draftPath);
    const transition = async (away: boolean) => {
      await act(async () => {
        if (pause === 'hide') {
          hidden.mockReturnValue(away);
          document.dispatchEvent(new Event('visibilitychange'));
        } else window.dispatchEvent(new Event(away ? 'offline' : 'online'));
      });
    };
    await transition(true);
    expect(card()).toBeNull();
    expect(screen.queryByText('Private receipt reply')).toBeNull();
    await transition(false);
    expect(calls(sessionPath)).toBeGreaterThan(admissionReads);
    expect(calls(draftPath)).toBeGreaterThan(draftReads);
    expect(card()).toBeTruthy();
  };
  expect(within(card()).getAllByRole('link')).toHaveLength(2);
  if (type === 'OPS_PLAN') expect(within(card()).queryByRole('button')).toBeNull();
  expect(screen.getByText('Private receipt reply')).toBeTruthy();
  return {
    cycle, retry, card, post,
    respond: (version: number | null, linked?: string) => { reads[domain] = version == null ? null : snapshot(version, linked); },
    checks: () => calls(domain), replies: () => calls(`${draftPath}/reply`),
  };
}

it.each(['OPS_PLAN', 'SECURITY_SCAN'] as const)('rejects older %s snapshots after hide and offline admission withdrawal', async type => {
  const { cycle, retry, card, respond, checks, replies, post } = await openSubmittedReceipt(type);
  for (const pause of ['hide', 'offline'] as const) {
    const before = checks();
    const privateReads = replies();
    respond(3);
    await cycle(pause);
    expect(checks()).toBe(before + 1);
    expect(screen.getByText(draftCopy['en-US'].receiptFailed)).toBeTruthy();
    expect(within(card()).queryByRole('link')).toBeNull();
    expect(screen.queryByText('Private receipt reply')).toBeNull();
    expect(replies()).toBe(privateReads);
    if (type === 'OPS_PLAN') {
      respond(5, 'different-setup');
      await retry();
      expect(within(card()).queryByRole('link')).toBeNull();
      expect(replies()).toBe(privateReads);
    }
    respond(4);
    await retry();
    expect(within(card()).getAllByRole('link')).toHaveLength(2);
    expect(screen.getByText('Private receipt reply')).toBeTruthy();
  }
  expect(post).not.toHaveBeenCalled();
});

it.each(['OPS_PLAN', 'SECURITY_SCAN'] as const)('keeps %s retry exhaustion across admission remounts', async type => {
  const { cycle, retry, card, respond, checks, replies, post } = await openSubmittedReceipt(type);
  const before = checks();
  respond(null);
  await act(() => vi.advanceTimersByTimeAsync(5000));
  expect(screen.getByText(draftCopy['en-US'].receiptTemporary)).toBeTruthy();
  expect(within(card()).getAllByRole('link')).toHaveLength(2);
  await cycle('offline');
  expect(checks()).toBe(before + 2);
  expect(within(card()).queryByRole('link')).toBeNull();
  expect(card().querySelector('time')).toBeNull();
  await act(() => vi.advanceTimersByTimeAsync(65000));
  expect(checks()).toBe(before + 6);
  respond(3);
  await cycle('hide');
  expect(checks()).toBe(before + 6);
  expect(within(card()).queryByRole('link')).toBeNull();
  await retry();
  expect(checks()).toBe(before + 7);
  expect(screen.getByText(draftCopy['en-US'].receiptFailed)).toBeTruthy();
  expect(replies()).toBe(1);
  respond(5);
  await retry();
  expect(screen.getByText('Private receipt reply')).toBeTruthy();
  expect(post).not.toHaveBeenCalled();
});

it('withdraws the transcript instead of recovering from a context denial inside a server error', async () => {
  const { reads, sessionId, sessionPath } = setupTimeline();
  const read = vi.spyOn(request, 'get').mockImplementation(async path => {
    if (path === `/v1/ai/chat/context/${sessionId}`) throw { response: { status: 503, data: { errorCode: 'FORBIDDEN' } } };
    return { code: 200, data: reads[path] };
  });
  await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>); });
  expect(screen.getByText(cardReads['en-US'].contextDenied)).toBeTruthy();
  expect(screen.queryByText('Earlier answer')).toBeNull();
  expect(screen.queryByText('common.retry')).toBeNull();
  expect(read.mock.calls.some(([url]) => url === `${sessionPath}/evidence`)).toBe(false);
});

it('cancels the focused retry when navigating away and ignores a late denial after going back', async () => {
  const { reads, sessionId, sessionsPath } = setupTimeline();
  const context = `/v1/ai/chat/context/${sessionId}`;
  reads[`${sessionsPath}/other`] = { session: { id: 'other' } };
  reads[`${sessionsPath}/other/recovery`] = { sessionId: 'other', messages: [], run: null };
  reads['/v1/ai/chat/context/other'] = { sessionId: 'other', activeMessages: [], revision: 1 };
  let release!: () => void;
  const wait = new Promise<void>(resolve => { release = resolve; });
  let phase = 'failed';
  const read = vi.spyOn(request, 'get').mockImplementation(async path => {
    if (path === context && phase === 'failed') return { code: 503 };
    if (path === context && phase === 'pending') {
      await wait;
      return { code: 403 };
    }
    return { code: 200, data: reads[path] };
  });
  function Switch() {
    const navigate = useNavigate();
    return <><button onClick={() => navigate('/ai/chat?session=other')}>Other</button>
      <button onClick={() => navigate(-1)}>Back to chat</button></>;
  }
  await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /><Switch /></MemoryRouter>); });
  phase = 'pending';
  await act(async () => { fireEvent.click(screen.getByText('common.retry')); });
  const signal = read.mock.calls.filter(([path]) => path === context).at(-1)?.[1]?.signal;
  expect(signal?.aborted).toBe(false);
  await act(async () => { fireEvent.click(screen.getByText('Other')); });
  expect(signal?.aborted).toBe(true);
  phase = 'ready';
  await act(async () => { fireEvent.click(screen.getByText('Back to chat')); });
  await act(async () => { release(); });
  expect(screen.queryByText(cardReads['en-US'].contextDenied)).toBeNull();
  expect(screen.getByText('Earlier answer')).toBeTruthy();
});

it('can read an original answer from legacy recovery while the active context is still loading', async () => {
  const { reads, sessionId, sessionPath } = setupTimeline();
  const contextPath = `/v1/ai/chat/context/${sessionId}`;
  let release!: () => void;
  const wait = new Promise<void>(resolve => { release = resolve; });
  const get = vi.spyOn(request, 'get').mockImplementation(async path => {
    if (path === contextPath) await wait;
    return { code: 200, data: reads[path] };
  });
  await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>); });
  const transcript = vi.mocked(ChatMessages).mock.calls.at(-1)![0];
  expect(transcript.trustedContextMessages?.size).toBe(0);
  await act(async () => { transcript.onViewProcess(2); });
  const signal = get.mock.calls.find(([url]) => url === `${sessionPath}/messages/2/requests`)?.[1]?.signal;
  expect(signal?.aborted).toBe(false);
  await act(async () => { release(); });
  expect(signal?.aborted).toBe(true);
  expect(screen.queryByRole('dialog')).toBeNull();
});

it.each([['direct', 'recovery'], ['queue', 'recovery'], ['direct', 'snapshot'], ['queue', 'snapshot']])(
  'uses the incident binding for %s follow-ups from %s despite retired target preferences', async (delivery, source) => {
  const { sessionId, sessionPath, reads, messages } = setupTimeline();
  sessionStorage.setItem('easyshell-chat-target-preferences', JSON.stringify({ accountId: '1',
    sessions: [{ sessionId, ids: ['retired-host'], persistence: 'session' }] }));
  const run = delivery === 'queue' ? { sessionId, runId: 'ongoing', status: 'RUNNING', content: '', contentTruncated: false,
    oldestSequence: 1, latestSequence: 0, recoveryScope: 'PROCESS_LOCAL', events: [] } : null;
  reads[`${sessionPath}/recovery`] = { sessionId, messages, run, opsSession: source === 'recovery' ? 'INCIDENT' : undefined };
  reads[`${sessionPath}/snapshot`] = { approvals: [], questions: [], history: [], workStates: [],
    opsSession: source === 'snapshot' ? 'INCIDENT' : undefined };
  vi.spyOn(request, 'get').mockImplementation(async path => ({ code: 200, data: reads[path] }));
  const send = vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());
  const post = vi.spyOn(request, 'post').mockResolvedValue({ code: 200, data: {
    id: 1, sessionId, message: 'inspect', state: 'PENDING', delivery: 'queue',
  } });
  await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>); });
  const input = screen.getByRole('textbox', { name: 'workspace.messageInput' });
  fireEvent.change(input, { target: { value: 'inspect' } });
  const action = run ? 'workspace.queueMessage' : 'workspace.sendMessage';
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: action })); });
  if (run) expect(post.mock.calls[0]?.[0]).toBe('/v1/ai/chat/queue');
  const body = run ? post.mock.calls[0][1] : send.mock.calls[0]?.[0];
  expect(body).toMatchObject({ sessionId, message: 'inspect' });
  expect(body).not.toHaveProperty('targetAgentIds');
});

it('serializes keyboard and button follow-ups, including while the reader reconnects', async () => {
  const failure = vi.spyOn(message, 'error').mockImplementation(vi.fn());
  const { sessionId, sessionPath, reads, messages } = setupTimeline();
  const targetAgentIds = ['cluster_7', 'ungrouped'];
  reads['/v1/host/list'] = targetAgentIds.map(id => ({ id, hostname: id }));
  reads['/v1/cluster/chat-targets'] = [{ id: 7, name: 'Ops', membershipRevision: 1, agentIds: ['cluster_7'] }];
  sessionStorage.setItem('easyshell-chat-target-preferences', JSON.stringify({ accountId: '1',
    sessions: [{ sessionId, ids: targetAgentIds, persistence: 'session' }] }));
  const run = { sessionId, runId: 'ongoing', status: 'RUNNING', content: '', contentTruncated: false,
    oldestSequence: 1, latestSequence: 0, recoveryScope: 'PROCESS_LOCAL', events: [] };
  reads[`${sessionPath}/recovery`] = { sessionId, messages, run };
  vi.spyOn(request, 'get').mockImplementation(async path => ({ code: 200, data: reads[path] }));
  const send = vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());
  let finish!: (value: unknown) => void;
  const post = vi.spyOn(request, 'post').mockImplementation(() => new Promise(resolve => { finish = resolve; }));
  await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>); });
  act(() => {
    send.mock.calls[0][8]?.(true);
    vi.advanceTimersToNextFrame();
  });
  expect(screen.getByText('workspace.queue.reconnecting')).toBeTruthy();
  const input = screen.getByRole<HTMLTextAreaElement>('textbox', { name: 'workspace.messageInput' });
  fireEvent.change(input, { target: { value: 'one' } });
  fireEvent.keyDown(input, { key: 'Enter', ctrlKey: true });
  fireEvent.keyDown(input, { key: 'Enter', metaKey: true });
  fireEvent.click(screen.getByRole('button', { name: 'workspace.queueMessage' }));
  expect(post).toHaveBeenCalledExactlyOnceWith(`${sessionPath}/steer`, expect.objectContaining({
    message: 'one', deliveryKey: expect.any(String), expectedRunId: run.runId, targetAgentIds,
  }));
  fireEvent.change(input, { target: { value: 'two' } });
  await act(async () => finish({ code: 200, data: { id: 1, sessionId, message: 'one', state: 'PENDING', delivery: 'steer' } }));
  expect(input.value).toBe('two');
  fireEvent.keyDown(input, { key: 'Enter' });
  fireEvent.click(screen.getByRole('button', { name: 'workspace.queueMessage' }));
  expect(post).toHaveBeenCalledTimes(2);
  expect(post.mock.calls[1]).toMatchObject(['/v1/ai/chat/queue', { message: 'two', deliveryKey: expect.any(String), targetAgentIds }]);
  expect(post.mock.calls[1][1]).not.toHaveProperty('expectedRunId');
  fireEvent.change(input, { target: { value: 'three' } });
  await act(async () => finish({ code: 409, message: 'rejected' }));
  expect(failure).toHaveBeenCalledOnce();
  expect(input.value).toBe('three');
  expect(screen.getByText('workspace.queue.unconfirmed')).toBeTruthy();
  expect(send).toHaveBeenCalledOnce();
});

it.each(['composer', 'queued'] as const)('requires exact ASK consent for a %s send and keeps the draft on cancellation', async source => {
  const { sessionId, sessionPath, reads, messages } = setupTimeline();
  const run = { sessionId, runId: 'ask-run', status: 'WAITING_INPUT', assistantMessageId: 2, finalized: true };
  const ask = { id: 'ask-1', version: 7, sessionId, runId: run.runId, state: 'PENDING', requestType: 'ASK', question: 'Choose a host',
    options: ['First', 'Second'], allowText: true, createdAt: '2026-11-23 10:00:03', expiresAt: new Date(Date.now() + 60_000).toISOString() };
  reads[`${sessionPath}/recovery`] = { sessionId, messages, run, responseSource: 'MESSAGE' };
  const participantAsk = { ...ask, canReplaceWithMessage: false };
  reads[`${sessionPath}/snapshot`] = { approvals: [], questions: [participantAsk], history: [], workStates: [] };
  reads['/v1/ai/chat/queue'] = [{ id: 12, sessionId, state: 'PENDING', delivery: 'queue', message: 'queued text' }];
  vi.spyOn(request, 'get').mockImplementation(async path => ({ code: 200, data: reads[path] }));
  const post = vi.spyOn(request, 'post').mockResolvedValue({ code: 200, data: {
    id: 12, action: 'DISPATCHED', sessionId, runId: 'next',
  } });
  const send = vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());
  await act(async () => { render(<ConfigProvider theme={{ token: { motion: false } }}>
    <MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>
  </ConfigProvider>); });
  const input = screen.getByRole<HTMLTextAreaElement>('textbox', { name: 'workspace.messageInput' });
  fireEvent.change(input, { target: { value: 'new question' } });
  const open = async () => {
    await act(async () => {
      if (source === 'composer') fireEvent.keyDown(input, { key: 'Enter', ctrlKey: true });
      else fireEvent.click(screen.getByRole('button', { name: 'workspace.sendNow' }));
      await vi.advanceTimersByTimeAsync(50);
    });
  };
  await open();
  expect(screen.queryByRole('button', { name: 'workspace.queue.cancelQuestionConfirm' })).toBeNull();
  expect(send).not.toHaveBeenCalled();
  expect(post).not.toHaveBeenCalled();
  const ownerAsk = { ...ask, canReplaceWithMessage: true };
  reads[`${sessionPath}/snapshot`] = { approvals: [], questions: [ownerAsk], history: [], workStates: [] };
  await act(async () => {
    window.dispatchEvent(new CustomEvent('easyshell:chat-snapshot-refresh', { detail: { sessionId } }));
  });
  await open();
  expect(send).not.toHaveBeenCalled();
  expect(post).not.toHaveBeenCalled();
  await act(async () => {
    fireEvent.click(screen.getByRole('button', { name: 'workspace.queue.keepQuestion' }));
  });
  await act(async () => vi.advanceTimersByTimeAsync(500));
  expect(screen.queryByRole('button', { name: 'workspace.queue.cancelQuestionConfirm' })).toBeNull();
  expect(input.value).toBe('new question');
  expect(send).not.toHaveBeenCalled();
  expect(post).not.toHaveBeenCalled();
  await open();
  // A poll replacing the question while the dialog is open invalidates consent.
  const replacement = { ...ownerAsk, version: ask.version + 1 };
  reads[`${sessionPath}/snapshot`] = { approvals: [], questions: [replacement], history: [replacement], workStates: [] };
  await act(async () => {
    window.dispatchEvent(new CustomEvent('easyshell:chat-snapshot-refresh', { detail: { sessionId } }));
  });
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'workspace.queue.cancelQuestionConfirm' })); });
  await act(async () => vi.advanceTimersByTimeAsync(500));
  expect(input.value).toBe('new question');
  expect(send).not.toHaveBeenCalled();
  expect(post).not.toHaveBeenCalled();
  await open();
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'workspace.queue.cancelQuestionConfirm' })); });
  const expected = { id: replacement.id, version: replacement.version };
  if (source === 'composer') {
    expect(send).toHaveBeenCalledOnce();
    expect(send.mock.calls[0][0]).toMatchObject({ sessionId, message: 'new question', cancelQuestion: expected });
    expect(post).not.toHaveBeenCalled();
  } else {
    expect(send).not.toHaveBeenCalled();
    expect(post).toHaveBeenCalledExactlyOnceWith('/v1/ai/chat/queue/12/send-now', expected);
  }
});

it('blocks ordinary and queued sends during a protected approval wait', async () => {
  const { sessionId, sessionPath, reads } = setupTimeline();
  reads['/v1/ai/workspace/status'] = { sessions: [
    { sessionId, runId: 'protected', runStatus: 'WAITING_INPUT', turnStatus: 'WAITING_APPROVAL' },
  ] };
  reads[`${sessionPath}/snapshot`] = { approvals: [{ id: 'live', sessionId, name: 'Approve command', canConfirm: true }],
    questions: [], history: [], workStates: [] };
  reads['/v1/ai/chat/queue'] = [{ id: 12, sessionId, state: 'PENDING', delivery: 'queue', message: 'queued text' }];
  vi.spyOn(request, 'get').mockImplementation(async path => ({ code: 200, data: reads[path] }));
  const post = vi.spyOn(request, 'post').mockResolvedValue({ code: 409 });
  await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>); });
  const input = screen.getByRole('textbox', { name: 'workspace.messageInput' });
  fireEvent.change(input, { target: { value: 'do not send' } });
  fireEvent.keyDown(input, { key: 'Enter' });
  fireEvent.keyDown(input, { key: 'Enter', ctrlKey: true });
  fireEvent.click(screen.getByRole('button', { name: 'workspace.sendNow' }));
  expect(post).not.toHaveBeenCalled();
  expect(sendChatRunStream).not.toHaveBeenCalled();
});

it('sends a draft policy with the first ordinary message without any policy or MCP write', async () => {
  const { reads } = setupTimeline();
  const get = vi.spyOn(request, 'get').mockImplementation(async path => (
    Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 }
  ));
  const put = vi.spyOn(request, 'put').mockResolvedValue({ code: 409 });
  const send = vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());
  await act(async () => {
    render(<VerifiedSessionContext.Provider value={{ epoch: getSessionEpoch(), userId: 1 }}>
      <MemoryRouter initialEntries={['/ai/chat']}><AiChat /></MemoryRouter>
    </VerifiedSessionContext.Provider>);
  });
  fireEvent.click(screen.getByRole('button', { name: 'workspace.autoApprove.title' }));
  const toggle = screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' });
  expect(toggle.getAttribute('aria-checked')).toBe('false');
  fireEvent.click(toggle);
  expect(toggle.getAttribute('aria-checked')).toBe('true');
  const input = screen.getByRole('textbox', { name: 'workspace.messageInput' });
  fireEvent.change(input, { target: { value: 'Inspect web node' } });
  await act(async () => { fireEvent.keyDown(input, { key: 'Enter' }); });
  expect(send).toHaveBeenCalledOnce();
  expect(send.mock.calls[0][0]?.autoApprove).toEqual({ mode: 'FRONTEND', levels: ['LOW', 'MEDIUM'] });
  expect(get.mock.calls.filter(([path]) => path.includes('auto-approve'))).toEqual([]);
  expect(put.mock.calls.filter(([path]) => path.includes('auto-approve'))).toEqual([]);
});

it('opens the investigation policy from its protected transcript, without loading external MCP consent', async () => {
  const { reads, sessionId, sessionPath } = setupTimeline();
  reads[`${sessionPath}/snapshot`] = { approvals: [], questions: [], history: [], workStates: [], securityInvestigation: true };
  reads['/v1/ai/auto-approve'] = { mode: 'BACKEND', levels: ['LOW'], version: 8 };
  const get = vi.spyOn(request, 'get').mockImplementation(async path => (
    Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 }
  ));
  const put = vi.spyOn(request, 'put').mockResolvedValue({ code: 200, data: { mode: 'OFF', levels: [], version: 9 } });
  await act(async () => {
    render(<VerifiedSessionContext.Provider value={{ epoch: getSessionEpoch(), userId: 1 }}>
      <MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>
    </VerifiedSessionContext.Provider>);
  });
  expect(screen.queryByRole('textbox', { name: 'workspace.messageInput' })).toBeNull();
  fireEvent.click(screen.getByTestId('security-scan-auto-approve'));
  const toggle = screen.getByRole('switch', { name: 'workspace.autoApprove.toggle' });
  expect(toggle.getAttribute('aria-checked')).toBe('true');
  await act(async () => { fireEvent.click(toggle); });
  expect(put).toHaveBeenCalledWith('/v1/ai/auto-approve', { mode: 'OFF', levels: [], version: 8 }, { params: { sessionId } });
  expect(get.mock.calls.filter(([path]) => path.includes('auto-approve'))).toEqual([
    ['/v1/ai/auto-approve', { params: { sessionId } }],
  ]);
});

it('never posts an old pending decision when returning to a tab after revocation', async () => {
  const { reads, sessionId, sessionPath } = setupTimeline();
  const hidden = vi.spyOn(document, 'hidden', 'get').mockReturnValue(false);
  const path = '/v1/ai/auto-approve';
  let original!: (value: unknown) => void;
  reads[path] = new Promise(done => { original = done; });
  reads[`${sessionPath}/snapshot`] = { securityInvestigation: false, approvals: [
    { id: 'low', sessionId, name: 'Check disk space', riskLevel: 'LOW', approvalStatus: 'pending', canConfirm: true, source: 'ai_auto' },
  ], questions: [], history: [], workStates: [] };
  const get = vi.spyOn(request, 'get').mockImplementation(async url => (
    Object.hasOwn(reads, url) ? { code: 200, data: await reads[url] } : { code: 404 }
  ));
  const post = vi.spyOn(request, 'post').mockResolvedValue({ code: 409 });
  await act(async () => {
    render(<VerifiedSessionContext.Provider value={{ epoch: getSessionEpoch(), userId: 1 }}>
      <MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>
    </VerifiedSessionContext.Provider>);
  });
  expect(post).not.toHaveBeenCalled();
  hidden.mockReturnValue(true);
  await act(async () => {
    document.dispatchEvent(new Event('visibilitychange'));
    original({ mode: 'FRONTEND', levels: ['LOW'], version: 5 });
  });
  expect(post).not.toHaveBeenCalled();
  let resolve!: (value: unknown) => void;
  reads[path] = new Promise(done => { resolve = done; });
  hidden.mockReturnValue(false);
  await act(async () => { document.dispatchEvent(new Event('visibilitychange')); });
  expect(get.mock.calls.filter(([url]) => url === path)).toHaveLength(2);
  expect(post).not.toHaveBeenCalled();
  await act(async () => { resolve({ mode: 'OFF', levels: [], version: 6 }); });
  expect(screen.getByText('Check disk space')).toBeTruthy();
  expect(post).not.toHaveBeenCalled();
});

it('requires explicit review before sending ALWAYS for a reusable operations approval', async () => {
  const { reads, sessionId, sessionPath } = setupTimeline();
  reads['/v1/ai/auto-approve'] = { mode: 'FRONTEND', levels: ['LOW'], version: 5 };
  reads[`${sessionPath}/snapshot`] = { securityInvestigation: false, approvals: [
    { id: 'repair', sessionId, name: 'Repair service', riskLevel: 'LOW', approvalStatus: 'pending',
      canConfirm: true, source: 'ai_ops', eligible: true, confirmationId: 'signed' },
  ], questions: [], history: [], workStates: [] };
  reads['/v1/task/repair'] = { task: { id: 'repair' }, confirmation: { id: 'signed', confirmable: true,
    status: 'pending', scriptPreview: 'check service', targets: [{ agentId: 'host-1' }] } };
  vi.spyOn(request, 'get').mockImplementation(async path => (
    Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 }
  ));
  const post = vi.spyOn(request, 'post').mockResolvedValue({ code: 200, data: {} });
  await act(async () => {
    render(<VerifiedSessionContext.Provider value={{ epoch: getSessionEpoch(), userId: 1 }}>
      <MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>
    </VerifiedSessionContext.Provider>);
  });
  const dock = screen.getByRole('region', { name: 'workspace.pendingApprovalsTitle' });
  await act(async () => { fireEvent.click(within(dock).getByRole('button', { name: 'aiOps.alwaysAllow' })); });
  const review = screen.getByRole('dialog');
  expect(within(review).getByText('check service')).toBeTruthy();
  expect(post).not.toHaveBeenCalled();
  await act(async () => { fireEvent.click(within(review).getByRole('button', { name: 'common.confirm' })); });
  expect(post).toHaveBeenCalledExactlyOnceWith('/v1/ai/chat/approve/repair', { decision: 'ALWAYS' });
});

it.each([
  { ids: ['a'] }, { ids: null }, { ids: ['a'], inventory: true }, { ids: ['a'], files: ['reuse:f1'] },
  { delayed: true }, { ids: ['b'] },
])('binds a host entry to its displayed target without retargeting another draft ($ids, $inventory, $files, $delayed)',
  async ({ ids, inventory, files, delayed }) => {
    const { reads } = setupTimeline();
    if (ids !== undefined) writeChatDraft('1', null, 'saved', crypto.randomUUID(), ids, files);
    reads['/v1/host/list'] = [{ id: 'a', hostname: 'Alpha' }, { id: 'b', hostname: 'Bravo' }];
    let ready!: () => void;
    const catalog = new Promise<void>(resolve => { ready = resolve; });
    vi.spyOn(request, 'get').mockImplementation(async path => {
      if (delayed && path === '/v1/host/list') await catalog;
      return Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 };
    });
    const route = '/ai/chat?targetHost=b' + (inventory ? '&inventory=investigate' : '');
    await act(async () => { render(<MemoryRouter initialEntries={[route]}><AiChat /></MemoryRouter>); });
    const input = screen.getByRole('textbox', { name: 'workspace.messageInput' }) as HTMLTextAreaElement;
    expect(input.value === 'saved').toBe(ids?.[0] === 'b');
    if (inventory) expect(input.value).toContain('Host software discovery');
    fireEvent.change(input, { target: { value: 'new instruction' } });
    if (delayed) await act(async () => ready());
    fireEvent.click(screen.getByRole('button', { name: 'workspace.sendMessage' }));
    const body = vi.mocked(sendChatRunStream).mock.calls[0]?.[0];
    expect(body).toMatchObject({ message: 'new instruction', workspaceClusterId: null, targetAgentIds: ['b'] });
    expect(body).not.toHaveProperty('attachmentIds');
  });

it.each([{ ids: [] }, { ids: ['b'] }, { ids: undefined }])('uses project members only for a fresh target route ($ids)', async ({ ids }) => {
  const { reads } = setupTimeline();
  reads['/v1/host/list'] = [{ id: 'a' }, { id: 'b' }, { id: 'c' }];
  reads['/v1/cluster/chat-targets'] = [{ id: 42, name: 'Team', membershipRevision: 1, agentIds: ['b', 'c'] }];
  vi.spyOn(request, 'get').mockImplementation(async path =>
    Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 });
  writeChatDraft('1', null, 'global', crypto.randomUUID(), ['a']);
  if (ids) writeChatDraft('1', 42, 'project', crypto.randomUUID(), ids);
  await act(async () => { render(<MemoryRouter initialEntries={['/ai/chat?targetCluster=42']}><AiChat /></MemoryRouter>); });
  const input = screen.getByRole('textbox', { name: 'workspace.messageInput' });
  if (!ids) fireEvent.change(input, { target: { value: 'project' } });
  fireEvent.click(screen.getByRole('button', { name: 'workspace.sendMessage' }));
  expect(vi.mocked(sendChatRunStream).mock.calls[0]?.[0]).toMatchObject({
    message: 'project', workspaceClusterId: 42, targetAgentIds: ids ?? ['b', 'c'],
  });
  expect(readChatDraft('1', null)).toMatchObject({ value: 'global', targetIds: ['a'] });
});

it.each(['late', 'clear-first', 'remount'] as const)('keeps project navigation separate from a previous global reader: %s', async phase => {
  const { reads, sessionId } = setupTimeline();
  reads['/v1/host/list'] = [{ id: 'a' }, { id: 'b' }];
  reads['/v1/cluster/chat-targets'] = [{ id: 42, name: 'Team B', membershipRevision: 1, agentIds: ['b'] }];
  vi.spyOn(request, 'get').mockImplementation(async path => {
    if (path === `/v1/ai/chat/context/${sessionId}`) return new Promise(() => {});
    return Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 };
  });
  const send = vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());
  function ChatRoute() {
    const navigate = useNavigate();
    const location = useLocation();
    return <><button onClick={() => navigate(-1)}>Back</button>
      <button onClick={() => navigate('/other')}>Leave</button>
      <output aria-label="Chat URL">{location.search}</output>
      {location.pathname === '/ai/chat' && <AiChat />}</>;
  }
  await act(async () => { render(<MemoryRouter initialEntries={['/ai/chat?workspace=42', '/ai/chat']}><ChatRoute /></MemoryRouter>); });
  const type = (value: string) => fireEvent.change(screen.getByRole('textbox', { name: 'workspace.messageInput' }), { target: { value } });
  const click = (name: string) => act(async () => { fireEvent.click(screen.getByRole('button', { name })); });
  type('global');
  await click('workspace.sendMessage');
  const [, event, , complete, , onRun] = send.mock.calls[0];
  const accept = () => act(async () => {
    event({ type: 'SESSION', sessionId });
    onRun!({ sessionId, runId: 'initial', status: 'COMPLETED', content: 'ok', contentTruncated: false,
      oldestSequence: 1, latestSequence: 0, recoveryScope: 'PROCESS_LOCAL', events: [], presentationEvents: [] });
    complete();
  });
  if (phase === 'remount') await accept();
  await click('Back');
  if (phase === 'remount') {
    await click('Leave');
    await click('Back');
  }
  if (phase === 'clear-first') {
    await click('workspace.chooseTargets');
    await click('workspace.targetScope.clear');
    await click('common.confirm');
    await accept();
  }
  type('project');
  if (phase === 'late') await accept();
  expect(screen.getByLabelText('Chat URL').textContent).toBe('?workspace=42');
  await click('workspace.sendMessage');
  expect(send.mock.calls[1]?.[0]).toMatchObject({ message: 'project', sessionId: undefined, workspaceClusterId: 42 });
  if (phase === 'clear-first') expect(send.mock.calls[1][0]?.targetAgentIds).toEqual([]);
});

it.each([
  { ids: ['a'], status: 'RETIRED' }, { ids: [], status: 'ABANDONED' }, { ids: ['a'] },
  { ids: [], status: 'RETIRED', delayed: true },
  { ids: ['a'], action: 'clear' }, { ids: ['a'], action: 'reset' },
])('retains project scope while editing before catalog load ($ids, $status, $action)', async ({ ids, status, action, delayed }) => {
  const { reads } = setupTimeline();
  const revision = crypto.randomUUID();
  writeChatDraft('1', status ? null : 42, 'inspect', revision, status ? undefined : ids);
  if (status) {
    sessionStorage.setItem('easyshell-chat-submission-generation', 'g');
    sessionStorage.setItem('easyshell-chat-submission', JSON.stringify({ key: crypto.randomUUID(), accountId: '1',
      generation: 'g', draftRevision: revision, targetAgentIds: ids, workspaceClusterId: 42 }));
    reads['/v1/ai/chat/runs/submission'] = { status };
  }
  reads['/v1/host/list'] = [{ id: 'a' }, { id: 'b' }];
  let ready!: () => void;
  const catalog = new Promise<void>(resolve => { ready = resolve; });
  vi.spyOn(request, 'get').mockImplementation(async path => {
    if (delayed && path === '/v1/ai/chat/runs/submission') await catalog;
    if (path === '/v1/cluster/chat-targets') {
      await catalog;
      return { code: 200, data: [{ id: 42, name: 'cluster', membershipRevision: 1, agentIds: ['a', 'b'] }] };
    }
    return Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 };
  });
  await act(async () => { render(<MemoryRouter initialEntries={['/ai/chat?workspace=42']}><AiChat /></MemoryRouter>); });
  if (!delayed) expect(sessionStorage.getItem('easyshell-chat-submission')).toBeNull();
  fireEvent.change(screen.getByDisplayValue('inspect'), { target: { value: 'edited' } });
  if (action) {
    fireEvent.click(screen.getByRole('button', { name: 'workspace.chooseTargets' }));
    fireEvent.click(screen.getByRole('button', { name: `workspace.targetScope.${action}` }));
    fireEvent.click(screen.getByRole('button', { name: 'common.confirm' }));
  }
  if (status) await act(async () => vi.advanceTimersByTimeAsync(300));
  const send = () => fireEvent.click(screen.getByRole('button', { name: 'workspace.sendMessage' }));
  send();
  expect(sendChatRunStream).not.toHaveBeenCalled();
  await act(async () => ready());
  send();
  expect(sendChatRunStream).toHaveBeenCalledOnce();
  const body = vi.mocked(sendChatRunStream).mock.calls[0][0];
  expect(body).toMatchObject({ workspaceClusterId: 42, message: 'edited' });
  if (action === 'reset') expect(body).not.toHaveProperty('targetAgentIds');
  else expect(body?.targetAgentIds).toEqual(action === 'clear' ? [] : ids);
});

it('reads a completed ordinary successor when a different tab decides the suspended approval between polls', async () => {
  const { reads, sessionId, sessionPath, messages } = setupTimeline();
  const run = { sessionId, runId: 'origin', status: 'WAITING_INPUT', finalized: true, assistantMessageId: 2 };
  reads[`${sessionPath}/recovery`] = { sessionId, messages, run, assistantMessageId: 2, responseSource: 'MESSAGE' };
  const decided = { taskId: 'script', source: 'ai_auto', state: 'SUCCESS', approvalStatus: 'approved' };
  reads[`${sessionPath}/snapshot`] = { approvals: [], questions: [], history: [], workStates: [] };
  reads[`${sessionPath}/approval-history`] = [{ ...decided, taskId: 'previous', runId: 'older' }];
  const get = vi.spyOn(request, 'get').mockImplementation(async path =>
    Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 });
  const post = vi.spyOn(request, 'post').mockResolvedValue({ code: 200 });
  await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>); });
  const recoveryReads = () => get.mock.calls.filter(([path]) => path === `${sessionPath}/recovery`).length;
  const initial = recoveryReads();
  await act(async () => { await vi.advanceTimersByTimeAsync(1000); });
  expect(recoveryReads()).toBe(initial);
  const restored = [...messages, { id: 3, sessionId, role: 'assistant', content: 'External decision received', createdAt: '2026-11-23 10:00:12' }];
  reads[`${sessionPath}/approval-history`] = [{ ...decided, runId: run.runId }];
  reads['/v1/ai/workspace/status'] = { serverTime: '', sessions: [
    { sessionId, runId: 'successor', runStatus: 'COMPLETED', finalized: true, active: false },
  ] };
  reads[`${sessionPath}/recovery`] = { sessionId, messages: restored, assistantMessageId: 3, responseSource: 'MESSAGE',
    run: { ...run, runId: 'successor', status: 'COMPLETED', assistantMessageId: 3 } };
  reads[`/v1/ai/chat/context/${sessionId}`] = { sessionId, revision: 8, canRestore: false, activeMessages: restored, revertedMessages: [] };
  await act(async () => { await vi.advanceTimersByTimeAsync(8100); });
  await act(async () => { await vi.advanceTimersByTimeAsync(250); });
  expect(recoveryReads()).toBe(initial + 1);
  expect(screen.getByText('External decision received')).toBeTruthy();
  expect(sendChatRunStream).not.toHaveBeenCalled();
  expect(post).not.toHaveBeenCalled();
});

it('shows live incident progress in the detached review without granting an approval policy', async () => {
  const { reads, session, sessionId, sessionPath, messages } = setupTimeline();
  session.opsSession = 'INCIDENT';
  session.reviewOnly = true;
  messages[0] = { ...messages[0], role: 'background', taskOrigin: 'OPS_FOLLOW_UP', content: '' };
  reads[`${sessionPath}/snapshot`] = { opsSession: 'INCIDENT', approvals: [], questions: [], history: [], workStates: [] };
  reads[`/v1/ai/ops/sessions/${sessionId}/plan-approval`] = { sessionId, planId: 34, approvals: null,
    incident: { id: 26, planId: 34, sessionId, status: 'FIRING', repairStatus: 'NOT_VERIFIED', followUpStatus: 'COMPLETED',
      observedAt: '2026-12-31T03:30:01Z', value: 96, unit: '%', comparator: 'GTE', threshold: 90 } };
  vi.spyOn(request, 'get').mockImplementation(async path => (
    Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 }
  ));
  await act(async () => {
    render(<VerifiedSessionContext.Provider value={{ epoch: getSessionEpoch(), userId: 1 }}>
      <MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>
    </VerifiedSessionContext.Provider>);
  });
  expect(screen.getByText('96%').closest('section')?.textContent).toContain('aiOps.planView.followUp');
  expect(screen.getByText('Earlier answer')).toBeTruthy();
  expect(document.querySelectorAll('.workspace-composer')).toHaveLength(1);
  const mode = document.querySelector<HTMLInputElement>('.workspace-mode-switch input:checked');
  expect(mode?.disabled).toBe(true);
  expect(mode?.closest('label')?.textContent).toBe('workspace.executionMode.PLAN');
  expect(screen.queryByText('aiOps.allowPlanRisk')).toBeNull();
});

it('keeps the incident repair restriction on the folded receipt after ONCE, a late result and a reload', async () => {
  const { reads, session, sessionId, sessionPath, messages } = setupTimeline();
  session.opsSession = 'INCIDENT';
  const run = { sessionId, runId: 'origin', status: 'WAITING_INPUT', finalized: true, assistantMessageId: 2 };
  messages[1] = { ...messages[1], content: '', segments: [
    { kind: 'tool', toolCallId: 'hosts', toolName: 'listHosts', toolArgs: '{}', toolResult: 'ok' },
    { kind: 'tool', toolCallId: 'fix', toolName: 'proposeRepair', toolArgs: '{}', approvalTaskId: 'repair' },
  ] };
  const facts = { name: 'Service recovery', source: 'ai_ops', riskLevel: 'HIGH', repairReuseBlock: 'RISK_NOT_REUSABLE' };
  const pending = { ...facts, id: 'repair', sessionId, opsSession: 'INCIDENT', approvalStatus: 'pending',
    eligible: false, canConfirm: true };
  const history = { ...facts, taskId: 'repair', runId: run.runId, assistantMessageId: 2, toolCallId: 'fix' };
  reads[`${sessionPath}/recovery`] = { sessionId, messages, run, assistantMessageId: 2, responseSource: 'MESSAGE' };
  reads[`${sessionPath}/snapshot`] = { opsSession: 'INCIDENT', approvals: [pending], questions: [], history: [], workStates: [] };
  reads[`${sessionPath}/approval-history`] = [{ ...history, approvalStatus: 'pending', state: 'PENDING_CONFIRMATION' }];
  reads[`/v1/ai/ops/sessions/${sessionId}/plan-approval`] = { sessionId, planId: 22,
    approvals: { version: 2, approvalRevision: 0, levels: ['LOW', 'MEDIUM'], incidentScriptLevels: ['LOW', 'MEDIUM'] } };
  vi.spyOn(request, 'get').mockImplementation(async path => (
    Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 }
  ));
  const post = vi.spyOn(request, 'post').mockResolvedValue({ code: 200,
    data: { suspended: true, suspendedRunId: 'origin', resumedRunId: 'successor' } });
  const signals: unknown[] = [];
  const record = (event: Event) => signals.push((event as CustomEvent).detail);
  const page = () => <MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>;
  const mounted = await act(async () => render(page()));
  const reason = 'aiOps.repairReuseBlock.RISK_NOT_REUSABLE';
  const dock = within(screen.getByRole('region', { name: 'workspace.pendingApprovalsTitle' }));
  expect(dock.getByRole<HTMLButtonElement>('button', { name: 'aiOps.alwaysAllow' }).disabled).toBe(true);
  expect(screen.getByText(reason)).toBeTruthy();
  expect(screen.queryByText('aiOps.allowPlanRisk')).toBeNull();
  expect(screen.queryByText('aiOps.alwaysAllowHint')).toBeNull();
  const receipt = () => {
    expect(screen.getByText(reason).closest('[data-approval-inline-task-id="repair"]')).toBeTruthy();
    expect(screen.queryByText('aiOps.alwaysAllow')).toBeNull();
    expect(screen.queryByRole('region', { name: 'workspace.pendingApprovalsTitle' })).toBeNull();
  };
  window.addEventListener('easyshell:chat-resumed', record);
  try {
    await act(async () => { fireEvent.click(dock.getByRole('button', { name: /aiOps\.allowOnce/ })); });
    expect(post).toHaveBeenCalledExactlyOnceWith('/v1/ai/chat/approve/repair', { decision: 'ONCE' });
    receipt();
    reads[`${sessionPath}/approval-history`] = [{ ...history, approvalStatus: 'approved', state: 'SUCCESS', dispatchedTaskId: 'exec' }];
    const restored = [...messages, { id: 3, sessionId, role: 'assistant', content: 'Recovery verified', createdAt: '2026-11-23 10:00:12' }];
    reads[`${sessionPath}/recovery`] = { sessionId, messages: restored, assistantMessageId: 3, responseSource: 'MESSAGE',
      run: { ...run, runId: 'successor', status: 'COMPLETED', assistantMessageId: 3 } };
    reads[`/v1/ai/chat/context/${sessionId}`] = { sessionId, revision: 8, canRestore: false, activeMessages: restored, revertedMessages: [] };
    await act(async () => { await vi.advanceTimersByTimeAsync(8100); });
    receipt();
    expect(screen.getByText('Recovery verified')).toBeTruthy();
    expect(signals).toEqual([{ sessionId, afterRunId: 'origin', runId: 'successor' }]);
  } finally {
    window.removeEventListener('easyshell:chat-resumed', record);
  }
  mounted.unmount();
  await act(async () => { render(page()); });
  receipt();
  fireEvent.click(document.querySelector('.workspace-tool-group > button')!);
  receipt();
  expect(document.querySelector('[data-approval-inline-task-id="repair"] [data-approval-task-state="SUCCESS"]')).toBeTruthy();
  expect(sendChatRunStream).not.toHaveBeenCalled();
  expect(post).toHaveBeenCalledOnce();
});

it.each([false, true])('sends the exact one-turn source from the composer without changing scope (bound: %s)', async bound => {
  const { reads, session, sessionId, sessionPath } = setupTimeline();
  vi.useRealTimers();
  vi.stubGlobal('innerWidth', 375);
  const selection = '3a537932959e4b159473f71086dd2c67:9007199254740993';
  reads['/v1/knowledge/connectors/available'] = [{ selection, name: 'Team handbook', queryIds: ['502', 'dns', 'nginx'] }];
  reads[`${sessionPath}/snapshot`] = { approvals: [], questions: [], history: [], workStates: [] };
  if (bound) reads[sessionPath] = {
    session: { ...session, resourceAgentId: 'host-agent' },
    resourceAgent: { id: 'host-agent', resourceId: 'host-1', resourceType: 'HOST', resourceGeneration: 1, displayName: 'Host',
      qualification: { historyReadable: true, resourceState: 'ACTIVE', conversationAvailable: true,
        executionAvailable: false, reason: 'READ_ONLY_AVAILABLE' } },
  };
  vi.spyOn(request, 'get').mockImplementation(async path => (
    Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 }
  ));
  const send = vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());
  await act(async () => {
    render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>);
  });
  const input = screen.getByRole('textbox', { name: 'workspace.messageInput' });
  const message = 'Search our handbook: ' + '¿Qué pasó? 连接超时。Проверьте dns. タイムアウト 오류\n'.repeat(32);
  fireEvent.change(input, { target: { value: message } });
  const click = async (name: string) => {
    await act(async () => { fireEvent.click(screen.getByRole('button', { name })); });
  };
  await click('workspace.composer.addContext');
  await click(chatConnectorLabels('en-US').useSource);
  await click('Team handbook');
  expect(screen.getByRole<HTMLButtonElement>('button', { name: 'common.confirm' }).disabled).toBe(true);
  fireEvent.click(screen.getByRole('checkbox', { name: 'nginx' }));
  fireEvent.click(screen.getByRole('checkbox', { name: '502' }));
  expect(within(screen.getByRole('dialog')).getByText('nginx 502')).toBeTruthy();
  await click('common.confirm');
  expect(send).not.toHaveBeenCalled();
  expect(screen.getByRole('button', { name: 'common.remove: Team handbook' })).toBeTruthy();
  if (bound) fireEvent.keyDown(input, { key: 'Enter', ctrlKey: true });
  else await click('workspace.sendMessage');
  expect(send).toHaveBeenCalledOnce();
  const [body, , , , , admit] = send.mock.calls[0];
  expect(body).toMatchObject({ sessionId, message, connectorId: selection, connectorQueryIds: ['nginx', '502'], executionMode: 'BUILD' });
  expect(body).not.toHaveProperty('autoApprove');
  if (bound) expect(body).not.toHaveProperty('targetAgentIds');
  expect(screen.queryByRole('button', { name: 'common.remove: Team handbook' })).toBeNull();
  expect(readChatDraft('1', sessionId)?.value).toBe(message);
  await act(async () => admit?.({ sessionId, runId: 'source-run', status: 'RUNNING', content: '', contentTruncated: false,
    oldestSequence: 1, latestSequence: 0, recoveryScope: 'PROCESS_LOCAL', events: [], presentationEvents: [] }));
  expect(readChatDraft('1', sessionId)).toBeNull();
});

it.each(['', '  \t'])('keeps reference identities out of history and queue edits, and saves the original marker with the revised question (indent %j)', async indent => {
  const { reads, messages, sessionId, sessionPath } = setupTimeline();
  const marker = `@block:local:Guide_a-1:00045:${'ab'.repeat(32)}:31`;
  const original = `${indent}Next question`;
  const revised = `${indent}Revised question${indent ? '\n' : ''}`;
  messages[0].content = '@record:ops:9007199254740993 Earlier prompt';
  const queued = { id: 12, state: 'PENDING', delivery: 'queue', sessionId, message: `${marker} ${original}` };
  reads['/v1/ai/chat/queue'] = [queued];
  reads[`${sessionPath}/snapshot`] = { approvals: [], questions: [], history: [], workStates: [] };
  vi.spyOn(request, 'get').mockImplementation(async path => (
    Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 }
  ));
  const patch = vi.spyOn(request, 'patch').mockResolvedValue({ code: 200, data: { ...queued, message: `${marker} ${revised}` } });
  await act(async () => {
    render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>);
  });
  expect(screen.getByText('Earlier prompt')).toBeTruthy();
  const row = screen.getByText('Next question').closest<HTMLElement>('.workspace-queued-item')!;
  fireEvent.click(within(row).getByRole('button', { name: 'common.edit' }));
  const dialog = within(screen.getByRole('dialog'));
  const edit = dialog.getByRole<HTMLTextAreaElement>('textbox');
  expect(edit.value).toBe(original);
  expect(document.body.textContent).not.toMatch(/@record:|@block:/);
  fireEvent.change(edit, { target: { value: '@knowledge:kb_team conflicting question' } });
  const save = dialog.getByRole<HTMLButtonElement>('button', { name: 'common.save' });
  expect(save.disabled).toBe(true);
  fireEvent.change(edit, { target: { value: revised } });
  await act(async () => { fireEvent.click(save); });
  expect(patch).toHaveBeenCalledExactlyOnceWith('/v1/ai/chat/queue/12', { message: `${marker} ${revised}` });
  expect(screen.getByText('Revised question', { selector: '.workspace-queued-text' })).toBeTruthy();
  expect(sendChatRunStream).not.toHaveBeenCalled();
});

it.each(['', 'My saved draft'])('consumes the rule-cluster link once with existing text %j, without sending', async existing => {
  const { reads } = setupTimeline();
  writeChatDraft('1', null, existing);
  const post = vi.spyOn(request, 'post');
  vi.spyOn(request, 'get').mockImplementation(async path => (
    Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 }
  ));
  function CurrentURL() {
    return <output aria-label="Chat URL">{useLocation().search || 'No query'}</output>;
  }
  await act(async () => {
    render(<MemoryRouter initialEntries={['/ai/chat?ruleCluster=create']}><AiChat /><CurrentURL /></MemoryRouter>);
  });
  const composer = screen.getByRole('textbox', { name: 'workspace.messageInput' }) as HTMLTextAreaElement;
  expect(composer.value).toBe(existing || classificationGuideFor('zh-CN').chatStarter);
  expect(screen.getByLabelText('Chat URL').textContent).toBe('No query');
  await act(async () => { fireEvent.change(composer, { target: { value: '' } }); });
  expect(composer.value).toBe('');
  expect(sendChatRunStream).not.toHaveBeenCalled();
  expect(post).not.toHaveBeenCalled();
});

it('keeps the current global chat open when applying the rule-cluster starter', async () => {
  const { reads, sessionId } = setupTimeline();
  vi.spyOn(request, 'get').mockImplementation(async path => (
    Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 }
  ));
  function ChatGuideLink() {
    const navigate = useNavigate();
    return <button onClick={() => navigate('/ai/chat?ruleCluster=create')}>Open rule-cluster draft</button>;
  }
  await act(async () => {
    render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><ChatGuideLink /><AiChat /></MemoryRouter>);
  });
  expect(screen.getByText('Earlier answer')).toBeTruthy();
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'Open rule-cluster draft' })); });
  expect(screen.getByText('Earlier answer')).toBeTruthy();
  expect(screen.getByDisplayValue(classificationGuideFor('zh-CN').chatStarter)).toBeTruthy();
  expect(sendChatRunStream).not.toHaveBeenCalled();
});

it('renders a rule approval streamed by the server and retires a decision the server no longer accepts', async () => {
  const { reads, sessionId, sessionPath } = setupTimeline();
  vi.spyOn(request, 'get').mockImplementation(async path => (
    Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 }
  ));
  const send = vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());
  const post = vi.spyOn(request, 'post').mockResolvedValue({ code: 409, errorCode: 'PLATFORM_OPERATION_NOT_PENDING' });
  await act(async () => {
    render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>);
  });
  fireEvent.change(screen.getByRole('textbox', { name: 'workspace.messageInput' }), { target: { value: 'Prepare a rule cluster' } });
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'workspace.sendMessage' })); });
  const [, onEvent, , , , onRun] = send.mock.calls[0];
  const payload = {
    operationId: 'create-rule', action: 'CREATE_RULE_CLUSTER', target: 'Ubuntu check', description: 'Ubuntu hosts',
    schedule: 'Daily at 09:00 (UTC)', executorId: 7, ruleConditions: ['(Ubuntu)'],
    ruleCounts: { add: 2, remove: 0, retain: 0, unknown: 1 },
    expiresAt: new Date(Date.now() + 60_000).toISOString(), taskReferencesComplete: true,
  };
  await act(async () => {
    onRun?.({ sessionId, runId: 'rule-run', status: 'RUNNING', content: '', contentTruncated: false,
      oldestSequence: 1, latestSequence: 0, recoveryScope: 'PROCESS_LOCAL', events: [], presentationEvents: [] });
    onEvent({ type: 'PLATFORM_OPERATION_CONFIRMATION', sessionId, platformOperationData: payload });
    vi.advanceTimersToNextFrame();
  });
  expect(screen.getByText('(Ubuntu)')).toBeTruthy();
  const confirm = screen.getByRole<HTMLButtonElement>('button', { name: 'workspace.platformOperation.confirm' });
  expect(confirm.disabled).toBe(false);
  await act(async () => { fireEvent.click(confirm); });
  expect(post).toHaveBeenCalledWith(`${sessionPath}/platform-operations/create-rule/confirm`);
  expect(screen.queryByRole('button', { name: 'workspace.platformOperation.confirm' })).toBeNull();
});

it('renders only the live reply for CONTENT, updates approvals, and hands off to history without a gap', async () => {
  const { reads, sessionId, sessionPath, messages } = setupTimeline();
  const unexpectedReads: string[] = [];
  const contextPath = `/v1/ai/chat/context/${sessionId}`;
  const messagesPagePath = `${sessionPath}/messages/page`;
  type GatedRead = { code: number; data: unknown };
  let resolvePersisted!: (response: GatedRead) => void;
  let resolveContext!: (response: GatedRead) => void;
  const persisted = new Promise<GatedRead>(resolve => { resolvePersisted = resolve; });
  const refreshedContext = new Promise<GatedRead>(resolve => { resolveContext = resolve; });
  let completing = false;
  const get = vi.spyOn(request, 'get').mockImplementation(async path => {
    if (completing && path === contextPath) return refreshedContext;
    if (completing && path === messagesPagePath) return persisted;
    if (Object.hasOwn(reads, path)) return { code: 200, data: reads[path] };
    unexpectedReads.push(path);
    return { code: 404 };
  });
  const send = vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());
  const timeline = vi.mocked(buildChatTimeline);
  const page = vi.mocked(useAiChat);
  const transcript = vi.mocked(ChatMessages);
  const input = vi.mocked(ChatInput);
  const sidebar = vi.mocked(WorkspaceSidebar);
  const clearRenders = () => { for (const render of [page, transcript, input, sidebar, timeline]) render.mockClear(); };
  const terminalCommits: Array<{ rows: number; busy: boolean }> = [];
  const finalAnswer = 'Live reply continues and ends';
  const recordTerminalCommit = () => {
    if (!completing) return;
    terminalCommits.push({
      rows: screen.queryAllByText(finalAnswer).length,
      busy: !!document.querySelector('.workspace-live-reply[aria-busy="true"]'),
    });
  };

  await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}>
    <Profiler id="chat" onRender={recordTerminalCommit}><AiChat /></Profiler>
  </MemoryRouter>); });
  expect(screen.getByText('Earlier answer')).toBeTruthy();
  expect(within(screen.getByText('Snapshot-only approval').closest('[data-approval-task-id]')!)
    .getByText('components.approval.expired')).toBeTruthy();
  expect(screen.getByText('Snapshot label')).toBeTruthy();
  fireEvent.change(screen.getByRole('textbox', { name: 'workspace.messageInput' }), { target: { value: 'New prompt' } });
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'workspace.sendMessage' })); });
  expect(send).toHaveBeenCalledOnce();
  expect(send.mock.calls[0][0]).toMatchObject({ sessionId, message: 'New prompt' });

  const [, onEvent, , onComplete, , onRun, onSnapshot] = send.mock.calls[0];
  const run: RecoverableChatRun = { sessionId, runId: 'timeline-run', status: 'RUNNING', content: '', contentTruncated: false,
    oldestSequence: 1, latestSequence: 0, recoveryScope: 'PROCESS_LOCAL', events: [], presentationEvents: [] };
  await act(async () => {
    onEvent({ type: 'SESSION', sessionId });
    onRun?.(run);
    onSnapshot?.(run);
    vi.advanceTimersToNextFrame();
  });
  expect(screen.getByRole('button', { name: 'ai.chat.stop' })).toBeTruthy();
  for (const render of [page, transcript, input, sidebar, timeline]) expect(render).toHaveBeenCalled();

  // Both initial and run-start reads have settled. Leave the clock frozen so
  // no unrelated polling response can invalidate the history during measurement.
  const readCount = get.mock.calls.length;
  clearRenders();
  act(() => onEvent({ type: 'CONTENT', sessionId, content: 'Live' }));
  expect(screen.queryByText('Live')).toBeNull();
  act(() => vi.advanceTimersToNextFrame());
  expect(screen.getByText('Live').closest('.workspace-live-reply')).toBeTruthy();
  act(() => onEvent({ type: 'CONTENT', sessionId, content: ' reply' }));
  act(() => vi.advanceTimersToNextFrame());
  expect(screen.getByText('Live reply')).toBeTruthy();
  for (const render of [page, transcript, input, sidebar, timeline]) expect(render).not.toHaveBeenCalled();

  act(() => {
    onEvent({ type: 'APPROVAL', sessionId, approvalData: { taskId: 'live', description: 'Stream label' } });
    // A trailing content event in this batch must not swallow the approval projection.
    onEvent({ type: 'CONTENT', sessionId, content: '' });
    vi.advanceTimersToNextFrame();
  });
  expect(timeline).toHaveBeenCalledOnce();
  expect(page).toHaveBeenCalled();
  expect(transcript).toHaveBeenCalled();
  const approval = within(screen.getByText('Stream label').closest('[data-approval-task-id]')!);
  expect((approval.getByRole('button', { name: /components\.approval\.confirmExecute/ }) as HTMLButtonElement).disabled).toBe(false);
  expect(screen.queryByText('Snapshot label')).toBeNull();

  clearRenders();
  act(() => onEvent({ type: 'CONTENT', sessionId, content: ' continues' }));
  act(() => vi.advanceTimersToNextFrame());
  expect(screen.getByText('Live reply continues')).toBeTruthy();
  for (const render of [page, transcript, input, sidebar, timeline]) expect(render).not.toHaveBeenCalled();
  expect(get.mock.calls).toHaveLength(readCount);

  completing = true;
  await act(async () => {
    // Complete while the last CONTENT is still waiting for the next frame.
    onEvent({ type: 'CONTENT', sessionId, content: ' and ends' });
    onRun?.({ ...run, assistantMessageId: 4 });
    onComplete();
  });
  expect(get.mock.calls.some(([path]) => path === messagesPagePath)).toBe(true);
  expect(screen.getByText(finalAnswer).closest('.workspace-live-reply')).toBeNull();
  const committed = [...messages,
    { id: 3, sessionId, role: 'user', content: 'New prompt', createdAt: '2026-11-23 10:00:03' },
    { id: 4, sessionId, role: 'assistant', content: finalAnswer, createdAt: '2026-11-23 10:00:04' },
  ];
  await act(async () => { resolvePersisted({ code: 200, data: {
    items: committed, hasMore: false, nextBeforeId: null,
  } }); });
  await act(async () => { resolveContext({ code: 200, data: { sessionId, revision: 8, canRestore: false, activeMessages: committed } }); });
  act(() => vi.advanceTimersToNextFrame());
  expect(terminalCommits.length).toBeGreaterThan(0);
  expect(terminalCommits).toEqual(terminalCommits.map(() => ({ rows: 1, busy: false })));
  expect(get.mock.calls.filter(([path]) => path === `${sessionPath}/evidence`).map(([, config]) => config?.params))
    .toEqual([{ messageId: 2 }, { messageId: 4 }]);
  expect(unexpectedReads).toEqual([]);
});

it.each(['STOP', 'interrupt', 'off-view completion', 'terminal denial'] as const)('retains %s until exact context evidence and fences editing actions', async ending => {
  const { reads, sessionId, sessionPath, sessionsPath, session, messages } = setupTimeline();
  const other = { ...session, id: 'other', title: 'Other session' };
  const otherPath = `${sessionsPath}/${other.id}`;
  const contextPath = `/v1/ai/chat/context/${sessionId}`;
  const recoveredPath = `${sessionPath}/recovery`;
  const runPath = '/v1/ai/chat/runs/terminal-run';
  const context = (activeMessages: AiChatMessage[], revision = 8, revertedMessages: AiChatMessage[] = []) => ({
    sessionId, revision, canRestore: revision !== 7, activeMessages, revertedMessages, externalOperationsReverted: false,
  });
  reads[contextPath] = context(messages, 7);
  reads[`${sessionPath}/messages`] = messages;
  reads[sessionsPath] = [session, other];
  reads[otherPath] = { session: other };
  reads[`${otherPath}/recovery`] = { sessionId: other.id, messages: [], run: null };
  reads[`/v1/ai/chat/context/${other.id}`] = { sessionId: other.id, revision: 0, activeMessages: [], revertedMessages: [] };
  let heldRun: Promise<{ code: number; data: unknown }> | undefined;
  const get = vi.spyOn(request, 'get').mockImplementation(async path => {
    if (path === runPath && heldRun) return heldRun;
    return Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 };
  });
  const post = vi.spyOn(request, 'post').mockImplementation(async path => {
    if (path.endsWith('/stop')) return { code: 200, data: {} };
    if (path === `${contextPath}/revert`) {
      reads[contextPath] = context(messages, 9);
      reads[recoveredPath] = { sessionId, messages, run: null, runtimeStatus: 'IDLE', responseSource: 'NONE' };
      return { code: 200, data: reads[contextPath] };
    }
    return { code: 500 };
  });
  const send = vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());
  function ViewLinks() {
    const navigate = useNavigate();
    return <>
      <button onClick={() => navigate(`/ai/chat?session=${other.id}`)}>Show other</button>
      <button onClick={() => navigate(`/ai/chat?session=${sessionId}`)}>Show original</button>
    </>;
  }
  const select = async (label: string) => {
    await act(async () => { fireEvent.click(screen.getByRole('button', { name: label })); });
  };
  const menuFor = async (text: string) => {
    const row = screen.getByText(text).closest('article')!;
    await act(async () => { fireEvent.contextMenu(row); });
  };
  const body = 'Unpersisted terminal reply';
  const run: RecoverableChatRun = { sessionId, runId: 'terminal-run', status: 'RUNNING', content: '', contentTruncated: false,
    oldestSequence: 1, latestSequence: 0, recoveryScope: 'PROCESS_LOCAL', events: [], presentationEvents: [] };
  reads[runPath] = run;
  const advance = async (ms: number) => { await act(async () => { await vi.advanceTimersByTimeAsync(ms); }); };
  await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /><ViewLinks /></MemoryRouter>); });
  fireEvent.change(screen.getByRole('textbox', { name: 'workspace.messageInput' }), { target: { value: 'New prompt' } });
  await select('workspace.sendMessage');
  const [, event, error, complete, , bind] = send.mock.calls[0];
  await act(async () => {
    event({ type: 'SESSION', sessionId });
    bind?.(run); // ID isn't available at STOP/interruption.
    event({ type: 'CONTENT', sessionId, content: body });
  });
  if (ending === 'off-view completion') {
    await select('Show other');
    await act(async () => complete());
    expect(screen.queryByText(body)).toBeNull();
    await select('Show original');
  } else if (ending === 'STOP') {
    await select('ai.chat.stop');
    expect(post).toHaveBeenCalledWith('/v1/ai/chat/runs/terminal-run/stop');
  } else {
    await act(async () => error(new Error('Disconnected')));
  }
  expect(screen.getByText(body).closest('.workspace-live-reply')).toBeNull();
  expect(get.mock.calls.filter(([path]) => path === contextPath).length).toBeGreaterThan(1);
  expect(send).toHaveBeenCalledOnce();

  // A fresh context may include trusted history but not the display-only reply.
  if (ending === 'terminal denial') {
    heldRun = Promise.resolve({ code: 403, data: null });
    await advance(5_000);
    expect(get.mock.calls.filter(([path]) => path === runPath)).toHaveLength(1);
    expect(screen.queryByText(body)).toBeNull();
    expect(screen.queryByText('Earlier answer')).toBeNull();
    return;
  }
  // Stale reads must not manufacture a boundary for the local row.
  await menuFor(body);
  expect(screen.queryByRole('menuitem', { name: 'workspace.context.branchThrough' })).toBeNull();
  fireEvent.click(document.body);
  await menuFor('Earlier answer');
  expect(screen.getByRole('menuitem', { name: 'workspace.context.branchThrough' }).getAttribute('aria-disabled')).not.toBe('true');

  const user: AiChatMessage = { id: 3, sessionId, role: 'user', content: 'New prompt', createdAt: '2026-11-23 10:00:03' };
  const stored: AiChatMessage = { id: 4, sessionId, role: 'assistant', content: 'Persisted terminal reply', createdAt: '2026-11-23 10:00:04' };
  const settled = { ...run, status: 'COMPLETED', assistantMessageId: stored.id, finalized: true };
  reads[contextPath] = context([...messages, user, stored]);
  if (ending === 'off-view completion') {
    // Keep the request pending beyond the next would-be retry. Our mock ignores
    // cancellation on purpose so a late success exercises the selected-view fence.
    let release!: (value: { code: number; data: unknown }) => void;
    heldRun = new Promise(resolve => { release = resolve; });
    const probes = () => get.mock.calls.filter(([path]) => path === runPath);
    await advance(250);
    const signal = probes().at(-1)?.[1]?.signal;
    expect(signal?.aborted).toBe(false);
    const count = probes().length;
    await advance(1_500);
    expect(probes()).toHaveLength(count);
    await select('Show other');
    expect(signal?.aborted).toBe(true);
    const originReads = get.mock.calls.filter(([path]) => path === contextPath).length;
    await act(async () => { release({ code: 200, data: settled }); });
    expect(get.mock.calls.filter(([path]) => path === contextPath)).toHaveLength(originReads);
    expect(screen.queryByText(stored.content)).toBeNull();
    heldRun = undefined;
  }
  // A different run's association is not proof even when its exact message is in active context.
  reads[recoveredPath] = { sessionId, messages: [...messages, user, stored], run: { ...settled, runId: 'another' }, responseSource: 'MESSAGE' };
  reads[runPath] = { ...settled, runId: 'another' }; // Even a mismatched response at the exact URL is ignored.
  await select('Show other');
  await select('Show original');
  await advance(250);
  expect(screen.getByText(body)).toBeTruthy();
  expect((screen.getByRole('button', { name: 'workspace.context.commit' }) as HTMLButtonElement).disabled).toBe(true);

  if (ending === 'interrupt') {
    // IDLE/NONE describes only the session's latest run. It does not prove
    // that this particular interrupted reply was reverted.
    reads[contextPath] = context(messages, 9);
    reads[recoveredPath] = { sessionId, messages, run: null, runtimeStatus: 'IDLE', responseSource: 'NONE' };
    reads[runPath] = run;
    await select('Show other');
    await select('Show original');
    const priorProbes = get.mock.calls.filter(([path]) => path === runPath).length;
    await advance(8_500);
    expect(get.mock.calls.filter(([path]) => path === runPath)).toHaveLength(priorProbes + 4);
    expect(screen.getByText(body)).toBeTruthy();
    expect((screen.getByRole('button', { name: 'workspace.context.commit' }) as HTMLButtonElement).disabled).toBe(true);

    // Exact assistant membership in the reverted suffix does prove exclusion.
    reads[runPath] = settled;
    reads[contextPath] = context(messages, 9, [stored]);
    await select('Show other');
    await select('Show original');
    await advance(250);
    expect(screen.queryByText(body)).toBeNull();
    expect(screen.queryByText(stored.content)).toBeNull();
    expect((screen.getByRole('button', { name: 'workspace.context.commit' }) as HTMLButtonElement).disabled).toBe(false);
    expect(send).toHaveBeenCalledOnce();
    expect(post).not.toHaveBeenCalled();
    return;
  }

  // While staying in the same view, the exact run learns the ID before the
  // context read sees it. The session's latest run is deliberately unrelated.
  reads[runPath] = settled;
  reads[contextPath] = context([...messages, user]);
  await advance(750);
  expect(screen.getByText(body)).toBeTruthy();
  reads[contextPath] = context([...messages, user, stored]);
  await advance(1_500);
  expect(screen.queryByText(body)).toBeNull();
  expect(screen.getAllByText(stored.content)).toHaveLength(1);
  const userRow = screen.getByText(user.content).closest<HTMLElement>('article')!;
  fireEvent.click(within(userRow).getByRole('button', { name: 'workspace.context.revert' }));
  await act(async () => {});
  expect(post).toHaveBeenCalledWith(`${contextPath}/revert`, { messageId: user.id, expectedRevision: 8 });
  await select('Show other');
  await select('Show original');
  expect(screen.queryByText(body)).toBeNull();
  expect(screen.queryByText(stored.content)).toBeNull();
  expect(send).toHaveBeenCalledOnce();
  expect(post.mock.calls.map(([path]) => path)).toEqual(ending === 'STOP'
    ? [`${runPath}/stop`, `${contextPath}/revert`] : [`${contextPath}/revert`]);
}, 20_000);

it.each([false, true])('settles slow deleted-session recovery without navigating (new draft: %s)', async newerDraft => {
  const { reads } = setupTimeline();
  const key = crypto.randomUUID();
  const draftRevision = crypto.randomUUID();
  sessionStorage.setItem('easyshell-chat-submission-generation', 'generation');
  sessionStorage.setItem('easyshell-chat-submission', JSON.stringify({ key, accountId: '1', generation: 'generation', draftRevision }));
  writeChatDraft('1', null, 'Previously submitted', draftRevision);
  let finishLookup!: (value: unknown) => void;
  const lookup = new Promise(resolve => { finishLookup = resolve; });
  const get = vi.spyOn(request, 'get').mockImplementation(async path => {
    if (path === '/v1/ai/chat/runs/submission') return await lookup as never;
    return Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 };
  });
  const post = vi.spyOn(request, 'post');
  await act(async () => { render(<MemoryRouter><AiChat /></MemoryRouter>); });
  await act(async () => { await vi.advanceTimersByTimeAsync(500); });
  expect(readChatDraft('1', null)?.revision).toBe(draftRevision);
  if (newerDraft) {
    fireEvent.change(screen.getByDisplayValue('Previously submitted'), { target: { value: 'New draft' } });
    await act(async () => { await vi.advanceTimersByTimeAsync(300); });
    expect(readChatDraft('1', null)?.value).toBe('New draft');
    expect(readChatDraft('1', null)?.revision).not.toBe(draftRevision);
  }
  await act(async () => {
    finishLookup({ code: 200, data: { status: 'ASSOCIATED', sessionUnavailable: true, runId: 'run', sessionId: 'deleted', run: null } });
  });
  expect(get.mock.calls.some(([path]) => path.includes('/sessions/deleted'))).toBe(false);
  expect(post).not.toHaveBeenCalled();
  expect(sendChatRunStream).not.toHaveBeenCalled();
  expect(sessionStorage.getItem('easyshell-chat-submission')).toBeNull();
  expect(readChatDraft('1', null)?.value ?? null).toBe(newerDraft ? 'New draft' : null);
  if (newerDraft) expect(screen.getByDisplayValue('New draft')).toBeTruthy();
});

it('confirms leaving an expired submission and keeps the original draft without sending', async () => {
  const { reads } = setupTimeline();
  const key = crypto.randomUUID();
  sessionStorage.setItem('easyshell-chat-submission-generation', 'generation');
  sessionStorage.setItem('easyshell-chat-submission', JSON.stringify({ key, accountId: '1', generation: 'generation' }));
  writeChatDraft('1', null, 'Preserve this draft');
  reads['/v1/ai/chat/runs/submission'] = { status: 'UNKNOWN', canRetire: true };
  vi.spyOn(request, 'get').mockImplementation(async path => (
    Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 }
  ));
  const post = vi.spyOn(request, 'post').mockResolvedValue({ code: 200, data: { status: 'RETIRED' } });
  await act(async () => { render(<MemoryRouter><AiChat /></MemoryRouter>); });
  const leave = () => within(screen.getByText('workspace.submission.title').closest('.workspace-submission-status')!)
    .getByRole('button', { name: 'workspace.submission.retire' });
  await act(async () => { fireEvent.click(leave()); });
  expect(screen.getByText('workspace.submission.retireWarning')).toBeTruthy();
  await act(async () => { fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'Cancel' })); });
  expect(post).not.toHaveBeenCalled();
  await act(async () => { fireEvent.click(leave()); });
  await act(async () => {
    fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', { name: 'workspace.submission.retire' }));
  });
  expect(post).toHaveBeenCalledExactlyOnceWith('/v1/ai/chat/runs/submission/retire', null,
    expect.objectContaining({ headers: { 'Idempotency-Key': key } }));
  expect(screen.queryByText('workspace.submission.title')).toBeNull();
  expect(screen.getByDisplayValue('Preserve this draft')).toBeTruthy();
  expect(sendChatRunStream).not.toHaveBeenCalled();
});

it('times the stable restored history, live question and committed decision through the real timeline', async () => {
  const { reads, sessionId, sessionPath } = setupTimeline();
  const measure = vi.fn();
  const clearMeasures = vi.fn();
  vi.stubGlobal('performance', { now: performance.now.bind(performance), measure, clearMeasures });
  const path = `${sessionPath}/snapshot`;
  const ask = { id: 'private-question', sessionId, runId: 'private-run', version: 1, state: 'PENDING',
    question: 'Choose a destination', options: ['private-option'], createdAt: '2026-11-23 10:00:04' };
  const history = [{ ...ask, id: 'previous', runId: 'earlier', state: 'ANSWERED', question: 'Earlier choice' }];
  reads[path] = { approvals: [], questions: [], history };
  vi.spyOn(request, 'get').mockImplementation(async url => ({ code: 200, data: reads[url] }));
  const send = vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());
  await act(async () => { render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>); });
  expect(screen.getByText('Earlier choice')).toBeTruthy();
  expect(measure).not.toHaveBeenCalled();
  await act(() => vi.advanceTimersByTimeAsync(48));
  expect(measure.mock.calls).toEqual([['easyshell.chat.question.restore.history', { start: 0 }]]);

  fireEvent.change(screen.getByRole('textbox', { name: 'workspace.messageInput' }), { target: { value: 'Ask me' } });
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'workspace.sendMessage' })); });
  const [, onEvent, , , , onRun] = send.mock.calls[0];
  reads[path] = { approvals: [], questions: [ask], history };
  await act(async () => {
    onEvent({ type: 'SESSION', sessionId });
    onRun?.({ sessionId, runId: ask.runId, status: 'RUNNING', content: '', contentTruncated: false,
      oldestSequence: 1, latestSequence: 0, recoveryScope: 'PROCESS_LOCAL', events: [], presentationEvents: [] });
    onEvent({ type: 'TOOL_CALL', sessionId, callId: 'call', toolName: 'askQuestion', toolArgs: '{}' });
    onEvent({ type: 'AWAITING_INPUT', sessionId, waitKind: 'QUESTION', waitRef: ask.id, callId: 'call' });
  });
  await act(() => vi.advanceTimersByTimeAsync(48));
  await act(() => vi.advanceTimersByTimeAsync(48));
  expect(screen.getByText(ask.question)).toBeTruthy();
  expect(measure.mock.calls[1]).toEqual(['easyshell.chat.question.stream.pending', { start: 48 }]);
  const question = { ...ask, state: 'ANSWERED', version: 2, answerValues: ask.options, answerText: 'custom destination' };
  const post = vi.spyOn(request, 'post').mockResolvedValue({ code: 200, data: { question } });
  reads[path] = { approvals: [], questions: [], history: [...history, { ...question }] };
  fireEvent.click(screen.getByRole('button', { name: 'private-option' }));
  fireEvent.change(screen.getByRole('textbox', { name: 'questions.text' }), { target: { value: question.answerText } });
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'questions.submit' })); });
  expect(post).toHaveBeenCalledWith(`/v1/ai/chat/questions/${ask.id}/answer`, {
    action: 'ANSWER', values: ask.options, text: question.answerText, expectedVersion: ask.version,
  });
  expect(screen.getByText('private-option · custom destination').closest('.workspace-question-history-card')).toBeTruthy();
  expect(measure).toHaveBeenCalledTimes(2);
  await act(() => vi.advanceTimersByTimeAsync(3500));
  expect(measure.mock.calls.slice(2)).toEqual([['easyshell.chat.question.decision.ready', { start: 144 }]]);
  expect(clearMeasures.mock.calls).toEqual(measure.mock.calls.map(([name]) => [name]));
});

it.each(['approve', 'reject'])('keeps the %s receipt visible through resume and history reload with the tool group folded', async action => {
  const { reads, sessionId, sessionPath, messages } = setupTimeline();
  messages[1] = { ...messages[1], content: '', segments: [
    { kind: 'tool', toolCallId: 'hosts', toolName: 'listHosts', toolArgs: '{}', toolResult: 'ok' },
    { kind: 'tool', toolCallId: 'invoke', toolName: 'executeScript', toolArgs: '{}', approvalTaskId: 'review' },
  ] };
  const approval = { id: 'review', sessionId, name: 'Disk check', canConfirm: true, approvalStatus: 'pending' };
  reads[`${sessionPath}/snapshot`] = { approvals: [approval], questions: [], history: [], workStates: [] };
  const history = { taskId: approval.id, name: approval.name, assistantMessageId: 2, toolCallId: 'invoke',
    source: 'ai_chat', state: 'PENDING_CONFIRMATION', approvalStatus: 'pending' };
  reads[`${sessionPath}/approval-history`] = [history];
  vi.spyOn(request, 'get').mockImplementation(async path => (
    Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 }
  ));
  let settle!: () => void;
  const post = vi.spyOn(request, 'post').mockImplementation(() => new Promise(resolve => {
    settle = () => resolve({ code: 200, data: { suspended: true, suspendedRunId: 'prior', resumedRunId: 'next' } });
  }));
  const send = vi.mocked(sendChatRunStream);
  const page = () => <MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>;
  const mounted = await act(async () => render(page()));
  const approve = action === 'approve';
  const button = screen.getByRole('button', { name: approve ? /confirmExecute/ : /cancelExecute/ });
  fireEvent.click(button);
  fireEvent.click(button);
  expect(post).toHaveBeenCalledOnce();
  expect(post.mock.calls[0][0]).toBe(`/v1/ai/chat/${action}/review`);
  expect(document.querySelector('.workspace-shell-approval-dock .ant-btn-loading')).toBeTruthy();
  await act(async () => settle());
  const receipt = () => {
    const rows = document.querySelectorAll('[data-approval-inline-task-id="review"]');
    expect(rows).toHaveLength(1);
    expect(rows[0].textContent).toContain(approve ? 'approval.filter.approved' : 'approval.filter.rejected');
    expect(document.querySelector('.workspace-shell-approval-dock')).toBeNull();
    return rows[0];
  };
  expect(receipt().querySelector('[data-approval-task-state]')).toBeNull();
  mounted.unmount();
  reads[`${sessionPath}/approval-history`] = [{ ...history, approvalStatus: approve ? 'approved' : 'rejected',
    state: approve ? 'SUCCESS' : 'REJECTED', dispatchedTaskId: approve ? 'exec' : null }];
  await act(async () => { render(page()); });
  const toggle = document.querySelector('.workspace-tool-group > button')!;
  for (const expanded of [false, true, false]) {
    if (toggle.getAttribute('aria-expanded') !== String(expanded)) fireEvent.click(toggle);
    expect(!!receipt().querySelector('[data-approval-task-state="SUCCESS"]')).toBe(approve);
  }
  expect(send).not.toHaveBeenCalled();
  expect(post).toHaveBeenCalledOnce();
});

it('projects AWAITING_INPUT risk confirmation onto the dock and matching tool row, and never sends a synthetic prompt on snapshot approval', async () => {
  const { reads, sessionId, sessionPath } = setupTimeline();
  reads[`${sessionPath}/snapshot`] = {
    approvals: [
      {
        id: 'snap-task', sessionId, name: 'Restart database', riskLevel: 'HIGH',
        approvalStatus: 'pending', confirmationStatus: 'pending', canConfirm: true,
        dispatchedTaskId: 'exec-99', createdAt: '2026-11-23 10:00:05',
      },
    ],
    questions: [], history: [], workStates: [],
  };
  const get = vi.spyOn(request, 'get').mockImplementation(async path => (
    Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 }
  ));
  const post = vi.spyOn(request, 'post').mockResolvedValue({ code: 200, data: { suspended: true, suspendedRunId: 'suspended-run-0', resumedRunId: 'resumed-run-1' } });
  const send = vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());
  const resumedEvents: Array<unknown> = [];
  const onResumed = (event: Event) => { resumedEvents.push((event as CustomEvent).detail); };
  window.addEventListener('easyshell:chat-resumed', onResumed);

  try {
    await act(async () => {
      render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>);
    });
    const dock = screen.getByRole('region', { name: 'workspace.pendingApprovalsTitle' });
    const card = within(dock).getByText('Restart database').closest('[data-approval-task-id="snap-task"]')!;
    expect(card).toBeTruthy();
    expect(card.querySelector('[data-dispatched-task-id="exec-99"]')).toBeTruthy();

    // Clicking Confirm Execute on a snapshot approval posts once, emits chat-resumed, and NEVER sends a synthetic follow-up chat.
    await act(async () => {
      fireEvent.click(within(card as HTMLElement).getByRole('button', { name: /components\.approval\.confirmExecute/ }));
    });
    expect(post).toHaveBeenCalledWith('/v1/ai/chat/approve/snap-task', { decision: 'ONCE' });
    expect(send).not.toHaveBeenCalled();
    expect(resumedEvents).toContainEqual({ sessionId, runId: 'resumed-run-1', afterRunId: 'suspended-run-0' });

    // Now start a live run and deliver TOOL_CALL + AWAITING_INPUT(RISK_CONFIRMATION).
    fireEvent.change(screen.getByRole('textbox', { name: 'workspace.messageInput' }), { target: { value: 'Run guarded command' } });
    await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'workspace.sendMessage' })); });
    expect(send).toHaveBeenCalledOnce();

    const [, onEvent, , , , onRun] = send.mock.calls[0];
    const run: RecoverableChatRun = {
      sessionId, runId: 'live-approval-run', status: 'RUNNING', content: '', contentTruncated: false,
      oldestSequence: 1, latestSequence: 0, recoveryScope: 'PROCESS_LOCAL', events: [], presentationEvents: [],
    };
    const snapshotReadsBefore = get.mock.calls.filter(([path]) => path === `${sessionPath}/snapshot`).length;
    await act(async () => {
      onEvent({ type: 'SESSION', sessionId });
      onRun?.(run);
      onEvent({ type: 'TOOL_CALL', sessionId, callId: 'call-risk-1', toolName: 'executeScript', toolArgs: '{"cmd":"reboot"}' });
      onEvent({ type: 'AWAITING_INPUT', sessionId, waitKind: 'RISK_CONFIRMATION', waitRef: 'live-task-1', callId: 'call-risk-1' });
      vi.advanceTimersToNextFrame();
    });

    // AWAITING_INPUT triggers an immediate snapshot refresh and anchors the inline status onto the matching tool row without duplicating buttons.
    expect(get.mock.calls.filter(([path]) => path === `${sessionPath}/snapshot`).length).toBeGreaterThan(snapshotReadsBefore);
    const inlineTool = document.querySelector('[data-approval-inline-task-id="live-task-1"]');
    expect(inlineTool).toBeTruthy();
    expect(within(inlineTool as HTMLElement).queryByRole('button', { name: /components\.approval\.confirmExecute/ })).toBeNull();
    const liveDockCard = document.querySelector('.workspace-shell-approval-dock [data-approval-task-id="live-task-1"]');
    expect(liveDockCard).toBeTruthy();
    // Placeholder from SSE AWAITING_INPUT must stay non-confirmable until snapshot proves canConfirm=true.
    expect((within(liveDockCard as HTMLElement).getByRole('button', { name: /components\.approval\.confirmExecute/ }) as HTMLButtonElement).disabled).toBe(true);
  } finally {
    window.removeEventListener('easyshell:chat-resumed', onResumed);
  }
});

it('keeps optimistic sent messages at the bottom even when server LocalDateTime rows parse ahead of client UTC', async () => {
  const { reads, sessionId, sessionPath } = setupTimeline();
  const futureDate = new Date(Date.now() + 2 * 60 * 60 * 1000);
  const pad = (value: number) => String(value).padStart(2, '0');
  const aheadNaive = (offsetSec: number) => {
    const shifted = new Date(futureDate.getTime() + offsetSec * 1000);
    return `${shifted.getFullYear()}-${pad(shifted.getMonth() + 1)}-${pad(shifted.getDate())}T`
      + `${pad(shifted.getHours())}:${pad(shifted.getMinutes())}:${pad(shifted.getSeconds())}`;
  };
  const futureMessages: AiChatMessage[] = [
    { id: 10, sessionId, role: 'user', content: 'Earlier server question', createdAt: aheadNaive(0) },
    { id: 11, sessionId, role: 'assistant', content: 'Earlier server answer', createdAt: aheadNaive(5) },
  ];
  reads[`${sessionPath}/messages`] = futureMessages;
  reads[`/v1/ai/chat/context/${sessionId}`] = { sessionId, revision: 3, canRestore: false, activeMessages: futureMessages };
  reads[`${sessionPath}/recovery`] = { sessionId, messages: futureMessages, run: null };
  vi.spyOn(request, 'get').mockImplementation(async path => (
    Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 }
  ));
  vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());

  await act(async () => {
    render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>);
  });
  fireEvent.change(screen.getByRole('textbox', { name: 'workspace.messageInput' }), { target: { value: 'Fresh bottom prompt' } });
  await act(async () => {
    fireEvent.click(screen.getByRole('button', { name: 'workspace.sendMessage' }));
  });

  const earlier = screen.getByText('Earlier server answer');
  const fresh = within(document.querySelector<HTMLElement>('.ai-chat-messages')!).getByText('Fresh bottom prompt');
  expect(earlier.compareDocumentPosition(fresh) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
});

it('chat-resumed polling skips the old WAITING_INPUT run and attaches to the resumed run once available', async () => {
  const { reads, sessionId, sessionPath, messages } = setupTimeline();
  const suspendedRun: RecoverableChatRun = {
    sessionId, runId: 'run-suspended', status: 'WAITING_INPUT', content: '', contentTruncated: false,
    oldestSequence: 1, latestSequence: 0, recoveryScope: 'PERSISTENT', events: [], presentationEvents: [],
  };
  const resumedRun: RecoverableChatRun = {
    sessionId, runId: 'run-resumed', status: 'RUNNING', content: '', contentTruncated: false,
    oldestSequence: 1, latestSequence: 0, recoveryScope: 'PERSISTENT', events: [], presentationEvents: [],
  };
  let recoveryPollCount = 0;
  vi.spyOn(request, 'get').mockImplementation(async path => {
    if (path === `${sessionPath}/recovery`) {
      recoveryPollCount += 1;
      // Initial page load sees null, first resume poll still sees WAITING_INPUT, second sees resumed RUNNING run.
      const run = recoveryPollCount === 1 ? null : recoveryPollCount === 2 ? suspendedRun : resumedRun;
      return { code: 200, data: { sessionId, messages, run } };
    }
    return Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 };
  });
  const send = vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());

  await act(async () => {
    render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>);
  });
  expect(send).not.toHaveBeenCalled();

  await act(async () => {
    window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', {
      detail: { sessionId, runId: null, afterRunId: 'run-suspended' },
    }));
    await vi.advanceTimersByTimeAsync(250);
  });
  expect(send).not.toHaveBeenCalled();

  await act(async () => {
    await vi.advanceTimersByTimeAsync(850);
  });
  expect(send).toHaveBeenCalledOnce();
  expect(send.mock.calls[0][4]).toMatchObject({ runId: 'run-resumed', status: 'RUNNING' });
});

it('keeps a HIGH approval card continuously mounted across suspended stream end while snapshot is still in flight', async () => {
  const { reads, sessionId, sessionPath } = setupTimeline();
  let resolveDelayedSnapshot!: (value: unknown) => void;
  let snapshotCalls = 0;
  vi.spyOn(request, 'get').mockImplementation(async path => {
    if (path === `${sessionPath}/snapshot`) {
      snapshotCalls += 1;
      if (snapshotCalls === 1) return { code: 200, data: reads[path] };
      return await new Promise<unknown>(resolve => { resolveDelayedSnapshot = resolve; }) as { code: number; data: unknown };
    }
    return Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 };
  });
  const send = vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());

  await act(async () => {
    render(<MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>);
  });

  fireEvent.change(screen.getByRole('textbox', { name: 'workspace.messageInput' }), { target: { value: 'Run high risk command' } });
  await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'workspace.sendMessage' })); });
  const [, onEvent, , onComplete, , onRun] = send.mock.calls[0];

  await act(async () => {
    onEvent({ type: 'SESSION', sessionId });
    onRun?.({
      sessionId, runId: 'run-high-1', status: 'RUNNING', content: '', contentTruncated: false,
      oldestSequence: 1, latestSequence: 0, recoveryScope: 'PROCESS_LOCAL', events: [], presentationEvents: [],
    });
    onEvent({ type: 'TOOL_CALL', sessionId, callId: 'call-high-1', toolName: 'executeScript', toolArgs: '{"cmd":"rm -rf /var/tmp/old"}' });
    onEvent({ type: 'AWAITING_INPUT', sessionId, waitKind: 'RISK_CONFIRMATION', waitRef: 'task-high-1', callId: 'call-high-1' });
    vi.advanceTimersToNextFrame();
  });

  expect(document.querySelector('.workspace-shell-approval-dock [data-approval-task-id="task-high-1"]')).toBeTruthy();

  // Stream finishes BEFORE getChatSnapshot resolves — card MUST NOT disappear during the handoff!
  await act(async () => {
    onComplete();
    vi.advanceTimersToNextFrame();
  });
  expect(document.querySelector('.workspace-shell-approval-dock [data-approval-task-id="task-high-1"]')).toBeTruthy();

  // Now the delayed snapshot resolves with HIGH risk & canConfirm=true — card upgrades in place cleanly.
  await act(async () => {
    resolveDelayedSnapshot({
      code: 200,
      data: {
        approvals: [{ id: 'task-high-1', name: 'Clean old cache', riskLevel: 'HIGH', approvalStatus: 'pending', sessionId, canConfirm: true }],
        questions: [],
        history: [],
        workStates: [],
      },
    });
    vi.advanceTimersToNextFrame();
  });
  const upgradedCard = document.querySelector('.workspace-shell-approval-dock [data-approval-task-id="task-high-1"]');
  expect(upgradedCard).toBeTruthy();
  expect((within(upgradedCard as HTMLElement).getByRole('button', { name: /components\.approval\.confirmExecute/ }) as HTMLButtonElement).disabled).toBe(false);
});

it('auto-approves MEDIUM tasks without flashing a pending dock card while still surfacing HIGH cards once', async () => {
  window.localStorage.setItem('easyshell-chat-auto-approve:user:1', JSON.stringify({ enabled: false }));
  try {
    const { reads, sessionId, sessionPath } = setupTimeline();
    reads['/v1/ai/auto-approve'] = { mode: 'FRONTEND', levels: ['LOW', 'MEDIUM'], version: 5 };
    let releasePendingSnapshot = false;
    let approvedOnServer = false;
    const snapshotGate = new Promise<void>(resolve => {
      (globalThis as Record<string, unknown>).__releaseMedSnap = () => {
        releasePendingSnapshot = true;
        resolve();
      };
    });
    vi.spyOn(request, 'get').mockImplementation(async path => {
      if (path === `${sessionPath}/snapshot`) {
        if (!releasePendingSnapshot && send.mock.calls.length > 0) {
          await snapshotGate;
        }
        if (send.mock.calls.length === 0) return { code: 200, data: reads[path] };
        return {
          code: 200,
          data: {
            securityInvestigation: false,
            approvals: approvedOnServer
              ? [{ id: 'task-high', name: 'High risk action', riskLevel: 'HIGH', approvalStatus: 'pending', sessionId, canConfirm: true, source: 'ai_auto' }]
              : [{ id: 'task-med-1', name: 'Reload nginx', riskLevel: 'MEDIUM', approvalStatus: 'pending', sessionId, canConfirm: true, source: 'ai_auto' }],
            questions: [],
            history: [],
            workStates: [],
          },
        };
      }
      return Object.hasOwn(reads, path) ? { code: 200, data: reads[path] } : { code: 404 };
    });
    const post = vi.spyOn(request, 'post').mockImplementation(async path => {
      if (path === '/v1/ai/auto-approve/confirm') {
        approvedOnServer = true;
        return { code: 200, data: null };
      }
      return { code: 200, data: null };
    });
    const send = vi.mocked(sendChatRunStream).mockReturnValue(new AbortController());

    await act(async () => {
      render(<VerifiedSessionContext.Provider value={{ epoch: getSessionEpoch(), userId: 1 }}>
        <MemoryRouter initialEntries={[`/ai/chat?session=${sessionId}`]}><AiChat /></MemoryRouter>
      </VerifiedSessionContext.Provider>);
    });

    fireEvent.change(screen.getByRole('textbox', { name: 'workspace.messageInput' }), { target: { value: 'Run medium command' } });
    await act(async () => { fireEvent.click(screen.getByRole('button', { name: 'workspace.sendMessage' })); });
    const [, onEvent, , onComplete] = send.mock.calls[0];

    await act(async () => {
      onEvent({ type: 'SESSION', sessionId });
      onEvent({ type: 'TOOL_CALL', sessionId, callId: 'call-med-1', toolName: 'executeScript', toolArgs: '{"cmd":"systemctl reload nginx"}' });
      onEvent({ type: 'AWAITING_INPUT', sessionId, waitKind: 'RISK_CONFIRMATION', waitRef: 'task-med-1', callId: 'call-med-1' });
      onComplete();
      vi.advanceTimersToNextFrame();
    });

    // While awaiting snapshot hydration under auto-approve, pending dock card does NOT flash.
    expect(post.mock.calls.filter(([path]) => path.includes('approve'))).toEqual([]);
    expect(document.querySelector('.workspace-shell-approval-dock [data-approval-task-id="task-med-1"]')).toBeNull();

    // Snapshot resolves with MEDIUM & canConfirm=true -> auto-approves immediately without flashing the pending dock!
    await act(async () => {
      ((globalThis as Record<string, unknown>).__releaseMedSnap as () => void)();
      await vi.advanceTimersByTimeAsync(20);
    });

    expect(post.mock.calls.filter(([path]) => path.includes('approve'))).toEqual([
      ['/v1/ai/auto-approve/confirm', { sessionId, taskId: 'task-med-1', version: 5 }],
    ]);
    expect(document.querySelector('.workspace-shell-approval-dock [data-approval-task-id="task-med-1"]')).toBeNull();
    expect(document.querySelectorAll('.workspace-shell-approval-dock [data-approval-task-id="task-high"]')).toHaveLength(1);
  } finally {
    window.localStorage.removeItem('easyshell-chat-auto-approve:user:1');
  }
});
