import { createContext, useCallback } from 'react';
import { useTranslation } from 'react-i18next';
import { getOpsIncidentPolicy, type OpsApprovalSettings, type OpsConfigurationSession } from '../../../api/aiOps';
import { getSessionEpoch } from '../../../api/request';
import { useOpsResource } from '../../../hooks/useOpsResource';
import { DEFAULT_PLAN_LEVELS, usePlanApprovalSave, usePlanApprovalScope } from '../usePlanApprovalSave';
import type { ComposerApprovalProps } from './ComposerApproval';

type Policy = Pick<ReturnType<typeof usePlanApprovalSave>, 'save' | 'disabled'> & {
  sessionId: string;
  planId: number;
  settings: OpsApprovalSettings;
};

export const OpsChatPolicy = createContext<Policy | undefined>(undefined);

export function useOpsChatPolicy(sessionId: string | null, incident: boolean, epoch: number, disabled: boolean,
  setup: { context?: OpsConfigurationSession; error: boolean; reload: () => void }, visit: object) {
  const load = useCallback(() => {
    if (!sessionId || getSessionEpoch() !== epoch) throw new Error('Session changed');
    return getOpsIncidentPolicy(sessionId);
  }, [sessionId, epoch]);
  const policy = useOpsResource(load, 5000, !!sessionId && incident);
  const data = incident ? (policy.data?.sessionId === sessionId ? policy.data : undefined)
    : setup.context?.configuration.sessionId === sessionId && !setup.context.planDeleted ? setup.context : undefined;
  const resource = incident ? policy : setup;
  const plan = sessionId && data?.approvals ? {
    sessionId, planId: data.planId, settings: data.approvals, reload: resource.reload,
    disabled: disabled || resource.error || (incident && policy.refreshing),
  } : undefined;
  const action = usePlanApprovalSave(plan, visit);
  const { t } = useTranslation();
  const levels = plan?.settings.levels ?? [];
  const scope = usePlanApprovalScope(levels, plan?.settings.incidentScriptLevels ?? []);
  const retry = incident && policy.error ? policy.reload : undefined;
  const approval: ComposerApprovalProps | undefined = plan ? {
    sessionId, disabled: action.disabled, retry,
    policy: { mode: 'backend', levels, enabled: levels.length > 0 },
    fixedScope: {
      label: t('opsPlanForm.thisPlan'), hint: scope.hint, note: scope.scriptScope,
      action: scope.extend ? { label: scope.extend, onClick: () => action.save(levels, levels) } : undefined,
    },
    onChange: next => {
      if (!next.enabled) return action.save([]);
      if (levels.length) return action.save(next.levels);
      if (action.restore) return action.save(action.restore.levels, action.restore.incidentScriptLevels ?? []);
      return action.save(DEFAULT_PLAN_LEVELS);
    },
  } : retry ? { sessionId, retry } : undefined;
  return {
    current: plan && { ...plan, ...action },
    loading: !!sessionId && incident && policy.loading,
    approval,
  };
}
