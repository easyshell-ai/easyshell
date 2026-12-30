import { useLayoutEffect, useRef, useState } from 'react';
import { message } from 'antd';
import { useTranslation } from 'react-i18next';
import { saveOpsApprovals, type OpsApprovalSettings } from '../../api/aiOps';
import { getSessionEpoch } from '../../api/request';
import type { AutoApproveLevel } from '../../api/autoApprove';

export type PlanPolicy = {
  planId: number; settings: OpsApprovalSettings; reload: () => void; disabled?: boolean;
};

export function usePlanApprovalSave(policy?: PlanPolicy) {
  const { t } = useTranslation();
  const [saving, setSaving] = useState(false);
  const pending = useRef(false);
  const owner = useRef<number | undefined>(undefined);
  const id = policy?.planId;
  useLayoutEffect(() => {
    owner.current = id;
    return () => { owner.current = undefined; };
  }, [id]);
  const blocked = !policy || policy.disabled || !Number.isSafeInteger(policy.settings.approvalRevision)
    || policy.settings.approvalRevision < 0;
  const epoch = getSessionEpoch();
  const save = async (levels: AutoApproveLevel[]) => {
    const current = () => owner.current === id && epoch === getSessionEpoch();
    if (!policy || !current() || pending.current || blocked) return;
    const { planId, settings: { version, approvalRevision }, reload } = policy;
    pending.current = true;
    setSaving(true);
    try {
      const response = await saveOpsApprovals(planId, { version, approvalRevision, levels });
      if (response.code === 409 || response.code === 412) {
        if (current()) message.warning(t('opsPlanForm.approvalChanged'));
        return;
      }
      if (response.code !== 200) throw new Error();
    } catch {
      if (current()) message.error(t('opsPlanForm.approvalFailed'));
    } finally {
      pending.current = false;
      setSaving(false);
      if (current()) reload();
    }
  };
  return { save, disabled: saving || blocked };
}
