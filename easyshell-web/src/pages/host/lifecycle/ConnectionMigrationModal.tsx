import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Descriptions, Input, Modal, Space, Spin, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import type { HostBootstrapSession } from '../../../types';
import { getConnectionMigrationStatus, matchesHostSession, migrateConnection, validHostGeneration } from '../../../api/agentLifecycle';
import { getServerInfo } from '../../../api/system';
import { useHostKey, useHostOwner } from '../useHostOwner';
import type { LifecycleHost } from './actionAvailability';
import AgentConnectionAddresses from './AgentConnectionAddresses';
import { agentServiceOrigin } from './agentServiceOrigin';
import CommandResult from './CommandResult';

interface Props {
  open: boolean;
  host: LifecycleHost;
  recommendedUrl?: string | null;
  onClose: () => void;
  onChanged?: () => void;
}

export default function ConnectionMigrationModal(props: Props) {
  const { host } = props;
  const key = useHostKey(host.agentId, host.generation, host.mode);
  return props.open ? <MigrateTarget key={key} {...props} /> : null;
}

function MigrateTarget({ open, host, recommendedUrl, onClose, onChanged }: Props) {
  const { t } = useTranslation();
  const current = useHostOwner();
  const generation = host.generation;
  const writing = useRef(false);
  const [blocked, setBlocked] = useState(false);
  const [serverUrl, setServerUrl] = useState<string>();
  const [draft, setDraft] = useState<string>();
  const recommendation = recommendedUrl === undefined ? serverUrl : recommendedUrl;
  const targetUrl = draft ?? agentServiceOrigin(recommendation) ?? '';
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [session, setSession] = useState<HostBootstrapSession | null>(null);
  const onChangedRef = useRef(onChanged);
  useEffect(() => { onChangedRef.current = onChanged; }, [onChanged]);

  useEffect(() => {
    if (!validHostGeneration(generation) || !session || session.status !== 'WAITING') return;
    const controller = new AbortController();
    const live = () => current() && !controller.signal.aborted;
    let timer: number;
    const poll = async () => {
      if (!live()) return;
      if (document.hidden) { timer = window.setTimeout(poll, 5000); return; }
      try {
        const response = await getConnectionMigrationStatus(host.agentId, session.id, controller.signal);
        if (!live()) return;
        const next = response.data;
        if (response.code === 200 && !response.errorCode
            && matchesHostSession(next, host.agentId, 'MIGRATE_URL', host.mode, host.mode, generation, session)
            && next.serverUrl === session.serverUrl && next.status !== 'WAITING') {
          setSession({ ...session, status: next.status, error: next.error, expiresAt: next.expiresAt || session.expiresAt });
          onChangedRef.current?.();
          return;
        }
      } catch {
        // Keep the last confirmed state and retry after a transient error.
      }
      if (live()) timer = window.setTimeout(poll, 5000);
    };
    timer = window.setTimeout(poll, 5000);
    return () => { controller.abort(); window.clearTimeout(timer); };
  }, [current, host.agentId, host.mode, generation, session]);

  useEffect(() => {
    if (recommendedUrl !== undefined) return;
    let active = true;
    getServerInfo().then(response => {
      if (active && current() && response.code === 200) setServerUrl(response.data?.effectiveUrl ?? undefined);
    }).catch(() => {});
    return () => { active = false; };
  }, [current, recommendedUrl]);

  const targetOrigin = agentServiceOrigin(targetUrl);
  const invalid = targetUrl.length > 0 && !targetOrigin;
  const insecure = targetOrigin?.startsWith('http://');
  const canSubmit = validHostGeneration(generation) && !!targetOrigin && !busy && !blocked && !session
    && !host.deleting && !host.pending && !host.lifecyclePending;
  const registered = session?.status === 'COMPLETED';
  const waiting = session?.status === 'WAITING';

  const submit = async () => {
    if (!current() || writing.current || !canSubmit) return;
    writing.current = true;
    setBusy(true);
    setError(null);
    try {
      const response = await migrateConnection(host.agentId, { targetUrl: targetOrigin, confirm: true, expectedGeneration: generation });
      if (!current()) return;
      if (response.code === 200 && !response.errorCode
          && matchesHostSession(response.data, host.agentId, 'MIGRATE_URL', host.mode, host.mode, generation)
          && response.data.serverUrl === targetOrigin) {
        setSession(response.data);
        onChanged?.();
      } else {
        const changed = response.errorCode === 'HOST_GENERATION_CHANGED';
        if (changed || response.code === 200) setBlocked(true);
        setError(t(changed ? 'workspace.resourceQualificationReasons.HOST_GENERATION_CHANGED'
          : response.errorCode === 'AGENT_MIGRATION_TARGET_UNVERIFIED'
            ? 'hostLifecycle.migration.targetUnverified' : 'hostLifecycle.migration.failed'));
        if (response.code !== 200) onChanged?.();
      }
    } catch {
      if (!current()) return;
      setError(t('hostLifecycle.migration.failed'));
      onChanged?.();
    } finally {
      writing.current = false;
      if (current()) setBusy(false);
    }
  };

  return <Modal
    open={open}
    title={t('hostLifecycle.migration.title')}
    onCancel={onClose}
    width={720}
    mask={{ closable: !busy }}
    closable={!busy}
    keyboard={!busy}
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
      <Space vertical size={14} style={{ width: '100%' }}>
        <Typography.Paragraph type="secondary" style={{ margin: 0 }}>{t('hostLifecycle.migration.description')}</Typography.Paragraph>
        <Descriptions size="small" column={1} items={[
          { key: 'mode', label: t('hostLifecycle.common.mode'), children: t(`hostLifecycle.modes.${host.mode}`) },
        ]} />
        <AgentConnectionAddresses host={host} recommendedUrl={recommendation ?? undefined} />
        {!validHostGeneration(generation) && <Alert type="warning" showIcon title={t('workspace.resourceQualificationReasons.HOST_IDENTITY_INVALID')} />}
        <div>
          <label htmlFor={`host-migration-url-${host.agentId}`} style={{ display: 'block', marginBottom: 6 }}>
            {t('hostLifecycle.migration.targetUrl')}
          </label>
          <Input
            id={`host-migration-url-${host.agentId}`}
            value={targetUrl}
            onChange={event => setDraft(event.target.value)}
            disabled={busy || blocked}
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
