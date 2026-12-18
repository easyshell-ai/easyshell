import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { Alert, Button, Modal, Radio, Space, Spin } from 'antd';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import { confirmClusterDelete, getClusterDeletePreview, getClusterDetail, type ClusterDeletePreview } from '../../api/cluster';
import type { Agent, ClusterDetailVO, ClusterVO } from '../../types';
import { useClusterOwner } from './useClusterOwner';

async function readCluster(id: number, signal: AbortSignal) {
  const { code, data } = await getClusterDetail(id, signal);
  if (code !== 200 || data?.id !== id || !Array.isArray(data.agents)) throw new Error('detail');
  return data;
}

async function readDeletePreview(id: number) {
  const { code, data } = await getClusterDeletePreview(id);
  if (code !== 200 || data?.clusterId !== id || !data.confirmation) throw new Error('delete preview');
  return data;
}

export default function ClusterScopeModal({ mode, selected, matchingIds, onClose, onDeleted, onRemove }: {
  mode: 'delete' | 'members' | 'view';
  selected: ClusterVO[];
  matchingIds: Set<number>;
  onClose: () => void;
  onDeleted: (ids: number[]) => void;
  onRemove: (id: number) => void;
}) {
  const { t } = useTranslation();
  const matching = selected.filter(cluster => matchingIds.has(cluster.id));
  const hidden = matching.length !== selected.length;
  const [range, setRange] = useState<'matching' | 'all' | undefined>(hidden && mode === 'delete' ? undefined : 'all');
  const [targets, setTargets] = useState<ClusterVO[] | undefined>(range ? selected : undefined);
  const [details, setDetails] = useState<ClusterDetailVO[]>();
  const [previews, setPreviews] = useState<ClusterDeletePreview[]>();
  const [error, setError] = useState('');
  const [failures, setFailures] = useState<{ id: number; name: string; reason: string }[]>([]);
  const [busy, setBusy] = useState(false);
  const submitting = useRef(false);
  const current = useClusterOwner();

  useEffect(() => {
    if (!targets?.length || mode === 'view') return;
    const request = new AbortController();
    const active = () => !request.signal.aborted && current();
    const failure = () => { if (active()) setError(t('inventoryAudit.membersUnavailable')); };
    if (mode === 'delete') {
      void Promise.all(targets.map(cluster => readDeletePreview(cluster.id)))
        .then(result => { if (active()) setPreviews(result); }).catch(failure);
    } else {
      void Promise.all(targets.map(cluster => readCluster(cluster.id, request.signal)))
        .then(result => { if (active()) setDetails(result); }).catch(failure);
    }
    return () => request.abort();
  }, [current, mode, targets, t]);
  const selectedIds = new Set(selected.map(cluster => cluster.id));
  const scopeChanged = targets?.some(cluster => !selectedIds.has(cluster.id) || (range === 'matching' && !matchingIds.has(cluster.id)));
  const review = useRef(previews);
  useLayoutEffect(() => { review.current = scopeChanged ? undefined : previews; }, [previews, scopeChanged]);

  function chooseScope(value: 'matching' | 'all') {
    setRange(value);
    setPreviews(undefined);
    setError('');
    setFailures([]);
    setTargets(value === 'matching' ? matching : selected);
  }

  const submit = async () => {
    if (!current() || mode !== 'delete' || !previews?.length || submitting.current || error || scopeChanged || failures.length) return;
    submitting.current = true;
    setBusy(true);
    try {
      const fresh = await Promise.all(previews.map(cluster => readDeletePreview(cluster.clusterId)));
      if (!current()) return;
      if (review.current !== previews || fresh.some((cluster, index) => cluster.confirmation !== previews[index].confirmation)) {
        setError(t('inventoryAudit.clusterDeleteVersionChanged'));
        return;
      }
      const results = await Promise.all(fresh.map(async preview => {
        const result = await confirmClusterDelete(preview.clusterId, preview.confirmation).catch(() => null);
        const reason = result ? result.message || t('common.deleteFailed') : t('inventoryAudit.clusterDeleteUnverified');
        return { preview, success: result?.code === 200, reason };
      }));
      if (!current()) return;
      setFailures(results.filter(result => !result.success).map(({ preview, reason }) => ({
        id: preview.clusterId, name: preview.name, reason,
      })));
      const deleted = results.filter(result => result.success).map(result => result.preview.clusterId);
      if (deleted.length) onDeleted(deleted);
      if (deleted.length === results.length) onClose();
    } catch {
      if (current()) setError(t('inventoryAudit.clusterDeleteVersionChanged'));
    } finally {
      submitting.current = false;
      if (current()) setBusy(false);
    }
  };

  const rows = previews ?? [];
  const members = new Map<string, { agent: Agent; clusters: ClusterDetailVO[] }>();
  for (const detail of details ?? []) {
    for (const agent of detail.agents) {
      const entry = members.get(agent.id) ?? { agent, clusters: [] };
      entry.clusters.push(detail);
      members.set(agent.id, entry);
    }
  }
  const deleteLabel = (targets?.length ?? 0) > 1
    ? t('inventoryAudit.clusterDeleteMany', { count: targets?.length }) : t('inventoryAudit.clusterDelete');

  return <Modal open title={mode === 'delete' ? deleteLabel
    : t(mode === 'members' ? 'inventoryAudit.clusterMembers' : 'inventoryAudit.reviewSelected')}
    onCancel={() => { if (!submitting.current) onClose(); }} onOk={submit}
    okText={deleteLabel} cancelText={t('common.cancel')}
    confirmLoading={busy} closable={!busy} keyboard={!busy} mask={{ closable: !busy }}
    cancelButtonProps={{ disabled: busy }}
    okButtonProps={{ danger: true, disabled: !rows.length || !!error || scopeChanged || !!failures.length }}
    footer={mode === 'delete' ? undefined : <Button onClick={onClose}>{t('common.close')}</Button>}>
    {hidden && mode === 'delete' && <Radio.Group value={range} disabled={busy} onChange={event => chooseScope(event.target.value)}
      aria-label={t('inventoryAudit.pickScope')}>
      <Space orientation="vertical">
        <Radio value="matching">{t('inventoryAudit.scopeMatching', { count: matching.length })}</Radio>
        <Radio value="all">{t('inventoryAudit.scopeAll', { count: selected.length })}</Radio>
      </Space>
    </Radio.Group>}
    {mode === 'view' && <ul className="inventory-selection-list">
      {selected.map(cluster => <li key={cluster.id}>{cluster.name} · #{cluster.id}
        <Button type="link" size="small" onClick={() => onRemove(cluster.id)}>{t('cluster.remove')}</Button>
      </li>)}
    </ul>}
    {mode !== 'view' && !!targets?.length && !previews && !details && !error && <Spin size="small" />}
    {(error || scopeChanged) && <Alert type="warning" title={error || t('inventoryAudit.scopeChanged')} />}
    {mode === 'delete' && <Space orientation="vertical" size={12}>
      <ul className="inventory-selection-list">
        {rows.map(cluster => <li key={cluster.clusterId}>
          <strong>{cluster.name} · #{cluster.clusterId}</strong>
          <div>{t(cluster.rule ? 'ruleCluster.type.RULE' : 'ruleCluster.type.MANUAL')}
            {' · '}{t('inventoryAudit.visibleMembers', { count: cluster.visibleMemberCount })}</div>
          {cluster.customFieldCount > 0 && <div>{t('inventoryAudit.clusterDeleteFields', { count: cluster.customFieldCount })}</div>}
        </li>)}
      </ul>
      <Alert type="warning" title={t('inventoryAudit.clusterDeleteImpact')} description={<>
        {rows.some(cluster => cluster.rule) && <div>{t('inventoryAudit.clusterDeleteRule')}</div>}
        <div>{t('inventoryAudit.frozenTaskTargets')}</div>
      </>} />
      {failures.map(item => <Alert key={item.id} type="error" title={`${item.name} · #${item.id} · ${item.reason}`} />)}
    </Space>}
    {mode === 'members' && details && <ul className="inventory-selection-list">
      {[...members.values()].map(({ agent, clusters }) => <li key={agent.id}>
        <Link to={`/host/${encodeURIComponent(agent.id)}`}>{agent.hostname || agent.id}</Link>
        {' · '}{agent.ip || '—'} · {agent.id}
        <div className="inventory-context">{clusters.map(cluster => cluster.name).join(' · ')}</div>
      </li>)}
      {!members.size && <li>{t('inventoryAudit.visibleMembers', { count: 0 })}</li>}
    </ul>}
  </Modal>;
}
