import { act, fireEvent, render } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import { useChatScroll } from './useChatScroll';

let resize: () => void;
let callbacks: Map<number, FrameRequestCallback>;
let nextFrame: number;

beforeEach(() => {
  callbacks = new Map();
  nextFrame = 0;
  vi.stubGlobal('requestAnimationFrame', (callback: FrameRequestCallback) => {
    callbacks.set(++nextFrame, callback);
    return nextFrame;
  });
  vi.stubGlobal('cancelAnimationFrame', (id: number) => { callbacks.delete(id); });
  vi.stubGlobal('ResizeObserver', class {
    constructor(callback: () => void) { resize = callback; }
    observe() {}
    disconnect() {}
  });
});

afterEach(() => vi.unstubAllGlobals());

function drainFrame() {
  act(() => {
    const current = [...callbacks.values()];
    callbacks.clear();
    for (const callback of current) callback(0);
  });
}

function Transcript({ view, assignedRun }: { view: number; assignedRun?: string }) {
  const { viewportRef, columnRef, detached, onWheel, onScroll } = useChatScroll(view);
  return <div ref={viewportRef} data-follow={String(!detached)} onWheel={onWheel} onScroll={onScroll}>
    <div ref={columnRef}>{assignedRun}</div>
  </div>;
}

function setRange(node: HTMLElement, end: number) {
  Object.defineProperties(node, { clientHeight: { configurable: true, value: 100 }, scrollHeight: { configurable: true, value: 100 + end } });
}

it('lets upward intent win over a queued growth frame without resetting on draft association', () => {
  const { container, rerender } = render(<Transcript view={1} />);
  const viewport = container.firstElementChild as HTMLElement;
  setRange(viewport, 500);
  drainFrame();
  expect(viewport.scrollTop).toBe(500);
  setRange(viewport, 700);
  act(resize);
  expect(callbacks.size).toBe(1);
  fireEvent.wheel(viewport, { deltaY: -20 });
  drainFrame();
  expect(viewport.scrollTop).toBe(500);
  rerender(<Transcript view={1} assignedRun="server-run" />);
  expect(viewport.dataset.follow).toBe('false');
});

it('follows a growing tail after a small layout shift but respects cumulative upward movement', () => {
  const { container } = render(<Transcript view={1} />);
  const viewport = container.firstElementChild as HTMLElement;
  setRange(viewport, 500);
  drainFrame();
  setRange(viewport, 700);
  viewport.scrollTop = 498;
  fireEvent.scroll(viewport);
  act(resize);
  drainFrame();
  expect(viewport.scrollTop).toBe(700);
  for (const top of [699, 698, 697, 696, 695]) {
    viewport.scrollTop = top;
    fireEvent.scroll(viewport);
  }
  expect(viewport.dataset.follow).toBe('false');
});

it.each(['scroll', 'resize'])('rejoins the pre-growth tail after paging when %s arrives first', first => {
  const { container } = render(<Transcript view={1} />);
  const viewport = container.firstElementChild as HTMLElement;
  setRange(viewport, 500);
  drainFrame();
  viewport.scrollTop = 0;
  fireEvent.scroll(viewport);
  setRange(viewport, 1100);
  viewport.scrollTop = 600;
  act(resize);
  fireEvent.scroll(viewport);
  expect(viewport.dataset.follow).toBe('false');

  // The composer takes space before the browser delivers the return scroll.
  viewport.scrollTop = 1100;
  Object.defineProperty(viewport, 'clientHeight', { configurable: true, value: 60 });
  if (first === 'resize') act(resize);
  fireEvent.scroll(viewport);
  if (first === 'scroll') act(resize);
  drainFrame();
  expect(viewport.scrollTop).toBe(1140);
  expect(viewport.dataset.follow).toBe('true');
  setRange(viewport, 2000);
  act(resize);
  drainFrame();
  expect(viewport.scrollTop).toBe(2000);
});

it('keeps following when a transient clamp and reply growth share a scroll event', () => {
  const { container } = render(<Transcript view={1} />);
  const viewport = container.firstElementChild as HTMLElement;
  setRange(viewport, 500);
  drainFrame();
  // Removing a pending row clamps the native scroller before the reply replaces it.
  setRange(viewport, 460);
  viewport.scrollTop = 460;
  setRange(viewport, 700);
  fireEvent.scroll(viewport);
  act(resize);
  drainFrame();
  expect(viewport.scrollTop).toBe(700);
  expect(viewport.dataset.follow).toBe('true');
  viewport.scrollTop = 600;
  fireEvent.scroll(viewport);
  expect(viewport.dataset.follow).toBe('false');
});

it('cancels the old follow frame on view change and observes the new range', () => {
  const { container, rerender } = render(<Transcript view={1} />);
  const viewport = container.firstElementChild as HTMLElement;
  const oldFrame = nextFrame;
  rerender(<Transcript view={2} />);
  expect(callbacks.has(oldFrame)).toBe(false);
  expect(callbacks.size).toBe(1);
  setRange(viewport, 120);
  drainFrame();
  expect(viewport.scrollTop).toBe(120);
});

it('rejoins when resize removes overflow even without a scroll event', () => {
  const { container } = render(<Transcript view={1} />);
  const viewport = container.firstElementChild as HTMLElement;
  setRange(viewport, 500);
  drainFrame();
  fireEvent.wheel(viewport, { deltaY: -20 });
  viewport.scrollTop = 0;
  setRange(viewport, 0);
  act(resize);
  expect(viewport.dataset.follow).toBe('true');
  setRange(viewport, 140);
  drainFrame();
  expect(viewport.scrollTop).toBe(140);
});
