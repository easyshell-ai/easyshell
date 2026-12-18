import { useRef, useState } from 'react';
import { Alert, Modal, Typography, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { updateClusterAgentFields } from '../../api/cluster';
import type { ClusterDetailVO, ClusterFieldValue } from '../../types';
import ClusterCustomFieldInputs from './ClusterCustomFieldInputs';
import { isEmptyClusterFieldValue } from './clusterCustomFields';
import { useClusterAccountKey, useClusterOwner } from './useClusterOwner';

interface Props {
  open: boolean;
  cluster: ClusterDetailVO;
  agentIds: string[];
  onClose: () => void;
  onChanged: () => void | Promise<void>;
}

/** Partial update for selected existing members: blank fields keep their current value. */
export default function ClusterFieldsUpdateModal(props: Props) {
  const account = useClusterAccountKey();
  const { cluster, agentIds } = props;
  return props.open && agentIds.length > 0 ? <FieldsUpdate key={JSON.stringify([account, cluster.id,
    cluster.membershipRevision, agentIds, cluster.customFields])} {...props} /> : null;
}

function FieldsUpdate({ open, cluster, agentIds, onClose, onChanged }: Props) {
  const { t } = useTranslation();
  const [values, setValues] = useState<Record<string, ClusterFieldValue>>({});
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const fields = cluster.customFields ?? [];

  const current = useClusterOwner();
  const writing = useRef(false);

  const submit = async () => {
    if (!current() || writing.current) return;
    const supplied = Object.fromEntries(Object.entries(values)
      .filter(([key, value]) => fields.some(field => String(field.id) === key) && !isEmptyClusterFieldValue(value)));
    if (!Object.keys(supplied).length) {
      setError(t('cluster.fieldsUpdate.empty'));
      return;
    }
    writing.current = true;
    setSaving(true);
    setError(null);
    try {
      const response = await updateClusterAgentFields(cluster.id, agentIds, supplied);
      if (!current()) return;
      if (response.code !== 200) throw new Error(response.message || 'update');
      message.success(t('cluster.fieldsUpdate.success', { count: agentIds.length }));
      await onChanged();
      if (current()) onClose();
    } catch (failure) {
      if (current()) setError(failure instanceof Error && failure.message ? failure.message : t('cluster.fieldsUpdate.failed'));
    } finally {
      writing.current = false;
      if (current()) setSaving(false);
    }
  };

  return <Modal
    open={open}
    title={t('cluster.fieldsUpdate.title', { count: agentIds.length })}
    onCancel={saving ? undefined : onClose}
    cancelButtonProps={{ disabled: saving }}
    onOk={() => void submit()}
    confirmLoading={saving}
    okButtonProps={{ disabled: !fields.length }}
    closable={!saving}
    mask={{ closable: !saving }}
    keyboard={!saving}
    okText={t('common.save')}
    cancelText={t('common.cancel')}
    width="min(640px, calc(100vw - 24px))"
  >
    <Typography.Paragraph type="secondary">{t('cluster.fieldsUpdate.hint')}</Typography.Paragraph>
    {error && <Alert type="error" showIcon title={error} style={{ marginBottom: 12 }} />}
    <ClusterCustomFieldInputs
      fields={fields}
      values={values}
      disabled={saving}
      onChange={next => { setError(null); setValues(next); }}
    />
  </Modal>;
}
