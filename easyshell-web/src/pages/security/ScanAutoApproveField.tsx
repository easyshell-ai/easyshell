import { Checkbox, Modal, Segmented, Space, Switch, Tag, Typography } from 'antd';
import { SafetyCertificateOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import {
  ALL_AUTO_APPROVE_LEVELS,
  type AutoApprovePolicy,
  type AutoApproveRiskLevel,
} from '../../hooks/useAutoApprovePolicy';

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
  const { t } = useTranslation();

  const riskLevelItems: Array<{
    level: AutoApproveRiskLevel;
    label: string;
    short: string;
    desc: string;
    tagColor: string;
  }> = [
    {
      level: 'LOW',
      label: t('workspace.autoApprove.risk.low.label'),
      short: t('workspace.autoApprove.risk.low.short'),
      desc: t('workspace.autoApprove.risk.low.desc'),
      tagColor: 'success',
    },
    {
      level: 'MEDIUM',
      label: t('workspace.autoApprove.risk.medium.label'),
      short: t('workspace.autoApprove.risk.medium.short'),
      desc: t('workspace.autoApprove.risk.medium.desc'),
      tagColor: 'warning',
    },
    {
      level: 'HIGH',
      label: t('workspace.autoApprove.risk.high.label'),
      short: t('workspace.autoApprove.risk.high.short'),
      desc: t('workspace.autoApprove.risk.high.desc'),
      tagColor: 'error',
    },
  ];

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

  const enabledLevels = policy.levels.filter(level => ALL_AUTO_APPROVE_LEVELS.includes(level));
  const summary = policy.enabled && enabledLevels.length > 0
    ? `${t('workspace.autoApprove.summaryAuto')} · ${policy.mode === 'backend'
      ? t('workspace.autoApprove.modeServerShort')
      : t('workspace.autoApprove.modePageShort')} · ${riskLevelItems
        .filter(item => enabledLevels.includes(item.level))
        .map(item => item.short)
        .join('/')}`
    : t('workspace.autoApprove.summaryManual');

  return (
    <div className="security-auto-approve" data-enabled={policy.enabled ? 'true' : 'false'}>
      <div className="security-auto-approve-head">
        <span className="security-auto-approve-icon"><SafetyCertificateOutlined /></span>
        <span className="security-auto-approve-summary">{summary}</span>
        <Switch
          size="small"
          aria-label={t('workspace.autoApprove.toggle')}
          checked={policy.enabled}
          disabled={disabled}
          onChange={enabled => onChange({ ...policy, enabled })}
        />
      </div>

      <Space orientation="vertical" size={8} style={{ width: '100%', marginTop: 10 }}>
        <Segmented
          block
          size="small"
          value={policy.mode}
          disabled={disabled || !policy.enabled}
          onChange={value => requestModeChange(value as 'frontend' | 'backend')}
          options={[
            { value: 'frontend', label: t('workspace.autoApprove.modePage') },
            { value: 'backend', label: t('workspace.autoApprove.modeServer') },
          ]}
        />
        <Typography.Text type="secondary" className="security-auto-approve-hint">
          {policy.mode === 'backend'
            ? t('workspace.autoApprove.hintServer')
            : t('workspace.autoApprove.hintPage')}
        </Typography.Text>
        <div className={`security-auto-approve-levels${policy.enabled ? '' : ' is-disabled'}`}>
          {riskLevelItems.map(item => (
            <label key={item.level} className="security-auto-approve-row">
              <Checkbox
                checked={policy.levels.includes(item.level)}
                disabled={disabled || !policy.enabled}
                onChange={event => toggleRiskLevel(item.level, event.target.checked)}
              />
              <span className="security-auto-approve-row-text">
                <span className="security-auto-approve-row-head">
                  <span>{item.label}</span>
                  <Tag
                    color={item.tagColor}
                    style={{ margin: 0, fontSize: 12, lineHeight: '16px', paddingInline: 5 }}
                  >
                    {item.level}
                  </Tag>
                </span>
                <span className="security-auto-approve-row-desc">{item.desc}</span>
              </span>
            </label>
          ))}
        </div>
        {policy.enabled && policy.mode === 'backend' && policy.levels.includes('HIGH') && (
          <Typography.Text type="warning" className="security-auto-approve-warning">
            {t('workspace.autoApprove.risk.high.desc')}
          </Typography.Text>
        )}
        <Typography.Text type="secondary" className="security-auto-approve-hint">
          {t('security.invest.launch.autoApproveShared')}
        </Typography.Text>
        <Typography.Text type="secondary" className="security-auto-approve-hint">
          {t('workspace.autoApprove.bannedNote')}
        </Typography.Text>
      </Space>
    </div>
  );
}
