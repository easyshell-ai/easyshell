const FALLBACK_MS = 250;

/** Coalesce browser presentation without relying on animation frames in hidden tabs. */
export function scheduleChatPresentation(flush: () => void): () => void {
  let pending = true;
  let frame: number | undefined;
  const canScheduleFrame = typeof document !== 'undefined' && typeof requestAnimationFrame === 'function';

  function cancelFrame() {
    if (frame === undefined) return;
    cancelAnimationFrame(frame);
    frame = undefined;
  }

  function onVisibility() {
    if (!pending) return;
    if (document.hidden) cancelFrame();
    else if (frame === undefined) frame = requestAnimationFrame(finish);
  }

  const timeout = setTimeout(finish, FALLBACK_MS);

  function cancel() {
    if (!pending) return;
    pending = false;
    clearTimeout(timeout);
    cancelFrame();
    if (canScheduleFrame) document.removeEventListener('visibilitychange', onVisibility);
  }

  function finish() {
    if (!pending) return;
    cancel();
    flush();
  }

  if (canScheduleFrame) {
    document.addEventListener('visibilitychange', onVisibility);
    onVisibility();
  }
  return cancel;
}
