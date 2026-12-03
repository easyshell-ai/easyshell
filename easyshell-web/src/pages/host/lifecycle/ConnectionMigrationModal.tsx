import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Descriptions, Input, Modal, Space, Spin, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import type { HostBootstrapSession } from '../../../types';
import { getConnectionMigrationStatus, migrateConnection } from '../../../api/agentLifecycle';
import { getServerInfo, type ServerInfo } from '../../../api/system';
import type { LifecycleHost } from './actionAvailability';
import CommandResult from './CommandResult';

interface Props {
  open: boolean;
  host: LifecycleHost;
  onClose: () => void;
  onChanged?: () => void;
}

function validTarget(value: string): boolean {
  try {
    const url = new URL(value);
    return (url.protocol === 'http:' || url.protocol === 'https:')
      && !url.username
      && !url.password
      && (url.pathname === '' || url.pathname === '/')
      && !url.search
      && !url.hash;
  } catch {
    return false;
  }
}

export default function ConnectionMigrationModal({ open, host, onClose, onChanged }: Props) {
  const { t } = useTranslation();
  const [serverInfo, setServerInfo] = useState<ServerInfo | null>(null);
  const [targetUrl, setTargetUrl] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [session, setSession] = useState<HostBootstrapSession | null>(null);
  const onChangedRef = useRef(onChanged);
  useEffect(() => { onChangedRef.current = onChanged; }, [onChanged]);

  useEffect(() => {
    if (!session || session.status !== 'WAITING') return;
    let active = true;
    let timer: number;
    const poll = async () => {
      try {
        const response = await getConnectionMigrationStatus(host.agentId, session.id);
        if (active && response.code === 200 && response.data && response.data.status !== 'WAITING') {
          setSession({ ...session, status: response.data.status });
          onChangedRef.current?.();
          return;
        }
      } catch {
        // Keep the last confirmed state and retry after a transient error.
      }
      if (active) timer = window.setTimeout(poll, 5000);
    };
    timer = window.setTimeout(poll, 5000);
    return () => { active = false; window.clearTimeout(timer); };
  }, [host.agentId, session]);

  useEffect(() => {
    let active = true;
    getServerInfo().then(response => {
      if (!active || response.code !== 200) return;
      setServerInfo(response.data ?? null);
      setTargetUrl(current => current || response.data?.effectiveUrl || '');
    }).catch(() => {});
    return () => { active = false; };
  }, []);

  const invalid = targetUrl.length > 0 && !validTarget(targetUrl);
  const insecure = targetUrl.startsWith('http://') || (!targetUrl && serverInfo?.effectiveUrl ? !serverInfo.effectiveUrlSecure : false);
  const canSubmit = validTarget(targetUrl) && !busy;
  const registered = session?.status === 'COMPLETED';
  const waiting = session?.status === 'WAITING';

  const submit = async () => {
    if (!canSubmit) return;
    setBusy(true);
    setError(null);
    try {
      const response = await migrateConnection(host.agentId, { targetUrl, confirm: true });
      if (response.code === 200 && response.data) {
        setSession(response.data);
        onChanged?.();
      } else {
        const unverified = response.errorCode === 'AGENT_MIGRATION_TARGET_UNVERIFIED'
          || response.message === 'AGENT_MIGRATION_TARGET_UNVERIFIED';
        setError(t(unverified ? 'hostLifecycle.migration.targetUnverified' : 'hostLifecycle.migration.failed'));
        onChanged?.();
      }
    } catch {
      setError(t('hostLifecycle.migration.failed'));
      onChanged?.();
    } finally {
      setBusy(false);
    }
  };

  return <Modal
    open={open}
    title={t('hostLifecycle.migration.title')}
    onCancel={onClose}
    width={720}
    mask={{ closable: !busy }}
    closable={!busy}
    footer={session
      ? [<Button key="close" type="primary" onClick={onClose}>{t('hostLifecycle.common.close')}</Button>]
      : [
        <Button key="cancel" onClick={onClose} disabled={busy}>{t('hostLifecycle.common.cancel')}</Button>,
        <Button key="submit" type="primary" loading={busy} disabled={!canSubmit} onClick={() => void submit()}>
          {t('hostLifecycle.migration.apply')}
        </Button>,
      ]}
  >
    {session ? session.autoExecuted
      ? <Alert type={registered ? 'success' : waiting && session.executionStatus !== 'UNKNOWN' ? 'info' : 'warning'} showIcon
          title={t(registered ? 'hostLifecycle.migration.registered'
            : waiting && session.executionStatus !== 'UNKNOWN' ? 'hostLifecycle.migration.applied' : 'hostLifecycle.migration.unconfirmed')} />
      : <CommandResult
        session={session}
        commandTitleKey="hostLifecycle.migration.commandTitle"
      /> : <Spin spinning={busy}>
      <Space direction="vertical" size={14} style={{ width: '100%' }}>
        <Typography.Paragraph type="secondary" style={{ margin: 0 }}>{t('hostLifecycle.migration.description')}</Typography.Paragraph>
        <Descriptions size="small" column={{ xs: 1, sm: 2 }} items={[
          { key: 'mode', label: t('hostLifecycle.common.mode'), children: t(`hostLifecycle.modes.${host.mode}`) },
          { key: 'current', label: t('hostLifecycle.migration.currentUrl'), children: <Typography.Text code>{serverInfo?.effectiveUrl || '-'}</Typography.Text> },
        ]} />
        <div>
          <label htmlFor={`host-migration-url-${host.agentId}`} style={{ display: 'block', marginBottom: 6 }}>
            {t('hostLifecycle.migration.targetUrl')}
          </label>
          <Input
            id={`host-migration-url-${host.agentId}`}
            value={targetUrl}
            onChange={event => setTargetUrl(event.target.value)}
            placeholder={t('hostLifecycle.migration.targetPlaceholder')}
            status={invalid ? 'error' : undefined}
            autoComplete="off"
          />
          {invalid && <Typography.Text type="danger" style={{ display: 'block', marginTop: 6 }}>
            {t('hostLifecycle.migration.invalidUrl')}
          </Typography.Text>}
        </div>
        {insecure && <Alert type="error" showIcon title={t('hostLifecycle.migration.httpWarning')} />}
        {error && <Alert type="error" showIcon title={error} />}
      </Space>
    </Spin>}
  </Modal>;
}
