import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { sendChatRunStream, recoverChatSubmission, acknowledgeChatSubmission } from './ai';
import type { ChatRunSnapshot } from '../pages/ai/chat/types';

const state = vi.hoisted(() => ({ epoch: 0, listeners: new Set<() => void>(), post: vi.fn(), get: vi.fn() }));
vi.mock('./request', () => ({
  default: { post: state.post, get: state.get }, getToken: () => null, clearSession: vi.fn(),
  getSessionEpoch: () => state.epoch,
  subscribeSessionEpoch: (listener: () => void) => { state.listeners.add(listener); return () => { state.listeners.delete(listener); }; },
}));
vi.mock('../i18n', () => ({ default: { language: 'en-US', t: (key: string) => key } }));
const snapshot = (patch: Partial<ChatRunSnapshot> = {}): ChatRunSnapshot => ({
  runId: 'run', sessionId: 'session', recoveryScope: 'PROCESS_LOCAL', status: 'RUNNING',
  oldestSequence: 1, latestSequence: 1, content: 'A', contentTruncated: false,
  events: [{ sequence: 1, event: { type: 'CONTENT', content: 'A' } }], ...patch,
});
const flush = async () => { for (let i = 0; i < 30; i++) await Promise.resolve(); };
const sse = (text: string) => ({ ok: true, body: new ReadableStream({ start(controller) {
  controller.enqueue(new TextEncoder().encode(text)); controller.close();
} }) });
beforeEach(() => { vi.useFakeTimers(); sessionStorage.clear(); state.epoch = 0; state.post.mockReset(); state.get.mockReset();
  state.get.mockResolvedValue({ code: 200, data: { id: 1 } });
});
afterEach(() => { state.epoch++; for (const listener of [...state.listeners]) listener(); vi.useRealTimers(); vi.unstubAllGlobals(); });

