import { useEffect, useState } from 'react';
import { Alert, Button, Descriptions, Input, Modal, Space, Spin, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import type { HostBootstrapSession } from '../../../types';
import { migrateConnection } from '../../../api/agentLifecycle';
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
  const [conflict, setConflict] = useState(false);
  const [session, setSession] = useState<HostBootstrapSession | null>(null);

  useEffect(() => {
    let active = true;
    getServerInfo().then(response => {
      if (!active || response.code !== 200) return;
      setServerInfo(response.data ?? null);
      setTargetUrl(current => current || response.data?.effectiveUrl || '');
    }).catch(() => {});
    return () => { active = false; };
  }, []);

  const bound = host.mode === 'bound';
  const boundOnline = bound && host.status === 1;
  const invalid = targetUrl.length > 0 && !validTarget(targetUrl);
  const insecure = targetUrl.startsWith('http://') || (!targetUrl && serverInfo?.effectiveUrl ? !serverInfo.effectiveUrlSecure : false);
  const canSubmit = validTarget(targetUrl) && !busy;

  const submit = async () => {
    if (!canSubmit) return;
    setBusy(true);
    setError(null);
    setConflict(false);
    try {
      const response = await migrateConnection(host.agentId, { targetUrl, confirm: true });
      if (response.code === 200 && response.data) {
        setSession(response.data);
        onChanged?.();
      } else {
        setConflict(response.code === 409);
        setError(response.message || t('hostLifecycle.migration.failed'));
      }
    } catch {
      setError(t('hostLifecycle.migration.failed'));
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
          {t('hostLifecycle.migration.prepare')}
        </Button>,
      ]}
  >
    {session ? session.autoExecuted
      ? <Alert type="success" showIcon title={t('hostLifecycle.migration.autoTitle')} description={t('hostLifecycle.migration.autoDescription')} />
      : <CommandResult
        session={session}
        commandTitleKey="hostLifecycle.migration.commandTitle"
        oldCredentialsKey="hostLifecycle.migration.oldCredentials"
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
        <Alert type="info" showIcon title={bound ? t('hostLifecycle.migration.boundNote') : t('hostLifecycle.migration.legacyNote')} />
        {boundOnline && <Alert type="warning" showIcon title={t('hostLifecycle.migration.boundOnlineTitle')} description={t('hostLifecycle.migration.boundOnlineDescription')} />}
        {insecure && <Alert type="error" showIcon title={t('hostLifecycle.migration.httpWarning')} />}
        {conflict && <Alert type="error" showIcon title={t('hostLifecycle.migration.conflictTitle')} description={<>
          {t('hostLifecycle.migration.conflictExplain')}
          {error && <div style={{ marginTop: 8 }}>{error}</div>}
        </>} />}
        {error && !conflict && <Alert type="error" showIcon title={error} />}
      </Space>
    </Spin>}
  </Modal>;
}
