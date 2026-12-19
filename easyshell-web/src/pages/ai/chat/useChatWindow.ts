import { useLayoutEffect, useMemo, useRef, useState } from 'react';
import type { RefObject } from 'react';
import type { ChatTimelineEntry } from './timeline';

// Small conversations keep native selection and browser find. For long ones,
// move a block at a time, well before the reader reaches either spacer.
const SMALL_HISTORY = 112;
const WINDOW = 64;
const OVERSCAN = 12;
const ESTIMATE = 120;

interface Layout {
  entries: ChatTimelineEntry[];
  offsets: number[];
  origin: number;
  top: number;
  extent: number;
}

function rowAt({ offsets, origin }: Layout, top: number) {
  let low = 0;
  let high = offsets.length - 1;
  while (low < high) {
    const mid = Math.floor((low + high) / 2);
    if (origin + offsets[mid + 1] <= top) low = mid + 1;
    else high = mid;
  }
  return low;
}

function anchoredTop(old: Layout, indices: Map<string, number>, offsets: number[], origin: number) {
  const anchor = rowAt(old, old.top);
  const within = old.top - old.origin - old.offsets[anchor];
  if (anchor === old.entries.length) {
    // At the live reply, preserve the distance from the last persisted row.
    // A terminal message replacing that reply isn't a prepend.
    const last = indices.get(old.entries[anchor - 1].key);
    return last == null ? Infinity : origin + offsets[last + 1] + within;
  }
  const index = indices.get(old.entries[anchor].key);
  if (index != null) return origin + offsets[index] + within;
  // A disappearing card hands its position to the next surviving row. A
  // reverted suffix leaves the reader at the new end of the conversation.
  for (let i = anchor + 1; i < old.entries.length; i++) {
    const next = indices.get(old.entries[i].key);
    if (next != null) return origin + offsets[next];
  }
  return Infinity;
}

function slots(entries: ChatTimelineEntry[], start: number, end: number, pins: Set<number>) {
  const rows: { entry: ChatTimelineEntry; index: number; gapStart: number }[] = [];
  const indices = new Set(pins);
  for (let i = start; i < end; i++) indices.add(i);
  let gapStart = 0;
  for (const index of [...indices].sort((a, b) => a - b)) {
    rows.push({ entry: entries[index], index, gapStart });
    gapStart = index + 1;
  }
  return rows;
}

