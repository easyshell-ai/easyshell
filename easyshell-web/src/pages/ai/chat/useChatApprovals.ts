import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { message } from 'antd';
import { useTranslation } from 'react-i18next';
import { canReuseRepair, isCollectorApproval } from '../../../api/aiOps';
import { getSessionEpoch } from '../../../api/request';
import type { useAiChat } from '../../../hooks/useAiChat';
import { pageApprovalCandidate, type useAutoApprovePolicy } from '../../../hooks/useAutoApprovePolicy';
import type { useChatSnapshot } from '../../../hooks/useChatSnapshot';
import { projectApprovals, waitingForDecision } from './approvalProjection';
import { approvalRequestFromHistory } from './timeline';
import type { ApprovalRequest } from './types';

type Options = {
  epoch: number;
  chat: Pick<ReturnType<typeof useAiChat>, 'chatView' | 'currentSessionId' | 'pendingApprovals' | 'recordLiveApproval'>;
  snapshot: Pick<ReturnType<typeof useChatSnapshot>, 'approvals' | 'approvalHistory' | 'confirmedApprovals'
    | 'decidingTaskIds' | 'approve' | 'autoApprove' | 'reject'>;
  policy: ReturnType<typeof useAutoApprovePolicy>;
  canDecide: () => boolean;
  planLoading: boolean;
  scriptLevels?: readonly string[];
};

type Decision = 'ONCE' | 'ALWAYS' | 'REJECT' | { version: number };
type Scope = { epoch: number; sessionId: string | null; view: number };

function useApprovalDecisions(scope: Scope, approvals: ApprovalRequest[], { chat, snapshot, canDecide }: Options) {
  const { t } = useTranslation();
  const current = { scope, approvals, live: chat.pendingApprovals, record: chat.recordLiveApproval, snapshot, canDecide };
  const active = useRef<typeof current | null>(null);
  useLayoutEffect(() => {
    active.current = current;
    return () => { active.current = null; };
  });

  const decide = useCallback(async (taskId: string, decision: Decision) => {
    const owner = active.current;
    const visible = () => scope.epoch === getSessionEpoch() && scope === active.current?.scope;
    if (!owner || !visible() || !owner.canDecide()) return;
    const approval = owner.approvals.find(item => item.taskId === taskId);
    if (approval ? approval.status !== 'pending' : !owner.snapshot.approvalHistory.some(item =>
      item.taskId === taskId && approvalRequestFromHistory(item)?.status === 'pending')) return;
    if (decision !== 'REJECT' && approval?.canConfirm !== true) return;
    if (decision === 'ALWAYS' && (!approval || !canReuseRepair(approval))) return;
    const live = owner.live.find(item => item.taskId === taskId && item.status === 'pending');
    const anchor = live && { name: live.description, sessionId: live.sessionId, runId: live.runId };
    const { autoApprove, reject, approve } = owner.snapshot;
    try {
      const result = await (typeof decision === 'object' ? autoApprove(taskId, decision.version, anchor)
        : decision === 'REJECT' ? reject(taskId, anchor)
        : decision === 'ALWAYS' ? approve(taskId, anchor, decision) : approve(taskId, anchor));
      if (!visible()) return;
      if (result.duplicate) return true;
      if (!result.ok) {
        message.error(result.message || t('common.error'));
        return false;
      }
      const status = decision === 'REJECT' ? 'rejected' : 'approved';
      if (live) owner.record(taskId, status, live);
      message.success(t(approval && isCollectorApproval(approval) && status === 'approved'
        ? 'aiOps.collectorApprovedNotice' : `approval.filter.${status}`));
      return true;
    } catch {
      if (!visible()) return;
      message.error(t('common.error'));
      return false;
    }
  }, [scope, t]);
  return {
    decide,
    onApprove: useCallback((id: string) => { void decide(id, 'ONCE'); }, [decide]),
    onAlwaysApprove: useCallback((id: string) => { void decide(id, 'ALWAYS'); }, [decide]),
    onReject: useCallback((id: string) => { void decide(id, 'REJECT'); }, [decide]),
  };
}

const EMPTY_IDS: ReadonlySet<string> = new Set();

function useScopedTaskIds(scope: Scope) {
  const [tasks, setTasks] = useState({ scope, ids: EMPTY_IDS });
  const add = useCallback((id: string) => {
    setTasks(previous => ({ scope, ids: new Set(previous.scope === scope ? previous.ids : []).add(id) }));
  }, [scope]);
  return [tasks.scope === scope ? tasks.ids : EMPTY_IDS, add] as const;
}

