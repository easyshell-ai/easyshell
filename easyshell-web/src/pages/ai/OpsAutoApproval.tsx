import { useRef, useState } from 'react';
import { Button, Checkbox, Popover, Switch, message } from 'antd';
import { DownOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { saveOpsApprovals, type OpsApprovalSettings } from '../../api/aiOps';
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
  const enabled = value.length > 0;
  const label = (level: AutoApproveLevel) => t(`workspace.autoApprove.risk.${level.toLowerCase()}.label`);
  const fields = <div className="ops-approval-options">
    <p>{t('aiOps.approvalScope')}</p>
    <Checkbox.Group value={value} disabled={disabled} onChange={levels => onChange?.(levels)}
      options={ALL_AUTO_APPROVE_LEVELS.map(level => ({ label: label(level), value: level }))} />
  </div>;
  const toggle = <Switch checked={enabled} disabled={disabled} aria-label={t('workspace.autoApprove.toggle')}
    onChange={checked => onChange?.(checked ? ['LOW', 'MEDIUM'] : [])} />;
  if (inline) return <div className="ops-approval-control">
    <Popover trigger="click" placement="bottomRight" content={fields}>
      <Button type="text" size="small" title={enabled ? value.map(label).join(' / ') : undefined}>
        {t('workspace.autoApprove.title')}<DownOutlined aria-hidden />
      </Button>
    </Popover>
    {toggle}
  </div>;
  return <div className="ops-approval-field">
    <div className="ops-work-toolbar">{t('workspace.autoApprove.title')}{toggle}</div>
    {enabled && fields}
  </div>;
}

export default function OpsAutoApproval({ planId, settings, reload, disabled }: {
  planId: number; settings: OpsApprovalSettings; reload: () => void; disabled?: boolean;
}) {
  const { t } = useTranslation();
  const [saving, setSaving] = useState(false);
  const pending = useRef(false);
  const save = async (levels: AutoApproveLevel[]) => {
    if (pending.current || disabled) return;
    pending.current = true;
    setSaving(true);
    try {
      const response = await saveOpsApprovals(planId, { version: settings.version, levels });
      if (response.code !== 200) throw new Error();
    } catch {
      message.error(t('workspace.autoApprove.saveFailed'));
    } finally {
      reload();
      pending.current = false;
      setSaving(false);
    }
  };
  return <OpsApprovalField inline value={settings.levels} disabled={saving || disabled} onChange={save} />;
}
