/**
 * Stable, locale-independent prefixes for locally generated thinking-log entries.
 * They select an icon without parsing localized prose; legacy localized entries remain
 * readable through the fallback checks in ThinkingLog.
 */
export const THINKING_MARKERS = {
  reflection: '[[reflection]]',
  subtaskStarted: '[[subtask_started]]',
  subtaskCompleted: '[[subtask_completed]]',
  subtaskProgress: '[[subtask_progress]]',
  planConfirmed: '[[plan_confirmed]]',
  planRejected: '[[plan_rejected]]',
  stepRetry: '[[step_retry]]',
  reviewStart: '[[review_start]]',
  reviewComplete: '[[review_complete]]',
  parallelStart: '[[parallel_start]]',
  parallelComplete: '[[parallel_complete]]',
} as const;

const ALL_MARKERS = Object.values(THINKING_MARKERS);

export function reviewPhase(message: string) {
  if (message.startsWith(THINKING_MARKERS.reviewStart)) return 'started';
  if (message.startsWith(THINKING_MARKERS.reviewComplete)) return 'completed';
  return null;
}

/** Removes a stable marker before display; legacy entries pass through unchanged. */
export function thinkingDisplayText(message: string): string {
  for (const marker of ALL_MARKERS) {
    if (message.startsWith(marker)) return message.slice(marker.length).trimStart();
  }
  return message;
}
