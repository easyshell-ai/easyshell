import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Descriptions,
  Input,
  Modal,
  Select,
  Space,
  Tag,
  Typography,
} from 'antd';
import { useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { getHostList } from '../../api/host';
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
import type { Agent, AiChatSession } from '../../types';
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

const FOCUS_TEMPLATE_KEYS = [
  'ssh',
  'exposure',
  'privilege',
  'baseline',
  'process',
] as const;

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
  const [loadedHosts, setLoadedHosts] = useState<Agent[]>([]);
  const [hostsLoading, setHostsLoading] = useState(false);
  const [hostsError, setHostsError] = useState(false);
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
  const idempotencyKeyRef = useRef<string | null>(null);
  const createdSessionIdRef = useRef<string | null>(null);
  const openRef = useRef(open);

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

  useEffect(() => {
    openRef.current = open;
  }, [open]);

  useEffect(() => {
    if (!open) return;
    setTargetAgentIds([]);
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

  const hostChoices = useMemo(() => hosts ?? loadedHosts, [hosts, loadedHosts]);
  const hostPeerMap = useMemo(
    () => buildHostIdentityMap(hostChoices.map(agentToPeer)),
    [hostChoices],
  );
  const onlineHosts = useMemo(
    () => hostChoices.filter((host) => host.status === 1),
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

  const applyTemplate = (promptText: string) => {
    setObjective((current) => {
      const trimmed = current.trim();
      if (!trimmed) return promptText;
      if (trimmed.includes(promptText)) return current;
      return `${trimmed}\n${promptText}`;
    });
    resetKey();
  };

  const selectAllOnline = () => {
    const ids = onlineHosts.slice(0, 50).map((host) => host.id);
    setTargetAgentIds(ids);
    resetKey();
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

      const errMsg = startResponse.message || t('security.invest.detail.startFailed');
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
      const errMsg = securityRequestError(error, t('security.invest.detail.startFailed'));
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
          onLaunched?.(admittedScan);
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
            setSubmitError(message);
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
          <Space wrap>
            <Button
              onClick={handleClose}
              disabled={submitting || rechecking}
              aria-label={t('security.scan.close')}
            >
              {t('security.scan.close')}
            </Button>
            {isUnknownRecovery && (
              <Button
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
              disabled={submitting}
              onClick={() => openDetailPage(recoveryScan.id)}
              data-testid="security-recovery-open-detail"
            >
              {t('security.invest.launch.recovery.openDetail')}
            </Button>
          </Space>
        ) : (
          <Space>
            <Button onClick={handleClose} disabled={submitting}>
              {t('security.scan.cancel')}
            </Button>
            <Button
              type="primary"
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

          <div className="security-launch-field">
            <div className="security-launch-field-head">
              <label htmlFor="security-scan-targets">
                {t('security.invest.launch.targetsLabel')}
              </label>
              <Space size={8} wrap>
                {targetAgentIds.length > 0 && (
                  <Typography.Text type="secondary" style={{ fontSize: 13 }}>
                    {t('security.invest.launch.selectedCount', {
                      count: targetAgentIds.length,
                    })}
                  </Typography.Text>
                )}
                {onlineHosts.length > 1 && (
                  <Button
                    size="small"
                    type="link"
                    onClick={selectAllOnline}
                    data-testid="security-select-all-online"
                  >
                    {t('security.invest.launch.selectAllOnline', {
                      count: Math.min(onlineHosts.length, 50),
                    })}
                  </Button>
                )}
                {targetAgentIds.length > 0 && (
                  <Button
                    size="small"
                    type="link"
                    onClick={() => {
                      setTargetAgentIds([]);
                      resetKey();
                    }}
                  >
                    {t('security.invest.launch.clearSelectedHosts')}
                  </Button>
                )}
              </Space>
            </div>

            <Select
              id="security-scan-targets"
              aria-label={t('security.invest.launch.targetsLabel')}
              mode="multiple"
              showSearch
              maxCount={50}
              style={{ width: '100%' }}
              loading={hostsLoading}
              value={targetAgentIds}
              placeholder={t('security.invest.launch.targetsPlaceholder')}
              filterOption={(input, option) => {
                const rawHost = hostChoices.find((item) => item.id === option?.value);
                if (!rawHost) return false;
                return matchesHostQuery(agentToPeer(rawHost), input);
              }}
              options={hostChoices.map((host) => {
                const identity =
                  hostPeerMap.get(host.id) ?? resolveHostIdentity(agentToPeer(host));
                const statusWord =
                  host.status === 1
                    ? t('security.invest.host.online')
                    : t('security.invest.host.offline');
                return {
                  value: host.id,
                  disabled: host.status !== 1,
                  label: `${identity.primaryText} · ${statusWord}`,
                };
              })}
              optionRender={(option) => {
                const rawHost = hostChoices.find((item) => item.id === option.value);
                if (!rawHost) return option.label;
                const identity =
                  hostPeerMap.get(rawHost.id) ?? resolveHostIdentity(agentToPeer(rawHost));
                return <HostIdentity identity={identity} />;
              }}
              onChange={(values: string[]) => {
                setTargetAgentIds(values);
                resetKey();
              }}
            />
            <Typography.Text type="secondary" style={{ fontSize: 13 }}>
              {t('security.invest.launch.targetsOnlineHint')}
            </Typography.Text>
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

          <div className="security-launch-field">
            <label htmlFor="security-scan-agent">{t('security.invest.launch.agentLabel')}</label>
            <Select
              id="security-scan-agent"
              aria-label={t('security.invest.launch.agentLabel')}
              value={agentKey}
              disabled={submitting}
              loading={agentSettingsLoading}
              options={[
                {
                  value: '',
                  label: agentSettings
                    ? t('security.invest.launch.agentDefaultNamed', {
                      name: agentSettings.slots.find((slot) => slot.key === agentSettings.defaultAgentKey)?.displayName
                        ?? agentSettings.defaultAgentKey,
                    })
                    : t('security.invest.launch.agentDefault'),
                },
                ...(agentSettings?.slots.filter((slot) => slot.canBePrimary)
                  .map((slot) => ({ value: slot.key, label: slot.displayName })) ?? []),
              ]}
              onChange={(value: string) => { setAgentKey(value); resetKey(); }}
            />
            {agentSettingsError && <Typography.Text type="secondary">{t('security.invest.launch.agentLoadFailed')}</Typography.Text>}
          </div>

          <div className="security-launch-field">
            <span>{t('security.invest.launch.templatesLabel')}</span>
            <div className="security-prompt-chips" role="group" aria-label={t('security.invest.launch.templatesLabel')}>
              {FOCUS_TEMPLATE_KEYS.map((templateKey) => {
                const label = t(`security.invest.launch.templates.${templateKey}.label`);
                const prompt = t(`security.invest.launch.templates.${templateKey}.prompt`);
                const selected = objective.includes(prompt);
                return (
                  <button
                    key={templateKey}
                    type="button"
                    className="security-prompt-chip"
                    data-selected={selected ? 'true' : undefined}
                    aria-pressed={selected}
                    onClick={() => applyTemplate(prompt)}
                    data-testid={`security-template-${templateKey}`}
                  >
                    + {label}
                  </button>
                );
              })}
            </div>
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              {t('security.invest.launch.templatesHint')}
            </Typography.Text>
          </div>

          <div className="security-launch-field">
            <label htmlFor="security-scan-objective">
              {t('security.invest.launch.objectiveLabel')}
            </label>
            <Input.TextArea
              id="security-scan-objective"
              aria-label={t('security.invest.launch.objectiveLabel')}
              rows={4}
              maxLength={2000}
              value={objective}
              placeholder={t('security.invest.launch.objectivePlaceholder')}
              onChange={(event) => {
                setObjective(event.target.value);
                resetKey();
              }}
            />
          </div>

          <div className="security-launch-field">
            <label htmlFor="security-scan-scope">
              {t('security.invest.launch.scopeLabel')}
            </label>
            <Input.TextArea
              id="security-scan-scope"
              aria-label={t('security.invest.launch.scopeLabel')}
              rows={2}
              maxLength={2000}
              value={scope}
              placeholder={t('security.invest.launch.scopePlaceholder')}
              onChange={(event) => {
                setScope(event.target.value);
                resetKey();
              }}
            />
          </div>
        </div>
      )}
    </Modal>
  );
}
