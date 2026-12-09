import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Checkbox, Descriptions, Modal, Radio, Space, Spin, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import type { AgentAuthMode, HostBootstrapSession } from '../../../types';
import { getModeSwitchOptions, getModeSwitchStatus, prepareModeSwitch } from '../../../api/agentLifecycle';
import { getServerInfo, type ServerInfo } from '../../../api/system';
import type { LifecycleHost } from './actionAvailability';
import CommandResult from './CommandResult';

interface Props {
  open: boolean;
  host: LifecycleHost;
  onClose: () => void;
  onChanged?: () => void;
}

export default function ModeSwitchModal({ open, host, onClose, onChanged }: Props) {
  const { t } = useTranslation();
  const currentMode = host.mode;
  const [targetMode, setTargetMode] = useState<AgentAuthMode>(currentMode === 'bound' ? 'legacy' : 'bound');
  const [acknowledged, setAcknowledged] = useState(false);
  const [serverInfo, setServerInfo] = useState<ServerInfo | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [session, setSession] = useState<HostBootstrapSession | null>(null);
  const [refreshing, setRefreshing] = useState(false);
  const [automatic, setAutomatic] = useState<boolean>();
  const [optionsFailed, setOptionsFailed] = useState(false);
  const [optionsRequest, retryOptions] = useState(0);
  const notified = useRef(false);
  const refreshInFlight = useRef(false);

  useEffect(() => {
    let active = true;
    getServerInfo().then(response => {
      if (active && response.code === 200) setServerInfo(response.data ?? null);
    }).catch(() => {});
    return () => { active = false; };
  }, []);

  useEffect(() => {
    if (!open) return;
    let active = true;
    getModeSwitchOptions(host.agentId).then(response => {
      if (!active) return;
      if (response.code === 200 && typeof response.data?.automatic === 'boolean') {
        setAutomatic(response.data.automatic);
      } else setOptionsFailed(true);
    }).catch(() => { if (active) setOptionsFailed(true); });
    return () => { active = false; };
  }, [open, host.agentId, optionsRequest]);

  const pageSecure = typeof window === 'undefined' || window.location.protocol === 'https:';
  const insecure = serverInfo?.effectiveUrl ? !serverInfo.effectiveUrlSecure : !pageSecure;
  const boundToLegacy = currentMode === 'bound' && targetMode === 'legacy';
  const onlineWarning = boundToLegacy && host.status === 1;
  const canSubmit = automatic !== undefined && targetMode !== currentMode && acknowledged && !busy;
  const completed = session?.status === 'COMPLETED';
  const waiting = session?.status === 'WAITING';
  const uncertain = waiting && session.executionStatus === 'UNKNOWN';
  const sessionId = session?.id;

  const refreshStatus = async () => {
    if (!sessionId || refreshInFlight.current) return;
    refreshInFlight.current = true;
    setRefreshing(true);
    try {
      const response = await getModeSwitchStatus(host.agentId, sessionId);
      if (response.code === 200 && response.data) {
        const next = response.data;
        setSession(current => current?.id === sessionId
          ? { ...current, ...next, executionStatus: next.executionStatus || current.executionStatus,
              command: next.command || current.command }
          : current);
      }
    } catch {
      // Status remains the last confirmed value; the operator can refresh again.
    } finally {
      refreshInFlight.current = false;
      setRefreshing(false);
    }
  };

  useEffect(() => {
    // UNKNOWN is the SSH outcome (executionStatus); the session stays WAITING
    // until the server records the installer and reconnect result or expires it.
    if (!open || !sessionId || !waiting) return undefined;
    const timer = window.setInterval(() => { void refreshStatus(); }, 5000);
    return () => window.clearInterval(timer);
    // refreshStatus depends on the latest session id/status.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, host.agentId, sessionId, waiting]);

  useEffect(() => {
    if (!session || session.status === 'WAITING' || notified.current) return;
    notified.current = true;
    onChanged?.();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [session?.status]);

  const submit = async () => {
    if (!canSubmit) return;
    setBusy(true);
    setError(null);
    try {
      const response = await prepareModeSwitch(host.agentId, { targetMode, confirm: true, expectedAutomatic: automatic });
      if (response.code === 200 && response.data) {
        setSession(response.data);
        if (response.data.status === 'WAITING') onChanged?.();
      } else {
        if (response.errorCode === 'MODE_SWITCH_METHOD_CHANGED' || response.message === 'MODE_SWITCH_METHOD_CHANGED') {
          setAutomatic(undefined);
          setAcknowledged(false);
          retryOptions(n => n + 1);
          setError(t('hostLifecycle.mode.methodChanged'));
        } else setError(t('hostLifecycle.mode.failed'));
        onChanged?.();
      }
    } catch {
      setError(t('hostLifecycle.mode.failed'));
      onChanged?.();
    } finally {
      setBusy(false);
    }
  };

  return <Modal
    open={open}
    title={t('hostLifecycle.mode.title')}
    onCancel={onClose}
    width={720}
    mask={{ closable: !busy }}
    closable={!busy}
    footer={session
      ? [<Button key="close" type="primary" onClick={onClose}>{t('hostLifecycle.common.close')}</Button>]
      : [
        <Button key="cancel" onClick={onClose} disabled={busy}>{t('hostLifecycle.common.cancel')}</Button>,
        <Button key="submit" type="primary" loading={busy} disabled={!canSubmit} onClick={() => void submit()}>
          {t(automatic === undefined ? 'common.loading' : automatic ? 'hostLifecycle.mode.executeNow' : 'hostLifecycle.mode.prepare')}
        </Button>,
      ]}
  >
    {session ? session.autoExecuted
      ? <Alert type={completed ? 'success' : waiting && !uncertain ? 'info' : 'warning'} showIcon
          title={t(completed ? 'hostLifecycle.mode.completed' : uncertain ? 'hostLifecycle.mode.unconfirmed'
            : waiting ? 'hostLifecycle.mode.waiting' : 'hostLifecycle.mode.notCompleted')}
          description={!completed && !waiting ? t(`hostLifecycle.status.${session.status}`, { defaultValue: t('common.unknown') }) : undefined}
          action={waiting && <Button size="small" loading={refreshing} onClick={() => void refreshStatus()}>{t('hostLifecycle.common.refresh')}</Button>} />
      : <Space direction="vertical" size={12} style={{ width: '100%' }}>
      {session.status === 'COMPLETED' && <Alert type="success" showIcon title={t('hostLifecycle.mode.completed')} />}
      {session.status === 'WAITING' && <Alert type="info" showIcon title={t('hostLifecycle.mode.waiting')} />}
      <CommandResult
        session={session}
        commandTitleKey="hostLifecycle.mode.commandTitle"
        oldCredentialsKey={session.fromMode === 'bound' && session.mode === 'legacy' ? 'hostLifecycle.mode.oldCredentials' : undefined}
        onRefresh={() => void refreshStatus()}
        refreshing={refreshing}
      />
    </Space> : <Spin spinning={busy}>
      <Space direction="vertical" size={14} style={{ width: '100%' }}>
        {optionsFailed && <Alert type="warning" showIcon title={t('hostLifecycle.mode.failed')} action={
          <Button size="small" onClick={() => { setOptionsFailed(false); retryOptions(n => n + 1); }}>{t('common.refresh')}</Button>
        } />}
        <Descriptions size="small" column={{ xs: 1, sm: 2 }} items={[
          { key: 'current', label: t('hostLifecycle.mode.currentMode'), children: <Tag color={currentMode === 'bound' ? 'green' : 'default'}>{t(`hostLifecycle.modes.${currentMode}`)}</Tag> },
          { key: 'target', label: t('hostLifecycle.mode.targetMode'), children: <Tag color={targetMode === 'bound' ? 'green' : 'default'}>{t(`hostLifecycle.modes.${targetMode}`)}</Tag> },
        ]} />
        <Radio.Group
          value={targetMode}
          onChange={event => setTargetMode(event.target.value as AgentAuthMode)}
          options={[
            { value: 'legacy', label: t('hostLifecycle.mode.legacyOption') },
            { value: 'bound', label: t('hostLifecycle.mode.boundOption') },
          ]}
          optionType="button"
          buttonStyle="solid"
        />
        {targetMode === currentMode && <Alert type="info" showIcon title={t('hostLifecycle.mode.modeUnchanged')} />}
        <Typography.Text type="secondary">{t('hostLifecycle.manualInstall.modeLegacyHint')} {t('hostLifecycle.manualInstall.modeBoundHint')}</Typography.Text>
        {boundToLegacy && automatic === false && <Alert
          type={onlineWarning ? 'warning' : 'info'}
          showIcon
          title={t('hostLifecycle.mode.boundSwitchWarning')}
          description={onlineWarning ? t('hostLifecycle.mode.boundSwitchOnline') : undefined}
        />}
        {insecure && <Alert type="error" showIcon title={t('hostLifecycle.mode.httpWarning')} />}
        <Checkbox checked={acknowledged} onChange={event => setAcknowledged(event.target.checked)}>
          {t(boundToLegacy ? automatic === false ? 'hostLifecycle.mode.confirmNote' : 'hostLifecycle.mode.confirmLegacyManaged' : 'hostLifecycle.mode.restartConsent')}
        </Checkbox>
        {error && <Alert type="error" showIcon title={error} />}
      </Space>
    </Spin>}
  </Modal>;
}
