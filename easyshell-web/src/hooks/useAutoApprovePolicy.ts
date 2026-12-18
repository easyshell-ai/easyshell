import { useCallback, useLayoutEffect, useMemo, useRef, useState } from 'react';
import {
  getAutoApprovePolicy, saveAutoApprovePolicy, getMcpAutoApproval, saveMcpAutoApproval,
  type AutoApproveLevel, type AutoApprovePolicyVO, type AutoApproveRequest, type McpAutoApproval,
} from '../api/autoApprove';
import { getSessionEpoch } from '../api/request';
import { useVerifiedSession } from '../contexts/verifiedSession';
import type { SessionApproval } from '../api/ai';
import type { ApiResponse } from '../types';

export type AutoApproveRiskLevel = AutoApproveLevel;
export interface AutoApprovePolicy {
  enabled: boolean;
  levels: AutoApproveLevel[];
  mode: 'frontend' | 'backend';
}

export const ALL_AUTO_APPROVE_LEVELS: AutoApproveLevel[] = ['LOW', 'MEDIUM', 'HIGH'];
const manualPolicy: AutoApprovePolicy = { enabled: false, levels: ['LOW', 'MEDIUM'], mode: 'frontend' };
const off: AutoApproveRequest = { mode: 'OFF', levels: [] };

/** Initial consent is part of creation, never a separate write or an inherited version. */
export function approvalRequest(policy: AutoApprovePolicy): AutoApproveRequest | undefined {
  if (!policy.enabled || !policy.levels.length) return undefined;
  return { mode: policy.mode === 'backend' ? 'BACKEND' : 'FRONTEND', levels: [...policy.levels] };
}

/** Child tasks and dedicated business confirmations are manual even when shown alongside the chat. */
export function pageApprovalCandidate(item: SessionApproval, sessionId: string | null, levels: ReadonlySet<string>) {
  return !!sessionId && item.sessionId === sessionId && !!item.id && item.canConfirm === true
    && item.approvalStatus?.toLowerCase() === 'pending' && !item.dispatchedTaskId && !item.eligible
    && !item.opsSession && (!item.source || item.source === 'ai_auto')
    && (!item.confirmationStatus || item.confirmationStatus.toLowerCase() === 'pending')
    && (!item.expiresAt || Date.parse(item.expiresAt) > Date.now())
    && levels.has(item.riskLevel?.toUpperCase() ?? '');
}

type Scope = { userId: number; epoch: number; sessionId?: string | null; view?: number | string };
type Setting<T> = { scope: Scope; data?: T; saving?: boolean; failed?: boolean };
interface ApprovalApi<T extends { version: number }> {
  read: (id: string) => Promise<ApiResponse<T>>;
  write: (id: string, value: T) => Promise<ApiResponse<T>>;
  valid: (value: T, writing?: boolean) => boolean;
  draft?: T;
}

const riskApi: ApprovalApi<AutoApprovePolicyVO> = {
  read: getAutoApprovePolicy,
  write: saveAutoApprovePolicy,
  draft: { ...off, version: 0 },
  valid: (value, writing) => {
    if (!Array.isArray(value.levels) || !value.levels.every(level => ALL_AUTO_APPROVE_LEVELS.includes(level))) return false;
    if (value.mode === 'OFF') return true;
    return (value.mode === 'FRONTEND' || value.mode === 'BACKEND') && (!!writing || value.version > 0)
      && value.levels.length > 0;
  },
};

const mcpApi: ApprovalApi<McpAutoApproval> = {
  read: id => getMcpAutoApproval(id),
  write: (id, value) => saveMcpAutoApproval(id, value),
  valid: (value, writing) => typeof value.enabled === 'boolean' && (!value.enabled || !!writing || value.version > 0),
};

