import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Checkbox, Descriptions, Modal, Radio, Space, Spin, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import type { AgentAuthMode, HostBootstrapSession } from '../../../types';
import { getModeSwitchStatus, prepareModeSwitch } from '../../../api/agentLifecycle';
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
  const notified = useRef(false);

  useEffect(() => {
    let active = true;
    getServerInfo().then(response => {
      if (active && response.code === 200) setServerInfo(response.data ?? null);
    }).catch(() => {});
    return () => { active = false; };
  }, []);

  const pageSecure = typeof window === 'undefined' || window.location.protocol === 'https:';
  const insecure = serverInfo?.effectiveUrl ? !serverInfo.effectiveUrlSecure : !pageSecure;
  const boundToLegacy = currentMode === 'bound' && targetMode === 'legacy';
  const onlineWarning = boundToLegacy && host.status === 1;
  const canSubmit = targetMode !== currentMode && acknowledged && !busy;

  const refreshStatus = async () => {
    if (!session || refreshing) return;
    setRefreshing(true);
    try {
      const response = await getModeSwitchStatus(host.agentId, session.id);
      if (response.code === 200 && response.data) {
        setSession(current => current ? { ...current, ...response.data, command: response.data.command || current.command } : response.data);
      }
    } catch {
      // Status remains the last confirmed value; the operator can refresh again.
    } finally {
      setRefreshing(false);
    }
  };

  useEffect(() => {
    if (!session || session.status !== 'WAITING') return undefined;
    const timer = window.setInterval(() => { void refreshStatus(); }, 5000);
    return () => window.clearInterval(timer);
    // refreshStatus depends on the latest session id/status.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [session?.id, session?.status]);

  useEffect(() => {
    if (!session || session.status === 'WAITING' || notified.current) return;
    if (session.status === 'COMPLETED' || session.status === 'CONSUMED') {
      notified.current = true;
      onChanged?.();
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [session?.status]);

  const submit = async () => {
    if (!canSubmit) return;
    setBusy(true);
    setError(null);
    try {
      const response = await prepareModeSwitch(host.agentId, { targetMode, confirm: true });
      if (response.code === 200 && response.data) {
        setSession(response.data);
        onChanged?.();
      } else {
        setError(response.message || t('hostLifecycle.mode.failed'));
      }
    } catch {
      setError(t('hostLifecycle.mode.failed'));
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
          {t('hostLifecycle.mode.prepare')}
        </Button>,
      ]}
  >
    {session ? session.autoExecuted
      ? <Alert type="success" showIcon title={t('hostLifecycle.mode.autoTitle')} description={t('hostLifecycle.mode.autoDescription')} />
      : <Space direction="vertical" size={12} style={{ width: '100%' }}>
      {session.status === 'COMPLETED' && <Alert type="success" showIcon title={t('hostLifecycle.mode.completed')} />}
      {session.status === 'WAITING' && <Alert type="info" showIcon title={t('hostLifecycle.mode.waiting')} />}
      <CommandResult
        session={session}
        commandTitleKey="hostLifecycle.mode.commandTitle"
        oldCredentialsKey="hostLifecycle.mode.oldCredentials"
        onRefresh={() => void refreshStatus()}
        refreshing={refreshing}
      />
    </Space> : <Spin spinning={busy}>
      <Space direction="vertical" size={14} style={{ width: '100%' }}>
        <Typography.Paragraph type="secondary" style={{ margin: 0 }}>{t('hostLifecycle.mode.description')}</Typography.Paragraph>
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
        <Alert
          type="info"
          showIcon
          title={t('hostLifecycle.mode.resourceBound')}
          description={targetMode === 'bound' ? t('hostLifecycle.mode.boundEnables') : t('hostLifecycle.mode.legacyLoses')}
        />
        {boundToLegacy && <Alert
          type={onlineWarning ? 'warning' : 'info'}
          showIcon
          title={t('hostLifecycle.mode.boundSwitchWarning')}
          description={onlineWarning ? t('hostLifecycle.mode.boundSwitchOnline') : undefined}
        />}
        {insecure && <Alert type="error" showIcon title={t('hostLifecycle.mode.httpWarning')} />}
        <Checkbox checked={acknowledged} onChange={event => setAcknowledged(event.target.checked)}>
          {t('hostLifecycle.mode.confirmNote')}
        </Checkbox>
        {error && <Alert type="error" showIcon title={error} />}
      </Space>
    </Spin>}
  </Modal>;
}
