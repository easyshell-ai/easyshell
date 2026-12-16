import { Alert, Checkbox, Modal, Segmented, Switch } from 'antd';
import { SafetyCertificateOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import HelpTip from '../../components/common/HelpTip';
import { normalizeLanguage } from '../../i18n/localeResources';
import translations from '../../i18n/scanLaunch.json';
import {
  ALL_AUTO_APPROVE_LEVELS,
  type AutoApprovePolicy,
  type AutoApproveRiskLevel,
} from '../../hooks/useAutoApprovePolicy';
import './scan-launch.css';

interface ScanAutoApproveFieldProps {
  policy: AutoApprovePolicy;
  onChange: (next: AutoApprovePolicy) => void;
  disabled?: boolean;
}

export default function ScanAutoApproveField({
  policy,
  onChange,
  disabled = false,
}: ScanAutoApproveFieldProps) {
  const { t, i18n } = useTranslation();
  const copy = translations[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
  const title = copy.approval;

  const toggleRiskLevel = (level: AutoApproveRiskLevel, checked: boolean) => {
    const nextLevels = checked
      ? ALL_AUTO_APPROVE_LEVELS.filter(item => item === level || policy.levels.includes(item))
      : policy.levels.filter(item => item !== level);
    onChange({ ...policy, levels: nextLevels });
  };

  const requestModeChange = (mode: 'frontend' | 'backend') => {
    if (mode === policy.mode) return;
    if (mode === 'frontend') {
      onChange({ ...policy, mode });
      return;
    }
    Modal.confirm({
      title: t('workspace.autoApprove.serverConfirmTitle'),
      content: t('workspace.autoApprove.serverConfirmContent'),
      okText: t('workspace.autoApprove.serverConfirmOk'),
      cancelText: t('common.cancel'),
      okButtonProps: { danger: true },
      onOk: () => onChange({ ...policy, mode: 'backend', enabled: true }),
    });
  };

  return (
    <div className="security-auto-approve" data-enabled={policy.enabled ? 'true' : 'false'}>
      <div className="security-auto-approve-head">
        <span className="security-auto-approve-icon" aria-hidden><SafetyCertificateOutlined /></span>
        <span>{title}</span>
        <HelpTip interactive ariaLabel={t('aiOps.fieldHelp', { field: title })}
          title={<div className="security-launch-help">
            <div>{t('security.invest.launch.approvalScope')}</div>
            <div>{copy.pageHint}</div>
            <div>{t('workspace.autoApprove.hintServer')}</div>
            <div>{t('workspace.autoApprove.bannedNote')}</div>
          </div>} />
        <Switch
          aria-label={t('workspace.autoApprove.toggle')}
          aria-description={title}
          checked={policy.enabled}
          disabled={disabled}
          onChange={enabled => onChange({ ...policy, enabled })}
        />
      </div>

      {policy.enabled && <div className="security-auto-approve-options">
        <Segmented
          block
          value={policy.mode}
          disabled={disabled}
          onChange={value => requestModeChange(value as 'frontend' | 'backend')}
          options={[
            { value: 'frontend', label: t('workspace.autoApprove.modePageShort') },
            { value: 'backend', label: t('workspace.autoApprove.modeServer') },
          ]}
        />
        <div className="security-auto-approve-hint">
          {policy.mode === 'frontend' ? copy.pageHint : t('workspace.autoApprove.hintServer')}
        </div>
        <div className="security-auto-approve-levels">
          {ALL_AUTO_APPROVE_LEVELS.map(level => {
            const label = t(`workspace.autoApprove.risk.${level.toLowerCase()}.label`);
            return <div key={level} className="security-auto-approve-row">
              <Checkbox checked={policy.levels.includes(level)} disabled={disabled}
                onChange={event => toggleRiskLevel(level, event.target.checked)}>{label}</Checkbox>
              <HelpTip interactive ariaLabel={t('aiOps.fieldHelp', { field: label })}
                title={t(`workspace.autoApprove.risk.${level.toLowerCase()}.desc`)} />
            </div>;
          })}
        </div>
        {!policy.levels.length && <Alert showIcon type="warning" title={copy.levels} />}
        {policy.levels.includes('HIGH') && (
          <Alert type="warning" showIcon title={t('workspace.autoApprove.risk.high.desc')} />
        )}
      </div>}
    </div>
  );
}
