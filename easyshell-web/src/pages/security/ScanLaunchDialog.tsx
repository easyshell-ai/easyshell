import { useCallback, useEffect, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Descriptions,
  Input,
  Modal,
  Select,
  Space,
  Spin,
  Tag,
  Typography,
} from 'antd';
import { useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { getHostList } from '../../api/host';
import { getChatSessions } from '../../api/ai';
import {
  createSecurityScan,
  finishSecurityScan,
  securityRequestError,
  type SecurityScan,
  type SecurityScanFinishStatus,
  type SecurityScanStatus,
} from '../../api/security';
import { newIdempotencyKey } from '../../utils/idempotencyKey';
import type { Agent, AiChatSession } from '../../types';

export interface ScanLaunchDialogProps {
  open: boolean;
  onClose: () => void;
  /** Optional preloaded hosts, otherwise the existing host API is used. */
  hosts?: Agent[];
  /** Optional preloaded AI sessions, otherwise the existing chat session API is used. */
  sessions?: AiChatSession[];
  /** Session already open in the AI workspace; never invented by this dialog. */
  defaultAiSessionId?: string | null;
  /** Host application callback for "进入对话调查"; falls back to `/ai/chat?session=...`. */
  onOpenChat?: (scan: SecurityScan) => void;
  onLaunched?: (scan: SecurityScan) => void;
}

function hostLabel(host: Agent, offlineText: string): string {
  const name = host.hostname ? `${host.hostname} (${host.id})` : host.id;
  return host.status === 1 ? name : `${name} · ${offlineText}`;
}

function isFinishedScan(status: SecurityScanStatus): boolean {
  return status === 'COMPLETED' || status === 'PARTIAL' || status === 'FAILED' || status === 'CANCELLED';
}

export default function ScanLaunchDialog({
  open,
  onClose,
  hosts,
  sessions,
  defaultAiSessionId,
  onOpenChat,
  onLaunched,
}: ScanLaunchDialogProps) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const [loadedHosts, setLoadedHosts] = useState<Agent[]>([]);
  const [loadedSessions, setLoadedSessions] = useState<AiChatSession[]>([]);
  const [hostsLoading, setHostsLoading] = useState(false);
  const [sessionsLoading, setSessionsLoading] = useState(false);
  const [hostsError, setHostsError] = useState(false);
  const [sessionsError, setSessionsError] = useState(false);
  const [targetAgentIds, setTargetAgentIds] = useState<string[]>([]);
  const [objective, setObjective] = useState('');
  const [scope, setScope] = useState('');
  const [aiSessionId, setAiSessionId] = useState('');
  const [submitError, setSubmitError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [launched, setLaunched] = useState<SecurityScan | null>(null);
  const [finishing, setFinishing] = useState(false);
  const [finishStatus, setFinishStatus] = useState<SecurityScanFinishStatus | null>(null);
  const [finishError, setFinishError] = useState<string | null>(null);
  const inFlightRef = useRef(false);
  const finishInFlightRef = useRef(false);
  const idempotencyKeyRef = useRef<string | null>(null);
  const chatOpenedRef = useRef(false);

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

  const loadSessions = useCallback(async () => {
    setSessionsLoading(true);
    setSessionsError(false);
    try {
      const response = await getChatSessions();
      if (response.code === 200) setLoadedSessions(response.data ?? []);
      else setSessionsError(true);
    } catch {
      setSessionsError(true);
    } finally {
      setSessionsLoading(false);
    }
  }, []);

  useEffect(() => {
    if (!open) return;
    setTargetAgentIds([]);
    setObjective('');
    setScope('');
    setAiSessionId(defaultAiSessionId ?? '');
    setSubmitError(null);
    setLaunched(null);
    setSubmitting(false);
    setFinishing(false);
    setFinishStatus(null);
    setFinishError(null);
    inFlightRef.current = false;
    finishInFlightRef.current = false;
    idempotencyKeyRef.current = null;
    chatOpenedRef.current = false;
  }, [open, defaultAiSessionId]);

  useEffect(() => {
    if (!open || hosts) return;
    void loadHosts();
  }, [open, hosts, loadHosts]);

  useEffect(() => {
    if (!open || sessions) return;
    void loadSessions();
  }, [open, sessions, loadSessions]);

  const hostChoices = hosts ?? loadedHosts;
  const sessionChoices = (sessions ?? loadedSessions).filter((session) => !session.archivedAt);
  const aiSessionOptions = sessionChoices.map((session) => ({
    value: session.id,
    label: `${session.title || session.id} · ${session.id}`,
  }));
  if (defaultAiSessionId && !aiSessionOptions.some((option) => option.value === defaultAiSessionId)) {
    aiSessionOptions.unshift({
      value: defaultAiSessionId,
      label: `${defaultAiSessionId} · ${t('security.scan.useCurrentSession')}`,
    });
  }

  const resetKey = () => {
    idempotencyKeyRef.current = null;
  };

  const handleClose = () => {
    if (submitting || finishing) return;
    onClose();
  };

  const submit = async () => {
    if (inFlightRef.current || submitting) return;
    const targets = Array.from(new Set(targetAgentIds));
    if (targets.length === 0 || !objective.trim() || !aiSessionId) {
      setSubmitError(t('security.scan.errors.required'));
      return;
    }
    inFlightRef.current = true;
    setSubmitting(true);
    setSubmitError(null);
    if (!idempotencyKeyRef.current) idempotencyKeyRef.current = newIdempotencyKey();
    const idempotencyKey = idempotencyKeyRef.current;
    try {
      const response = await createSecurityScan(
        {
          aiSessionId,
          objective: objective.trim(),
          scope: scope.trim() || undefined,
          targetAgentIds: targets,
        },
        idempotencyKey,
      );
      if (response.code === 200 && response.data) {
        setLaunched(response.data);
        onLaunched?.(response.data);
        return;
      }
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
    } catch (error) {
      setSubmitError(securityRequestError(error, t('security.scan.errors.failed')));
    } finally {
      inFlightRef.current = false;
      setSubmitting(false);
    }
  };

  const finish = async (status: SecurityScanFinishStatus) => {
    if (!launched || finishInFlightRef.current) return;
    finishInFlightRef.current = true;
    setFinishing(true);
    setFinishStatus(status);
    setFinishError(null);
    try {
      const response = await finishSecurityScan(launched.id, status);
      if (response.code === 200 && response.data) {
        setLaunched(response.data);
        return;
      }
      setFinishError(response.message || t('security.scan.finishFailed'));
    } catch (error) {
      setFinishError(securityRequestError(error, t('security.scan.finishFailed')));
    } finally {
      finishInFlightRef.current = false;
      setFinishing(false);
      setFinishStatus(null);
    }
  };

  const openChat = () => {
    if (!launched || chatOpenedRef.current || finishing) return;
    chatOpenedRef.current = true;
    if (onOpenChat) onOpenChat(launched);
    else navigate(`/ai/chat?session=${encodeURIComponent(launched.aiSessionId)}`);
  };

  const createSessionPath = () => {
    handleClose();
    navigate('/ai/chat');
  };

  const launchedFinished = launched !== null && isFinishedScan(launched.status);

  return (
    <Modal
      open={open}
      title={t('security.scan.title')}
      width={720}
      onCancel={handleClose}
      closable={!submitting && !finishing}
      mask={{ closable: !submitting && !finishing }}
      footer={
        launched ? (
          <Space wrap>
            <Button onClick={handleClose} disabled={finishing} aria-label={t('security.scan.close')}>
              {t('security.scan.close')}
            </Button>
            {!launchedFinished && (
              <Button
                danger
                aria-label={t('security.scan.cancelScan')}
                loading={finishing && finishStatus === 'CANCELLED'}
                disabled={finishing}
                onClick={() => void finish('CANCELLED')}
              >
                {t('security.scan.cancelScan')}
              </Button>
            )}
            {!launchedFinished && (
              <Button
                type="primary"
                aria-label={t('security.scan.finish')}
                loading={finishing && finishStatus === 'COMPLETED'}
                disabled={finishing}
                onClick={() => void finish('COMPLETED')}
              >
                {t('security.scan.finish')}
              </Button>
            )}
            <Button
              key="open-chat"
              type={launchedFinished ? 'primary' : 'default'}
              aria-label={t('security.scan.openChat')}
              disabled={finishing}
              onClick={openChat}
            >
              {t('security.scan.openChat')}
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
              disabled={aiSessionOptions.length === 0}
              aria-label={t('security.scan.submit')}
              onClick={() => void submit()}
            >
              {t('security.scan.submit')}
            </Button>
          </Space>
        )
      }
      destroyOnHidden
    >
      {launched ? (
        <Space orientation="vertical" size="middle" style={{ width: '100%' }}>
          <Alert
            type="success"
            showIcon
            title={t('security.scan.success')}
            description={t('security.scan.successHint')}
          />
          {launchedFinished && (
            <Alert
              type={launched.status === 'CANCELLED' ? 'warning' : 'success'}
              showIcon
              title={t('security.scan.finished')}
              description={t('security.scan.finishedHint')}
            />
          )}
          {finishError && <Alert type="error" showIcon title={finishError} />}
          <Descriptions size="small" column={1} bordered>
            <Descriptions.Item label={t('security.scan.scanId')}>
              <Typography.Text strong data-testid="security-scan-id">
                {launched.id}
              </Typography.Text>
            </Descriptions.Item>
            <Descriptions.Item label={t('security.scan.status')}>
              {t(`security.scanStatus.${launched.status}`)}
            </Descriptions.Item>
            <Descriptions.Item label={t('security.scan.session')}>
              {launched.aiSessionId}
            </Descriptions.Item>
          </Descriptions>
          <div>
            <Typography.Text strong>{t('security.scan.frozenTargets')}</Typography.Text>
            <ul style={{ margin: '8px 0 0', paddingInlineStart: 20 }} data-testid="security-scan-targets">
              {launched.targets.map((target) => (
                <li key={`${target.agentId}:${target.generation ?? 'unknown'}`}>
                  <Space size={4} wrap>
                    <Typography.Text>{target.agentId}</Typography.Text>
                    <Tag>{t('security.scan.generation', { generation: target.generation ?? '—' })}</Tag>
                    <Tag>{t(`security.scanTargetState.${target.state}`)}</Tag>
                  </Space>
                </li>
              ))}
            </ul>
          </div>
        </Space>
      ) : (
        <Space orientation="vertical" size="middle" style={{ width: '100%' }}>
          {submitError && <Alert type="error" showIcon title={submitError} />}

          <div>
            <label htmlFor="security-scan-targets">{t('security.scan.targets')}</label>
            <Select
              id="security-scan-targets"
              aria-label={t('security.scan.targets')}
              mode="multiple"
              maxCount={50}
              style={{ width: '100%' }}
              loading={hostsLoading}
              value={targetAgentIds}
              placeholder={t('security.scan.targetsPlaceholder')}
              options={hostChoices.map((host) => ({
                value: host.id,
                label: hostLabel(host, t('security.scan.offline')),
              }))}
              onChange={(values: string[]) => {
                setTargetAgentIds(values);
                resetKey();
              }}
            />
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              {t('security.scan.targetsHint')}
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

          <div>
            <label htmlFor="security-scan-objective">{t('security.scan.objective')}</label>
            <Input.TextArea
              id="security-scan-objective"
              aria-label={t('security.scan.objective')}
              rows={3}
              maxLength={2000}
              value={objective}
              placeholder={t('security.scan.objectivePlaceholder')}
              onChange={(event) => {
                setObjective(event.target.value);
                resetKey();
              }}
            />
          </div>

          <div>
            <label htmlFor="security-scan-scope">{t('security.scan.scope')}</label>
            <Input.TextArea
              id="security-scan-scope"
              aria-label={t('security.scan.scope')}
              rows={2}
              maxLength={2000}
              value={scope}
              placeholder={t('security.scan.scopePlaceholder')}
              onChange={(event) => {
                setScope(event.target.value);
                resetKey();
              }}
            />
          </div>

          <div>
            <label htmlFor="security-scan-session">{t('security.scan.session')}</label>
            {aiSessionOptions.length > 0 ? (
              <>
                <Select
                  id="security-scan-session"
                  aria-label={t('security.scan.session')}
                  style={{ width: '100%' }}
                  loading={sessionsLoading}
                  value={aiSessionId || undefined}
                  placeholder={t('security.scan.sessionPlaceholder')}
                  options={aiSessionOptions}
                  onChange={(value: string) => {
                    setAiSessionId(value);
                    resetKey();
                  }}
                />
                <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                  {t('security.scan.sessionHint')}
                </Typography.Text>
              </>
            ) : sessionsLoading ? (
              <div role="status" aria-label={t('security.scan.sessionPlaceholder')}>
                <Spin size="small" />
              </div>
            ) : (
              <Alert
                type="info"
                showIcon
                title={t('security.scan.noSessions')}
                description={t('security.scan.noSessionsHint')}
                action={
                  <Space orientation="vertical">
                    <Button size="small" type="primary" onClick={createSessionPath}>
                      {t('security.scan.createSession')}
                    </Button>
                    {!sessions && (
                      <Button size="small" onClick={() => void loadSessions()} loading={sessionsLoading}>
                        {t('security.scan.refreshSessions')}
                      </Button>
                    )}
                  </Space>
                }
              />
            )}
            {sessionsError && (
              <Alert
                type="error"
                showIcon
                style={{ marginTop: 8 }}
                title={t('security.scan.sessionsLoadFailed')}
                action={
                  <Button size="small" onClick={() => void loadSessions()}>
                    {t('security.scan.retry')}
                  </Button>
                }
              />
            )}
          </div>
        </Space>
      )}
    </Modal>
  );
}
