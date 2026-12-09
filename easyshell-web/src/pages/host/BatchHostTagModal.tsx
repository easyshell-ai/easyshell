import { useEffect, useRef, useState } from 'react';
import { Alert, Modal, Select } from 'antd';
import { useTranslation } from 'react-i18next';
import { addTagToAgent, getAgentTags, getTagList } from '../../api/tag';
import { getSessionEpoch } from '../../api/request';
import type { TagVO } from '../../types';

export interface BatchTagHost { agentId: string; name: string; identity?: string }

export default function BatchHostTagModal({ hosts, onClose, onChanged, validate }: {
  hosts: BatchTagHost[];
  onClose: () => void;
  onChanged: () => void;
  validate?: (targets: BatchTagHost[]) => Promise<boolean>;
}) {
  const { t } = useTranslation();
  const active = useRef(false);
  const submitting = useRef(false);
  const [tags, setTags] = useState<TagVO[]>();
  const [tagId, setTagId] = useState<number>();
  const [loadError, setLoadError] = useState(false);
  const [busy, setBusy] = useState(false);
  const [failed, setFailed] = useState<BatchTagHost[]>();
  const [scopeChanged, setScopeChanged] = useState(false);

  useEffect(() => {
    active.current = true;
    const epoch = getSessionEpoch();
    let cancelled = false;
    void getTagList().then(response => {
      if (cancelled || epoch !== getSessionEpoch()) return;
      if (response.code === 200 && Array.isArray(response.data)) setTags(response.data);
      else setLoadError(true);
    }).catch(() => { if (!cancelled && epoch === getSessionEpoch()) setLoadError(true); });
    return () => { cancelled = true; active.current = false; };
  }, []);

  async function submit() {
    const tag = tags?.find(item => item.id === tagId);
    if (!tag || submitting.current) return;
    const epoch = getSessionEpoch();
    const targets = failed ?? hosts;
    const remaining: BatchTagHost[] = [];
    submitting.current = true;
    setBusy(true);
    try {
      if (validate && !await validate(targets)) {
        if (active.current) setScopeChanged(true);
        return;
      }
      for (const host of targets) {
        if (!active.current || epoch !== getSessionEpoch()) return;
        const response = await addTagToAgent(tag.id, host.agentId, tag.name).catch(() => null);
        if (response?.code === 200) continue;
        if (!active.current || epoch !== getSessionEpoch()) return;
        const current = await getAgentTags(host.agentId).catch(() => null);
        if (!current?.data?.some(item => item.id === tag.id && item.name === tag.name)) remaining.push(host);
      }
      if (!active.current || epoch !== getSessionEpoch()) return;
      setFailed(remaining);
      onChanged();
    } finally {
      submitting.current = false;
      if (active.current) setBusy(false);
    }
  }

  return <Modal open title={t('inventoryTable.addTag', { count: hosts.length })}
    onCancel={busy ? undefined : onClose} onOk={failed?.length === 0 ? onClose : submit}
    confirmLoading={busy} closable={!busy} mask={{ closable: !busy }} keyboard={!busy}
    cancelButtonProps={{ disabled: busy, hidden: failed?.length === 0 }}
    okButtonProps={{ disabled: !tagId || scopeChanged }} okText={t(failed?.length === 0 ? 'common.close' : failed ? 'common.retry' : 'common.confirm')}>
    <div className="host-batch-tag-content">
      {loadError && <Alert type="error" title={t('common.requestFailed')} />}
      {scopeChanged && <Alert type="warning" title={t('inventoryAudit.scopeChanged')} />}
      <ul className="inventory-selection-list">{(failed ?? hosts).map(host => <li key={host.agentId}>{host.name} · {host.agentId}</li>)}</ul>
      <Select<number> showSearch={{ optionFilterProp: 'label' }} aria-label={t('host.tags')} placeholder={t('host.tags')}
        loading={!tags && !loadError} disabled={busy || !!failed || loadError} value={tagId} onChange={setTagId}
        options={tags?.map(tag => ({ value: tag.id, label: tag.name }))} />
      {failed && <Alert type={failed.length ? 'warning' : 'success'}
        title={t('inventoryTable.tagResult', { applied: hosts.length - failed.length, failed: failed.length })}
        description={failed.length ? failed.map(host => host.name).join('、') : undefined} />}
    </div>
  </Modal>;
}
