import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { approveExecution, rejectExecution, type SessionApproval } from '../api/ai';
import { confirmAutoApproval } from '../api/autoApprove';
import { getChatSnapshot } from '../api/chatSnapshot';
import { getSessionApprovalHistory, type ApprovalHistoryItem } from '../api/sessionApprovals';
import { getShellInvocations, type ShellInvocation } from '../api/shellInvocations';
import { decideChatQuestion, type ChatQuestion, type ChatQuestionDecision } from '../api/questions';
import { actOnChatWork, getChatWork, type ChatWorkAction, type ChatWorkView } from '../api/work';
import { getSessionEpoch, subscribeSessionEpoch } from '../api/request';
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
const MAX_SHELL_SESSIONS = 30;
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


/**
 * One visibility-aware poll for the chat page: approvals, questions and personal work state.
 * A draft has no session snapshot, so the sidebar keeps reading the all-session work list.
 * Approval history rides the same poll so timeline cards never issue an N+1 request.
 */
export function useChatSnapshot(sessionId: string | null, running: boolean, streamingRunId?: string | null) {
  const [investigation, setInvestigation] = useState<{
    sessionId: string;
    epoch: number;
    securityInvestigation: boolean | undefined;
    approvals?: SessionApproval[];
  } | null>(null);
  const [approvals, setApprovals] = useState<SessionApproval[]>([]);
  const [questions, setQuestions] = useState<ChatQuestion[]>([]);
  const [history, setHistory] = useState<ChatQuestion[]>([]);
  const [approvalHistory, setApprovalHistory] = useState<ApprovalHistoryItem[]>([]);
  const [shellView, setShellView] = useState<{ sessionId: string; epoch: number; items: ShellInvocation[] } | null>(null);
  const shellCacheRef = useRef(new Map<string, ShellInvocation[]>());
  const [workStates, setWorkStates] = useState<Record<string, ChatWorkView>>({});
  const [answering, setAnswering] = useState<string | null>(null);
  const [runEnded, setRunEnded] = useState(false);
  const [decisionOwners, setDecisionOwners] = useState<ReadonlyMap<string, ApprovalDecisionOwner>>(() => new Map());
  const decisionOwnersRef = useRef(new Map<string, ApprovalDecisionOwner>());
  const decidedApprovalsRef = useRef<Map<string, 'approved' | 'rejected' | 'expired'>>(new Map());
  /** Holds SSE-announced pending approvals across stream teardown until a causally newer snapshot completes. */
  const bridgedApprovalsRef = useRef<Map<string, { item: SessionApproval; minSeq: number; expiresAt: number }>>(new Map());
  const requestSeqRef = useRef(0);
  const appliedSeqRef = useRef(0);
  const sessionRef = useRef(sessionId);
  const renderEpoch = getSessionEpoch();
  // A new login must select its own locator before polling can resume.
  const view = useMemo(() => ({ sessionId, epoch: getSessionEpoch() }), [sessionId]);
  const viewRef = useRef<typeof view | null>(null);
  const observedRun = useRef<{ sessionId: string; epoch: number; runId: string; signalled: boolean } | null>(null);
  useLayoutEffect(() => {
    sessionRef.current = sessionId;
    viewRef.current = view;
    return () => { viewRef.current = null; };
  }, [sessionId, view]);

  const loaded = investigation?.sessionId === sessionId && investigation.epoch === renderEpoch
    ? investigation : undefined;
  const currentSnapshot = useRef(loaded);
  useLayoutEffect(() => { currentSnapshot.current = loaded; }, [loaded]);
  const shellInvocations = shellView?.sessionId === sessionId && shellView.epoch === renderEpoch
    ? shellView.items : EMPTY_SHELL_INVOCATIONS;
  const projectedApprovalHistory = useMemo(
    () => projectShellApprovalHistory(approvalHistory, shellInvocations),
    [approvalHistory, shellInvocations],
  );
  const decidingTaskIds = useMemo(() => {
    const visible = new Set<string>();
    for (const owner of decisionOwners.values()) {
      if (owner.epoch === renderEpoch && (owner.viewSessionId === sessionId || approvals.some(item => item.id === owner.taskId))) {
        visible.add(owner.taskId);
      }
    }
    return visible.size ? visible : EMPTY_DECIDING_TASKS;
  }, [approvals, decisionOwners, renderEpoch, sessionId]);
  const loading = decidingTaskIds.size > 0;

  const markApprovalDecided = useCallback((
    taskId: string,
    decision: 'approved' | 'rejected',
    name?: string | null,
    approvalSessionId?: string | null,
  ) => {
    decidedApprovalsRef.current.set(taskId, decision);
    bridgedApprovalsRef.current.delete(taskId);
    setApprovals(previous => {
      const filtered = previous.filter(item => item.id !== taskId);
      return filtered.length === previous.length ? previous : filtered;
    });
    // Child-session approvals confirmed from a parent view belong in the child transcript,
    // never appended as an orphan approval row in the parent session's history.
    if (approvalSessionId && sessionRef.current && approvalSessionId !== sessionRef.current) {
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
  }, []);

  const refresh = useCallback(async () => {
    const epoch = view.epoch;
    if (viewRef.current !== view || epoch !== getSessionEpoch()) return;
    const seq = ++requestSeqRef.current;
    const isFresh = () => epoch === getSessionEpoch() && viewRef.current === view && seq >= appliedSeqRef.current;
    if (!sessionId) {
      try {
        const response = await getChatWork();
        if (!isFresh() || response.code !== 200) return;
        appliedSeqRef.current = seq;
        const nextWorkStates = Object.fromEntries((response.data || []).map(item => [item.sessionId, item]));
        setWorkStates(previous => sameSnapshotValue(previous, nextWorkStates) ? previous : nextWorkStates);
      } catch {
        // Keep the last sidebar projection; the next visible poll retries.
      }
      return;
    }
    try {
      const [snapshotResponse, approvalHistoryResponse, shellResponse] = await Promise.all([
        getChatSnapshot(sessionId).catch(() => null),
        getSessionApprovalHistory(sessionId).catch(() => null),
        getShellInvocations(sessionId).catch(() => null),
      ]);
      if (!isFresh()) return;
      appliedSeqRef.current = seq;
      if (shellResponse?.code === 200 && Array.isArray(shellResponse.data)) {
        const cache = shellCacheRef.current;
        const items = mergeShellInvocations(cache.get(sessionId) || EMPTY_SHELL_INVOCATIONS, shellResponse.data);
        cache.delete(sessionId);
        cache.set(sessionId, items);
        if (cache.size > MAX_SHELL_SESSIONS) cache.delete(cache.keys().next().value!);
        // The same pending id can arrive again from SSE after the read has observed a decision.
        for (const invocation of items) {
          const status = shellApprovalStatus(invocation.approvalStatus);
          if (invocation.approvalTaskId && status && status !== 'pending') {
            decidedApprovalsRef.current.set(invocation.approvalTaskId, status);
          }
        }
        setShellView(previous => previous?.sessionId === sessionId && previous.epoch === epoch
          && sameSnapshotValue(previous.items, items) ? previous : { sessionId, epoch, items });
      }
      const snapshot = snapshotResponse?.code === 200 ? snapshotResponse.data : null;
      if (snapshot && Array.isArray(snapshot.approvals)) {
        const decided = decidedApprovalsRef.current;
        const bridged = bridgedApprovalsRef.current;
        const now = Date.now();
        const serverApprovals = (snapshot.approvals || []).filter(item => {
          const localDecision = decided.get(item.id);
          if (!localDecision) return true;
          const serverStatus = (item.approvalStatus || '').toLowerCase();
          return serverStatus !== '' && serverStatus !== 'pending';
        });
        const serverIds = new Set(serverApprovals.map(item => item.id));
        // Only an authoritative read may supply automatic decisions; never an SSE bridge.
        setInvestigation(previous => previous?.sessionId === sessionId && previous.epoch === epoch
          && previous.securityInvestigation === snapshot.securityInvestigation
          && sameSnapshotValue(previous.approvals, serverApprovals)
          ? previous : { sessionId, epoch, securityInvestigation: snapshot.securityInvestigation, approvals: serverApprovals });
        const retainedBridged: SessionApproval[] = [];
        for (const [taskId, entry] of bridged.entries()) {
          if (decided.has(taskId) || serverIds.has(taskId) || now >= entry.expiresAt || seq >= entry.minSeq) {
            if (serverIds.has(taskId) || decided.has(taskId) || now >= entry.expiresAt || seq >= entry.minSeq) {
              bridged.delete(taskId);
            }
            continue;
          }
          retainedBridged.push(entry.item);
        }
        const nextApprovals = uniqueApprovals(retainedBridged.length > 0
          ? [...serverApprovals, ...retainedBridged]
          : serverApprovals);
        setApprovals(previous => sameSnapshotValue(previous, nextApprovals) ? previous : nextApprovals);
        const nextQuestions = (snapshot.questions || []).filter(item => item.state === 'PENDING');
        setQuestions(previous => sameSnapshotValue(previous, nextQuestions) ? previous : nextQuestions);
        // Merge instead of replace: a decided card must not disappear between the
        // decision response and the next authoritative history projection.
        setHistory(previous => {
          const byId = new Map(previous.map(item => [item.id, item]));
          for (const item of snapshot.history || []) byId.set(item.id, item);
          const merged = [...byId.values()];
          return sameSnapshotValue(previous, merged) ? previous : merged;
        });
        const nextWorkStates = Object.fromEntries((snapshot.workStates || []).map(item => [item.sessionId, item]));
        setWorkStates(previous => sameSnapshotValue(previous, nextWorkStates) ? previous : nextWorkStates);
      } else setInvestigation(previous => previous && { ...previous, approvals: undefined });
      if (approvalHistoryResponse && approvalHistoryResponse.code === 200) {
        const decided = decidedApprovalsRef.current;
        setApprovalHistory(previous => {
          const byTask = new Map(previous.map(item => [item.taskId, item]));
          for (const item of approvalHistoryResponse.data || []) {
            const localDecision = decided.get(item.taskId);
            const serverStatus = (item.approvalStatus || '').toLowerCase();
            if (localDecision && (!serverStatus || serverStatus === 'pending')) {
              byTask.set(item.taskId, mergeApprovalHistoryItem(byTask.get(item.taskId), { ...item, approvalStatus: localDecision }));
            } else {
              byTask.set(item.taskId, mergeApprovalHistoryItem(byTask.get(item.taskId), item));
            }
          }
          const merged = [...byTask.values()];
          return sameSnapshotValue(previous, merged) ? previous : merged;
        });
      }
    } catch {
      // A transient snapshot error never proves an approval was decided or cleared.
      if (isFresh()) setInvestigation(previous => previous && { ...previous, approvals: undefined });
    }
  }, [sessionId, view]);

  useLayoutEffect(() => {
    requestSeqRef.current++;
    appliedSeqRef.current = requestSeqRef.current;
    bridgedApprovalsRef.current.clear();
    setApprovals([]);
    setInvestigation(null);
    setQuestions([]);
    setHistory([]);
    setApprovalHistory([]);
    const items = sessionId ? shellCacheRef.current.get(sessionId) : undefined;
    setShellView(sessionId && items ? { sessionId, epoch: getSessionEpoch(), items } : null);
    setAnswering(null);
    setRunEnded(false);
  }, [sessionId]);

  useEffect(() => {
    if (running) setRunEnded(false);
  }, [running]);

  useEffect(() => {
    const current = observedRun.current;
    if (sessionId && streamingRunId && (current?.sessionId !== sessionId
        || current.epoch !== renderEpoch || current.runId !== streamingRunId)) {
      observedRun.current = { sessionId, epoch: renderEpoch, runId: streamingRunId, signalled: false };
    }
    const original = observedRun.current;
    if (running || !original || original.signalled || original.sessionId !== sessionId || original.epoch !== renderEpoch) return;
    if (!history.some(item => item.sessionId === sessionId && item.runId === original.runId
        && item.requestType === 'MCP_APPROVAL' && item.state === 'ANSWERED' && item.automaticallyApproved)) return;
    original.signalled = true;
    window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', {
      detail: { sessionId, afterRunId: original.runId },
    }));
  }, [history, renderEpoch, running, sessionId, streamingRunId]);

  useEffect(() => {
    let disposed = false;
    let busy = false;
    const load = async () => {
      if (busy || disposed) return;
      busy = true;
      try { await refresh(); } finally { busy = false; }
    };
    void load();
    const timer = setInterval(() => { if (!document.hidden) void load(); }, running && sessionId ? 3000 : 8000);
    const onVisible = () => {
      if (document.hidden) return;
      // A tab may have been away while another operator resolved a task. Require a new snapshot.
      appliedSeqRef.current = ++requestSeqRef.current;
      setInvestigation(previous => previous && { ...previous, approvals: undefined });
      void refresh();
    };
    const onRefreshHint = (event: Event) => {
      const detail = (event as CustomEvent<{ sessionId?: string; optimisticApproval?: SessionApproval }>).detail;
      if (!sessionId || (detail?.sessionId && detail.sessionId !== sessionId)) return;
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
      void refresh();
    };
    document.addEventListener('visibilitychange', onVisible);
    window.addEventListener(CHAT_SNAPSHOT_REFRESH_EVENT, onRefreshHint);
    return () => {
      disposed = true;
      clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisible);
      window.removeEventListener(CHAT_SNAPSHOT_REFRESH_EVENT, onRefreshHint);
    };
  }, [refresh, running, sessionId]);

  useEffect(() => subscribeSessionEpoch(() => {
    requestSeqRef.current++;
    appliedSeqRef.current = requestSeqRef.current;
    decidedApprovalsRef.current.clear();
    shellCacheRef.current.clear();
    bridgedApprovalsRef.current.clear();
    decisionOwnersRef.current.clear();
    setDecisionOwners(new Map());
    setApprovals([]);
    setInvestigation(null);
    setQuestions([]);
    setHistory([]);
    setApprovalHistory([]);
    setShellView(null);
    setRunEnded(false);
    setWorkStates({});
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
      if (epoch !== getSessionEpoch()) return { ok: false };
      if (viewRef.current !== view) {
        if (response.code === 200) {
          decidedApprovalsRef.current.set(taskId, decision);
          window.dispatchEvent(new CustomEvent(CHAT_SNAPSHOT_REFRESH_EVENT));
        }
        return { ok: false };
      }
      if (response.code !== 200) {
        void refresh();
        return { ok: false, message: response.message };
      }
      requestSeqRef.current++;
      appliedSeqRef.current = requestSeqRef.current;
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
      void refresh();
      return {
        ok: true,
        suspended: !!result?.suspended,
        resumedRunId: result?.resumedRunId ?? null,
      };
    } catch {
      if (epoch === getSessionEpoch() && viewRef.current === view) {
        // Reconcile read-only on network uncertainty; never retry a POST decision.
        void refresh();
      }
      return { ok: false };
    } finally {
      if (owners.get(decisionKey) === owner) {
        owners.delete(decisionKey);
        setDecisionOwners(new Map(owners));
      }
    }
  }, [approvals, loaded, markApprovalDecided, refresh, renderEpoch, sessionId, view]);

  const approve = useCallback((taskId: string, live?: Parameters<typeof decideApproval>[2], permission?: 'ALWAYS') =>
    decideApproval(taskId, 'approved', live, permission), [decideApproval]);
  const autoApprove = useCallback((taskId: string, version: number, live?: Parameters<typeof decideApproval>[2]) =>
    decideApproval(taskId, 'approved', live, { version }), [decideApproval]);
  const reject = useCallback((taskId: string, live?: Parameters<typeof decideApproval>[2]) => decideApproval(taskId, 'rejected', live), [decideApproval]);

  const decide = useCallback(async (questionId: string, decision: ChatQuestionDecision) => {
    const targetSessionId = sessionId;
    const epoch = getSessionEpoch();
    const visible = () => epoch === getSessionEpoch() && sessionRef.current === targetSessionId;
    setAnswering(questionId);
    try {
      const response = await decideChatQuestion(questionId, decision);
      if (!visible()) return false;
      if (response.code !== 200) {
        if (response.code === 409 && (response.errorCode ?? response.message) === 'QUESTION_RUN_ENDED') setRunEnded(true);
        return false;
      }
      setRunEnded(false);
      setQuestions(previous => previous.filter(item => item.id !== questionId));
      const decided = response.data?.question;
      if (decided) {
        // Keep the card in its timeline slot immediately, before the poll round-trip.
        setHistory(previous => [...previous.filter(item => item.id !== decided.id), decided]);
      }
      const resumed = response.data;
      if (resumed?.suspended && targetSessionId) window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', {
        detail: { sessionId: targetSessionId, runId: resumed.resumedRunId ?? null, afterRunId: decided?.runId ?? null },
      }));
      await refresh();
      return true;
    } catch {
      return false;
    } finally {
      setAnswering(null);
    }
  }, [refresh, sessionId]);

  const act = useCallback(async (targetSessionId: string, action: ChatWorkAction) => {
    try {
      const response = await actOnChatWork(targetSessionId, action);
      if (response.code === 200) await refresh();
      return response.code === 200;
    } catch {
      return false;
    }
  }, [refresh]);

  return {
    securityInvestigation: loaded?.securityInvestigation,
    confirmedApprovals: loaded?.approvals,
    approvals, questions, history, approvalHistory: projectedApprovalHistory, shellInvocations, workStates, answering, runEnded,
    loading, decidingTaskIds, markApprovalDecided, refresh, approve, autoApprove, reject, decide, act,
  };
}
