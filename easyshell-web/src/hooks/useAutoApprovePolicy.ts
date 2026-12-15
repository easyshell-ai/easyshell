import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { getAutoApprovePolicy, saveAutoApprovePolicy } from '../api/autoApprove';
import { getSessionEpoch } from '../api/request';
import { useVerifiedSession, type VerifiedSession } from '../contexts/verifiedSession';

export type AutoApproveRiskLevel = 'LOW' | 'MEDIUM' | 'HIGH';

export interface AutoApprovePolicy {
  enabled: boolean;
  levels: AutoApproveRiskLevel[];
  /** FRONTEND runs only while the owning page is open; BACKEND is persisted and executed by the server. */
  mode: 'frontend' | 'backend';
}

export const AUTO_APPROVE_STORAGE_KEY = 'easyshell-chat-auto-approve';
// The unscoped legacy key has no verifiable owner. Never read or migrate it.
export const autoApproveStorageKey = (userId: number) => `${AUTO_APPROVE_STORAGE_KEY}:user:${userId}`;
export const ALL_AUTO_APPROVE_LEVELS: AutoApproveRiskLevel[] = ['LOW', 'MEDIUM', 'HIGH'];
export const VALID_AUTO_APPROVE_LEVELS = new Set<AutoApproveRiskLevel>(ALL_AUTO_APPROVE_LEVELS);
const manualPolicy: AutoApprovePolicy = { enabled: false, levels: ['LOW', 'MEDIUM'], mode: 'frontend' };

export function sanitizeAutoApprovePolicy(policy: AutoApprovePolicy): AutoApprovePolicy {
  return {
    enabled: policy.enabled === true,
    levels: [...new Set(policy.levels.filter(level => VALID_AUTO_APPROVE_LEVELS.has(level)))],
    mode: policy.enabled === true && policy.mode === 'backend' ? 'backend' : 'frontend',
  };
}

function readStoredAutoApprovePolicy(userId: number): AutoApprovePolicy {
  try {
    const raw = window.localStorage.getItem(autoApproveStorageKey(userId));
    if (!raw) return manualPolicy;
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed?.levels) || (parsed.mode !== 'frontend' && parsed.mode !== 'backend')) return manualPolicy;
    return sanitizeAutoApprovePolicy(parsed);
  } catch {
    return manualPolicy;
  }
}

function writeStoredAutoApprovePolicy(userId: number, policy: AutoApprovePolicy): void {
  try {
    window.localStorage.setItem(autoApproveStorageKey(userId), JSON.stringify(policy));
  } catch {
    // Ignore storage unavailability.
  }
}

interface PolicyQueue {
  session: VerifiedSession;
  saved: AutoApprovePolicy;
  pending: Promise<boolean> | null;
}

/**
 * Shared chat/investigation auto-approve policy. The page policy lives in localStorage;
 * BACKEND mode is also persisted per user on the server so it survives page close.
 */
export function useAutoApprovePolicy(onSaveError?: () => void, enabled = true) {
  const { userId, epoch } = useVerifiedSession() ?? {};
  // Re-enabling a consumer must reconcile again, even in the same login.
  const session = useMemo(() => enabled && userId != null && epoch != null ? { userId, epoch } : null,
    [enabled, userId, epoch]);
  const [snapshot, setSnapshot] = useState<{
    session: VerifiedSession; policy: AutoApprovePolicy; saving: boolean;
  } | null>(null);
  const queueRef = useRef<PolicyQueue | null>(null);
  const onSaveErrorRef = useRef(onSaveError);

  useEffect(() => {
    onSaveErrorRef.current = onSaveError;
  }, [onSaveError]);

  useEffect(() => {
    if (!session || session.epoch !== getSessionEpoch()) return;
    let cancelled = false;
    const load = async () => {
      const response = await getAutoApprovePolicy().catch(() => null);
      if (cancelled || session.epoch !== getSessionEpoch()) return;
      // A failed read can only fall back to this verified user's browser policy.
      let policy = readStoredAutoApprovePolicy(session.userId);
      if (response?.code === 200 && response.data?.mode === 'BACKEND') {
        const levels = Array.isArray(response.data.levels) ? response.data.levels : [];
        policy = sanitizeAutoApprovePolicy({ enabled: true, levels, mode: 'backend' });
        if (!policy.levels.length) policy = manualPolicy;
        writeStoredAutoApprovePolicy(session.userId, policy);
      } else if (response?.code === 200 && policy.mode === 'backend') {
        policy = { ...policy, enabled: false, mode: 'frontend' };
        writeStoredAutoApprovePolicy(session.userId, policy);
      }
      queueRef.current = { session, saved: policy, pending: null };
      setSnapshot({ session, policy, saving: false });
    };
    void load();
    return () => {
      cancelled = true;
      queueRef.current = null;
    };
  }, [session]);

  const setPolicy = useCallback((next: AutoApprovePolicy) => {
    const queue = queueRef.current;
    if (!session || !queue || queue.session !== session || session.epoch !== getSessionEpoch()) return Promise.resolve(false);
    const current = () => queueRef.current === queue && session.epoch === getSessionEpoch();
    const policy = sanitizeAutoApprovePolicy(next);
    // Navigating away during a revocation must not restore the previous page permissions.
    if (queue.saved.enabled && queue.saved.mode === 'frontend') {
      writeStoredAutoApprovePolicy(session.userId, { ...queue.saved, enabled: false });
    }
    setSnapshot({ session, policy, saving: true });

    // Check again at dispatch: a queued write must never use the next login's session.
    const request: Promise<boolean> = (queue.pending ?? Promise.resolve(true)).then(async () => {
      if (!current()) return false;
      try {
        const response = policy.mode === 'backend'
          ? await saveAutoApprovePolicy('BACKEND', policy.levels)
          : await saveAutoApprovePolicy('OFF', []);
        if (!current()) return false;
        if (response.code !== 200) throw new Error('AUTO_APPROVE_SAVE_FAILED');
        queue.saved = policy;
        return true;
      } catch {
        if (current() && queue.pending === request) onSaveErrorRef.current?.();
        return false;
      } finally {
        if (current() && queue.pending === request) {
          queue.pending = null;
          writeStoredAutoApprovePolicy(session.userId, queue.saved);
          setSnapshot({ session, policy: queue.saved, saving: false });
        }
      }
    });
    queue.pending = request;
    return request;
  }, [session]);

  /** Wait for the latest policy save before starting work that depends on it. */
  const flush = useCallback(async (): Promise<boolean> => {
    const queue = queueRef.current;
    if (!session || !queue || queue.session !== session || session.epoch !== getSessionEpoch()) return false;
    let saved = true;
    while (queue.pending && queueRef.current === queue && session.epoch === getSessionEpoch()) saved = await queue.pending;
    return saved && queueRef.current === queue && session.epoch === getSessionEpoch();
  }, [session]);

  // Mask the previous snapshot during the render that changes sessions, before cleanup runs.
  const current = snapshot?.session === session ? snapshot : null;
  return { policy: current?.policy ?? manualPolicy, setPolicy, saving: current?.saving ?? false, flush, ready: !!current };
}
