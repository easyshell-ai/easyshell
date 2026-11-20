import { useCallback, useEffect, useState } from 'react';
import { approveExecution, rejectExecution, type SessionApproval } from '../api/ai';
import { getChatSnapshot } from '../api/chatSnapshot';
import { decideChatQuestion, type ChatQuestion, type ChatQuestionDecision } from '../api/questions';
import { actOnChatWork, getChatWork, type ChatWorkAction, type ChatWorkView } from '../api/work';
import { getSessionEpoch, subscribeSessionEpoch } from '../api/request';

/**
 * One visibility-aware poll for the chat page: approvals, questions and personal work state.
 * A draft has no session snapshot, so the sidebar keeps reading the all-session work list.
 */
export function useChatSnapshot(sessionId: string | null, running: boolean) {
  const [approvals, setApprovals] = useState<SessionApproval[]>([]);
  const [questions, setQuestions] = useState<ChatQuestion[]>([]);
  const [history, setHistory] = useState<ChatQuestion[]>([]);
  const [workStates, setWorkStates] = useState<Record<string, ChatWorkView>>({});
  const [answering, setAnswering] = useState<string | null>(null);
  const [runEnded, setRunEnded] = useState(false);
  const [loading, setLoading] = useState(false);

  const refresh = useCallback(async () => {
    const epoch = getSessionEpoch();
    if (!sessionId) {
      try {
        const response = await getChatWork();
        if (epoch !== getSessionEpoch() || response.code !== 200) return;
        setWorkStates(Object.fromEntries((response.data || []).map(item => [item.sessionId, item])));
      } catch {
        // Keep the last sidebar projection; the next visible poll retries.
      }
      return;
    }
    try {
      const response = await getChatSnapshot(sessionId);
      if (epoch !== getSessionEpoch()) return;
      if (response.code !== 200 || !response.data) {
        setApprovals([]);
        setQuestions([]);
        return;
      }
      const snapshot = response.data;
      setApprovals(snapshot.approvals || []);
      setQuestions((snapshot.questions || []).filter(item => item.state === 'PENDING'));
      setHistory(snapshot.history || []);
      setWorkStates(Object.fromEntries((snapshot.workStates || []).map(item => [item.sessionId, item])));
    } catch {
      if (epoch === getSessionEpoch()) {
        setApprovals([]);
        setQuestions([]);
      }
    }
  }, [sessionId]);

  useEffect(() => {
    setApprovals([]);
    setQuestions([]);
    setHistory([]);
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
    approvals, questions, history, workStates, answering, runEnded,
    loading, refresh, approve, reject, decide, act,
  };
}
