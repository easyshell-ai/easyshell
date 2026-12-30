import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { generateScript } from './script';

const session = vi.hoisted(() => ({ epoch: 0, clear: vi.fn(), listeners: new Set<() => void>() }));
vi.mock('./request', () => ({
  default: {},
  getToken: () => null,
  getSessionEpoch: () => session.epoch,
  clearSession: session.clear,
  subscribeSessionEpoch: (listener: () => void) => {
    session.listeners.add(listener);
    return () => { session.listeners.delete(listener); };
  },
}));
vi.mock('../i18n', () => ({ default: { language: 'en-US' } }));

const scriptDone = { type: 'DONE', result: { name: 'name', description: 'description', content: 'body', summary: '' } };
const headers = new Headers({ 'Content-Type': 'text/event-stream' });
const start = (event: Parameters<typeof generateScript>[1]) =>
  generateScript({ prompt: '', os: '', scriptType: '', language: '' }, event);

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>(res => { resolve = res; });
  return { promise, resolve };
}

const flush = async () => { for (let i = 0; i < 10; i++) await Promise.resolve(); };

beforeEach(() => {
  session.epoch = 0;
  session.clear.mockReset();
  session.listeners.clear();
  vi.stubGlobal('window', { location: { href: '/' } });
});
afterEach(() => { vi.useRealTimers(); vi.unstubAllGlobals(); });

describe('script stream session isolation', () => {
  it('aborts a request still waiting for response headers', async () => {
    vi.useFakeTimers();
    const response = deferred<Response>();
    const fetchMock = vi.fn<(_input: RequestInfo | URL, _init?: RequestInit) => Promise<Response>>()
      .mockReturnValue(response.promise);
    vi.stubGlobal('fetch', fetchMock);
    const event = vi.fn();
    const controller = start(event);
    session.epoch++;
    for (const listener of [...session.listeners]) listener();
    expect(fetchMock.mock.calls[0]?.[1]?.signal?.aborted).toBe(true);
    expect(controller.signal.aborted).toBe(false);
    expect(session.listeners.size).toBe(0);
    expect(vi.getTimerCount()).toBe(0);
    response.resolve({ ok: false, status: 401 } as Response);
    await flush();
    expect(session.clear).not.toHaveBeenCalled();
    expect(event).not.toHaveBeenCalled();
  });

  it('actively cancels an idle reader on session change and cleans up', async () => {
    const pending = deferred<ReadableStreamReadResult<Uint8Array>>();
    const cancel = vi.fn(() => { pending.resolve({ done: true, value: undefined }); return Promise.resolve(); });
    const fetchMock = vi.fn().mockResolvedValue({ ok: true, headers, body: { getReader: () => ({ read: () => pending.promise, cancel }) } });
    vi.stubGlobal('fetch', fetchMock);
    const event = vi.fn();
    const controller = start(event);
    await flush();
    session.epoch++;
    for (const listener of [...session.listeners]) listener();
    await flush();
    expect(fetchMock.mock.calls[0][1].signal.aborted).toBe(true);
    expect(controller.signal.aborted).toBe(false);
    expect(cancel).toHaveBeenCalledOnce();
    expect(session.listeners.size).toBe(0);
    expect(event).not.toHaveBeenCalled();
  });

  it('cleans up subscriptions on completion and external abort', async () => {
    const cancel = vi.fn().mockResolvedValue(undefined);
    const pending = deferred<ReadableStreamReadResult<Uint8Array>>();
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, headers, body: { getReader: () => ({ read: () => pending.promise, cancel }) } }));
    const controller = start(vi.fn());
    await flush();
    controller.abort();
    expect(controller.signal.aborted).toBe(true);
    expect(cancel).toHaveBeenCalledOnce();
    expect(session.listeners.size).toBe(0);
  });
  it('ignores a stale 401 without clearing or redirecting the new session', async () => {
    const response = deferred<Response>();
    vi.stubGlobal('fetch', vi.fn(() => response.promise));
    const event = vi.fn();
    start(event);
    session.epoch++;
    response.resolve({ ok: false, status: 401 } as Response);
    await flush();
    expect(session.clear).not.toHaveBeenCalled();
    expect(window.location.href).toBe('/');
    expect(event).not.toHaveBeenCalled();
  });

  it('preserves current-session 401 handling', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: false, status: 401 }));
    start(vi.fn());
    await flush();
    expect(session.clear).toHaveBeenCalledOnce();
    expect(window.location.href).toBe('/login');
  });

  it('drops late stream events and completion after a session change', async () => {
    const read = deferred<ReadableStreamReadResult<Uint8Array>>();
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, headers, body: { getReader: () => ({ read: () => read.promise, cancel: async () => {} }) } }));
    const event = vi.fn();
    start(event);
    await flush();
    session.epoch++;
    read.resolve({ done: false, value: new TextEncoder().encode('data: {"type":"DONE"}\n') });
    await flush();
    expect(event).not.toHaveBeenCalled();
  });

  it('delivers current-session terminal events', async () => {
    const read = vi.fn().mockResolvedValueOnce({ done: false, value: new TextEncoder().encode(`data: ${JSON.stringify(scriptDone)}\n\n`) })
      .mockResolvedValue({ done: true });
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true, headers, body: { getReader: () => ({ read, cancel: async () => {} }) } }));
    const event = vi.fn();
    start(event);
    await flush();
    expect(event).toHaveBeenCalledExactlyOnceWith(scriptDone);
    expect(session.listeners.size).toBe(0);
  });
});
