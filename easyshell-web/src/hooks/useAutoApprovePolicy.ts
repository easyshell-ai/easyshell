import { useCallback, useEffect, useRef, useState } from 'react';
import { getAutoApprovePolicy, saveAutoApprovePolicy } from '../api/autoApprove';

export type AutoApproveRiskLevel = 'LOW' | 'MEDIUM' | 'HIGH';

export interface AutoApprovePolicy {
  enabled: boolean;
  levels: AutoApproveRiskLevel[];
  /** FRONTEND runs only while the owning page is open; BACKEND is persisted and executed by the server. */
  mode: 'frontend' | 'backend';
}

export const AUTO_APPROVE_STORAGE_KEY = 'easyshell-chat-auto-approve';
export const ALL_AUTO_APPROVE_LEVELS: AutoApproveRiskLevel[] = ['LOW', 'MEDIUM', 'HIGH'];
export const VALID_AUTO_APPROVE_LEVELS = new Set<AutoApproveRiskLevel>(ALL_AUTO_APPROVE_LEVELS);

export function sanitizeAutoApprovePolicy(policy: AutoApprovePolicy): AutoApprovePolicy {
  return {
    enabled: policy.enabled === true,
    levels: [...new Set(policy.levels.filter(level => VALID_AUTO_APPROVE_LEVELS.has(level)))],
    mode: policy.enabled && policy.mode === 'backend' ? 'backend' : 'frontend',
  };
}

export function readStoredAutoApprovePolicy(): AutoApprovePolicy {
  try {
    const raw = window.localStorage.getItem(AUTO_APPROVE_STORAGE_KEY);
    if (!raw) return { enabled: false, levels: ['LOW', 'MEDIUM'], mode: 'frontend' };
    const parsed = JSON.parse(raw) as { enabled?: unknown; levels?: unknown; mode?: unknown };
    const levels: AutoApproveRiskLevel[] = Array.isArray(parsed?.levels)
      ? [...new Set(parsed.levels.filter(
          (item): item is AutoApproveRiskLevel =>
            typeof item === 'string' && VALID_AUTO_APPROVE_LEVELS.has(item as AutoApproveRiskLevel),
        ))]
      : ['LOW', 'MEDIUM'];
    return {
      enabled: parsed?.enabled === true,
      levels,
      mode: parsed?.mode === 'backend' ? 'backend' : 'frontend',
    };
  } catch {
    return { enabled: false, levels: ['LOW', 'MEDIUM'], mode: 'frontend' };
  }
}

export function writeStoredAutoApprovePolicy(policy: AutoApprovePolicy): void {
  try {
    window.localStorage.setItem(AUTO_APPROVE_STORAGE_KEY, JSON.stringify({
      enabled: policy.enabled,
      levels: policy.levels,
      mode: policy.mode,
    }));
  } catch {
    // Ignore storage unavailability.
  }
}

/**
 * Shared chat/investigation auto-approve policy. The page policy lives in localStorage;
 * BACKEND mode is also persisted per user on the server so it survives page close.
 */
export function useAutoApprovePolicy(onSaveError?: () => void) {
  const [policy, setPolicyState] = useState<AutoApprovePolicy>(readStoredAutoApprovePolicy);
  const [saving, setSaving] = useState(false);
  const [ready, setReady] = useState(false);
  const policyRef = useRef(policy);
  const lastSavedRef = useRef(policy);
  const pendingSaveRef = useRef<Promise<boolean> | null>(null);
  const saveVersionRef = useRef(0);
  const touchedRef = useRef(false);
  const onSaveErrorRef = useRef(onSaveError);

  useEffect(() => {
    policyRef.current = policy;
  }, [policy]);

  useEffect(() => {
    onSaveErrorRef.current = onSaveError;
  }, [onSaveError]);

  useEffect(() => {
    let cancelled = false;
    getAutoApprovePolicy().then(response => {
      if (cancelled || response.code !== 200 || touchedRef.current) return;
      if (response.data?.mode === 'BACKEND') {
        const levels = (response.data.levels || []).filter(
          (level): level is AutoApproveRiskLevel =>
            VALID_AUTO_APPROVE_LEVELS.has(level as AutoApproveRiskLevel),
        );
        if (levels.length === 0) return;
        const next: AutoApprovePolicy = { enabled: true, levels, mode: 'backend' };
        policyRef.current = next;
        lastSavedRef.current = next;
        setPolicyState(next);
        writeStoredAutoApprovePolicy(next);
        return;
      }
      if (policyRef.current.mode === 'backend') {
        // The server no longer has a backend policy; never keep showing a page-only
        // "server" mode in this browser.
        const next: AutoApprovePolicy = {
          ...policyRef.current,
          enabled: false,
          mode: 'frontend',
        };
        policyRef.current = next;
        lastSavedRef.current = next;
        setPolicyState(next);
        writeStoredAutoApprovePolicy(next);
      }
    }).catch(() => {
      // Keep the locally stored page-only policy when the server is unavailable.
    }).finally(() => {
      // Auto-approval must not run on a stale local policy while the server policy
      // is still being reconciled. A failed read still unlocks the local fallback.
      if (!cancelled) setReady(true);
    });
    return () => { cancelled = true; };
  }, []);

  const setPolicy = useCallback((next: AutoApprovePolicy) => {
    const sanitized = sanitizeAutoApprovePolicy(next);
    const version = ++saveVersionRef.current;
    touchedRef.current = true;
    policyRef.current = sanitized;
    setPolicyState(sanitized);
    writeStoredAutoApprovePolicy(sanitized);
    setSaving(true);

    const serverMode = sanitized.enabled && sanitized.mode === 'backend' ? 'BACKEND' : 'OFF';
    const serverLevels = serverMode === 'BACKEND' ? sanitized.levels : [];
    // Serialize writes so a fast OFF/ON switch cannot finish out of order and leave
    // the server on an older policy than the page shows.
    const request: Promise<boolean> = (pendingSaveRef.current ?? Promise.resolve(true))
      .then(() => saveAutoApprovePolicy(serverMode, serverLevels))
      .then(response => {
        if (response.code !== 200) throw new Error(response.message || 'AUTO_APPROVE_SAVE_FAILED');
        lastSavedRef.current = sanitized;
        return true;
      })
      .catch(() => {
        if (saveVersionRef.current === version) {
          const fallback = lastSavedRef.current;
          policyRef.current = fallback;
          setPolicyState(fallback);
          writeStoredAutoApprovePolicy(fallback);
          onSaveErrorRef.current?.();
        }
        return false;
      })
      .finally(() => {
        if (saveVersionRef.current !== version) return;
        if (pendingSaveRef.current === request) pendingSaveRef.current = null;
        setSaving(false);
      });
    pendingSaveRef.current = request;
    return request;
  }, []);

  /** Wait for the latest policy save before starting work that depends on it. */
  const flush = useCallback(async (): Promise<boolean> => {
    const pending = pendingSaveRef.current;
    return pending ? pending : true;
  }, []);

  return { policy, setPolicy, saving, flush, ready };
}
