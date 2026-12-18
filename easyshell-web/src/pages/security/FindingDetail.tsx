import { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { useVerifiedSession } from '../../contexts/verifiedSession';
import { getSessionEpoch } from '../../api/request';
import {
  Alert,
  Button,
  Collapse,
  DatePicker,
  Descriptions,
  Drawer,
  Input,
  Modal,
  Space,
  Spin,
  Tag,
  Tooltip,
  Typography,
} from 'antd';
import { useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import dayjs, { type Dayjs } from 'dayjs';
import FindingScripts from './FindingScripts';
import {
  disposeSecurityFinding,
  getSecurityFinding,
  securityRequestError,
  type SecurityDisposition,
  type SecurityFindingDetail,
  type SecurityObservation,
  type SecurityObservationSource,
  type SecurityStateEvent,
} from '../../api/security';
import { resolveHostIdentity } from './hostIdentity';
import { securityFindingChatPath, securityScanDetailPath } from './securityNavigation';
import './findingDetail.css';

const severityColor: Record<SecurityFindingDetail['severity'], string> = {
  HIGH: 'red',
  MEDIUM: 'orange',
  LOW: 'blue',
};

const dispositionColor: Record<SecurityDisposition, string> = {
  OPEN: 'red',
  ACKNOWLEDGED: 'blue',
  ACCEPTED: 'gold',
  FALSE_POSITIVE: 'default',
  RESOLVED: 'green',
  REOPENED: 'volcano',
  NEEDS_REVIEW: 'orange',
};

const observationSourceColor: Record<SecurityObservationSource, string> = {
  AI: 'purple',
  VERIFY: 'cyan',
  USER: 'blue',
  SYSTEM: 'default',
};

export interface FindingDetailProps {
  findingId: number | null;
  open: boolean;
  onClose: () => void;
  onChanged?: (finding: SecurityFindingDetail) => void;
  onAddToChat?: (findingId: number, title: string) => void;
}

function timeValue(value: string | null): number {
  if (!value) return 0;
  const parsed = Date.parse(value);
  return Number.isNaN(parsed) ? 0 : parsed;
}

function formatTime(value: string | null, fallback: string): string {
  return value ? dayjs(value).format('YYYY-MM-DD HH:mm:ss') : fallback;
}

function safeHttpUrl(value: unknown): string | null {
  if (typeof value !== 'string') return null;
  const trimmed = value.trim();
  return /^https?:\/\//i.test(trimmed) ? trimmed : null;
}

function References({ value }: { value: unknown }) {
  const { t } = useTranslation();
  if (value == null || (Array.isArray(value) && value.length === 0)) {
    return (
      <Typography.Text type="secondary">{t('security.findingUx.refs.empty')}</Typography.Text>
    );
  }
  if (!Array.isArray(value)) {
    return (
      <pre className="finding-ux-code">{JSON.stringify(value, null, 2)}</pre>
    );
  }
  return (
    <ul style={{ margin: 0, paddingInlineStart: 20 }}>
      {value.map((item, index) => {
        const reference = (item ?? {}) as { label?: unknown; url?: unknown; note?: unknown };
        const label = typeof reference.label === 'string' ? reference.label : null;
        const note = typeof reference.note === 'string' ? reference.note : null;
        const url = safeHttpUrl(reference.url);
        return (
          <li key={`${url ?? label ?? 'reference'}-${index}`}>
            {url ? (
              <a href={url} target="_blank" rel="noopener noreferrer">
                {label || url}
              </a>
            ) : (
              <Typography.Text>{label || t('security.findingUx.refs.untitled')}</Typography.Text>
            )}
            {note && (
              <div>
                <Typography.Text type="secondary">{note}</Typography.Text>
              </div>
            )}
          </li>
        );
      })}
    </ul>
  );
}

function ObservationItem({
  observation,
  onOpenScan,
}: {
  observation: SecurityObservation;
  onOpenScan: (scanId: number) => void;
}) {
  const { t } = useTranslation();
  const fallback = t('security.findingUx.never');
  const resultLabel =
    observation.resultCode === 0 || observation.resultCode === 1 || observation.resultCode === 2
      ? t(`security.findingUx.evidence.resultMeaning.${observation.resultCode}`)
      : observation.resultCode != null
        ? t('security.findingUx.evidence.resultMeaningOther', { code: observation.resultCode })
        : null;

  return (
    <li style={{ marginBottom: 12 }}>
      <Space size={4} wrap>
        <Tag color={observationSourceColor[observation.source]}>
          {t(`security.findingUx.evidence.source.${observation.source}`)}
        </Tag>
        {observation.late && (
          <Tag color="orange">{t('security.findingUx.evidence.lateBadge')}</Tag>
        )}
        {resultLabel && <Tag>{resultLabel}</Tag>}
        {observation.scanId != null && (
          <Button
            size="small"
            type="link"
            style={{ padding: 0, height: 'auto' }}
            onClick={() => onOpenScan(observation.scanId!)}
          >
            {t('security.findingUx.evidence.scanLink', { scanId: observation.scanId })}
          </Button>
        )}
        {observation.taskId && (
          <Tag>
            {t('security.findingUx.evidence.taskTag', { taskId: observation.taskId })}
          </Tag>
        )}
        <Typography.Text type="secondary" style={{ fontSize: 12 }}>
          {formatTime(observation.observedAt ?? observation.receivedAt, fallback)}
        </Typography.Text>
      </Space>
      <Typography.Paragraph style={{ margin: '4px 0 0', whiteSpace: 'pre-wrap' }}>
        {observation.evidenceSummary || t('security.findingUx.evidence.noSummary')}
      </Typography.Paragraph>
    </li>
  );
}

function StateEventItem({ event }: { event: SecurityStateEvent }) {
  const { t } = useTranslation();
  return (
    <li style={{ marginBottom: 12 }}>
      <Space size={4} wrap>
        <Tag color={event.fromDisposition ? dispositionColor[event.fromDisposition] : 'default'}>
          {event.fromDisposition
            ? t(`security.findingUx.rating.disposition.${event.fromDisposition}`)
            : t('security.findingUx.timeline.initial')}
        </Tag>
        <span aria-hidden="true">→</span>
        <Tag color={dispositionColor[event.toDisposition]}>
          {t(`security.findingUx.rating.disposition.${event.toDisposition}`)}
        </Tag>
        <Tag color={observationSourceColor[event.source]}>
          {t(`security.findingUx.timeline.sourceLabel.${event.source}`)}
        </Tag>
        <Typography.Text type="secondary" style={{ fontSize: 12 }}>
          {formatTime(event.createdAt, t('security.findingUx.never'))}
        </Typography.Text>
      </Space>
      <div>
        <Typography.Text>{event.reason || t('security.findingUx.timeline.noReason')}</Typography.Text>
      </div>
      <Typography.Text type="secondary" style={{ fontSize: 12 }}>
        {event.actorUserId == null
          ? t('security.findingUx.timeline.actorSystem')
          : t('security.findingUx.timeline.actorUser', { id: event.actorUserId })}
      </Typography.Text>
    </li>
  );
}

export default function FindingDetail(props: FindingDetailProps) {
  const session = useVerifiedSession();
  if (!props.open || props.findingId == null) return null;
  return <OpenFinding key={`${session?.epoch}:${session?.userId}:${props.findingId}`} {...props} />;
}

function OpenFinding({
  findingId,
  open,
  onClose,
  onChanged,
  onAddToChat,
}: FindingDetailProps) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const [detail, setDetail] = useState<SecurityFindingDetail | null>(null);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [reloadToken, setReloadToken] = useState(0);
  const [disposeAction, setDisposeAction] = useState<SecurityDisposition | null>(null);
  const [reason, setReason] = useState('');
  const [acceptedUntil, setAcceptedUntil] = useState<Dayjs | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);
  const [conflict, setConflict] = useState(false);
  const [stale, setStale] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [addedToChat, setAddedToChat] = useState(false);
  const addedRef = useRef(false);
  const active = useRef(false);
  useLayoutEffect(() => {
    active.current = true;
    return () => { active.current = false; };
  }, []);

  useEffect(() => {
    if (!open || findingId == null) return undefined;
    let disposed = false;
    getSecurityFinding(findingId)
      .then((response) => {
        if (disposed) return;
        if (response.code === 200 && response.data?.id === findingId) {
          setDetail(response.data);
          setStale(false);
        } else {
          setLoadError(response.message || t('security.findingUx.fetchFailed'));
        }
      })
      .catch((error: unknown) => {
        if (!disposed) {
          setLoadError(securityRequestError(error, t('security.findingUx.fetchFailed')));
        }
      })
      .finally(() => {
        if (!disposed) setLoading(false);
      });
    return () => {
      disposed = true;
    };
  }, [findingId, open, reloadToken, t]);

  const observations = useMemo(
    () =>
      [...(detail?.observations ?? [])].sort(
        (left, right) =>
          timeValue(right.receivedAt ?? right.observedAt) -
            timeValue(left.receivedAt ?? left.observedAt) || right.id - left.id,
      ),
    [detail],
  );

  const stateEvents = useMemo(
    () =>
      [...(detail?.stateEvents ?? [])].sort(
        (left, right) =>
          timeValue(left.createdAt) - timeValue(right.createdAt) || left.id - right.id,
      ),
    [detail],
  );

  const latestScanId = useMemo(
    () => observations.find((obs) => obs.scanId != null)?.scanId ?? null,
    [observations],
  );

  const resolvedHost = useMemo(() => {
    if (!detail) return null;
    return resolveHostIdentity({
      agentId: detail.agentId,
      hostname: detail.hostname,
      ip: detail.hostIp,
      online: detail.hostOnline,
      generationCurrent: detail.generationCurrent,
    });
  }, [detail]);

  const latestResolveSource = useMemo(() => {
    if (detail?.disposition !== 'RESOLVED') return null;
    for (let i = stateEvents.length - 1; i >= 0; i -= 1) {
      if (stateEvents[i].toDisposition === 'RESOLVED') return stateEvents[i].source;
    }
    return null;
  }, [detail, stateEvents]);

  const refresh = () => {
    if (submitting) return;
    setLoading(true);
    setLoadError(null);
    setDetail(null);
    addedRef.current = false;
    setAddedToChat(false);
    setConflict(false);
    setStale(false);
    setDisposeAction(null);
    setActionError(null);
    setReloadToken((value) => value + 1);
  };

  const openDisposition = (action: SecurityDisposition) => {
    setDisposeAction(action);
    setReason('');
    setAcceptedUntil(null);
    setActionError(null);
    setConflict(false);
  };

  const submitDisposition = async () => {
    if (!detail || !disposeAction || submitting) return;
    const trimmedReason = reason.trim();
    if (!trimmedReason) {
      setActionError(t('security.findingUx.dispose.reasonRequired'));
      return;
    }
    setSubmitting(true);
    const epoch = getSessionEpoch();
    const current = () => active.current && getSessionEpoch() === epoch;
    setActionError(null);
    setConflict(false);
    try {
      const response = await disposeSecurityFinding(detail.id, {
        disposition: disposeAction,
        reason: trimmedReason,
        expectedVersion: detail.version ?? 0,
        acceptedUntil:
          disposeAction === 'ACCEPTED' && acceptedUntil
            ? acceptedUntil.toISOString()
            : undefined,
      });
      if (!current()) return;
      if (response.code === 200 && response.data?.id === detail.id) {
        setDetail(response.data);
        setDisposeAction(null);
        onChanged?.(response.data);
        return;
      }
      if (response.code === 409) {
        setConflict(true);
        setStale(true);
        setActionError(t('security.findingUx.versionConflict'));
        return;
      }
      setActionError(response.message || t('security.findingUx.dispose.failed'));
    } catch (error) {
      if (current()) setActionError(securityRequestError(error, t('security.findingUx.dispose.failed')));
    } finally {
      if (current()) setSubmitting(false);
    }
  };

  const triggerChatDraft = (draftText?: string) => {
    if (!detail) return;
    if (onAddToChat) {
      addedRef.current = true;
      setAddedToChat(true);
      onAddToChat(detail.id, draftText || detail.title);
      return;
    }
    navigate(securityFindingChatPath(detail.id, draftText || detail.title));
  };

  const handleReEvaluate = () => {
    if (!detail) return;
    const hostDesc = resolvedHost?.identityUnknown
      ? detail.agentId
      : resolvedHost?.primaryText ?? detail.agentId;
    const latestEvidence = observations[0]?.evidenceSummary ?? '—';
    const prompt = t('security.findingUx.rating.reEvaluatePrompt', {
      id: detail.id,
      title: detail.title,
      host: hostDesc,
      severity: t(`security.findingUx.rating.severity.${detail.severity}`),
      confidence: t(`security.findingUx.rating.confidence.${detail.confidence}`),
      evidence: latestEvidence.slice(0, 200),
    });
    triggerChatDraft(prompt);
  };

  const actionButtons: { key: SecurityDisposition; label: string }[] = [
    { key: 'RESOLVED', label: t('security.findingUx.dispose.resolveManual') },
    { key: 'ACKNOWLEDGED', label: t('security.findingUx.dispose.acknowledge') },
    { key: 'ACCEPTED', label: t('security.findingUx.dispose.accept') },
    { key: 'FALSE_POSITIVE', label: t('security.findingUx.dispose.falsePositive') },
    { key: 'REOPENED', label: t('security.findingUx.dispose.reopen') },
  ];

  const isProvisional = detail?.confidence === 'NEEDS_REVIEW';

  return (
    <Drawer
      open={open}
      onClose={onClose}
      width={760}
      className="finding-ux-drawer"
      title={t('security.findingUx.drawerTitle')}
      destroyOnHidden
    >
      {loading && (
        <div style={{ padding: 32, textAlign: 'center' }}>
          <Spin description={t('security.findingUx.loading')}>
            <div style={{ minHeight: 80 }} />
          </Spin>
        </div>
      )}

      {!loading && loadError && (
        <Alert
          type="error"
          showIcon
          title={t('security.findingUx.fetchFailed')}
          description={loadError}
          action={
            <Button size="small" onClick={refresh}>
              {t('security.findingUx.refresh')}
            </Button>
          }
        />
      )}

      {!loading && !loadError && detail && resolvedHost && (
        <Space orientation="vertical" size="middle" style={{ width: '100%' }}>
          <div className="finding-ux-summary-card" data-testid="finding-host-bar">
            <div className="finding-ux-summary-top">
              <div className="finding-ux-summary-host">
                <Typography.Text type="secondary">
                  {t('security.findingUx.host.sectionLabel')}:
                </Typography.Text>
                {resolvedHost.identityUnknown ? (
                  <>
                    <Typography.Text code>{detail.agentId}</Typography.Text>
                    <Tag>{t('security.findingUx.host.unknownIdentity')}</Tag>
                  </>
                ) : (
                  <>
                    {resolvedHost.hostname && (
                      <Typography.Text strong>{resolvedHost.hostname}</Typography.Text>
                    )}
                    {resolvedHost.ip && (
                      <Typography.Text code>{resolvedHost.ip}</Typography.Text>
                    )}
                    {resolvedHost.needsShortId && (
                      <Tag>
                        {t('security.findingUx.host.shortId', { id: resolvedHost.shortId })}
                      </Tag>
                    )}
                    <Tag color={detail.hostOnline ? 'green' : detail.hostOnline === false ? 'default' : 'blue'}>
                      {detail.hostOnline === true
                        ? t('security.findingUx.host.online')
                        : detail.hostOnline === false
                          ? t('security.findingUx.host.offline')
                          : t('security.findingUx.host.statusUnknown')}
                    </Tag>
                  </>
                )}
              </div>
              <div className="finding-ux-summary-actions">
                {latestScanId != null && (
                  <Button
                    size="small"
                    type="link"
                    onClick={() => {
                      onClose();
                      navigate(securityScanDetailPath(latestScanId));
                    }}
                  >
                    {t('security.findingUx.host.openRelatedScan', { scanId: latestScanId })}
                  </Button>
                )}
                <Tooltip title={t('security.findingUx.rating.reEvaluateHint')}>
                  <Button
                    size="small"
                    disabled={addedToChat}
                    onClick={handleReEvaluate}
                    aria-label={t('security.findingUx.rating.reEvaluateBtn')}
                  >
                    {addedToChat
                      ? t('security.findingUx.rating.reEvaluatePrepared')
                      : t('security.findingUx.rating.reEvaluateBtn')}
                  </Button>
                </Tooltip>
              </div>
            </div>

            <h3 className="finding-ux-summary-title">{detail.title}</h3>

            <Space size={6} wrap>
              <Tag color={severityColor[detail.severity]}>
                {t(
                  isProvisional
                    ? 'security.findingUx.rating.aiBadgeProvisional'
                    : 'security.findingUx.rating.aiBadge',
                  {
                    severity: t(`security.findingUx.rating.severity.${detail.severity}`),
                  },
                )}
              </Tag>
              <Tag>{t(`security.findingUx.rating.type.${detail.type}`)}</Tag>
              <Tag color={isProvisional ? 'orange' : 'green'}>
                {t('security.findingUx.rating.confidenceLabel')}:{' '}
                {t(`security.findingUx.rating.confidence.${detail.confidence}`)}
              </Tag>
              <Tag color={dispositionColor[detail.disposition]}>
                {detail.disposition === 'ACCEPTED' && detail.acceptedUntil
                  ? t('security.findingUx.rating.disposition.ACCEPTED_UNTIL', {
                      time: formatTime(detail.acceptedUntil, ''),
                    })
                  : t(`security.findingUx.rating.disposition.${detail.disposition}`)}
              </Tag>
              {detail.disposition === 'RESOLVED' && latestResolveSource === 'USER' && (
                <Tag color="gold">{t('security.findingUx.rating.resolvedByUserNote')}</Tag>
              )}
              {detail.disposition === 'RESOLVED' && latestResolveSource === 'VERIFY' && (
                <Tag color="cyan">{t('security.findingUx.rating.resolvedByVerifyNote')}</Tag>
              )}
            </Space>

            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              {t('security.findingUx.rating.disclaimer')}
            </Typography.Text>

            {detail.generationCurrent === false && (
              <Alert
                type="warning"
                showIcon
                title={t('security.findingUx.host.historicalGenerationTag')}
                description={t('security.findingUx.host.historicalGenerationDesc')}
              />
            )}
          </div>

          {isProvisional && (
            <Alert
              type="warning"
              showIcon
              title={t('security.findingUx.rating.provisionalTitle')}
              description={t('security.findingUx.rating.provisionalDesc')}
            />
          )}

          {stale && (
            <Alert
              type="warning"
              showIcon
              title={t('security.findingUx.versionConflict')}
              action={
                <Button size="small" onClick={refresh}>
                  {t('security.findingUx.refresh')}
                </Button>
              }
            />
          )}

          <section className="finding-ux-section" data-testid="finding-ai-assessment">
            <div className="finding-ux-section-head">
              <div>
                <Typography.Title level={5} style={{ margin: 0 }}>
                  {t('security.findingUx.rating.sectionTitle')}
                </Typography.Title>
              </div>
            </div>

            <div>
              <Typography.Text strong>
                {t('security.findingUx.rating.rationaleTitle')}
              </Typography.Text>
              <Typography.Paragraph style={{ margin: '4px 0 10px', whiteSpace: 'pre-wrap' }}>
                {detail.severityRationale?.trim() || t('security.findingUx.rating.noRationale')}
              </Typography.Paragraph>

              <Typography.Text strong>
                {t('security.findingUx.rating.descriptionTitle')}
              </Typography.Text>
              <Typography.Paragraph style={{ margin: '4px 0 10px', whiteSpace: 'pre-wrap' }}>
                {detail.description || t('security.findingUx.rating.noDescription')}
              </Typography.Paragraph>

              <Space size={6} align="center">
                <Typography.Text strong>
                  {t('security.findingUx.rating.attackScenarioTitle')}
                </Typography.Text>
                <Tag>{t('security.findingUx.rating.attackScenarioBadge')}</Tag>
              </Space>
              <Typography.Paragraph style={{ margin: '4px 0 0', whiteSpace: 'pre-wrap' }}>
                {detail.attackScenario || t('security.findingUx.rating.noAttackScenario')}
              </Typography.Paragraph>
            </div>
          </section>

          <section className="finding-ux-section">
            <FindingScripts
              key={detail.id}
              findingId={detail.id}
              finding={detail}
              hasVerification={detail.verification != null}
              onAddToChat={triggerChatDraft}
              onFindingShouldRefresh={refresh}
            />
          </section>

          <section className="finding-ux-section">
            <div className="finding-ux-section-head">
              <div>
                <Typography.Title level={5} style={{ margin: 0 }}>
                  {t('security.findingUx.dispose.sectionTitle')}
                </Typography.Title>
              </div>
            </div>
            <Space wrap>
              {actionButtons.map((action) => (
                <Button
                  key={action.key}
                  disabled={stale || detail.disposition === action.key}
                  onClick={() => openDisposition(action.key)}
                >
                  {action.label}
                </Button>
              ))}
            </Space>
          </section>

          <section className="finding-ux-section">
            <div className="finding-ux-section-head">
              <div>
                <Typography.Title level={5} style={{ margin: 0 }}>
                  {t('security.findingUx.evidence.sectionTitle')}
                </Typography.Title>
                <p className="finding-ux-section-hint">
                  {t('security.findingUx.evidence.retentionNote')}
                </p>
              </div>
              <Tag>{observations.length}</Tag>
            </div>
            {observations.length === 0 ? (
              <Typography.Text type="secondary">
                {t('security.findingUx.evidence.empty')}
              </Typography.Text>
            ) : (
              <ol style={{ margin: 0, paddingInlineStart: 20 }} data-testid="security-observations">
                {observations.map((observation) => (
                  <ObservationItem
                    key={observation.id}
                    observation={observation}
                    onOpenScan={(sid) => {
                      onClose();
                      navigate(securityScanDetailPath(sid));
                    }}
                  />
                ))}
              </ol>
            )}
          </section>

          <section className="finding-ux-section">
            <div className="finding-ux-section-head">
              <Typography.Title level={5} style={{ margin: 0 }}>
                {t('security.findingUx.timeline.sectionTitle')}
              </Typography.Title>
              <Tag>{stateEvents.length}</Tag>
            </div>
            {stateEvents.length === 0 ? (
              <Typography.Text type="secondary">
                {t('security.findingUx.timeline.empty')}
              </Typography.Text>
            ) : (
              <ol style={{ margin: 0, paddingInlineStart: 20 }} data-testid="security-state-events">
                {stateEvents.map((event) => (
                  <StateEventItem key={event.id} event={event} />
                ))}
              </ol>
            )}
          </section>

          <section className="finding-ux-section">
            <div className="finding-ux-section-head">
              <Typography.Title level={5} style={{ margin: 0 }}>
                {t('security.findingUx.refs.sectionTitle')}
              </Typography.Title>
            </div>
            <References value={detail.references} />
          </section>

          <section className="finding-ux-section">
            <Collapse
              ghost
              size="small"
              items={[
                {
                  key: 'tech',
                  label: `${t('security.findingUx.tech.panelTitle')} · ${t('security.findingUx.tech.panelHint')}`,
                  children: (
                    <Descriptions size="small" column={1} bordered>
                      <Descriptions.Item label={t('security.findingUx.tech.findingId')}>
                        #{detail.id}
                      </Descriptions.Item>
                      <Descriptions.Item label={t('security.findingUx.tech.agentId')}>
                        <Typography.Text code copyable={{ text: detail.agentId }}>
                          {detail.agentId}
                        </Typography.Text>
                      </Descriptions.Item>
                      <Descriptions.Item label={t('security.findingUx.tech.generation')}>
                        {detail.generation ?? t('security.findingUx.tech.generationUnknown')}
                      </Descriptions.Item>
                      <Descriptions.Item label={t('security.findingUx.host.location')}>
                        {detail.location || '—'}
                      </Descriptions.Item>
                      <Descriptions.Item label={t('security.findingUx.host.asset')}>
                        {detail.assetKey || '—'}
                      </Descriptions.Item>
                      <Descriptions.Item label={t('security.findingUx.tech.fingerprint')}>
                        <Typography.Text code copyable={{ text: detail.fingerprint }} style={{ fontSize: 12 }}>
                          {detail.fingerprint}
                        </Typography.Text>
                      </Descriptions.Item>
                      <Descriptions.Item label={t('security.findingUx.tech.version')}>
                        {detail.version ?? '—'}
                      </Descriptions.Item>
                      <Descriptions.Item label={t('security.findingUx.host.firstSeen')}>
                        {formatTime(detail.firstSeenAt, t('security.findingUx.never'))}
                      </Descriptions.Item>
                      <Descriptions.Item label={t('security.findingUx.host.lastSeen')}>
                        {formatTime(detail.lastSeenAt, t('security.findingUx.never'))}
                      </Descriptions.Item>
                    </Descriptions>
                  ),
                },
              ]}
            />
          </section>
        </Space>
      )}

      <Modal
        open={disposeAction !== null}
        title={
          disposeAction
            ? t('security.findingUx.dispose.modalTitle', {
                action: t(`security.findingUx.rating.disposition.${disposeAction}`),
              })
            : t('security.findingUx.dispose.sectionTitle')
        }
        okText={t('security.findingUx.dispose.submit')}
        cancelText={t('security.findingUx.dispose.cancel')}
        confirmLoading={submitting}
        okButtonProps={{ disabled: !reason.trim() || submitting }}
        onOk={() => void submitDisposition()}
        onCancel={() => {
          if (submitting) return;
          setDisposeAction(null);
          setActionError(null);
          setConflict(false);
        }}
        destroyOnHidden
      >
        <Space orientation="vertical" size="middle" style={{ width: '100%' }}>
          {disposeAction === 'RESOLVED' && (
            <Alert
              type="info"
              showIcon
              title={t('security.findingUx.dispose.unverifiedResolveNotice')}
            />
          )}
          {disposeAction === 'ACKNOWLEDGED' && (
            <Alert
              type="info"
              showIcon
              title={t('security.findingUx.dispose.acknowledgeNotice')}
            />
          )}
          {actionError && (
            <Alert
              type={conflict ? 'warning' : 'error'}
              showIcon
              title={actionError}
              action={
                conflict ? (
                  <Button size="small" onClick={refresh}>
                    {t('security.findingUx.refresh')}
                  </Button>
                ) : undefined
              }
            />
          )}
          <div>
            <label htmlFor="security-disposition-reason">
              {t('security.findingUx.dispose.reasonLabel')}
            </label>
            <Input.TextArea
              id="security-disposition-reason"
              aria-label={t('security.findingUx.dispose.reasonLabel')}
              rows={4}
              maxLength={2000}
              value={reason}
              placeholder={t('security.findingUx.dispose.reasonPlaceholder')}
              onChange={(event) => setReason(event.target.value)}
            />
          </div>
          {disposeAction === 'ACCEPTED' && (
            <div>
              <label htmlFor="security-disposition-accepted-until">
                {t('security.findingUx.dispose.acceptedUntilLabel')}
              </label>
              <DatePicker
                id="security-disposition-accepted-until"
                showTime
                style={{ width: '100%' }}
                value={acceptedUntil}
                placeholder={t('security.findingUx.dispose.acceptedUntilPlaceholder')}
                onChange={(value) => setAcceptedUntil(value)}
              />
              <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                {t('security.findingUx.dispose.acceptedUntilHint')}
              </Typography.Text>
            </div>
          )}
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {t('security.findingUx.dispose.versionNote', { version: detail?.version ?? '—' })}
          </Typography.Text>
        </Space>
      </Modal>
    </Drawer>
  );
}
