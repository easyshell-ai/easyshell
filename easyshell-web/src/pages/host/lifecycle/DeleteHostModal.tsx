import { useEffect, useState } from 'react';
import { Alert, Button, Checkbox, Divider, Flex, Input, Modal, Popconfirm, Radio, Space, Typography, message } from 'antd';
import { useTranslation } from 'react-i18next';
import type { TFunction } from 'i18next';
import { deleteHost, getHostUninstallInfo, uninstallAndDeleteHost, type HostUninstallInfo, type HostUninstallTicket } from '../../../api/host';
import { cancelPendingHostCommand, listPendingHostCommands } from '../../../api/agentLifecycle';
import { businessErrorCode, visibleError } from '../../../i18n/visibleError';
import type { ApiResponse, HostBootstrapSession } from '../../../types';
import type { LifecycleHost } from './actionAvailability';

const DELETE_ERROR_KEYS: Record<string, string> = {
  UNINSTALL_NOT_MANAGED: 'hostLifecycle.delete.uninstallNotManaged',
  UNINSTALL_FAILED: 'hostLifecycle.delete.uninstallFailed',
  UNINSTALL_TIMEOUT: 'hostLifecycle.delete.uninstallTimeout',
  UNINSTALL_INTERRUPTED: 'hostLifecycle.delete.uninstallInterrupted',
  ACTIVE_TASKS: 'hostLifecycle.delete.activeTasks',
};

function lifecycleActiveMessage(t: TFunction): string {
  return t('hostLifecycle.delete.lifecycleActive', {
    manualInstall: t('hostLifecycle.manualInstall.button'),
    sessions: t('hostLifecycle.manualInstall.pendingTitle'),
  });
}

function deleteErrorMessage(t: TFunction, response: Pick<ApiResponse<unknown>, 'message' | 'errorCode'>, fallback: string): string {
  const code = businessErrorCode(response);
  if (code === 'LIFECYCLE_SESSION_ACTIVE') return lifecycleActiveMessage(t);
  const key = code && DELETE_ERROR_KEYS[code];
  return key ? t(key) : visibleError(t, response.message, fallback, code);
}

interface Props {
  open: boolean;
  host: LifecycleHost;
  onClose: () => void;
  onChanged?: () => void;
  onUninstallQueued?: (credentialId: number, attemptId: string) => void;
}

