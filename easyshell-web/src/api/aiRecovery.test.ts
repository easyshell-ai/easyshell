import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { sendChatRunStream, recoverChatSubmission, resolveChatSubmission, acknowledgeChatSubmission } from './ai';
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
  it('keeps one reader and its waterline through extended outages and a foreground wake', async () => {
    const fetchMock = vi.fn().mockRejectedValue(new Error('offline'));
    vi.stubGlobal('fetch', fetchMock);
    state.get.mockRejectedValueOnce(new Error('offline')).mockResolvedValue({ code: 200, data: snapshot() });
    const event = vi.fn(), error = vi.fn(), done = vi.fn(), reconnecting = vi.fn();
    sendChatRunStream(null, event, error, done, snapshot(), undefined, undefined, undefined, reconnecting);
    await flush();
    await vi.advanceTimersByTimeAsync(8000);
    expect(fetchMock.mock.calls.length).toBeGreaterThan(5);
    expect(reconnecting).toHaveBeenCalledWith(true);
    expect(error).not.toHaveBeenCalled();
    expect(done).not.toHaveBeenCalled();
    const before = fetchMock.mock.calls.length;
    fetchMock.mockResolvedValueOnce(sse('id: 1\ndata: {"type":"CONTENT","content":"A"}\n\nid: 2\ndata: {"type":"CONTENT","content":"B"}\n\n'));
    state.get.mockResolvedValueOnce({ code: 200, data: snapshot({ status: 'WAITING_INPUT', latestSequence: 2 }) });
    window.dispatchEvent(new Event('online'));
    window.dispatchEvent(new Event('online'));
    await flush();
    await vi.advanceTimersByTimeAsync(30_000);
    expect(fetchMock).toHaveBeenCalledTimes(before + 1);
    expect(fetchMock.mock.calls.every(([url]) => url.endsWith('/run/events?after=1'))).toBe(true);
    expect(event.mock.calls.filter(([e]) => e.type === 'CONTENT').map(([e]) => e.content)).toEqual(['A', 'B']);
    expect(done).toHaveBeenCalledOnce();
    expect(error).not.toHaveBeenCalled();
    expect(state.post).not.toHaveBeenCalled();
  });

  it('retires the retry timer on access revocation and on explicit detach', async () => {
    const fetchMock = vi.fn().mockRejectedValueOnce(new Error('offline')).mockResolvedValue({ ok: false, status: 403 });
    vi.stubGlobal('fetch', fetchMock);
    const error = vi.fn();
    const controller = sendChatRunStream(null, vi.fn(), error, vi.fn(), snapshot());
    await flush();
    controller.abort();
    window.dispatchEvent(new Event('online'));
    await vi.advanceTimersByTimeAsync(30_000);
    expect(fetchMock).toHaveBeenCalledOnce();
    sendChatRunStream(null, vi.fn(), error, vi.fn(), snapshot());
    await vi.advanceTimersByTimeAsync(30_000);
    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(error).toHaveBeenCalledWith(expect.objectContaining({ status: 403, unavailable: true }));
    expect(state.post).not.toHaveBeenCalled();
  });

  it('keeps the snapshot HTTP status distinct from the API code', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(sse('')));
    state.get.mockRejectedValueOnce({ response: { status: 410, data: { code: 403 } } });
    const error = vi.fn();
    sendChatRunStream(null, vi.fn(), error, vi.fn(), snapshot());
    await flush();
    expect(error).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ status: 410, code: 403, unavailable: true }));
  });

  it('retries only the snapshot after a temporary failure and stops on an API denial', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: false, status: 400 }));
    state.get.mockRejectedValueOnce({ response: { status: 503 }, message: 'HTTP 403' })
      .mockResolvedValueOnce({ code: 401, message: 'HTTP 503' });
    const error = vi.fn();
    sendChatRunStream(null, vi.fn(), error, vi.fn(), snapshot());
    await vi.advanceTimersByTimeAsync(30_000);
    expect(error).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ status: 401, code: 401, unavailable: true }));
    expect(state.get).toHaveBeenCalledTimes(2);
    expect(fetch).toHaveBeenCalledOnce();
    expect(state.post).not.toHaveBeenCalled();
  });

  it.each(['ops_incident_original', 'ordinary'])('rejects reassignment without a review receipt (%s)', async requested => {
    const run = snapshot({ sessionId: 'chat_1234567890abcdef', status: 'COMPLETED' });
    const receipt = { code: 200, data: { status: 'ASSOCIATED', sessionId: run.sessionId, runId: run.runId, run } };
    state.get.mockImplementation(async (url: string) => url === '/v1/auth/me' ? { code: 200, data: { id: 1 } } : receipt);
    state.post.mockResolvedValueOnce(receipt);
    const done = vi.fn(), error = vi.fn(), event = vi.fn();
    sendChatRunStream({ sessionId: requested, message: 'Status?' }, event, error, done);
    await flush();
    expect(state.post).toHaveBeenCalledOnce();
    expect(error).toHaveBeenCalledWith(expect.objectContaining({ outcome: 'unresolved' }));
    expect(event).not.toHaveBeenCalled();
    expect(JSON.parse(sessionStorage.getItem('easyshell-chat-submission')!)).toMatchObject({ requestedSessionId: requested });
  });

  it.each([false, true])('uses the same bound review receipt after a lost POST: %s', async lost => {
    const run = snapshot({ sessionId: 'opaque-destination', status: 'COMPLETED' });
    const reviewFork = { fromSessionId: 'opaque-origin', sessionId: run.sessionId, runId: run.runId };
    const receipt = { code: 200, data: { status: 'ASSOCIATED', sessionId: run.sessionId, runId: run.runId, reviewFork, run } };
    state.get.mockImplementation(async (url: string) => url === '/v1/auth/me' ? { code: 200, data: { id: 1 } } : receipt);
    if (lost) state.post.mockRejectedValueOnce(new Error('offline'));
    else state.post.mockResolvedValueOnce(receipt);
    const event = vi.fn(), error = vi.fn(), done = vi.fn(), admit = vi.fn();
    sendChatRunStream({ sessionId: reviewFork.fromSessionId, message: 'Status?' }, event, error, done, undefined, admit);
    await flush();
    expect(done).toHaveBeenCalledOnce();
    expect(error).not.toHaveBeenCalled();
    expect(event).toHaveBeenCalledWith({ type: 'SESSION', sessionId: run.sessionId });
    expect(admit).toHaveBeenCalledWith({ ...run, reviewFork });
    expect(await recoverChatSubmission()).toEqual({ ...run, reviewFork });
    expect(state.post).toHaveBeenCalledOnce();
    expect(state.get).toHaveBeenLastCalledWith('/v1/ai/chat/runs/submission',
      expect.objectContaining({ headers: state.post.mock.calls[0][2].headers }));
  });

  it.each(['fromSessionId', 'sessionId', 'runId'])('rejects a review receipt with a different %s', async field => {
    const run = snapshot({ sessionId: 'chat_1234567890abcdef', status: 'COMPLETED' });
    const requested = 'ops_incident_original';
    const reviewFork = { fromSessionId: requested, sessionId: run.sessionId, runId: run.runId, [field]: 'other' };
    const receipt = { code: 200, data: { status: 'ASSOCIATED', sessionId: run.sessionId, runId: run.runId, reviewFork, run } };
    state.get.mockImplementation(async (url: string) => url === '/v1/auth/me' ? { code: 200, data: { id: 1 } } : receipt);
    state.post.mockResolvedValueOnce(receipt);
    const event = vi.fn(), error = vi.fn(), admit = vi.fn();
    sendChatRunStream({ sessionId: requested, message: 'Status?' }, event, error, vi.fn(), undefined, admit);
    await flush();
    expect(error).toHaveBeenCalledWith(expect.objectContaining({ outcome: 'unresolved' }));
    expect(admit).not.toHaveBeenCalled();
    expect(event).not.toHaveBeenCalled();
    expect(state.post).toHaveBeenCalledOnce();
  });

  it.each([
    { requested: 'ops:15', returned: 'ops:16' },
    { requested: undefined, returned: 'ops:15~forged' },
    { requested: undefined, returned: 15 },
  ])('keeps a forged incident fork unresolved through recovery: $returned', async ({ requested, returned }) => {
    const run = snapshot({ sessionId: 'review', status: 'COMPLETED' });
    const fork = { fromSessionId: 'original', sessionId: run.sessionId, runId: run.runId, incidentRef: 'ops:15' };
    const result = { status: 'ASSOCIATED', sessionId: run.sessionId, runId: run.runId,
      run: { ...run, reviewFork: fork }, reviewFork: { ...fork, incidentRef: returned } };
    state.post.mockResolvedValueOnce({ code: 200, data: result });
    state.get.mockImplementation(async (url: string) => ({ code: 200, data: url === '/v1/auth/me' ? { id: 1 } : result }));
    const admit = vi.fn(), error = vi.fn(), event = vi.fn();
    sendChatRunStream({ sessionId: 'original', message: 'Status?', incidentRef: requested }, event, error, vi.fn(), undefined, admit);
    await flush();
    expect(error).toHaveBeenCalledWith(expect.objectContaining({ outcome: 'unresolved' }));
    expect(admit).not.toHaveBeenCalled();
    expect(event).not.toHaveBeenCalled();
    await expect(recoverChatSubmission()).rejects.toMatchObject({ outcome: 'unresolved' });
    state.get.mockResolvedValueOnce({ code: 200, data: { id: 1 } })
      .mockResolvedValueOnce({ code: 200, data: { ...result, reviewFork: fork } });
    expect(await recoverChatSubmission()).toEqual({ ...run, reviewFork: fork });
    expect(state.post).toHaveBeenCalledOnce();
  });

  it.each(['other-fork', 'gone', 'retired'])('keeps the committed review when a concurrent lookup returns %s', async stale => {
    const key = 'easyshell-chat-submission';
    const fromSessionId = 'source';
    const receipt = (sessionId: string, runId: string) => ({
      status: 'ASSOCIATED', sessionId, runId, reviewFork: { fromSessionId, sessionId, runId },
      run: snapshot({ sessionId, runId, status: 'COMPLETED' }),
    });
    const committed = receipt('destination', 'accepted');
    let finish!: (response: unknown) => void;
    state.post.mockReturnValueOnce(new Promise(resolve => { finish = resolve; }));
    const admit = vi.fn();
    sendChatRunStream({ sessionId: fromSessionId, message: 'Review' }, vi.fn(), vi.fn(), vi.fn(), undefined, admit);
    await flush();
    let release!: (response: unknown) => void;
    const pending = new Promise(resolve => { release = resolve; });
    state.get.mockImplementation(async (url: string) => url === '/v1/auth/me' ? { code: 200, data: { id: 1 } } : pending);
    const restore = vi.fn();
    const late = recoverChatSubmission(undefined, restore);
    await flush();
    finish({ code: 200, data: committed });
    await flush();
    expect(admit).toHaveBeenCalledWith({ ...committed.run, reviewFork: committed.reviewFork });
    const other = receipt('other-destination', 'other-run');
    release({ code: 200, data: stale === 'retired' ? { status: 'RETIRED' }
      : stale === 'gone' ? { ...other, sessionUnavailable: true, run: null } : other });
    await expect(late).rejects.toMatchObject({ outcome: 'unresolved' });
    expect(restore).not.toHaveBeenCalled();
    expect(JSON.parse(sessionStorage.getItem(key)!)).toMatchObject({ sessionId: 'destination', runId: 'accepted' });
    expect(state.post).toHaveBeenCalledOnce();
  });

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

  it('decodes split UTF-8, CRLF and CR lines, multiline data and comments without advancing on heartbeats', async () => {
    const bytes = new TextEncoder().encode(':heartbeat\r\n\r\nevent:heartbeat\r\ndata:{}\r\n\r\n'
      + 'id:99\r\nid:2\r\nretry:500\r\ndata:{"type":"CONTENT",\r\n:comment\r\ndata: "content":"✓"}\r\n\r\n'
      + 'id:3\rdata:{"type":"CONTENT","content":"C"}\r\r'
      + 'id:4\ndata:{"type":"CONTENT","content":"incomplete"}\n');
    const body = new ReadableStream({ start(controller) {
      for (const byte of bytes) controller.enqueue(Uint8Array.of(byte));
      controller.close();
    } });
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, body }));
    state.get.mockResolvedValue({ code: 200, data: snapshot({ status: 'COMPLETED', latestSequence: 3 }) });
    const event = vi.fn(), error = vi.fn(), done = vi.fn();
    sendChatRunStream(null, event, error, done, snapshot());
    await vi.advanceTimersByTimeAsync(0);
    expect(event.mock.calls.filter(([e]) => e.type === 'CONTENT').map(([e]) => e.content)).toEqual(['A', '✓', 'C']);
    expect(error).not.toHaveBeenCalled();
    expect(done).toHaveBeenCalledOnce();
    expect(body.locked).toBe(false);
  });

  it('keeps a quiet run alive on server heartbeats, then detaches a silent reader and resumes at the last id', async () => {
    let stream!: ReadableStreamDefaultController<Uint8Array>;
    const cancel = vi.fn(() => new Promise<void>(() => {}));
    const body = new ReadableStream<Uint8Array>({ start(controller) { stream = controller; }, cancel });
    const fetchMock = vi.fn().mockResolvedValueOnce({ ok: true, body })
      .mockResolvedValueOnce(sse('id:2\ndata:{"type":"CONTENT","content":"duplicate"}\n\nid:3\ndata:{"type":"CONTENT","content":"C"}\n\n'));
    vi.stubGlobal('fetch', fetchMock);
    state.get.mockResolvedValueOnce({ code: 200, data: snapshot({ latestSequence: 2 }) })
      .mockResolvedValueOnce({ code: 200, data: snapshot({ status: 'COMPLETED', latestSequence: 3 }) });
    const event = vi.fn(), error = vi.fn(), done = vi.fn(), reconnecting = vi.fn();
    const controller = sendChatRunStream(null, event, error, done, snapshot(), undefined, undefined, undefined, reconnecting);
    const encoder = new TextEncoder();
    stream.enqueue(encoder.encode('id:2\ndata:{"type":"CONTENT","content":"B"}\n\n'));
    for (let i = 0; i < 4; i++) {
      await vi.advanceTimersByTimeAsync(20_000);
      stream.enqueue(encoder.encode(':heartbeat\n\n'));
    }
    await vi.advanceTimersByTimeAsync(59_999);
    expect(state.get).not.toHaveBeenCalled();
    expect(cancel).not.toHaveBeenCalled();
    await vi.advanceTimersByTimeAsync(1);
    expect(cancel).toHaveBeenCalledOnce();
    expect(body.locked).toBe(false);
    expect(fetchMock.mock.calls[0][1].signal.aborted).toBe(true);
    expect(controller.signal.aborted).toBe(false);
    expect(reconnecting).toHaveBeenLastCalledWith(true);
    expect(state.get).toHaveBeenCalledOnce();
    window.dispatchEvent(new Event('online'));
    await vi.advanceTimersByTimeAsync(120_000);
    expect(fetchMock.mock.calls.map(([url]) => url)).toEqual([
      '/api/v1/ai/chat/runs/run/events?after=1', '/api/v1/ai/chat/runs/run/events?after=2',
    ]);
    expect(event.mock.calls.filter(([e]) => e.type === 'CONTENT').map(([e]) => e.content)).toEqual(['A', 'B', 'C']);
    expect(error).not.toHaveBeenCalled();
    expect(done).toHaveBeenCalledOnce();
    expect(state.post).not.toHaveBeenCalled();
  });

  it.each(['headers', 'read'])('fences late %s even when the transport ignores abort and cancel', async stage => {
    let finish!: (value: unknown) => void;
    const pending = new Promise(resolve => { finish = resolve; });
    const reader = { read: () => pending, cancel: vi.fn(() => pending), releaseLock: vi.fn() };
    const fetchMock = vi.fn().mockResolvedValueOnce(stage === 'headers' ? pending : { ok: true, body: { getReader: () => reader } });
    vi.stubGlobal('fetch', fetchMock);
    state.get.mockResolvedValue({ code: 200, data: snapshot({ status: 'COMPLETED' }) });
    const event = vi.fn(), error = vi.fn(), done = vi.fn(), reconnecting = vi.fn();
    sendChatRunStream(null, event, error, done, snapshot(), undefined, undefined, undefined, reconnecting);
    await vi.advanceTimersByTimeAsync(60_000);
    expect(fetchMock.mock.calls[0][1].signal.aborted).toBe(true);
    expect(reconnecting).toHaveBeenCalledExactlyOnceWith(true);
    expect(done).toHaveBeenCalledOnce();
    if (stage === 'read') {
      expect(reader.cancel).toHaveBeenCalledOnce();
      expect(reader.releaseLock).toHaveBeenCalledOnce();
    }
    const text = 'id:2\ndata:{"type":"CONTENT","content":"late"}\n\n';
    const response = sse(text);
    finish(stage === 'headers' ? response : { done: false, value: new TextEncoder().encode(text) });
    await vi.advanceTimersByTimeAsync(120_000);
    expect(event).not.toHaveBeenCalledWith(expect.objectContaining({ content: 'late' }));
    expect(error).not.toHaveBeenCalled();
    expect(fetchMock).toHaveBeenCalledOnce();
    expect(state.get).toHaveBeenCalledOnce();
    expect(state.post).not.toHaveBeenCalled();
  });

  it.each(['detach', 'epoch'])('cancels a pending read silently on %s and leaves no watchdog', async reason => {
    const cancel = vi.fn();
    const body = new ReadableStream({ cancel });
    const fetchMock = vi.fn().mockResolvedValue({ ok: true, body });
    vi.stubGlobal('fetch', fetchMock);
    const error = vi.fn(), done = vi.fn(), reconnecting = vi.fn();
    const controller = sendChatRunStream(null, vi.fn(), error, done, snapshot(), undefined, undefined, undefined, reconnecting);
    await flush();
    if (reason === 'detach') controller.abort();
    else { state.epoch++; for (const listener of [...state.listeners]) listener(); }
    await flush();
    expect(cancel).toHaveBeenCalledOnce();
    expect(body.locked).toBe(false);
    expect(fetchMock.mock.calls[0][1].signal.aborted).toBe(true);
    expect(vi.getTimerCount()).toBe(0);
    expect(reconnecting).not.toHaveBeenCalled();
    expect(done).not.toHaveBeenCalled();
    expect(error).not.toHaveBeenCalled();
    expect(state.get).not.toHaveBeenCalled();
    expect(state.post).not.toHaveBeenCalled();
  });

  it.each(['400', 'reset'])('settles a shorter durable INTERRUPTED tail on %s without another execution or reader', async reason => {
    const initial = { ...snapshot({ recoveryScope: 'PERSISTENT', latestSequence: 3, content: 'ABC' }), presentationEvents: [] };
    const interrupted = { ...snapshot({ recoveryScope: 'PERSISTENT', status: 'INTERRUPTED', finalized: true }), presentationEvents: [] };
    const cancel = vi.fn(() => new Promise<void>(() => {}));
    const body = new ReadableStream({ start(controller) {
      controller.enqueue(new TextEncoder().encode('event:reset\r\ndata:{"code":"EVENT_GAP","snapshotUrl":"/other"}\r\n\r\n'
        + 'id:4\ndata:{"type":"CONTENT","content":"invalid tail"}\n\n'));
    }, cancel });
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(reason === '400' ? { ok: false, status: 400 } : { ok: true, body }));
    state.post.mockResolvedValueOnce({ code: 200, data: { status: 'ASSOCIATED', sessionId: 'session', runId: 'run', run: initial } });
    state.get.mockImplementation(async (url: string) => ({ code: 200, data: url === '/v1/auth/me' ? { id: 1 } : interrupted }));
    const event = vi.fn(), error = vi.fn(), done = vi.fn(), run = vi.fn(), replace = vi.fn();
    sendChatRunStream({ message: 'hello' }, event, error, done, undefined, run, replace);
    await vi.advanceTimersByTimeAsync(120_000);
    expect(state.get.mock.calls.map(([url]) => url)).toEqual(['/v1/auth/me', '/v1/ai/chat/runs/run']);
    expect(run.mock.calls.map(([value]) => value)).toEqual([initial, interrupted]);
    expect(replace.mock.calls.map(([value]) => value.content)).toEqual(['ABC', 'A']);
    expect(event).toHaveBeenCalledExactlyOnceWith({ type: 'SESSION', sessionId: 'session' });
    expect(error).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ message: 'workspace.streamInterrupted' }));
    expect(done).not.toHaveBeenCalled();
    expect(fetch).toHaveBeenCalledOnce();
    expect(state.post).toHaveBeenCalledOnce();
    if (reason === 'reset') expect(cancel).toHaveBeenCalledOnce();
  });

  it.each([{ runId: 'other' }, { sessionId: 'other' }, { latestSequence: -1 }])(
    'rejects an invalid interruption after a cursor rejection: %o', async patch => {
      const initial = { ...snapshot({ latestSequence: 3 }), presentationEvents: [] };
      const invalid = snapshot({ status: 'INTERRUPTED', finalized: true, ...patch });
      state.get.mockResolvedValue({ code: 200, data: invalid });
      vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: false, status: 400 }));
      const error = vi.fn(), done = vi.fn(), run = vi.fn(), replace = vi.fn();
      sendChatRunStream(null, vi.fn(), error, done, initial, run, replace);
      await vi.advanceTimersByTimeAsync(120_000);
      expect(run).toHaveBeenCalledExactlyOnceWith(initial);
      expect(replace).toHaveBeenCalledExactlyOnceWith(initial);
      expect(error).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ message: 'Invalid run snapshot' }));
      expect(done).not.toHaveBeenCalled();
      expect(fetch).toHaveBeenCalledOnce();
      expect(state.get).toHaveBeenCalledOnce();
      expect(state.post).not.toHaveBeenCalled();
    },
  );

  it('retries only the status GET after a rejected cursor and discards a late interruption across accounts', async () => {
    let resolve!: (value: unknown) => void;
    state.get.mockRejectedValueOnce(new Error('offline')).mockReturnValueOnce(new Promise(done => { resolve = done; }));
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: false, status: 400 }));
    const initial = { ...snapshot({ latestSequence: 3 }), presentationEvents: [] };
    const error = vi.fn(), done = vi.fn(), run = vi.fn(), replace = vi.fn();
    sendChatRunStream(null, vi.fn(), error, done, initial, run, replace);
    await vi.advanceTimersByTimeAsync(1000);
    expect(state.get.mock.calls.map(([url]) => url)).toEqual(['/v1/ai/chat/runs/run', '/v1/ai/chat/runs/run']);
    state.epoch++;
    for (const listener of [...state.listeners]) listener();
    expect(state.get.mock.calls[1][1].signal.aborted).toBe(true);
    resolve({ code: 200, data: snapshot({ status: 'INTERRUPTED', finalized: true }) });
    await vi.advanceTimersByTimeAsync(120_000);
    expect(run).toHaveBeenCalledExactlyOnceWith(initial);
    expect(replace).toHaveBeenCalledExactlyOnceWith(initial);
    expect(error).not.toHaveBeenCalled();
    expect(done).not.toHaveBeenCalled();
    expect(fetch).toHaveBeenCalledOnce();
    expect(state.post).not.toHaveBeenCalled();
  });

  it('does not loop on a rejected cursor when the exact status read cannot repair it', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: false, status: 400 }));
    state.get.mockResolvedValue({ code: 200, data: snapshot() });
    const error = vi.fn(), done = vi.fn();
    sendChatRunStream(null, vi.fn(), error, done, snapshot());
    await vi.advanceTimersByTimeAsync(120_000);
    expect(fetch).toHaveBeenCalledOnce();
    expect(state.get).toHaveBeenCalledOnce();
    expect(state.post).not.toHaveBeenCalled();
    expect(error).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ message: 'HTTP 400' }));
    expect(done).not.toHaveBeenCalled();
  });

  it.each([
    { status: 'COMPLETED', finalized: true }, { status: 'RUNNING', finalized: false },
    { status: 'INTERRUPTED', finalized: false }, { status: 'INTERRUPTED' },
  ] as const)('does not rewind or settle on a shorter $status snapshot (finalized=$finalized)', async patch => {
    const initial = { ...snapshot({ latestSequence: 3, content: 'ABC' }), presentationEvents: [] };
    const stale = { ...snapshot(patch), presentationEvents: [] };
    const latest = { ...initial, status: 'COMPLETED', finalized: true, latestSequence: 4, content: 'ABCD' };
    state.get.mockResolvedValueOnce({ code: 200, data: stale }).mockResolvedValueOnce({ code: 200, data: latest });
    const fetchMock = vi.fn().mockResolvedValueOnce(sse('event:reset\ndata:{}\n\n'))
      .mockResolvedValueOnce(sse('id:4\ndata:{"type":"CONTENT","content":"D"}\n\n'));
    vi.stubGlobal('fetch', fetchMock);
    const error = vi.fn(), done = vi.fn(), run = vi.fn(), replace = vi.fn();
    sendChatRunStream(null, vi.fn(), error, done, initial, run, replace);
    await vi.advanceTimersByTimeAsync(5000);
    expect(fetchMock.mock.calls.map(([url]) => url)).toEqual(Array(2).fill('/api/v1/ai/chat/runs/run/events?after=3'));
    expect(run.mock.calls.map(([value]) => value)).toEqual([initial, latest]);
    expect(replace.mock.calls.map(([value]) => value.content)).toEqual(['ABC', 'ABCD']);
    expect(done).toHaveBeenCalledOnce();
    expect(error).not.toHaveBeenCalled();
    expect(state.post).not.toHaveBeenCalled();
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
    expect(error.mock.calls[0][0].outcome).toBe('unresolved');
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
    acknowledgeChatSubmission('session', 'run');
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
    const first = { message: 'private first intent', connectorId: 'manual:2', connectorQueryIds: ['nginx', '502'] };
    sendChatRunStream(first, vi.fn(), error, vi.fn());
    await flush();
    expect(error.mock.calls[0][0].outcome).toBe('unresolved');
    const stored = sessionStorage.getItem('easyshell-chat-submission')!;
    const key = JSON.parse(stored).key;
    expect(stored).not.toContain('private first intent');
    expect(stored).not.toMatch(/connector|manual:2|nginx/);
    state.get.mockImplementation((url: string) => Promise.resolve(url === '/v1/auth/me'
      ? { code: 200, data: { id: 1 } } : { code: 200, data: { status: 'UNKNOWN', retryable: false, run: null } }));
    sendChatRunStream({ message: 'changed intent' }, vi.fn(), error, vi.fn());
    await flush();
    await expect(recoverChatSubmission()).rejects.toMatchObject({ outcome: 'unresolved' });
    expect(state.post).toHaveBeenCalledOnce();
    expect(state.post.mock.calls[0][1]).toEqual(first);
    expect(state.post.mock.calls[0][2].headers['Idempotency-Key']).toBe(key);
    expect(state.get.mock.calls.filter(([url]) => url.endsWith('/runs/submission'))).toHaveLength(6);
    expect(JSON.parse(sessionStorage.getItem('easyshell-chat-submission')!).key).toBe(key);
  });

  it('keeps an existing-session key when a 404 and the transcript cannot prove non-admission', async () => {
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
    expect(error.mock.calls[0][0].outcome).toBe('unresolved');
    expect(sessionStorage.getItem('easyshell-chat-submission')).not.toBeNull();
    expect(state.get.mock.calls.some(([url]) => url.endsWith('/recovery'))).toBe(false);
    expect(state.post).toHaveBeenCalledOnce();
  });

  it('preserves pre-POST edits and prevents late file edits from touching a newer submission', async () => {
    const edits: import('./ai').SubmissionFileEdits = { removed: new Set() };
    const body = { message: 'one-time text', attachmentIds: ['reuse:first', 'second', 'third'] };
    state.post.mockRejectedValueOnce(new Error('offline'));
    sendChatRunStream(body, vi.fn(), vi.fn(), vi.fn(), undefined, undefined, undefined, undefined, undefined, edits);
    edits.removed.add('reuse:first');
    await flush();
    const marker = JSON.parse(sessionStorage.getItem('easyshell-chat-submission')!);
    expect(marker.attachmentIds).toEqual(['reuse:first', 'second', 'third']);
    expect(marker.removedAttachmentIds).toEqual(['reuse:first']);
    let release!: (value: unknown) => void;
    state.post.mockReturnValueOnce(new Promise(resolve => { release = resolve; }));
    const restore = vi.fn();
    const resolution = resolveChatSubmission(undefined, restore);
    await flush();
    edits.removed.add('second');
    edits.persist!();
    release({ code: 200, data: { status: 'ABANDONED' } });
    await expect(resolution).resolves.toBeNull();
    expect(restore).toHaveBeenCalledWith({ sessionId: undefined, attachmentIds: ['third'], retired: false });
    const next = JSON.stringify({ ...marker, key: crypto.randomUUID() });
    sessionStorage.setItem('easyshell-chat-submission', next);
    edits.removed.add('third');
    edits.persist!();
    expect(sessionStorage.getItem('easyshell-chat-submission')).toBe(next);
  });

  it('keeps an old marker on unavailable or UNKNOWN lookup until the server fences its key', async () => {
    const key = crypto.randomUUID();
    sessionStorage.setItem('easyshell-chat-submission-generation', 'generation');
    const pending = { key, accountId: '1', generation: 'generation', startedAt: Date.now() - 60_000 };
    sessionStorage.setItem('easyshell-chat-submission', JSON.stringify(pending));
    state.get.mockImplementation(async (path: string) => {
      if (path === '/v1/auth/me') return { code: 200, data: { id: 1 } };
      throw new Error('offline');
    });
    await expect(recoverChatSubmission()).rejects.toMatchObject({ outcome: 'unresolved' });
    expect(JSON.parse(sessionStorage.getItem('easyshell-chat-submission')!)).toEqual(pending);
    state.post.mockResolvedValueOnce({ code: 200, data: { status: 'UNKNOWN' } });
    await expect(resolveChatSubmission()).rejects.toMatchObject({ outcome: 'unresolved' });
    expect(JSON.parse(sessionStorage.getItem('easyshell-chat-submission')!)).toEqual(pending);
    state.post.mockResolvedValueOnce({ code: 200, data: { status: 'ABANDONED' } });
    await expect(resolveChatSubmission()).resolves.toBeNull();
    expect(state.post.mock.calls.map(([url, data, config]) => [url, data, config.headers['Idempotency-Key']])).toEqual([
      ['/v1/ai/chat/runs/submission/abandon', null, key], ['/v1/ai/chat/runs/submission/abandon', null, key],
    ]);
    expect(sessionStorage.getItem('easyshell-chat-submission')).toBeNull();
  });

  it('returns the original accepted run when checking an associated key, never posting a chat message', async () => {
    const run = snapshot({ status: 'COMPLETED' });
    sessionStorage.setItem('easyshell-chat-submission-generation', 'generation');
    sessionStorage.setItem('easyshell-chat-submission', JSON.stringify({ key: crypto.randomUUID(), accountId: '1', generation: 'generation' }));
    state.post.mockResolvedValueOnce({ code: 200, data: { status: 'ASSOCIATED', runId: run.runId, sessionId: run.sessionId, run } });
    await expect(resolveChatSubmission()).resolves.toEqual(run);
    const pending = JSON.parse(sessionStorage.getItem('easyshell-chat-submission')!);
    expect(pending).toMatchObject({ sessionId: 'session', runId: 'run' });
    expect(state.post).toHaveBeenCalledExactlyOnceWith('/v1/ai/chat/runs/submission/abandon', null, expect.any(Object));
  });

  it('only retires an expired unknown by explicit request with the original key', async () => {
    const key = crypto.randomUUID();
    sessionStorage.setItem('easyshell-chat-submission-generation', 'generation');
    const pending = { key, accountId: '1', generation: 'generation', attachmentIds: ['file-1'] };
    sessionStorage.setItem('easyshell-chat-submission', JSON.stringify(pending));
    state.get.mockImplementation(async (path: string) => path === '/v1/auth/me'
      ? { code: 200, data: { id: 1 } } : { code: 200, data: { status: 'UNKNOWN', canRetire: true } });
    await expect(recoverChatSubmission()).rejects.toMatchObject({ outcome: 'unresolved', canRetire: true });
    expect(state.post).not.toHaveBeenCalled();
    expect(JSON.parse(sessionStorage.getItem('easyshell-chat-submission')!)).toEqual(pending);

    state.post.mockResolvedValueOnce({ code: 200, data: { status: 'RETIRED' } });
    const restore = vi.fn();
    await expect(resolveChatSubmission(undefined, restore, true)).resolves.toBeNull();
    expect(restore).toHaveBeenCalledWith({ sessionId: undefined, attachmentIds: ['file-1'], retired: true });
    expect(state.post).toHaveBeenCalledExactlyOnceWith('/v1/ai/chat/runs/submission/retire', null,
      expect.objectContaining({ headers: { 'Idempotency-Key': key } }));
    expect(sessionStorage.getItem('easyshell-chat-submission')).toBeNull();

    state.post.mockResolvedValueOnce({ code: 400 });
    sendChatRunStream({ message: 'new deliberate send' }, vi.fn(), vi.fn(), vi.fn());
    await flush();
    expect(state.post.mock.calls[1][0]).toBe('/v1/ai/chat/runs');
    expect(state.post.mock.calls[1][2].headers['Idempotency-Key']).not.toBe(key);
  });

  it('settles only the exact pending marker for a deleted-session receipt', async () => {
    const key = crypto.randomUUID();
    const original = { key, accountId: '1', generation: 'generation', requestedSessionId: 'deleted', draftRevision: 'draft-revision' };
    sessionStorage.setItem('easyshell-chat-submission-generation', 'generation');
    sessionStorage.setItem('easyshell-chat-submission', JSON.stringify(original));
    const receipt = { status: 'ASSOCIATED', runId: 'run', sessionId: 'deleted', sessionUnavailable: true, run: null };
    const newer = { ...original, key: crypto.randomUUID(), requestedSessionId: 'other' };
    state.get.mockImplementation(async (path: string) => {
      if (path === '/v1/auth/me') return { code: 200, data: { id: 1 } };
      sessionStorage.setItem('easyshell-chat-submission', JSON.stringify(newer));
      return { code: 200, data: receipt };
    });
    const restore = vi.fn();
    await expect(recoverChatSubmission(undefined, restore)).rejects.toMatchObject({ outcome: 'unresolved' });
    expect(restore).not.toHaveBeenCalled();
    expect(JSON.parse(sessionStorage.getItem('easyshell-chat-submission')!)).toEqual(newer);

    sessionStorage.setItem('easyshell-chat-submission', JSON.stringify(original));
    state.get.mockImplementation(async (path: string) => path === '/v1/auth/me'
      ? { code: 200, data: { id: 1 } } : { code: 200, data: receipt });
    await expect(recoverChatSubmission(undefined, restore)).resolves.toBeNull();
    expect(restore).toHaveBeenCalledWith({ sessionId: 'deleted', attachmentIds: [], retired: false,
      unavailable: { draftRevision: 'draft-revision' } });
    expect(sessionStorage.getItem('easyshell-chat-submission')).toBeNull();
    expect(state.post).not.toHaveBeenCalled();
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
    acknowledgeChatSubmission('wrong-session', 'run');
    acknowledgeChatSubmission('session', 'wrong-run');
    expect(sessionStorage.getItem('easyshell-chat-submission')).not.toBeNull();
    acknowledgeChatSubmission('session', 'run');
    expect(sessionStorage.getItem('easyshell-chat-submission')).toBeNull();

    let resolve!: (value: unknown) => void;
    state.post.mockReturnValueOnce(new Promise(done => { resolve = done; }));
    sendChatRunStream({ sessionId: nextSession, message: 'second' }, vi.fn(), error, done);
    await flush();
    const pending = JSON.parse(sessionStorage.getItem('easyshell-chat-submission')!);
    expect(pending.key).not.toBe(firstKey);
    expect(pending).not.toHaveProperty('sessionId');
    acknowledgeChatSubmission('session', 'run');
    expect(JSON.parse(sessionStorage.getItem('easyshell-chat-submission')!).key).toBe(pending.key);
    resolve({ code: 200, data: { status: 'ASSOCIATED', retryable: false,
      runId: 'second-run', sessionId: nextSession, run: snapshot({ runId: 'second-run', sessionId: nextSession, status: 'COMPLETED' }) } });
    await flush();
    acknowledgeChatSubmission('session', 'run');
    expect(JSON.parse(sessionStorage.getItem('easyshell-chat-submission')!).key).toBe(pending.key);
    acknowledgeChatSubmission(nextSession, 'second-run');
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
