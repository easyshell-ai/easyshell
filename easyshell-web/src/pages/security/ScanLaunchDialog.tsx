import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Descriptions,
  Input,
  Modal,
  Form,
  Select,
  Space,
  Tag,
  Typography,
  message,
} from 'antd';
import { useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { getHostList } from '../../api/host';
import { getClusterDetail, getClusterList } from '../../api/cluster';
import { createChatSession } from '../../api/ai';
import { getAgentDefaults } from '../../api/agent';
import { getSessionEpoch } from '../../api/request';
import { useVerifiedSession, type VerifiedSession } from '../../contexts/verifiedSession';
import {
  createSecurityScan,
  getSecurityScan,
  securityRequestError,
  startSecurityScan,
  type SecurityScan,
} from '../../api/security';
import { newIdempotencyKey } from '../../utils/idempotencyKey';
import type { Agent, AiChatSession, AiModelSettings } from '../../types';
import { useOpsResource } from '../../hooks/useOpsResource';
import HelpTip from '../../components/common/HelpTip';
import ModelSettingsField from '../ai/ModelSettingsField';
import OpsFormField from '../ai/OpsFormField';
import HostIdentity from './HostIdentity';
import {
  agentToPeer,
  buildHostIdentityMap,
  matchesHostQuery,
  resolveHostIdentity,
  targetToPeer,
} from './hostIdentity';
import { resolveScanStatusPresentation } from './scanStatus';
import { securityScanDetailPath } from './securityNavigation';
import ScanAutoApproveField from './ScanAutoApproveField';
import { useAutoApprovePolicy } from '../../hooks/useAutoApprovePolicy';

export interface ScanLaunchDialogProps {
  open: boolean;
  onClose: () => void;
  /** Optional preloaded hosts, otherwise the existing host API is used. */
  hosts?: Agent[];
  /** Reserved for host embeddings; launch always creates a dedicated session. */
  sessions?: AiChatSession[];
  /** Reserved for host embeddings; not required by the launch flow. */
  defaultAiSessionId?: string | null;
  /** Optional callback for legacy host embeddings. */
  onOpenChat?: (scan: SecurityScan) => void;
  onLaunched?: (scan: SecurityScan) => void;
}

type SubmitStage = 'SESSION' | 'SCAN' | 'START' | null;

interface LaunchFields {
  clusterIds?: number[];
  objective: string;
  scope?: string;
  agentKey?: string;
  aiSettings?: AiModelSettings;
}

function sessionTitle(base: string, objective: string): string {
  const compact = objective.replace(/\s+/g, ' ').trim();
  return (compact ? `${base} · ${compact}` : base).slice(0, 128);
}

function isStartConfirmed(scan: SecurityScan): boolean {
  if (scan.launchState === 'UNKNOWN' || scan.launchState === 'NOT_STARTED') {
    return false;
  }
  return (
    scan.launchState === 'STARTED' ||
    scan.launchState === 'SUBMITTED' ||
    scan.status === 'RUNNING' ||
    scan.status === 'WAITING' ||
    scan.status === 'COMPLETED'
  );
}

function isUnknownStartOutcome(error: unknown, message: string): boolean {
  const code = (error as { code?: unknown })?.code;
  if (code === 'ECONNABORTED') return true;
  return message.toUpperCase().includes('UNKNOWN');
}

export default function ScanLaunchDialog(props: ScanLaunchDialogProps) {
  const { t } = useTranslation();
  const onAutoApproveSaveError = useCallback(() => {
    message.error(t('workspace.autoApprove.saveFailed'));
  }, [t]);
  const approvals = useAutoApprovePolicy(onAutoApproveSaveError);
  const session = useVerifiedSession();
  // Keep pending policy writes across opens, but give each investigation a fresh form and submission key.
  return props.open && session
    ? <LaunchForm key={session.epoch} {...props} session={session} approvals={approvals} /> : null;
}

function LaunchForm({ onClose, hosts, onLaunched, approvals, session }: ScanLaunchDialogProps & {
  approvals: ReturnType<typeof useAutoApprovePolicy>;
  session: VerifiedSession;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const { policy: autoApprove, setPolicy: setAutoApprove, flush: flushAutoApprove } = approvals;
  const hostList = useOpsResource(getHostList, undefined, !hosts);
  const hostsLoading = !hosts && hostList.loading;
  const { data: clusters = [], loading: clustersLoading, error: clustersError, reload: retryClusters } = useOpsResource(getClusterList);
  const { data: agentSettings, loading: agentSettingsLoading, error: agentSettingsError } = useOpsResource(getAgentDefaults);
  const [submitError, setSubmitError] = useState<string | null>(null);
  const [submitErrorDetail, setSubmitErrorDetail] = useState<string | null>(null);
  const [submitStage, setSubmitStage] = useState<SubmitStage>(null);
  const [submitting, setSubmitting] = useState(false);
  const [recoveryScan, setRecoveryScan] = useState<SecurityScan | null>(null);
  const [recoveryUnknown, setRecoveryUnknown] = useState(false);
  const [recoveryError, setRecoveryError] = useState<string | null>(null);
  const [rechecking, setRechecking] = useState(false);
  const inFlightRef = useRef(false);
  const [launchForm] = Form.useForm<LaunchFields>();
  const [{ ids: targetAgentIds, status: clusterStatus, revision }, setSelection] = useState<{
    ids: string[]; status: 'ready' | 'pending' | 'failed'; revision: number;
  }>({ ids: [], status: 'ready', revision: 0 });
  const idempotencyKeyRef = useRef<string | null>(null);
  const createdSessionIdRef = useRef<string | null>(null);
  const openRef = useRef(true);
  const selectionRevision = useRef(0);
  const isCurrent = () => openRef.current && session.epoch === getSessionEpoch();

  useEffect(() => {
    openRef.current = true;
    return () => { openRef.current = false; };
  }, []);

  const hostChoices = useMemo(() => hosts ?? hostList.data ?? [], [hosts, hostList.data]);
  const hostPeerMap = useMemo(
    () => buildHostIdentityMap(hostChoices.map(agentToPeer)),
    [hostChoices],
  );
  const onlineHosts = useMemo(
    () => hostChoices.filter((host) => host.connected ?? host.status === 1),
    [hostChoices],
  );

  const resetKey = () => {
    idempotencyKeyRef.current = null;
  };

  const handleClose = () => {
    if (submitting || rechecking) return;
    onClose();
  };

  const openDetailPage = (scanId: number) => {
    if (submitting) return;
    onClose();
    navigate(securityScanDetailPath(scanId));
  };

  const selectHosts = (ids: string[]) => {
    setSelection({ ids, status: 'ready', revision: ++selectionRevision.current });
    launchForm.setFieldValue('clusterIds', []);
    resetKey();
  };

  const applyClusterSelection = async (ids: number[]) => {
    const request = ++selectionRevision.current;
    // A cluster selection replaces, rather than augments, the previous host list.
    setSelection({ ids: [], status: ids.length ? 'pending' : 'ready', revision: request });
    resetKey();
    if (ids.length === 0) return;
    try {
      const members = await Promise.all([...new Set(ids)].map(async id => {
        const response = await getClusterDetail(id);
        if (response.code !== 200 || response.data?.id !== id || !Array.isArray(response.data.agents)) {
          throw new Error('CLUSTER_UNAVAILABLE');
        }
        return response.data.agents;
      }));
      if (!isCurrent() || request !== selectionRevision.current) return;
      const online = new Set(onlineHosts.map(host => host.id));
      const unique = [...new Set(members.flat().map(member => member.id))];
      const next = unique.filter(id => online.has(id)).slice(0, 50);
      const skipped = unique.length - next.length;
      setSelection({ ids: next, status: 'ready', revision: request });
      if (skipped > 0) {
        message.warning(t('security.invest.launch.clusterSkipped', { count: skipped }));
      }
    } catch {
      if (isCurrent() && request === selectionRevision.current) {
        setSelection({ ids: [], status: 'failed', revision: request });
      }
    }
  };

  const scanErrorMessage = (raw: string): string => {
    if (raw.includes('TARGET_NOT_CONNECTED')) {
      const agentId = /TARGET_NOT_CONNECTED:\s*(\S+)/.exec(raw)?.[1];
      return agentId
        ? t('security.scan.errors.targetNotConnected', { agentId })
        : t('security.scan.errors.targetNotActiveGeneric');
    }
    return raw;
  };

  const startAdmittedScan = async (admitted: SecurityScan) => {
    if (!isCurrent()) return;
    if (admitted.actorUserId !== session.userId) {
      setRecoveryScan(admitted);
      setRecoveryError(t('security.invest.detail.startFailed'));
      return;
    }
    setSubmitStage('START');
    try {
      const startResponse = await startSecurityScan(admitted.id);
      if (!isCurrent()) return;
      if (startResponse.code === 200 && startResponse.data) {
        const updated = startResponse.data;
        onLaunched?.(updated);
        if (isStartConfirmed(updated)) {
          onClose();
          navigate(securityScanDetailPath(updated.id));
          return;
        }
        setRecoveryScan(updated);
        setRecoveryUnknown(updated.launchState === 'UNKNOWN');
        setRecoveryError(
          updated.launchState === 'UNKNOWN'
            ? null
            : startResponse.message || t('security.invest.detail.startFailed'),
        );
        return;
      }

      const errMsg = scanErrorMessage(startResponse.message || t('security.invest.detail.startFailed'));
      const unknownFlag = isUnknownStartOutcome(null, errMsg);
      let latest = admitted;
      try {
        const refreshed = await Promise.resolve(getSecurityScan(admitted.id));
        if (refreshed?.code === 200 && refreshed.data) {
          latest = refreshed.data;
        }
      } catch {
        // Keep admitted scan record when status re-query fails.
      }
      if (!isCurrent()) return;
      setRecoveryScan(latest);
      setRecoveryUnknown(unknownFlag || latest.launchState === 'UNKNOWN');
      setRecoveryError(errMsg);
    } catch (error) {
      if (!isCurrent()) return;
      const errMsg = scanErrorMessage(securityRequestError(error, t('security.invest.detail.startFailed')));
      const unknownFlag = isUnknownStartOutcome(error, errMsg);
      let latest = admitted;
      try {
        const refreshed = await Promise.resolve(getSecurityScan(admitted.id));
        if (refreshed?.code === 200 && refreshed.data) {
          latest = refreshed.data;
        }
      } catch {
        // Keep admitted scan record when status re-query fails.
      }
      if (!isCurrent()) return;
      setRecoveryScan(latest);
      setRecoveryUnknown(unknownFlag || latest.launchState === 'UNKNOWN');
      setRecoveryError(unknownFlag ? null : errMsg);
    }
  };

  const submit = async () => {
    const stillSelected = () => isCurrent() && revision === selectionRevision.current;
    if (!stillSelected() || inFlightRef.current || submitting || recoveryScan || clusterStatus !== 'ready' || !approvals.ready) return;
    let fields: LaunchFields;
    try {
      fields = await launchForm.validateFields();
    } catch {
      return;
    }
    if (inFlightRef.current || !stillSelected()) return;
    const { objective, scope, agentKey, aiSettings } = fields;
    const targets = [...new Set(targetAgentIds)];
    if (targets.length === 0 || !objective.trim()) {
      setSubmitError(t('security.scan.errors.required'));
      setSubmitErrorDetail(null);
      return;
    }
    inFlightRef.current = true;
    setSubmitting(true);
    setSubmitError(null);
    setSubmitErrorDetail(null);

    try {
      // The investigation uses the same auto-approve policy as chat. Do not start it
      // against a policy that is still being persisted or that failed to save.
      if (!(await flushAutoApprove()) || !stillSelected()) return;

      let sessionId = createdSessionIdRef.current;
      if (!sessionId) {
        setSubmitStage('SESSION');
        try {
          const sessionResponse = await createChatSession({
            title: sessionTitle(t('security.scan.sessionTitle'), objective),
          });
          if (!stillSelected()) return;
          if (sessionResponse.code === 200 && sessionResponse.data?.id) {
            sessionId = sessionResponse.data.id;
            createdSessionIdRef.current = sessionId;
          } else {
            setSubmitError(t('security.scan.errors.sessionCreateFailed'));
            setSubmitErrorDetail(sessionResponse.message || null);
            return;
          }
        } catch (error) {
          setSubmitError(t('security.scan.errors.sessionCreateFailed'));
          setSubmitErrorDetail(securityRequestError(error, ''));
          return;
        }
      }

      if (!idempotencyKeyRef.current) idempotencyKeyRef.current = newIdempotencyKey();
      const idempotencyKey = idempotencyKeyRef.current;
      setSubmitStage('SCAN');
      let admittedScan: SecurityScan | null = null;
      try {
        const response = await createSecurityScan(
          {
            aiSessionId: sessionId,
            objective: objective.trim(),
            scope: scope?.trim() || undefined,
            ...(agentKey ? { agentKey } : {}),
            ...(aiSettings?.provider ? { provider: aiSettings.provider, model: aiSettings.model } : {}),
            ...(aiSettings?.reasoningEffort ? { reasoningEffort: aiSettings.reasoningEffort } : {}),
            targetAgentIds: targets,
          },
          idempotencyKey,
        );
        if (response.code === 200 && response.data) {
          admittedScan = response.data;
        } else {
          const message = response.message || t('security.scan.errors.failed');
          if (message.includes('SESSION_ALREADY_SCANNING')) {
            setSubmitError(t('security.scan.errors.sessionAlreadyScanning'));
          } else if (message.includes('TARGET_NOT_ACTIVE')) {
            const agentId = /TARGET_NOT_ACTIVE:\s*(\S+)/.exec(message)?.[1];
            setSubmitError(
              agentId
                ? t('security.scan.errors.targetNotActive', { agentId })
                : t('security.scan.errors.targetNotActiveGeneric'),
            );
          } else if (message.includes('IDEMPOTENCY_CONFLICT')) {
            setSubmitError(t('security.scan.errors.idempotencyConflict'));
          } else {
            setSubmitError(scanErrorMessage(message));
          }
          return;
        }
      } catch (error) {
        setSubmitError(securityRequestError(error, t('security.scan.errors.failed')));
        return;
      }

      if (admittedScan) {
        await startAdmittedScan(admittedScan);
      }
    } finally {
      inFlightRef.current = false;
      setSubmitting(false);
      setSubmitStage(null);
    }
  };

  const retryStartExistingScan = async () => {
    if (
      !recoveryScan ||
      recoveryScan.actorUserId !== session.userId ||
      inFlightRef.current ||
      submitting ||
      recoveryUnknown ||
      recoveryScan.launchState === 'UNKNOWN' ||
      recoveryScan.canStart !== true
    ) {
      return;
    }
    inFlightRef.current = true;
    setSubmitting(true);
    setRecoveryError(null);
    try {
      await startAdmittedScan(recoveryScan);
    } finally {
      inFlightRef.current = false;
      setSubmitting(false);
      setSubmitStage(null);
    }
  };

  const recheckExistingScan = async () => {
    if (!isCurrent() || !recoveryScan || rechecking || submitting) return;
    setRechecking(true);
    try {
      const response = await Promise.resolve(getSecurityScan(recoveryScan.id));
      if (!isCurrent()) return;
      if (response?.code === 200 && response.data) {
        const refreshed = response.data;
        setRecoveryScan(refreshed);
        setRecoveryUnknown(refreshed.launchState === 'UNKNOWN');
        onLaunched?.(refreshed);
        if (isStartConfirmed(refreshed)) {
          onClose();
          navigate(securityScanDetailPath(refreshed.id));
        }
      }
    } catch {
      // Keep current recovery state if re-query fails.
    } finally {
      setRechecking(false);
    }
  };

  const submitStatus =
    submitStage === 'SESSION'
      ? t('security.invest.launch.stageSession')
      : submitStage === 'SCAN'
        ? t('security.invest.launch.stageAdmit')
        : submitStage === 'START'
          ? t('security.invest.launch.stageStart')
          : null;

  const isUnknownRecovery =
    recoveryScan !== null &&
    (recoveryUnknown || recoveryScan.launchState === 'UNKNOWN');
  const canOfferExplicitStart =
    recoveryScan !== null &&
    recoveryScan.actorUserId === session.userId &&
    !isUnknownRecovery &&
    recoveryScan.canStart === true;

  const recoveryStatusInfo = recoveryScan
    ? resolveScanStatusPresentation(recoveryScan)
    : null;
  const recoveryTargetPeers = useMemo(
    () => (recoveryScan ? recoveryScan.targets.map(targetToPeer) : []),
    [recoveryScan],
  );

  return (
    <Modal
      open
      className="security-launch-modal"
      title={<div className="security-launch-heading">
        {t('security.invest.launch.title')}
        {!recoveryScan && <HelpTip interactive popoverTitle={t('security.invest.launch.safetyTitle')}
          title={<div className="security-launch-help">
            <div>{t('security.invest.launch.safetyNote')}</div>
            <div>{t('security.invest.launch.autoSessionNote')}</div>
          </div>} />}
      </div>}
      width={680}
      onCancel={handleClose}
      closable={!submitting && !rechecking}
      mask={{ closable: !submitting && !rechecking }}
      footer={
        recoveryScan ? (
          <Space wrap className="security-launch-footer">
            <Button
              size="large"
              onClick={handleClose}
              disabled={submitting || rechecking}
              aria-label={t('security.scan.close')}
            >
              {t('security.scan.close')}
            </Button>
            {isUnknownRecovery && (
              <Button
                size="large"
                loading={rechecking}
                disabled={submitting}
                onClick={() => void recheckExistingScan()}
              >
                {t('security.invest.launch.recovery.recheckStatus')}
              </Button>
            )}
            {canOfferExplicitStart && (
              <Button
                type="primary"
                size="large"
                loading={submitting}
                disabled={rechecking}
                onClick={() => void retryStartExistingScan()}
                data-testid="security-recovery-start"
              >
                {t('security.invest.launch.recovery.startExisting')}
              </Button>
            )}
            <Button
              type={canOfferExplicitStart ? 'default' : 'primary'}
              size="large"
              disabled={submitting}
              onClick={() => openDetailPage(recoveryScan.id)}
              data-testid="security-recovery-open-detail"
            >
              {t('security.invest.launch.recovery.openDetail')}
            </Button>
          </Space>
        ) : (
          <Space className="security-launch-footer">
            <Button size="large" onClick={handleClose} disabled={submitting}>
              {t('security.scan.cancel')}
            </Button>
            <Button
              type="primary"
              size="large"
              loading={submitting}
              disabled={!approvals.ready || clusterStatus !== 'ready' || !targetAgentIds.length}
              aria-label={t('security.invest.launch.submit')}
              onClick={() => void submit()}
              data-testid="security-launch-submit"
            >
              {t('security.invest.launch.submit')}
            </Button>
          </Space>
        )
      }
      destroyOnHidden
    >
      {recoveryScan ? (
        <div className="security-launch-result" data-testid="security-launch-recovery">
          <Alert
            type="warning"
            showIcon
            title={
              isUnknownRecovery
                ? t('security.invest.launch.recovery.unknownTitle', { id: recoveryScan.id })
                : t('security.invest.launch.recovery.failedTitle', { id: recoveryScan.id })
            }
            description={
              isUnknownRecovery
                ? t('security.invest.launch.recovery.unknownDesc')
                : t('security.invest.launch.recovery.failedDesc', { id: recoveryScan.id })
            }
          />
          {recoveryError && !isUnknownRecovery && (
            <Alert type="error" showIcon title={recoveryError} />
          )}

          <Descriptions size="small" column={1} bordered>
            <Descriptions.Item label={t('security.scan.scanId')}>
              <Typography.Text strong data-testid="security-scan-id">
                #{recoveryScan.id}
              </Typography.Text>
            </Descriptions.Item>
            <Descriptions.Item label={t('security.scan.status')}>
              {recoveryStatusInfo && (
                <Tag color={recoveryStatusInfo.tagColor}>{t(recoveryStatusInfo.labelKey)}</Tag>
              )}
            </Descriptions.Item>
            <Descriptions.Item label={t('security.scan.session')}>
              <Typography.Text code>{recoveryScan.aiSessionId}</Typography.Text>
            </Descriptions.Item>
          </Descriptions>

          {recoveryScan.targets.length > 0 && (
            <div>
              <Typography.Text strong>{t('security.scan.targets')}</Typography.Text>
              <ul className="security-launch-targets" data-testid="security-scan-targets">
                {recoveryScan.targets.map((target) => {
                  const identity = resolveHostIdentity(
                    targetToPeer(target),
                    recoveryTargetPeers,
                  );
                  return (
                    <li key={`${target.agentId}:${target.generation ?? 'unknown'}`}>
                      <Space size={6} wrap>
                        <HostIdentity identity={identity} compact />
                        <Tag>{t(`security.scanTargetState.${target.state}`)}</Tag>
                      </Space>
                    </li>
                  );
                })}
              </ul>
            </div>
          )}
        </div>
      ) : (
        <div className="security-launch-form">
          <Form form={launchForm} layout="vertical" disabled={submitting} clearOnDestroy
            initialValues={{ agentKey: '' }} onValuesChange={changed => {
              if ('clusterIds' in changed) void applyClusterSelection(changed.clusterIds ?? []);
              else resetKey();
            }}>

          {submitError && (
            <Alert
              type="error"
              showIcon
              title={submitError}
              description={submitErrorDetail || undefined}
            />
          )}
          {submitStatus && (
            <Typography.Text type="secondary" role="status">
              {submitStatus}
            </Typography.Text>
          )}

          <div className="security-launch-hosts">
          <Form.Item
            required
            htmlFor="security-scan-targets"
            label={t('security.invest.launch.targetsLabel')}
          >
            <Select
              id="security-scan-targets"
              aria-label={t('security.invest.launch.targetsLabel')}
              value={targetAgentIds}
              onChange={selectHosts}
              mode="multiple"
              showSearch
              maxCount={50}
              maxTagCount="responsive"
              style={{ width: '100%' }}
              loading={hostsLoading}
              placeholder={t('security.invest.launch.targetsPlaceholder')}
              filterOption={(input, option) => {
                const rawHost = hostChoices.find((item) => item.id === option?.value);
                if (!rawHost) return false;
                return matchesHostQuery(agentToPeer(rawHost), input);
              }}
              options={hostChoices.map((host) => {
                const identity = hostPeerMap.get(host.id) ?? resolveHostIdentity(agentToPeer(host));
                const connected = host.connected ?? host.status === 1;
                const statusWord = connected
                  ? t('security.invest.host.online') : t('security.invest.host.offline');
                const modeWord = host.authMode === 'bound' ? 'bound' : 'legacy';
                return {
                  value: host.id,
                  disabled: !connected,
                  label: `${identity.primaryText} · ${statusWord} · ${modeWord}`,
                };
              })}
              optionRender={(option) => {
                const rawHost = hostChoices.find((item) => item.id === option.value);
                if (!rawHost) return option.label;
                return (
                  <Space size={6} wrap>
                    <HostIdentity identity={hostPeerMap.get(rawHost.id) ?? resolveHostIdentity(agentToPeer(rawHost))} />
                    <Tag color={rawHost.authMode === 'bound' ? 'green' : 'default'}>
                      {rawHost.authMode === 'bound' ? 'bound' : 'legacy'}
                    </Tag>
                  </Space>
                );
              }}
            />
          </Form.Item>
          {(clusters.length > 0 || clustersLoading) && (
            <OpsFormField name="clusterIds" fieldId="security-scan-clusters"
              label={t('security.invest.launch.clustersLabel')} hint={t('security.invest.launch.clustersHint')}>
              <Select
                id="security-scan-clusters"
                aria-label={t('security.invest.launch.clustersLabel')}
                mode="multiple"
                maxTagCount="responsive"
                loading={clustersLoading || clusterStatus === 'pending'}
                disabled={hostsLoading || submitting}
                allowClear
                placeholder={t('security.invest.launch.clustersPlaceholder')}
                options={clusters.map(cluster => ({
                  value: cluster.id,
                  label: `${cluster.name} · ${t('security.invest.launch.clusterHostCount', { count: cluster.agentCount })}`,
                }))}
              />
            </OpsFormField>
          )}
          </div>
          <div className="security-launch-field-head security-launch-target-actions">
            {targetAgentIds.length > 0 && <Typography.Text type="secondary">{t('security.invest.launch.selectedCount', { count: targetAgentIds.length })}</Typography.Text>}
            {onlineHosts.length > 1 && <Button size="small" type="link" onClick={() => selectHosts(onlineHosts.slice(0, 50).map(host => host.id))} data-testid="security-select-all-online">
              {t('security.invest.launch.selectAllOnline', { count: Math.min(onlineHosts.length, 50) })}
            </Button>}
            {(targetAgentIds.length > 0 || clusterStatus !== 'ready') && <Button size="small" type="link" onClick={() => selectHosts([])}>
              {t('security.invest.launch.clearSelectedHosts')}
            </Button>}
          </div>
          {(clusterStatus === 'failed' || clustersError) && (
            <Alert
              type="error"
              showIcon
              title={t('security.invest.launch.clusterLoadFailed')}
              action={clustersError && <Button size="small" onClick={retryClusters}>{t('security.scan.retry')}</Button>}
            />
          )}
          {!hosts && hostList.error && (
            <Alert
              type="error"
              showIcon
              title={t('security.scan.hostsLoadFailed')}
              action={
                <Button size="small" onClick={hostList.reload}>
                  {t('security.scan.retry')}
                </Button>
              }
            />
          )}

          <OpsFormField name="objective" fieldId="security-scan-objective"
            label={t('security.invest.launch.objectiveLabel')} hint={t('security.invest.launch.objectiveExamples')}
            rules={[{ required: true, whitespace: true, message: t('security.scan.errors.required') }]}>
            <Input.TextArea id="security-scan-objective" aria-label={t('security.invest.launch.objectiveLabel')}
              autoSize={{ minRows: 3, maxRows: 7 }} maxLength={2000} placeholder={t('security.invest.launch.objectivePlaceholder')} />
          </OpsFormField>
          <Form.Item name="scope" label={t('security.invest.launch.scopeLabel')}>
            <Input.TextArea id="security-scan-scope" aria-label={t('security.invest.launch.scopeLabel')}
              autoSize={{ minRows: 1, maxRows: 5 }} maxLength={2000} placeholder={t('security.invest.launch.scopePlaceholder')} />
          </Form.Item>

          <div className="security-launch-ai">
          <OpsFormField
            name="agentKey"
            fieldId="security-scan-agent"
            label={t('security.invest.launch.agentLabel')}
            hint={t('security.invest.launch.agentHint')}
          >
            <Select
              id="security-scan-agent"
              aria-label={t('security.invest.launch.agentLabel')}
              disabled={submitting}
              loading={agentSettingsLoading}
              options={[
                { value: '', label: agentSettings
                    ? t('security.invest.launch.agentDefaultNamed', { name: agentSettings.slots.find((slot) => slot.key === agentSettings.defaultAgentKey)?.displayName ?? agentSettings.defaultAgentKey })
                    : t('security.invest.launch.agentDefault') },
                ...(agentSettings?.slots.filter((slot) => slot.canBePrimary).map((slot) => ({ value: slot.key, label: slot.displayName })) ?? []),
              ]}
            />
          </OpsFormField>
          {agentSettingsError && <Alert showIcon type="warning" title={t('security.invest.launch.agentLoadFailed')} />}
          <Form.Item name="aiSettings" noStyle>
            <ModelSettingsField disabled={submitting} />
          </Form.Item>
          </div>
          <ScanAutoApproveField policy={autoApprove} onChange={setAutoApprove} disabled={submitting || !approvals.ready} />
          </Form>
        </div>
      )}
    </Modal>
  );
}
