import { useEffect, useRef, useState } from 'react';
import { Alert, Button, Empty, Modal, Space, Spin, Tag, Typography } from 'antd';
import dayjs from 'dayjs';
import { useTranslation } from 'react-i18next';
import {
  continueHostBatch, getHostBatch, hasResumableHostBatchTargets, listHostBatches, recoverHostBatchConfirmation, retryHostBatch,
  type HostBatchPreview, type HostBatchReceipt, type HostBatchReceiptTarget,
} from '../../../api/hostBatchOperations';
import HostBatchTargetList, { BatchTargetTag } from './HostBatchTargetList';
import { agentServiceOrigin } from './agentServiceOrigin';
import {
  batchActionLabels, batchReasonKey, matchesInventoryTarget, publicId, receiptRetryTargets, receiptTargetsSignature,
} from './hostBatchTargets';

const receiptPollMs = 10_000;
const pendingStatuses = new Set(['PENDING', 'ACCEPTED', 'AWAITING_ONLINE']);

export function HostBatchHistoryModal({ onClose, onView }: {
  onClose: () => void;
  onView: (receipt: HostBatchReceipt) => void;
}) {
  const { t } = useTranslation();
  const [receipts, setReceipts] = useState<HostBatchReceipt[]>();
  const [error, setError] = useState(false);
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    let active = true;
    listHostBatches().then(response => {
      if (!active) return;
      if (response.code === 200 && Array.isArray(response.data)) {
        setReceipts(response.data);
        setError(false);
      } else setError(true);
    }).catch(() => { if (active) setError(true); });
    return () => { active = false; };
  }, [attempt]);

  return <Modal
    open
    width={720}
    className="host-batch-dialog"
    title={t('inventoryBatchExperience.history')}
    onCancel={onClose}
    footer={<Button onClick={onClose}>{t('hostLifecycle.common.close')}</Button>}
  >
    {error ? <Alert
      type="error"
      showIcon
      title={t('inventoryBatchExperience.historyFailed')}
      action={<Button size="small" onClick={() => setAttempt(count => count + 1)}>{t('hostLifecycle.common.retry')}</Button>}
    /> : !receipts ? <Spin /> : receipts.length === 0
      ? <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('inventoryBatchExperience.noHistory')} />
      : <ul className="host-batch-targets">
        {receipts.map(receipt => <li key={receipt.id}>
          <Typography.Text strong>{t(`inventoryBatchExperience.${batchActionLabels[receipt.action]}`)}</Typography.Text>
          <Typography.Text type="secondary">
            {dayjs(receipt.createdAt).format('YYYY-MM-DD HH:mm:ss Z')} · {t('inventoryBatchExperience.historyCount', { count: receipt.targets.length })}
          </Typography.Text>
          <Button style={{ alignSelf: 'flex-start' }} size="small" onClick={() => onView(receipt)}>
            {t('inventoryBatchExperience.viewTask')}
          </Button>
        </li>)}
      </ul>}
  </Modal>;
}

function receiptStatus(target: HostBatchReceiptTarget, receipt: HostBatchReceipt): [code: string, color: string] {
  switch (target.status) {
    case 'PENDING': return ['queued', 'processing'];
    case 'ACCEPTED': return receipt.action === 'MIGRATE_CONNECTION' ? ['waitingVerification', 'processing'] : ['accepted', 'processing'];
    case 'AWAITING_ONLINE': return ['waitingOnline', 'warning'];
    case 'COMPLETED': return [receipt.action === 'UPDATE_CONFIG' ? 'applied' : 'completed', 'success'];
    case 'FAILED': return ['failed', 'error'];
    case 'HELD': {
      const verified = receipt.targets.some(row => row.canary && row.status === 'COMPLETED');
      return [receipt.canContinue ? 'awaitingApproval' : verified ? 'heldUnavailable' : 'held', 'warning'];
    }
    case 'STALE': return ['stale', 'warning'];
    case 'SKIPPED': return [
      target.reason === 'BATCH_PREVIEW_STALE' ? 'stale' : target.applicability === 'MANUAL' ? 'manual' : 'skipped', 'default',
    ];
    default: return ['unknown', 'warning'];
  }
}

interface ReceiptProps {
  initialReceipt: HostBatchReceipt;
  onClose: () => void;
  onHistory: () => void;
  onChanged?: () => void;
  onRetry: (preview: HostBatchPreview, receipt: HostBatchReceipt) => void;
  onOpenProvisionHistory?: (credentialId: number, attemptId: string) => void;
}

