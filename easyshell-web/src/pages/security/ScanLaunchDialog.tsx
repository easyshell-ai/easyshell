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
import { getAgentDefaults, type WorkspaceAgentSettings } from '../../api/agent';
import {
  createSecurityScan,
  getSecurityScan,
  securityRequestError,
  startSecurityScan,
  type SecurityScan,
} from '../../api/security';
import { newIdempotencyKey } from '../../utils/idempotencyKey';
import type { Agent, AiChatSession, ClusterVO } from '../../types';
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

export default function ScanLaunchDialog({
  open,
  onClose,
  hosts,
  onLaunched,
}: ScanLaunchDialogProps) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const onAutoApproveSaveError = useCallback(() => {
    message.error(t('workspace.autoApprove.saveFailed'));
  }, [t]);
  const {
    policy: autoApprove,
    setPolicy: setAutoApprove,
    flush: flushAutoApprove,
  } = useAutoApprovePolicy(onAutoApproveSaveError);
  const [loadedHosts, setLoadedHosts] = useState<Agent[]>([]);
  const [hostsLoading, setHostsLoading] = useState(false);
  const [hostsError, setHostsError] = useState(false);
  const [clusters, setClusters] = useState<ClusterVO[]>([]);
  const [clusterIds, setClusterIds] = useState<number[]>([]);
  const [clustersLoading, setClustersLoading] = useState(false);
  const [targetAgentIds, setTargetAgentIds] = useState<string[]>([]);
  const [objective, setObjective] = useState('');
  const [scope, setScope] = useState('');
  const [agentKey, setAgentKey] = useState('');
  const [agentSettings, setAgentSettings] = useState<WorkspaceAgentSettings | null>(null);
  const [agentSettingsLoading, setAgentSettingsLoading] = useState(false);
  const [agentSettingsError, setAgentSettingsError] = useState(false);
  const [submitError, setSubmitError] = useState<string | null>(null);
  const [submitErrorDetail, setSubmitErrorDetail] = useState<string | null>(null);
  const [submitStage, setSubmitStage] = useState<SubmitStage>(null);
  const [submitting, setSubmitting] = useState(false);
  const [recoveryScan, setRecoveryScan] = useState<SecurityScan | null>(null);
  const [recoveryUnknown, setRecoveryUnknown] = useState(false);
  const [recoveryError, setRecoveryError] = useState<string | null>(null);
  const [rechecking, setRechecking] = useState(false);
  const inFlightRef = useRef(false);
  const [launchForm] = Form.useForm();
  const idempotencyKeyRef = useRef<string | null>(null);
  const createdSessionIdRef = useRef<string | null>(null);
  const openRef = useRef(open);
  const clusterRequestRef = useRef(0);

  const loadHosts = useCallback(async () => {
    setHostsLoading(true);
    setHostsError(false);
    try {
      const response = await getHostList();
      if (response.code === 200) setLoadedHosts(response.data ?? []);
      else setHostsError(true);
    } catch {
      setHostsError(true);
    } finally {
      setHostsLoading(false);
    }
  }, []);

  const loadClusters = useCallback(async () => {
    setClustersLoading(true);
    try {
      const response = await getClusterList();
      if (response.code === 200) setClusters(response.data ?? []);
    } catch {
      // Cluster shortcuts are optional; host selection remains available.
    } finally {
      setClustersLoading(false);
    }
  }, []);

  useEffect(() => {
    openRef.current = open;
    return () => { openRef.current = false; };
  }, [open]);

  useEffect(() => {
    if (!open) return;
    setTargetAgentIds([]);
    setClusterIds([]);
    clusterRequestRef.current++;
    setObjective('');
    setScope('');
    setAgentKey('');
    setSubmitError(null);
    setSubmitErrorDetail(null);
    setSubmitStage(null);
    setSubmitting(false);
    setRecoveryScan(null);
    setRecoveryUnknown(false);
    setRecoveryError(null);
    setRechecking(false);
    launchForm.resetFields();
    launchForm.setFieldsValue({ targetAgentIds: [], objective: '', scope: '', agentKey: '' });
    inFlightRef.current = false;
    idempotencyKeyRef.current = null;
    createdSessionIdRef.current = null;
  }, [open]);

  useEffect(() => {
    if (!open) return;
    let current = true;
    setAgentSettings(null);
    setAgentSettingsLoading(true);
    setAgentSettingsError(false);
    void (async () => {
      try {
        const response = await getAgentDefaults();
        if (!current) return;
        if (response.code === 200 && response.data) setAgentSettings(response.data);
        else setAgentSettingsError(true);
      } catch {
        if (current) setAgentSettingsError(true);
      } finally {
        if (current) setAgentSettingsLoading(false);
      }
    })();
    return () => { current = false; };
  }, [open]);

  useEffect(() => {
    if (!open || hosts) return;
    void loadHosts();
  }, [open, hosts, loadHosts]);

  useEffect(() => {
    if (!open) return;
    void loadClusters();
  }, [open, loadClusters]);

  const hostChoices = useMemo(() => hosts ?? loadedHosts, [hosts, loadedHosts]);
  const hostPeerMap = useMemo(
    () => buildHostIdentityMap(hostChoices.map(agentToPeer)),
    [hostChoices],
  );
  const onlineHosts = useMemo(
    () => hostChoices.filter((host) => host.status === 1),
    [hostChoices],
  );
  const boundOnlineHosts = useMemo(
    () => onlineHosts.filter((host) => host.authMode === 'bound'),
    [onlineHosts],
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

  const selectAllOnline = () => {
    const ids = boundOnlineHosts.slice(0, 50).map((host) => host.id);
    setTargetAgentIds(ids);
    launchForm.setFieldValue('targetAgentIds', ids);
    resetKey();
  };

  const applyClusterSelection = async (ids: number[]) => {
    const request = ++clusterRequestRef.current;
    setClusterIds(ids);
    if (ids.length === 0) return;
    try {
      const details = await Promise.all(ids.map(id => getClusterDetail(id)));
      if (request !== clusterRequestRef.current) return;
      const selected = new Map<string, Agent>();
      let skipped = 0;
      for (const response of details) {
        if (response.code !== 200 || !response.data) continue;
        for (const member of response.data.agents ?? []) {
          const rawHost = hostChoices.find(host => host.id === member.id);
          if (rawHost && rawHost.status === 1 && rawHost.authMode === 'bound') {
            selected.set(rawHost.id, rawHost);
          } else {
            skipped += 1;
          }
        }
      }
      const next = Array.from(selected.keys()).slice(0, 50);
      if (selected.size > 50) skipped += selected.size - 50;
      setTargetAgentIds(next);
      launchForm.setFieldValue('targetAgentIds', next);
      resetKey();
      if (skipped > 0) {
        message.warning(t('security.invest.launch.clusterSkipped', { count: skipped }));
      }
    } catch {
      if (request === clusterRequestRef.current) {
        message.error(t('security.invest.launch.clusterLoadFailed'));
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
    if (raw.includes('TARGET_REQUIRES_BOUND')) {
      const agentId = /TARGET_REQUIRES_BOUND:\s*(\S+)/.exec(raw)?.[1];
      return agentId
        ? t('security.scan.errors.targetRequiresBound', { agentId })
        : t('security.scan.errors.targetRequiresBoundGeneric');
    }
    return raw;
  };

  const startAdmittedScan = async (admitted: SecurityScan) => {
    setSubmitStage('START');
    try {
      const startResponse = await startSecurityScan(admitted.id);
      if (startResponse.code === 200 && startResponse.data) {
        const updated = startResponse.data;
        onLaunched?.(updated);
        if (isStartConfirmed(updated)) {
          if (!openRef.current) return;
          onClose();
          navigate(securityScanDetailPath(updated.id));
          return;
        }
        if (!openRef.current) return;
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
      if (!openRef.current) return;
      setRecoveryScan(latest);
      setRecoveryUnknown(unknownFlag || latest.launchState === 'UNKNOWN');
      setRecoveryError(errMsg);
    } catch (error) {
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
      if (!openRef.current) return;
      setRecoveryScan(latest);
      setRecoveryUnknown(unknownFlag || latest.launchState === 'UNKNOWN');
      setRecoveryError(unknownFlag ? null : errMsg);
    }
  };

  const submit = async () => {
    if (inFlightRef.current || submitting || recoveryScan) return;
    try {
      await launchForm.validateFields();
    } catch {
      return;
    }
    const targets = Array.from(new Set(targetAgentIds));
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
      if (!(await flushAutoApprove())) return;

      let sessionId = createdSessionIdRef.current;
      if (!sessionId) {
        setSubmitStage('SESSION');
        try {
          const sessionResponse = await createChatSession({
            title: sessionTitle(t('security.scan.sessionTitle'), objective),
          });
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
            scope: scope.trim() || undefined,
            ...(agentKey ? { agentKey } : {}),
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
    if (!recoveryScan || rechecking || submitting) return;
    setRechecking(true);
    try {
      const response = await Promise.resolve(getSecurityScan(recoveryScan.id));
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
      open={open}
      title={t('security.invest.launch.title')}
      width={720}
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
          <Form form={launchForm} layout="vertical" onValuesChange={(changed, all) => {
            if ('targetAgentIds' in changed) setTargetAgentIds(all.targetAgentIds ?? []);
            if ('objective' in changed) setObjective(all.objective ?? '');
            if ('scope' in changed) setScope(all.scope ?? '');
            if ('agentKey' in changed) setAgentKey(all.agentKey ?? '');
            resetKey();
          }}>
          <Alert
            type="info"
            showIcon
            title={t('security.invest.launch.safetyNote')}
            description={t('security.invest.launch.autoSessionNote')}
            data-testid="security-launch-safety-notice"
          />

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

          <Form.Item
            label={t('security.invest.launch.clustersLabel')}
            extra={t('security.invest.launch.clustersHint')}
          >
            <Select
              id="security-scan-clusters"
              aria-label={t('security.invest.launch.clustersLabel')}
              mode="multiple"
              style={{ width: '100%' }}
              loading={clustersLoading}
              disabled={hostsLoading}
              placeholder={t('security.invest.launch.clustersPlaceholder')}
              value={clusterIds}
              onChange={(value: number[]) => void applyClusterSelection(value)}
              options={clusters.map(cluster => ({
                value: cluster.id,
                label: `${cluster.name} · ${t('security.invest.launch.clusterHostCount', { count: cluster.agentCount })}`,
              }))}
            />
          </Form.Item>

          <Form.Item
            name="targetAgentIds"
            label={t('security.invest.launch.targetsLabel')}
            rules={[{ required: true, message: t('security.scan.errors.required') }]}
          >
            <Select
              id="security-scan-targets"
              aria-label={t('security.invest.launch.targetsLabel')}
              mode="multiple"
              showSearch
              maxCount={50}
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
                const statusWord = host.status === 1
                  ? t('security.invest.host.online') : t('security.invest.host.offline');
                const modeWord = host.authMode === 'bound' ? 'bound' : 'legacy';
                return {
                  value: host.id,
                  disabled: host.status !== 1 || host.authMode !== 'bound',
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
          <Typography.Text type="secondary" className="security-launch-bound-hint">
            {t('security.invest.launch.boundRequiredHint')}
          </Typography.Text>
          <div className="security-launch-field-head security-launch-target-actions">
            {targetAgentIds.length > 0 && <Typography.Text type="secondary">{t('security.invest.launch.selectedCount', { count: targetAgentIds.length })}</Typography.Text>}
            {boundOnlineHosts.length > 1 && <Button size="small" type="link" onClick={selectAllOnline} data-testid="security-select-all-online">
              {t('security.invest.launch.selectAllOnline', { count: Math.min(boundOnlineHosts.length, 50) })}
            </Button>}
            {targetAgentIds.length > 0 && <Button size="small" type="link" onClick={() => { clusterRequestRef.current++; setTargetAgentIds([]); setClusterIds([]); launchForm.setFieldValue('targetAgentIds', []); resetKey(); }}>
              {t('security.invest.launch.clearSelectedHosts')}
            </Button>}
          </div>
          {hostsError && (
            <Alert
              type="error"
              showIcon
              title={t('security.scan.hostsLoadFailed')}
              action={
                <Button size="small" onClick={() => void loadHosts()}>
                  {t('security.scan.retry')}
                </Button>
              }
            />
          )}

          <Form.Item
            name="agentKey"
            label={t('security.invest.launch.agentLabel')}
            extra={t('security.invest.launch.agentHint')}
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
          </Form.Item>
          {agentSettingsError && <Typography.Text type="secondary">{t('security.invest.launch.agentLoadFailed')}</Typography.Text>}
          <Form.Item label={t('workspace.autoApprove.title')}>
            <ScanAutoApproveField
              policy={autoApprove}
              onChange={setAutoApprove}
              disabled={submitting}
            />
          </Form.Item>
          <Form.Item
            name="objective"
            label={t('security.invest.launch.objectiveLabel')}
            rules={[{ required: true, message: t('security.scan.errors.required') }]}
            extra={t('security.invest.launch.objectiveExamples')}
          >
            <Input.TextArea id="security-scan-objective" aria-label={t('security.invest.launch.objectiveLabel')}
              rows={4} maxLength={2000} placeholder={t('security.invest.launch.objectivePlaceholder')} />
          </Form.Item>

          <Form.Item name="scope" label={t('security.invest.launch.scopeLabel')}>
            <Input.TextArea id="security-scan-scope" aria-label={t('security.invest.launch.scopeLabel')}
              rows={2} maxLength={2000} placeholder={t('security.invest.launch.scopePlaceholder')} />
          </Form.Item>
          </Form>
        </div>
      )}
    </Modal>
  );
}
