import { useCallback, useLayoutEffect, useRef, useState } from 'react';
import type { KeyboardEvent, TouchEvent, UIEvent, WheelEvent } from 'react';

const EDGE = 2;
const endOf = (viewport: HTMLDivElement) => Math.max(0, viewport.scrollHeight - viewport.clientHeight);

function nestedCanScroll(target: EventTarget, viewport: HTMLElement, direction: number) {
  for (let node = target instanceof Element ? target : null; node && node !== viewport; node = node.parentElement) {
    if (node.scrollHeight - node.clientHeight <= EDGE || !/^(auto|scroll)$/.test(getComputedStyle(node).overflowY)) continue;
    if (direction < 0 ? node.scrollTop > EDGE : node.scrollHeight - node.clientHeight - node.scrollTop > EDGE) return true;
  }
  return false;
}

export function useChatScroll(view: number | string) {
  const viewportRef = useRef<HTMLDivElement>(null);
  const columnRef = useRef<HTMLDivElement>(null);
  const detachedRef = useRef(false);
  const lastTop = useRef(0);
  const lastEnd = useRef(0);
  const touchY = useRef<number | null>(null);
  const frame = useRef<number | null>(null);
  const [detached, setDetached] = useState(false);

  const changeMode = useCallback((next: boolean) => {
    if (detachedRef.current === next) return;
    // An upward gesture can precede the scroll event for a move to the tail.
    // Only motion after the gesture can resume following.
    if (next && viewportRef.current) lastTop.current = viewportRef.current.scrollTop;
    detachedRef.current = next;
    setDetached(next);
  }, []);

  const follow = useCallback(() => {
    if (detachedRef.current || frame.current != null) return;
    frame.current = requestAnimationFrame(() => {
      frame.current = null;
      const viewport = viewportRef.current;
      if (!viewport || detachedRef.current) return;
      const end = endOf(viewport);
      if (Math.abs(viewport.scrollTop - end) > EDGE) viewport.scrollTop = end;
      // Record our own write before the browser dispatches the scroll event.
      lastTop.current = viewport.scrollTop;
      lastEnd.current = end;
    });
  }, []);

  const reconcile = useCallback((viewport: HTMLDivElement) => {
    const top = viewport.scrollTop;
    const end = endOf(viewport);
    const previous = lastTop.current;
    const oldEnd = lastEnd.current;
    lastEnd.current = end;

    // The composer or reply can grow between reaching the tail and delivery
    // of the scroll event. A prepend correction also moves down, so require
    // a landing at the actual edge, not just movement past the old end.
    const reachedTail = top > previous && (end - top <= EDGE || Math.abs(oldEnd - top) <= EDGE);
    if (end <= EDGE || reachedTail) {
      changeMode(false);
      if (end - top > EDGE) follow();
    }
    else if (!detachedRef.current && top < previous && end - top > EDGE) {
      // Replacing a pending row can clamp the scroller and grow the range
      // again before delivery. Wheel, key and touch already detach on input.
      const tailReflow = oldEnd !== end && Math.abs(oldEnd - previous) <= EDGE;
      if (!tailReflow) {
        // Keep the baseline across small WebKit nudges so they accumulate.
        if (previous - top <= EDGE) return;
        changeMode(true);
      }
    }
    lastTop.current = top;
  }, [changeMode, follow]);

  useLayoutEffect(() => {
    const viewport = viewportRef.current;
    const column = columnRef.current;
    changeMode(false);
    touchY.current = null;
    lastTop.current = viewport?.scrollTop ?? 0;
    lastEnd.current = viewport ? endOf(viewport) : 0;
    follow();
    const observer = viewport && column && typeof ResizeObserver !== 'undefined' ? new ResizeObserver(() => {
      reconcile(viewport);
      follow();
    }) : null;
    if (viewport && column && observer) {
      observer.observe(viewport);
      observer.observe(column);
    }
    return () => {
      observer?.disconnect();
      if (frame.current != null) cancelAnimationFrame(frame.current);
      frame.current = null;
    };
  }, [view, changeMode, follow, reconcile]);

  const onScroll = (event: UIEvent<HTMLDivElement>) => {
    const viewport = event.currentTarget;
    if (event.target !== viewport) return;
    reconcile(viewport);
  };

  const onWheel = (event: WheelEvent<HTMLDivElement>) => {
    if (!event.ctrlKey && !event.defaultPrevented && event.deltaY < 0 && Math.abs(event.deltaY) >= Math.abs(event.deltaX)
      && event.currentTarget.scrollTop > EDGE && !nestedCanScroll(event.target, event.currentTarget, -1)) changeMode(true);
  };

  const onKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    // Do not interpret keys from links, controls, or inputs inside rows as scroll intent.
    if (event.target !== event.currentTarget || event.defaultPrevented || event.altKey || event.metaKey) return;
    if (event.currentTarget.scrollTop > EDGE && (['ArrowUp', 'PageUp', 'Home'].includes(event.key)
      || (event.key === ' ' && event.shiftKey))) changeMode(true);
  };

  const onTouchStart = (event: TouchEvent<HTMLDivElement>) => { touchY.current = event.touches.length === 1 ? event.touches[0].clientY : null; };
  const onTouchMove = (event: TouchEvent<HTMLDivElement>) => {
    if (event.touches.length !== 1) { touchY.current = null; return; }
    const y = event.touches[0].clientY;
    if (touchY.current != null && y - touchY.current > EDGE && event.currentTarget.scrollTop > EDGE
      && !nestedCanScroll(event.target, event.currentTarget, -1)) changeMode(true);
    touchY.current = y;
  };

  const jumpToLatest = (event: { currentTarget: HTMLElement }) => {
    if (document.activeElement === event.currentTarget) viewportRef.current?.focus({ preventScroll: true });
    changeMode(false);
    follow();
  };

  /** History reads pin the current eye line instead of following the newest row. */
  const suspendFollow = useCallback(() => changeMode(true), [changeMode]);
  // Resize observers can run between the native scroll and React's next commit.
  const isDetached = useCallback(() => detachedRef.current, []);

  return { viewportRef, columnRef, detached, isDetached, onScroll, onWheel, onKeyDown, onTouchStart, onTouchMove, jumpToLatest, suspendFollow };
}
