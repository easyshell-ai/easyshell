import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { t } from 'i18next';
import { scheduleChatPresentation } from './chatPresentationScheduler';
import { createChatStream } from './chatStream';

describe('chat presentation scheduling', () => {
  let frames: Map<number, FrameRequestCallback>;
  let hidden: boolean;

  beforeEach(() => {
    vi.useFakeTimers();
    let id = 0;
    frames = new Map();
    hidden = false;
    vi.spyOn(document, 'hidden', 'get').mockImplementation(() => hidden);
    vi.stubGlobal('requestAnimationFrame', (callback: FrameRequestCallback) => {
      frames.set(++id, callback);
      return id;
    });
    vi.stubGlobal('cancelAnimationFrame', (frame: number) => { frames.delete(frame); });
  });

  afterEach(() => {
    vi.runOnlyPendingTimers();
    vi.useRealTimers();
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  function setHidden(value: boolean) {
    hidden = value;
    document.dispatchEvent(new Event('visibilitychange'));
  }

  it('publishes one stream update per frame without losing controls behind later tokens', () => {
    const stream = createChatStream('session', [], t);
    const publish = vi.fn((controls: boolean) => [controls, stream.content, stream.stepIndex]);
    stream.subscribe(publish);
    stream.event({ type: 'CONTENT', content: 'a' });
    stream.event({ type: 'STEP_START', stepIndex: 3 });
    stream.event({ type: 'CONTENT', content: 'b' });
    expect(frames.size).toBe(1);
    expect(publish).not.toHaveBeenCalled();
    frames.get(1)!(16);
    expect(publish).toHaveLastReturnedWith([true, 'ab', 3]);
    stream.event({ type: 'CONTENT', content: 'c' });
    frames.get(2)!(32);
    expect(publish).toHaveLastReturnedWith([false, 'abc', 3]);
    expect(publish).toHaveBeenCalledTimes(2);
  });

  it.each(['complete', 'interrupted', 'stopped'] as const)('publishes %s immediately and retires a hidden frame', ending => {
    const stream = createChatStream('session', [], t);
    const publish = vi.fn(() => stream.result);
    stream.subscribe(publish);
    stream.event({ type: 'CONTENT', content: 'partial' });
    const stale = frames.get(1)!;
    setHidden(true);
    stream.event({ type: 'CONTENT', content: ' answer' });
    expect(publish).not.toHaveBeenCalled();
    const result = stream.finish(ending);
    expect(publish).toHaveReturnedWith(result);
    expect(result.terminalReply?.message?.content).toContain('partial answer');
    setHidden(false);
    stale(16);
    vi.advanceTimersByTime(500);
    expect(frames.size).toBe(0);
    expect(publish).toHaveBeenCalledOnce();
  });

  it('flushes on the first frame, without firing again at the timer deadline', () => {
    const flush = vi.fn();
    scheduleChatPresentation(flush);
    expect(flush).not.toHaveBeenCalled();
    expect(frames.size).toBe(1);
    frames.get(1)!(16);
    vi.advanceTimersByTime(500);
    expect(flush).toHaveBeenCalledOnce();
  });

  it('falls back to the timer when the tab becomes hidden with a frame queued', () => {
    const flush = vi.fn();
    scheduleChatPresentation(flush);
    setHidden(true);
    expect(frames.size).toBe(0);
    vi.advanceTimersByTime(249);
    expect(flush).not.toHaveBeenCalled();
    vi.advanceTimersByTime(1);
    expect(flush).toHaveBeenCalledOnce();
    setHidden(false);
    expect(frames.size).toBe(0);
  });

  it('uses the next frame on visibility return rather than waiting for a hidden timer', () => {
    setHidden(true);
    const flush = vi.fn();
    scheduleChatPresentation(flush);
    expect(frames.size).toBe(0);
    setHidden(false);
    frames.get(1)!(16);
    expect(flush).toHaveBeenCalledOnce();
  });

  it('cancels a superseded tick even if an old callback is delivered later', () => {
    const flush = vi.fn();
    const cancel = scheduleChatPresentation(flush);
    const oldFrame = frames.get(1)!;
    cancel();
    oldFrame(16);
    setHidden(false);
    vi.advanceTimersByTime(500);
    expect(frames.size).toBe(0);
    expect(flush).not.toHaveBeenCalled();
  });
});
