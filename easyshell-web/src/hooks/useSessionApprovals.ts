import { useCallback, useEffect, useState } from 'react';
import { approveExecution, getChildChatSessions, getSessionApprovals, rejectExecution, type SessionApproval } from '../api/ai';
import { getSessionEpoch, subscribeSessionEpoch } from '../api/request';

/** Poll the authoritative session approval projection; never infer it from chat bubbles. */
export function useSessionApprovals(sessionId: string | null, running: boolean) {
  const [approvals, setApprovals] = useState<SessionApproval[]>([]);
  const [loading, setLoading] = useState(false);

  const refresh = useCallback(async () => {
    if (!sessionId) { setApprovals([]); return; }
    const epoch = getSessionEpoch();
    try {
      const children = await getChildChatSessions(sessionId);
      if (epoch !== getSessionEpoch()) return;
      const childIds = (children.code === 200 ? children.data || [] : [])
        .map(child => child.id);
      const responses = await Promise.all([
        getSessionApprovals(sessionId),
        ...childIds.map(childId => getSessionApprovals(childId)),
      ]);
      if (epoch !== getSessionEpoch()) return;
      const merged = new Map<string, SessionApproval>();
      for (const response of responses) {
        if (response.code !== 200) continue;
        for (const approval of response.data || []) merged.set(approval.id, approval);
      }
      setApprovals([...merged.values()]);
    } catch {
      if (epoch === getSessionEpoch()) setApprovals([]);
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
    const timer = setInterval(() => { if (!document.hidden) void load(); }, running ? 3000 : 8000);
    const onVisible = () => { if (!document.hidden) void load(); };
    document.addEventListener('visibilitychange', onVisible);
    return () => { disposed = true; clearInterval(timer); document.removeEventListener('visibilitychange', onVisible); };
  }, [refresh, running]);

  useEffect(() => subscribeSessionEpoch(() => { setApprovals([]); }), []);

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

  return { approvals, loading, refresh, approve, reject };
}
