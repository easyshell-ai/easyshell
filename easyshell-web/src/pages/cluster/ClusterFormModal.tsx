import { useRef, useState } from 'react';
import { Form, Input, Modal, Select, message } from 'antd';
import { ClusterOutlined, ThunderboltOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { createCluster, updateCluster } from '../../api/cluster';
import { AssetAppearanceEditor } from '../../components/common/AssetAppearance';
import type { ClusterRequest, ClusterVO } from '../../types';
import { normalizeAssetAppearance } from '../../types/inventoryAppearance';
import ClusterCustomFieldDefinitionList from './ClusterCustomFieldDefinitionList';
import { useClusterAccountKey, useClusterOwner } from './useClusterOwner';

const { TextArea } = Input;

interface ClusterFormModalProps {
  open: boolean;
  /** Null creates a new cluster; otherwise edits this cluster. */
  cluster: ClusterVO | null;
  onClose: () => void;
  onSaved: () => void;
  onCreateRule?: (draft: Pick<ClusterRequest, 'name' | 'description' | 'appearance'>) => void;
}

function formValues(cluster: ClusterVO): ClusterRequest {
  return {
    name: cluster.name,
    description: cluster.description,
    appearance: normalizeAssetAppearance(cluster.appearance),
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
export default function ClusterFormModal(props: ClusterFormModalProps) {
  const account = useClusterAccountKey();
  return props.open ? <ClusterForm key={`${account}:${props.cluster?.id ?? 'new'}`} {...props} /> : null;
}

function ClusterForm({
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
  const name = Form.useWatch('name', form);
  const current = useClusterOwner();
  const [initial] = useState(() => cluster ? formValues(cluster) : undefined);

  const close = () => {
    if (!pending.current) onClose();
  };

  const submit = async () => {
    if (pending.current || !current()) return;
    if (!cluster && mode === 'RULE' && onCreateRule) {
      onCreateRule({ name: form.getFieldValue('name') ?? '', description: form.getFieldValue('description') ?? '',
        appearance: form.getFieldValue('appearance') });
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
        if (!current()) return;
        const original = normalizeAssetAppearance(initial?.appearance);
        if (values.appearance?.icon === original.icon && values.appearance?.color === original.color) {
          delete values.appearance;
        }
        const response = cluster
          ? await updateCluster(cluster.id, values)
          : await createCluster(values);
        if (!current()) return;
        if (response.code !== 200 || (cluster && response.data?.id != null && response.data.id !== cluster.id)) {
          message.error(response.message || t('common.operationFailed'));
          return;
        }
        message.success(cluster ? t('common.updateSuccess') : t('common.createSuccess'));
        onSaved();
        onClose();
      } catch {
        if (current()) message.error(t('common.operationFailed'));
      }
    } finally {
      pending.current = false;
      if (current()) setSubmitting(false);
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
        <p className="cluster-mode-banner-desc">{t(mode === 'RULE' ? 'ruleCluster.type.description' : 'inventoryAudit.manualMode')}</p>
      </div>
    )}
    <Form form={form} initialValues={initial} disabled={submitting} layout="vertical" style={{ marginTop: 12 }}>
      <Form.Item name="name" label={t('cluster.field.name')} rules={[{ required: true, message: t('cluster.field.nameRequired') }]}>
        <Input placeholder={t('cluster.field.namePlaceholder')} />
      </Form.Item>
      <Form.Item name="description" label={t('cluster.field.description')}>
        <TextArea rows={3} placeholder={t('cluster.field.descriptionPlaceholder')} />
      </Form.Item>
      <Form.Item name="appearance" noStyle>
        <AssetAppearanceEditor kind={mode === 'RULE' ? 'ruleCluster' : 'cluster'} previewName={name} disabled={submitting} />
      </Form.Item>
      {mode === 'MANUAL' && <ClusterCustomFieldDefinitionList />}
    </Form>
  </Modal>;
}
