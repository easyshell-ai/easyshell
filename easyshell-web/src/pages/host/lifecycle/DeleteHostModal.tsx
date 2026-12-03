import { useEffect, useState } from 'react';
import { Alert, Button, Checkbox, Divider, Flex, Input, Modal, Radio, Space, Typography, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { deleteHost, getHostUninstallInfo, uninstallAndDeleteHost, type HostUninstallInfo, type HostUninstallTicket } from '../../../api/host';
import type { LifecycleHost } from './actionAvailability';

const DELETE_ERROR_KEYS: Record<string, string> = {
  UNINSTALL_NOT_MANAGED: 'hostLifecycle.delete.uninstallNotManaged',
  UNINSTALL_FAILED: 'hostLifecycle.delete.uninstallFailed',
  UNINSTALL_TIMEOUT: 'hostLifecycle.delete.uninstallTimeout',
  UNINSTALL_INTERRUPTED: 'hostLifecycle.delete.uninstallInterrupted',
  ACTIVE_TASKS: 'hostLifecycle.delete.activeTasks',
};

function deleteErrorMessage(t: (key: string) => string, raw: string | null | undefined): string | null {
  if (!raw) return null;
  const code = raw.startsWith('ACTIVE_TASKS') ? 'ACTIVE_TASKS' : raw;
  const key = DELETE_ERROR_KEYS[code];
  return key ? t(key) : raw;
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

  useEffect(() => {
    if (!open) return;
    let active = true;
    setBusy(false);
    setForce(false);
    setUninstall(false);
    setInfo(null);
    setInfoError(null);
    setError(null);
    setInfoLoading(true);
    getHostUninstallInfo(host.agentId)
      .then(response => {
        if (!active) return;
        if (response.code === 200 && response.data) {
          setInfo(response.data);
        } else {
          setInfoError(response.message || t('hostLifecycle.delete.uninstallInfoFailed'));
        }
      })
      .catch(() => { if (active) setInfoError(t('hostLifecycle.delete.uninstallInfoFailed')); })
      .finally(() => { if (active) setInfoLoading(false); });
    return () => { active = false; };
  }, [open, host.agentId]);

  const submit = async () => {
    if (busy || infoLoading) return;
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
        setError(deleteErrorMessage(t, response.message) || t('hostLifecycle.delete.failed'));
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
    mask={{ closable: !busy }}
    closable={!busy}
    okText={t(uninstall ? 'hostLifecycle.delete.uninstallManagedTitle' : 'workspace.platformOperation.recordOnly')}
    cancelText={t('hostLifecycle.common.cancel')}
    okButtonProps={{ danger: true, loading: busy, disabled: infoLoading }}
    onOk={() => void submit()}
    width="min(540px, calc(100vw - 24px))"
  >
    <Space direction="vertical" size={12} style={{ width: '100%' }}>
      {infoLoading && <Typography.Text type="secondary">{t('hostLifecycle.delete.uninstallInfoLoading')}</Typography.Text>}
      {infoError && <Alert type="warning" showIcon title={infoError} />}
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
