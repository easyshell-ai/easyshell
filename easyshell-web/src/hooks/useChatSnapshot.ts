import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { approveExecution, rejectExecution, type SessionApproval } from '../api/ai';
import { confirmAutoApproval } from '../api/autoApprove';
import { getChatSnapshot } from '../api/chatSnapshot';
import { getSessionApprovalHistory, type ApprovalHistoryItem } from '../api/sessionApprovals';
import { getShellInvocations, type ShellInvocation } from '../api/shellInvocations';
import { decideChatQuestion, earlierQuestions, type ChatQuestion, type ChatQuestionDecision } from '../api/questions';
import type { ChatWorkAction } from '../api/work';
import { getSessionEpoch, subscribeSessionEpoch } from '../api/request';
import { useChatRead, useVisibleChatPoll, type ChatReadReason } from './chatRead';
import { createQuestionTiming, questionClock } from './chatQuestionTiming';
import { useAccountChatWork } from './useAccountChatWork';
import {
  EMPTY_SHELL_INVOCATIONS, mergeApprovalHistoryItem, mergeShellInvocations, projectShellApprovalHistory, shellApprovalStatus,
} from '../pages/ai/chat/shellInvocations';

export const CHAT_SNAPSHOT_REFRESH_EVENT = 'easyshell:chat-snapshot-refresh';

export interface ChatApprovalDecisionResult {
  ok: boolean;
  suspended?: boolean;
  resumedRunId?: string | null;
  message?: string;
  /** True when an identical task decision was already in flight and skipped. */
  duplicate?: boolean;
}

const EMPTY_DECIDING_TASKS: ReadonlySet<string> = new Set();
const EMPTY_APPROVALS: SessionApproval[] = [];
const EMPTY_QUESTIONS: ChatQuestion[] = [];
const EMPTY_APPROVAL_HISTORY: ApprovalHistoryItem[] = [];
const MAX_SHELL_SESSIONS = 30;
const QUESTION_PAGE_SIZE = 200;
type HistoryCursor = Pick<ChatQuestion, 'id' | 'createdAt'>;

function olderCursor(page: ChatQuestion[]): HistoryCursor | null {
  const first = page[0];
  return page.length === QUESTION_PAGE_SIZE && first?.id && first.createdAt
    ? { id: first.id, createdAt: first.createdAt } : null;
}
type ApprovalDecisionOwner = { epoch: number; taskId: string; viewSessionId: string | null };

function sameSnapshotValue<T>(previous: T, next: T): boolean {
  if (Object.is(previous, next)) return true;
  try {
    return JSON.stringify(previous) === JSON.stringify(next);
  } catch {
    return false;
  }
}

/** One decision card per approval task, even if the server projection contains duplicates. */
function uniqueApprovals(items: SessionApproval[]): SessionApproval[] {
  const byId = new Map<string, SessionApproval>();
  for (const item of items) byId.set(item.id, item);
  return [...byId.values()];
}

function isPendingApproval(item: SessionApproval) {
  return !item.approvalStatus || item.approvalStatus.toLowerCase() === 'pending';
}

