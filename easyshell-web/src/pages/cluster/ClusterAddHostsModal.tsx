import { useEffect, useRef, useState } from 'react';
import { Alert, Checkbox, Empty, Input, Modal, Spin, Typography, message } from 'antd';
import { useTranslation } from 'react-i18next';
import { addClusterAgents, getClusterDetail } from '../../api/cluster';
import { getHostList } from '../../api/host';
import type { Agent, ClusterDetailVO, ClusterFieldValue } from '../../types';
import type { PreviewCandidate } from './ClassificationPreviewPanel';
import ClusterCustomFieldInputs from './ClusterCustomFieldInputs';
import { isEmptyClusterFieldValue, missingRequiredClusterFields } from './clusterCustomFields';
import { useClusterOwner } from './useClusterOwner';

interface Props {
  open: boolean;
  cluster: ClusterDetailVO;
  single?: boolean;
  previewCandidates?: PreviewCandidate[];
  onClose: () => void;
  onChanged: () => Promise<ClusterDetailVO | undefined>;
}

/** Shared add flow for one host and for a batch; batch values apply to every new host. */
export default function ClusterAddHostsModal({ open, cluster, single = false, previewCandidates, onClose, onChanged }: Props) {
  const { t } = useTranslation();
  const clusterId = cluster.id;
  const [reviewDetail, setReviewDetail] = useState<ClusterDetailVO>();
  const [hosts, setHosts] = useState<Agent[]>([]);
  const [selected, setSelected] = useState<string[]>([]);
  const [query, setQuery] = useState('');
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [fieldError, setFieldError] = useState<string | null>(null);
  const [fieldValues, setFieldValues] = useState<Record<string, ClusterFieldValue>>({});
  const active = useClusterOwner();
  const writing = useRef(false);
  const current = reviewDetail ?? cluster;
  const fields = current.customFields ?? [];
  const existing = new Set([...current.agents, ...cluster.agents].map(agent => agent.id));
  const available = hosts.filter(host => !existing.has(host.id) && (!previewCandidates ||
    previewCandidates.some(candidate => candidate.agentId === host.id && candidate.generation === host.generation)));
  const selectedIds = selected.filter(id => available.some(host => host.id === id));
  const visible = available.filter(host =>
    `${host.hostname || ''} ${host.ip || ''} ${host.id}`.toLowerCase().includes(query.toLowerCase()));

  useEffect(() => {
    if (!open) return;
    const request = new AbortController();
    const ownsRead = () => !request.signal.aborted && active();
    Promise.all([getHostList(request.signal), previewCandidates ? getClusterDetail(clusterId, request.signal) : null])
      .then(([response, detail]) => {
        if (!ownsRead()) return;
        if (response.code !== 200 || !Array.isArray(response.data)) throw new Error('hosts');
        if (detail) {
          if (detail.code !== 200 || detail.data?.id !== clusterId || !Array.isArray(detail.data.agents)
            || detail.data.ruleSummary?.type === 'RULE') throw new Error('cluster');
          setReviewDetail(detail.data);
          const members = new Set(detail.data.agents.map(agent => agent.id));
          setSelected(response.data
            .filter(host => !members.has(host.id) && previewCandidates?.some(candidate =>
              candidate.agentId === host.id && candidate.generation === host.generation))
            .map(host => host.id));
        }
        setHosts(response.data);
      })
      .catch(() => {
        if (ownsRead()) setError(t(previewCandidates ? 'cluster.membersLoadFailed' : 'cluster.addHosts.loadFailed'));
      })
      .finally(() => { if (ownsRead()) setLoading(false); });
    return () => request.abort();
  }, [active, clusterId, open, previewCandidates, t]);

  const toggle = (agentId: string, checked: boolean) => {
    setFieldError(null);
    if (single) {
      setSelected(checked ? [agentId] : []);
      return;
    }
    setSelected(current => checked ? [...new Set([...current, agentId])] : current.filter(id => id !== agentId));
  };

  const submit = async () => {
    if (!active() || !selectedIds.length || writing.current || loading) return;
    if (fields.length) {
      const missing = missingRequiredClusterFields(fields, fieldValues);
      if (missing.length) {
        setFieldError(t('cluster.customFields.requiredMissing', { fields: missing.join(', ') }));
        return;
      }
    }
    const supplied = Object.fromEntries(Object.entries(fieldValues)
      .filter(([key, value]) => fields.some(field => String(field.id) === key) && !isEmptyClusterFieldValue(value)));
    writing.current = true;
    setSaving(true);
    setError(null);
    let failure: string | undefined;
    let candidateChanged = false;
    const expectedGenerations = previewCandidates && Object.fromEntries(previewCandidates
      .filter(candidate => selectedIds.includes(candidate.agentId))
      .map(({ agentId, generation }) => [agentId, generation]));
    const values = Object.keys(supplied).length ? supplied : undefined;
    try {
      const response = expectedGenerations
        ? await addClusterAgents(clusterId, selectedIds, values, expectedGenerations)
        : values ? await addClusterAgents(clusterId, selectedIds, values) : await addClusterAgents(clusterId, selectedIds);
      candidateChanged = response.errorCode === 'CLUSTER_CANDIDATE_CHANGED';
      if (response.code !== 200) failure = response.message || t('cluster.addHosts.failed');
    } catch {
      failure = t('cluster.addHosts.failed');
    }
    if (!active()) return;
    const updated = await onChanged().catch(() => undefined);
    if (!active()) return;
    writing.current = false;
    setSaving(false);
    if (candidateChanged) message.warning(t('classification.candidatesChanged'));
    else if (updated?.id !== clusterId || !Array.isArray(updated.agents)
      || (current.membershipRevision != null && (updated.membershipRevision ?? -1) < current.membershipRevision)) {
      message.warning(t('cluster.reconcileFailed'));
    } else if (selectedIds.every(id => updated.agents.some(agent => agent.id === id
      && (!expectedGenerations || agent.generation === expectedGenerations[id])))) {
      message.success(t('classification.membersVerified'));
    } else if (failure) {
      if (previewCandidates) setReviewDetail(updated);
      setError(failure);
      return;
    } else message.warning(t('cluster.partial'));
    onClose();
  };

  return <Modal
    open={open}
    title={single ? t('cluster.addHosts.singleTitle') : t('cluster.addHosts.batchTitle')}
    onCancel={saving ? undefined : onClose}
    onOk={() => void submit()}
    okButtonProps={{ disabled: !selectedIds.length || loading }}
    cancelButtonProps={{ disabled: saving }}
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
    {previewCandidates && !loading && !error && available.length < previewCandidates.length && (
      <Alert type="warning" showIcon title={t('classification.candidatesChanged')} style={{ marginBottom: 12 }} />
    )}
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
        {t('cluster.addHosts.selected', { count: selectedIds.length })}
      </Typography.Paragraph>
      <div className="cluster-add-host-list">
        {!visible.length && <Empty description={t('cluster.addHosts.empty')} />}
        {visible.map(host => {
          const isChecked = selectedIds.includes(host.id);
          return (
            <div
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
            </div>
          );
        })}
      </div>
      {selectedIds.length > 0 && fields.length > 0 && <div className="cluster-add-host-fields">
        <Typography.Title level={5}>{t('cluster.customFields.newHostValues')}</Typography.Title>
        <Typography.Paragraph type="secondary">
          {t('cluster.customFields.batchHint', { count: selectedIds.length })}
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
