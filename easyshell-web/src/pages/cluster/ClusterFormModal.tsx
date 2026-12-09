import { useEffect, useRef, useState } from 'react';
import { Form, Input, Modal, Select, message } from 'antd';
import { ClusterOutlined, ThunderboltOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { createCluster, updateCluster } from '../../api/cluster';
import type { ClusterRequest, ClusterVO } from '../../types';
import ClusterCustomFieldDefinitionList from './ClusterCustomFieldDefinitionList';

const { TextArea } = Input;

interface ClusterFormModalProps {
  open: boolean;
  /** Null creates a new cluster; otherwise edits this cluster. */
  cluster: ClusterVO | null;
  onClose: () => void;
  onSaved: () => void;
  onCreateRule?: () => void;
}

function formValues(cluster: ClusterVO): ClusterRequest {
  return {
    name: cluster.name,
    description: cluster.description,
    customFields: (cluster.customFields ?? []).map(field => ({
      id: field.id,
      label: field.label,
      type: field.type,
      options: field.options ?? [],
      required: field.required,
      sortOrder: field.sortOrder,
    })),
  };
}

/** Shared create/edit form used by the cluster list, cluster detail and host detail. */
export default function ClusterFormModal({
  open,
  cluster,
  onClose,
  onSaved,
  onCreateRule,
}: ClusterFormModalProps) {
  const { t } = useTranslation();
  const [form] = Form.useForm<ClusterRequest>();
  const [submitting, setSubmitting] = useState(false);
  const [mode, setMode] = useState<'MANUAL' | 'RULE'>('MANUAL');
  const pending = useRef(false);

  useEffect(() => {
    if (!open) return;
    setMode('MANUAL');
    if (cluster) form.setFieldsValue(formValues(cluster));
    else form.resetFields();
  }, [cluster, form, open]);

  const close = () => {
    if (!pending.current) onClose();
  };

  const submit = async () => {
    if (pending.current) return;
    if (!cluster && mode === 'RULE' && onCreateRule) {
      onCreateRule();
      return;
    }
    pending.current = true;
    setSubmitting(true);
    try {
      let values: ClusterRequest;
      try {
        values = await form.validateFields();
      } catch {
        // Validation errors stay visible in the form.
        return;
      }
      try {
        const response = cluster
          ? await updateCluster(cluster.id, values)
          : await createCluster(values);
        if (response.code !== 200) {
          message.error(response.message || t('common.operationFailed'));
          return;
        }
        message.success(cluster ? t('common.updateSuccess') : t('common.createSuccess'));
        onSaved();
        onClose();
      } catch {
        message.error(t('common.operationFailed'));
      }
    } finally {
      pending.current = false;
      setSubmitting(false);
    }
  };

  return <Modal
    title={cluster ? t('cluster.editTitle') : t('cluster.createTitle')}
    open={open}
    width="min(620px, calc(100vw - 24px))"
    onOk={submit}
    onCancel={close}
    closable={!submitting}
    keyboard={!submitting}
    mask={{ closable: !submitting }}
    cancelButtonProps={{ disabled: submitting }}
    confirmLoading={submitting}
    okText={mode === 'RULE' ? t('ruleCluster.configure') : t('common.confirm')}
    cancelText={t('common.cancel')}
    destroyOnHidden
  >
    {!cluster && onCreateRule && (
      <div className="cluster-mode-banner">
        <div className="cluster-mode-banner-head">
          <span className="cluster-mode-banner-title">
            {mode === 'RULE' ? <ThunderboltOutlined /> : <ClusterOutlined />}
            <span>{t('ruleCluster.type.label')}</span>
          </span>
          <Select
            className="cluster-mode-banner-select"
            value={mode}
            onChange={setMode}
            disabled={submitting}
            aria-label={t('ruleCluster.type.label')}
            options={(['MANUAL', 'RULE'] as const).map(value => ({
              value,
              label: t(`ruleCluster.type.${value}`),
            }))}
          />
        </div>
        {mode === 'RULE' && (
          <p className="cluster-mode-banner-desc">{t('ruleCluster.type.description')}</p>
        )}
      </div>
    )}
    <Form form={form} disabled={submitting} layout="vertical" style={{ marginTop: 12, display: mode === 'RULE' ? 'none' : undefined }}>
      <Form.Item name="name" label={t('cluster.field.name')} rules={[{ required: true, message: t('cluster.field.nameRequired') }]}>
        <Input placeholder={t('cluster.field.namePlaceholder')} />
      </Form.Item>
      <Form.Item name="description" label={t('cluster.field.description')}>
        <TextArea rows={3} placeholder={t('cluster.field.descriptionPlaceholder')} />
      </Form.Item>
      <ClusterCustomFieldDefinitionList />
    </Form>
  </Modal>;
}
