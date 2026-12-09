import { useEffect, useRef, useState } from 'react';
import { Alert, Modal, Radio, Select, Space, Spin } from 'antd';
import { useTranslation } from 'react-i18next';
import { changeReviewedClusterMembership, getClusterDetail, getClusterList } from '../../api/cluster';
import type { ClusterDetailVO, ClusterFieldValue, ClusterVO, HostCredentialVO } from '../../types';
import ClusterCustomFieldInputs from '../cluster/ClusterCustomFieldInputs';
import { missingRequiredClusterFields } from '../cluster/clusterCustomFields';
import { isRegisteredHost } from './hostInventory';

type Mode = 'ADD' | 'REMOVE';
type Scope = 'all' | 'matching';

export default function HostManualClusterModal({ mode, selected, matching, onClose, onChanged }: {
  mode: Mode;
  selected: readonly HostCredentialVO[];
  matching: readonly HostCredentialVO[];
  onClose: () => void;
  onChanged: () => void;
}) {
  const { t } = useTranslation();
  const [review] = useState(() => ({ selected: [...selected], matching: [...matching] }));
  const hidden = review.selected.length !== review.matching.length;
  const [scope, setScope] = useState<Scope | undefined>(hidden ? undefined : 'all');
  const [clusters, setClusters] = useState<ClusterVO[]>();
  const [clusterId, setClusterId] = useState<number>();
  const [detail, setDetail] = useState<ClusterDetailVO>();
  const [values, setValues] = useState<Record<string, ClusterFieldValue>>({});
  const [error, setError] = useState('');
  const [saving, setSaving] = useState(false);
  const pending = useRef(false);
  const [complete, setComplete] = useState(false);
  const [stale, setStale] = useState(false);
  const targets = scope === 'all' ? review.selected : scope === 'matching' ? review.matching : [];
  const adding = mode === 'ADD';
  const operationText = t(adding ? 'inventoryAudit.addToManualCluster' : 'inventoryAudit.removeFromManualCluster');
  const members = new Set(detail?.agents.map(agent => agent.id));
  const fields = detail?.customFields ?? [];
  const reason = (host: HostCredentialVO) => {
    if (!isRegisteredHost(host) || !host.agentId || !host.generation || host.archived || host.lifecycleState === 'DELETING') {
      return t('inventoryAudit.onlyRegistered');
    }
    return members.has(host.agentId) === adding
      ? t(adding ? 'classification.member' : 'inventoryAudit.notInCluster') : '';
  };
  const eligible = detail ? targets.filter(host => !reason(host)) : [];

  useEffect(() => {
    const controller = new AbortController();
    void getClusterList().then(response => {
      if (controller.signal.aborted) return;
      if (response.code !== 200 || !Array.isArray(response.data)) throw new Error('clusters');
      setClusters(response.data.filter(item => item.ruleSummary?.type !== 'RULE'));
    }).catch(() => { if (!controller.signal.aborted) setError(t('cluster.listLoadFailed')); });
    return () => controller.abort();
  }, [t]);

  useEffect(() => {
    if (clusterId == null) return;
    const controller = new AbortController();
    void getClusterDetail(clusterId, controller.signal).then(response => {
      if (controller.signal.aborted) return;
      if (response.code !== 200 || response.data?.id !== clusterId || response.data.ruleSummary?.type === 'RULE'
          || !response.data.membershipRevision) throw new Error('manual cluster unavailable');
      setDetail(response.data);
    }).catch(() => { if (!controller.signal.aborted) setError(t('inventoryAudit.membersUnavailable')); });
    return () => controller.abort();
  }, [clusterId, t]);

  const submit = async () => {
    if (complete) { onClose(); return; }
    if (pending.current || stale || !detail?.membershipRevision || !eligible.length) return;
    const missing = adding ? missingRequiredClusterFields(fields, values) : [];
    if (missing.length) {
      setError(t('cluster.customFields.requiredMissing', { fields: missing.join(', ') }));
      return;
    }
    pending.current = true;
    setSaving(true);
    setError('');
    try {
      const response = await changeReviewedClusterMembership(detail.id, {
        operation: mode,
        membershipRevision: detail.membershipRevision,
        generations: Object.fromEntries(eligible.map(host => [host.agentId!, host.generation!])),
        fieldValues: adding ? values : undefined,
      });
      if (response.code === 200) {
        setComplete(true);
        onChanged();
      } else if (response.errorCode === 'CLUSTER_CANDIDATE_CHANGED') {
        setStale(true);
        setError(t('inventoryAudit.scopeChanged'));
      } else setError(response.message || t('common.operationFailed'));
    } catch {
      setStale(true);
      setError(t('cluster.reconcileFailed'));
    } finally {
      pending.current = false;
      setSaving(false);
    }
  };
  const label = (host: HostCredentialVO) =>
    `${host.hostName || host.hostname || host.ip} · ${host.ip || '—'} · ${host.agentId || `#${host.id}`}`;

  return <Modal open title={operationText} onCancel={() => { if (!pending.current) onClose(); }} onOk={submit}
    confirmLoading={saving} closable={!saving} keyboard={!saving} mask={{ closable: !saving }}
    cancelButtonProps={{ disabled: saving, hidden: complete }}
    okText={complete ? t('common.close') : operationText}
    okButtonProps={{ disabled: !complete && (stale || !detail || !eligible.length) }}>
    <Space orientation="vertical" style={{ width: '100%' }} size={12}>
      {hidden && <Radio.Group value={scope} disabled={saving || complete} aria-label={t('inventoryAudit.pickScope')} onChange={event => setScope(event.target.value)}>
        <Space orientation="vertical">
          <Radio value="matching">{t('inventoryAudit.scopeMatching', { count: review.matching.length })}</Radio>
          <Radio value="all">{t('inventoryAudit.scopeAll', { count: review.selected.length })}</Radio>
        </Space>
      </Radio.Group>}
      <Select<number> style={{ width: '100%' }} value={clusterId} aria-label={t('cluster.title')}
        placeholder={t('inventoryAudit.chooseManualCluster')} disabled={saving || complete || !clusters}
        loading={!clusters && !error} showSearch={{ optionFilterProp: 'label' }}
        onChange={id => {
          setClusterId(id);
          setDetail(undefined);
          setValues({});
          setStale(false);
          setError('');
        }} options={clusters?.map(cluster => ({ value: cluster.id, label: cluster.name }))} />
      {clusterId != null && !detail && !error && <Spin size="small" />}
      {error && <Alert type="warning" title={error} />}
      {complete && <Alert type="success" title={t('inventoryAudit.membershipSaved', { count: eligible.length })} />}
      {detail && scope && <div className="inventory-selection-list">
        <strong>{t('inventoryAudit.eligible', { count: eligible.length })}</strong>
        <ul>{eligible.map(host => <li key={host.agentId}>{label(host)}</li>)}</ul>
        {eligible.length !== targets.length && <>
          <strong>{t('inventoryAudit.skipped', { count: targets.length - eligible.length })}</strong>
          <ul>{targets.filter(host => reason(host)).map(host => <li key={host.agentId ?? host.id}>
            {label(host)} <div className="inventory-context">{reason(host)}</div>
          </li>)}</ul>
        </>}
      </div>}
      {adding && fields.length > 0 && <ClusterCustomFieldInputs fields={fields} values={values}
        onChange={setValues} disabled={saving || complete} />}
    </Space>
  </Modal>;
}
