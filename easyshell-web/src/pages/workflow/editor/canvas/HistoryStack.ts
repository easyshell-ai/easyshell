/**
 * Undo/redo history for workflow editing (option 3).
 *
 * Store before and after snapshots instead of inverse operations. A 100-node
 * definition is only tens of kilobytes, and snapshots cover graph, position, and
 * configuration edits with the same mechanism.
 *
 * Coalesce consecutive edits with the same label within the configured window.
 * Typing in a form uses one history entry and Undo restores the pre-edit snapshot.
 */

export interface HistoryEntry<T> {
  label: string;
  before: T;
  after: T;
  at: number;
}

export interface HistoryStackOptions {
  limit?: number;
  coalesceWindowMs?: number;
  now?: () => number;
}

export class HistoryStack<T> {
  private past: HistoryEntry<T>[] = [];
  private future: HistoryEntry<T>[] = [];
  private readonly limit: number;
  private readonly coalesceWindowMs: number;
  private readonly now: () => number;

  constructor(options: HistoryStackOptions = {}) {
    this.limit = options.limit ?? 100;
    this.coalesceWindowMs = options.coalesceWindowMs ?? 800;
    this.now = options.now ?? (() => Date.now());
  }

  get canUndo(): boolean {
    return this.past.length > 0;
  }

  get canRedo(): boolean {
    return this.future.length > 0;
  }

  get undoDepth(): number {
    return this.past.length;
  }

  push(label: string, before: T, after: T): HistoryEntry<T> {
    const last = this.past[this.past.length - 1];
    if (last && last.label === label && this.now() - last.at <= this.coalesceWindowMs) {
      last.after = after;
      last.at = this.now();
      this.future = [];
      return last;
    }
    const entry: HistoryEntry<T> = { label, before, after, at: this.now() };
    this.past.push(entry);
    if (this.past.length > this.limit) this.past.shift();
    this.future = [];
    return entry;
  }

  /** Return the snapshot to undo to, or null when the stack is empty. */
  undo(): T | null {
    const entry = this.past.pop();
    if (!entry) return null;
    this.future.push(entry);
    return entry.before;
  }

  /** Return the snapshot to redo to, or null when the stack is empty. */
  redo(): T | null {
    const entry = this.future.pop();
    if (!entry) return null;
    this.past.push(entry);
    return entry.after;
  }

  clear(): void {
    this.past = [];
    this.future = [];
  }
}
