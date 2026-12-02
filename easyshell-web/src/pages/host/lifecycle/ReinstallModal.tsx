import { useState } from 'react';
import { Alert, Button, Modal, Space, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import type { HostBootstrapSession } from '../../../types';
import { reinstallHostAgent } from '../../../api/agentLifecycle';
import type { LifecycleHost } from './actionAvailability';
import CommandResult from './CommandResult';

interface Props {
  open: boolean;
  host: LifecycleHost;
  onClose: () => void;
  onChanged?: () => void;
}

export default function ReinstallModal({ open, host, onClose, onChanged }: Props) {
  const { t } = useTranslation();
  const [session, setSession] = useState<HostBootstrapSession | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const submit = async () => {
    if (busy) return;
    setBusy(true);
    setError(null);
    try {
      const response = await reinstallHostAgent(host.agentId);
      if (response.code === 200 && response.data) {
        setSession(response.data);
        onChanged?.();
      } else {
        setError(response.message || t('hostLifecycle.reinstall.failed'));
      }
    } catch {
      setError(t('hostLifecycle.reinstall.failed'));
    } finally {
      setBusy(false);
    }
  };

  return <Modal
    open={open}
    title={t('hostLifecycle.reinstall.title')}
    onCancel={onClose}
    mask={{ closable: !busy }}
    closable={!busy}
    width={720}
    footer={session
      ? [<Button key="close" type="primary" onClick={onClose}>{t('hostLifecycle.common.close')}</Button>]
      : [
        <Button key="cancel" onClick={onClose} disabled={busy}>{t('hostLifecycle.common.cancel')}</Button>,
        <Button key="submit" type="primary" loading={busy} onClick={() => void submit()}>{t('hostLifecycle.reinstall.prepare')}</Button>,
      ]}
  >
    {session ? session.autoExecuted
      ? <Alert
          type="success"
          showIcon
          title={t(session.operation === 'SWITCH_MODE'
            ? 'hostLifecycle.modeSwitch.autoTitle'
            : 'hostLifecycle.reinstall.autoTitle')}
          description={t(session.operation === 'SWITCH_MODE'
            ? 'hostLifecycle.modeSwitch.autoDescription'
            : 'hostLifecycle.reinstall.autoDescription')}
        />
      : <CommandResult
        session={session}
        commandTitleKey="hostLifecycle.reinstall.commandTitle"
        oldCredentialsKey="hostLifecycle.reinstall.oldCredential"
      /> : <Space direction="vertical" size={16} style={{ width: '100%' }}>
      <Alert type="warning" showIcon title={t('hostLifecycle.reinstall.warning')} description={t('hostLifecycle.reinstall.description')} />
      {host.mode === 'legacy' && (
        <Alert type="info" showIcon description={t('hostLifecycle.mode.boundEnables')} />
      )}
      <Typography.Text type="secondary">{t('hostLifecycle.common.mode')}: {t(`hostLifecycle.modes.${host.mode}`)} · {t('hostLifecycle.common.hostname')}: {host.hostname}</Typography.Text>
      {error && <Alert type="error" showIcon title={error} />}
    </Space>}
  </Modal>;
}
