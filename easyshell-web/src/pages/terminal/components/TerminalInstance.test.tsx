import { createRef } from 'react';
import { act, cleanup, render } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import TerminalInstance, { type TerminalInstanceRef } from './TerminalInstance';

const mocks = vi.hoisted(() => ({
  ticket: vi.fn(), open: vi.fn(), dispose: vi.fn(), disposeInput: vi.fn(), disposeResize: vi.fn(),
  paste: vi.fn(), fit: vi.fn(), disconnect: vi.fn(),
}));

vi.mock('../../../api/wsTicket', () => ({ getWsTicket: mocks.ticket, readWsTicket: () => 'ticket' }));
vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('@xterm/xterm', () => ({
  Terminal: class {
    open = mocks.open;
    dispose = mocks.dispose;
    paste = mocks.paste;
    cols = 80;
    rows = 24;
    loadAddon() {}
    writeln() {}
    focus() {}
    onData() { return { dispose: mocks.disposeInput }; }
    onResize() { return { dispose: mocks.disposeResize }; }
  },
}));
vi.mock('@xterm/addon-fit', () => ({ FitAddon: class { fit = mocks.fit; } }));
vi.mock('@xterm/addon-search', () => ({ SearchAddon: class {} }));
vi.mock('@xterm/addon-web-links', () => ({ WebLinksAddon: class {} }));

class Socket {
  static OPEN = 1;
  static instances: Socket[] = [];
  readyState = Socket.OPEN;
  send = vi.fn();
  close = vi.fn();
  onmessage: ((event: MessageEvent) => void) | null = null;
  onclose: (() => void) | null = null;
  constructor() { Socket.instances.push(this); }
  ready() { this.onmessage?.(new MessageEvent('message', { data: JSON.stringify({ type: 'terminal_ready' }) })); }
}

beforeEach(() => {
  vi.useFakeTimers();
  vi.spyOn(document, 'hidden', 'get').mockReturnValue(false);
  vi.stubGlobal('WebSocket', Socket);
  vi.stubGlobal('ResizeObserver', class { observe() {} disconnect = mocks.disconnect; });
  Socket.instances = [];
});

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.clearAllMocks();
  vi.unstubAllGlobals();
  vi.useRealTimers();
});

describe('terminal session ownership', () => {
  it('retains the PTY across callback and focus changes, and stays disconnected after visibility changes', async () => {
    const ref = createRef<TerminalInstanceRef>();
    const props = { agentId: 'host', tabId: 'tab', initialDraft: 'draft', ref };
    const view = render(<TerminalInstance {...props} isActive onStatusChange={vi.fn()} />);
    await act(async () => {});
    const listener = vi.fn();
    view.rerender(<TerminalInstance {...props} isActive={false} onStatusChange={listener} />);
    const socket = Socket.instances[0];
    expect(ref.current?.searchAddon).toBeTruthy();
    act(() => socket.ready());
    expect(listener).toHaveBeenCalledWith('tab', 'connected');
    act(() => { vi.advanceTimersByTime(200); });
    expect(mocks.paste).toHaveBeenCalledExactlyOnceWith('draft');
    act(() => { socket.onclose?.(); });
    expect(listener).toHaveBeenLastCalledWith('tab', 'disconnected');
    await act(async () => {
      document.dispatchEvent(new Event('visibilitychange'));
      await vi.advanceTimersByTimeAsync(20000);
    });
    expect(mocks.open).toHaveBeenCalledTimes(1);
    expect(mocks.ticket).toHaveBeenCalledTimes(1);
    expect(Socket.instances).toHaveLength(1);
  });

  it.each([{ agentId: 'Host', tabId: 'tab' }, { agentId: 'host', tabId: 'new' }])(
    'disposes pending work before switching to $agentId/$tabId', async identity => {
      const props = { isActive: true, onStatusChange: vi.fn(), initialDraft: 'draft' };
      const view = render(<TerminalInstance {...props} agentId="host" tabId="tab" />);
      await act(async () => {});
      const old = Socket.instances[0];
      act(() => old.ready());
      view.rerender(<TerminalInstance {...props} {...identity} />);
      await act(async () => { await vi.advanceTimersByTimeAsync(500); });
      expect(old.close).toHaveBeenCalledTimes(1);
      expect(old.send).not.toHaveBeenCalled();
      expect(Socket.instances[1].send).not.toHaveBeenCalled();
      act(() => Socket.instances[1].ready());
      view.unmount();
      const fits = mocks.fit.mock.calls.length;
      vi.advanceTimersByTime(500);
      expect(mocks.fit).toHaveBeenCalledTimes(fits);
      expect(mocks.paste).not.toHaveBeenCalled();
      for (const dispose of [mocks.disposeInput, mocks.disposeResize, mocks.dispose, mocks.disconnect]) {
        expect(dispose).toHaveBeenCalledTimes(2);
      }
    },
  );
});
