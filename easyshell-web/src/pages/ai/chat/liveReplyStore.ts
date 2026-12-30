import type { StreamSegment } from './types';

export interface LiveReplySnapshot {
  readonly content: string;
  readonly segments: readonly StreamSegment[];
  readonly reasoningActive?: boolean;
  readonly actualModel?: string;
}

export interface LiveReplyReader {
  subscribe: (listener: () => void) => () => void;
  getSnapshot: () => LiveReplySnapshot;
}

const EMPTY_SEGMENTS: readonly StreamSegment[] = [];

/** A view-local cache; the attached run remains the sole source of reply data. */
export function createLiveReplyStore() {
  let snapshot: LiveReplySnapshot = { content: '', segments: EMPTY_SEGMENTS };
  const listeners = new Set<() => void>();
  const reader: LiveReplyReader = {
    subscribe(listener) {
      listeners.add(listener);
      return () => { listeners.delete(listener); };
    },
    getSnapshot: () => snapshot,
  };
  return {
    reader,
    publish(content: string, segments: readonly StreamSegment[], reasoningActive?: boolean, actualModel?: string) {
      const nextSegments = segments.length ? segments : EMPTY_SEGMENTS;
      // The stream replaces arrays, segments and tool calls rather than mutating them.
      if (snapshot.content === content && snapshot.segments === nextSegments
        && snapshot.reasoningActive === reasoningActive && snapshot.actualModel === actualModel) return;
      snapshot = { content, segments: nextSegments, reasoningActive, actualModel };
      listeners.forEach(listener => listener());
    },
  };
}
