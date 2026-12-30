import { subscribeSessionEpoch } from '../api/request';
import type { AiChatMessage } from '../types';
import { acknowledgeChatSubmission, type SubmissionFileEdits } from '../api/ai';
import type { ChatRunState, ProcessData } from '../pages/ai/chat/types';
import { clearChatDrafts, subscribeDraftReceipts } from '../utils/chatDraft';
import { clearDeliveries, deliveryStore } from './chatDelivery';
import type { ChatStream } from './chatStream';
import { ChatTargetPreferences } from './chatTargetPreferences';

export interface HistoryPage {
  messages: AiChatMessage[];
  revision: number;
  appendBaseRevision?: number | null;
  nextBeforeId: number | null;
}

export interface SubmissionDraft {
  editor: symbol;
  route?: string;
  workspaceClusterId?: number | null;
  attachmentIds?: string[];
  generation: number;
  accountId: string | null;
  sessionId: string | null;
  revision?: string;
  targets?: string[];
  settleModel?: (accepted: boolean) => void;
  inputVersion: number | null;
  connector?: { view: number; id: string };
  attachmentKeys: ReadonlySet<string>;
  fileEdits?: SubmissionFileEdits;
  hiddenText?: string;
  transient?: boolean;
}

type SubmissionState =
  | { phase: 'idle' }
  | { phase: 'sending'; stream: ChatStream }
  | { phase: 'pending'; canRetire: boolean }
  | { phase: 'associated'; runId: string; sessionId: string; route?: string };

// The tab has one submission ledger. Replacing a reader is not a receipt:
// aborting the POST suppresses its callbacks and requires a ledger check.
class ChatSubmission {
  private readonly listeners = new Set<() => void>();
  private snapshot: { state: SubmissionState; check: { editor: symbol; controller: AbortController } | null } = {
    state: { phase: 'idle' }, check: null,
  };
  draft?: SubmissionDraft;

  read = () => this.snapshot;
  subscribe = (listener: () => void) => {
    this.listeners.add(listener);
    return () => { this.listeners.delete(listener); };
  };
  get busy() { return this.snapshot.state.phase !== 'idle' || !!this.snapshot.check; }

  private publish(state: SubmissionState, check = this.snapshot.check) {
    this.snapshot = { state, check };
    this.listeners.forEach(listener => listener());
  }
  begin(stream: ChatStream, draft: SubmissionDraft) {
    this.draft = draft;
    this.publish({ phase: 'sending', stream });
  }
  detach(stream: ChatStream) {
    const { state } = this.snapshot;
    if (state.phase === 'sending' && state.stream === stream) this.pending();
  }
  pending(canRetire = false) { this.publish({ phase: 'pending', canRetire }); }
  associate({ sessionId, runId }: { sessionId: string; runId: string }, route?: string) {
    this.publish({ phase: 'associated', sessionId, runId, route });
  }
  acknowledge(sessionId: string) {
    const { state } = this.snapshot;
    if (state.phase !== 'associated' || state.sessionId !== sessionId) return;
    acknowledgeChatSubmission(sessionId, state.runId);
    this.clear();
  }
  clear() {
    this.draft = undefined;
    this.publish({ phase: 'idle' });
  }
  startCheck(editor: symbol) {
    if (this.snapshot.check || this.snapshot.state.phase === 'sending') return;
    const controller = new AbortController();
    this.publish(this.snapshot.state, { editor, controller });
    return controller;
  }
  finishCheck(controller: AbortController) {
    if (this.snapshot.check?.controller !== controller) return;
    this.publish(this.snapshot.state, null);
  }
  cancelCheck(editor: symbol) {
    const check = this.snapshot.check;
    if (check?.editor !== editor) return;
    check.controller.abort();
    this.finishCheck(check.controller);
  }
  reset() {
    this.snapshot.check?.controller.abort();
    this.draft = undefined;
    this.publish({ phase: 'idle' }, null);
  }
}

/** A route may detach without ending the run. A change of owner always retires it. */
class ChatRuntime {
  readonly targets = new ChatTargetPreferences();
  readonly submission = new ChatSubmission();
  readonly transcripts = new Map<string, HistoryPage & { epoch: number; processDataMap: Record<number, ProcessData> }>();
  readonly deleted = new Set<string>();
  readonly onDelete = new Set<(sessionId: string) => void>();
  private readonly deletions = new Map<Promise<void>, string>();
  private readonly resets = new Set<(replacement: boolean) => void>();
  private reader: ChatStream | null = null;
  private readerRoute?: string;
  private generation = 0;
  // A view returning after local Stop must verify the same POST, not reopen SSE.
  readonly stopReceipts = new WeakMap<ChatRunState, Promise<boolean>>();

  get active() { return this.reader?.isStreaming ? this.reader : null; }
  get latest() { return this.reader; }
  get completed() { return this.reader?.result; }
  get deleting() { return this.deletions.size > 0; }

  resume(accountId: string | null, sessionId: string | null, restore: (stream: ChatStream) => void, route?: string) {
    if (!accountId || this.targets.accountId !== accountId || !this.reader
      || (sessionId ? sessionId !== this.reader.sessionId : route !== this.readerRoute)) return false;
    restore(this.reader);
    return true;
  }

  captureOwner() {
    const generation = this.generation;
    return () => generation === this.generation;
  }

  subscribeReset(listener: (replacement: boolean) => void) {
    this.resets.add(listener);
    return () => { this.resets.delete(listener); };
  }

  bind(accountId: string) {
    if (this.targets.accountId === accountId) return;
    if (this.targets.accountId) this.reset(true);
    this.targets.restore(accountId);
  }

  reset(replacement = false) {
    this.generation++;
    this.submission.reset();
    this.discard();
    const owner = replacement ? this.targets.accountId ?? undefined : undefined;
    clearDeliveries(owner);
    clearChatDrafts(owner);
    this.transcripts.clear();
    this.deletions.clear();
    this.deleted.clear();
    this.targets.reset();
    this.resets.forEach(reset => reset(replacement));
  }

  start(stream: ChatStream, draft?: SubmissionDraft) {
    this.discard();
    this.reader = stream;
    this.readerRoute = draft?.route;
    if (draft) this.submission.begin(stream, draft);
  }

  discard(sessionId?: string) {
    if (sessionId !== undefined && this.reader?.sessionId !== sessionId) return;
    const previous = this.active;
    if (previous) {
      this.submission.detach(previous);
      previous.withdraw();
    }
    this.reader = null;
    previous?.disconnect();
  }

  beginDeletion(sessionId: string) {
    let finish!: () => void;
    const done = new Promise<void>(resolve => { finish = resolve; });
    this.deletions.set(done, sessionId);
    return () => {
      this.deletions.delete(done);
      finish();
    };
  }

  async waitForDeletes(sessionId: string) {
    while (this.deleting) {
      const pending = [...this.deletions].filter(([, id]) => id === sessionId);
      if (!pending.length) return;
      await Promise.all(pending.map(([done]) => done));
    }
  }

  retire(sessionId: string) {
    this.deleted.add(sessionId);
    this.submission.acknowledge(sessionId);
    this.discard(sessionId);
    this.transcripts.delete(sessionId);
    this.targets.forget(sessionId);
    if (this.targets.accountId) deliveryStore(this.targets.accountId, sessionId).clear();
    this.onDelete.forEach(listener => listener(sessionId));
  }
}

export const chatRuntime = new ChatRuntime();
subscribeDraftReceipts((accountId, slot, revision) => {
  chatRuntime.targets.consumeDraft(accountId, slot, revision);
});
subscribeSessionEpoch(() => chatRuntime.reset());
