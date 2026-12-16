import { useEffect, useId, useRef, useState } from 'react';
import { Button, Checkbox, Popover, Switch, message } from 'antd';
import { DownOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { saveOpsApprovals, type OpsApprovalSettings } from '../../api/aiOps';
import { getSessionEpoch } from '../../api/request';
import type { AutoApproveLevel } from '../../api/autoApprove';
import { ALL_AUTO_APPROVE_LEVELS } from '../../hooks/useAutoApprovePolicy';
import './ai-ops.css';

type Props = {
  value?: AutoApproveLevel[];
  onChange?: (levels: AutoApproveLevel[]) => void;
  disabled?: boolean;
  inline?: boolean;
};

export function OpsApprovalField({ value = [], onChange, disabled, inline }: Props) {
  const { t } = useTranslation();
  const scopeId = useId();
  const enabled = value.length > 0;
  const title = <span id={scopeId}>{t('workspace.autoApprove.title')} · {t('opsPlanForm.thisPlan')}</span>;
  const label = (level: AutoApproveLevel) => t(`workspace.autoApprove.risk.${level.toLowerCase()}.label`);
  const fields = <div className="ops-approval-options">
    <p>{t('aiOps.approvalScope')}</p>
    <Checkbox.Group value={value} disabled={disabled} onChange={levels => onChange?.(levels)}
      options={ALL_AUTO_APPROVE_LEVELS.map(level => ({ label: label(level), value: level }))} />
  </div>;
  const toggle = <Switch checked={enabled} disabled={disabled} aria-label={t('workspace.autoApprove.toggle')} aria-describedby={scopeId}
    onChange={checked => onChange?.(checked ? ['LOW', 'MEDIUM'] : [])} />;
  if (inline) return <div className="ops-approval-control">
    <Popover trigger="click" placement="bottomRight" content={fields}>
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

export default function OpsAutoApproval({ planId, settings, reload, disabled }: {
  planId: number; settings: OpsApprovalSettings; reload: () => void; disabled?: boolean;
}) {
  const { t } = useTranslation();
  const [saving, setSaving] = useState(false);
  const pending = useRef(false);
  const mounted = useRef(false);
  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);
  const { version, approvalRevision } = settings;
  const blocked = disabled || !Number.isSafeInteger(approvalRevision) || approvalRevision < 0;
  const save = async (levels: AutoApproveLevel[]) => {
    if (pending.current || blocked) return;
    const epoch = getSessionEpoch();
    const current = () => mounted.current && epoch === getSessionEpoch();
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
      if (current()) {
        setSaving(false);
        reload();
      }
    }
  };
  return <OpsApprovalField inline value={settings.levels} disabled={saving || blocked} onChange={save} />;
}
