import { useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Button,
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
  theme,
} from 'antd';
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

const severityLabelKey = (severity: SecurityFindingDetail['severity']) => `security.severity.${severity}`;
const dispositionLabelKey = (disposition: SecurityDisposition) => `security.disposition.${disposition}`;
const typeLabelKey = (type: SecurityFindingDetail['type']) => `security.type.${type}`;
const observationSourceLabelKey = (source: SecurityObservationSource) => `security.observationSource.${source}`;

export interface FindingDetailProps {
  findingId: number | null;
  open: boolean;
  onClose: () => void;
  onChanged?: (finding: SecurityFindingDetail) => void;
  /** Injected by the host application once the chat request contract (Lane B) exists. */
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

function renderJson(value: unknown): string {
  if (typeof value === 'string') return value;
  try {
    return JSON.stringify(value, null, 2);
  } catch {
    return String(value);
  }
}

function JsonBlock({ value }: { value: unknown }) {
  return (
    <pre
      style={{
        margin: 0,
        padding: 12,
        maxHeight: 320,
        overflow: 'auto',
        whiteSpace: 'pre-wrap',
        wordBreak: 'break-word',
        background: 'var(--es-color-bg-layout)',
        borderRadius: 8,
        fontSize: 12,
      }}
    >
      {renderJson(value)}
    </pre>
  );
}

function safeHttpUrl(value: unknown): string | null {
  if (typeof value !== 'string') return null;
  const trimmed = value.trim();
  return /^https?:\/\//i.test(trimmed) ? trimmed : null;
}

function References({ value }: { value: unknown }) {
  const { t } = useTranslation();
  if (value == null) return <Typography.Text type="secondary">{t('security.detail.noReferences')}</Typography.Text>;
  if (!Array.isArray(value)) return <JsonBlock value={value} />;
  if (value.length === 0) {
    return <Typography.Text type="secondary">{t('security.detail.noReferences')}</Typography.Text>;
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
              <Typography.Text>{label || t('security.detail.reference')}</Typography.Text>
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

function ObservationItem({ observation }: { observation: SecurityObservation }) {
  const { t } = useTranslation();
  const fallback = t('security.detail.never');
  return (
    <li style={{ marginBottom: 12 }}>
      <Space size={4} wrap>
        <Tag color={observationSourceColor[observation.source]}>
          {t(observationSourceLabelKey(observation.source))}
        </Tag>
        {observation.late && <Tag color="orange">{t('security.detail.late')}</Tag>}
        <Typography.Text type="secondary">
          {formatTime(observation.observedAt ?? observation.receivedAt, fallback)}
        </Typography.Text>
        {observation.findingRevision != null && (
          <Typography.Text type="secondary">
            {t('security.detail.revision', { revision: observation.findingRevision })}
          </Typography.Text>
        )}
        {observation.resultCode != null && (
          <Typography.Text type="secondary">
            {t('security.detail.resultCode', { code: observation.resultCode })}
          </Typography.Text>
        )}
      </Space>
      <Typography.Paragraph style={{ margin: '4px 0 0', whiteSpace: 'pre-wrap' }}>
        {observation.evidenceSummary || t('security.detail.noEvidenceSummary')}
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
            ? t(dispositionLabelKey(event.fromDisposition))
            : t('security.detail.initialState')}
        </Tag>
        <span aria-hidden="true">→</span>
        <Tag color={dispositionColor[event.toDisposition]}>
          {t(dispositionLabelKey(event.toDisposition))}
        </Tag>
        <Tag color={observationSourceColor[event.source]}>
          {t(observationSourceLabelKey(event.source))}
        </Tag>
        <Typography.Text type="secondary">
          {formatTime(event.createdAt, t('security.detail.never'))}
        </Typography.Text>
      </Space>
      <div>
        <Typography.Text>{event.reason || t('security.detail.noReason')}</Typography.Text>
      </div>
      <Typography.Text type="secondary" style={{ fontSize: 12 }}>
        {event.actorUserId == null
          ? t('security.detail.actorSystem')
          : t('security.detail.actor', { id: event.actorUserId })}
        {event.expectedVersion != null
          ? ` · ${t('security.detail.expectedVersion', { version: event.expectedVersion })}`
          : ''}
      </Typography.Text>
    </li>
  );
}

export default function FindingDetail({
  findingId,
  open,
  onClose,
  onChanged,
  onAddToChat,
}: FindingDetailProps) {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const [detail, setDetail] = useState<SecurityFindingDetail | null>(null);
  const [loading, setLoading] = useState(false);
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
  const [hasScriptVersions, setHasScriptVersions] = useState(false);
  const addedRef = useRef(false);

  useEffect(() => {
    if (!open || findingId == null) return undefined;
    let disposed = false;
    setLoading(true);
    setLoadError(null);
    setDetail(null);
    setHasScriptVersions(false);
    getSecurityFinding(findingId)
      .then((response) => {
        if (disposed) return;
        if (response.code === 200 && response.data) {
          setDetail(response.data);
          setStale(false);
        } else {
          setLoadError(response.message || t('security.detail.fetchFailed'));
        }
      })
      .catch((error: unknown) => {
        if (!disposed) {
          setLoadError(securityRequestError(error, t('security.detail.fetchFailed')));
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

  const refresh = () => {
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
      setActionError(t('security.detail.dispose.reasonRequired'));
      return;
    }
    setSubmitting(true);
    setActionError(null);
    setConflict(false);
    try {
      const response = await disposeSecurityFinding(detail.id, {
        disposition: disposeAction,
        reason: trimmedReason,
        expectedVersion: detail.version ?? 0,
        acceptedUntil:
          disposeAction === 'ACCEPTED' && acceptedUntil
            ? acceptedUntil.format('YYYY-MM-DDTHH:mm:ss')
            : undefined,
      });
      if (response.code === 200 && response.data) {
        setDetail(response.data);
        setDisposeAction(null);
        onChanged?.(response.data);
        return;
      }
      if (response.code === 409) {
        setConflict(true);
        setStale(true);
        setActionError(t('security.detail.versionConflict'));
        return;
      }
      setActionError(response.message || t('security.detail.dispose.failed'));
    } catch (error) {
      setActionError(securityRequestError(error, t('security.detail.dispose.failed')));
    } finally {
      setSubmitting(false);
    }
  };

  const addToChat = () => {
    if (!detail || addedRef.current || !onAddToChat) return;
    addedRef.current = true;
    setAddedToChat(true);
    onAddToChat(detail.id, detail.title);
  };

  const actionButtons: { key: SecurityDisposition; label: string }[] = [
    { key: 'RESOLVED', label: t('security.detail.dispose.resolve') },
    { key: 'ACCEPTED', label: t('security.detail.dispose.accept') },
    { key: 'FALSE_POSITIVE', label: t('security.detail.dispose.falsePositive') },
    { key: 'REOPENED', label: t('security.detail.dispose.reopen') },
  ];

  const mutedText = { color: token.colorTextSecondary };

  return (
    <Drawer
      open={open}
      onClose={onClose}
      width={760}
      title={t('security.detail.title')}
      destroyOnHidden
    >
      {loading && (
        <div style={{ padding: 32, textAlign: 'center' }}>
          <Spin tip={t('security.detail.loading')}>
            <div style={{ minHeight: 80 }} />
          </Spin>
        </div>
      )}

      {!loading && loadError && (
        <Alert
          type="error"
          showIcon
          title={t('security.detail.fetchFailed')}
          description={loadError}
          action={
            <Button size="small" onClick={refresh}>
              {t('security.detail.refresh')}
            </Button>
          }
        />
      )}

      {!loading && !loadError && detail && (
        <Space orientation="vertical" size="large" style={{ width: '100%' }}>
          <div>
            <Typography.Title level={4} style={{ margin: '0 0 8px' }}>
              {detail.title}
            </Typography.Title>
            <Space size={4} wrap>
              <Tag color={severityColor[detail.severity]}>{t(severityLabelKey(detail.severity))}</Tag>
              <Tag>{t(typeLabelKey(detail.type))}</Tag>
              <Tag color={dispositionColor[detail.disposition]}>
                {t(dispositionLabelKey(detail.disposition))}
              </Tag>
              <Tag>{t('security.detail.versionTag', { version: detail.version ?? '—' })}</Tag>
            </Space>
          </div>

          {stale && (
            <Alert
              type="warning"
              showIcon
              title={t('security.detail.versionConflict')}
              action={
                <Button size="small" onClick={refresh}>
                  {t('security.detail.refresh')}
                </Button>
              }
            />
          )}

          <Descriptions size="small" column={2} bordered>
            <Descriptions.Item label={t('security.list.host')}>
              {detail.agentId}
            </Descriptions.Item>
            <Descriptions.Item label={t('security.detail.generation')}>
              {detail.generation ?? t('security.list.generationUnknown')}
            </Descriptions.Item>
            <Descriptions.Item label={t('security.detail.asset')}>
              {detail.assetKey || '—'}
            </Descriptions.Item>
            <Descriptions.Item label={t('security.detail.location')}>
              {detail.location || '—'}
            </Descriptions.Item>
            <Descriptions.Item label={t('security.detail.confidence')}>
              {t(`security.confidence.${detail.confidence}`)}
            </Descriptions.Item>
            <Descriptions.Item label={t('security.detail.version')}>
              {detail.version ?? '—'}
            </Descriptions.Item>
            <Descriptions.Item label={t('security.detail.firstSeen')}>
              {formatTime(detail.firstSeenAt, t('security.detail.never'))}
            </Descriptions.Item>
            <Descriptions.Item label={t('security.detail.lastSeen')}>
              {formatTime(detail.lastSeenAt, t('security.detail.never'))}
            </Descriptions.Item>
            {detail.resolvedAt && (
              <Descriptions.Item label={t('security.detail.resolvedAt')}>
                {formatTime(detail.resolvedAt, t('security.detail.never'))}
              </Descriptions.Item>
            )}
            {detail.acceptedUntil && (
              <Descriptions.Item label={t('security.detail.acceptedUntil')}>
                {formatTime(detail.acceptedUntil, t('security.detail.never'))}
              </Descriptions.Item>
            )}
          </Descriptions>

          <Space wrap>
            <Tooltip
              title={!onAddToChat ? t('security.detail.addToChatUnavailable') : undefined}
            >
              <Button
                disabled={!onAddToChat || addedToChat}
                onClick={addToChat}
                aria-label={t('security.detail.addToChat')}
              >
                {addedToChat ? t('security.detail.addedToChat') : t('security.detail.addToChat')}
              </Button>
            </Tooltip>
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

          <section>
            <Typography.Title level={5}>{t('security.detail.description')}</Typography.Title>
            <Typography.Paragraph style={{ whiteSpace: 'pre-wrap', marginBottom: 0 }}>
              {detail.description || t('security.detail.noDescription')}
            </Typography.Paragraph>
          </section>

          <section>
            <Typography.Title level={5}>{t('security.detail.attackScenario')}</Typography.Title>
            <Typography.Paragraph style={{ whiteSpace: 'pre-wrap', marginBottom: 0 }}>
              {detail.attackScenario || t('security.detail.noAttackScenario')}
            </Typography.Paragraph>
          </section>

          <section>
            <Typography.Title level={5}>{t('security.detail.verification')}</Typography.Title>
            {detail.verification == null && !hasScriptVersions ? (
              <Alert
                type="info"
                showIcon
                title={t('security.detail.noVerification')}
                description={t('security.detail.noVerificationHint')}
              />
            ) : detail.verification == null ? (
              <Typography.Text type="secondary">
                {t('security.detail.scripts.fixedVerificationAvailable')}
              </Typography.Text>
            ) : (
              <JsonBlock value={detail.verification} />
            )}
          </section>

          <section>
            <Typography.Title level={5}>{t('security.detail.remediation')}</Typography.Title>
            {detail.remediation == null ? (
              <Typography.Text type="secondary">{t('security.detail.noRemediation')}</Typography.Text>
            ) : (
              <JsonBlock value={detail.remediation} />
            )}
          </section>

          <FindingScripts
            findingId={detail.id}
            hasVerification={detail.verification != null}
            onVersionsChange={setHasScriptVersions}
          />

          <section>
            <Typography.Title level={5}>{t('security.detail.references')}</Typography.Title>
            <References value={detail.references} />
          </section>

          <section>
            <Typography.Title level={5}>{t('security.detail.observations')}</Typography.Title>
            {observations.length === 0 ? (
              <Typography.Text type="secondary">{t('security.detail.noObservations')}</Typography.Text>
            ) : (
              <ol style={{ margin: 0, paddingInlineStart: 20 }} data-testid="security-observations">
                {observations.map((observation) => (
                  <ObservationItem key={observation.id} observation={observation} />
                ))}
              </ol>
            )}
          </section>

          <section>
            <Typography.Title level={5}>{t('security.detail.stateEvents')}</Typography.Title>
            {stateEvents.length === 0 ? (
              <Typography.Text type="secondary">{t('security.detail.noStateEvents')}</Typography.Text>
            ) : (
              <ol style={{ margin: 0, paddingInlineStart: 20 }} data-testid="security-state-events">
                {stateEvents.map((event) => (
                  <StateEventItem key={event.id} event={event} />
                ))}
              </ol>
            )}
          </section>

          <Typography.Text type="secondary" style={mutedText}>
            {t('security.detail.footerHint')}
          </Typography.Text>
        </Space>
      )}

      <Modal
        open={disposeAction !== null}
        title={
          disposeAction
            ? `${t('security.detail.dispose.title')} · ${t(dispositionLabelKey(disposeAction))}`
            : t('security.detail.dispose.title')
        }
        okText={t('security.detail.dispose.submit')}
        cancelText={t('common.cancel')}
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
          {actionError && (
            <Alert
              type={conflict ? 'warning' : 'error'}
              showIcon
              title={actionError}
              action={
                conflict ? (
                  <Button size="small" onClick={refresh}>
                    {t('security.detail.refresh')}
                  </Button>
                ) : undefined
              }
            />
          )}
          <div>
            <label htmlFor="security-disposition-reason">
              {t('security.detail.dispose.reason')}
            </label>
            <Input.TextArea
              id="security-disposition-reason"
              aria-label={t('security.detail.dispose.reason')}
              rows={4}
              maxLength={2000}
              value={reason}
              placeholder={t('security.detail.dispose.reasonPlaceholder')}
              onChange={(event) => setReason(event.target.value)}
            />
          </div>
          {disposeAction === 'ACCEPTED' && (
            <div>
              <label htmlFor="security-disposition-accepted-until">
                {t('security.detail.dispose.acceptedUntil')}
              </label>
              <DatePicker
                id="security-disposition-accepted-until"
                showTime
                style={{ width: '100%' }}
                value={acceptedUntil}
                placeholder={t('security.detail.dispose.acceptedUntilPlaceholder')}
                onChange={(value) => setAcceptedUntil(value)}
              />
              <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                {t('security.detail.dispose.acceptedUntilHint')}
              </Typography.Text>
            </div>
          )}
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {t('security.detail.dispose.versionHint', { version: detail?.version ?? '—' })}
          </Typography.Text>
        </Space>
      </Modal>
    </Drawer>
  );
}