/** Use the existing native scroller: the header, live reply and dock aren't virtual rows. */
export function useChatWindow(
  view: string, entries: ChatTimelineEntry[], pinned: ReadonlySet<string>,
  viewportRef: RefObject<HTMLDivElement | null>, detached: boolean, suspendFollow: () => void,
  isDetached: () => boolean,
) {
  const historyRef = useRef<HTMLDivElement>(null);
  const previous = useRef<Layout | null>(null);
  const heights = useRef(new Map<string, number>());
  const requested = useRef<string | null>(null);
  const [cursor, setCursor] = useState<{ view: string; key?: string; focus?: string }>({ view });
  const indices = useMemo(() => new Map(entries.map(({ key }, i) => [key, i])), [entries]);
  const windowed = entries.length > SMALL_HISTORY;
  const center = detached && cursor.view === view && cursor.key ? indices.get(cursor.key) : undefined;
  const start = windowed ? Math.max(0, Math.min(entries.length - WINDOW, (center ?? entries.length) - Math.floor(WINDOW / 3))) : 0;
  const end = windowed ? start + WINDOW : entries.length;
  const rows = useMemo(() => {
    const pins = new Set<number>();
    if (windowed) {
      // Keep the end of the history in normal flow before the live reply.
      pins.add(entries.length - 1);
      for (const key of pinned) {
        const index = indices.get(key);
        if (index != null) pins.add(index);
      }
      const focused = cursor.view === view && cursor.focus ? indices.get(cursor.focus) : undefined;
      if (focused != null) pins.add(focused);
    }
    return slots(entries, start, end, pins);
  }, [cursor.focus, cursor.view, end, entries, indices, pinned, start, view, windowed]);

  useLayoutEffect(() => {
    previous.current = null;
    requested.current = null;
    heights.current.clear();
  }, [view]);

  useLayoutEffect(() => {
    const history = historyRef.current;
    const viewport = viewportRef.current;
    if (!history || !viewport || !rows.length) {
      previous.current = null;
      return;
    }
    const nodes = Array.from(history.querySelectorAll<HTMLElement>(':scope > [data-history-row]'));
    const sizes = heights.current;
    if (previous.current?.entries !== entries) {
      for (const key of sizes.keys()) if (!indices.has(key)) sizes.delete(key);
    }
    const measure = (afterCommit: boolean) => {
      const old = previous.current;
      const bounds = history.getBoundingClientRect();
      const origin = bounds.height ? bounds.top - viewport.getBoundingClientRect().top + viewport.scrollTop : 0;
      let changed = !old || old.entries !== entries;
      nodes.forEach((node, i) => {
        const height = node.getBoundingClientRect().height;
        const key = rows[i].entry.key;
        if (height > 0 && sizes.get(key) !== height) {
          sizes.set(key, height);
          changed = true;
        }
      });
      const offsets = !changed && old ? old.offsets : [0];
      if (changed) {
        for (const { key } of entries) offsets.push(offsets[offsets.length - 1] + (sizes.get(key) ?? ESTIMATE));
      }
      // Only spacers have imperative sizes. The rows themselves stay in normal
      // flow, including margins, multi-part replies and expanding evidence.
      rows.forEach(({ index, gapStart }, i) => {
        if (index > gapStart) {
          const gap = nodes[i].previousElementSibling as HTMLElement;
          gap.style.height = `${offsets[index] - offsets[gapStart]}px`;
        }
      });
      const target = requested.current && indices.get(requested.current);
      requested.current = null;
      if (typeof target === 'number') {
        viewport.scrollTop = Math.max(0, origin + offsets[target] - viewport.clientHeight / 4);
      } else if (isDetached() && old && (afterCommit || changed || old.origin !== origin)) {
        // A reader can move down before the scroll event arrives. Anchor the
        // newer position, but ignore temporary clamping from replaced spacers.
        old.top = Math.max(old.top, viewport.scrollTop);
        // Anchor by identity and intra-row offset, not total scrollHeight: new
        // content below the reader must not count towards a prepend correction.
        if (!sizes.size && indices.get(old.entries[0].key)) {
          // A temporarily unmeasurable column can still expose a scroll extent.
          viewport.scrollTop = old.top + Math.max(0, viewport.scrollHeight - old.extent);
        } else if (sizes.size) {
          const top = Math.min(viewport.scrollHeight, anchoredTop(old, indices, offsets, origin));
          if (Math.abs(viewport.scrollTop - top) > 0.5) viewport.scrollTop = top;
        }
      } else if (!isDetached() && windowed && afterCommit && viewport.clientHeight) {
        // A replaced spacer can temporarily clamp scrollTop while measuring.
        // Restore the tail before the browser delivers that scroll event.
        viewport.scrollTop = viewport.scrollHeight - viewport.clientHeight;
      }
      previous.current = { entries, offsets, origin, top: viewport.scrollTop, extent: viewport.scrollHeight };
    };
    measure(true);
    if (typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver(() => measure(false));
    for (const node of nodes) observer.observe(node);
    for (let header = history.previousElementSibling; header; header = header.previousElementSibling) observer.observe(header);
    observer.observe(viewport);
    return () => observer.disconnect();
  }, [cursor, detached, entries, indices, isDetached, rows, viewportRef, windowed]);

  const remember = (viewport: HTMLDivElement, first: number) => {
    const focus = viewport.contains(document.activeElement)
      ? document.activeElement?.closest<HTMLElement>('[data-history-row]')?.dataset.historyRow : undefined;
    setCursor({ view, key: entries[first]?.key, focus });
  };

  const pinReader = () => {
    suspendFollow();
    const viewport = viewportRef.current;
    const layout = previous.current;
    if (!layout || !viewport) return;
    layout.top = viewport.scrollTop;
    layout.extent = viewport.scrollHeight;
    remember(viewport, rowAt(layout, viewport.scrollTop));
  };

  const onHistoryScroll = (viewport: HTMLDivElement) => {
    const layout = previous.current;
    if (!layout) return;
    layout.top = viewport.scrollTop;
    const first = rowAt(layout, viewport.scrollTop);
    const last = rowAt(layout, viewport.scrollTop + viewport.clientHeight);
    if (viewport.scrollHeight - viewport.clientHeight - viewport.scrollTop <= 2) {
      if (cursor.key) remember(viewport, entries.length);
    } else if (windowed && (start > 0 && first < start + OVERSCAN || end < entries.length && last >= end - OVERSCAN)) {
      suspendFollow();
      remember(viewport, first);
    } else if (first < entries.length && (detached || viewport.scrollHeight - viewport.clientHeight > 2)
      && (!cursor.key || cursor.view !== view || !indices.has(cursor.key))) {
      remember(viewport, first);
    }
  };

  const reveal = (key: string) => {
    suspendFollow();
    requested.current = key;
    setCursor({ view, key });
  };

  return { historyRef, rows, windowed, onHistoryScroll, reveal, pinReader };
}
