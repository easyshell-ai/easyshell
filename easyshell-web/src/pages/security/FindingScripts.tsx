import { useEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Collapse,
  Descriptions,
  Input,
  Modal,
  Pagination,
  Select,
  Space,
  Spin,
  Tag,
  Tooltip,
  Typography,
} from 'antd';
import { PlusOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import {
  createSecurityScriptVersion,
  executeSecurityScriptVersion,
  fetchSecurityScriptContent,
  getSecurityScriptAttempt,
  getSecurityScriptAttempts,
  getSecurityScriptVersions,
  previewSecurityScriptVersion,
  securityRequestError,
  type SecurityScriptApplyState,
  type SecurityScriptAttempt,
  type SecurityScriptCoverage,
  type SecurityScriptExecution,
  type SecurityScriptExecutionState,
  type SecurityScriptFetchResult,
  type SecurityScriptKind,
  type SecurityScriptPreview,
  type SecurityScriptVersion,
} from '../../api/security';
import { newIdempotencyKey } from '../../utils/idempotencyKey';

const executionStateColor: Record<SecurityScriptExecutionState, string> = {
  PREPARED: 'gold',
  DISPATCHED: 'blue',
  UNKNOWN: 'orange',
  COMPLETED: 'green',
  FAILED: 'red',
};

const applyStateColor: Record<SecurityScriptApplyState, string> = {
  PENDING: 'default',
  APPLIED: 'green',
  LATE: 'orange',
  CONFLICT: 'volcano',
  REJECTED: 'red',
};

const kindColor: Record<SecurityScriptKind, string> = {
  VERIFY: 'cyan',
  REMEDIATE: 'magenta',
};

const ATTEMPT_PAGE_SIZE = 20;

interface CreateForm {
  kind: SecurityScriptKind;
  coverage: SecurityScriptCoverage;
  content: string;
  purpose: string;
  preconditions: string;
  impact: string;
  resultContract: string;
}

const emptyForm: CreateForm = {
  kind: 'VERIFY',
  coverage: 'FINDING',
  content: '',
  purpose: '',
  preconditions: '',
  impact: '',
  resultContract: '',
};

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
        maxHeight: 280,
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

function parseContract(value: string): Record<string, unknown> | undefined {
  const trimmed = value.trim();
  if (!trimmed) return undefined;
  const parsed: unknown = JSON.parse(trimmed);
  if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
    throw new Error('not an object');
  }
  return parsed as Record<string, unknown>;
}

export interface FindingScriptsProps {
  findingId: number;
  /** True when the finding carries AI verification material, even if no version is fixed. */
  hasVerification: boolean;
  /** Reports whether at least one fixed version exists, so H-1 wording can step aside. */
  onVersionsChange?: (hasVersions: boolean) => void;
}

