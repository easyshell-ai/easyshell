import { useEffect, useRef, useState } from 'react';
import { useHostKey, useHostOwner } from '../useHostOwner';
import { Alert, Button, Checkbox, Input, Modal, Space, Typography, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { visibleError } from '../../../i18n/visibleError';
import type { HostAction, HostActionType } from '../../../types';
import { listHostActions, matchesHostAction, performHostAction, validHostGeneration } from '../../../api/agentLifecycle';
import type { LifecycleHost } from './actionAvailability';
import LifecycleStatusTag from './LifecycleStatusTag';

interface Props {
  open: boolean;
  host: LifecycleHost;
  action: Extract<HostActionType, 'RESTART_AGENT' | 'REBOOT_HOST' | 'SHUTDOWN_HOST'>;
  onClose: () => void;
  onChanged?: () => void;
}

const TITLE_KEYS: Record<Props['action'], string> = {
  RESTART_AGENT: 'hostLifecycle.hostAction.restartTitle',
  REBOOT_HOST: 'hostLifecycle.hostAction.rebootTitle',
  SHUTDOWN_HOST: 'hostLifecycle.hostAction.shutdownTitle',
};

const DESCRIPTION_KEYS: Record<Props['action'], string> = {
  RESTART_AGENT: 'hostLifecycle.hostAction.restartDescription',
  REBOOT_HOST: 'hostLifecycle.hostAction.rebootDescription',
  SHUTDOWN_HOST: 'hostLifecycle.hostAction.shutdownDescription',
};

export default function HostActionConfirmModal(props: Props) {
  const { host, action } = props;
  const key = useHostKey(host.agentId, host.generation, host.hostname, action);
  return props.open ? <ConfirmAction key={key} {...props} /> : null;
}

function ConfirmAction({ open, host, action, onClose, onChanged }: Props) {
  const { t } = useTranslation();
  const current = useHostOwner();
  const sending = useRef(false);
  const [typedHostname, setTypedHostname] = useState('');
  const [force, setForce] = useState(false);
  const [reason, setReason] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [result, setResult] = useState<HostAction | null>(null);
  const needsHostname = action !== 'RESTART_AGENT';
  const matches = !needsHostname || (!!host.hostname && typedHostname === host.hostname);
  const [generationChanged, setGenerationChanged] = useState(false);
  const generation = host.generation;
  const blocked = !validHostGeneration(generation) || generationChanged || !matches || host.status !== 1
    || host.deleting || host.lifecyclePending || host.pending;

  const submit = async () => {
    if (!current() || sending.current || result || blocked) return;
    sending.current = true;
    setBusy(true);
    setError(null);
    try {
      const response = await performHostAction(host.agentId, {
        action,
        expectedGeneration: generation,
        confirm: true,
        force: force || undefined,
        reason: reason.trim() || undefined,
      });
      if (!current()) return;
      if (response.errorCode === 'HOST_GENERATION_CHANGED') {
        setGenerationChanged(true);
        setError(t('workspace.resourceQualificationReasons.HOST_GENERATION_CHANGED'));
      } else if (response.code === 200 && matchesHostAction(response.data, host.agentId, action, generation)) {
        setResult(response.data);
        message.success(t('hostLifecycle.hostAction.requestSent'));
        onChanged?.();
      } else {
        setError(response.code !== 200 && response.message || t('hostLifecycle.hostAction.requestFailed'));
      }
    } catch {
      if (current()) setError(t('hostLifecycle.hostAction.requestFailed'));
    } finally {
      sending.current = false;
      if (current()) setBusy(false);
    }
  };

  useEffect(() => {
    if (!validHostGeneration(generation) || !result || !['QUEUED', 'SENT', 'ACCEPTED'].includes(result.status)) return;
    let active = true;
    let pending = false;
    const timer = window.setInterval(async () => {
      if (document.hidden || !active || pending || !current()) return;
      pending = true;
      try {
        const response = await listHostActions(host.agentId, 20);
        if (!active || !current() || response.code !== 200) return;
        const matches = response.data.filter(item => item.id === result.id);
        const next = matches[0];
        if (matches.length === 1 && matchesHostAction(next, host.agentId, action, generation)) setResult(next);
      } catch { /* keep polling; the next attempt may recover */ }
      finally { pending = false; }
    }, 3000);
    return () => { active = false; window.clearInterval(timer); };
  }, [host.agentId, action, generation, result, current]);

  const footer = result
    ? [<Button key="close" type="primary" onClick={onClose}>{t('hostLifecycle.common.close')}</Button>]
    : [
      <Button key="cancel" onClick={onClose} disabled={busy}>{t('hostLifecycle.common.cancel')}</Button>,
      <Button key="submit" type="primary" danger={action !== 'RESTART_AGENT'} loading={busy} disabled={blocked} onClick={() => void submit()}>
        {t('hostLifecycle.hostAction.submit')}
      </Button>,
    ];

  return <Modal
    open={open}
    title={result ? t('hostLifecycle.hostAction.statusTitle') : t(TITLE_KEYS[action])}
    onCancel={onClose}
    mask={{ closable: !busy }}
    closable={!busy}
    keyboard={!busy}
    footer={footer}
    destroyOnHidden
  >
    {result ? <Space direction="vertical" size={12} style={{ width: '100%' }}>
      <Space wrap>
        <Typography.Text strong>{t(`hostLifecycle.actionNames.${result.action}`)}</Typography.Text>
        <LifecycleStatusTag status={result.status} />
      </Space>
      {result.status === 'UNKNOWN' && <Alert type="warning" showIcon title={t('hostLifecycle.hostAction.unknownHint')} />}
      {result.status === 'ACCEPTED' && <Alert type="info" showIcon title={t('hostLifecycle.hostAction.acceptedHint')} />}
      {['SENT','ACCEPTED','QUEUED'].includes(result.status) && <Alert type="info" showIcon title={t('hostLifecycle.hostAction.progressHint')} />}
      <Alert type="info" showIcon title={t('hostLifecycle.hostAction.statusHint')} />
      {result.error && <Alert type="error" showIcon title={visibleError(t, result.error, t('common.operationFailed'))} />}
    </Space> : <>
      <Alert
        type={action === 'RESTART_AGENT' ? 'info' : 'warning'}
        showIcon
        title={t(DESCRIPTION_KEYS[action])}
        description={action === 'SHUTDOWN_HOST' ? t('hostLifecycle.hostAction.noPowerOn') : undefined}
        style={{ marginBottom: 16 }}
      />
      {needsHostname && <>
        <label htmlFor={`host-action-hostname-${host.agentId}`} style={{ display: 'block', marginBottom: 6 }}>
          {t('hostLifecycle.hostAction.typeHostname', { hostname: host.hostname })}
        </label>
        <Input
          id={`host-action-hostname-${host.agentId}`}
          value={typedHostname}
          onChange={event => setTypedHostname(event.target.value)}
          placeholder={host.hostname}
          autoComplete="off"
          status={typedHostname.length > 0 && !matches ? 'error' : undefined}
        />
        {typedHostname.length > 0 && !matches && <Typography.Text type="danger" style={{ display: 'block', marginTop: 6 }}>
          {t('hostLifecycle.hostAction.hostnameMismatch')}
        </Typography.Text>}
      </>}
      <div style={{ marginTop: needsHostname ? 16 : 0 }}>
        <Checkbox checked={force} onChange={event => setForce(event.target.checked)}>
          {t('hostLifecycle.hostAction.force')}
        </Checkbox>
        <Typography.Paragraph type="secondary" style={{ margin: '4px 0 0', fontSize: 12 }}>
          {t('hostLifecycle.hostAction.forceHint')}
        </Typography.Paragraph>
      </div>
      <div style={{ marginTop: 16 }}>
        <Typography.Text>{t('hostLifecycle.hostAction.reason')}</Typography.Text>
        <Input.TextArea
          value={reason}
          onChange={event => setReason(event.target.value)}
          placeholder={t('hostLifecycle.hostAction.reasonPlaceholder')}
          autoSize={{ minRows: 2, maxRows: 4 }}
          style={{ marginTop: 6 }}
        />
      </div>
      {!validHostGeneration(generation) && <Alert type="warning" showIcon
        title={t('workspace.resourceQualificationReasons.HOST_IDENTITY_INVALID')} style={{ marginTop: 16 }} />}
      {error && <Alert type="error" showIcon title={error} style={{ marginTop: 16 }} />}
    </>}
  </Modal>;
}