export function HostBatchReceiptModal({
  initialReceipt, onClose, onHistory, onChanged, onRetry, onOpenProvisionHistory,
}: ReceiptProps) {
  const { t } = useTranslation();
  const [receipt, setReceipt] = useState(initialReceipt);
  const [refresh, setRefresh] = useState(0);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(false);
  const [actionError, setActionError] = useState<
    'continuationUncertain' | 'recoverUnavailable' | 'receiptFailed' | 'stale' | 'previewFailed'
  >();
  const [busy, setBusy] = useState(false);
  const busyRef = useRef(false);
  const [continuation, setContinuation] = useState<HostBatchReceiptTarget[]>();
  const [expansionApproval, setExpansionApproval] = useState<HostBatchReceiptTarget[]>();
  const receiptId = initialReceipt.id;
  const migration = receipt.action === 'MIGRATE_CONNECTION';
  const held = receipt.targets.filter(target => target.status === 'HELD');
  const retryable = receiptRetryTargets(receipt.targets);
  const dirtyContinuation = continuation && receiptTargetsSignature(held) !== receiptTargetsSignature(continuation);
  const canContinue = migration && receipt.canContinue && held.length > 0 && !error && !loading;

  useEffect(() => {
    let active = true;
    let timer: number;
    const load = async () => {
      try {
        const response = await getHostBatch(receiptId);
        if (!active) return;
        if (response.code === 200 && response.data && response.data.id === receiptId) {
          setReceipt(response.data);
          setError(false);
          if (response.data.targets.some(target => pendingStatuses.has(target.status))) {
            timer = window.setTimeout(load, receiptPollMs);
          }
        } else setError(true);
      } catch {
        if (active) setError(true);
      } finally {
        if (active) setLoading(false);
      }
    };
    if (!busy) void load();
    return () => { active = false; window.clearTimeout(timer); };
  }, [busy, receiptId, refresh]);

  const refreshReceipt = () => {
    setLoading(true);
    setActionError(undefined);
    setRefresh(version => version + 1);
  };

  const approve = async (recover = false) => {
    const approved = recover ? expansionApproval : continuation;
    if (!approved || busyRef.current || (!recover && (!canContinue || dirtyContinuation))) return;
    busyRef.current = true;
    setBusy(true);
    setActionError(undefined);
    let expansionRequested = recover;
    try {
      const latest = await getHostBatch(receiptId);
      if (latest.code !== 200 || !latest.data || latest.data.id !== receiptId) {
        setActionError(recover ? 'continuationUncertain' : 'receiptFailed');
        return;
      }
      setReceipt(latest.data);
      const expected = latest.data.targets.filter(row => row.status === 'HELD');
      if (recover && expected.length === 0) {
        if (!hasResumableHostBatchTargets(latest.data)) {
          setExpansionApproval(undefined);
          setContinuation(undefined);
          onChanged?.();
          return;
        }
        // An already expanded approval resumes only the original, never-claimed rows.
      } else if (!latest.data.canContinue || receiptTargetsSignature(expected) !== receiptTargetsSignature(approved)) {
        setExpansionApproval(undefined);
        setContinuation(undefined);
        setActionError('stale');
        return;
      }
      expansionRequested = true;
      setExpansionApproval(approved);
      const response = await continueHostBatch(receiptId);
      if (response.code === 200 && response.data && response.data.id === receiptId) {
        setReceipt(response.data);
        setExpansionApproval(undefined);
        setContinuation(undefined);
        onChanged?.();
      } else {
        setContinuation(undefined);
        const rejected = ['BATCH_PREVIEW_STALE', 'BATCH_CANARY_NOT_VERIFIED', 'BATCH_EXPANSION_UNAVAILABLE']
          .includes(response.errorCode ?? '');
        if (rejected) setExpansionApproval(undefined);
        setActionError(rejected ? 'stale' : 'continuationUncertain');
      }
    } catch {
      setContinuation(undefined);
      setActionError(expansionRequested ? 'continuationUncertain' : 'receiptFailed');
    } finally {
      busyRef.current = false;
      setLoading(true);
      setBusy(false);
    }
  };

  const recoverPending = async () => {
    if (busyRef.current || error || loading || !hasResumableHostBatchTargets(receipt)) return;
    busyRef.current = true;
    setBusy(true);
    setActionError(undefined);
    try {
      const recovered = await recoverHostBatchConfirmation(receiptId);
      if (recovered.code === 200 && recovered.data?.id === receiptId) {
        setReceipt(recovered.data);
        onChanged?.();
      } else setActionError('recoverUnavailable');
    } catch {
      setActionError('recoverUnavailable');
    } finally {
      busyRef.current = false;
      setLoading(true);
      setBusy(false);
    }
  };

  const reviewRetry = async () => {
    if (error || loading || !retryable.length || busyRef.current) return;
    busyRef.current = true;
    setBusy(true);
    setActionError(undefined);
    try {
      const response = await retryHostBatch(receiptId);
      if (response.code === 200 && response.data && response.data.action === receipt.action
        && response.data.targets.every(target => retryable.some(candidate =>
          matchesInventoryTarget(target, candidate.agentId ? { agentId: candidate.agentId }
            : candidate.credentialId != null ? { credentialId: candidate.credentialId } : undefined)))) {
        onRetry(response.data, receipt);
      } else setActionError('previewFailed');
    } catch {
      setActionError('previewFailed');
    } finally {
      busyRef.current = false;
      setBusy(false);
    }
  };

  return <Modal
    open
    width={720}
    className="host-batch-dialog"
    title={t('inventoryBatchExperience.receiptTitle', {
      operation: t(`inventoryBatchExperience.${batchActionLabels[receipt.action]}`),
    })}
    onCancel={() => { if (!busyRef.current) onClose(); }}
    closable={!busy}
    keyboard={!busy}
    mask={{ closable: !busy }}
    footer={continuation ? <>
      <Button disabled={busy} onClick={() => setContinuation(undefined)}>{t('inventoryBatchExperience.back')}</Button>
      <Button
        type="primary"
        loading={busy}
        disabled={busy || !canContinue || Boolean(dirtyContinuation)}
        aria-label={t('inventoryBatchExperience.approveCount', { count: continuation.length })}
        onClick={() => void approve()}
      >
        {t('inventoryBatchExperience.approveCount', { count: continuation.length })}
      </Button>
    </> : <>
      <Button disabled={busy} onClick={onHistory}>{t('inventoryBatchExperience.history')}</Button>
      <Button loading={loading} disabled={busy || loading} aria-label={t('inventoryBatchExperience.refreshReceipt')} onClick={refreshReceipt}>
        {t('inventoryBatchExperience.refreshReceipt')}
      </Button>
      {retryable.length > 0 && !error && <Button disabled={loading} loading={busy} onClick={() => void reviewRetry()}>
        {t('inventoryBatchExperience.retrySafe')}
      </Button>}
      {expansionApproval
        ? <Button type="primary" loading={busy} disabled={busy} onClick={() => void approve(true)}>
          {t('inventoryBatchExperience.recoverContinuation')}
        </Button>
        : canContinue && <Button type="primary" disabled={busy} onClick={() => setContinuation(held)}>
          {t('inventoryBatchExperience.approve')}
        </Button>}
      {!expansionApproval && !error && hasResumableHostBatchTargets(receipt) && <Button
        loading={busy}
        disabled={busy || loading}
        onClick={() => void recoverPending()}
        title={t('inventoryBatchExperience.recoverHelp')}
      >
        {t('inventoryBatchExperience.resumePending')}
      </Button>}
    </>}
  >
    <div className="host-batch-stack">
      {error && <Alert type="warning" showIcon title={t('inventoryBatchExperience.receiptFailed')} />}
      {actionError && <Alert type="warning" showIcon title={t(`inventoryBatchExperience.${actionError}`)}
        description={actionError === 'continuationUncertain' ? t('inventoryBatchExperience.recoverHelp') : undefined}
      />}
      {dirtyContinuation && <Alert type="warning" showIcon title={t('inventoryBatchExperience.stale')} />}
      <Typography.Text type="secondary">
        {t('inventoryBatchExperience.receiptId', { id: publicId(receipt.id) ?? '—' })} · {dayjs(receipt.createdAt).format('YYYY-MM-DD HH:mm:ss Z')}
      </Typography.Text>
      {migration && <Typography.Text className="host-batch-target-detail">
        {t('inventoryBatchExperience.targetAddress')}: {agentServiceOrigin(receipt.values?.targetUrl) ?? '—'}
      </Typography.Text>}
      {continuation
        ? <><Alert type="warning" showIcon title={t('inventoryBatchExperience.continueHelp')} />
          <HostBatchTargetList targets={continuation} /></>
        : <HostBatchTargetList targets={receipt.targets} renderDetails={target => {
          const [code, color] = receiptStatus(target, receipt);
          const agentId = publicId(target.agentId);
          const referenceId = publicId(target.referenceId);
          const credentialId = target.referenceCredentialId ?? target.credentialId;
          const verify = migration && (target.status === 'UNKNOWN' || target.status === 'ACCEPTED');
          const reasonKey = batchReasonKey(target.reason);
          return <Space vertical size={4}>
            <Space wrap size={[4, 4]}>
              <BatchTargetTag code={code} color={color} />
              {target.canary && <Tag color="processing">{t('inventoryBatchExperience.canary')}</Tag>}
              {retryable.includes(target) && <BatchTargetTag code="canRetry" color="warning" />}
            </Space>
            {verify && <Typography.Text type="secondary">{t('inventoryBatchExperience.verificationPending')}</Typography.Text>}
            {reasonKey && <Typography.Text type="secondary">{t(reasonKey)}</Typography.Text>}
            {target.applicability === 'MANUAL' && <Typography.Text type="secondary">
              {t('inventoryBatchExperience.noteManual')}
            </Typography.Text>}
            <Space wrap>
              {agentId && target.status !== 'COMPLETED' && <Button size="small" type="link" href={`/host/${encodeURIComponent(agentId)}`}>
                {t('inventoryBatchExperience.hostDetails')}
              </Button>}
              {onOpenProvisionHistory && target.referenceType === 'PROVISION_ATTEMPT' && credentialId != null && referenceId
                && <Button size="small" type="link" onClick={() => {
                  onClose();
                  onOpenProvisionHistory(credentialId, referenceId);
                }}>{t('inventoryBatchExperience.viewHistory')}</Button>}
            </Space>
          </Space>;
        }} />}
    </div>
  </Modal>;
}