/** Independent reads share a visible session's cadence, never its slowest response. */
export function useChatSnapshot(sessionId: string | null, running: boolean, streamingRunId?: string | null) {
  const renderEpoch = getSessionEpoch();
  // A new login must select its own locator before polling can resume.
  const view = useMemo(() => ({ sessionId, epoch: getSessionEpoch() }), [sessionId]);
  const [projectionView, setProjectionView] = useState(view);
  const projectionCurrent = view === projectionView && renderEpoch === view.epoch;
  const [investigation, setInvestigation] = useState<{
    sessionId: string;
    epoch: number;
    securityInvestigation: boolean | undefined;
    findingGeneration?: boolean;
    opsSession?: SessionApproval['opsSession'];
    approvals?: SessionApproval[];
  } | null>(null);
  const [approvals, setApprovals] = useState<SessionApproval[]>([]);
  const [questions, setQuestions] = useState<ChatQuestion[]>([]);
  const [history, setHistory] = useState<ChatQuestion[]>([]);
  const [before, setBefore] = useState<HistoryCursor | null>();
  const latestPage = useRef<Set<string> | null>(null);
  const [paging, setPaging] = useState(false);
  const pageOwner = useRef<object | null>(null);
  const [approvalHistory, setApprovalHistory] = useState<ApprovalHistoryItem[]>([]);
  const [shellCache, setShellCache] = useState(() => new Map<string, ShellInvocation[]>());
  const shellCacheRef = useRef(shellCache);
  const [answering, setAnswering] = useState<string | null>(null);
  const answerOwner = useRef<object | null>(null);
  const [runEnded, setRunEnded] = useState(false);
  const [wasRunning, setWasRunning] = useState(running);
  const [decisionOwners, setDecisionOwners] = useState<ReadonlyMap<string, ApprovalDecisionOwner>>(() => new Map());
  const decisionOwnersRef = useRef(new Map<string, ApprovalDecisionOwner>());
  const decidedApprovalsRef = useRef<Map<string, 'approved' | 'rejected' | 'expired'>>(new Map());
  /** Holds SSE-announced pending approvals across stream teardown until a causally newer snapshot completes. */
  const bridgedApprovalsRef = useRef<Map<string, { item: SessionApproval; minSeq: number; expiresAt: number }>>(new Map());
  const requestSeqRef = useRef(0);
  const { workStates, refresh: refreshWork, act: actOnWork } = useAccountChatWork(renderEpoch);
  const viewRef = useRef<typeof view | null>(null);
  const readSnapshot = useChatRead(view);
  const readApprovalHistory = useChatRead(view);
  const readShell = useChatRead(view);
  const observedRun = useRef<{ view: typeof view; runId: string; signalled: boolean } | null>(null);
  if (projectionView !== view) {
    setProjectionView(view);
    setApprovals([]);
    setInvestigation(null);
    setQuestions([]);
    setHistory([]);
    setBefore(undefined);
    setPaging(false);
    setApprovalHistory([]);
    setAnswering(null);
    setRunEnded(false);
  }
  if (wasRunning !== running) {
    setWasRunning(running);
    if (running) setRunEnded(false);
  }
  useLayoutEffect(() => {
    viewRef.current = view;
    latestPage.current = null;
    return () => { viewRef.current = null; };
  }, [view]);
  const isCurrentView = useCallback(() => viewRef.current === view && view.epoch === getSessionEpoch(), [view]);

  const loadOlderQuestions = useCallback(async () => {
    if (!sessionId || !before || pageOwner.current === view || !isCurrentView() || document.hidden) return;
    pageOwner.current = view;
    setPaging(true);
    try {
      const { code, data } = await earlierQuestions(sessionId, before);
      if (!isCurrentView() || document.hidden) return;
      if (code !== 200 || !Array.isArray(data)) return false;
      const cursor = olderCursor(data);
      if (cursor && cursor.id === before.id) return false;
      setBefore(previous => previous === before ? cursor : previous);
      setHistory(previous => {
        // A more recent decision or snapshot wins over a delayed page.
        const byId = new Map(data.map(item => [item.id, item]));
        for (const item of previous) byId.set(item.id, item);
        return [...byId.values()];
      });
    } catch {
      if (isCurrentView() && !document.hidden) return false;
    } finally {
      if (pageOwner.current === view) pageOwner.current = null;
      if (isCurrentView()) setPaging(false);
    }
  }, [before, isCurrentView, sessionId, view]);
  const timing = useMemo(() => createQuestionTiming(view.sessionId), [view]);
  const activeRun = running ? streamingRunId : null;
  const activeRunRef = useRef(activeRun);
  useLayoutEffect(() => { activeRunRef.current = activeRun; }, [activeRun]);
  const questionMounted = useCallback((item: ChatQuestion) => timing.mounted(item, isCurrentView, activeRun),
    [activeRun, isCurrentView, timing]);

  const loaded = projectionCurrent && investigation?.sessionId === sessionId && investigation.epoch === renderEpoch
    ? investigation : undefined;
  const currentSnapshot = useRef(loaded);
  useLayoutEffect(() => { currentSnapshot.current = loaded; }, [loaded]);
  const shellInvocations = projectionCurrent && sessionId
    ? shellCache.get(sessionId) ?? EMPTY_SHELL_INVOCATIONS : EMPTY_SHELL_INVOCATIONS;
  const projectedApprovalHistory = useMemo(
    () => projectShellApprovalHistory(approvalHistory, shellInvocations),
    [approvalHistory, shellInvocations],
  );
  const decidingTaskIds = useMemo(() => {
    const visible = new Set<string>();
    for (const owner of decisionOwners.values()) {
      if (owner.epoch === renderEpoch && (owner.viewSessionId === sessionId
          || (projectionCurrent && approvals.some(item => item.id === owner.taskId)))) {
        visible.add(owner.taskId);
      }
    }
    return visible.size ? visible : EMPTY_DECIDING_TASKS;
  }, [approvals, decisionOwners, projectionCurrent, renderEpoch, sessionId]);
  const loading = decidingTaskIds.size > 0;

  const markApprovalDecided = useCallback((
    taskId: string,
    decision: 'approved' | 'rejected',
    name?: string | null,
    approvalSessionId?: string | null,
  ) => {
    if (!isCurrentView()) return;
    decidedApprovalsRef.current.set(taskId, decision);
    bridgedApprovalsRef.current.delete(taskId);
    setApprovals(previous => {
      const filtered = previous.filter(item => item.id !== taskId);
      return filtered.length === previous.length ? previous : filtered;
    });
    // Child-session approvals confirmed from a parent view belong in the child transcript,
    // never appended as an orphan approval row in the parent session's history.
    if (approvalSessionId && sessionId && approvalSessionId !== sessionId) {
      return;
    }
    setApprovalHistory(previous => {
      const existing = previous.find(item => item.taskId === taskId);
      if (existing && (existing.approvalStatus || '').toLowerCase() === decision) return previous;
      const nextItem: ApprovalHistoryItem = existing
        ? { ...existing, approvalStatus: decision }
        : { taskId, name: name || taskId, state: decision === 'approved' ? 'APPROVED' : 'REJECTED', approvalStatus: decision };
      return [...previous.filter(item => item.taskId !== taskId), nextItem];
    });
  }, [isCurrentView, sessionId]);

  const refreshView = useCallback((reason: ChatReadReason) => {
    if (!sessionId || !isCurrentView() || document.hidden) return Promise.resolve();
    const { epoch } = view;
    if (reason === 'invalidate') {
      // A decision or a tab switch requires new authority for automatic confirmation.
      currentSnapshot.current = undefined;
      setInvestigation(previous => previous && { ...previous, approvals: undefined });
    }
    const snapshotRead = readSnapshot(async current => {
      const seq = ++requestSeqRef.current;
      const requestRun = activeRunRef.current;
      const start = questionClock();
      try {
        const response = await getChatSnapshot(sessionId);
        if (!current()) return;
        const snapshot = response.code === 200 ? response.data : null;
        if (!snapshot || !Array.isArray(snapshot.approvals)) {
          timing.failed('snapshot', start);
          setInvestigation(previous => previous && { ...previous, approvals: undefined });
          return;
        }
        const decided = decidedApprovalsRef.current;
        const bridged = bridgedApprovalsRef.current;
        const now = Date.now();
        const serverApprovals = snapshot.approvals.filter(item => !decided.has(item.id) || !isPendingApproval(item));
        const serverIds = new Set(serverApprovals.map(item => item.id));
        // Only an authoritative read may supply automatic decisions; never an SSE bridge.
        setInvestigation(previous => previous?.sessionId === sessionId && previous.epoch === epoch
          && previous.securityInvestigation === snapshot.securityInvestigation
          && previous.findingGeneration === snapshot.findingGeneration
          && previous.opsSession === snapshot.opsSession
          && sameSnapshotValue(previous.approvals, serverApprovals)
          ? previous : { sessionId, epoch, securityInvestigation: snapshot.securityInvestigation,
            findingGeneration: snapshot.findingGeneration, opsSession: snapshot.opsSession, approvals: serverApprovals });
        const retainedBridged: SessionApproval[] = [];
        for (const [taskId, entry] of bridged.entries()) {
          if (decided.has(taskId) || serverIds.has(taskId) || now >= entry.expiresAt || seq >= entry.minSeq) {
            bridged.delete(taskId);
            continue;
          }
          retainedBridged.push(entry.item);
        }
        const nextApprovals = uniqueApprovals(retainedBridged.length > 0
          ? [...serverApprovals, ...retainedBridged]
          : serverApprovals);
        setApprovals(previous => sameSnapshotValue(previous, nextApprovals) ? previous : nextApprovals);
        const nextQuestions = (snapshot.questions || []).filter(item => item.state === 'PENDING');
        timing.snapshot(start, nextQuestions, snapshot.history || [], requestRun);
        setQuestions(previous => sameSnapshotValue(previous, nextQuestions) ? previous : nextQuestions);
        // Merge instead of replace: a decided card must not disappear between the
        // decision response and the next authoritative history projection.
        // The cursor belongs to the original unfiltered tree page, not the displayed timeline.
        const page = snapshot.history ?? [];
        const cursor = olderCursor(page);
        // A full window can turn over while hidden. Walk back from the new boundary
        // in that case; a late older read cannot advance this replacement cursor.
        if (!latestPage.current || !cursor || !latestPage.current.has(cursor.id)) setBefore(cursor);
        latestPage.current = new Set(page.map(item => item.id));
        setHistory(previous => {
          const byId = new Map(previous.map(item => [item.id, item]));
          for (const item of snapshot.history || []) byId.set(item.id, item);
          const merged = [...byId.values()];
          return sameSnapshotValue(previous, merged) ? previous : merged;
        });
      } catch (error) {
        // A failed snapshot cannot authorize a decision or clear the visible cards.
        if (current()) {
          timing.failed('snapshot', start, error);
          setInvestigation(previous => previous && { ...previous, approvals: undefined });
        }
      }
    }, reason);

    void readApprovalHistory(async current => {
      const response = await getSessionApprovalHistory(sessionId);
      if (!current() || response.code !== 200 || !Array.isArray(response.data)) return;
      const decided = decidedApprovalsRef.current;
      const items = response.data.map(item => {
        const localDecision = decided.get(item.taskId);
        const status = (item.approvalStatus || '').toLowerCase();
        return localDecision && (!status || status === 'pending') ? { ...item, approvalStatus: localDecision } : item;
      });
      setApprovalHistory(previous => {
        const byTask = new Map(previous.map(item => [item.taskId, item]));
        for (const item of items) byTask.set(item.taskId, mergeApprovalHistoryItem(byTask.get(item.taskId), item));
        const merged = [...byTask.values()];
        return sameSnapshotValue(previous, merged) ? previous : merged;
      });
    }, reason);

    void readShell(async current => {
      const response = await getShellInvocations(sessionId);
      if (!current() || response.code !== 200 || !Array.isArray(response.data)) return;
      const previous = shellCacheRef.current.get(sessionId);
      const items = mergeShellInvocations(previous || EMPTY_SHELL_INVOCATIONS, response.data);
      const changed = !previous || !sameSnapshotValue(previous, items);
      const cache = new Map(shellCacheRef.current);
      cache.delete(sessionId);
      cache.set(sessionId, changed ? items : previous);
      if (cache.size > MAX_SHELL_SESSIONS) cache.delete(cache.keys().next().value!);
      shellCacheRef.current = cache;
      if (changed) setShellCache(cache);
      const terminal = new Set<string>();
      for (const invocation of items) {
        const status = shellApprovalStatus(invocation.approvalStatus);
        if (invocation.approvalTaskId && status && status !== 'pending') {
          decidedApprovalsRef.current.set(invocation.approvalTaskId, status);
          bridgedApprovalsRef.current.delete(invocation.approvalTaskId);
          terminal.add(invocation.approvalTaskId);
        }
      }
      // A terminal Shell fact may arrive on either side of a stale pending snapshot.
      if (terminal.size) {
        const removePending = (list: SessionApproval[]) => {
          const next = list.filter(item => !terminal.has(item.id) || !isPendingApproval(item));
          return list.length === next.length ? list : next;
        };
        setApprovals(removePending);
        setInvestigation(previous => {
          if (!previous?.approvals) return previous;
          const next = removePending(previous.approvals);
          return previous.approvals === next ? previous : { ...previous, approvals: next };
        });
      }
    }, reason);
    return snapshotRead;
  }, [isCurrentView, readApprovalHistory, readShell, readSnapshot, sessionId, timing, view]);

  const refresh = useCallback(() => {
    if (!isCurrentView()) return Promise.resolve();
    // Callers also refresh after a queue action has cancelled an ordinary question.
    return sessionId ? refreshView('invalidate') : refreshWork('hint');
  }, [isCurrentView, refreshView, refreshWork, sessionId]);

  useLayoutEffect(() => {
    answerOwner.current = null;
    observedRun.current = null;
    bridgedApprovalsRef.current.clear();
  }, [view]);

  useEffect(() => {
    if (!sessionId || !isCurrentView()) return;
    const current = observedRun.current;
    if (streamingRunId && (current?.view !== view || current.runId !== streamingRunId)) {
      observedRun.current = { view, runId: streamingRunId, signalled: false };
    }
    const original = observedRun.current;
    if (running || !original || original.signalled || original.view !== view) return;
    if (!history.some(item => item.sessionId === sessionId && item.runId === original.runId
        && item.requestType === 'MCP_APPROVAL' && item.state === 'ANSWERED' && item.automaticallyApproved)) return;
    original.signalled = true;
    window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', {
      detail: { sessionId, afterRunId: original.runId },
    }));
  }, [history, isCurrentView, running, sessionId, streamingRunId, view]);

  useVisibleChatPoll(refreshView, sessionId && view.epoch === renderEpoch ? (running ? 3000 : 8000) : null);
  useLayoutEffect(() => {
    const onRefreshHint = (event: Event) => {
      const detail = (event as CustomEvent<{ sessionId?: string; optimisticApproval?: SessionApproval }>).detail;
      if (!sessionId || !isCurrentView() || (detail?.sessionId && detail.sessionId !== sessionId)) return;
      const optimistic = detail?.optimisticApproval;
      if (optimistic?.id && !decidedApprovalsRef.current.has(optimistic.id)) {
        // Keep the optimistic bridge through the refresh it triggers; only a later
        // authoritative snapshot may retire it.
        const minSeq = requestSeqRef.current + 2;
        bridgedApprovalsRef.current.set(optimistic.id, {
          item: optimistic,
          minSeq,
          expiresAt: Date.now() + 8000,
        });
        setApprovals(previous => previous.some(item => item.id === optimistic.id)
          ? previous
          : [...previous, optimistic]);
      }
      void refreshView('hint');
    };
    window.addEventListener(CHAT_SNAPSHOT_REFRESH_EVENT, onRefreshHint);
    return () => window.removeEventListener(CHAT_SNAPSHOT_REFRESH_EVENT, onRefreshHint);
  }, [isCurrentView, refreshView, sessionId]);

  useLayoutEffect(() => subscribeSessionEpoch(() => {
    answerOwner.current = null;
    observedRun.current = null;
    decidedApprovalsRef.current.clear();
    shellCacheRef.current = new Map();
    setShellCache(shellCacheRef.current);
    bridgedApprovalsRef.current.clear();
    decisionOwnersRef.current.clear();
    setDecisionOwners(new Map());
    setApprovals([]);
    setInvestigation(null);
    setQuestions([]);
    setHistory([]);
    setBefore(undefined);
    setPaging(false);
    setApprovalHistory([]);
    setAnswering(null);
    setRunEnded(false);
  }), []);

  const decideApproval = useCallback(async (
    taskId: string,
    decision: 'approved' | 'rejected',
    live?: { name: string; sessionId?: string | null; runId?: string | null },
    permission?: 'ALWAYS' | { version: number },
  ): Promise<ChatApprovalDecisionResult> => {
    if (renderEpoch !== getSessionEpoch() || viewRef.current !== view) return { ok: false };
    const automatic = typeof permission === 'object' ? permission : undefined;
    if (automatic && (!sessionId || document.hidden || decision !== 'approved' || view.epoch !== renderEpoch
      || loaded !== currentSnapshot.current
      || !Number.isSafeInteger(automatic.version) || automatic.version <= 0
      || !loaded?.approvals?.some(item => item.id === taskId && item.sessionId === sessionId
        && item.canConfirm === true && item.approvalStatus?.toLowerCase() === 'pending'))) return { ok: false };
    const decisionKey = `${renderEpoch}:${taskId}`;
    const owners = decisionOwnersRef.current;
    if (owners.has(decisionKey) || decidedApprovalsRef.current.has(taskId)) {
      return { ok: false, duplicate: true };
    }
    const epoch = renderEpoch;
    const targetSessionId = sessionId;
    const targetApproval = approvals.find(item => item.id === taskId);
    const targetName = targetApproval?.name ?? live?.name;
    const targetApprovalSessionId = targetApproval?.sessionId ?? live?.sessionId ?? null;
    const owner = { epoch, taskId, viewSessionId: targetSessionId };
    owners.set(decisionKey, owner);
    setDecisionOwners(new Map(owners));
    try {
      const response = automatic
        ? await confirmAutoApproval(sessionId!, taskId, automatic.version)
        : decision === 'approved'
        ? await (permission === 'ALWAYS' ? approveExecution(taskId, permission) : approveExecution(taskId))
        : await rejectExecution(taskId);
      if (epoch !== getSessionEpoch() || viewRef.current !== view || owners.get(decisionKey) !== owner) return { ok: false };
      if (response.code !== 200) {
        void refreshView('invalidate');
        return { ok: false, message: response.message };
      }
      markApprovalDecided(taskId, decision, targetName, targetApprovalSessionId);
      const result = response.data || undefined;
      if ((automatic || result?.suspended) && targetSessionId) {
        window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', {
          detail: {
            sessionId: targetSessionId,
            runId: result?.resumedRunId ?? null,
            afterRunId: result?.suspendedRunId ?? live?.runId ?? null,
          },
        }));
      }
      void refreshView('invalidate');
      return {
        ok: true,
        suspended: !!result?.suspended,
        resumedRunId: result?.resumedRunId ?? null,
      };
    } catch {
      if (epoch === getSessionEpoch() && viewRef.current === view && owners.get(decisionKey) === owner) {
        // Reconcile read-only on network uncertainty; never retry a POST decision.
        void refreshView('invalidate');
      }
      return { ok: false };
    } finally {
      if (owners.get(decisionKey) === owner) {
        owners.delete(decisionKey);
        setDecisionOwners(new Map(owners));
      }
    }
  }, [approvals, loaded, markApprovalDecided, refreshView, renderEpoch, sessionId, view]);

  const approve = useCallback((taskId: string, live?: Parameters<typeof decideApproval>[2], permission?: 'ALWAYS') =>
    decideApproval(taskId, 'approved', live, permission), [decideApproval]);
  const autoApprove = useCallback((taskId: string, version: number, live?: Parameters<typeof decideApproval>[2]) =>
    decideApproval(taskId, 'approved', live, { version }), [decideApproval]);
  const reject = useCallback((taskId: string, live?: Parameters<typeof decideApproval>[2]) => decideApproval(taskId, 'rejected', live), [decideApproval]);

  const decide = useCallback(async (questionId: string, decision: ChatQuestionDecision) => {
    if (!sessionId || !isCurrentView() || answerOwner.current) return false;
    const owner = { questionId };
    answerOwner.current = owner;
    const visible = () => isCurrentView() && answerOwner.current === owner;
    setAnswering(questionId);
    const start = questionClock();
    try {
      const response = await decideChatQuestion(questionId, decision);
      if (!visible()) return false;
      if (response.code !== 200) {
        timing.failed('decision', start);
        if (response.code === 409 && (response.errorCode ?? response.message) === 'QUESTION_RUN_ENDED') setRunEnded(true);
        return false;
      }
      setRunEnded(false);
      setQuestions(previous => previous.filter(item => item.id !== questionId));
      const decided = response.data?.question;
      if (decided) {
        if (decided.id === questionId) timing.decided(start, decided);
        // Keep the card in its timeline slot immediately, before the poll round-trip.
        setHistory(previous => [...previous.filter(item => item.id !== decided.id), decided]);
      }
      const resumed = response.data;
      if (resumed?.suspended) window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', {
        detail: { sessionId, runId: resumed.resumedRunId ?? null, afterRunId: decided?.runId ?? null },
      }));
      void refreshView('invalidate');
      return true;
    } catch (error) {
      if (visible()) timing.failed('decision', start, error);
      return false;
    } finally {
      if (visible()) {
        answerOwner.current = null;
        setAnswering(null);
      }
    }
  }, [isCurrentView, refreshView, sessionId, timing]);

  const act = useCallback(async (targetSessionId: string, action: ChatWorkAction) => {
    if (!isCurrentView()) return false;
    const result = await actOnWork(targetSessionId, action);
    return isCurrentView() && result;
  }, [actOnWork, isCurrentView]);

  return {
    securityInvestigation: loaded?.securityInvestigation,
    findingGeneration: loaded?.findingGeneration,
    opsSession: loaded?.opsSession,
    confirmedApprovals: loaded?.approvals,
    approvals: projectionCurrent ? approvals : EMPTY_APPROVALS,
    questions: projectionCurrent ? questions : EMPTY_QUESTIONS,
    history: projectionCurrent ? history : EMPTY_QUESTIONS,
    hasOlderQuestions: projectionCurrent && !!before,
    loadingOlderQuestions: projectionCurrent && paging,
    loadOlderQuestions,
    questionMounted,
    approvalHistory: projectionCurrent ? projectedApprovalHistory : EMPTY_APPROVAL_HISTORY,
    shellInvocations, workStates, answering: projectionCurrent ? answering : null, runEnded: projectionCurrent && runEnded,
    loading, decidingTaskIds, markApprovalDecided, refresh, approve, autoApprove, reject, decide, act,
  };
}