describe('process-local chat recovery', () => {
  it('rebuilds an evicted snapshot, handles reset without an id and resumes only GET at its waterline', async () => {
    const initial = { ...snapshot(), oldestSequence: 90, latestSequence: 601, content: 'AB',
      presentationEvents: [{ type: 'PLAN_CONFIRMED' }], finalized: false } as ChatRunSnapshot;
    const rebuilt = { ...initial, latestSequence: 900, content: 'ABC', finalized: false };
    const finished = { ...rebuilt, latestSequence: 901, content: 'ABCD', status: 'COMPLETED', finalized: true };
    state.get.mockResolvedValueOnce({ code: 200, data: rebuilt }).mockResolvedValueOnce({ code: 200, data: finished });
    const fetchMock = vi.fn().mockResolvedValueOnce(sse('event: reset\ndata: {"code":"EVENT_GAP"}\n\n'))
      .mockResolvedValueOnce(sse('id: 900\ndata: {"type":"CONTENT","content":"duplicate"}\n\nid: 901\ndata: {"type":"CONTENT","content":"D"}\n\n'));
    vi.stubGlobal('fetch', fetchMock);
    const events = vi.fn(), error = vi.fn(), done = vi.fn(), replace = vi.fn();
    sendChatRunStream(null, events, error, done, initial, undefined, replace);
    await flush();
    await vi.advanceTimersByTimeAsync(1000);
    await flush();
    expect(fetchMock.mock.calls.map(([url]) => url)).toEqual([
      '/api/v1/ai/chat/runs/run/events?after=601', '/api/v1/ai/chat/runs/run/events?after=900',
    ]);
    expect(replace.mock.calls.map(([run]) => run.content)).toEqual(['AB', 'ABC', 'ABCD']);
    expect(events.mock.calls.filter(([event]) => event.type === 'CONTENT').map(([event]) => event.content)).toEqual(['D']);
    expect(state.post).not.toHaveBeenCalled();
    expect(error).not.toHaveBeenCalled();
    expect(done).toHaveBeenCalledOnce();
  });

  it('waits for finalized on FAILED and preserves its display error without resubmission', async () => {
    const failed = { ...snapshot({ status: 'FAILED' }), finalized: false, presentationEvents: [], error: 'Quota exceeded' };
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(sse('')));
    state.get.mockResolvedValue({ code: 200, data: { ...failed, finalized: true } });
    const done = vi.fn(), error = vi.fn(), replace = vi.fn();
    sendChatRunStream(null, vi.fn(), error, done, failed, undefined, replace);
    await flush();
    expect(fetch).toHaveBeenCalledOnce();
    expect(replace.mock.calls.at(-1)?.[0]).toMatchObject({ error: 'Quota exceeded', finalized: true });
    expect(done).toHaveBeenCalledOnce();
    expect(error).not.toHaveBeenCalled();
    expect(state.post).not.toHaveBeenCalled();
  });
  it('creates secure generation and keys on HTTP, recovers a lost response and assigns a fresh key to the next message', async () => {
    const getRandomValues = vi.fn(crypto.getRandomValues.bind(crypto));
    vi.stubGlobal('crypto', { getRandomValues });
    state.post.mockRejectedValueOnce(new Error('lost response'));
    state.get.mockImplementation((url: string) => Promise.resolve(url === '/v1/auth/me'
      ? { code: 200, data: { id: 1 } } : { code: 404 }));
    const error = vi.fn(), done = vi.fn();
    sendChatRunStream({ message: 'first', targetAgentIds: [] }, vi.fn(), error, done);
    await flush();
    expect(error.mock.calls[0][0].message).toContain('UNKNOWN');
    const pending = JSON.parse(sessionStorage.getItem('easyshell-chat-submission')!);
    const uuid = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;
    expect(pending.key).toMatch(uuid);
    expect(pending.generation).toMatch(uuid);
    expect(pending.key).not.toBe(pending.generation);
    const run = snapshot({ status: 'COMPLETED' });
    const associated = { code: 200, data: { status: 'ASSOCIATED', runId: run.runId, sessionId: run.sessionId, run } };
    state.get.mockImplementation((url: string) => Promise.resolve(url === '/v1/auth/me'
      ? { code: 200, data: { id: 1 } } : associated));
    expect(await recoverChatSubmission()).toEqual(run);
    expect(state.post).toHaveBeenCalledOnce();
    expect(state.post.mock.calls[0][1]).toEqual({ message: 'first', targetAgentIds: [] });
    expect(state.get.mock.calls.filter(([url]) => url.endsWith('/runs/submission'))
      .every(([, config]) => config.headers['Idempotency-Key'] === pending.key)).toBe(true);
    acknowledgeChatSubmission('session');
    state.post.mockResolvedValueOnce(associated);
    sendChatRunStream({ sessionId: 'session', message: 'second' }, vi.fn(), error, done);
    await flush();
    expect(state.post).toHaveBeenCalledTimes(2);
    expect(state.post.mock.calls[1][2].headers['Idempotency-Key']).not.toBe(pending.key);
    expect(sessionStorage.getItem('easyshell-chat-submission-generation')).toBe(pending.generation);
    expect(getRandomValues).toHaveBeenCalledTimes(3);
    expect(done).toHaveBeenCalledOnce();
    expect(error).toHaveBeenCalledOnce();
  });
  it.each(['INTERRUPTED', 'UNKNOWN'] as const)('never subscribes or dispatches a recovered %s execution', async status => {
    vi.stubGlobal('fetch', vi.fn());
    const error = vi.fn(), done = vi.fn();
    sendChatRunStream(null, vi.fn(), error, done, snapshot({ status, recoveryScope: 'PERSISTENT', assistantMessageId: 42 }));
    await flush();
    expect(state.post).not.toHaveBeenCalled();
    expect(fetch).not.toHaveBeenCalled();
    expect(error).toHaveBeenCalledOnce();
    expect(done).not.toHaveBeenCalled();
  });
  it('replays the frozen snapshot and deduplicates SSE ids, then resumes GET after a disconnect', async () => {
    const fetchMock = vi.fn().mockRejectedValueOnce(new Error('offline'))
      .mockResolvedValueOnce(sse('id: 1\ndata: {"type":"CONTENT","content":"A"}\n\nid: 2\ndata: {"type":"CONTENT","content":"B"}\n\n'));
    vi.stubGlobal('fetch', fetchMock);
    state.get.mockResolvedValue({ code: 200, data: snapshot({ status: 'COMPLETED', latestSequence: 2 }) });
    const event = vi.fn(), error = vi.fn(), done = vi.fn();
    sendChatRunStream(null, event, error, done, snapshot());
    await flush();
    await vi.advanceTimersByTimeAsync(1000);
    await flush();
    expect(event.mock.calls.filter(([value]) => value.type === 'CONTENT').map(([value]) => value.content)).toEqual(['A', 'B']);
    expect(fetchMock.mock.calls.map(([url, options]) => [url, options.method])).toEqual([
      ['/api/v1/ai/chat/runs/run/events?after=1', 'GET'], ['/api/v1/ai/chat/runs/run/events?after=1', 'GET'],
    ]);
    expect(state.post).not.toHaveBeenCalled();
    expect(error).not.toHaveBeenCalled();
    expect(done).toHaveBeenCalledOnce();
  });

  it.each([snapshot({ oldestSequence: 2 }), snapshot({ contentTruncated: true }), snapshot({ latestSequence: 2 })])(
    'fails closed for incomplete snapshots without starting execution', async run => {
      const error = vi.fn(), done = vi.fn();
      vi.stubGlobal('fetch', vi.fn());
      sendChatRunStream(null, vi.fn(), error, done, run);
      await flush();
      expect(error).toHaveBeenCalledOnce();
      expect(done).not.toHaveBeenCalled();
      expect(fetch).not.toHaveBeenCalled();
      expect(state.post).not.toHaveBeenCalled();
    },
  );

  it('reports a cursor gap without POST retries', async () => {
    state.post.mockResolvedValue({ code: 200, data: { status: 'ASSOCIATED', retryable: false, runId: 'run', sessionId: 'session', run: snapshot() } });
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: false, status: 409 }));
    const error = vi.fn();
    sendChatRunStream({ message: 'hello' }, vi.fn(), error, vi.fn());
    await flush();
    expect(state.post).toHaveBeenCalledOnce();
    expect(fetch).toHaveBeenCalledOnce();
    expect(error).toHaveBeenCalledOnce();
  });

  it('ignores an old account start response and abort never invokes server stop', async () => {
    let resolve!: (value: unknown) => void;
    state.post.mockReturnValue(new Promise(done => { resolve = done; }));
    vi.stubGlobal('fetch', vi.fn());
    const event = vi.fn(), error = vi.fn(), done = vi.fn();
    const controller = sendChatRunStream({ message: 'hello' }, event, error, done);
    await flush();
    state.epoch++;
    for (const listener of [...state.listeners]) listener();
    resolve({ code: 200, data: snapshot() });
    await flush();
    expect(controller.signal.aborted).toBe(true);
    expect(event).not.toHaveBeenCalled();
    expect(error).not.toHaveBeenCalled();
    expect(done).not.toHaveBeenCalled();
    expect(fetch).not.toHaveBeenCalled();
    expect(state.post).toHaveBeenCalledOnce();
  });

  it('never rePOSTs an uncertain submission after 404 or UNKNOWN, including a new intent', async () => {
    state.post.mockRejectedValue(new Error('lost response'));
    state.get.mockImplementation((url: string) => Promise.resolve(url === '/v1/auth/me'
      ? { code: 200, data: { id: 1 } } : { code: 404, data: null }));
    const error = vi.fn();
    sendChatRunStream({ message: 'private first intent' }, vi.fn(), error, vi.fn());
    await flush();
    expect(error.mock.calls[0][0].message).toContain('UNKNOWN');
    const stored = sessionStorage.getItem('easyshell-chat-submission')!;
    const key = JSON.parse(stored).key;
    expect(stored).not.toContain('private first intent');
    state.get.mockImplementation((url: string) => Promise.resolve(url === '/v1/auth/me'
      ? { code: 200, data: { id: 1 } } : { code: 200, data: { status: 'UNKNOWN', retryable: false, run: null } }));
    sendChatRunStream({ message: 'changed intent' }, vi.fn(), error, vi.fn());
    await flush();
    expect(state.post).toHaveBeenCalledOnce();
    expect(state.post.mock.calls[0][2].headers['Idempotency-Key']).toBe(key);
    expect(state.get.mock.calls.filter(([url]) => url.endsWith('/runs/submission'))).toHaveLength(6);
    expect(JSON.parse(sessionStorage.getItem('easyshell-chat-submission')!).key).toBe(key);
  });

  it('clears a lost existing-session submission only after recovery proves no run answered it', async () => {
    state.post.mockRejectedValue(new Error('lost response'));
    state.get.mockImplementation((url: string) => Promise.resolve(
      url === '/v1/auth/me' ? { code: 200, data: { id: 1 } }
        : url === '/v1/ai/chat/sessions/existing/recovery' ? { code: 200, data: {
          sessionId: 'existing', recoveryScope: 'PERSISTENT',
          run: { ...snapshot({ sessionId: 'existing', status: 'FAILED', assistantMessageId: null }), finalized: true },
          messages: [{ id: 50, sessionId: 'existing', role: 'user', content: 'retry me', createdAt: '' }],
        } }
          : { code: 404, data: null }));
    const error = vi.fn();
    sendChatRunStream({ sessionId: 'existing', message: 'retry me' }, vi.fn(), error, vi.fn());
    await flush();
    expect(error.mock.calls[0][0].message).toContain('SEND_NOT_STARTED');
    expect(sessionStorage.getItem('easyshell-chat-submission')).toBeNull();
    expect(state.post).toHaveBeenCalledOnce();
  });

  it.each(['session', 'second-session'])('persists association before onRun and protects the next pending key from old acknowledgements (next=%s)', async nextSession => {
    const completed = snapshot({ status: 'COMPLETED' });
    state.post.mockResolvedValueOnce({ code: 200, data: {
      status: 'ASSOCIATED', retryable: false, runId: completed.runId, sessionId: completed.sessionId, run: completed,
    } });
    const onRun = vi.fn(() => {
      expect(JSON.parse(sessionStorage.getItem('easyshell-chat-submission')!).sessionId).toBe('session');
    });
    const done = vi.fn(), error = vi.fn();
    sendChatRunStream({ message: 'first' }, vi.fn(), error, done, undefined, onRun);
    await flush();
    expect(onRun).toHaveBeenCalledOnce();
    expect(done).toHaveBeenCalledOnce();
    const firstKey = state.post.mock.calls[0][2].headers['Idempotency-Key'];
    acknowledgeChatSubmission('wrong-session');
    expect(sessionStorage.getItem('easyshell-chat-submission')).not.toBeNull();
    acknowledgeChatSubmission('session');
    expect(sessionStorage.getItem('easyshell-chat-submission')).toBeNull();

    let resolve!: (value: unknown) => void;
    state.post.mockReturnValueOnce(new Promise(done => { resolve = done; }));
    sendChatRunStream({ sessionId: nextSession, message: 'second' }, vi.fn(), error, done);
    await flush();
    const pending = JSON.parse(sessionStorage.getItem('easyshell-chat-submission')!);
    expect(pending.key).not.toBe(firstKey);
    expect(pending).not.toHaveProperty('sessionId');
    acknowledgeChatSubmission('session');
    acknowledgeChatSubmission('session');
    expect(JSON.parse(sessionStorage.getItem('easyshell-chat-submission')!).key).toBe(pending.key);
    resolve({ code: 200, data: { status: 'ASSOCIATED', retryable: false,
      runId: 'second-run', sessionId: nextSession, run: snapshot({ runId: 'second-run', sessionId: nextSession, status: 'COMPLETED' }) } });
    await flush();
    if (nextSession !== 'session') acknowledgeChatSubmission('session');
    expect(JSON.parse(sessionStorage.getItem('easyshell-chat-submission')!).key).toBe(pending.key);
    acknowledgeChatSubmission(nextSession);
    expect(sessionStorage.getItem('easyshell-chat-submission')).toBeNull();
    expect(state.post).toHaveBeenCalledTimes(2);
    expect(error).not.toHaveBeenCalled();
  });

  it('refuses to look up another real account pending key and clears metadata on logout', async () => {
    sessionStorage.setItem('easyshell-chat-submission-generation', 'generation');
    sessionStorage.setItem('easyshell-chat-submission', JSON.stringify({ accountId: '2', generation: 'generation', key: crypto.randomUUID() }));
    expect(await recoverChatSubmission()).toBeNull();
    expect(state.get).toHaveBeenCalledExactlyOnceWith('/v1/auth/me');
    expect(sessionStorage.getItem('easyshell-chat-submission')).toBeNull();
    sessionStorage.setItem('easyshell-chat-submission', 'pending');
    state.epoch++;
    for (const listener of [...state.listeners]) listener();
    expect(sessionStorage.getItem('easyshell-chat-submission')).toBeNull();
    expect(sessionStorage.getItem('easyshell-chat-submission-generation')).toBeNull();
  });
});