/** A callback can act only on the exact read it was rendered with, including after A → B → A. */
function useScopedSetting<T extends { version: number }>(
  api: ApprovalApi<T>, enabled: boolean, sessionId?: string | null, view?: Scope['view'], onError?: () => void,
) {
  const { userId, epoch } = useVerifiedSession() ?? {};
  const scope = useMemo(() => enabled && userId != null && epoch != null && (sessionId || api.draft)
    ? { userId, epoch, sessionId, view } : null, [api, enabled, userId, epoch, sessionId, view]);
  const draft = useMemo(() => scope && !scope.sessionId ? { scope, data: api.draft } : undefined, [api, scope]);
  const [snapshot, setSnapshot] = useState<Setting<T>>();
  const active = useRef<Setting<T> | undefined>(undefined);
  const publish = useCallback((next: Setting<T>) => {
    active.current = next;
    setSnapshot(next);
  }, []);
  const read = useCallback(async (reading: Setting<T>) => {
    const { scope } = reading;
    if (!scope.sessionId || scope.epoch !== getSessionEpoch()) return;
    const result = await api.read(scope.sessionId).catch(() => null);
    if (active.current !== reading || scope.epoch !== getSessionEpoch()) return;
    const value = result?.data;
    if (result?.code === 200 && value && Number.isSafeInteger(value.version) && value.version >= 0 && api.valid(value)) {
      publish({ scope, data: value });
    } else {
      publish({ scope, failed: true });
    }
  }, [api, publish]);

  const refresh = useCallback(() => {
    if (!scope?.sessionId || scope.epoch !== getSessionEpoch() || active.current?.saving) return;
    const reading = { scope };
    publish(reading);
    void read(reading);
  }, [scope, publish, read]);

  useLayoutEffect(() => {
    if (!scope) return;
    active.current = draft ?? { scope };
    const resume = () => { if (!document.hidden) refresh(); };
    if (scope.sessionId) {
      void read(active.current);
      document.addEventListener('visibilitychange', resume);
    }
    return () => {
      document.removeEventListener('visibilitychange', resume);
      active.current = undefined;
    };
  }, [scope, draft, read, refresh]);

  const current: Setting<T> | undefined = snapshot?.scope === scope ? snapshot : draft;
  const isCurrent = useCallback(() => !!current && current === active.current && !current.saving
    && current.scope.epoch === getSessionEpoch(), [current]);
  const reload = useCallback(() => { if (isCurrent()) refresh(); }, [isCurrent, refresh]);
  const save = useCallback(async (value: T) => {
    if (!current?.data || !isCurrent()) return false;
    const { scope, data } = current;
    if (!scope.sessionId) {
      publish({ scope, data: value });
      return true;
    }
    if (value.version !== data.version || !api.valid(value, true)) return false;
    const saving = { scope, data, saving: true };
    publish(saving);
    const result = await api.write(scope.sessionId, value).catch(() => null);
    if (active.current !== saving || scope.epoch !== getSessionEpoch()) return false;
    const saved = result?.data;
    if (result?.code !== 200 || !saved || !Number.isSafeInteger(saved.version)
      || saved.version <= data.version || !api.valid(saved)) {
      // The write may have committed, or another tab revoked consent. Require a fresh read.
      publish({ scope, failed: true });
      onError?.();
      return false;
    }
    publish({ scope, data: saved });
    return true;
  }, [api, current, isCurrent, onError, publish]);
  return { data: current?.data, saving: !!current?.saving, failed: !!current?.failed, reload, save, isCurrent };
}

export function useMcpApproval(sessionId: string) {
  return useScopedSetting(mcpApi, !!sessionId, sessionId);
}

export function useAutoApprovePolicy(onError?: () => void, enabled = true, sessionId?: string | null, view?: Scope['view']) {
  const { data, save, ...state } = useScopedSetting(riskApi, enabled, sessionId, view, onError);
  const policy = useMemo<AutoApprovePolicy>(() => !data || data.mode === 'OFF' ? manualPolicy : {
    enabled: true, levels: data.levels, mode: data.mode === 'BACKEND' ? 'backend' : 'frontend',
  }, [data]);
  const setPolicy = useCallback((next: AutoApprovePolicy) => save({
    ...(!sessionId && next.enabled ? { mode: next.mode === 'backend' ? 'BACKEND' : 'FRONTEND', levels: next.levels }
      : approvalRequest(next) ?? off),
    version: data?.version ?? 0,
  }), [data, save, sessionId]);
  return { ...state, policy, setPolicy, ready: !!data, version: sessionId ? data?.version : undefined };
}
