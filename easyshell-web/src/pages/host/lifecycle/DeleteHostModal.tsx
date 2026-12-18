import { useEffect, useRef, useState } from 'react';
import { useHostKey, useHostOwner } from '../useHostOwner';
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

export default function DeleteHostModal(props: Props) {
  const { host } = props;
  const key = useHostKey(host.agentId, host.generation, host.hostname);
  return props.open ? <DeleteTarget key={key} {...props} /> : null;
}

function DeleteTarget({ open, host, onClose, onChanged, onUninstallQueued }: Props) {
  const { t } = useTranslation();
  const current = useHostOwner();
  const writing = useRef(false);
  const [busy, setBusy] = useState(false);
  const [force, setForce] = useState(false);
  const [uninstall, setUninstall] = useState(false);
  const [info, setInfo] = useState<HostUninstallInfo | null>(null);
  const [infoLoading, setInfoLoading] = useState(true);
  const [infoFailure, setInfoFailure] = useState<Pick<ApiResponse<unknown>, 'message' | 'errorCode'> | null>(null);
  const infoError = infoFailure && deleteErrorMessage(t, infoFailure, t('hostLifecycle.delete.uninstallInfoFailed'));
  const [error, setError] = useState<string | null>(null);
  const [pendingCommands, setPendingCommands] = useState<HostBootstrapSession[]>([]);
  const [cancelledCommand, setCancelledCommand] = useState(false);
  const [cancelling, setCancelling] = useState(false);

  useEffect(() => {
    let active = true;
    getHostUninstallInfo(host.agentId)
      .then(response => {
        if (!active || !current()) return;
        if (response.code === 200 && response.data) {
          setInfo(response.data);
        } else {
          setInfoFailure(response);
        }
      })
      .catch(() => { if (active && current()) setInfoFailure({ message: '' }); })
      .finally(() => { if (active && current()) setInfoLoading(false); });
    return () => { active = false; };
  }, [host.agentId, current]);

  const [commandsRevision, setCommandsRevision] = useState(0);
  const dismissed = useRef(new Set<string>());
  useEffect(() => {
    if (!host.lifecyclePending && !commandsRevision) return;
    let active = true;
    listPendingHostCommands(host.agentId).then(response => {
      if (active && current() && response.code === 200) setPendingCommands(response.data.filter(session =>
        session.agentId === host.agentId && !dismissed.current.has(session.id)));
    }).catch(() => { /* Older servers still support cancellation from the session list. */ });
    return () => { active = false; };
  }, [host.agentId, host.lifecyclePending, commandsRevision, current]);

  const cancelCommand = async (id: string) => {
    if (!current() || writing.current || host.deleting || dismissed.current.has(id)) return;
    writing.current = true;
    setCancelling(true);
    setError(null);
    try {
      const response = await cancelPendingHostCommand(host.agentId, id);
      if (!current()) return;
      if ([200, 404, 409].includes(response.code)) dismissed.current.add(id);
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
      if (current()) setError(t('hostLifecycle.manualInstall.cancelFailed'));
    } finally {
      writing.current = false;
      if (current()) setCancelling(false);
    }
  };

  const submit = async () => {
    if (!current() || writing.current || infoLoading || host.deleting || (uninstall && !info?.managed)) return;
    writing.current = true;
    setBusy(true);
    setError(null);
    try {
      const response = uninstall
        ? await uninstallAndDeleteHost(host.agentId, force)
        : await deleteHost(host.agentId, force);
      if (!current()) return;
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
          setCommandsRevision(value => value + 1);
        }
      }
    } catch {
      if (current()) setError(t('hostLifecycle.delete.failed'));
    } finally {
      writing.current = false;
      if (current()) setBusy(false);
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
    okButtonProps={{ danger: true, loading: busy, disabled: infoLoading || cancelling || host.deleting }}
    cancelButtonProps={{ disabled: busy || cancelling }}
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
