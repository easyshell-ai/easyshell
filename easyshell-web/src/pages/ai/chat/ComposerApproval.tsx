import { useState } from 'react';
import { Button, Checkbox, Modal, Segmented, Switch, Tag, Tooltip } from 'antd';
import { DownOutlined, SafetyCertificateOutlined, SettingOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { ALL_AUTO_APPROVE_LEVELS, type AutoApprovePolicy, type AutoApproveRiskLevel } from '../../../hooks/useAutoApprovePolicy';
import approvalLabels from '../../../i18n/approvalScope.json';
import { normalizeLanguage } from '../../../i18n/localeResources';
import { requestSettings } from '../../../utils/settingsNavigation';
import { ComposerPopup } from './ComposerSheet';
import McpAutoApprovalSwitch from './McpAutoApprovalSwitch';
import './chat-workspace.css';

export interface ComposerApprovalProps {
  sessionId?: string | null;
  policy?: AutoApprovePolicy;
  onChange?: (next: AutoApprovePolicy) => void;
  saving?: boolean;
  disabled?: boolean;
  retry?: () => void;
  fixedScope?: {
    label: string;
    hint: string;
    note?: string;
    actions?: { id: string; label: string; onClick: () => void }[];
  };
}

const colors = { LOW: 'success', MEDIUM: 'warning', HIGH: 'error' };

export default function ComposerApproval({
  mobile, allowMcp, sessionId, policy, onChange, saving, disabled = saving, retry, fixedScope,
}: ComposerApprovalProps & { mobile: boolean; allowMcp: boolean }) {
  const { t, i18n } = useTranslation();
  const copy = approvalLabels[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language || 'en-US')];
  const [open, setOpen] = useState(false);
  const title = t('workspace.autoApprove.title');
  if (retry) return <Tooltip title={copy.failed}>
    <button className="workspace-codex-trigger workspace-auto-approve-trigger" type="button" onClick={retry}
      aria-label={`${title} · ${t('common.retry')}`}><SafetyCertificateOutlined /><span>{t('common.retry')}</span></button>
  </Tooltip>;
  if (!policy || !onChange) return null;
  const { enabled, levels, mode } = policy;
  const owner = fixedScope?.label ?? copy.chat;
  const tone = !enabled || !levels.length ? 'off' : levels.includes('HIGH') ? 'high' : levels.includes('MEDIUM') ? 'medium' : 'low';
  const items = ALL_AUTO_APPROVE_LEVELS.map(level => {
    const key = `workspace.autoApprove.risk.${level.toLowerCase()}`;
    return { level, label: t(`${key}.label`), short: t(`${key}.short`), desc: t(`${key}.desc`) };
  });
  const summary = tone === 'off' ? t('workspace.autoApprove.summaryManual')
    : [t('workspace.autoApprove.summaryAuto'), t(mode === 'backend' ? 'workspace.autoApprove.modeServerShort' : 'workspace.autoApprove.modePageShort'),
      items.filter(item => levels.includes(item.level)).map(item => item.short).join('/')].join('·');

  const toggleRiskLevel = (level: AutoApproveRiskLevel, checked: boolean) => {
    const next = checked ? ALL_AUTO_APPROVE_LEVELS.filter(item => item === level || levels.includes(item))
      : levels.filter(item => item !== level);
    onChange({ ...policy, levels: next, enabled: enabled && next.length > 0 });
  };
  const requestModeChange = (next: AutoApprovePolicy['mode']) => {
    if (fixedScope || next === mode) return;
    if (next === 'frontend') return onChange({ ...policy, mode: next });
    Modal.confirm({
      title: t('workspace.autoApprove.serverConfirmTitle'),
      content: <>{sessionId ? copy.chat : copy.draft}<p>{t('workspace.autoApprove.serverConfirmContent')}</p></>,
      centered: mobile,
      okText: t('workspace.autoApprove.serverConfirmOk'),
      cancelText: t('common.cancel'),
      okButtonProps: { danger: true },
      onOk: () => onChange({ ...policy, mode: 'backend', enabled: true }),
    });
  };

  const content = <div className="workspace-auto-approve-popover">
    <div className="workspace-auto-approve-header">
      <span className="workspace-auto-approve-title">
        {!mobile && <SafetyCertificateOutlined />}
        <span>{mobile ? t('workspace.autoApprove.toggle') : title} · {owner}</span>
      </span>
      <Switch size="small" aria-label={t('workspace.autoApprove.toggle')} aria-description={owner}
        checked={enabled} disabled={disabled || (!enabled && !levels.length)} loading={saving}
        onChange={checked => onChange({ ...policy, enabled: checked })} />
    </div>
    <p className="workspace-auto-approve-hint">
      {fixedScope?.hint ?? <>
        {!sessionId && <>{copy.draft}{' '}</>}
        {t(mode === 'backend' ? 'workspace.autoApprove.hintServer' : 'workspace.autoApprove.hintPage')}
      </>}
    </p>
    {!fixedScope && <Segmented block size="small" className="workspace-auto-approve-mode" value={mode}
      disabled={disabled} onChange={requestModeChange} options={[
        { value: 'frontend', label: t('workspace.autoApprove.modePage') },
        { value: 'backend', label: t('workspace.autoApprove.modeServer') },
      ]} />}
    <div className={`workspace-auto-approve-levels${enabled || fixedScope ? '' : ' is-disabled'}`}>
      {items.map(item => (
        <label key={item.level} className="workspace-auto-approve-row">
          <Checkbox value={item.level} checked={levels.includes(item.level)} disabled={(!enabled && !fixedScope) || disabled}
            onChange={e => toggleRiskLevel(item.level, e.target.checked)} />
          <span className="workspace-auto-approve-row-text">
            <span className="workspace-auto-approve-row-head">
              <span>{item.label}</span>
              {!mobile && <Tag color={colors[item.level]} style={{ margin: 0, fontSize: 12, lineHeight: '20px', paddingInline: 6 }}>
                {item.level}
              </Tag>}
            </span>
            <span className="workspace-auto-approve-row-desc">{item.desc}</span>
          </span>
        </label>
      ))}
    </div>
    {fixedScope?.note && <strong className="workspace-auto-approve-hint">{fixedScope.note}</strong>}
    {fixedScope?.actions?.map(action =>
      <Button key={action.id} disabled={disabled} onClick={action.onClick}>{action.label}</Button>)}
    {open && !fixedScope && allowMcp && sessionId && <McpAutoApprovalSwitch sessionId={sessionId} />}
    <div className="workspace-auto-approve-footer">
      <span className="workspace-auto-approve-banned-note">{t('workspace.autoApprove.bannedNote')}</span>
      <Button type="link" size="small" icon={<SettingOutlined />} className="workspace-auto-approve-settings-btn"
        onClick={() => { setOpen(false); requestSettings('security'); }}>
        {t('workspace.autoApprove.openRiskSettings')}
      </Button>
    </div>
  </div>;
  return <ComposerPopup mobile={mobile} title={title} open={open} onOpenChange={setOpen} content={content}>
    <button type="button" className="workspace-codex-trigger workspace-auto-approve-trigger"
      aria-label={title} aria-description={`${owner} · ${summary}`} aria-expanded={open} data-tone={tone}>
      <SafetyCertificateOutlined />
      <span>{summary}</span>
      <DownOutlined className="workspace-codex-chevron" />
    </button>
  </ComposerPopup>;
}
