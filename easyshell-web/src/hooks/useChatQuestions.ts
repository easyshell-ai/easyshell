import { useCallback, useEffect, useState } from 'react';
import { decideChatQuestion, getChatQuestions, type ChatQuestion, type ChatQuestionDecision } from '../api/questions';
import { getSessionEpoch } from '../api/request';

/** Server-persisted questions; refresh is GET-only and answers are atomic. */
export function useChatQuestions(sessionId: string | null, running: boolean) {
  const [questions, setQuestions] = useState<ChatQuestion[]>([]);
  const [answering, setAnswering] = useState<string | null>(null);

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

  useEffect(() => {
    let disposed = false;
    let busy = false;
    const load = async () => {
      if (busy || disposed) return;
      busy = true;
      try { await refresh(); } finally { busy = false; }
    };
    void load();
    const timer = setInterval(() => { void load(); }, running ? 2500 : 7000);
    return () => { disposed = true; clearInterval(timer); };
  }, [refresh, running]);

  useEffect(() => {
    setQuestions([]);
    return () => { setQuestions([]); };
  }, [sessionId]);

  const decide = useCallback(async (questionId: string, decision: ChatQuestionDecision) => {
    setAnswering(questionId);
    try {
      const response = await decideChatQuestion(questionId, decision);
      if (response.code !== 200) return false;
      setQuestions(previous => previous.filter(item => item.id !== questionId));
      await refresh();
      return true;
    } catch {
      return false;
    } finally {
      setAnswering(null);
    }
  }, [refresh]);

  return { questions, answering, refresh, decide };
}
