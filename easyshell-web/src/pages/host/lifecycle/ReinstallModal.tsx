import { useEffect, useState } from 'react';
import { Alert, Button, Modal, Space, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import type { HostBootstrapSession } from '../../../types';
import { getReinstallSessionStatus, queueHostReinstall } from '../../../api/agentLifecycle';
import type { LifecycleHost } from './actionAvailability';
import CommandResult from './CommandResult';

interface Props {
  open: boolean;
  host: LifecycleHost;
  onClose: () => void;
  onChanged?: () => void;
  onQueued?: (credentialId: number, attemptId: string) => void;
}

export default function ReinstallModal({ open, host, onClose, onChanged, onQueued }: Props) {
  const { t } = useTranslation();
  const [session, setSession] = useState<HostBootstrapSession | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    if (!open || !session || session.status !== 'WAITING') return;
    let active = true;
    let timer: number;
    const poll = async () => {
      try {
        const result = await getReinstallSessionStatus(host.agentId, session.id);
        if (active && result.code === 200 && result.data && result.data.status !== 'WAITING') {
          setSession(result.data);
          onChanged?.();
          return;
        }
      } catch {
        // Keep the last authoritative status and retry after a transient error.
      }
      if (active) timer = window.setTimeout(poll, 5000);
    };
    timer = window.setTimeout(poll, 5000);
    return () => { active = false; window.clearTimeout(timer); };
  }, [open, host.agentId, session, onChanged]);

  const submit = async () => {
    if (busy) return;
    setBusy(true);
    setError(null);
    try {
      const queued = await queueHostReinstall(host.agentId);
      if (queued.code !== 200) {
        setError(queued.message || t('hostLifecycle.reinstall.failed'));
        return;
      }
      if (queued.data?.ticket) {
        onQueued?.(queued.data.ticket.credentialId, queued.data.ticket.attemptId);
        onChanged?.();
        onClose();
        return;
      }
      if (queued.data?.session) {
        setSession(queued.data.session);
        onChanged?.();
      } else {
        setError(t('hostLifecycle.reinstall.failed'));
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
        <Button key="submit" type="primary" loading={busy} onClick={() => void submit()}>{t('hostLifecycle.actions.reinstall')}</Button>,
      ]}
  >
    {session ? <CommandResult
        session={session}
        commandTitleKey="hostLifecycle.reinstall.commandTitle"
        oldCredentialsKey="hostLifecycle.reinstall.oldCredential"
      /> : <Space direction="vertical" size={16} style={{ width: '100%' }}>
      <Alert type="warning" showIcon title={t('hostLifecycle.reinstall.warning')} description={t('hostLifecycle.reinstall.description')} />
      <Typography.Text type="secondary">{t('hostLifecycle.common.mode')}: {t(`hostLifecycle.modes.${host.mode}`)} · {t('hostLifecycle.common.hostname')}: {host.hostname}</Typography.Text>
      {error && <Alert type="error" showIcon title={error} />}
    </Space>}
  </Modal>;
}
