import { useEffect, useId, useRef, useState } from 'react';
import { Button, Checkbox, Popover, Switch } from 'antd';
import { DownOutlined, SafetyCertificateOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { usePlanApprovalSave, type PlanPolicy } from './usePlanApprovalSave';
import { ComposerSheet } from './chat/ComposerSheet';
import { useResponsive } from '../../hooks/useResponsive';
import type { AutoApproveLevel } from '../../api/autoApprove';
import { ALL_AUTO_APPROVE_LEVELS } from '../../hooks/useAutoApprovePolicy';
import './ai-ops.css';

type Props = {
  value?: AutoApproveLevel[];
  onChange?: (levels: AutoApproveLevel[]) => void;
  disabled?: boolean;
  inline?: boolean;
  composer?: boolean;
};

export function OpsApprovalField({ value = [], onChange, disabled, inline, composer }: Props) {
  const { t } = useTranslation();
  const scopeId = useId();
  const { isMobile } = useResponsive();
  const [open, setOpen] = useState(false);
  const previous = useRef<AutoApproveLevel[]>(['LOW', 'MEDIUM']);
  useEffect(() => {
    if (value.length) previous.current = value;
  }, [value]);
  const enabled = value.length > 0;
  const title = <span id={scopeId}>{t('workspace.autoApprove.title')} · {t('opsPlanForm.thisPlan')}
    {composer && enabled && ` · ${value.map(level => t(`workspace.autoApprove.risk.${level.toLowerCase()}.short`)).join('/')}`}</span>;
  const label = (level: AutoApproveLevel) => t(`workspace.autoApprove.risk.${level.toLowerCase()}.label`);
  const fields = <div className="ops-approval-options">
    <p>{t('aiOps.approvalScope')}</p>
    <Checkbox.Group value={value} disabled={disabled} onChange={levels => onChange?.(levels)}
      options={ALL_AUTO_APPROVE_LEVELS.map(level => ({ label: label(level), value: level }))} />
  </div>;
  const toggle = <Switch checked={enabled} disabled={disabled} aria-label={t('workspace.autoApprove.toggle')} aria-describedby={scopeId}
    onChange={checked => onChange?.(checked ? previous.current : [])} />;
  if (inline && isMobile) return <div className="ops-approval-control">
    <Button size="small" type="text" onClick={() => setOpen(true)} aria-expanded={open} aria-haspopup="dialog"
      aria-label={t('workspace.autoApprove.title')} aria-description={value.map(label).join(' / ')}
      className={composer ? 'ops-approval-compact' : undefined} aria-pressed={enabled}>
      {composer ? <SafetyCertificateOutlined aria-hidden /> : <>{title}<DownOutlined aria-hidden /></>}
    </Button>
    {!composer && toggle}
    <ComposerSheet title={`${t('workspace.autoApprove.title')} · ${t('opsPlanForm.thisPlan')}`}
      open={open} onClose={() => setOpen(false)} compact>
      {composer && <div className="ops-work-toolbar"><span id={scopeId}>{t('workspace.autoApprove.toggle')}</span>{toggle}</div>}
      {fields}
    </ComposerSheet>
  </div>;
  if (inline) return <div className="ops-approval-control">
    <Popover trigger="click" placement={composer ? 'top' : 'bottomRight'} content={fields} open={open} onOpenChange={setOpen}>
      <Button type="text" size="small" title={enabled ? value.map(label).join(' / ') : undefined}>
        {title}<DownOutlined aria-hidden />
      </Button>
    </Popover>
    {toggle}
  </div>;
  return <div className="ops-approval-field">
    <div className="ops-work-toolbar">{title}{toggle}</div>
    <small>{t('opsPlanForm.approvalScope')}</small>
    {enabled && fields}
  </div>;
}

export default function OpsAutoApproval(props: PlanPolicy) {
  const { save, disabled } = usePlanApprovalSave(props);
  return <OpsApprovalField key={props.planId} inline value={props.settings.levels} disabled={disabled} onChange={save} />;
}
