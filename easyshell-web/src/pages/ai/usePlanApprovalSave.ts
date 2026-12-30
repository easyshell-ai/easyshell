import { useLayoutEffect, useRef, useState } from 'react';
import { message } from 'antd';
import { useTranslation } from 'react-i18next';
import { saveOpsApprovals, type OpsApprovalSettings } from '../../api/aiOps';
import { getSessionEpoch } from '../../api/request';
import type { AutoApproveLevel } from '../../api/autoApprove';

export type PlanPolicy = {
  planId: number; settings: OpsApprovalSettings; reload: () => void; disabled?: boolean;
};

export const DEFAULT_PLAN_LEVELS: AutoApproveLevel[] = ['LOW', 'MEDIUM'];

export function usePlanApprovalScope(levels: AutoApproveLevel[], scripts?: AutoApproveLevel[]) {
  const { t } = useTranslation();
  const missing = scripts ? levels.filter(level => !scripts.includes(level)) : [];
  const labels = (items: AutoApproveLevel[]) => items.map(level => t(`workspace.autoApprove.risk.${level.toLowerCase()}.label`)).join(' / ');
  return {
    hint: t(missing.length ? 'aiOps.collectionRepairScope' : 'aiOps.approvalScope'),
    scriptScope: missing.length ? `${t('aiOps.incidentScript')}: ${labels(scripts ?? []) || t('workspace.autoApprove.summaryManual')}` : undefined,
    extend: missing.length ? t('aiOps.includeScripts', { levels: labels(missing) }) : undefined,
  };
}

// Removing one risk must not extend an older collector/repair grant to scripts at another risk.
export function nextScriptLevels(levels: AutoApproveLevel[], previous: AutoApproveLevel[] = [], scripts: AutoApproveLevel[] = []) {
  return levels.filter(level => !previous.includes(level) || scripts.includes(level));
}

export function usePlanApprovalSave(policy?: PlanPolicy, visit?: object) {
  const { t } = useTranslation();
  const [saving, setSaving] = useState<ReadonlySet<number>>(() => new Set());
  const [disabledHere, setDisabledHere] = useState<{ epoch: number; planId: number; before: OpsApprovalSettings; visit?: object }>();
  const pending = useRef(new Set<number>());
  const owner = useRef<{ policy: PlanPolicy; visit?: object } | undefined>(undefined);
  const id = policy?.planId;
  useLayoutEffect(() => {
    owner.current = policy && { policy, visit };
    return () => { owner.current = undefined; };
  }, [policy, visit]);
  const blocked = !policy || policy.disabled || !Number.isSafeInteger(policy.settings.approvalRevision)
    || policy.settings.approvalRevision < 0;
  const epoch = getSessionEpoch();
  const save = async (levels: AutoApproveLevel[], scripts?: AutoApproveLevel[]) => {
    const current = () => owner.current?.policy.planId === id && owner.current?.visit === visit && epoch === getSessionEpoch();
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
      if (current() && levels.length === 0 && response.data?.version === version
          && response.data.approvalRevision === approvalRevision + 1 && response.data.levels.length === 0) {
        setDisabledHere({ epoch, planId, before: policy.settings, visit });
      }
    } catch {
      if (current()) message.error(t('opsPlanForm.approvalFailed'));
    } finally {
      pending.current.delete(planId);
      setSaving(new Set(pending.current));
      if (current()) owner.current?.policy.reload();
    }
  };
  // Only the exact off revision acknowledged in this view can restore a previous grant.
  const restore = policy && disabledHere?.epoch === epoch && disabledHere.planId === id && disabledHere.visit === visit
    && disabledHere.before.version === policy.settings.version
    && disabledHere.before.approvalRevision + 1 === policy.settings.approvalRevision
    && policy.settings.levels.length === 0 ? disabledHere.before : undefined;
  return { save, disabled: blocked || (id != null && saving.has(id)), restore };
}
