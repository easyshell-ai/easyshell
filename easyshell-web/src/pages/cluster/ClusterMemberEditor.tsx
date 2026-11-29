import { useCallback, useEffect, useRef, useState } from 'react';
import { Alert, Button, Checkbox, Divider, Empty, Input, Modal, Space, Spin, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { addClusterAgents, getClusterDetail, removeClusterAgent } from '../../api/cluster';
import { getHostList } from '../../api/host';
import type { Agent, ClusterCustomField, ClusterDetailVO, ClusterFieldValue } from '../../types';
import ClusterCustomFieldInputs from './ClusterCustomFieldInputs';
import { isEmptyClusterFieldValue, missingRequiredClusterFields } from './clusterCustomFields';

interface Props { clusterId: number; onClose: () => void; onReconciled: (detail: ClusterDetailVO) => void }
export default function ClusterMemberEditor({ clusterId, onClose, onReconciled }: Props) {
  const { t } = useTranslation();
  const generation = useRef(0);
  const writing = useRef(false);
  const [status, setStatus] = useState<'loading' | 'ready' | 'error'>('loading');
  const [catalog, setCatalog] = useState<Agent[]>([]);
  const [existing, setExisting] = useState<string[]>([]);
  const [selected, setSelected] = useState<string[]>([]);
  const [query, setQuery] = useState('');
  const [customFields, setCustomFields] = useState<ClusterCustomField[]>([]);
  const [fieldValues, setFieldValues] = useState<Record<string, ClusterFieldValue>>({});
  const [fieldError, setFieldError] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);
  const [notice, setNotice] = useState<'partial' | 'reconcileFailed' | null>(null);
  const [unresolved, setUnresolved] = useState<string[]>([]);
  const desiredRef = useRef<string[] | null>(null);
  const load = useCallback(async () => {
    const request = ++generation.current;
    setStatus('loading');
    try {
      const [detail, hosts] = await Promise.all([getClusterDetail(clusterId), getHostList()]);
      if (request !== generation.current) return;
      if (detail.code !== 200 || detail.data?.id !== clusterId || !Array.isArray(detail.data.agents) || hosts.code !== 200 || !Array.isArray(hosts.data)) throw new Error('catalog');
      const ids = detail.data.agents.map(agent => agent.id);
      const desired = desiredRef.current;
      setCatalog([...new Map([...hosts.data, ...detail.data.agents].map(agent => [agent.id, agent])).values()]);
      const fields = Array.isArray(detail.data.customFields) ? detail.data.customFields : [];
      setCustomFields(fields);
      setFieldValues(current => Object.fromEntries(Object.entries(current)
        .filter(([key]) => fields.some(field => String(field.id) === key))));
      setExisting(ids);
      setSelected(desired ?? ids);
      setUnresolved(desired ? [...new Set([...desired, ...ids])].filter(id => desired.includes(id) !== ids.includes(id)) : []);
      setStatus('ready');
      writing.current = false;
      setSaving(false);
      onReconciled(detail.data);
    } catch {
      if (request !== generation.current) return;
      setStatus('error');
      if (desiredRef.current) setNotice('reconcileFailed');
    }
  }, [clusterId, onReconciled]);
  useEffect(() => { void load(); return () => { ++generation.current; }; }, [load]);
  const submit = async () => {
    if (writing.current || status !== 'ready') return;
    writing.current = true;
    setSaving(true);
    const request = generation.current, target = clusterId, desired = [...selected];
    desiredRef.current = desired;
    const additions = desired.filter(id => !existing.includes(id));
    const removals = existing.filter(id => !desired.includes(id));
    if (additions.length > 0 && customFields.length > 0) {
      const missing = missingRequiredClusterFields(customFields, fieldValues);
      if (missing.length > 0) {
        setFieldError(t('cluster.customFields.requiredMissing', { fields: missing.join(', ') }));
        writing.current = false;
        setSaving(false);
        return;
      }
      setFieldError(null);
    }
    const supplied = Object.fromEntries(Object.entries(fieldValues)
      .filter(([key, value]) => customFields.some(field => String(field.id) === key) && !isEmptyClusterFieldValue(value)));
    const addCall = additions.length
      ? (customFields.length > 0 && Object.keys(supplied).length > 0
        ? addClusterAgents(target, additions, supplied)
        : addClusterAgents(target, additions))
      : null;
    const calls = [...(addCall ? [addCall] : []), ...removals.map(id => removeClusterAgent(target, id))];
    const results = await Promise.allSettled(calls);
    if (request !== generation.current) return;
    const failed = results.some(result => result.status === 'rejected' || result.value.code !== 200);
    // Every write is followed by an authoritative read, including successful envelopes.
    setStatus('loading');
    try {
      const response = await getClusterDetail(target);
      if (request !== generation.current) return;
      if (response.code !== 200 || response.data?.id !== target || !Array.isArray(response.data.agents)) throw new Error('reconcile');
      const ids = response.data.agents.map(agent => agent.id);
      const pending = [...new Set([...desired, ...ids])].filter(id => desired.includes(id) !== ids.includes(id));
      setCatalog(current => [...new Map([...current, ...response.data.agents].map(agent => [agent.id, agent])).values()]);
      setExisting(ids);
      setUnresolved(pending);
      setStatus('ready');
      onReconciled(response.data);
      if (!failed && !pending.length) onClose();
      else setNotice('partial');
    } catch {
      if (request === generation.current) { setStatus('error'); setNotice('reconcileFailed'); }
    } finally {
      if (request === generation.current) { writing.current = false; setSaving(false); }
    }
  };
  const visible = catalog.filter(agent => `${agent.hostname} ${agent.ip} ${agent.id}`.toLowerCase().includes(query.toLowerCase()));
  return <Modal open title={t('cluster.assignAgentsTitle')} onCancel={saving ? undefined : onClose} closable={!saving} mask={{ closable: !saving }} keyboard={!saving}
    onOk={() => void submit()} confirmLoading={saving} okButtonProps={{ disabled: status !== 'ready' }} cancelButtonProps={{ disabled: saving }} okText={t('common.save')} cancelText={t('common.cancel')} width={640}>
    {notice && <Alert type="warning" showIcon message={t(`cluster.${notice}`)} description={notice === 'partial' ? t('cluster.unresolved', { count: unresolved.length }) : undefined} style={{ marginBottom: 12 }} />}
    {unresolved.length > 0 && <ul aria-label={t('cluster.unresolvedChanges')}>{unresolved.map(id => {
      const agent = catalog.find(item => item.id === id);
      return <li key={id}>{selected.includes(id) ? t('cluster.pendingAdd') : t('cluster.pendingRemove')}: {agent?.hostname || id} · {agent?.ip || id}</li>;
    })}</ul>}
    {status === 'error' ? <Alert type="error" showIcon message={t('cluster.membersLoadFailed')} action={<Button onClick={() => void load()}>{t('common.refresh')}</Button>} />
      : status === 'loading' ? <Spin aria-label={t('common.loading')} /> : <>
        <Input aria-label={t('cluster.searchMembers')} placeholder={t('cluster.searchMembers')} value={query} onChange={event => setQuery(event.target.value)} allowClear disabled={saving} />
        <Typography.Paragraph style={{ marginTop: 12 }}>{t('cluster.selectedCount', { count: selected.length })}</Typography.Paragraph>
        <div style={{ maxHeight: 360, overflowY: 'auto' }}>
          {!visible.length && <Empty description={t('cluster.noMatchingMembers')} />}
          <Space orientation="vertical" style={{ width: '100%' }}>
            {visible.map(agent => <Checkbox key={agent.id} disabled={saving} checked={selected.includes(agent.id)} onChange={event => setSelected(ids => event.target.checked ? [...ids, agent.id] : ids.filter(id => id !== agent.id))}>
              <span style={{ overflowWrap: 'anywhere' }}>{agent.hostname || agent.id} · {agent.ip}</span>
            </Checkbox>)}
          </Space>
        </div>
        {selected.filter(id => !existing.includes(id)).length > 0 && customFields.length > 0 && <>
          <Divider />
          <Typography.Title level={5}>{t('cluster.customFields.newHostValues')}</Typography.Title>
          <Typography.Paragraph type="secondary" style={{ marginTop: -4 }}>
            {t('cluster.customFields.batchHint', { count: selected.filter(id => !existing.includes(id)).length })}
          </Typography.Paragraph>
          {fieldError && <Alert type="error" showIcon title={fieldError} style={{ marginBottom: 12 }} />}
          <ClusterCustomFieldInputs
            fields={customFields}
            values={fieldValues}
            disabled={saving}
            onChange={values => { setFieldError(null); setFieldValues(values); }}
          />
        </>}
      </>}
  </Modal>;
}
