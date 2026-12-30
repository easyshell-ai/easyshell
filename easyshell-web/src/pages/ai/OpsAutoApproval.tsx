import { useEffect, useId, useRef } from 'react';
import { Checkbox, Switch } from 'antd';
import { useTranslation } from 'react-i18next';
import { DEFAULT_PLAN_LEVELS, usePlanApprovalControl, usePlanApprovalScope, type PlanPolicy } from './usePlanApprovalSave';
import ComposerApproval from './chat/ComposerApproval';
import { useResponsive } from '../../hooks/useResponsive';
import type { AutoApproveLevel } from '../../api/autoApprove';
import { ALL_AUTO_APPROVE_LEVELS } from '../../hooks/useAutoApprovePolicy';
import './ai-ops.css';

type Props = {
  value?: AutoApproveLevel[];
  scriptLevels: AutoApproveLevel[];
  onChange?: (levels: AutoApproveLevel[]) => void;
  disabled?: boolean;
};

export function OpsApprovalField({ value = [], scriptLevels, onChange, disabled }: Props) {
  const { t } = useTranslation();
  const scopeId = useId();
  const previous = useRef(DEFAULT_PLAN_LEVELS);
  useEffect(() => {
    if (value.length) previous.current = value;
  }, [value]);
  const enabled = value.length > 0;
  const title = <span id={scopeId}>{t('workspace.autoApprove.title')} · {t('opsPlanForm.thisPlan')}</span>;
  const label = (level: AutoApproveLevel) => t(`workspace.autoApprove.risk.${level.toLowerCase()}.label`);
  const scope = usePlanApprovalScope(value, scriptLevels);
  const fields = <div className="ops-approval-options">
    <p>{scope.hint}</p>
    <Checkbox.Group value={value} disabled={disabled} onChange={levels => onChange?.(levels)}
      options={ALL_AUTO_APPROVE_LEVELS.map(level => ({ label: label(level), value: level }))} />
    {scope.scriptScope && <strong>{scope.scriptScope}</strong>}
  </div>;
  const toggle = <Switch checked={enabled} disabled={disabled} aria-label={t('workspace.autoApprove.toggle')} aria-describedby={scopeId}
    onChange={checked => onChange?.(checked ? previous.current : [])} />;
  return <div className="ops-approval-field">
    <div className="ops-work-toolbar">{title}{toggle}</div>
    <small>{t('opsPlanForm.approvalScope')}</small>
    {enabled && fields}
  </div>;
}

export default function OpsAutoApproval(props: PlanPolicy) {
  const { isMobile } = useResponsive();
  const { approval } = usePlanApprovalControl(props);
  return <ComposerApproval key={props.planId} {...approval} mobile={isMobile} allowMcp={false} />;
}
