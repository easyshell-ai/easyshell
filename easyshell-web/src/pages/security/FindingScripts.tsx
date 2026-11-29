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
  Typography,
} from 'antd';
import {
  CheckCircleOutlined,
  CloseCircleOutlined,
  CodeOutlined,
  ExportOutlined,
} from '@ant-design/icons';
import { Link, useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import request from '../../api/request';
import { approveExecution, createChatSession, rejectExecution } from '../../api/ai';
import type { ApiResponse } from '../../types';
import {
  createSecurityScriptVersion,
  executeSecurityScriptVersion,
  fetchSecurityScriptContent,
  getSecurityScriptAttempt,
  getSecurityScriptAttempts,
  getSecurityScriptVersions,
  previewSecurityScriptVersion,
  securityRequestError,
  type SecurityFindingDetail,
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
import { stageManualTerminalDraft } from '../../utils/manualTerminalDraft';
import { securityScanChatPath } from './securityNavigation';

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

const ATTEMPT_PAGE_SIZE = 20;

/**
 * The Agent only trusts one stdout line beginning with H2_RESULT followed by a
 * strict JSON object. Plain JSON, files, and EASYSHELL_RESULT_PATH are ignored.
 */
const VERIFY_RESULT_PROTOCOL = [
  '',
  'Result protocol (required): print exactly one stdout line shaped like:',
  'H2_RESULT {"schemaVersion":1,"resultCode":0,"result":"ISSUE_PRESENT","summary":"...","evidence":{}}',
  'Use resultCode/result pairs 0=ISSUE_PRESENT, 1=ISSUE_NOT_FOUND, 2=INCONCLUSIVE.',
  'The line must start with H2_RESULT, include all five keys (evidence must be a JSON object), and be printed last. Do not write the result to a file or rely on EASYSHELL_RESULT_PATH.',
].join('\n');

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

interface ExtractedMaterial {
  script: string | null;
  coverage: SecurityScriptCoverage;
  purpose: string | null;
  preconditions: string | null;
  impact: string | null;
  notes: string | null;
}

interface AiGenState {
  phase: 'IDLE' | 'SUBMITTING' | 'RUNNING' | 'WAITING' | 'COMPLETED' | 'FAILED' | 'UNKNOWN';
  sessionId: string | null;
  runId: string | null;
  idempotencyKey: string | null;
  error: string | null;
}

const initialAiGen: AiGenState = {
  phase: 'IDLE',
  sessionId: null,
  runId: null,
  idempotencyKey: null,
  error: null,
};

interface SubmissionPayload {
  status: 'ASSOCIATED' | 'UNKNOWN';
  runId: string | null;
  sessionId: string | null;
  run?: {
    runId: string;
    sessionId: string;
    status: string;
    finished: boolean;
  } | null;
}

interface RunSnapshotPayload {
  runId: string;
  sessionId: string;
  status: string;
  finished: boolean;
}

interface TechnicalScriptState {
  versionId: number | null;
  loading: boolean;
  content: string | null;
  error: string | null;
}

function extractMaterial(raw: unknown): ExtractedMaterial | null {
  if (raw == null) return null;
  if (typeof raw === 'string') {
    const trimmed = raw.trim();
    return trimmed
      ? {
          script: null,
          coverage: 'FINDING',
          purpose: null,
          preconditions: null,
          impact: null,
          notes: trimmed,
        }
      : null;
  }
  if (typeof raw !== 'object' || Array.isArray(raw)) return null;
  const obj = raw as Record<string, unknown>;
  const scriptCandidate =
    typeof obj.content === 'string' && obj.content.trim()
      ? obj.content.trim()
      : typeof obj.script === 'string' && obj.script.trim()
        ? obj.script.trim()
        : null;
  const coverage: SecurityScriptCoverage =
    typeof obj.coverage === 'string' && obj.coverage.trim().toUpperCase() === 'SYMPTOM'
      ? 'SYMPTOM'
      : 'FINDING';
  const purpose =
    typeof obj.purpose === 'string' && obj.purpose.trim()
      ? obj.purpose.trim()
      : typeof obj.action === 'string' && obj.action.trim()
        ? obj.action.trim()
        : null;
  const preconditions =
    typeof obj.preconditions === 'string' && obj.preconditions.trim()
      ? obj.preconditions.trim()
      : null;
  const impact =
    typeof obj.impact === 'string' && obj.impact.trim() ? obj.impact.trim() : null;
  const notes =
    typeof obj.summary === 'string' && obj.summary.trim()
      ? obj.summary.trim()
      : typeof obj.description === 'string' && obj.description.trim()
        ? obj.description.trim()
        : purpose;
  return { script: scriptCandidate, coverage, purpose, preconditions, impact, notes };
}

function formatTime(value: string | null, fallback: string): string {
  return value ? dayjs(value).format('YYYY-MM-DD HH:mm:ss') : fallback;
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
  finding?: SecurityFindingDetail | null;
  hasVerification: boolean;
  onVersionsChange?: (hasVersions: boolean) => void;
  onAddToChat?: (draftText: string) => void;
  onFindingShouldRefresh?: () => void;
}

export default function FindingScripts({
  findingId,
  finding,
  onVersionsChange,
  onAddToChat,
  onFindingShouldRefresh,
}: FindingScriptsProps) {
  const { t } = useTranslation();
  const navigate = useNavigate();

  const [versions, setVersions] = useState<SecurityScriptVersion[]>([]);
  const [versionsLoading, setVersionsLoading] = useState(false);
  const [versionsError, setVersionsError] = useState<string | null>(null);
  const [versionsReload, setVersionsReload] = useState(0);

  const [attempts, setAttempts] = useState<SecurityScriptAttempt[]>([]);
  const [latestAttempts, setLatestAttempts] = useState<SecurityScriptAttempt[]>([]);
  const [attemptTotal, setAttemptTotal] = useState(0);
  const [attemptPage, setAttemptPage] = useState(0);
  const [attemptsLoading, setAttemptsLoading] = useState(false);
  const [attemptsError, setAttemptsError] = useState<string | null>(null);
  const [attemptsReload, setAttemptsReload] = useState(0);
  const [attemptDetail, setAttemptDetail] = useState<SecurityScriptAttempt | null>(null);
  const [attemptDetailLoading, setAttemptDetailLoading] = useState(false);
  const [attemptDetailError, setAttemptDetailError] = useState<string | null>(null);

  const [form, setForm] = useState<CreateForm>(emptyForm);
  const [fetchUrl, setFetchUrl] = useState('');
  const [fetching, setFetching] = useState(false);
  const fetchingRef = useRef(false);
  const [fetchInfo, setFetchInfo] = useState<SecurityScriptFetchResult | null>(null);
  const [fetchError, setFetchError] = useState<string | null>(null);
  const [creating, setCreating] = useState(false);
  const creatingRef = useRef(false);
  const [createError, setCreateError] = useState<string | null>(null);
  const [createSavedNotice, setCreateSavedNotice] = useState(false);

  const [pinningKind, setPinningKind] = useState<SecurityScriptKind | null>(null);

  const [preview, setPreview] = useState<SecurityScriptPreview | null>(null);
  const [previewLoadingId, setPreviewLoadingId] = useState<number | null>(null);
  const [previewed, setPreviewed] = useState<{ versionId: number; sha256: string } | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);
  const [executingId, setExecutingId] = useState<number | null>(null);
  const [executionResult, setExecutionResult] = useState<SecurityScriptExecution | null>(null);
  const [confirmationDecision, setConfirmationDecision] = useState<'approved' | 'rejected' | null>(null);
  const [decidingConfirmation, setDecidingConfirmation] = useState(false);
  const [decidingAttemptId, setDecidingAttemptId] = useState<number | null>(null);
  const [attemptDecisions, setAttemptDecisions] = useState<Record<number, 'approved' | 'rejected'>>({});
  const [manualTerminalLoadingId, setManualTerminalLoadingId] = useState<number | null>(null);
  const [technicalByKind, setTechnicalByKind] = useState<Record<SecurityScriptKind, TechnicalScriptState>>({
    VERIFY: { versionId: null, loading: false, content: null, error: null },
    REMEDIATE: { versionId: null, loading: false, content: null, error: null },
  });
  const executingRef = useRef(false);
  const pendingKeysRef = useRef<Record<number, string>>({});

  const [aiGenByKind, setAiGenByKind] = useState<Record<SecurityScriptKind, AiGenState>>({
    VERIFY: initialAiGen,
    REMEDIATE: initialAiGen,
  });

  const historicalBlocked = finding?.generationCurrent === false;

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
          setVersionsError(response.message || t('security.findingUx.scripts.loadFailed'));
        }
      })
      .catch((error: unknown) => {
        if (!disposed) {
          setVersionsError(
            securityRequestError(error, t('security.findingUx.scripts.loadFailed')),
          );
        }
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
    if (!current || current.sha256 !== previewed.sha256) {
      setPreviewed(null);
      setPreview(null);
    }
  }, [versions, previewed]);

  useEffect(() => {
    let disposed = false;
    setAttemptsLoading(true);
    setAttemptsError(null);
    getSecurityScriptAttempts(findingId, attemptPage, ATTEMPT_PAGE_SIZE)
      .then((response) => {
        if (disposed) return;
        if (response.code === 200 && response.data) {
          const items = response.data.items ?? [];
          setAttempts(items);
          if (attemptPage === 0) setLatestAttempts(items);
          setAttemptTotal(response.data.total ?? 0);
        } else {
          setAttemptsError(response.message || t('security.findingUx.scripts.attempts.loadFailed'));
        }
      })
      .catch((error: unknown) => {
        if (!disposed) {
          setAttemptsError(
            securityRequestError(error, t('security.findingUx.scripts.attempts.loadFailed')),
          );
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

  const activeVerify = useMemo(
    () => versions.find((v) => v.kind === 'VERIFY' && v.active) ?? null,
    [versions],
  );
  const activeRemediate = useMemo(
    () => versions.find((v) => v.kind === 'REMEDIATE' && v.active) ?? null,
    [versions],
  );
  const inactiveCount = useMemo(
    () => versions.filter((v) => !v.active).length,
    [versions],
  );

  const latestAttemptForKind = (kind: SecurityScriptKind): SecurityScriptAttempt | null => {
    for (const attempt of latestAttempts) {
      const ver = versionById.get(attempt.scriptVersionId);
      if (ver?.kind === kind) return attempt;
    }
    return null;
  };

  // Poll any active AI script-generation run
  useEffect(() => {
    const runningEntries = (['VERIFY', 'REMEDIATE'] as SecurityScriptKind[]).filter(
      (k) =>
        (aiGenByKind[k].phase === 'RUNNING' || aiGenByKind[k].phase === 'WAITING') &&
        aiGenByKind[k].runId,
    );
    if (runningEntries.length === 0) return undefined;

    const timer = window.setInterval(() => {
      if (document.visibilityState === 'hidden') return;
      for (const kind of runningEntries) {
        const runId = aiGenByKind[kind].runId;
        if (!runId) continue;
        request
          .get<never, ApiResponse<RunSnapshotPayload>>(
            `/v1/ai/chat/runs/${encodeURIComponent(runId)}`,
          )
          .then((res) => {
            if (res.code !== 200 || !res.data) return;
            const snap = res.data;
            if (snap.status === 'WAITING_INPUT') {
              setAiGenByKind((prev) => ({
                ...prev,
                [kind]: { ...prev[kind], phase: 'WAITING' },
              }));
            } else if (snap.finished) {
              const ok = snap.status === 'COMPLETED';
              setAiGenByKind((prev) => ({
                ...prev,
                [kind]: {
                  ...prev[kind],
                  phase: ok ? 'COMPLETED' : 'FAILED',
                  error: ok ? null : snap.status,
                },
              }));
              setVersionsReload((v) => v + 1);
            }
          })
          .catch(() => {});
      }
    }, 3000);

    return () => window.clearInterval(timer);
  }, [aiGenByKind]);

  const pinExtractedMaterial = async (kind: SecurityScriptKind, mat: ExtractedMaterial) => {
    if (!mat.script || pinningKind != null) return;
    setPinningKind(kind);
    setActionError(null);
    try {
      const res = await createSecurityScriptVersion(findingId, {
        kind,
        coverage: mat.coverage,
        content: mat.script,
        purpose: mat.purpose ?? undefined,
        preconditions: mat.preconditions ?? undefined,
        impact: mat.impact ?? undefined,
      });
      if (res.code === 200 && res.data) {
        setVersionsReload((v) => v + 1);
        onVersionsChange?.(true);
      } else {
        setActionError(res.message || t('security.findingUx.scripts.manual.createFailed'));
      }
    } catch (err) {
      setActionError(
        securityRequestError(err, t('security.findingUx.scripts.manual.createFailed')),
      );
    } finally {
      setPinningKind(null);
    }
  };

  const submitAiGenerate = async (kind: SecurityScriptKind) => {
    if (!finding) return;
    const current = aiGenByKind[kind];
    if (current.phase === 'SUBMITTING' || current.phase === 'RUNNING') return;

    const idempotencyKey = newIdempotencyKey();
    setAiGenByKind((prev) => ({
      ...prev,
      [kind]: {
        phase: 'SUBMITTING',
        sessionId: null,
        runId: null,
        idempotencyKey,
        error: null,
      },
    }));

    try {
      const sessionRes = await createChatSession({
        title: t('security.findingUx.scripts.sessionTitle', { id: finding.id }),
      });
      const sessionId = sessionRes.code === 200 ? sessionRes.data?.id ?? null : null;
      if (!sessionId) {
        setAiGenByKind((prev) => ({
          ...prev,
          [kind]: {
            ...prev[kind],
            phase: 'FAILED',
            error: sessionRes.message || t('security.findingUx.scripts.sessionCreateFailed'),
          },
        }));
        return;
      }

      const hostExtra = [finding.hostname, finding.hostIp].filter(Boolean).join(' / ');
      const promptKey =
        kind === 'VERIFY'
          ? 'security.findingUx.scripts.aiGen.promptVerify'
          : 'security.findingUx.scripts.aiGen.promptRemediate';
      const prompt = t(promptKey, {
        id: finding.id,
        title: finding.title,
        agentId: finding.agentId,
        hostExtra: hostExtra ? ` (${hostExtra})` : '',
      }) + (kind === 'VERIFY' ? VERIFY_RESULT_PROTOCOL : '');

      const submitRes = await request.post<never, ApiResponse<SubmissionPayload>>(
        '/v1/ai/chat/runs',
        {
          sessionId,
          message: prompt,
          targetAgentIds: [finding.agentId],
          executionMode: 'BUILD',
          enableTools: true,
        },
        { headers: { 'Idempotency-Key': idempotencyKey } },
      );

      if (submitRes.code === 200 && submitRes.data) {
        if (submitRes.data.status === 'ASSOCIATED' && submitRes.data.runId) {
          const finished = submitRes.data.run?.finished;
          setAiGenByKind((prev) => ({
            ...prev,
            [kind]: {
              phase: finished ? 'COMPLETED' : 'RUNNING',
              sessionId,
              runId: submitRes.data!.runId,
              idempotencyKey,
              error: null,
            },
          }));
          if (finished) setVersionsReload((v) => v + 1);
          return;
        }
        setAiGenByKind((prev) => ({
          ...prev,
          [kind]: {
            phase: 'UNKNOWN',
            sessionId,
            runId: null,
            idempotencyKey,
            error: null,
          },
        }));
        return;
      }

      setAiGenByKind((prev) => ({
        ...prev,
        [kind]: {
          phase: 'FAILED',
          sessionId,
          runId: null,
          idempotencyKey,
          error: submitRes.message || t('security.findingUx.scripts.aiGen.failedTitle'),
        },
      }));
    } catch {
      // Network interruption after claim: treat as UNKNOWN, never auto-resend.
      setAiGenByKind((prev) => ({
        ...prev,
        [kind]: {
          ...prev[kind],
          phase: 'UNKNOWN',
        },
      }));
    }
  };

  const reQuerySubmission = async (kind: SecurityScriptKind) => {
    const key = aiGenByKind[kind].idempotencyKey;
    if (!key) return;
    try {
      const res = await request.get<never, ApiResponse<SubmissionPayload>>(
        '/v1/ai/chat/runs/submission',
        { headers: { 'Idempotency-Key': key } },
      );
      if (res.code === 200 && res.data?.status === 'ASSOCIATED' && res.data.runId) {
        setAiGenByKind((prev) => ({
          ...prev,
          [kind]: {
            ...prev[kind],
            phase: res.data?.run?.finished ? 'COMPLETED' : 'RUNNING',
            runId: res.data!.runId,
            sessionId: res.data!.sessionId ?? prev[kind].sessionId,
          },
        }));
        setVersionsReload((v) => v + 1);
      }
    } catch {
      // Remain UNKNOWN without resending.
    }
  };

  const openPreviewAndGate = async (version: SecurityScriptVersion) => {
    if (previewLoadingId != null) return;
    setPreviewLoadingId(version.id);
    setActionError(null);
    try {
      const response = await previewSecurityScriptVersion(findingId, version.id);
      if (response.code === 200 && response.data) {
        setPreview(response.data);
        setPreviewed({ versionId: response.data.versionId, sha256: response.data.sha256 });
      } else {
        setActionError(response.message || t('security.findingUx.scripts.preview.failed'));
      }
    } catch (error) {
      setActionError(
        securityRequestError(error, t('security.findingUx.scripts.preview.failed')),
      );
    } finally {
      setPreviewLoadingId(null);
    }
  };

  const execute = async (version: SecurityScriptVersion) => {
    if (executingRef.current || historicalBlocked) return;
    if (
      !previewed ||
      previewed.versionId !== version.id ||
      previewed.sha256 !== version.sha256
    ) {
      await openPreviewAndGate(version);
      return;
    }
    executingRef.current = true;
    setExecutingId(version.id);
    setActionError(null);
    setExecutionResult(null);
    setConfirmationDecision(null);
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
        setPreview(null);
        setPreviewed(null);
        setAttemptPage(0);
        setAttemptsReload((value) => value + 1);
        if (response.data.attempt.applyState === 'APPLIED') {
          onFindingShouldRefresh?.();
        }
      } else {
        if (response.code === 409) {
          setPreview(null);
          setPreviewed(null);
          setVersionsReload((value) => value + 1);
          setActionError(t('security.findingUx.scripts.preview.hashChangedConflict'));
        } else {
          setActionError(response.message || t('security.detail.scripts.executeFailed'));
        }
      }
    } catch (error) {
      setActionError(securityRequestError(error, t('security.detail.scripts.executeFailed')));
    } finally {
      executingRef.current = false;
      setExecutingId(null);
    }
  };

  const decideAttempt = async (
    attempt: SecurityScriptAttempt,
    decision: 'approved' | 'rejected',
  ) => {
    if (!attempt.taskId || decidingAttemptId != null || attemptDecisions[attempt.id]) return;
    setDecidingAttemptId(attempt.id);
    setActionError(null);
    try {
      const response = decision === 'approved'
        ? await approveExecution(attempt.taskId)
        : await rejectExecution(attempt.taskId);
      if (response.code === 200) {
        setAttemptDecisions((previous) => ({ ...previous, [attempt.id]: decision }));
        setAttemptsReload((value) => value + 1);
      } else {
        setActionError(
          response.message ||
            t(
              decision === 'approved'
                ? 'security.findingUx.scripts.outcome.approveFailed'
                : 'security.findingUx.scripts.outcome.rejectFailed',
            ),
        );
      }
    } catch (error) {
      setActionError(
        securityRequestError(
          error,
          t(
            decision === 'approved'
              ? 'security.findingUx.scripts.outcome.approveFailed'
              : 'security.findingUx.scripts.outcome.rejectFailed',
          ),
        ),
      );
    } finally {
      setDecidingAttemptId(null);
    }
  };

  const loadTechnicalScript = async (
    kind: SecurityScriptKind,
    version: SecurityScriptVersion | null,
  ) => {
    if (!version) return;
    const existing = technicalByKind[kind];
    if (existing.versionId === version.id && (existing.loading || existing.content || existing.error)) {
      return;
    }
    if (preview && preview.versionId === version.id && preview.sha256 === version.sha256) {
      setTechnicalByKind((previous) => ({
        ...previous,
        [kind]: { versionId: version.id, loading: false, content: preview.content, error: null },
      }));
      return;
    }
    setTechnicalByKind((previous) => ({
      ...previous,
      [kind]: { versionId: version.id, loading: true, content: null, error: null },
    }));
    try {
      const response = await previewSecurityScriptVersion(findingId, version.id);
      setTechnicalByKind((previous) => previous[kind].versionId === version.id
        ? {
            ...previous,
            [kind]: {
              versionId: version.id,
              loading: false,
              content: response.code === 200 ? response.data?.content ?? null : null,
              error: response.code === 200 ? null : response.message || t('security.findingUx.scripts.preview.failed'),
            },
          }
        : previous);
    } catch (error) {
      setTechnicalByKind((previous) => previous[kind].versionId === version.id
        ? {
            ...previous,
            [kind]: {
              versionId: version.id,
              loading: false,
              content: null,
              error: securityRequestError(error, t('security.findingUx.scripts.preview.failed')),
            },
          }
        : previous);
    }
  };

  const openManualTerminal = async (version: SecurityScriptVersion) => {
    if (!finding || historicalBlocked || manualTerminalLoadingId != null) return;
    setManualTerminalLoadingId(version.id);
    setActionError(null);
    try {
      let content =
        preview && preview.versionId === version.id && preview.sha256 === version.sha256
          ? preview.content
          : null;
      if (!content) {
        const response = await previewSecurityScriptVersion(findingId, version.id);
        if (response.code === 200 && response.data) {
          content = response.data.content;
        } else {
          setActionError(response.message || t('security.findingUx.scripts.preview.failed'));
          return;
        }
      }
      const token = stageManualTerminalDraft(
        finding.agentId,
        version.purpose || finding.title,
        content,
      );
      if (!token) {
        setActionError(t('security.findingUx.scripts.remediate.draftUnavailable'));
        return;
      }
      navigate(
        `/terminal/${encodeURIComponent(finding.agentId)}?manualDraft=${encodeURIComponent(token)}`,
      );
    } catch (error) {
      setActionError(
        securityRequestError(error, t('security.findingUx.scripts.preview.failed')),
      );
    } finally {
      setManualTerminalLoadingId(null);
    }
  };

  const decideConfirmation = async (decision: 'approved' | 'rejected') => {
    const taskId = executionResult?.attempt.taskId;
    if (!taskId || decidingConfirmation || confirmationDecision) return;
    setDecidingConfirmation(true);
    setActionError(null);
    try {
      const response = decision === 'approved'
        ? await approveExecution(taskId)
        : await rejectExecution(taskId);
      if (response.code === 200) {
        setConfirmationDecision(decision);
        setAttemptsReload((value) => value + 1);
      } else {
        setActionError(
          response.message ||
            t(
              decision === 'approved'
                ? 'security.findingUx.scripts.outcome.approveFailed'
                : 'security.findingUx.scripts.outcome.rejectFailed',
            ),
        );
      }
    } catch (error) {
      setActionError(
        securityRequestError(
          error,
          t(
            decision === 'approved'
              ? 'security.findingUx.scripts.outcome.approveFailed'
              : 'security.findingUx.scripts.outcome.rejectFailed',
          ),
        ),
      );
    } finally {
      setDecidingConfirmation(false);
    }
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
        setFetchError(response.message || t('security.findingUx.scripts.manual.fetchFailed'));
      }
    } catch (error) {
      setFetchError(
        securityRequestError(error, t('security.findingUx.scripts.manual.fetchFailed')),
      );
    } finally {
      fetchingRef.current = false;
      setFetching(false);
    }
  };

  const submitManualCreate = async () => {
    if (creatingRef.current) return;
    if (!form.content.trim()) {
      setCreateError(t('security.findingUx.scripts.manual.contentRequired'));
      return;
    }
    let resultContract: Record<string, unknown> | undefined;
    try {
      resultContract = parseContract(form.resultContract);
    } catch {
      setCreateError(t('security.findingUx.scripts.manual.contractInvalid'));
      return;
    }
    creatingRef.current = true;
    setCreating(true);
    setCreateError(null);
    setCreateSavedNotice(false);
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
        setForm(emptyForm);
        setCreateSavedNotice(true);
        onVersionsChange?.(true);
        setVersionsReload((value) => value + 1);
      } else {
        setCreateError(response.message || t('security.findingUx.scripts.manual.createFailed'));
      }
    } catch (error) {
      setCreateError(
        securityRequestError(error, t('security.findingUx.scripts.manual.createFailed')),
      );
    } finally {
      creatingRef.current = false;
      setCreating(false);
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
        setAttemptDetailError(response.message || t('security.findingUx.scripts.attempts.loadFailed'));
      }
    } catch (error) {
      setAttemptDetailError(
        securityRequestError(error, t('security.findingUx.scripts.attempts.loadFailed')),
      );
    } finally {
      setAttemptDetailLoading(false);
    }
  };

  const outcomeLabel = (attempt: SecurityScriptAttempt): string => {
    const version = versionById.get(attempt.scriptVersionId);
    if (attempt.executionState === 'PREPARED') {
      return t('security.findingUx.scripts.outcome.execPrepared');
    }
    if (attempt.executionState === 'DISPATCHED') {
      return t('security.findingUx.scripts.outcome.execDispatched');
    }
    if (attempt.executionState === 'UNKNOWN') {
      return t('security.findingUx.scripts.outcome.execUnknown');
    }
    if (attempt.executionState === 'FAILED') {
      return t('security.findingUx.scripts.outcome.execFailed');
    }
    if (attempt.executionState === 'COMPLETED' && attempt.resultCode == null) {
      return t('security.findingUx.scripts.outcome.resultMissing');
    }
    if (attempt.resultCode === 0) {
      return version?.kind === 'REMEDIATE'
        ? t('security.findingUx.scripts.outcome.remediateIssuePresent')
        : t('security.findingUx.scripts.outcome.issuePresent');
    }
    if (attempt.resultCode === 1) {
      if (version?.kind === 'REMEDIATE') {
        return t('security.findingUx.scripts.outcome.remediateCompleted');
      }
      return version?.coverage === 'SYMPTOM'
        ? t('security.findingUx.scripts.outcome.verifyNotFoundSymptom')
        : t('security.findingUx.scripts.outcome.verifyNotFoundFinding');
    }
    return t('security.findingUx.scripts.outcome.inconclusive');
  };

  const verifyMaterial = useMemo(
    () => extractMaterial(finding?.verification),
    [finding?.verification],
  );
  const remediateMaterial = useMemo(
    () => extractMaterial(finding?.remediation),
    [finding?.remediation],
  );

  const renderAiGenStatus = (kind: SecurityScriptKind) => {
    const gen = aiGenByKind[kind];
    if (gen.phase === 'IDLE') return null;
    if (gen.phase === 'SUBMITTING' || gen.phase === 'RUNNING') {
      return (
        <Alert
          type="info"
          showIcon
          style={{ marginTop: 8 }}
          title={
            gen.phase === 'SUBMITTING'
              ? t('security.findingUx.scripts.aiGen.submitting')
              : kind === 'VERIFY'
                ? t('security.findingUx.scripts.verify.generatingStatus')
                : t('security.findingUx.scripts.remediate.generatingStatus')
          }
          description={t('security.findingUx.scripts.aiGen.nonExecNotice')}
          action={
            gen.sessionId ? (
              <Button
                size="small"
                type="link"
                onClick={() => navigate(securityScanChatPath(gen.sessionId))}
              >
                {t('security.findingUx.scripts.aiGen.openSessionLink')}
              </Button>
            ) : undefined
          }
        />
      );
    }
    if (gen.phase === 'WAITING') {
      return (
        <Alert
          type="warning"
          showIcon
          style={{ marginTop: 8 }}
          title={t('security.findingUx.scripts.aiGen.waitingInputTitle')}
          description={t('security.findingUx.scripts.aiGen.waitingInputDesc')}
          action={
            <Space size={4}>
              {gen.sessionId && (
                <Button
                  size="small"
                  type="primary"
                  onClick={() => navigate(securityScanChatPath(gen.sessionId))}
                >
                  {t('security.findingUx.scripts.aiGen.openSessionLink')}
                </Button>
              )}
              <Link to="/approvals">
                <Button size="small">{t('security.findingUx.scripts.aiGen.openApprovalsLink')}</Button>
              </Link>
            </Space>
          }
        />
      );
    }
    if (gen.phase === 'UNKNOWN') {
      return (
        <Alert
          type="warning"
          showIcon
          style={{ marginTop: 8 }}
          title={t('security.findingUx.scripts.aiGen.unknownTitle')}
          description={t('security.findingUx.scripts.aiGen.unknownDesc')}
          action={
            <Button size="small" onClick={() => void reQuerySubmission(kind)}>
              {t('security.findingUx.scripts.aiGen.reQuerySubmissionBtn')}
            </Button>
          }
        />
      );
    }
    if (gen.phase === 'FAILED') {
      return (
        <Alert
          type="error"
          showIcon
          style={{ marginTop: 8 }}
          title={gen.error || t('security.findingUx.scripts.aiGen.failedTitle')}
        />
      );
    }
    return (
      <Alert
        type="success"
        showIcon
        style={{ marginTop: 8 }}
        title={t('security.findingUx.scripts.aiGen.completedSaved')}
      />
    );
  };

  const renderKindCard = (
    kind: SecurityScriptKind,
    activeVersion: SecurityScriptVersion | null,
    material: ExtractedMaterial | null,
  ) => {
    const isVerify = kind === 'VERIFY';
    const lastAttempt = latestAttemptForKind(kind);
    const submittedAttempt = executionResult?.attempt;
    const versionAttempt = latestAttempts.find((attempt) => attempt.scriptVersionId === activeVersion?.id);
    const currentAttempt = submittedAttempt?.scriptVersionId === activeVersion?.id
      && submittedAttempt?.id !== versionAttempt?.id ? submittedAttempt : versionAttempt;
    const executionUnknown = currentAttempt?.executionState === 'UNKNOWN';
    const gateOpen =
      activeVersion != null &&
      preview != null &&
      previewed != null &&
      previewed.versionId === activeVersion.id &&
      previewed.sha256 === activeVersion.sha256;

    const draftText = finding
      ? t(
          isVerify
            ? 'security.findingUx.scripts.aiGen.chatDraftVerify'
            : 'security.findingUx.scripts.aiGen.chatDraftRemediate',
          { id: finding.id, title: finding.title },
        )
      : '';

    return (
      <div
        className="finding-ux-script-card"
        data-testid={`finding-script-card-${kind.toLowerCase()}`}
      >
        <div style={{ display: 'flex', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
          <div>
            <Typography.Title level={5} style={{ margin: 0 }}>
              {t(
                isVerify
                  ? 'security.findingUx.scripts.verify.title'
                  : 'security.findingUx.scripts.remediate.title',
              )}
            </Typography.Title>
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              {t(
                isVerify
                  ? 'security.findingUx.scripts.verify.scopeSubtitle'
                  : 'security.findingUx.scripts.remediate.scopeSubtitle',
              )}
            </Typography.Text>
          </div>
          {activeVersion && (
            <Tag color={isVerify ? 'cyan' : 'magenta'}>
              {t(
                isVerify
                  ? `security.findingUx.scripts.fields.coverage.${activeVersion.coverage}`
                  : `security.findingUx.scripts.fields.remediateCoverage.${activeVersion.coverage}`,
              )}
            </Tag>
          )}
        </div>

        {!isVerify && (
          <Alert
            style={{ marginTop: 10 }}
            type="warning"
            showIcon
            title={t('security.findingUx.scripts.remediate.recoveryWarningTitle')}
            description={t('security.findingUx.scripts.remediate.recoveryWarningDesc')}
          />
        )}

        {activeVersion ? (
          <div style={{ marginTop: 10 }}>
            <Descriptions size="small" column={1} bordered>
              <Descriptions.Item label={t('security.findingUx.scripts.fields.purpose')}>
                {activeVersion.purpose || t('security.findingUx.scripts.fields.noPurpose')}
              </Descriptions.Item>
              {(!isVerify || activeVersion.preconditions) && (
                <Descriptions.Item label={t('security.findingUx.scripts.fields.preconditions')}>
                  {activeVersion.preconditions ||
                    t('security.findingUx.scripts.fields.noPreconditions')}
                </Descriptions.Item>
              )}
              {(!isVerify || activeVersion.impact) && (
                <Descriptions.Item label={t('security.findingUx.scripts.fields.impact')}>
                  {activeVersion.impact || t('security.findingUx.scripts.fields.noImpact')}
                </Descriptions.Item>
              )}
              {lastAttempt && (
                <Descriptions.Item
                  label={t(
                    isVerify
                      ? 'security.findingUx.scripts.verify.latestResultLabel'
                      : 'security.findingUx.scripts.remediate.latestResultLabel',
                  )}
                >
                  <Space size={6} wrap>
                    <Typography.Text strong>{outcomeLabel(lastAttempt)}</Typography.Text>
                    {lastAttempt.applyState === 'LATE' && (
                      <Tag color="orange">
                        {t('security.findingUx.scripts.outcome.applyState.LATE')}
                      </Tag>
                    )}
                    <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                      {formatTime(lastAttempt.receivedAt ?? lastAttempt.createdAt, '—')}
                    </Typography.Text>
                  </Space>
                </Descriptions.Item>
              )}
            </Descriptions>

            {gateOpen && preview ? (
              <div
                className="finding-ux-preview-gate"
                data-testid={`security-script-preview-gate-${activeVersion.id}`}
                style={{ marginTop: 12 }}
              >
                <Typography.Text strong>
                  {t(
                    isVerify
                      ? 'security.findingUx.scripts.preview.boxTitleVerify'
                      : 'security.findingUx.scripts.preview.boxTitleRemediate',
                  )}
                </Typography.Text>
                {finding && (
                  <div style={{ marginTop: 4, fontSize: 12 }}>
                    <Typography.Text type="secondary">
                      {t('security.findingUx.scripts.preview.targetHost')}:{' '}
                      {[finding.hostname, finding.hostIp].filter(Boolean).join(' · ') ||
                        finding.agentId}
                    </Typography.Text>
                  </div>
                )}
                <pre
                  className="finding-ux-code"
                  data-testid="security-script-preview"
                  style={{ marginTop: 8, maxHeight: 240, overflow: 'auto' }}
                >
                  {preview.content}
                </pre>
                <Typography.Paragraph type="secondary" style={{ fontSize: 12, margin: '8px 0' }}>
                  {t(
                    isVerify
                      ? 'security.findingUx.scripts.preview.riskGateNote'
                      : 'security.findingUx.scripts.preview.manualRemediateNote',
                  )}
                </Typography.Paragraph>
                <Space wrap>
                  {isVerify ? (
                    <Button
                      type="primary"
                      disabled={historicalBlocked || executionUnknown || executingId != null}
                      loading={executingId === activeVersion.id}
                      onClick={() => void execute(activeVersion)}
                    >
                      {t('security.findingUx.scripts.verify.confirmRunBtn')}
                    </Button>
                  ) : (
                    <Button
                      type="primary"
                      icon={<CodeOutlined />}
                      disabled={historicalBlocked || manualTerminalLoadingId != null}
                      loading={manualTerminalLoadingId === activeVersion.id}
                      onClick={() => void openManualTerminal(activeVersion)}
                    >
                      {t('security.findingUx.scripts.remediate.manualTerminalBtn')}
                    </Button>
                  )}
                  <Button
                    onClick={() => {
                      setPreview(null);
                      setPreviewed(null);
                    }}
                  >
                    {t('security.findingUx.scripts.preview.cancelBtn')}
                  </Button>
                </Space>
              </div>
            ) : (
              <Space wrap style={{ marginTop: 10 }}>
                {isVerify ? (
                  <Button
                    type="primary"
                    disabled={historicalBlocked || executionUnknown}
                    loading={previewLoadingId === activeVersion.id}
                    onClick={() => void openPreviewAndGate(activeVersion)}
                  >
                    {t('security.findingUx.scripts.verify.primaryRunBtn')}
                  </Button>
                ) : (
                  <Button
                    type="primary"
                    icon={<CodeOutlined />}
                    disabled={historicalBlocked || manualTerminalLoadingId != null}
                    loading={manualTerminalLoadingId === activeVersion.id}
                    onClick={() => void openManualTerminal(activeVersion)}
                  >
                    {t('security.findingUx.scripts.remediate.manualTerminalBtn')}
                  </Button>
                )}
                {finding && (
                  <Button
                    size="small"
                    onClick={() => void submitAiGenerate(kind)}
                    disabled={
                      aiGenByKind[kind].phase === 'SUBMITTING' ||
                      aiGenByKind[kind].phase === 'RUNNING'
                    }
                  >
                    {t(
                      isVerify
                        ? 'security.findingUx.scripts.verify.regenerateBtn'
                        : 'security.findingUx.scripts.remediate.regenerateBtn',
                    )}
                  </Button>
                )}
              </Space>
            )}
            {!isVerify && (
              <Typography.Paragraph type="secondary" style={{ fontSize: 12, margin: '8px 0 0' }}>
                {t('security.findingUx.scripts.remediate.manualTerminalHint')}
              </Typography.Paragraph>
            )}

            <Collapse
              ghost
              size="small"
              style={{ marginTop: 8 }}
              onChange={(keys) => {
                if (keys.length > 0) void loadTechnicalScript(kind, activeVersion);
              }}
              items={[
                {
                  key: 'tech',
                  label: t('security.findingUx.scripts.tech.title'),
                  children: (
                    <Space orientation="vertical" size="small" style={{ width: '100%' }}>
                      <Descriptions size="small" column={1}>
                        <Descriptions.Item label={t('security.findingUx.scripts.tech.version')}>
                          v{activeVersion.version} (#{activeVersion.id})
                        </Descriptions.Item>
                        <Descriptions.Item label={t('security.findingUx.scripts.tech.sha256')}>
                          <Typography.Text code copyable={{ text: activeVersion.sha256 }} style={{ fontSize: 12 }}>
                            {activeVersion.sha256}
                          </Typography.Text>
                        </Descriptions.Item>
                        {lastAttempt && (
                          <Descriptions.Item label={t('security.findingUx.scripts.tech.rawResultCode')}>
                            {lastAttempt.resultCode ?? '—'}
                          </Descriptions.Item>
                        )}
                      </Descriptions>
                      <div>
                        <Typography.Text strong>
                          {t('security.findingUx.scripts.tech.fullScript')}
                        </Typography.Text>
                        {technicalByKind[kind].loading ? (
                          <div style={{ padding: 12, textAlign: 'center' }}>
                            <Spin size="small" />
                          </div>
                        ) : technicalByKind[kind].error ? (
                          <Alert
                            style={{ marginTop: 6 }}
                            type="error"
                            showIcon
                            title={technicalByKind[kind].error}
                            action={
                              <Button
                                size="small"
                                onClick={() => {
                                  setTechnicalByKind((previous) => ({
                                    ...previous,
                                    [kind]: { versionId: null, loading: false, content: null, error: null },
                                  }));
                                  void loadTechnicalScript(kind, activeVersion);
                                }}
                              >
                                {t('common.retry')}
                              </Button>
                            }
                          />
                        ) : technicalByKind[kind].content ? (
                          <pre
                            className="finding-ux-code"
                            data-testid={`security-script-technical-${kind.toLowerCase()}`}
                            style={{ marginTop: 6, maxHeight: 360, overflow: 'auto' }}
                          >
                            {technicalByKind[kind].content}
                          </pre>
                        ) : null}
                      </div>
                    </Space>
                  ),
                },
              ]}
            />
          </div>
        ) : (
          <div style={{ marginTop: 10 }}>
            {material?.script ? (
              <div>
                <Alert
                  type="info"
                  showIcon
                  title={t(
                    isVerify
                      ? 'security.findingUx.scripts.verify.aiMaterialTitle'
                      : 'security.findingUx.scripts.remediate.aiMaterialTitle',
                  )}
                />
                <pre
                  className="finding-ux-code"
                  style={{ marginTop: 8, maxHeight: 200, overflow: 'auto' }}
                >
                  {material.script}
                </pre>
                <Space wrap style={{ marginTop: 8 }}>
                  <Button
                    type="primary"
                    loading={pinningKind === kind}
                    onClick={() => void pinExtractedMaterial(kind, material)}
                  >
                    {t(
                      isVerify
                        ? 'security.findingUx.scripts.verify.pinBtn'
                        : 'security.findingUx.scripts.remediate.pinBtn',
                    )}
                  </Button>
                </Space>
              </div>
            ) : (
              <div>
                <Typography.Paragraph type="secondary" style={{ marginBottom: 8 }}>
                  {material?.notes ? (
                    <>
                      <strong>{t('security.findingUx.scripts.fields.aiGuidanceNotes')}:</strong>{' '}
                      {material.notes}
                    </>
                  ) : (
                    t(
                      isVerify
                        ? 'security.findingUx.scripts.verify.emptyDesc'
                        : 'security.findingUx.scripts.remediate.emptyDesc',
                    )
                  )}
                </Typography.Paragraph>
                <Space wrap>
                  {finding && (
                    <Button
                      type={isVerify ? 'primary' : 'default'}
                      onClick={() => void submitAiGenerate(kind)}
                      loading={
                        aiGenByKind[kind].phase === 'SUBMITTING' ||
                        aiGenByKind[kind].phase === 'RUNNING'
                      }
                    >
                      {t(
                        isVerify
                          ? 'security.findingUx.scripts.verify.generateBtn'
                          : 'security.findingUx.scripts.remediate.generateBtn',
                      )}
                    </Button>
                  )}
                  {onAddToChat && draftText && (
                    <Button onClick={() => onAddToChat(draftText)}>
                      {t(
                        isVerify
                          ? 'security.findingUx.scripts.verify.draftInChatBtn'
                          : 'security.findingUx.scripts.remediate.draftInChatBtn',
                      )}
                    </Button>
                  )}
                </Space>
              </div>
            )}
          </div>
        )}

        {renderAiGenStatus(kind)}
      </div>
    );
  };

  const executionAttempt = executionResult?.attempt ?? null;
  const confirmation = executionResult?.confirmation ?? null;

  return (
    <section className="security-scripts" data-testid="security-scripts">
      <Typography.Title level={5} style={{ margin: '0 0 8px' }}>
        {t('security.findingUx.scripts.sectionTitle')}
      </Typography.Title>

      {historicalBlocked && (
        <Alert
          type="warning"
          showIcon
          style={{ marginBottom: 12 }}
          title={t('security.findingUx.scripts.historicalBlocked')}
        />
      )}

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
          title={t('security.findingUx.scripts.loadFailed')}
          description={versionsError}
          action={
            <Button size="small" onClick={() => setVersionsReload((value) => value + 1)}>
              {t('security.findingUx.scripts.retry')}
            </Button>
          }
        />
      )}

      {versionsLoading ? (
        <div style={{ padding: 16, textAlign: 'center' }}>
          <Spin size="small" />
        </div>
      ) : (
        <Space orientation="vertical" size="middle" style={{ width: '100%' }}>
          {renderKindCard('VERIFY', activeVerify, verifyMaterial)}
          {renderKindCard('REMEDIATE', activeRemediate, remediateMaterial)}
        </Space>
      )}

      {executionResult && executionAttempt && (
        <div
          style={{ marginTop: 12 }}
          data-testid="security-script-execution"
          data-state={executionAttempt.executionState}
        >
          <Alert
            type={
              executionAttempt.executionState === 'FAILED' ||
              executionAttempt.executionState === 'UNKNOWN'
                ? 'warning'
                : executionAttempt.executionState === 'COMPLETED'
                  ? 'success'
                  : 'info'
            }
            showIcon
            title={
              confirmation
                ? t('security.findingUx.scripts.outcome.confirmationTitle')
                : outcomeLabel(executionAttempt)
            }
            description={
              <Space orientation="vertical" size={4}>
                {confirmation && (
                  <Typography.Text>
                    {t('security.findingUx.scripts.outcome.confirmationDesc', {
                      id: confirmation.id,
                      status: confirmation.status,
                      expires: formatTime(confirmation.expiresAt, '—'),
                    })}
                  </Typography.Text>
                )}
                {executionAttempt.executionState === 'UNKNOWN' && (
                  <Typography.Text>
                    {t('security.findingUx.scripts.outcome.unknownExecNotice')}
                  </Typography.Text>
                )}
                {executionAttempt.resultSummary && (
                  <Typography.Text>{executionAttempt.resultSummary}</Typography.Text>
                )}
                <Space wrap>
                  {confirmation && !confirmationDecision && (
                    <>
                      <Button
                        size="small"
                        type="primary"
                        icon={<CheckCircleOutlined />}
                        loading={decidingConfirmation}
                        disabled={!confirmation.confirmable || !executionAttempt.taskId}
                        onClick={() => void decideConfirmation('approved')}
                      >
                        {t('security.findingUx.scripts.outcome.approveNow')}
                      </Button>
                      <Button
                        size="small"
                        danger
                        icon={<CloseCircleOutlined />}
                        loading={decidingConfirmation}
                        disabled={!confirmation.confirmable || !executionAttempt.taskId}
                        onClick={() => void decideConfirmation('rejected')}
                      >
                        {t('security.findingUx.scripts.outcome.rejectNow')}
                      </Button>
                      <Link to="/approvals">
                        <Button size="small">
                          {t('security.findingUx.scripts.outcome.openApprovalsBtn')}
                        </Button>
                      </Link>
                    </>
                  )}
                  {confirmation && confirmationDecision && (
                    <Typography.Text type="secondary">
                      {t(
                        confirmationDecision === 'approved'
                          ? 'security.findingUx.scripts.outcome.approvedNow'
                          : 'security.findingUx.scripts.outcome.rejectedNow',
                      )}
                    </Typography.Text>
                  )}
                  {executionAttempt.executionState === 'UNKNOWN' && (
                    <Button
                      size="small"
                      onClick={() => void openAttempt(executionAttempt)}
                    >
                      {t('security.findingUx.scripts.outcome.reQueryAttemptBtn')}
                    </Button>
                  )}
                </Space>
              </Space>
            }
          />
        </div>
      )}

      <div style={{ marginTop: 16 }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: 8 }}>
          <Typography.Text strong>
            {t('security.findingUx.scripts.attempts.title')}
            {inactiveCount > 0
              ? ` · ${t('security.findingUx.scripts.tech.historicalVersions', { count: inactiveCount })}`
              : ''}
          </Typography.Text>
          <Button
            size="small"
            onClick={() => setAttemptsReload((value) => value + 1)}
            loading={attemptsLoading}
          >
            {t('security.findingUx.scripts.attempts.refresh')}
          </Button>
        </div>

        {attemptsError && (
          <Alert
            type="error"
            showIcon
            style={{ marginBottom: 8 }}
            title={attemptsError}
          />
        )}

        {!attemptsError && attempts.length === 0 && !attemptsLoading ? (
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {t('security.findingUx.scripts.attempts.empty')}
          </Typography.Text>
        ) : (
          <div data-testid="security-script-attempts" className="finding-ux-attempt-list">
            {attempts.map((attempt) => {
              const version = versionById.get(attempt.scriptVersionId);
              return (
                <div
                  key={attempt.id}
                  className="finding-ux-attempt-row"
                  data-testid={`security-script-attempt-${attempt.id}`}
                >
                  <div className="finding-ux-attempt-main">
                    <div className="finding-ux-attempt-head">
                      <Typography.Text strong style={{ fontSize: 13 }}>
                        #{attempt.id}
                        {version && ` · ${version.kind} v${version.version}`}
                      </Typography.Text>
                      <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                        {formatTime(attempt.createdAt, '—')}
                      </Typography.Text>
                    </div>
                    <div className="finding-ux-attempt-result">{outcomeLabel(attempt)}</div>
                    {attempt.resultSummary && (
                      <Typography.Text
                        type="secondary"
                        style={{ fontSize: 12 }}
                        ellipsis={{ tooltip: attempt.resultSummary }}
                      >
                        {attempt.resultSummary}
                      </Typography.Text>
                    )}
                  </div>
                  <div className="finding-ux-attempt-side">
                    <div className="finding-ux-attempt-tags">
                      <Tag color={executionStateColor[attempt.executionState]}>
                        {t(
                          `security.findingUx.scripts.outcome.executionState.${attempt.executionState}`,
                        )}
                      </Tag>
                      {attempt.executionState === 'COMPLETED' && attempt.resultCode == null ? (
                        <Tag>{t('security.findingUx.scripts.attempts.noFindingChange')}</Tag>
                      ) : (
                        <Tag color={applyStateColor[attempt.applyState]}>
                          {t(`security.findingUx.scripts.outcome.applyState.${attempt.applyState}`)}
                        </Tag>
                      )}
                    </div>
                    {attempt.executionState === 'PREPARED' && attempt.taskId && (
                      attemptDecisions[attempt.id] ? (
                        <Tag color={attemptDecisions[attempt.id] === 'approved' ? 'green' : 'red'}>
                          {t(
                            attemptDecisions[attempt.id] === 'approved'
                              ? 'approval.approve'
                              : 'approval.reject',
                          )}
                        </Tag>
                      ) : (
                        <Space size={4} wrap>
                          <Button
                            size="small"
                            type="primary"
                            icon={<CheckCircleOutlined />}
                            loading={decidingAttemptId === attempt.id}
                            onClick={() => void decideAttempt(attempt, 'approved')}
                          >
                            {t('approval.approve')}
                          </Button>
                          <Button
                            size="small"
                            danger
                            loading={decidingAttemptId === attempt.id}
                            onClick={() => void decideAttempt(attempt, 'rejected')}
                          >
                            {t('approval.reject')}
                          </Button>
                        </Space>
                      )
                    )}
                    <Button
                      size="small"
                      onClick={() => void openAttempt(attempt)}
                    >
                      {t('security.findingUx.scripts.attempts.detailBtn')}
                    </Button>
                  </div>
                </div>
              );
            })}
            {attemptTotal > ATTEMPT_PAGE_SIZE && (
              <Pagination
                size="small"
                style={{ marginTop: 8 }}
                current={attemptPage + 1}
                pageSize={ATTEMPT_PAGE_SIZE}
                total={attemptTotal}
                showSizeChanger={false}
                onChange={(p) => setAttemptPage(p - 1)}
              />
            )}
          </div>
        )}
      </div>

      <Collapse
        ghost
        size="small"
        style={{ marginTop: 12 }}
        items={[
          {
            key: 'manual',
            label: `${t('security.findingUx.scripts.manual.collapseTitle')} · ${t('security.findingUx.scripts.manual.collapseHint')}`,
            children: (
              <Space orientation="vertical" size="small" style={{ width: '100%' }}>
                {createError && <Alert type="error" showIcon title={createError} />}
                {createSavedNotice && (
                  <Alert
                    type="success"
                    showIcon
                    title={t('security.findingUx.scripts.manual.savedNotice')}
                  />
                )}
                <Space wrap>
                  <Select<SecurityScriptKind>
                    aria-label={t('security.findingUx.scripts.manual.kindLabel')}
                    style={{ width: 220 }}
                    value={form.kind}
                    onChange={(val) => setForm((prev) => ({ ...prev, kind: val }))}
                    options={[
                      {
                        value: 'VERIFY',
                        label: t('security.findingUx.scripts.manual.kindVerify'),
                      },
                      {
                        value: 'REMEDIATE',
                        label: t('security.findingUx.scripts.manual.kindRemediate'),
                      },
                    ]}
                  />
                  <Select<SecurityScriptCoverage>
                    aria-label={t('security.findingUx.scripts.manual.coverageLabel')}
                    style={{ width: 280 }}
                    value={form.coverage}
                    onChange={(val) => setForm((prev) => ({ ...prev, coverage: val }))}
                    options={[
                      {
                        value: 'FINDING',
                        label: t('security.findingUx.scripts.fields.coverage.FINDING'),
                      },
                      {
                        value: 'SYMPTOM',
                        label: t('security.findingUx.scripts.fields.coverage.SYMPTOM'),
                      },
                    ]}
                  />
                </Space>
                <Input
                  aria-label={t('security.findingUx.scripts.manual.purposeLabel')}
                  value={form.purpose}
                  placeholder={t('security.findingUx.scripts.manual.purposePlaceholder')}
                  onChange={(e) => setForm((prev) => ({ ...prev, purpose: e.target.value }))}
                />
                <Space.Compact style={{ width: '100%' }}>
                  <Input
                    aria-label={t('security.findingUx.scripts.manual.urlLabel')}
                    value={fetchUrl}
                    placeholder={t('security.findingUx.scripts.manual.urlPlaceholder')}
                    onChange={(e) => setFetchUrl(e.target.value)}
                  />
                  <Button
                    loading={fetching}
                    disabled={!fetchUrl.trim() || fetching}
                    onClick={() => void fetchMaterial()}
                  >
                    {t('security.findingUx.scripts.manual.fetchBtn')}
                  </Button>
                </Space.Compact>
                {fetchError && <Alert type="error" showIcon title={fetchError} />}
                {fetchInfo && (
                  <Alert
                    type={fetchInfo.truncated ? 'warning' : 'info'}
                    showIcon
                    title={t('security.findingUx.scripts.manual.fetchedTitle', {
                      url: fetchInfo.sourceUrl,
                    })}
                    description={
                      fetchInfo.truncated
                        ? t('security.findingUx.scripts.manual.fetchedTruncated')
                        : t('security.findingUx.scripts.manual.fetchedDesc')
                    }
                  />
                )}
                <Input.TextArea
                  rows={6}
                  aria-label={t('security.findingUx.scripts.manual.contentLabel')}
                  value={form.content}
                  placeholder={t('security.findingUx.scripts.manual.contentPlaceholder')}
                  onChange={(e) => setForm((prev) => ({ ...prev, content: e.target.value }))}
                />
                <Input.TextArea
                  rows={2}
                  aria-label={t('security.findingUx.scripts.manual.preconditionsLabel')}
                  value={form.preconditions}
                  placeholder={t('security.findingUx.scripts.manual.preconditionsLabel')}
                  onChange={(e) =>
                    setForm((prev) => ({ ...prev, preconditions: e.target.value }))
                  }
                />
                <Input.TextArea
                  rows={2}
                  aria-label={t('security.findingUx.scripts.manual.impactLabel')}
                  value={form.impact}
                  placeholder={t('security.findingUx.scripts.manual.impactLabel')}
                  onChange={(e) => setForm((prev) => ({ ...prev, impact: e.target.value }))}
                />
                <Input.TextArea
                  rows={2}
                  aria-label={t('security.findingUx.scripts.manual.contractLabel')}
                  value={form.resultContract}
                  placeholder={t('security.findingUx.scripts.manual.contractPlaceholder')}
                  onChange={(e) =>
                    setForm((prev) => ({ ...prev, resultContract: e.target.value }))
                  }
                />
                <Button
                  type="primary"
                  loading={creating}
                  disabled={!form.content.trim() || creating}
                  onClick={() => void submitManualCreate()}
                >
                  {t('security.findingUx.scripts.manual.saveBtn')}
                </Button>
              </Space>
            ),
          },
        ]}
      />

      <Modal
        open={attemptDetail != null}
        title={t('security.findingUx.scripts.attempts.modalTitle', {
          id: attemptDetail?.id ?? '',
        })}
        footer={
          <Button onClick={() => setAttemptDetail(null)}>
            {t('security.findingUx.scripts.attempts.close')}
          </Button>
        }
        onCancel={() => setAttemptDetail(null)}
        width={640}
        destroyOnHidden
      >
        {attemptDetail && (
          <Space orientation="vertical" size="middle" style={{ width: '100%' }}>
            {attemptDetailError && <Alert type="error" showIcon title={attemptDetailError} />}
            {attemptDetailLoading && <Spin size="small" />}
            {attemptDetail.executionState === 'COMPLETED' && attemptDetail.resultCode == null && (
              <Alert
                type="warning"
                showIcon
                title={t('security.findingUx.scripts.attempts.inconclusiveTitle')}
                description={
                  attemptDetail.resultSummary ||
                  t('security.findingUx.scripts.attempts.inconclusiveDesc')
                }
              />
            )}
            <Descriptions size="small" column={1} bordered>
              <Descriptions.Item label="ID">#{attemptDetail.id}</Descriptions.Item>
              <Descriptions.Item label={t('security.findingUx.scripts.attempts.stateLabel')}>
                <Space size={4} wrap>
                  <Tag color={executionStateColor[attemptDetail.executionState]}>
                    {t(
                      `security.findingUx.scripts.outcome.executionState.${attemptDetail.executionState}`,
                    )}
                  </Tag>
                  {attemptDetail.executionState === 'COMPLETED' && attemptDetail.resultCode == null ? (
                    <Tag>{t('security.findingUx.scripts.attempts.noFindingChange')}</Tag>
                  ) : (
                    <Tag color={applyStateColor[attemptDetail.applyState]}>
                      {t(`security.findingUx.scripts.outcome.applyState.${attemptDetail.applyState}`)}
                    </Tag>
                  )}
                </Space>
              </Descriptions.Item>
              <Descriptions.Item label={t('security.findingUx.scripts.verify.latestResultLabel')}>
                {outcomeLabel(attemptDetail)}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.findingUx.scripts.attempts.resultSummaryLabel')}>
                {attemptDetail.resultSummary || '—'}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.findingUx.scripts.tech.rawResultCode')}>
                {attemptDetail.resultCode ?? '—'}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.findingUx.scripts.attempts.timestampsLabel')}>
                {t('security.findingUx.scripts.attempts.timestampsValue', {
                  created: formatTime(attemptDetail.createdAt, '—'),
                  received: formatTime(attemptDetail.receivedAt, '—'),
                })}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.findingUx.scripts.tech.sha256')}>
                <Typography.Text code style={{ fontSize: 12 }}>
                  {attemptDetail.scriptSha256}
                </Typography.Text>
              </Descriptions.Item>
              <Descriptions.Item label={t('security.findingUx.scripts.tech.taskJob')}>
                <Space size={4} wrap>
                  <span>
                    {t('security.findingUx.scripts.attempts.taskRef', {
                      task: attemptDetail.taskId ?? '—',
                      job: attemptDetail.jobId ?? '—',
                    })}
                  </span>
                  {attemptDetail.taskId && (
                    <Link to={`/task?taskId=${encodeURIComponent(attemptDetail.taskId)}`}>
                      <Button size="small" type="link" icon={<ExportOutlined />}>
                        {t('security.findingUx.scripts.attempts.openTask')}
                      </Button>
                    </Link>
                  )}
                </Space>
              </Descriptions.Item>
            </Descriptions>
          </Space>
        )}
      </Modal>
    </section>
  );
}
