import { useEffect, useState } from 'react';
import { Alert, Button, Checkbox, Input, Modal, Space, Typography, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { deleteHost, getHostUninstallInfo, uninstallAndDeleteHost, type HostUninstallInfo } from '../../../api/host';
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
}

export default function DeleteHostModal({ open, host, onClose, onChanged }: Props) {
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
          // Default checked only when automatic remote uninstall is actually available.
          setUninstall(Boolean(response.data.managed));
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
        message.success(uninstall && info?.managed
          ? t('hostLifecycle.delete.uninstalled')
          : t('hostLifecycle.delete.deleted'));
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
    title={t('hostLifecycle.delete.title')}
    onCancel={onClose}
    mask={{ closable: !busy }}
    closable={!busy}
    okText={t('hostLifecycle.delete.confirm')}
    cancelText={t('hostLifecycle.common.cancel')}
    okButtonProps={{ danger: true, loading: busy, disabled: infoLoading }}
    onOk={() => void submit()}
    width="min(640px, calc(100vw - 24px))"
  >
    <Space direction="vertical" size={12} style={{ width: '100%' }}>
      <Typography.Text>{t('hostLifecycle.delete.description')}</Typography.Text>

      {infoLoading && <Typography.Text type="secondary">{t('hostLifecycle.delete.uninstallInfoLoading')}</Typography.Text>}
      {infoError && <Alert type="warning" showIcon title={infoError} />}

      <Checkbox
        checked={uninstall}
        disabled={infoLoading || !info?.managed}
        onChange={event => setUninstall(event.target.checked)}
      >
        {t('hostLifecycle.delete.uninstallAgent')}
      </Checkbox>

      {info?.managed && (
        <Alert
          type="warning"
          showIcon
          title={t('hostLifecycle.delete.uninstallManagedTitle')}
          description={t('hostLifecycle.delete.uninstallManagedWarning')}
        />
      )}

      {!infoLoading && info && !info.managed && (
        <>
          <Alert
            type="info"
            showIcon
            title={t('hostLifecycle.delete.uninstallManualTitle')}
            description={t('hostLifecycle.delete.uninstallManualWarning')}
          />
          {info.command && (
            <Space direction="vertical" size={6} style={{ width: '100%' }}>
              <Input.TextArea value={info.command} readOnly autoSize={{ minRows: 8, maxRows: 18 }} spellCheck={false} />
              <Button size="small" onClick={() => void copyCommand()}>{t('hostLifecycle.delete.copyCommand')}</Button>
            </Space>
          )}
        </>
      )}

      {!info?.managed && (
        <Alert type="error" showIcon title={t('hostLifecycle.delete.localAgentTitle')} description={t('hostLifecycle.delete.localAgentWarning')} />
      )}
      <Alert type="warning" showIcon title={t('hostLifecycle.delete.credentials')} />
      <Typography.Text type="secondary">{t('hostLifecycle.delete.runningTasks')}</Typography.Text>
      <Checkbox checked={force} onChange={event => setForce(event.target.checked)}>
        {t('hostLifecycle.hostAction.force')}
      </Checkbox>
      <Typography.Text type="secondary" style={{ fontSize: 12 }}>{t('hostLifecycle.hostAction.forceHint')}</Typography.Text>
      <Typography.Text>{t('hostLifecycle.common.hostname')}: <Typography.Text strong>{host.hostname}</Typography.Text></Typography.Text>
      {error && <Alert type="error" showIcon title={error} />}
    </Space>
  </Modal>;
}
