import { useEffect, useId, useRef, useState } from 'react';
import { Alert, Button, Input, InputNumber, Modal, Radio, Select, Space, Tabs, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import {
  confirmHostBatch, previewHostBatch, recoverHostBatchConfirmation,
  type HostBatchAction, type HostBatchPreview, type HostBatchReceipt, type HostBatchValues,
} from '../../../api/hostBatchOperations';
import type { HostCredentialVO } from '../../../types';
import { agentServiceOrigin } from './agentServiceOrigin';
import HostBatchTargetList from './HostBatchTargetList';
import {
  batchActionLabels, batchPreviewGroups, batchReasonKey, inventoryLabel, inventoryTarget, matchesInventoryTarget,
  previewTargetChanged, previewTargetKey, samePreviewTargets, selectionSignature,
} from './hostBatchTargets';

interface Props {
  action: HostBatchAction;
  selected: readonly HostCredentialVO[];
  selectedMatching: readonly HostCredentialVO[];
  ready: boolean;
  retryPreview?: HostBatchPreview;
  onClose: () => void;
  onHistory: () => void;
  onReceipt: (receipt: HostBatchReceipt) => void;
}

type Scope = 'matching' | 'all';
type ErrorKey = 'previewFailed' | 'stale' | 'confirmationUncertain';
const LOG_LEVELS = ['debug', 'info', 'warn', 'error'];
const MAX_TARGETS = 100;

function mixedValues(values: (number | string | null | undefined)[]) {
  return new Set(values.filter(value => value != null)).size > 1;
}

export default function HostBatchActionModal({
  action, selected, selectedMatching, ready, retryPreview, onClose, onHistory, onReceipt,
}: Props) {
  const { t } = useTranslation();
  const fieldId = useId();
  const [scopeChoice, setScopeChoice] = useState<Scope>();
  const [configAction, setConfigAction] = useState(action);
  const [values, setValues] = useState<HostBatchValues>({});
  const [review, setReview] = useState(() => retryPreview ? {
    preview: retryPreview, source: [] as readonly HostCredentialVO[], scope: 'all' as Scope,
  } : null);
  const [previousPreview, setPreviousPreview] = useState<HostBatchPreview>();
  const [busy, setBusy] = useState(false);
  const busyRef = useRef(false);
  const [error, setError] = useState<ErrorKey>();
  const preview = review?.preview;
  const bodyRef = useRef<HTMLDivElement>(null);
  useEffect(() => {
    const body = bodyRef.current?.closest('.ant-modal-body');
    if (body) body.scrollTop = 0;
  }, [preview?.id]);
  const currentAction = preview?.action ?? configAction;
  const scope = scopeChoice ?? (selected.length === selectedMatching.length ? 'all' : undefined);
  const source = scope === 'matching' ? selectedMatching : scope === 'all' ? selected : [];
  const selectionChanged = review && !retryPreview
    && (!ready || selectionSignature(review.source) !== selectionSignature(review.scope === 'all' ? selected : selectedMatching));
  const runtime = currentAction === 'UPDATE_CONFIG';
  const migration = currentAction === 'MIGRATE_CONNECTION';
  const configuration = runtime || migration;
  const removal = ['REMOVE_RECORD', 'UNINSTALL', 'ARCHIVE'].includes(currentAction);
  const targetOrigin = agentServiceOrigin(values.targetUrl?.trim());
  const heartbeatInvalid = values.heartbeatInterval != null
    && (!Number.isInteger(values.heartbeatInterval) || values.heartbeatInterval < 5 || values.heartbeatInterval > 3600);
  const canPreview = ready && scope != null && source.length > 0 && source.length <= MAX_TARGETS
    && source.every(row => inventoryTarget(row) != null)
    && (!runtime || (!heartbeatInvalid && (values.heartbeatInterval != null || values.logLevel != null)))
    && (!migration || Boolean(targetOrigin));
  const executable = preview?.targets.filter(row => row.applicability === 'EXECUTABLE') ?? [];
  const comparison = preview && previousPreview?.action === preview.action
    ? new Map(previousPreview.targets.map(row => [previewTargetKey(row), row])) : undefined;
  const removed = comparison && previousPreview
    ? previousPreview.targets.filter(row => !preview?.targets.some(target => previewTargetKey(target) === previewTargetKey(row)))
    : [];
  const uncertain = error === 'confirmationUncertain';
  const canConfirm = executable.length > 0 && !selectionChanged && error !== 'stale' && !uncertain
    && (!migration || (Boolean(agentServiceOrigin(preview?.values?.targetUrl)) && executable.filter(row => row.canary).length === 1));

  const openPreview = async () => {
    if (!canPreview || !scope || busyRef.current) return;
    const requested = source.map(inventoryTarget).filter(target => target != null);
    const update = runtime ? {
      ...(values.heartbeatInterval != null ? { heartbeatInterval: values.heartbeatInterval } : {}),
      ...(values.logLevel != null ? { logLevel: values.logLevel } : {}),
    } : migration ? { targetUrl: targetOrigin } : undefined;
    busyRef.current = true;
    setBusy(true);
    setError(undefined);
    try {
      const response = await previewHostBatch({ action: currentAction, targets: requested, ...(update ? { values: update } : {}) });
      if (response.code !== 200 || !response.data
        || response.data.action !== currentAction || !samePreviewTargets(response.data.targets, requested)) {
        setError('previewFailed');
        return;
      }
      setReview({ preview: response.data, source, scope });
    } catch {
      setError('previewFailed');
    } finally {
      busyRef.current = false;
      setBusy(false);
    }
  };

  const confirm = async (recover = false) => {
    if (!preview || busyRef.current || (recover ? !uncertain : !canConfirm)) return;
    busyRef.current = true;
    setBusy(true);
    try {
      const response = recover
        ? await recoverHostBatchConfirmation(preview.id, true)
        : await confirmHostBatch(preview.id);
      if (response.code === 200 && response.data?.id === preview.id) {
        onReceipt(response.data);
        return;
      }
      if (['BATCH_PREVIEW_EXPIRED', 'BATCH_PREVIEW_STALE'].includes(response.errorCode || '')) {
        setError('stale');
        return;
      }
      setError('confirmationUncertain');
    } catch {
      setError('confirmationUncertain');
    } finally {
      busyRef.current = false;
      setBusy(false);
    }
  };

  const goBack = () => {
    if (retryPreview) onClose();
    else {
      setPreviousPreview(preview);
      setReview(null);
      setError(undefined);
    }
  };
  const confirmLabel = migration
    ? t('inventoryBatchExperience.migrateCount', { count: executable.length })
    : t('inventoryBatchExperience.execute', {
      action: t(`inventoryBatchExperience.${batchActionLabels[currentAction]}`), count: executable.length,
    });
  const changeSection = (key: string) => {
    setConfigAction(key === 'connection' ? 'MIGRATE_CONNECTION' : 'UPDATE_CONFIG');
    setError(undefined);
  };
  const explainValues = (config: Omit<HostBatchValues, 'targetUrl'> | null | undefined) => <>
    {config?.heartbeatInterval != null && <Typography.Text>
      {t('hostLifecycle.config.heartbeat')}: {t('hostLifecycle.common.seconds', { value: config.heartbeatInterval })}
    </Typography.Text>}
    {config?.logLevel && LOG_LEVELS.includes(config.logLevel) && <Typography.Text>
      {t('hostLifecycle.config.logLevel')}: {config.logLevel}
    </Typography.Text>}
  </>;

  return <Modal
    open
    width={720}
    className="host-batch-dialog"
    title={t(`inventoryBatchExperience.${configuration && !preview ? 'configure' : batchActionLabels[currentAction]}`)}
    onCancel={() => { if (!busyRef.current) onClose(); }}
    closable={!busy}
    keyboard={!busy}
    mask={{ closable: !busy }}
    footer={preview ? <>
      {uncertain ? <>
        <Button disabled={busy} onClick={onHistory}>{t('inventoryBatchExperience.history')}</Button>
        <Button key="recover" type="primary" loading={busy} disabled={busy} onClick={() => void confirm(true)}>
          {t('inventoryBatchExperience.recoverApproval')}
        </Button>
      </> : <>
        <Button disabled={busy} onClick={goBack}>
          {t(error === 'stale' && !retryPreview ? 'inventoryBatchExperience.reviewAgain' : 'inventoryBatchExperience.back')}
        </Button>
        <Button key="confirm" type="primary" danger={removal} loading={busy} disabled={!canConfirm || busy}
          aria-label={confirmLabel} onClick={() => void confirm()}>
          {confirmLabel}
        </Button>
      </>}
    </> : <>
      <Button disabled={busy} onClick={onClose}>{t('hostLifecycle.common.cancel')}</Button>
      <Button key="preview" type="primary" loading={busy} disabled={!canPreview || busy}
        aria-label={t('inventoryBatchExperience.review')} onClick={() => void openPreview()}>
        {t('inventoryBatchExperience.review')}
      </Button>
    </>}
  >
    <div ref={bodyRef} className="host-batch-stack">
      {error && <Alert type={error === 'previewFailed' ? 'error' : 'warning'} showIcon
        title={t(`inventoryBatchExperience.${error}`)}
        description={uncertain ? t('inventoryBatchExperience.recoverHelp') : undefined}
      />}
      {(selectionChanged || (!preview && !ready)) && <Alert type="warning" showIcon title={t('inventoryBatchExperience.changedSelection')} />}
      {!preview && <>
        {selected.length !== selectedMatching.length && <div className="host-batch-group">
          <Typography.Text strong id={`${fieldId}-scope`}>{t('inventoryAudit.pickScope')}</Typography.Text>
          <Radio.Group
            aria-labelledby={`${fieldId}-scope`}
            value={scope}
            disabled={busy}
            onChange={event => { setScopeChoice(event.target.value as Scope); setError(undefined); }}
          >
            <Space vertical>
              <Radio value="matching">{t('inventoryAudit.scopeMatching', { count: selectedMatching.length })}</Radio>
              <Radio value="all">{t('inventoryAudit.scopeAll', { count: selected.length })}</Radio>
            </Space>
          </Radio.Group>
        </div>}
        {configuration && <Tabs
          activeKey={migration ? 'connection' : 'runtime'}
          onChange={changeSection}
          items={[
            {
              key: 'runtime',
              label: t('inventoryBatchExperience.runtimeSettings'),
              disabled: busy,
              children: <div className="host-batch-group">
                <Typography.Text type="secondary">{t('inventoryBatchExperience.sparseConfig')}</Typography.Text>
                <label htmlFor={`${fieldId}-heartbeat`}>{t('inventoryBatchExperience.changeHeartbeat')}</label>
                <InputNumber
                  id={`${fieldId}-heartbeat`}
                  min={5}
                  max={3600}
                  step={1}
                  style={{ width: '100%' }}
                  disabled={busy}
                  value={values.heartbeatInterval ?? null}
                  onChange={value => setValues(current => ({ ...current, heartbeatInterval: value ?? undefined }))}
                  placeholder={t(`inventoryBatchExperience.${mixedValues(source.map(row => row.runtime?.heartbeatInterval)) ? 'mixed' : 'unchanged'}`)}
                  status={heartbeatInvalid ? 'error' : undefined}
                />
                <Typography.Text type={heartbeatInvalid ? 'danger' : 'secondary'}>{t('hostLifecycle.config.heartbeatHint')}</Typography.Text>
                <label htmlFor={`${fieldId}-log`}>{t('inventoryBatchExperience.changeLogLevel')}</label>
                <Select
                  id={`${fieldId}-log`}
                  disabled={busy}
                  allowClear
                  value={values.logLevel}
                  onChange={value => setValues(current => ({ ...current, logLevel: value }))}
                  placeholder={t(`inventoryBatchExperience.${mixedValues(source.map(row => row.runtime?.logLevel)) ? 'mixed' : 'unchanged'}`)}
                  options={LOG_LEVELS.map(value => ({ value, label: value }))}
                />
              </div>,
            },
            {
              key: 'connection',
              label: t('inventoryBatchExperience.connectionSettings'),
              disabled: busy,
              children: <div className="host-batch-group">
                <Typography.Text type="secondary">{t('inventoryBatchExperience.connectionDescription')}</Typography.Text>
                <label htmlFor={`${fieldId}-address`}>{t('inventoryBatchExperience.targetAddress')}</label>
                <Input
                  id={`${fieldId}-address`}
                  value={values.targetUrl ?? ''}
                  disabled={busy}
                  autoComplete="off"
                  onChange={event => setValues(current => ({ ...current, targetUrl: event.target.value }))}
                  placeholder={t('hostLifecycle.migration.targetPlaceholder')}
                  status={values.targetUrl && !targetOrigin ? 'error' : undefined}
                />
                {values.targetUrl && !targetOrigin && <Typography.Text type="danger">
                  {t('hostLifecycle.migration.invalidUrl')}
                </Typography.Text>}
                {targetOrigin?.startsWith('http://') && <Alert type="warning" showIcon title={t('hostLifecycle.migration.httpWarning')} />}
              </div>,
            },
          ]}
        />}
        {scope && (source.length === 0
          ? <Alert type="info" showIcon title={t('inventoryBatchExperience.noTargets')} />
          : <section className="host-batch-group" aria-label={t('inventoryBatchExperience.targetList', { count: source.length })}>
            <Typography.Text strong>{t('inventoryBatchExperience.targetList', { count: source.length })}</Typography.Text>
            {source.length > MAX_TARGETS && <Alert type="warning" showIcon
              title={t('inventoryBatchExperience.targetLimit', { limit: MAX_TARGETS })}
            />}
            <HostBatchTargetList targets={source.map(row => ({
              ...inventoryTarget(row), ip: row.ip, label: inventoryLabel(row),
            }))} />
          </section>)}
      </>}
      {!configuration && <Alert type={removal ? 'warning' : 'info'} showIcon title={t(
        `inventoryBatchExperience.${batchActionLabels[currentAction]}Impact`,
      )} />}
      {preview && <>
        {retryPreview && <Alert type="info" showIcon title={t('inventoryBatchExperience.retryHelp')} />}
        {runtime && <Space vertical>
          <Typography.Text strong>{t('inventoryBatchExperience.runtimeSettings')}</Typography.Text>
          {explainValues(preview.values)}
          <Typography.Text type="secondary">{t('inventoryBatchExperience.sparseConfig')}</Typography.Text>
          {mixedValues(preview.targets.map(row => row.currentValues?.heartbeatInterval)) && <Typography.Text type="secondary">
            {t('inventoryBatchExperience.mixedHeartbeat')}
          </Typography.Text>}
          {mixedValues(preview.targets.map(row => row.currentValues?.logLevel)) && <Typography.Text type="secondary">
            {t('inventoryBatchExperience.mixedLogLevel')}
          </Typography.Text>}
        </Space>}
        {migration && <div className="host-batch-group">
          <Alert type="info" showIcon title={t('inventoryBatchExperience.canaryDescription')} />
          <Typography.Text className="host-batch-target-detail">
            {t('inventoryBatchExperience.targetAddress')}: {agentServiceOrigin(preview.values?.targetUrl) ?? '—'}
          </Typography.Text>
          <Typography.Text className="host-batch-target-detail">
            {t('inventoryBatchExperience.recommendedAddress')}: {agentServiceOrigin(preview.suggestedUrl) ?? t('inventoryBatchExperience.unavailable')}
          </Typography.Text>
        </div>}
        {batchPreviewGroups.map(group => {
          const targets = preview.targets.filter(row => row.applicability === group.applicability).map(row => {
            const inventory = review?.source.find(candidate => matchesInventoryTarget(row, inventoryTarget(candidate)));
            const previous = comparison?.get(previewTargetKey(row));
            const change = previous ? (previewTargetChanged(previous, row) ? 'status.stale' : undefined)
              : comparison ? 'addedToScope' : undefined;
            return { ...row, change, label: inventory ? inventoryLabel(inventory) : row.label, ip: row.ip ?? inventory?.ip };
          });
          if (targets.length === 0) return null;
          const title = t(`inventoryBatchExperience.${group.title}`, { count: targets.length });
          return <section key={group.applicability} aria-label={title}>
            <Typography.Text strong>{title}</Typography.Text>
            <HostBatchTargetList targets={targets} renderDetails={row => <Space vertical size={4}>
              {row.canary && <Tag color="processing">{t('inventoryBatchExperience.canary')}</Tag>}
              {row.change && <Tag color="warning">{t(`inventoryBatchExperience.${row.change}`)}</Tag>}
              {row.applicability !== 'EXECUTABLE' && <Typography.Text type="secondary">
                {t(batchReasonKey(row.reason)
                  ?? (row.applicability === 'MANUAL' ? 'inventoryBatchExperience.noteManual' : 'inventoryBatchExperience.previewExcluded'))}
              </Typography.Text>}
              {migration && <Typography.Text>
                {t('inventoryBatchExperience.verifiedAddress')}: {agentServiceOrigin(row.currentUrl) ?? t('inventoryBatchExperience.unverified')}
              </Typography.Text>}
              {runtime && row.currentValues && <Space wrap size={[8, 2]}>
                <Typography.Text type="secondary">{t('inventoryBatchExperience.currentConfig')}:</Typography.Text>
                {explainValues(row.currentValues)}
              </Space>}
            </Space>} />
          </section>;
        })}
        {removed.length > 0 && <section>
          <Typography.Text strong>{t('inventoryBatchExperience.removedFromScope', { count: removed.length })}</Typography.Text>
          <HostBatchTargetList targets={removed} />
        </section>}
      </>}
    </div>
  </Modal>;
}
