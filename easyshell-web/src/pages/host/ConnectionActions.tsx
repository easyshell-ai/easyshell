import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Descriptions, Input, Modal, Popconfirm, Space, message } from 'antd';
import { useTranslation } from 'react-i18next';
import type { HostCredentialVO, HostManagedConfirmation } from '../../types';
import { isActiveProvision, canDeployProvision } from './provisionState';
import { executeManagedOperation, prepareManagedOperation, reconcileProvision, takeoverProvision } from '../../api/provision';
import ProvisionHistory from './ProvisionHistory';
export default function ConnectionActions({ record, onDeploy, onArchive, onUpdated }: { record: HostCredentialVO; onDeploy: (id: number) => void; onArchive: (id: number) => void; onUpdated?: (record: HostCredentialVO) => void }) {
  const { t } = useTranslation();
  const [history, setHistory] = useState(false);
  const [confirmation, setConfirmation] = useState<HostManagedConfirmation | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [takeoverOpen, setTakeoverOpen] = useState(false);
  const [takeoverIp, setTakeoverIp] = useState('');
  const [takeoverError, setTakeoverError] = useState<string | null>(null);
  const [takeoverBusy, setTakeoverBusy] = useState(false);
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
  const managedReviewAvailable = available && Boolean(record.managedInstallAvailable);
  const takeoverAvailable = available && ['EXISTING_INSTALLATION', 'BLOCKED_EXISTING_INSTALLATION', 'FAILED', 'INTERRUPTED_UNKNOWN'].includes(record.provisionStatus);
  const takeoverConfirmed = Boolean(record.ip) && takeoverIp.trim().toLowerCase() === record.ip.toLowerCase();
  const submitTakeover = async () => {
    if (!record.id || takeoverBusy || !takeoverConfirmed) return;
    setTakeoverBusy(true); setTakeoverError(null);
    try {
      const response = await takeoverProvision(record.id, takeoverIp.trim());
      if (response.code !== 200 || response.data?.id !== record.id) throw new Error('takeover');
      onUpdated?.(response.data);
      setTakeoverOpen(false); setTakeoverIp('');
      message.success(t('host.takeoverQueued'));
    } catch {
      setTakeoverError(t('host.takeoverFailed'));
    } finally {
      setTakeoverBusy(false);
    }
  };
  if (record.archived) {
    return <Space size={[6, 6]} wrap>
      <Button size="small" disabled={!record.id} onClick={() => setHistory(true)}>{t('host.attemptHistory')}</Button>
      {history && record.id && <ProvisionHistory credentialId={record.id} onClose={() => setHistory(false)} />}
    </Space>;
  }
  return <Space size={[6, 6]} wrap>
    <Button size="small" disabled={!record.id || busy || !available} onClick={() => void action('INSPECT')}>{t('host.inspectTarget')}</Button>
    <Button size="small" disabled={!record.id || busy || !canDeployProvision(record)} onClick={() => { if (record.id) onDeploy(record.id); }}>{t('host.deploy')}</Button>
    <Button size="small" disabled={!record.id} onClick={() => setHistory(true)}>{t('host.attemptHistory')}</Button>
    {managedReviewAvailable && <Button size="small" disabled={busy} onClick={() => void action('REINSTALL')}>{t('host.managedReinstall')}</Button>}
    {managedReviewAvailable && <Button size="small" disabled={busy} onClick={() => void action('UNINSTALL')}>{t('host.managedUninstall')}</Button>}
    {takeoverAvailable && <Button danger size="small" disabled={busy} onClick={() => { setTakeoverError(null); setTakeoverIp(''); setTakeoverOpen(true); }}>{t('host.takeoverExisting')}</Button>}
    <Popconfirm title={t('host.archiveRecord')} onConfirm={() => { if (record.id) onArchive(record.id); }}>
      <Button size="small" disabled={!record.id || record.archived || isActiveProvision(record) || busy}>{t('host.archiveRecord')}</Button>
    </Popconfirm>
    {!available && <span style={{ maxWidth: '100%', fontSize: 12, whiteSpace: 'normal', overflowWrap: 'anywhere' }}>{t('host.eligibilityUnavailable')}</span>}
    {(record.provisionStatus === 'EXISTING_INSTALLATION'
      || record.provisionStatus === 'BLOCKED_EXISTING_INSTALLATION') && (
      <span style={{ maxWidth: '100%', fontSize: 12, whiteSpace: 'normal', overflowWrap: 'anywhere' }}>
        {t('host.existingInstallationHint')}
      </span>
    )}
    {error && <Alert type="warning" title={error} />}
    {history && record.id && <ProvisionHistory credentialId={record.id} onClose={() => setHistory(false)} />}
    <Modal open={!!confirmation} title={t('host.managedReview')} onCancel={() => { if (!busy) setConfirmation(null); }} onOk={() => void action('EXECUTE')} confirmLoading={busy}
      width="min(560px, calc(100vw - 24px))"
      okButtonProps={{ disabled: !confirmation || busy }}>
      {confirmation && <Descriptions column={1} items={Object.entries(confirmation).filter(([key]) => key !== 'id').map(([key, value]) => ({ key, label: key, children: String(value) }))} />}
    </Modal>
    <Modal open={takeoverOpen} title={t('host.takeoverTitle')} onCancel={() => { if (!takeoverBusy) setTakeoverOpen(false); }}
      onOk={() => void submitTakeover()} confirmLoading={takeoverBusy}
      okText={t('host.takeoverExisting')} okButtonProps={{ danger: true, disabled: takeoverBusy || !takeoverConfirmed }}
      width="min(560px, calc(100vw - 24px))">
      <Alert type="warning" showIcon title={t('host.takeoverWarning')} style={{ marginBottom: 16 }} />
      <div style={{ marginBottom: 8 }}>{t('host.takeoverConfirmLabel', { ip: record.ip })}</div>
      <Input value={takeoverIp} onChange={event => setTakeoverIp(event.target.value)} placeholder={record.ip} autoComplete="off" />
      {takeoverError && <Alert type="error" showIcon title={takeoverError} style={{ marginTop: 12 }} />}
    </Modal>
  </Space>;
}
