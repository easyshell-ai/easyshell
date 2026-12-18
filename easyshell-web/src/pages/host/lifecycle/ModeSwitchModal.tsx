import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, Checkbox, Descriptions, Modal, Radio, Space, Spin, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import type { AgentAuthMode, HostBootstrapSession } from '../../../types';
import { getModeSwitchOptions, getModeSwitchStatus, matchesHostSession, prepareModeSwitch, validHostGeneration } from '../../../api/agentLifecycle';
import { useHostKey, useHostOwner } from '../useHostOwner';
import { getServerInfo, type ServerInfo } from '../../../api/system';
import type { LifecycleHost } from './actionAvailability';
import CommandResult from './CommandResult';

interface Props {
  open: boolean;
  host: LifecycleHost;
  onClose: () => void;
  onChanged?: () => void;
}

export default function ModeSwitchModal(props: Props) {
  const { host } = props;
  const key = useHostKey(host.agentId, host.generation, host.mode);
  return props.open ? <SwitchTarget key={key} {...props} /> : null;
}

function SwitchTarget({ open, host, onClose, onChanged }: Props) {
  const { t } = useTranslation();
  const current = useHostOwner();
  const generation = host.generation;
  const writing = useRef(false);
  const [blocked, setBlocked] = useState(false);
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
  const refreshInFlight = useRef<AbortController | null>(null);

  useEffect(() => {
    let active = true;
    getServerInfo().then(response => {
      if (active && response.code === 200) setServerInfo(response.data ?? null);
    }).catch(() => {});
    return () => { active = false; };
  }, []);

  useEffect(() => {
    if (!validHostGeneration(generation)) return;
    const controller = new AbortController();
    const live = () => current() && !controller.signal.aborted;
    getModeSwitchOptions(host.agentId, controller.signal).then(response => {
      if (!live()) return;
      if (response.code === 200 && !response.errorCode && typeof response.data?.automatic === 'boolean') {
        setAutomatic(response.data.automatic);
      } else setOptionsFailed(true);
    }).catch(() => { if (live()) setOptionsFailed(true); });
    return () => controller.abort();
  }, [current, generation, host.agentId, optionsRequest]);

  const pageSecure = typeof window === 'undefined' || window.location.protocol === 'https:';
  const insecure = serverInfo?.effectiveUrl ? !serverInfo.effectiveUrlSecure : !pageSecure;
  const boundToLegacy = currentMode === 'bound' && targetMode === 'legacy';
  const onlineWarning = boundToLegacy && host.status === 1;
  const canSubmit = validHostGeneration(generation) && automatic !== undefined && targetMode !== currentMode
    && acknowledged && !busy && !blocked && !session && !host.deleting && !host.pending && !host.lifecyclePending;
  const completed = session?.status === 'COMPLETED';
  const waiting = session?.status === 'WAITING';
  const uncertain = waiting && session.executionStatus === 'UNKNOWN';
  const refreshStatus = useCallback(async () => {
    if (!current() || !validHostGeneration(generation) || !session || session.status !== 'WAITING' || refreshInFlight.current) return;
    const controller = new AbortController();
    refreshInFlight.current = controller;
    setRefreshing(true);
    try {
      const response = await getModeSwitchStatus(host.agentId, session.id, controller.signal);
      if (!current() || controller.signal.aborted || response.code !== 200 || response.errorCode) return;
      const next = response.data;
      if (!matchesHostSession(next, host.agentId, 'SWITCH_MODE', currentMode, targetMode, generation, session)) return;
      // Only the original preparation can supply command text or automatic execution evidence.
      setSession({ ...session, status: next.status, generation: next.generation,
        expiresAt: next.expiresAt || session.expiresAt, error: next.error });
    } catch {
      // Status remains the last confirmed value; the operator can refresh again.
    } finally {
      if (refreshInFlight.current === controller) refreshInFlight.current = null;
      if (current() && !controller.signal.aborted) setRefreshing(false);
    }
  }, [current, generation, host.agentId, session, currentMode, targetMode]);

  useEffect(() => {
    // UNKNOWN is the SSH outcome (executionStatus); the session stays WAITING
    // until the server records the installer and reconnect result or expires it.
    if (!waiting) return;
    const read = refreshInFlight;
    const timer = window.setInterval(() => { if (!document.hidden) void refreshStatus(); }, 5000);
    return () => { window.clearInterval(timer); read.current?.abort(); read.current = null; };
  }, [refreshStatus, waiting]);

  useEffect(() => {
    if (!current() || !session || session.status === 'WAITING' || notified.current) return;
    notified.current = true;
    onChanged?.();
  }, [session, current, onChanged]);

  const submit = async () => {
    if (!current() || writing.current || !canSubmit) return;
    writing.current = true;
    setBusy(true);
    setError(null);
    try {
      const response = await prepareModeSwitch(host.agentId, {
        targetMode, confirm: true, expectedGeneration: generation, expectedAutomatic: automatic,
      });
      if (!current()) return;
      if (response.code === 200 && !response.errorCode
          && matchesHostSession(response.data, host.agentId, 'SWITCH_MODE', currentMode, targetMode, generation)
          && response.data.autoExecuted === automatic) {
        setSession(response.data);
        if (response.data.status === 'WAITING') onChanged?.();
      } else {
        if (response.errorCode === 'HOST_GENERATION_CHANGED') {
          setBlocked(true);
          setError(t('workspace.resourceQualificationReasons.HOST_GENERATION_CHANGED'));
        } else if (response.errorCode === 'MODE_SWITCH_METHOD_CHANGED') {
          setAutomatic(undefined);
          setAcknowledged(false);
          retryOptions(n => n + 1);
          setError(t('hostLifecycle.mode.methodChanged'));
        } else {
          if (response.code === 200) setBlocked(true);
          setError(t('hostLifecycle.mode.failed'));
        }
        if (response.code !== 200) onChanged?.();
      }
    } catch {
      if (!current()) return;
      setError(t('hostLifecycle.mode.failed'));
      onChanged?.();
    } finally {
      writing.current = false;
      if (current()) setBusy(false);
    }
  };

  const submitLabel = t(automatic === undefined && validHostGeneration(generation) ? 'common.loading'
    : automatic ? 'hostLifecycle.mode.executeNow' : 'hostLifecycle.mode.prepare');
  return <Modal
    open={open}
    title={t('hostLifecycle.mode.title')}
    onCancel={onClose}
    width={720}
    mask={{ closable: !busy }}
    closable={!busy}
    keyboard={!busy}
    footer={session
      ? [<Button key="close" type="primary" onClick={onClose}>{t('hostLifecycle.common.close')}</Button>]
      : [
        <Button key="cancel" onClick={onClose} disabled={busy}>{t('hostLifecycle.common.cancel')}</Button>,
        <Button key="submit" type="primary" aria-label={submitLabel} aria-busy={busy} loading={busy} disabled={!canSubmit} onClick={() => void submit()}>
          {submitLabel}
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
        {!validHostGeneration(generation) && <Alert type="warning" showIcon title={t('workspace.resourceQualificationReasons.HOST_IDENTITY_INVALID')} />}
        {optionsFailed && <Alert type="warning" showIcon title={t('hostLifecycle.mode.failed')} action={
          <Button size="small" onClick={() => { setOptionsFailed(false); retryOptions(n => n + 1); }}>{t('common.refresh')}</Button>
        } />}
        <Descriptions size="small" column={{ xs: 1, sm: 2 }} items={[
          { key: 'current', label: t('hostLifecycle.mode.currentMode'), children: <Tag color={currentMode === 'bound' ? 'green' : 'default'}>{t(`hostLifecycle.modes.${currentMode}`)}</Tag> },
          { key: 'target', label: t('hostLifecycle.mode.targetMode'), children: <Tag color={targetMode === 'bound' ? 'green' : 'default'}>{t(`hostLifecycle.modes.${targetMode}`)}</Tag> },
        ]} />
        <Radio.Group
          value={targetMode}
          disabled={busy || blocked}
          onChange={event => { setTargetMode(event.target.value as AgentAuthMode); setAcknowledged(false); }}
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
        <Checkbox checked={acknowledged} disabled={busy || blocked || automatic === undefined || targetMode === currentMode}
          onChange={event => setAcknowledged(event.target.checked)}>
          {t(boundToLegacy ? automatic === false ? 'hostLifecycle.mode.confirmNote' : 'hostLifecycle.mode.confirmLegacyManaged' : 'hostLifecycle.mode.restartConsent')}
        </Checkbox>
        {error && <Alert type="error" showIcon title={error} />}
      </Space>
    </Spin>}
  </Modal>;
}
