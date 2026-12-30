import { useLayoutEffect, useRef, useState } from 'react';
import { message } from 'antd';
import { useTranslation } from 'react-i18next';
import { saveOpsApprovals, type OpsApprovalSettings } from '../../api/aiOps';
import { getSessionEpoch } from '../../api/request';
import type { AutoApproveLevel } from '../../api/autoApprove';

export type PlanPolicy = {
  planId: number; settings: OpsApprovalSettings; reload: () => void; disabled?: boolean;
};

// Removing one risk must not extend an older collector/repair grant to scripts at another risk.
export function nextScriptLevels(levels: AutoApproveLevel[], previous: AutoApproveLevel[] = [], scripts: AutoApproveLevel[] = []) {
  return levels.filter(level => !previous.includes(level) || scripts.includes(level));
}

export function usePlanApprovalSave(policy?: PlanPolicy) {
  const { t } = useTranslation();
  const [saving, setSaving] = useState<ReadonlySet<number>>(() => new Set());
  const pending = useRef(new Set<number>());
  const owner = useRef<PlanPolicy | undefined>(undefined);
  const id = policy?.planId;
  useLayoutEffect(() => {
    owner.current = policy;
    return () => { owner.current = undefined; };
  }, [policy]);
  const blocked = !policy || policy.disabled || !Number.isSafeInteger(policy.settings.approvalRevision)
    || policy.settings.approvalRevision < 0;
  const epoch = getSessionEpoch();
  const save = async (levels: AutoApproveLevel[], scripts?: AutoApproveLevel[]) => {
    const current = () => owner.current?.planId === id && epoch === getSessionEpoch();
    if (!policy || !current() || pending.current.has(policy.planId) || blocked) return;
    const { planId, settings: { version, approvalRevision } } = policy;
    pending.current.add(planId);
    setSaving(new Set(pending.current));
    try {
      const response = await saveOpsApprovals(planId, { version, approvalRevision, levels,
        incidentScriptLevels: scripts ?? nextScriptLevels(levels, policy.settings.levels, policy.settings.incidentScriptLevels) });
      if (response.code === 409 || response.code === 412) {
        if (current()) message.warning(t('opsPlanForm.approvalChanged'));
        return;
      }
      if (response.code !== 200) throw new Error();
    } catch {
      if (current()) message.error(t('opsPlanForm.approvalFailed'));
    } finally {
      pending.current.delete(planId);
      setSaving(new Set(pending.current));
      if (current()) owner.current?.reload();
    }
  };
  return { save, disabled: blocked || (id != null && saving.has(id)) };
}
