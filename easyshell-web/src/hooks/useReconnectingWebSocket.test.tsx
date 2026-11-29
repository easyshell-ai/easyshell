import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { useReconnectingWebSocket } from './useReconnectingWebSocket';

const mocks = vi.hoisted(() => ({ getWsTicket: vi.fn() }));

vi.mock('../api/wsTicket', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api/wsTicket')>();
  return { ...actual, getWsTicket: mocks.getWsTicket };
});

class FakeWebSocket {
  static readonly CONNECTING = 0;
  static readonly OPEN = 1;
  static readonly CLOSING = 2;
  static readonly CLOSED = 3;
  static instances: FakeWebSocket[] = [];

  readonly url: string;
  readyState = FakeWebSocket.CONNECTING;
  onopen: ((event: Event) => void) | null = null;
  onmessage: ((event: MessageEvent) => void) | null = null;
  onerror: ((event: Event) => void) | null = null;
  onclose: ((event: CloseEvent) => void) | null = null;
  send = vi.fn();
  close = vi.fn(() => {
    this.readyState = FakeWebSocket.CLOSED;
    this.onclose?.({} as CloseEvent);
  });

  constructor(url: string) {
    this.url = url;
    FakeWebSocket.instances.push(this);
  }

  open(): void {
    this.readyState = FakeWebSocket.OPEN;
    this.onopen?.({} as Event);
  }

  serverClose(): void {
    this.readyState = FakeWebSocket.CLOSED;
    this.onclose?.({} as CloseEvent);
  }
}

function setHidden(hidden: boolean): void {
  Object.defineProperty(document, 'hidden', { configurable: true, get: () => hidden });
}

async function flush(): Promise<void> {
  await act(async () => { await Promise.resolve(); await Promise.resolve(); });
}

beforeEach(() => {
  vi.useFakeTimers();
  setHidden(false);
  FakeWebSocket.instances = [];
  vi.stubGlobal('WebSocket', FakeWebSocket);
  mocks.getWsTicket.mockReset().mockResolvedValue({ code: 200, data: { ticket: 'ticket-1' } });
});

afterEach(() => {
  cleanup();
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

describe('useReconnectingWebSocket', () => {
  it('requests a fresh one-time ticket before every connect and never puts a token in the URL', async () => {
    mocks.getWsTicket
      .mockResolvedValueOnce({ code: 200, data: { ticket: 'first ticket' } })
      .mockResolvedValueOnce({ code: 200, data: { ticket: 'second-ticket' } });
    const urls: string[] = [];
    const { result } = renderHook(() => useReconnectingWebSocket(
      (ticket) => { const url = `ws://example/ws?ticket=${encodeURIComponent(ticket)}`; urls.push(url); return url; },
      { connectKey: 'task-1' },
    ));

    await flush();
    expect(mocks.getWsTicket).toHaveBeenCalledTimes(1);
    expect(FakeWebSocket.instances).toHaveLength(1);
    expect(urls[0]).toBe('ws://example/ws?ticket=first%20ticket');
    expect(FakeWebSocket.instances[0].url).not.toContain('token=');

    act(() => FakeWebSocket.instances[0].open());
    expect(result.current.status).toBe('connected');

    act(() => FakeWebSocket.instances[0].serverClose());
    expect(result.current.status).toBe('reconnecting');
    await act(async () => { await vi.advanceTimersByTimeAsync(1000); });
    await flush();

    expect(mocks.getWsTicket).toHaveBeenCalledTimes(2);
    expect(FakeWebSocket.instances).toHaveLength(2);
    expect(FakeWebSocket.instances[1].url).toBe('ws://example/ws?ticket=second-ticket');
  });

  it('backs off 1/2/4/8/16 seconds and stops after the retry budget', async () => {
    mocks.getWsTicket.mockRejectedValue(new Error('ticket endpoint down'));
    const { result } = renderHook(() => useReconnectingWebSocket(
      (ticket) => `ws://example/ws?ticket=${ticket}`,
      { connectKey: 'task-1', maxRetries: 5 },
    ));

    await flush();
    expect(mocks.getWsTicket).toHaveBeenCalledTimes(1);

    const expectedDelays = [1000, 2000, 4000, 8000, 16000];
    for (const [index, delay] of expectedDelays.entries()) {
      await act(async () => { await vi.advanceTimersByTimeAsync(delay - 1); });
      expect(mocks.getWsTicket).toHaveBeenCalledTimes(index + 1);
      await act(async () => { await vi.advanceTimersByTimeAsync(1); });
      await flush();
      expect(mocks.getWsTicket).toHaveBeenCalledTimes(index + 2);
    }

    expect(result.current.status).toBe('disconnected');
    await act(async () => { await vi.advanceTimersByTimeAsync(60000); });
    await flush();
    expect(mocks.getWsTicket).toHaveBeenCalledTimes(6);
    expect(FakeWebSocket.instances).toHaveLength(0);
  });

  it('pauses reconnection while the document is hidden and resumes immediately when visible', async () => {
    const { result } = renderHook(() => useReconnectingWebSocket(
      (ticket) => `ws://example/ws?ticket=${ticket}`,
      { connectKey: 'task-1' },
    ));
    await flush();
    act(() => FakeWebSocket.instances[0].open());
    expect(result.current.status).toBe('connected');

    setHidden(true);
    act(() => document.dispatchEvent(new Event('visibilitychange')));
    act(() => FakeWebSocket.instances[0].serverClose());
    await act(async () => { await vi.advanceTimersByTimeAsync(60000); });
    await flush();
    expect(mocks.getWsTicket).toHaveBeenCalledTimes(1);
    expect(FakeWebSocket.instances).toHaveLength(1);

    setHidden(false);
    act(() => document.dispatchEvent(new Event('visibilitychange')));
    await flush();
    expect(mocks.getWsTicket).toHaveBeenCalledTimes(2);
    expect(FakeWebSocket.instances).toHaveLength(2);
  });

  it('does not connect a newly mounted socket until the tab becomes visible', async () => {
    setHidden(true);
    renderHook(() => useReconnectingWebSocket(
      (ticket) => `ws://example/ws?ticket=${ticket}`,
      { connectKey: 'task-1' },
    ));
    await flush();
    expect(mocks.getWsTicket).not.toHaveBeenCalled();

    setHidden(false);
    act(() => document.dispatchEvent(new Event('visibilitychange')));
    await flush();
    expect(mocks.getWsTicket).toHaveBeenCalledTimes(1);
    expect(FakeWebSocket.instances).toHaveLength(1);
  });

  it('retries on a missing ticket and treats a non-200 ticket response as a failure', async () => {
    mocks.getWsTicket
      .mockResolvedValueOnce({ code: 401, data: null })
      .mockResolvedValueOnce({ code: 200, data: '' })
      .mockResolvedValueOnce({ code: 200, data: { ticket: 'recovered' } });
    const { result } = renderHook(() => useReconnectingWebSocket(
      (ticket) => `ws://example/ws?ticket=${ticket}`,
      { connectKey: 'task-1' },
    ));

    await flush();
    expect(result.current.status).toBe('reconnecting');
    await act(async () => { await vi.advanceTimersByTimeAsync(1000); });
    await flush();
    expect(mocks.getWsTicket).toHaveBeenCalledTimes(2);
    await act(async () => { await vi.advanceTimersByTimeAsync(2000); });
    await flush();
    expect(mocks.getWsTicket).toHaveBeenCalledTimes(3);
    expect(FakeWebSocket.instances).toHaveLength(1);
    expect(FakeWebSocket.instances[0].url).toBe('ws://example/ws?ticket=recovered');
  });
});
