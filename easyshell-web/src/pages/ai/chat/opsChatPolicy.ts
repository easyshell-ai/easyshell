import { createContext, useCallback } from 'react';
import { getOpsIncidentPolicy, type OpsApprovalSettings, type OpsConfigurationSession } from '../../../api/aiOps';
import { getSessionEpoch } from '../../../api/request';
import { useOpsResource } from '../../../hooks/useOpsResource';
import { usePlanApprovalControl, type usePlanApprovalSave } from '../usePlanApprovalSave';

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
  const { action, approval } = usePlanApprovalControl(plan, visit);
  const retry = incident && policy.error ? policy.reload : undefined;
  const summary = policy.data?.incident;
  return {
    planDeleted: policy.data?.planDeleted,
    summary: incident && !policy.stale && sessionId && policy.data?.sessionId === sessionId
      && summary?.sessionId === sessionId && summary.planId === policy.data.planId ? summary : undefined,
    current: plan && { ...plan, ...action },
    loading: !!sessionId && incident && policy.loading,
    approval: approval || retry ? { ...approval, sessionId, retry } : undefined,
  };
}
