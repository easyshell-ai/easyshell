import { useState } from 'react';
import { Alert, Checkbox, Modal, Space, Typography, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { deleteHost } from '../../../api/host';
import type { LifecycleHost } from './actionAvailability';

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
  const [error, setError] = useState<string | null>(null);

  const submit = async () => {
    if (busy) return;
    setBusy(true);
    setError(null);
    try {
      const response = force ? await deleteHost(host.agentId, true) : await deleteHost(host.agentId);
      if (response.code === 200) {
        message.success(t('hostLifecycle.delete.deleted'));
        onChanged?.();
        onClose();
      } else {
        setError(response.message || t('hostLifecycle.delete.failed'));
      }
    } catch {
      setError(t('hostLifecycle.delete.failed'));
    } finally {
      setBusy(false);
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
    okButtonProps={{ danger: true, loading: busy }}
    onOk={() => void submit()}
  >
    <Space direction="vertical" size={12} style={{ width: '100%' }}>
      <Typography.Text>{t('hostLifecycle.delete.description')}</Typography.Text>
      <Alert type="error" showIcon title={t('hostLifecycle.delete.localAgentTitle')} description={t('hostLifecycle.delete.localAgentWarning')} />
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
