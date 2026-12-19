import { useEffect, useRef, useState } from 'react';
import { isAxiosError } from 'axios';
import { useTranslation } from 'react-i18next';
import { useNavigate } from 'react-router-dom';
import { getOpsConfigurationSession, runOpsPlan, switchOpsPlans, type OpsPlan } from '../../api/aiOps';
import { message } from 'antd';
import { setPlanWake } from '../../api/monitor';
import { monitorError } from '../monitor/monitorError';
import { getMe } from '../../api/auth';
import { getSessionEpoch } from '../../api/request';
import { opsSetupChatPath } from '../../router/paths';
import { useAiReadiness } from '../../hooks/useAiReadiness';
import { useOpsResource } from '../../hooks/useOpsResource';
import { operationError } from '../../i18n/visibleError';

export const activePlanStates = new Set(['PENDING', 'QUEUED', 'INITIALIZING', 'STARTING', 'RUNNING', 'WAITING']);

export function usePlanSwitches(reload: () => void) {
  const { t } = useTranslation();
  const pending = useRef(false);
  const [saving, setSaving] = useState<{ id: number; field: 'plan' | 'wake' }>();
  const toggle = async (plan: OpsPlan, field: 'plan' | 'wake') => {
    if (pending.current || (field === 'wake' && !plan.enabled)) return;
    const epoch = getSessionEpoch();
    pending.current = true;
    setSaving({ id: plan.id, field });
    try {
      const result = field === 'plan' ? await switchOpsPlans([plan], !plan.enabled)
        : await setPlanWake(plan.id, plan.wakeVersion, !plan.wakeEnabled, false);
      if (epoch !== getSessionEpoch()) return;
      if (result.code !== 200) message.error(monitorError(t, result, 'aiOps.saveFailed'));
      else if (field === 'plan' && !result.data?.some(item => item.id === plan.id && item.enabled === !plan.enabled)) {
        message.warning(t('listTools.verify'));
      }
    } catch {
      if (epoch === getSessionEpoch()) message.warning(t('listTools.verify'));
    } finally {
      pending.current = false;
      if (epoch === getSessionEpoch()) { setSaving(undefined); reload(); }
    }
  };
  return { saving, toggle };
}

function configurationSessionId(plan: OpsPlan): string | undefined {
  return plan.configuration?.sessionId || plan.initializationSessionId || undefined;
}

export function configurationStatus(plan: OpsPlan): string | undefined {
  const status = plan.status?.toUpperCase();
  return plan.configuration?.status?.toUpperCase()
    || (status && status !== 'READY' && status !== 'DISABLED'
      && (configurationSessionId(plan) || activePlanStates.has(status) || status === 'UNKNOWN') ? status : undefined);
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
    const status = configurationStatus(plan);
    const active = plan.enabled && activePlanStates.has(status ?? '');
    const id = configurationSessionId(plan);
    const permission = permissionIssue(plan);
    if (active || status === 'UNKNOWN') {
      const label = active ? 'aiOps.continueSetup' : 'aiOps.initializationSession';
      return { label, sessionId: id, blocked: permission ?? (id ? undefined : 'aiOps.referenceUnavailable') };
    }
    const label = id && plan.autoConfigure !== false ? 'aiOps.retrySetup' : 'aiOps.aiSetup';
    return { label, blocked: permission ?? startIssue(plan) };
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

  const openSetupSession = (plan: OpsPlan, id = configurationSessionId(plan)) => performSetupAction(plan, async current => {
    if (!id || permissionIssue(plan)) return;
    try {
      const response = await getOpsConfigurationSession(id);
      if (!current()) return;
      if (response.code === 200 && response.data?.planId === plan.id && response.data.planDeleted === false
        && response.data.configuration?.sessionId === id) {
        navigate(opsSetupChatPath(id, plan.id, page, section));
        return;
      }
      setError(operationError(t, response, 'aiOps.referenceUnavailable'));
    } catch {
      if (current()) setError(t('common.requestFailed'));
    }
  });

  const run = async (plan: OpsPlan) => {
    const { blocked, sessionId } = setupAction(plan);
    if (blocked) return;
    if (sessionId) return openSetupSession(plan, sessionId);

    return performSetupAction(plan, async current => {
      const rejected = (code: number | undefined) => code != null && code >= 400 && code < 500 && code !== 408;
      try {
        const response = await runOpsPlan(plan.id, plan.version);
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

      // The latest configuration might belong to a different tab, even at the same plan version.
      if (current()) setError(t('aiOps.setupRequestUnknown'));
    });
  };

  return { run, setupAction, openSetupSession, permissionIssue, runningId, error };
}
