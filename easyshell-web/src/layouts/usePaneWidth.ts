import { useEffect, useState } from 'react';
import { SIDEBAR_WIDTH } from './layoutConstants';

const panes = {
  left: { minWidth: 216, limit: 420, initial: SIDEBAR_WIDTH, reserve: 560 },
  right: { minWidth: 280, limit: 560, initial: 300, reserve: 520 },
};

// Constrain the rendered width without losing preferences from a wider display.
export function usePaneWidth(side: keyof typeof panes, available: number) {
  const { minWidth, limit, initial, reserve } = panes[side];
  const widthKey = `easyshell-${side}-width`;
  const maxWidth = Math.max(minWidth, Math.min(limit, available - reserve));
  const [preferred, setPreferred] = useState(() => {
    try { return Number(localStorage.getItem(widthKey)) || initial; }
    catch { return initial; }
  });
  const clamp = (value: number) => Math.min(maxWidth, Math.max(minWidth, value));
  const setWidth = (next: number) => setPreferred(clamp(next));
  useEffect(() => {
    try { localStorage.setItem(widthKey, String(preferred)); } catch { /* Optional preference. */ }
  }, [preferred, widthKey]);
  return { side, width: clamp(preferred), minWidth, maxWidth, initial, setWidth, canDock: available >= reserve + minWidth };
}