// Each pending task has its own deadline. Repeated reads and policy refreshes cannot extend it.
function useDecisionWindow(scope: Scope, waiting: ReadonlySet<string>) {
  const timers = useRef(new Map<string, number>());
  const [elapsed, expire] = useScopedTaskIds(scope);
  useEffect(() => {
    const pending = timers.current;
    return () => {
      pending.forEach(timer => window.clearTimeout(timer));
      pending.clear();
    };
  }, [scope]);
  useEffect(() => {
    const pending = timers.current;
    for (const [id, timer] of pending) {
      if (waiting.has(id)) continue;
      window.clearTimeout(timer);
      pending.delete(id);
    }
    for (const id of waiting) {
      if (pending.has(id) || elapsed.has(id)) continue;
      pending.set(id, window.setTimeout(() => {
        pending.delete(id);
        expire(id);
      }, 1500));
    }
  }, [expire, waiting, elapsed]);
  return elapsed;
}

function useAutomaticDecisions(scope: Scope, candidates: ReadonlySet<string>, decide: ReturnType<typeof useApprovalDecisions>['decide'],
  { policy, snapshot }: Options) {
  const { reload, isCurrent, version } = policy;
  const { decidingTaskIds } = snapshot;
  const attempted = useRef(new Set<string>());
  const [failed, markFailed] = useScopedTaskIds(scope);
  useLayoutEffect(() => { attempted.current.clear(); }, [scope]);
  useEffect(() => {
    if (!candidates.size || version == null || !scope.sessionId) return;
    let cancelled = false;
    queueMicrotask(() => {
      if (cancelled || document.hidden || !isCurrent()) return;
      for (const id of candidates) {
        if (decidingTaskIds.has(id) || attempted.current.has(id)) continue;
        attempted.current.add(id);
        void decide(id, { version }).then(ok => {
          if (ok !== false) return;
          markFailed(id);
          reload();
        });
      }
    });
    return () => { cancelled = true; };
  }, [scope, candidates, version, decidingTaskIds, isCurrent, decide, reload, markFailed]);
  return failed;
}

export function useChatApprovals(options: Options) {
  const { epoch, chat, snapshot, policy, planLoading, scriptLevels } = options;
  const { currentSessionId: sessionId, chatView: view, pendingApprovals: live } = chat;
  const { approvals, approvalHistory: history, confirmedApprovals } = snapshot;
  const scope = useMemo(() => ({ epoch, sessionId, view }), [epoch, sessionId, view]);
  const merged = useMemo(() => projectApprovals(live, approvals, history), [live, approvals, history]);
  const { decide, ...actions } = useApprovalDecisions(scope, merged, options);
  const levels = policy.version != null && policy.ready && !policy.saving && policy.policy.enabled
    && policy.policy.mode === 'frontend' ? policy.policy.levels : undefined;
  const candidates = useMemo(() => {
    if (!levels?.length || !confirmedApprovals?.length) return EMPTY_IDS;
    const risks = new Set(levels);
    const pending = new Set(merged.filter(item => item.status === 'pending').map(item => item.taskId));
    return new Set(confirmedApprovals.filter(item => pending.has(item.id) && pageApprovalCandidate(item, sessionId, risks))
      .map(item => item.id));
  }, [confirmedApprovals, levels, merged, sessionId]);
  const failed = useAutomaticDecisions(scope, candidates, decide, options);
  const waiting = useMemo(() => waitingForDecision(merged, history, {
    sessionId, planLoading, scriptLevels, pagePolicy: !!levels?.length,
  }), [merged, history, sessionId, planLoading, scriptLevels, levels]);
  const elapsed = useDecisionWindow(scope, waiting);

  // Apply the same suppression to all three feeds so history cannot recreate a hidden card.
  const visible = useMemo(() => {
    const hidden = new Set(candidates);
    for (const id of waiting) if (!elapsed.has(id)) hidden.add(id);
    for (const id of failed) hidden.delete(id);
    return {
      visibleApprovals: hidden.size ? merged.filter(item => !hidden.has(item.taskId)) : merged,
      visibleHistory: hidden.size ? history.filter(item => !hidden.has(item.taskId)) : history,
      shellApprovals: hidden.size ? approvals.filter(item => !hidden.has(item.id)) : approvals,
    };
  }, [candidates, waiting, elapsed, failed, merged, history, approvals]);
  return { merged, actions, ...visible };
}
