import { useCallback, useEffect, useState } from 'react';
import { decideChatQuestion, getChatQuestionHistory, getChatQuestions, type ChatQuestion, type ChatQuestionDecision } from '../api/questions';
import { getSessionEpoch } from '../api/request';

/** Server-persisted questions; refresh is GET-only and answers are atomic. */
export function useChatQuestions(sessionId: string | null, running: boolean) {
  const [questions, setQuestions] = useState<ChatQuestion[]>([]);
  const [history, setHistory] = useState<ChatQuestion[]>([]);
  const [answering, setAnswering] = useState<string | null>(null);
  const [runEnded, setRunEnded] = useState(false);

  const refresh = useCallback(async () => {
    if (!sessionId) { setQuestions([]); return; }
    const epoch = getSessionEpoch();
    try {
      const response = await getChatQuestions(sessionId, true);
      if (epoch !== getSessionEpoch()) return;
      setQuestions(response.code === 200 ? (response.data || []).filter(item => item.state === 'PENDING') : []);
    } catch {
      if (epoch === getSessionEpoch()) setQuestions([]);
    }
  }, [sessionId]);

  const refreshHistory = useCallback(async () => {
    if (!sessionId) { setHistory([]); return; }
    const epoch = getSessionEpoch();
    try {
      const response = await getChatQuestionHistory(sessionId, true);
      if (epoch !== getSessionEpoch()) return;
      setHistory(response.code === 200 ? (response.data || []) : []);
    } catch {
      if (epoch === getSessionEpoch()) setHistory([]);
    }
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
    const timer = setInterval(() => { if (!document.hidden) void load(); }, running ? 2500 : 7000);
    const onVisible = () => { if (!document.hidden) void load(); };
    document.addEventListener('visibilitychange', onVisible);
    return () => { disposed = true; clearInterval(timer); document.removeEventListener('visibilitychange', onVisible); };
  }, [refresh, running]);

  useEffect(() => {
    let disposed = false;
    const load = async () => {
      if (disposed) return;
      await refreshHistory();
    };
    void load();
    const timer = setInterval(() => { if (!document.hidden) void load(); }, running ? 5000 : 15000);
    const onVisible = () => { if (!document.hidden) void load(); };
    document.addEventListener('visibilitychange', onVisible);
    return () => { disposed = true; clearInterval(timer); document.removeEventListener('visibilitychange', onVisible); };
  }, [refreshHistory, running]);

  useEffect(() => {
    setQuestions([]);
    setHistory([]);
    setRunEnded(false);
    return () => { setQuestions([]); setHistory([]); };
  }, [sessionId]);

  const decide = useCallback(async (questionId: string, decision: ChatQuestionDecision) => {
    setAnswering(questionId);
    try {
      const response = await decideChatQuestion(questionId, decision);
      if (response.code !== 200) {
        if (response.code === 409 && (response.errorCode ?? response.message) === 'QUESTION_RUN_ENDED') setRunEnded(true);
        return false;
      }
      setRunEnded(false);
      setQuestions(previous => previous.filter(item => item.id !== questionId));
      const resumed = response.data;
      if (resumed?.suspended && sessionId) window.dispatchEvent(new CustomEvent('easyshell:chat-resumed', {
        detail: { sessionId, runId: resumed.resumedRunId ?? null },
      }));
      await Promise.all([refresh(), refreshHistory()]);
      return true;
    } catch {
      return false;
    } finally {
      setAnswering(null);
    }
  }, [refresh, refreshHistory]);

  return { questions, history, answering, runEnded, refresh, decide };
}
