import { useEffect, useMemo, useState } from 'react';
import { Alert, Checkbox, Empty, Input, Modal, Spin, Typography, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { addClusterAgents } from '../../api/cluster';
import { getHostList } from '../../api/host';
import type { Agent, ClusterDetailVO, ClusterFieldValue } from '../../types';
import ClusterCustomFieldInputs from './ClusterCustomFieldInputs';
import { isEmptyClusterFieldValue, missingRequiredClusterFields } from './clusterCustomFields';

interface Props {
  open: boolean;
  cluster: ClusterDetailVO;
  single?: boolean;
  onClose: () => void;
  onChanged: () => void | Promise<void>;
}

/** Shared add flow for one host and for a batch; batch values apply to every new host. */
export default function ClusterAddHostsModal({ open, cluster, single = false, onClose, onChanged }: Props) {
  const { t } = useTranslation();
  const [hosts, setHosts] = useState<Agent[]>([]);
  const [selected, setSelected] = useState<string[]>([]);
  const [query, setQuery] = useState('');
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [fieldError, setFieldError] = useState<string | null>(null);
  const [fieldValues, setFieldValues] = useState<Record<string, ClusterFieldValue>>({});
  const fields = cluster.customFields ?? [];
  const existing = useMemo(() => new Set(cluster.agents.map(agent => agent.id)), [cluster.agents]);
  const available = hosts.filter(host => !existing.has(host.id));
  const visible = available.filter(host =>
    `${host.hostname || ''} ${host.ip || ''} ${host.id}`.toLowerCase().includes(query.toLowerCase()));

  useEffect(() => {
    if (!open) return;
    setSelected([]);
    setQuery('');
    setError(null);
    setFieldError(null);
    setFieldValues({});
    setLoading(true);
    getHostList()
      .then(response => {
        if (response.code !== 200 || !Array.isArray(response.data)) throw new Error('hosts');
        setHosts(response.data);
      })
      .catch(() => setError(t('cluster.addHosts.loadFailed')))
      .finally(() => setLoading(false));
  }, [open, t]);

  const toggle = (agentId: string, checked: boolean) => {
    setFieldError(null);
    if (single) {
      setSelected(checked ? [agentId] : []);
      return;
    }
    setSelected(current => checked ? [...new Set([...current, agentId])] : current.filter(id => id !== agentId));
  };

  const submit = async () => {
    if (!selected.length || saving) return;
    if (fields.length) {
      const missing = missingRequiredClusterFields(fields, fieldValues);
      if (missing.length) {
        setFieldError(t('cluster.customFields.requiredMissing', { fields: missing.join(', ') }));
        return;
      }
    }
    const supplied = Object.fromEntries(Object.entries(fieldValues)
      .filter(([key, value]) => fields.some(field => String(field.id) === key) && !isEmptyClusterFieldValue(value)));
    setSaving(true);
    setError(null);
    try {
      const response = fields.length && Object.keys(supplied).length
        ? await addClusterAgents(cluster.id, selected, supplied)
        : await addClusterAgents(cluster.id, selected);
      if (response.code !== 200) throw new Error(response.message || 'add');
      message.success(t('cluster.addHosts.success', { count: selected.length }));
      await onChanged();
      onClose();
    } catch (failure) {
      setError(failure instanceof Error && failure.message ? failure.message : t('cluster.addHosts.failed'));
    } finally {
      setSaving(false);
    }
  };

  return <Modal
    open={open}
    title={single ? t('cluster.addHosts.singleTitle') : t('cluster.addHosts.batchTitle')}
    onCancel={saving ? undefined : onClose}
    onOk={() => void submit()}
    okButtonProps={{ disabled: !selected.length || loading }}
    confirmLoading={saving}
    closable={!saving}
    mask={{ closable: !saving }}
    keyboard={!saving}
    okText={t('cluster.addHosts.submit')}
    cancelText={t('common.cancel')}
    width="min(680px, calc(100vw - 24px))"
  >
    <Typography.Paragraph type="secondary">
      {single ? t('cluster.addHosts.singleHint') : t('cluster.addHosts.batchHint')}
    </Typography.Paragraph>
    {error && <Alert type="error" showIcon title={error} style={{ marginBottom: 12 }} />}
    {loading ? <Spin aria-label={t('common.loading')} /> : <>
      <Input
        aria-label={t('cluster.addHosts.search')}
        placeholder={t('cluster.addHosts.search')}
        value={query}
        onChange={event => setQuery(event.target.value)}
        allowClear
        disabled={saving}
      />
      <Typography.Paragraph style={{ margin: '10px 0' }}>
        {t('cluster.addHosts.selected', { count: selected.length })}
      </Typography.Paragraph>
      <div className="cluster-add-host-list">
        {!visible.length && <Empty description={t('cluster.addHosts.empty')} />}
        {visible.map(host => {
          const isChecked = selected.includes(host.id);
          return (
            <label
              key={host.id}
              className={`cluster-add-host-item${isChecked ? ' is-selected' : ''}`}
            >
              <Checkbox
                checked={isChecked}
                disabled={saving}
                onChange={event => toggle(host.id, event.target.checked)}
              >
                <span className="cluster-add-host-label">
                  <strong>{host.hostname || host.id}</strong>
                  {host.ip ? ` · ${host.ip}` : ''}
                </span>
              </Checkbox>
              {host.status === 1 ? (
                <span className="cluster-add-host-online">{t('cluster.agent.online')}</span>
              ) : (
                <Typography.Text type="secondary" style={{ fontSize: 12, flexShrink: 0 }}>
                  {t('cluster.agent.offline')}
                </Typography.Text>
              )}
            </label>
          );
        })}
      </div>
      {selected.length > 0 && fields.length > 0 && <div className="cluster-add-host-fields">
        <Typography.Title level={5}>{t('cluster.customFields.newHostValues')}</Typography.Title>
        <Typography.Paragraph type="secondary">
          {t('cluster.customFields.batchHint', { count: selected.length })}
        </Typography.Paragraph>
        {fieldError && <Alert type="error" showIcon title={fieldError} style={{ marginBottom: 12 }} />}
        <ClusterCustomFieldInputs
          fields={fields}
          values={fieldValues}
          disabled={saving}
          onChange={values => { setFieldError(null); setFieldValues(values); }}
        />
      </div>}
    </>}
  </Modal>;
}
