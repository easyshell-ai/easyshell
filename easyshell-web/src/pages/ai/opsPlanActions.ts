import { useEffect, useRef, useState } from 'react';
import { isAxiosError } from 'axios';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router-dom';
import { getOpsConfigurationSession, getOpsPlan, runOpsPlan, type OpsPlan } from '../../api/aiOps';
import { getMe } from '../../api/auth';
import { getSessionEpoch } from '../../api/request';
import { opsSetupChatPath } from '../../router/paths';
import { useAiReadiness } from '../../hooks/useAiReadiness';
import { useOpsResource } from '../../hooks/useOpsResource';
import { operationError } from '../../i18n/visibleError';

export const activePlanStates = new Set(['PENDING', 'QUEUED', 'INITIALIZING', 'STARTING', 'RUNNING', 'WAITING']);

function configurationSessionId(plan: OpsPlan): string | undefined {
  return plan.configuration?.sessionId || plan.initializationSessionId || undefined;
}

export function configurationStatus(plan: OpsPlan): string | undefined {
  const status = plan.status?.toUpperCase();
  return plan.configuration?.status?.toUpperCase()
    || (status && status !== 'READY' && status !== 'DISABLED'
      && (configurationSessionId(plan) || activePlanStates.has(status)) ? status : undefined);
}

export function newConfigurationSession(previous: OpsPlan | null, plan: OpsPlan): string | undefined {
  if (configurationStatus(plan) === 'CANCELLED') return;
  const id = configurationSessionId(plan);
  return previous && id === configurationSessionId(previous) ? undefined : id;
}

export function planOwnerId(plan: OpsPlan): number | undefined {
  return 'actorId' in plan && typeof plan.actorId === 'number' ? plan.actorId : undefined;
}

export function setupErrorKey(code?: string | null): string {
  switch (code) {
    case 'AI_OPS_PLAN_CHANGED': return 'aiOps.planView.setupCancelled';
    case 'AI_OPS_NO_TARGET_HOSTS': return 'aiOps.planView.setupNoHosts';
    case 'AI_OPS_MODEL_UNAVAILABLE': return 'aiOps.planView.setupNoModel';
    default: return 'aiOps.planView.setupIncomplete';
  }
}

export function useOpsPlanActions(hasPlanOwners: boolean, page = 1, section?: string) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const { readiness } = useAiReadiness();
  const account = useOpsResource(getMe, undefined, hasPlanOwners);
  const [runningId, setRunningId] = useState<number>();
  const [error, setError] = useState('');
  const pending = useRef(false);
  const mounted = useRef(false);
  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);

  const permissionIssue = (plan: OpsPlan) => {
    const owner = planOwnerId(plan);
    if (owner == null) return;
    if (account.loading) return 'common.loading';
    if (account.error || !account.data) return 'resourceIdentity.unavailable';
    if (account.data.id !== owner) return 'errors.ACCESS_DENIED';
  };

  const startIssue = (plan: OpsPlan) => {
    if (!plan.enabled) return 'aiOps.planView.pausedTriggers';
    if (readiness && !readiness.aiEnabled) return 'workspace.aiDisabledTitle';
    if (readiness && !plan.provider && !plan.model && !readiness.chatReady) return 'workspace.aiNotConfiguredTitle';
  };

  const setupAction = (plan: OpsPlan) => {
    const active = plan.enabled && activePlanStates.has(configurationStatus(plan) ?? '');
    const id = configurationSessionId(plan);
    const label = active ? 'aiOps.continueSetup' : id && plan.autoConfigure !== false ? 'aiOps.retrySetup' : 'aiOps.aiSetup';
    const permission = permissionIssue(plan);
    if (permission) return { label, blocked: permission };
    if (active) return { label, sessionId: id, blocked: id ? undefined : 'aiOps.referenceUnavailable' };
    return { label, blocked: startIssue(plan) };
  };

  const performSetupAction = async (plan: OpsPlan, action: (current: () => boolean) => Promise<void>) => {
    if (pending.current) return;
    pending.current = true;
    const epoch = getSessionEpoch();
    setRunningId(plan.id);
    setError('');
    try {
      await action(() => mounted.current && epoch === getSessionEpoch());
    } finally {
      pending.current = false;
      if (mounted.current) setRunningId(undefined);
    }
  };

  const readSetupSession = async (plan: OpsPlan, id: string, current: () => boolean) => {
    try {
      const response = await getOpsConfigurationSession(id);
      if (!current()) return;
      if (response.code === 200 && response.data?.planId === plan.id && !response.data.planDeleted
        && response.data.configuration?.sessionId === id) {
        return response.data;
      }
      setError(operationError(t, response, 'aiOps.referenceUnavailable'));
    } catch {
      if (current()) setError(t('common.requestFailed'));
    }
  };

  const openSetupSession = (plan: OpsPlan, id = configurationSessionId(plan)) => performSetupAction(plan, async current => {
    if (!id || permissionIssue(plan)) return;
    const session = await readSetupSession(plan, id, current);
    if (session && current()) navigate(opsSetupChatPath(id, plan.id, page, section));
  });

  const run = async (plan: OpsPlan) => {
    const { blocked, sessionId } = setupAction(plan);
    if (blocked) return;
    return performSetupAction(plan, async current => {
      if (sessionId) {
        const session = await readSetupSession(plan, sessionId, current);
        if (!session || !current()) return;
        // Older servers leave invalidated starts WAITING but omit approval settings for out-of-scope sessions.
        const status = session.configuration.status.toUpperCase();
        const invalidated = !session.approvals && (status === 'CANCELLED'
          || (plan.version != null && activePlanStates.has(status)));
        if (!invalidated) {
          navigate(opsSetupChatPath(sessionId, plan.id, page, section));
          return;
        }
        const issue = startIssue(plan);
        if (issue) return setError(t(issue));
      }
      const rejected = (code: number | undefined) => code != null && code >= 400 && code < 500 && code !== 408;
      try {
        const response = await runOpsPlan(plan.id);
        if (!current()) return;
        if (response.code === 200 && response.data?.sessionId) {
          navigate(opsSetupChatPath(response.data.sessionId, plan.id, page, section));
          return;
        }
        if (rejected(response.code)) {
          setError(operationError(t, response, 'aiOps.runFailed'));
          return;
        }
      } catch (failure) {
        if (!current()) return;
        const status = isAxiosError(failure) ? failure.response?.status : undefined;
        if (rejected(status)) {
          setError(operationError(t, { code: status }, 'aiOps.runFailed'));
          return;
        }
      }

      // A lost receipt can follow a committed write. Only read the plan to confirm it.
      try {
        const response = await getOpsPlan(plan.id);
        if (!current()) return;
        const confirmed = response.code === 200 && response.data?.id === plan.id
          ? newConfigurationSession(plan, response.data) : undefined;
        if (confirmed) {
          navigate(opsSetupChatPath(confirmed, plan.id, page, section));
          return;
        }
      } catch {
        // A failed confirmation leaves the outcome unknown.
      }
      if (current()) setError(t('aiOps.setupRequestUnknown'));
    });
  };

  return { run, setupAction, openSetupSession, permissionIssue, runningId, error };
}
