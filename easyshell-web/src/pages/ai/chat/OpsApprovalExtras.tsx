import { useContext, useId, useState, type ReactNode } from 'react';
import { Button, Modal, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { canReuseRepair, type RepairReuse, type RepairReuseBlock } from '../../../api/aiOps';
import { ALL_AUTO_APPROVE_LEVELS } from '../../../hooks/useAutoApprovePolicy';
import { OpsChatPolicy } from './opsChatPolicy';

type Repair = RepairReuse & { source?: string | null };

const reasons: Record<RepairReuseBlock, string> = {
  RISK_NOT_REUSABLE: 'aiOps.repairReuseBlock.RISK_NOT_REUSABLE',
  INDEPENDENT_CAUSE_REQUIRED: 'aiOps.repairReuseBlock.INDEPENDENT_CAUSE_REQUIRED',
  SCOPE_CHANGED: 'aiOps.repairReuseBlock.SCOPE_CHANGED',
};

export function RepairReuseReason({ approval, pending = false }: { approval: Repair; pending?: boolean }) {
  const { t } = useTranslation();
  const id = useId();
  const block = approval.repairReuseBlock;
  if (approval.source !== 'ai_ops' || !block || !Object.hasOwn(reasons, block)) return null;
  return <>
    {pending && <Button disabled aria-describedby={id}>{t('aiOps.alwaysAllow')}</Button>}
    <div id={id} className="ops-reuse-reason">{t(reasons[block])}</div>
  </>;
}

export default function OpsApprovalExtras({ reviewScript, onAlwaysApprove, loading, approval }: {
  approval: Repair & { sessionId?: string | null; riskLevel?: string | null; opsSession?: string | null };
  reviewScript: (onReady: (ready: boolean) => void) => ReactNode;
  onAlwaysApprove?: () => void;
  loading: boolean;
}) {
  const { t } = useTranslation();
  const policy = useContext(OpsChatPolicy);
  const level = ALL_AUTO_APPROVE_LEVELS.find(item => item === approval.riskLevel);
  const script = approval.source === 'ai_auto' && approval.opsSession === 'INCIDENT';
  if (script && policy && policy.sessionId === approval.sessionId && level) {
    const { settings, planId, disabled, save } = policy;
    const scripts = settings.incidentScriptLevels ?? [];
    if (scripts.includes(level)) {
      return <span role="status" className="ops-risk-enabled">{t('aiOps.planRiskEnabled')}</span>;
    }
    const title = t('aiOps.allowPlanRisk', { level: t(`workspace.autoApprove.risk.${level.toLowerCase()}.label`) });
    const grant = () => {
      const levels = Array.from(new Set([...settings.levels, level]));
      return save(levels, [...scripts, level]);
    };
    return <Review key={`${planId}:${settings.version}:${settings.approvalRevision}:${level}`}
      title={title} hint={t('aiOps.approvalScope')} loading={loading} disabled={disabled}
      reviewScript={reviewScript} confirm={grant} />;
  }
  if (!canReuseRepair(approval)) return <RepairReuseReason approval={approval} pending />;
  if (!onAlwaysApprove) return null;
  return <Review title={t('aiOps.alwaysAllow')} hint={t('aiOps.alwaysAllowHint')} loading={loading}
    reviewScript={reviewScript} confirm={onAlwaysApprove} />;
}

function Review({ title, hint, reviewScript, confirm, loading, disabled }: {
  title: string; hint: string; loading: boolean; disabled?: boolean;
  reviewScript: (onReady: (ready: boolean) => void) => ReactNode;
  confirm: () => void;
}) {
  const { t } = useTranslation();
  const [reviewing, setReviewing] = useState(false);
  const [scriptReady, setScriptReady] = useState(false);
  return <>
    <Button onClick={() => { setScriptReady(false); setReviewing(true); }} loading={loading}
      disabled={disabled} aria-description={hint}>
      {title}
    </Button>
    {reviewing && <Modal open className="ops-editor" title={title}
      okText={t('common.confirm')} okButtonProps={{ disabled: disabled || !scriptReady }} confirmLoading={loading} onCancel={() => setReviewing(false)}
      onOk={() => { if (scriptReady && !loading && !disabled) { setReviewing(false); confirm(); } }} width="min(560px, calc(100vw - 24px))">
      <div className="ops-stack">
        <Typography.Paragraph>{hint}</Typography.Paragraph>
        {reviewScript(setScriptReady)}
      </div>
    </Modal>}
  </>;
}
