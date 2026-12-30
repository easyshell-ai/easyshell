import { useContext, useState, type ReactNode } from 'react';
import { Button, Modal, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { ALL_AUTO_APPROVE_LEVELS } from '../../../hooks/useAutoApprovePolicy';
import { OpsChatPolicy } from './opsChatPolicy';

export default function OpsApprovalExtras({ reviewScript, onAlwaysApprove, loading, approval }: {
  approval: { source?: string | null; sessionId?: string | null; riskLevel?: string | null; opsSession?: string | null };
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
    const scripts = settings.incidentScriptLevels ?? settings.levels;
    if (scripts.includes(level)) {
      return <span role="status" className="ops-risk-enabled">{t('aiOps.planRiskEnabled')}</span>;
    }
    const title = t('aiOps.allowPlanRisk', { level: t(`workspace.autoApprove.risk.${level.toLowerCase()}.label`) });
    const grant = () => {
      const levels = Array.from(new Set([...settings.levels, level]));
      if (scripts.length === settings.levels.length) return save(levels);
      return save(levels, [...scripts, level]);
    };
    return <Review key={`${planId}:${settings.version}:${settings.approvalRevision}:${level}`}
      title={title} hint={t('aiOps.approvalScope')} loading={loading} disabled={disabled}
      reviewScript={reviewScript} confirm={grant} />;
  }
  if (!onAlwaysApprove || script) return null;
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