export default function FindingScripts({
  findingId,
  hasVerification,
  onVersionsChange,
}: FindingScriptsProps) {
  const { t } = useTranslation();
  const [versions, setVersions] = useState<SecurityScriptVersion[]>([]);
  const [versionsLoading, setVersionsLoading] = useState(false);
  const [versionsError, setVersionsError] = useState<string | null>(null);
  const [versionsReload, setVersionsReload] = useState(0);

  const [attempts, setAttempts] = useState<SecurityScriptAttempt[]>([]);
  const [attemptTotal, setAttemptTotal] = useState(0);
  const [attemptPage, setAttemptPage] = useState(0);
  const [attemptsLoading, setAttemptsLoading] = useState(false);
  const [attemptsError, setAttemptsError] = useState<string | null>(null);
  const [attemptsReload, setAttemptsReload] = useState(0);
  const [attemptDetail, setAttemptDetail] = useState<SecurityScriptAttempt | null>(null);
  const [attemptDetailLoading, setAttemptDetailLoading] = useState(false);
  const [attemptDetailError, setAttemptDetailError] = useState<string | null>(null);

  const [createOpen, setCreateOpen] = useState(false);
  const [form, setForm] = useState<CreateForm>(emptyForm);
  const [fetchUrl, setFetchUrl] = useState('');
  const [fetching, setFetching] = useState(false);
  const fetchingRef = useRef(false);
  const [fetchInfo, setFetchInfo] = useState<SecurityScriptFetchResult | null>(null);
  const [fetchError, setFetchError] = useState<string | null>(null);
  const [creating, setCreating] = useState(false);
  const creatingRef = useRef(false);
  const [createError, setCreateError] = useState<string | null>(null);

  const [preview, setPreview] = useState<SecurityScriptPreview | null>(null);
  const [previewLoadingId, setPreviewLoadingId] = useState<number | null>(null);
  const [previewed, setPreviewed] = useState<{ versionId: number; sha256: string } | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);
  const [executingId, setExecutingId] = useState<number | null>(null);
  const [executionResult, setExecutionResult] = useState<SecurityScriptExecution | null>(null);
  const executingRef = useRef(false);
  const pendingKeysRef = useRef<Record<number, string>>({});

  useEffect(() => {
    let disposed = false;
    setVersionsLoading(true);
    setVersionsError(null);
    getSecurityScriptVersions(findingId)
      .then((response) => {
        if (disposed) return;
        if (response.code === 200 && response.data) {
          setVersions(response.data);
          onVersionsChange?.(response.data.length > 0);
        } else {
          setVersionsError(response.message || t('security.detail.scripts.loadFailed'));
        }
      })
      .catch((error: unknown) => {
        if (!disposed) setVersionsError(securityRequestError(error, t('security.detail.scripts.loadFailed')));
      })
      .finally(() => {
        if (!disposed) setVersionsLoading(false);
      });
    return () => {
      disposed = true;
    };
  }, [findingId, versionsReload, t, onVersionsChange]);

  useEffect(() => {
    if (!previewed) return;
    const current = versions.find((version) => version.id === previewed.versionId);
    if (!current || current.sha256 !== previewed.sha256) setPreviewed(null);
  }, [versions, previewed]);

  useEffect(() => {
    let disposed = false;
    setAttemptsLoading(true);
    setAttemptsError(null);
    getSecurityScriptAttempts(findingId, attemptPage, ATTEMPT_PAGE_SIZE)
      .then((response) => {
        if (disposed) return;
        if (response.code === 200 && response.data) {
          setAttempts(response.data.items ?? []);
          setAttemptTotal(response.data.total ?? 0);
        } else {
          setAttemptsError(response.message || t('security.detail.scripts.attemptsLoadFailed'));
        }
      })
      .catch((error: unknown) => {
        if (!disposed) {
          setAttemptsError(securityRequestError(error, t('security.detail.scripts.attemptsLoadFailed')));
        }
      })
      .finally(() => {
        if (!disposed) setAttemptsLoading(false);
      });
    return () => {
      disposed = true;
    };
  }, [findingId, attemptPage, attemptsReload, t]);

  const versionById = useMemo(
    () => new Map(versions.map((version) => [version.id, version])),
    [versions],
  );

  const openCreate = () => {
    setForm(emptyForm);
    setFetchUrl('');
    setFetchInfo(null);
    setFetchError(null);
    setCreateError(null);
    setCreateOpen(true);
  };

  const closeCreate = () => {
    if (fetching || creating) return;
    setCreateOpen(false);
    setFetchInfo(null);
    setFetchError(null);
    setCreateError(null);
  };

  const fetchMaterial = async () => {
    const url = fetchUrl.trim();
    if (!url || fetchingRef.current) return;
    fetchingRef.current = true;
    setFetching(true);
    setFetchError(null);
    try {
      const response = await fetchSecurityScriptContent(findingId, url);
      if (response.code === 200 && response.data) {
        setFetchInfo(response.data);
        setForm((previous) => ({ ...previous, content: response.data?.content ?? '' }));
      } else {
        setFetchError(response.message || t('security.detail.scripts.fetchFailed'));
      }
    } catch (error) {
      setFetchError(securityRequestError(error, t('security.detail.scripts.fetchFailed')));
    } finally {
      fetchingRef.current = false;
      setFetching(false);
    }
  };

  const submitCreate = async () => {
    if (creatingRef.current) return;
    if (!form.content.trim()) {
      setCreateError(t('security.detail.scripts.contentRequired'));
      return;
    }
    let resultContract: Record<string, unknown> | undefined;
    try {
      resultContract = parseContract(form.resultContract);
    } catch {
      setCreateError(t('security.detail.scripts.contractInvalid'));
      return;
    }
    creatingRef.current = true;
    setCreating(true);
    setCreateError(null);
    try {
      const response = await createSecurityScriptVersion(findingId, {
        kind: form.kind,
        coverage: form.coverage,
        content: form.content,
        purpose: form.purpose.trim() || undefined,
        preconditions: form.preconditions.trim() || undefined,
        impact: form.impact.trim() || undefined,
        resultContract,
      });
      if (response.code === 200 && response.data) {
        setCreateOpen(false);
        onVersionsChange?.(true);
        setVersionsReload((value) => value + 1);
      } else {
        setCreateError(response.message || t('security.detail.scripts.createFailed'));
      }
    } catch (error) {
      setCreateError(securityRequestError(error, t('security.detail.scripts.createFailed')));
    } finally {
      creatingRef.current = false;
      setCreating(false);
    }
  };

  const openPreview = async (version: SecurityScriptVersion) => {
    if (previewLoadingId != null) return;
    setPreviewLoadingId(version.id);
    setActionError(null);
    try {
      const response = await previewSecurityScriptVersion(findingId, version.id);
      if (response.code === 200 && response.data) {
        setPreview(response.data);
        setPreviewed({ versionId: response.data.versionId, sha256: response.data.sha256 });
      } else {
        setActionError(response.message || t('security.detail.scripts.previewFailed'));
      }
    } catch (error) {
      setActionError(securityRequestError(error, t('security.detail.scripts.previewFailed')));
    } finally {
      setPreviewLoadingId(null);
    }
  };

  const execute = async (version: SecurityScriptVersion) => {
    if (executingRef.current) return;
    if (
      !previewed ||
      previewed.versionId !== version.id ||
      previewed.sha256 !== version.sha256
    ) {
      setActionError(t('security.detail.scripts.previewRequired'));
      return;
    }
    executingRef.current = true;
    setExecutingId(version.id);
    setActionError(null);
    setExecutionResult(null);
    const key = pendingKeysRef.current[version.id] ?? newIdempotencyKey();
    pendingKeysRef.current[version.id] = key;
    try {
      const response = await executeSecurityScriptVersion(
        findingId,
        version.id,
        { expectedSha256: version.sha256 },
        key,
      );
      delete pendingKeysRef.current[version.id];
      if (response.code === 200 && response.data) {
        setExecutionResult(response.data);
        // One preview authorises one execution of that exact hash.
        setPreviewed(null);
        setAttemptPage(0);
        setAttemptsReload((value) => value + 1);
      } else {
        setActionError(response.message || t('security.detail.scripts.executeFailed'));
        if (response.code === 409) {
          setPreviewed(null);
          setVersionsReload((value) => value + 1);
        }
      }
    } catch (error) {
      // The request may have reached the server. Keep the key for a safe retry of the
      // same intent; never generate a new key for this attempt.
      setActionError(securityRequestError(error, t('security.detail.scripts.executeFailed')));
    } finally {
      executingRef.current = false;
      setExecutingId(null);
    }
  };

  const openAttempt = async (attempt: SecurityScriptAttempt) => {
    setAttemptDetail(attempt);
    setAttemptDetailError(null);
    setAttemptDetailLoading(true);
    try {
      const response = await getSecurityScriptAttempt(findingId, attempt.id);
      if (response.code === 200 && response.data) {
        setAttemptDetail(response.data);
      } else {
        setAttemptDetailError(response.message || t('security.detail.scripts.attemptDetailFailed'));
      }
    } catch (error) {
      setAttemptDetailError(
        securityRequestError(error, t('security.detail.scripts.attemptDetailFailed')),
      );
    } finally {
      setAttemptDetailLoading(false);
    }
  };

  const outcomeLabel = (attempt: SecurityScriptAttempt): string | null => {
    const version = versionById.get(attempt.scriptVersionId);
    if (attempt.executionState === 'FAILED') return t('security.detail.scripts.inconclusive');
    if (attempt.resultCode === 0) return t('security.detail.scripts.issuePresent');
    if (attempt.resultCode === 2) return t('security.detail.scripts.inconclusive');
    if (attempt.resultSummary?.startsWith('INCONCLUSIVE')) {
      return t('security.detail.scripts.inconclusive');
    }
    if (attempt.resultCode === 1) {
      if (attempt.applyState !== 'APPLIED') return t('security.detail.scripts.notApplied');
      if (version?.kind === 'REMEDIATE') return t('security.detail.scripts.remediateCompleted');
      if (version?.kind === 'VERIFY') return t('security.detail.scripts.verifyNotFound');
      return null;
    }
    if (attempt.executionState === 'UNKNOWN') return t('security.detail.scripts.unknown');
    if (attempt.executionState === 'COMPLETED') return t('security.detail.scripts.inconclusive');
    return null;
  };

  const previewedVersion =
    previewed == null ? null : versions.find((version) => version.id === previewed.versionId) ?? null;
  const executionAttempt = executionResult?.attempt ?? null;
  const executionState = executionAttempt?.executionState;
  const confirmation = executionResult?.confirmation ?? null;
  const executionAlertType =
    executionState === 'FAILED' || executionState === 'UNKNOWN'
      ? 'warning'
      : executionState === 'COMPLETED'
        ? 'success'
        : 'info';
  const failClosed =
    executionState === 'UNKNOWN' ||
    executionState === 'FAILED' ||
    (executionState === 'COMPLETED' && executionAttempt?.resultCode == null);
  const findingImpact =
    executionAttempt?.applyState === 'APPLIED'
      ? t('security.detail.scripts.findingUpdated')
      : executionAttempt?.applyState === 'PENDING'
        ? t('security.detail.scripts.findingPending')
        : t('security.detail.scripts.findingUnchanged');

  const stepState = (step: 1 | 2 | 3): string => {
    if (step === 1) return versions.length > 0 ? 'done' : 'active';
    if (step === 2) return preview != null || previewed != null ? 'done' : versions.length > 0 ? 'active' : 'idle';
    return executionResult != null ? 'done' : previewed != null ? 'active' : 'idle';
  };

  return (
    <section className="security-scripts" data-testid="security-scripts">
      <div className="security-section-head">
        <div>
          <span className="security-kicker">{t('security.detail.scripts.kicker')}</span>
          <Typography.Title level={5} className="security-section-title">
            {t('security.detail.scripts.title')}
          </Typography.Title>
        </div>
        <Button
          type="primary"
          ghost
          icon={<PlusOutlined />}
          aria-label={t('security.detail.scripts.newVersion')}
          onClick={openCreate}
        >
          {t('security.detail.scripts.newVersion')}
        </Button>
      </div>

      <div className="security-script-truth">
        <span className="security-kicker">{t('security.detail.scripts.readOnlyKicker')}</span>
        <Typography.Text>{t('security.detail.scripts.readOnlyNote')}</Typography.Text>
      </div>

      <ol className="security-verify-steps" aria-label={t('security.detail.scripts.flowLabel')}>
        <li data-state={stepState(1)}>
          <span className="security-step-index">01</span>
          <div>
            <strong>{t('security.detail.scripts.flowAdd')}</strong>
            <span>{t('security.detail.scripts.flowAddHint')}</span>
          </div>
        </li>
        <li data-state={stepState(2)}>
          <span className="security-step-index">02</span>
          <div>
            <strong>{t('security.detail.scripts.flowPreview')}</strong>
            <span>{t('security.detail.scripts.flowPreviewHint')}</span>
          </div>
        </li>
        <li data-state={stepState(3)}>
          <span className="security-step-index">03</span>
          <div>
            <strong>{t('security.detail.scripts.flowExecute')}</strong>
            <span>{t('security.detail.scripts.flowExecuteHint')}</span>
          </div>
        </li>
      </ol>

      {actionError && (
        <Alert
          type="error"
          showIcon
          style={{ marginBottom: 12 }}
          title={actionError}
        />
      )}

      {versionsError && (
        <Alert
          type="error"
          showIcon
          style={{ marginBottom: 12 }}
          title={t('security.detail.scripts.loadFailed')}
          description={versionsError}
          action={
            <Button size="small" onClick={() => setVersionsReload((value) => value + 1)}>
              {t('security.detail.scripts.retry')}
            </Button>
          }
        />
      )}

      {versionsLoading && (
        <div style={{ padding: 12, textAlign: 'center' }}>
          <Spin size="small" />
        </div>
      )}

      {!versionsLoading && !versionsError && versions.length === 0 && (
        <div className="security-script-empty" data-testid="security-script-empty">
          <strong>
            {hasVerification
              ? t('security.detail.scripts.noFixedVersionWithMaterial')
              : t('security.detail.scripts.noFixedVersion')}
          </strong>
          <Button size="small" icon={<PlusOutlined />} onClick={openCreate}>
            {t('security.detail.scripts.newVersion')}
          </Button>
        </div>
      )}

      {versions.length > 0 && (
        <div className="security-script-versions" data-testid="security-script-versions">
          {versions.map((version) => {
            const gateReady =
              previewed != null &&
              previewed.versionId === version.id &&
              previewed.sha256 === version.sha256;
            return (
              <article
                key={version.id}
                className="security-script-card"
                data-testid={`security-script-version-${version.id}`}
                data-active={version.active}
                data-previewed={gateReady}
              >
                <div className="security-script-card-main">
                  <Space size={4} wrap>
                    <Tag color={kindColor[version.kind]}>
                      {t(`security.detail.scripts.kind.${version.kind}`)}
                    </Tag>
                    <Typography.Text strong>v{version.version}</Typography.Text>
                    <Tag>{t(`security.detail.scripts.coverage.${version.coverage}`)}</Tag>
                    {version.active ? (
                      <Tag color="green">{t('security.detail.scripts.active')}</Tag>
                    ) : (
                      <Tag>{t('security.detail.scripts.inactive')}</Tag>
                    )}
                    <Typography.Text type="secondary">
                      {formatTime(version.createdAt, t('security.detail.never'))}
                    </Typography.Text>
                  </Space>
                  {version.purpose && (
                    <Typography.Paragraph className="security-script-purpose">
                      {version.purpose}
                    </Typography.Paragraph>
                  )}
                  <Typography.Text
                    type="secondary"
                    className="security-script-hash"
                  >
                    {t('security.detail.scripts.hash')}: {version.sha256}
                  </Typography.Text>
                  {!version.active && (
                    <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                      {t('security.detail.scripts.inactiveHint')}
                    </Typography.Text>
                  )}
                </div>
                <div className="security-script-actions">
                  <Button
                    size="small"
                    loading={previewLoadingId === version.id}
                    onClick={() => void openPreview(version)}
                  >
                    {t('security.detail.scripts.preview')}
                  </Button>
                  {version.active && (
                    <Tooltip
                      title={
                        gateReady
                          ? undefined
                          : t('security.detail.scripts.previewRequired')
                      }
                    >
                      <span>
                        <Button
                          size="small"
                          type="primary"
                          disabled={!gateReady || executingId != null}
                          loading={executingId === version.id}
                          onClick={() => void execute(version)}
                        >
                          {version.kind === 'VERIFY'
                            ? t('security.detail.scripts.runVerification')
                            : t('security.detail.scripts.runRemediation')}
                        </Button>
                      </span>
                    </Tooltip>
                  )}
                </div>
                {gateReady && (
                  <div className="security-script-gate">
                    {t('security.detail.scripts.previewedHint', { version: version.version })}
                  </div>
                )}
              </article>
            );
          })}
        </div>
      )}

      {previewedVersion && (
        <Typography.Text type="secondary" className="security-script-previewed">
          {t('security.detail.scripts.previewedHint', { version: previewedVersion.version })}
        </Typography.Text>
      )}

      {executionResult && executionAttempt && (
        <section
          className="security-execution"
          data-testid="security-script-execution"
          data-state={executionAttempt.executionState}
        >
          <div className="security-execution-head">
            <span className="security-kicker">{t('security.detail.scripts.resultKicker')}</span>
            <Tag color={executionStateColor[executionAttempt.executionState]}>
              {t(`security.detail.scripts.executionState.${executionAttempt.executionState}`)}
            </Tag>
          </div>
          <Alert
            type={executionAlertType}
            showIcon
            title={
              confirmation
                ? t('security.detail.scripts.confirmationRequired')
                : t(`security.detail.scripts.executionState.${executionAttempt.executionState}`)
            }
            description={
              <Space orientation="vertical" size={2}>
                {confirmation ? (
                  <Typography.Text>
                    {t('security.detail.scripts.confirmationStatus', {
                      id: confirmation.id,
                      status: confirmation.status,
                      expires: formatTime(confirmation.expiresAt, t('security.detail.never')),
                    })}
                  </Typography.Text>
                ) : null}
                <Typography.Text>
                  {executionAttempt.resultSummary ||
                    t('security.detail.scripts.waitingForResult')}
                </Typography.Text>
                <Typography.Text type="secondary">
                  {t('security.detail.scripts.references', {
                    task: executionAttempt.taskId ?? '—',
                    job: executionAttempt.jobId ?? '—',
                  })}
                </Typography.Text>
                {confirmation ? (
                  <Typography.Text type="secondary">
                    {t('security.detail.scripts.confirmationHint')}
                  </Typography.Text>
                ) : null}
              </Space>
            }
          />
          <div className="security-result-grid">
            <div>
              <span>{t('security.detail.scripts.resultCode')}</span>
              <strong>
                {executionAttempt.resultCode == null
                  ? '—'
                  : executionAttempt.resultCode}
              </strong>
            </div>
            <div>
              <span>{t('security.detail.scripts.applyStateLabel')}</span>
              <Tag color={applyStateColor[executionAttempt.applyState]}>
                {t(`security.detail.scripts.applyState.${executionAttempt.applyState}`)}
              </Tag>
            </div>
            <div className="security-result-impact">
              <span>{t('security.detail.scripts.findingImpact')}</span>
              <strong>{findingImpact}</strong>
            </div>
          </div>
          {failClosed && (
            <Alert
              type="warning"
              showIcon
              title={t('security.detail.scripts.failClosed')}
              description={t('security.detail.scripts.failClosedHint')}
            />
          )}
        </section>
      )}

      <div className="security-attempts">
        <div className="security-section-head">
          <div>
            <span className="security-kicker">{t('security.detail.scripts.attemptsKicker')}</span>
            <Typography.Title level={5} className="security-section-title">
              {t('security.detail.scripts.attempts')}
            </Typography.Title>
          </div>
          <Button
            size="small"
            onClick={() => setAttemptsReload((value) => value + 1)}
            loading={attemptsLoading}
          >
            {t('security.detail.scripts.refreshAttempts')}
          </Button>
        </div>
        <Typography.Paragraph type="secondary" className="security-attempts-hint">
          {t('security.detail.scripts.attemptsHint')}
        </Typography.Paragraph>

        {attemptsError && (
          <Alert
            type="error"
            showIcon
            style={{ marginBottom: 12 }}
            title={t('security.detail.scripts.attemptsLoadFailed')}
            description={attemptsError}
          />
        )}

        {!attemptsError && attempts.length === 0 && !attemptsLoading && (
          <Typography.Text type="secondary">
            {t('security.detail.scripts.noAttempts')}
          </Typography.Text>
        )}

        {attempts.length > 0 && (
          <div className="security-attempt-list" data-testid="security-script-attempts">
            {attempts.map((attempt) => {
              const version = versionById.get(attempt.scriptVersionId);
              const outcome = outcomeLabel(attempt);
              return (
                <article
                  key={attempt.id}
                  className="security-attempt"
                  data-testid={`security-script-attempt-${attempt.id}`}
                >
                  <div className="security-attempt-node" data-state={attempt.executionState} />
                  <div className="security-attempt-body">
                    <Space size={4} wrap>
                      <Tag color="cyan">{t('security.detail.scripts.source')}</Tag>
                      <Tag color={executionStateColor[attempt.executionState]}>
                        {t(`security.detail.scripts.executionState.${attempt.executionState}`)}
                      </Tag>
                      <Tag color={applyStateColor[attempt.applyState]}>
                        {t(`security.detail.scripts.applyState.${attempt.applyState}`)}
                      </Tag>
                      {version && (
                        <Tag color={kindColor[version.kind]}>
                          {t(`security.detail.scripts.kind.${version.kind}`)} v{version.version}
                        </Tag>
                      )}
                      <Typography.Text type="secondary">
                        {formatTime(attempt.createdAt, t('security.detail.never'))}
                      </Typography.Text>
                    </Space>
                    <Typography.Paragraph className="security-attempt-summary">
                      {attempt.resultSummary || t('security.detail.scripts.noSummary')}
                    </Typography.Paragraph>
                    <Space size={8} wrap className="security-attempt-meta">
                      <span>
                        {t('security.detail.scripts.resultCode')}: {attempt.resultCode ?? '—'}
                      </span>
                      <span>
                        {t('security.detail.scripts.references', {
                          task: attempt.taskId ?? '—',
                          job: attempt.jobId ?? '—',
                        })}
                      </span>
                      {outcome && <Tag>{outcome}</Tag>}
                      <Button size="small" type="link" onClick={() => void openAttempt(attempt)}>
                        {t('security.detail.scripts.attemptDetail')}
                      </Button>
                    </Space>
                  </div>
                </article>
              );
            })}
            {attemptTotal > ATTEMPT_PAGE_SIZE && (
              <Pagination
                size="small"
                style={{ marginTop: 12 }}
                current={attemptPage + 1}
                pageSize={ATTEMPT_PAGE_SIZE}
                total={attemptTotal}
                showSizeChanger={false}
                onChange={(page) => setAttemptPage(page - 1)}
              />
            )}
          </div>
        )}
      </div>

      <Modal
        open={createOpen}
        title={t('security.detail.scripts.createTitle')}
        okText={t('security.detail.scripts.createSubmit')}
        cancelText={t('common.cancel')}
        confirmLoading={creating}
        okButtonProps={{ disabled: !form.content.trim() || creating }}
        onOk={() => void submitCreate()}
        onCancel={closeCreate}
        width={760}
        destroyOnHidden
      >
        <div className="security-script-form" data-testid="security-script-create">
          {createError && <Alert type="error" showIcon title={createError} />}
          <div className="security-script-form-intro">
            <span className="security-kicker">{t('security.detail.scripts.createKicker')}</span>
            <Typography.Text>{t('security.detail.scripts.createLead')}</Typography.Text>
          </div>
          <Space wrap align="start">
            <label className="security-field">
              <span>{t('security.detail.scripts.kindLabel')}</span>
              <Select<SecurityScriptKind>
                aria-label={t('security.detail.scripts.kindLabel')}
                style={{ width: 200 }}
                value={form.kind}
                onChange={(value) => setForm((previous) => ({ ...previous, kind: value }))}
                options={[
                  { value: 'VERIFY', label: t('security.detail.scripts.kind.VERIFY') },
                  { value: 'REMEDIATE', label: t('security.detail.scripts.kind.REMEDIATE') },
                ]}
              />
            </label>
            <label className="security-field" style={{ flex: '1 1 320px' }}>
              <span>{t('security.detail.scripts.purpose')}</span>
              <Input
                id="security-script-purpose"
                aria-label={t('security.detail.scripts.purpose')}
                maxLength={2000}
                value={form.purpose}
                placeholder={t('security.detail.scripts.purposePlaceholder')}
                onChange={(event) => setForm((previous) => ({ ...previous, purpose: event.target.value }))}
              />
            </label>
          </Space>

          <div className="security-field">
            <label htmlFor="security-script-source-url">
              {t('security.detail.scripts.sourceUrl')}
            </label>
            <Space.Compact style={{ width: '100%' }}>
              <Input
                id="security-script-source-url"
                aria-label={t('security.detail.scripts.sourceUrl')}
                value={fetchUrl}
                placeholder={t('security.detail.scripts.sourceUrlPlaceholder')}
                onChange={(event) => setFetchUrl(event.target.value)}
              />
              <Button loading={fetching} disabled={!fetchUrl.trim() || fetching} onClick={() => void fetchMaterial()}>
                {t('security.detail.scripts.fetch')}
              </Button>
            </Space.Compact>
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              {t('security.detail.scripts.fetchHint')}
            </Typography.Text>
          </div>

          {fetchError && <Alert type="error" showIcon title={fetchError} />}
          {fetchInfo && (
            <Alert
              data-testid="security-script-fetch-info"
              type={fetchInfo.truncated ? 'warning' : 'info'}
              showIcon
              title={t('security.detail.scripts.fetchedFrom', { url: fetchInfo.sourceUrl })}
              description={
                fetchInfo.truncated
                  ? t('security.detail.scripts.fetchedTruncated')
                  : t('security.detail.scripts.fetched')
              }
            />
          )}

          <div className="security-field">
            <label htmlFor="security-script-content">
              {t('security.detail.scripts.content')}
            </label>
            <Input.TextArea
              id="security-script-content"
              aria-label={t('security.detail.scripts.content')}
              rows={10}
              value={form.content}
              placeholder={t('security.detail.scripts.contentPlaceholder')}
              onChange={(event) => setForm((previous) => ({ ...previous, content: event.target.value }))}
            />
          </div>

          <Collapse
            ghost
            className="security-script-advanced"
            items={[
              {
                key: 'advanced',
                label: (
                  <span>
                    {t('security.detail.scripts.advanced')}
                    <Typography.Text type="secondary">
                      {' '}
                      · {t('security.detail.scripts.advancedHint')}
                    </Typography.Text>
                  </span>
                ),
                children: (
                  <Space orientation="vertical" size="middle" style={{ width: '100%' }}>
                    <label className="security-field">
                      <span>{t('security.detail.scripts.coverageLabel')}</span>
                      <Select<SecurityScriptCoverage>
                        aria-label={t('security.detail.scripts.coverageLabel')}
                        style={{ width: 260 }}
                        value={form.coverage}
                        onChange={(value) => setForm((previous) => ({ ...previous, coverage: value }))}
                        options={[
                          { value: 'FINDING', label: t('security.detail.scripts.coverage.FINDING') },
                          { value: 'SYMPTOM', label: t('security.detail.scripts.coverage.SYMPTOM') },
                        ]}
                      />
                    </label>
                    <div className="security-field">
                      <label htmlFor="security-script-preconditions">
                        {t('security.detail.scripts.preconditions')}
                      </label>
                      <Input.TextArea
                        id="security-script-preconditions"
                        aria-label={t('security.detail.scripts.preconditions')}
                        rows={2}
                        maxLength={16000}
                        value={form.preconditions}
                        onChange={(event) =>
                          setForm((previous) => ({ ...previous, preconditions: event.target.value }))
                        }
                      />
                    </div>
                    <div className="security-field">
                      <label htmlFor="security-script-impact">
                        {t('security.detail.scripts.impact')}
                      </label>
                      <Input.TextArea
                        id="security-script-impact"
                        aria-label={t('security.detail.scripts.impact')}
                        rows={2}
                        maxLength={16000}
                        value={form.impact}
                        onChange={(event) => setForm((previous) => ({ ...previous, impact: event.target.value }))}
                      />
                    </div>
                    <div className="security-field">
                      <label htmlFor="security-script-contract">
                        {t('security.detail.scripts.resultContract')}
                      </label>
                      <Input.TextArea
                        id="security-script-contract"
                        aria-label={t('security.detail.scripts.resultContract')}
                        rows={4}
                        value={form.resultContract}
                        placeholder={t('security.detail.scripts.resultContractPlaceholder')}
                        onChange={(event) =>
                          setForm((previous) => ({ ...previous, resultContract: event.target.value }))
                        }
                      />
                      <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                        {t('security.detail.scripts.resultContractHint')}
                      </Typography.Text>
                    </div>
                  </Space>
                ),
              },
            ]}
          />
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {t('security.detail.scripts.serverHashHint')}
          </Typography.Text>
        </div>
      </Modal>

      <Modal
        open={preview != null}
        title={
          preview
            ? `${t('security.detail.scripts.previewTitle')} · ${t(
                `security.detail.scripts.kind.${preview.kind}`,
              )} v${preview.version}`
            : t('security.detail.scripts.previewTitle')
        }
        footer={
          <Space>
            <Button onClick={() => setPreview(null)}>{t('common.close')}</Button>
            <Button type="primary" onClick={() => setPreview(null)}>
              {t('security.detail.scripts.previewConfirm')}
            </Button>
          </Space>
        }
        onCancel={() => setPreview(null)}
        width={760}
        destroyOnHidden
      >
        {preview && (
          <div className="security-preview">
            <div className="security-preview-head">
              <Space size={4} wrap>
                <Tag color={kindColor[preview.kind]}>
                  {t(`security.detail.scripts.kind.${preview.kind}`)}
                </Tag>
                <Tag>{t(`security.detail.scripts.coverage.${preview.coverage}`)}</Tag>
                {preview.active && <Tag color="green">{t('security.detail.scripts.active')}</Tag>}
              </Space>
              <Typography.Text type="secondary">
                {t('security.detail.scripts.previewConfirmHint')}
              </Typography.Text>
            </div>
            <div className="security-preview-hash">
              <span>{t('security.detail.scripts.hash')}</span>
              <Typography.Text code copyable={{ text: preview.sha256 }}>
                {preview.sha256}
              </Typography.Text>
            </div>
            <Descriptions size="small" column={1} bordered>
              <Descriptions.Item label={t('security.detail.scripts.purpose')}>
                {preview.purpose || '—'}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.detail.scripts.preconditions')}>
                {preview.preconditions || '—'}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.detail.scripts.impact')}>
                {preview.impact || '—'}
              </Descriptions.Item>
            </Descriptions>
            <div>
              <Typography.Title level={5}>
                {t('security.detail.scripts.maskedContent')}
              </Typography.Title>
              <pre className="security-code" data-testid="security-script-preview">
                {preview.content}
              </pre>
            </div>
            <div>
              <Typography.Title level={5}>
                {t('security.detail.scripts.resultContract')}
              </Typography.Title>
              {preview.resultContract == null ? (
                <Typography.Text type="secondary">
                  {t('security.detail.scripts.resultContractDefault')}
                </Typography.Text>
              ) : (
                <JsonBlock value={preview.resultContract} />
              )}
            </div>
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              {t('security.detail.scripts.previewHint')}
            </Typography.Text>
          </div>
        )}
      </Modal>

      <Modal
        open={attemptDetail != null}
        title={t('security.detail.scripts.attemptDetailTitle')}
        footer={
          <Button onClick={() => setAttemptDetail(null)}>{t('common.close')}</Button>
        }
        onCancel={() => setAttemptDetail(null)}
        width={640}
        destroyOnHidden
      >
        {attemptDetail && (
          <Space orientation="vertical" size="middle" style={{ width: '100%' }}>
            {attemptDetailError && <Alert type="error" showIcon title={attemptDetailError} />}
            {attemptDetailLoading && <Spin size="small" />}
            <Descriptions size="small" column={1} bordered>
              <Descriptions.Item label={t('security.detail.scripts.attemptId')}>
                #{attemptDetail.id}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.detail.scripts.source')}>
                <Tag color="cyan">{t('security.detail.scripts.source')}</Tag>
              </Descriptions.Item>
              <Descriptions.Item label={t('security.detail.scripts.executionStateLabel')}>
                <Tag color={executionStateColor[attemptDetail.executionState]}>
                  {t(`security.detail.scripts.executionState.${attemptDetail.executionState}`)}
                </Tag>
              </Descriptions.Item>
              <Descriptions.Item label={t('security.detail.scripts.applyStateLabel')}>
                <Tag color={applyStateColor[attemptDetail.applyState]}>
                  {t(`security.detail.scripts.applyState.${attemptDetail.applyState}`)}
                </Tag>
              </Descriptions.Item>
              <Descriptions.Item label={t('security.detail.scripts.version')}>
                {(() => {
                  const version = versionById.get(attemptDetail.scriptVersionId);
                  return version
                    ? `${t(`security.detail.scripts.kind.${version.kind}`)} v${version.version} (#${version.id})`
                    : `#${attemptDetail.scriptVersionId}`;
                })()}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.detail.scripts.hash')}>
                <Typography.Text style={{ wordBreak: 'break-all' }}>
                  {attemptDetail.scriptSha256}
                </Typography.Text>
              </Descriptions.Item>
              <Descriptions.Item label={t('security.detail.scripts.resultCode')}>
                {attemptDetail.resultCode ?? '—'}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.detail.scripts.resultSummary')}>
                {attemptDetail.resultSummary || t('security.detail.scripts.noSummary')}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.detail.scripts.task')}>
                {attemptDetail.taskId ?? '—'}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.detail.scripts.job')}>
                {attemptDetail.jobId ?? '—'}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.detail.scripts.confirmation')}>
                {attemptDetail.confirmationId ?? '—'}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.detail.scripts.findingRevision')}>
                {attemptDetail.findingRevision ?? '—'}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.detail.scripts.createdAt')}>
                {formatTime(attemptDetail.createdAt, t('security.detail.never'))}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.detail.scripts.receivedAt')}>
                {formatTime(attemptDetail.receivedAt, t('security.detail.never'))}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.detail.scripts.appliedAt')}>
                {formatTime(attemptDetail.appliedAt, t('security.detail.never'))}
              </Descriptions.Item>
            </Descriptions>
          </Space>
        )}
      </Modal>
    </section>
  );
}
