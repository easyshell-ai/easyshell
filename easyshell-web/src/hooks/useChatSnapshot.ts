import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react';
import { approveExecution, rejectExecution, type SessionApproval } from '../api/ai';
import { getChatSnapshot } from '../api/chatSnapshot';
import { getSessionApprovalHistory, type ApprovalHistoryItem } from '../api/sessionApprovals';
import { decideChatQuestion, type ChatQuestion, type ChatQuestionDecision } from '../api/questions';
import { actOnChatWork, getChatWork, type ChatWorkAction, type ChatWorkView } from '../api/work';
import { getSessionEpoch, subscribeSessionEpoch } from '../api/request';

/**
 * One visibility-aware poll for the chat page: approvals, questions and personal work state.
 * A draft has no session snapshot, so the sidebar keeps reading the all-session work list.
 * Approval history rides the same poll so timeline cards never issue an N+1 request.
 */
export function useChatSnapshot(sessionId: string | null, running: boolean) {
  const [approvals, setApprovals] = useState<SessionApproval[]>([]);
  const [questions, setQuestions] = useState<ChatQuestion[]>([]);
  const [history, setHistory] = useState<ChatQuestion[]>([]);
  const [approvalHistory, setApprovalHistory] = useState<ApprovalHistoryItem[]>([]);
  const [workStates, setWorkStates] = useState<Record<string, ChatWorkView>>({});
  const [answering, setAnswering] = useState<string | null>(null);
  const [runEnded, setRunEnded] = useState(false);
  const [loading, setLoading] = useState(false);
  const sessionRef = useRef(sessionId);
  useLayoutEffect(() => {
    sessionRef.current = sessionId;
  }, [sessionId]);

  const refresh = useCallback(async () => {
    const epoch = getSessionEpoch();
    if (!sessionId) {
      try {
        const response = await getChatWork();
        if (epoch !== getSessionEpoch() || sessionRef.current !== sessionId || response.code !== 200) return;
        setWorkStates(Object.fromEntries((response.data || []).map(item => [item.sessionId, item])));
      } catch {
        // Keep the last sidebar projection; the next visible poll retries.
      }
      return;
    }
    try {
      const [snapshotResponse, approvalHistoryResponse] = await Promise.all([
        getChatSnapshot(sessionId),
        getSessionApprovalHistory(sessionId).catch(() => null),
      ]);
      if (epoch !== getSessionEpoch() || sessionRef.current !== sessionId) return;
      const snapshot = snapshotResponse.code === 200 ? snapshotResponse.data : null;
      if (!snapshot) {
        setApprovals([]);
        setQuestions([]);
      } else {
        setApprovals(snapshot.approvals || []);
        setQuestions((snapshot.questions || []).filter(item => item.state === 'PENDING'));
        // Merge instead of replace: a decided card must not disappear between the
        // decision response and the next authoritative history projection.
        setHistory(previous => {
          const byId = new Map(previous.map(item => [item.id, item]));
          for (const item of snapshot.history || []) byId.set(item.id, item);
          return [...byId.values()];
        });
        setWorkStates(Object.fromEntries((snapshot.workStates || []).map(item => [item.sessionId, item])));
      }
      if (approvalHistoryResponse && approvalHistoryResponse.code === 200) {
        setApprovalHistory(previous => {
          const byTask = new Map(previous.map(item => [item.taskId, item]));
          for (const item of approvalHistoryResponse.data || []) byTask.set(item.taskId, item);
          return [...byTask.values()];
        });
      }
    } catch {
      if (epoch === getSessionEpoch() && sessionRef.current === sessionId) {
        setApprovals([]);
        setQuestions([]);
      }
    }
  }, [sessionId]);

  useEffect(() => {
    setApprovals([]);
    setQuestions([]);
    setHistory([]);
    setApprovalHistory([]);
    setRunEnded(false);
  }, [sessionId]);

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
    const onVisible = () => { if (!document.hidden) void load(); };
    document.addEventListener('visibilitychange', onVisible);
    return () => {
      disposed = true;
      clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisible);
    };
  }, [refresh, running, sessionId]);

  useEffect(() => subscribeSessionEpoch(() => {
    setApprovals([]);
    setQuestions([]);
    setHistory([]);
    setApprovalHistory([]);
    setRunEnded(false);
    setWorkStates({});
  }), []);

  const approve = useCallback(async (taskId: string) => {
    setLoading(true);
    try {
      const response = await approveExecution(taskId);
      if (response.code !== 200) return false;
      await refresh();
      return true;
    } catch {
      return false;
    } finally {
      setLoading(false);
    }
  }, [refresh]);

  const reject = useCallback(async (taskId: string) => {
    setLoading(true);
    try {
      const response = await rejectExecution(taskId);
      if (response.code !== 200) return false;
      await refresh();
      return true;
    } catch {
      return false;
    } finally {
      setLoading(false);
    }
  }, [refresh]);

  const decide = useCallback(async (questionId: string, decision: ChatQuestionDecision) => {
    setAnswering(questionId);
    try {
      const response = await decideChatQuestion(questionId, decision);
      if (response.code !== 200) {
        if (response.code === 409 && response.message === 'QUESTION_RUN_ENDED') setRunEnded(true);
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
      if (resumed?.suspended && sessionId) window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', {
        detail: { sessionId, runId: resumed.resumedRunId ?? null },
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
    approvals, questions, history, approvalHistory, workStates, answering, runEnded,
    loading, refresh, approve, reject, decide, act,
  };
}