export default function DeleteHostModal({ open, host, onClose, onChanged, onUninstallQueued }: Props) {
  const { t } = useTranslation();
  const [busy, setBusy] = useState(false);
  const [force, setForce] = useState(false);
  const [uninstall, setUninstall] = useState(false);
  const [info, setInfo] = useState<HostUninstallInfo | null>(null);
  const [infoLoading, setInfoLoading] = useState(false);
  const [infoError, setInfoError] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [pendingCommands, setPendingCommands] = useState<HostBootstrapSession[]>([]);
  const [cancelledCommand, setCancelledCommand] = useState(false);
  const [cancelling, setCancelling] = useState(false);

  useEffect(() => {
    if (!open) return;
    let active = true;
    setBusy(false);
    setForce(false);
    setUninstall(false);
    setInfo(null);
    setInfoError(null);
    setError(null);
    setPendingCommands([]);
    setCancelledCommand(false);
    setInfoLoading(true);
    getHostUninstallInfo(host.agentId)
      .then(response => {
        if (!active) return;
        if (response.code === 200 && response.data) {
          setInfo(response.data);
        } else {
          setInfoError(deleteErrorMessage(t, response, t('hostLifecycle.delete.uninstallInfoFailed')));
        }
      })
      .catch(() => { if (active) setInfoError(t('hostLifecycle.delete.uninstallInfoFailed')); })
      .finally(() => { if (active) setInfoLoading(false); });
    return () => { active = false; };
  }, [open, host.agentId]);

  useEffect(() => {
    if (!open || !host.lifecyclePending) return;
    let active = true;
    listPendingHostCommands(host.agentId).then(response => {
      if (active && response.code === 200) setPendingCommands(response.data.filter(session => session.agentId === host.agentId));
    }).catch(() => { /* Older servers still support cancellation from the session list. */ });
    return () => { active = false; };
  }, [open, host.agentId, host.lifecyclePending]);

  const cancelCommand = async (id: string) => {
    if (busy || cancelling) return;
    setCancelling(true);
    setError(null);
    try {
      const response = await cancelPendingHostCommand(host.agentId, id);
      if (response.code === 200) {
        setPendingCommands(commands => commands.filter(command => command.id !== id));
        setCancelledCommand(true);
        message.success(t('hostLifecycle.manualInstall.cancelled'));
        onChanged?.();
      } else {
        if (response.code === 404 || response.code === 409) {
          setPendingCommands(commands => commands.filter(command => command.id !== id));
        }
        setError(deleteErrorMessage(t, response, t('hostLifecycle.manualInstall.cancelFailed')));
      }
    } catch {
      setError(t('hostLifecycle.manualInstall.cancelFailed'));
    } finally {
      setCancelling(false);
    }
  };

  const submit = async () => {
    if (busy || cancelling || infoLoading) return;
    setBusy(true);
    setError(null);
    try {
      const response = uninstall && info?.managed
        ? await uninstallAndDeleteHost(host.agentId, force)
        : await deleteHost(host.agentId, force);
      if (response.code === 200) {
        if (uninstall && info?.managed) {
          message.success(t('hostLifecycle.delete.uninstallQueued'));
          const ticket = response.data as HostUninstallTicket | undefined;
          if (ticket?.attemptId) onUninstallQueued?.(ticket.credentialId, ticket.attemptId);
        } else {
          message.success(t('hostLifecycle.delete.deleted'));
        }
        onChanged?.();
        onClose();
      } else {
        setError(deleteErrorMessage(t, response, t('hostLifecycle.delete.failed')));
        if (businessErrorCode(response) === 'LIFECYCLE_SESSION_ACTIVE') {
          const commands = await listPendingHostCommands(host.agentId).catch(() => null);
          if (commands?.code === 200) setPendingCommands(commands.data.filter(session => session.agentId === host.agentId));
        }
      }
    } catch {
      setError(t('hostLifecycle.delete.failed'));
    } finally {
      setBusy(false);
    }
  };

  const copyCommand = async () => {
    if (!info?.command) return;
    try {
      await navigator.clipboard.writeText(info.command);
      message.success(t('hostLifecycle.delete.commandCopied'));
    } catch {
      message.error(t('hostLifecycle.delete.commandCopyFailed'));
    }
  };

  return <Modal
    open={open}
    title={<Flex vertical gap={2}>
      <span>{t('hostLifecycle.delete.title')}</span>
      <Typography.Text type="secondary" style={{ fontWeight: 400, overflowWrap: 'anywhere' }}>{host.hostname}</Typography.Text>
    </Flex>}
    onCancel={onClose}
    mask={{ closable: !busy && !cancelling }}
    closable={!busy && !cancelling}
    keyboard={!busy && !cancelling}
    okText={t(uninstall ? 'hostLifecycle.delete.uninstallManagedTitle' : 'workspace.platformOperation.recordOnly')}
    cancelText={t('hostLifecycle.common.cancel')}
    okButtonProps={{ danger: true, loading: busy, disabled: infoLoading || cancelling }}
    cancelButtonProps={{ disabled: cancelling }}
    onOk={() => void submit()}
    width="min(540px, calc(100vw - 24px))"
  >
    <Space direction="vertical" size={12} style={{ width: '100%' }}>
      {infoLoading && <Typography.Text type="secondary">{t('hostLifecycle.delete.uninstallInfoLoading')}</Typography.Text>}
      {infoError && <Alert type="warning" showIcon title={infoError} />}
      {host.lifecyclePending && (!cancelledCommand || pendingCommands.length > 0) && !error
        && <Alert type="warning" showIcon title={lifecycleActiveMessage(t)} />}
      {pendingCommands.map(command => <Flex key={command.id} gap={8} wrap="wrap" align="center" justify="space-between">
        <Typography.Text>{t(`hostLifecycle.operations.${command.operation}`, { defaultValue: t('common.unknown') })}</Typography.Text>
        <Popconfirm title={t('hostLifecycle.delete.cancelPendingConfirm')}
          okText={t('hostLifecycle.common.confirm')} cancelText={t('hostLifecycle.common.close')}
          okButtonProps={{ danger: true }} onConfirm={() => cancelCommand(command.id)}>
          <Button size="small" disabled={busy || cancelling}>{t('hostLifecycle.manualInstall.cancel')}</Button>
        </Popconfirm>
      </Flex>)}
      <Radio.Group value={uninstall ? 'remote' : 'platform'} onChange={event => setUninstall(event.target.value === 'remote')}
        disabled={busy || infoLoading} style={{ display: 'grid', gap: 12 }}>
        <Flex vertical gap={2}>
          <Radio value="platform">{t('workspace.platformOperation.recordOnly')}</Radio>
          <Typography.Text type="secondary" style={{ marginInlineStart: 24 }}>{t('hostLifecycle.delete.credentials')}</Typography.Text>
        </Flex>
        {info?.managed && <Flex vertical gap={2}>
          <Radio value="remote">{t('hostLifecycle.delete.uninstallManagedTitle')}</Radio>
          <Typography.Text type="secondary" style={{ marginInlineStart: 24 }}>{t('hostLifecycle.delete.uninstallManagedWarning')}</Typography.Text>
        </Flex>}
      </Radio.Group>
      {info && !info.managed && <details>
        <summary style={{ cursor: 'pointer' }}>{t('hostLifecycle.delete.uninstallManualTitle')}</summary>
        <Flex vertical gap={8} style={{ marginTop: 8 }}>
          <Typography.Text type="secondary">{t('hostLifecycle.delete.uninstallManualWarning')}</Typography.Text>
          {info.command && <>
            <Input.TextArea value={info.command} readOnly autoSize={{ minRows: 4, maxRows: 12 }} spellCheck={false} />
            <Button size="small" onClick={() => void copyCommand()} style={{ alignSelf: 'start' }}>{t('hostLifecycle.delete.copyCommand')}</Button>
          </>}
        </Flex>
      </details>}
      <Divider style={{ margin: 0 }} />
      <Checkbox checked={force} disabled={busy} onChange={event => setForce(event.target.checked)}>{t('hostLifecycle.hostAction.force')}</Checkbox>
      {force && <Typography.Text type="secondary">{t('hostLifecycle.delete.runningTasks')}</Typography.Text>}
      {error && <Alert type="error" showIcon title={error} />}
    </Space>
  </Modal>;
}
