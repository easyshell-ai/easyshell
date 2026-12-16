import { useState } from 'react';
import { Button, Modal, Tooltip } from 'antd';
import { SafetyCertificateOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import type { useAutoApprovePolicy } from '../../hooks/useAutoApprovePolicy';
import approvalLabels from '../../i18n/approvalScope.json';
import { normalizeLanguage } from '../../i18n/localeResources';
import scanLabels from '../../i18n/scanLaunch.json';
import ScanAutoApproveField from './ScanAutoApproveField';
import './security.css';

/** The protected transcript and the investigation workbench edit the same session. */
export default function ScanApprovalControl({ approvals, disabled }: {
  approvals: ReturnType<typeof useAutoApprovePolicy>;
  disabled?: boolean;
}) {
  const { t, i18n } = useTranslation();
  const language = normalizeLanguage(i18n?.resolvedLanguage || i18n?.language);
  const title = scanLabels[language].approval;
  const [open, setOpen] = useState(false);
  const { ready, saving, policy, failed, reload, setPolicy } = approvals;
  if (failed) return <Tooltip title={approvalLabels[language].failed}>
    <Button size="small" onClick={reload} aria-label={`${title} · ${t('common.retry')}`}>
      {t('workspace.autoApprove.title')} · {t('common.retry')}
    </Button>
  </Tooltip>;
  if (!ready) return null;
  const summary = policy.enabled ? [
    t('workspace.autoApprove.summaryAuto'),
    t(policy.mode === 'backend' ? 'workspace.autoApprove.modeServerShort' : 'workspace.autoApprove.modePageShort'),
    policy.levels.map(level => t(`workspace.autoApprove.risk.${level.toLowerCase()}.short`)).join('/'),
  ].join(' · ') : t('workspace.autoApprove.summaryManual');
  return <>
    <Button size="small" icon={<SafetyCertificateOutlined />} data-testid="security-scan-auto-approve"
      danger={policy.enabled && policy.levels.includes('HIGH')} title={title} aria-label={`${title} · ${summary}`}
      aria-haspopup="dialog" aria-expanded={open} onClick={() => setOpen(true)}
      style={{ maxWidth: '100%', height: 'auto', whiteSpace: 'normal', overflowWrap: 'anywhere' }}>
      {summary}
    </Button>
    <Modal open={open} title={title} footer={null} width={560} destroyOnHidden onCancel={() => setOpen(false)}>
      <ScanAutoApproveField policy={policy} onChange={setPolicy} disabled={disabled || saving} />
    </Modal>
  </>;
}
