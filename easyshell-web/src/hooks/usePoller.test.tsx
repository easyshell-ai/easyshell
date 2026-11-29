import { act, cleanup, renderHook } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { usePoller } from './usePolling';

function setHidden(hidden: boolean): void {
  Object.defineProperty(document, 'hidden', { configurable: true, get: () => hidden });
}

afterEach(() => {
  cleanup();
  vi.useRealTimers();
  setHidden(false);
});

describe('usePoller', () => {
  it('polls on the configured interval and pauses in a hidden tab', async () => {
    vi.useFakeTimers();
    setHidden(false);
    const callback = vi.fn();
    renderHook(() => usePoller(callback, { interval: 5000 }));

    await act(async () => { await vi.advanceTimersByTimeAsync(4999); });
    expect(callback).not.toHaveBeenCalled();
    await act(async () => { await vi.advanceTimersByTimeAsync(1); });
    expect(callback).toHaveBeenCalledTimes(1);

    setHidden(true);
    await act(async () => { await vi.advanceTimersByTimeAsync(20000); });
    expect(callback).toHaveBeenCalledTimes(1);

    setHidden(false);
    act(() => document.dispatchEvent(new Event('visibilitychange')));
    expect(callback).toHaveBeenCalledTimes(2);
  });

  it('stops when disabled and never overlaps slow callbacks', async () => {
    vi.useFakeTimers();
    let resolve: (() => void) | null = null;
    const callback = vi.fn(() => new Promise<void>((done) => { resolve = done; }));
    const { rerender } = renderHook(
      ({ enabled }) => usePoller(callback, { interval: 5000, enabled }),
      { initialProps: { enabled: true } },
    );

    await act(async () => { await vi.advanceTimersByTimeAsync(15000); });
    expect(callback).toHaveBeenCalledTimes(1);

    await act(async () => { resolve?.(); });
    await act(async () => { await vi.advanceTimersByTimeAsync(5000); });
    expect(callback).toHaveBeenCalledTimes(2);

    rerender({ enabled: false });
    await act(async () => { resolve?.(); });
    await act(async () => { await vi.advanceTimersByTimeAsync(20000); });
    expect(callback).toHaveBeenCalledTimes(2);
  });
});
