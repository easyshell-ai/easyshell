import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Descriptions, Modal, Popconfirm, Space } from 'antd';
import { useTranslation } from 'react-i18next';
import type { HostCredentialVO, HostManagedConfirmation } from '../../types';
import { isActiveProvision, canDeployProvision } from './provisionState';
import { executeManagedOperation, prepareManagedOperation, reconcileProvision } from '../../api/provision';
import ProvisionHistory from './ProvisionHistory';
export default function ConnectionActions({ record, onDeploy, onArchive, onUpdated }: { record: HostCredentialVO; onDeploy: (id: number) => void; onArchive: (id: number) => void; onUpdated?: (record: HostCredentialVO) => void }) {
  const { t } = useTranslation();
  const [history, setHistory] = useState(false);
  const [confirmation, setConfirmation] = useState<HostManagedConfirmation | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const lock = useRef(false), generation = useRef(0);
  const liveTarget = useRef(record.targetRevision);
  useEffect(() => { liveTarget.current = record.targetRevision; setConfirmation(null); ++generation.current; lock.current = false; setBusy(false); }, [record.id, record.targetRevision]);
  useEffect(() => () => { ++generation.current; }, [record.id]);
  const action = async (operation: 'INSPECT' | 'REINSTALL' | 'UNINSTALL' | 'EXECUTE') => {
    if (!record.id || lock.current) return;
    lock.current = true; setBusy(true); setError(null);
    const request = ++generation.current, id = record.id;
    try {
      if (operation === 'REINSTALL' || operation === 'UNINSTALL') {
        const response = await prepareManagedOperation(id, operation);
        if (request !== generation.current) return;
        if (response.code !== 200 || !response.data?.id || !response.data.installId || !Number.isSafeInteger(response.data.installRevision) || response.data.installRevision < 1 || !Number.isFinite(Date.parse(response.data.expiresAt)) || response.data.operation !== operation || response.data.targetRevision !== record.targetRevision) throw new Error('prepare');
        setConfirmation(response.data);
      } else {
        if (operation === 'EXECUTE' && (!confirmation || confirmation.targetRevision !== liveTarget.current || Date.parse(confirmation.expiresAt) <= Date.now())) throw new Error('expired');
        const response = operation === 'INSPECT' ? await reconcileProvision(id) : await executeManagedOperation(id, confirmation!.id);
        if (request !== generation.current) return;
        if (response.code !== 200 || response.data?.id !== id) throw new Error('write');
        onUpdated?.(response.data); setConfirmation(null);
      }
    } catch { if (request === generation.current) { setError(t('host.managedUnavailable')); setConfirmation(null); } }
    finally { if (request === generation.current) { lock.current = false; setBusy(false); } }
  };
  const available = !record.archived && !isActiveProvision(record) && typeof record.targetRevision === 'number' && record.targetRevision > 0;
  const managedReviewAvailable = available && Boolean(record.inspectedAt);
  return <Space size={[6, 6]} wrap>
    <Button size="small" disabled={!record.id || busy || !available} onClick={() => void action('INSPECT')}>{t('host.inspectTarget')}</Button>
    <Button size="small" disabled={!record.id || busy || !canDeployProvision(record)} onClick={() => { if (record.id) onDeploy(record.id); }}>{t('host.deploy')}</Button>
    <Button size="small" disabled={!record.id} onClick={() => setHistory(true)}>{t('host.attemptHistory')}</Button>
    <Button size="small" disabled={!managedReviewAvailable || busy} onClick={() => void action('REINSTALL')}>{t('host.reviewReinstall')}</Button>
    <Button size="small" disabled={!managedReviewAvailable || busy} onClick={() => void action('UNINSTALL')}>{t('host.reviewUninstall')}</Button>
    <Popconfirm title={t('host.archiveRecord')} onConfirm={() => { if (record.id) onArchive(record.id); }}>
      <Button size="small" disabled={!record.id || record.archived || isActiveProvision(record) || busy}>{t('host.archiveRecord')}</Button>
    </Popconfirm>
    {!available && <span style={{ maxWidth: '100%', fontSize: 12, whiteSpace: 'normal', overflowWrap: 'anywhere' }}>{t('host.eligibilityUnavailable')}</span>}
    {error && <Alert type="warning" title={error} />}
    {history && record.id && <ProvisionHistory credentialId={record.id} onClose={() => setHistory(false)} />}
    <Modal open={!!confirmation} title={t('host.managedReview')} onCancel={() => { if (!busy) setConfirmation(null); }} onOk={() => void action('EXECUTE')} confirmLoading={busy}
      width="min(560px, calc(100vw - 24px))"
      okButtonProps={{ disabled: !confirmation || busy }}>
      {confirmation && <Descriptions column={1} items={Object.entries(confirmation).filter(([key]) => key !== 'id').map(([key, value]) => ({ key, label: key, children: String(value) }))} />}
    </Modal>
  </Space>;
}
