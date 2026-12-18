import { useCallback, useEffect, useId, useLayoutEffect, useMemo, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Collapse,
  Dropdown,
  Modal,
  Popconfirm,
  Space,
  Spin,
  Tag,
  Typography,
  message,
} from 'antd';
import {
  ArrowLeftOutlined,
  MessageOutlined,
  MoreOutlined,
  PlayCircleOutlined,
  ReloadOutlined,
  SafetyCertificateOutlined,
  StopOutlined,
} from '@ant-design/icons';
import { Link, useLocation, useNavigate, useParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import PageShell from '../../layouts/PageShell';
import {
  finishSecurityScan,
  getSecurityFindings,
  getSecurityScan,
  securityRequestError,
  startSecurityScan,
  resumeSecurityScan,
  stopSecurityScan,
  type SecurityDisposition,
  type SecurityFindingSummary,
  type SecurityScan,
  type SecurityScanFinishStatus,
  type SecurityScanTargetState,
  type SecuritySeverity,
} from '../../api/security';
import {
  approveExecution,
  getSessionApprovals,
  rejectExecution,
  type SessionApproval,
} from '../../api/ai';
import { pageApprovalCandidate, useAutoApprovePolicy } from '../../hooks/useAutoApprovePolicy';
import { confirmAutoApproval } from '../../api/autoApprove';
import { useOpsResource } from '../../hooks/useOpsResource';
import { getSessionEpoch } from '../../api/request';
import { useVerifiedSession, type VerifiedSession } from '../../contexts/verifiedSession';
import { scanEvidenceLabels } from '../../i18n/scanEvidence';
import { normalizeLanguage } from '../../i18n/localeResources';
import approvalLabels from '../../i18n/approvalScope.json';
import { ApprovalCard } from '../ai/chat/components';
import { scheduleHistoryPath } from '../../router/paths';
import type { ApprovalRequest } from '../ai/chat/types';
import ScanApprovalControl from './ScanApprovalControl';
import FindingDetail from './FindingDetail';
import FindingList, { type FindingEmptyKind, type FindingSort } from './FindingList';
import HostIdentity from './HostIdentity';
import SecurityScanReports from './SecurityScanReports';
import InvestigationEdits from './InvestigationEdits';
import {
  buildHostIdentityMap,
  describeTargetSnapshot,
  targetToPeer,
} from './hostIdentity';
import {
  extractScanSnapshotText,
  isTerminalScanStatus,
  resolveScanStatusPresentation,
} from './scanStatus';
import {
  securityCenterPath,
  securityFindingChatPath,
  securityScanChatPath,
  securityScanDetailPath,
} from './securityNavigation';
import { securityReportStatusColor } from './securityReportStatus';
import { scanStepText, scanWaitingText } from './scanProgress';
import './security.css';

const targetStateColor: Record<SecurityScanTargetState, string> = {
  PENDING: 'default',
  RUNNING: 'processing',
  WAITING: 'gold',
  COMPLETED: 'green',
  FAILED: 'red',
  CANCELLED: 'default',
};

const COLLAPSED_TARGETS_LIMIT = 8;

function formatTime(value: string | null | undefined, fallback: string): string {
  return value ? dayjs(value).format('YYYY-MM-DD HH:mm:ss') : fallback;
}

function toApprovalRequest(approval: SessionApproval): ApprovalRequest {
  return {
    taskId: approval.id,
    description: approval.name,
    status: (approval.approvalStatus || '').toLowerCase() === 'expired' ? 'expired' : 'pending',
    createdAt: approval.createdAt,
    confirmationStatus: approval.confirmationStatus,
    expiresAt: approval.expiresAt,
    canConfirm: approval.canConfirm,
    dispatchedTaskId: approval.dispatchedTaskId,
    riskLevel: approval.riskLevel,
    sessionId: approval.sessionId,
  };
}

export default function ScanDetailPage() {
  const { scanId } = useParams<{ scanId: string }>();
  const { search } = useLocation();
  const session = useVerifiedSession();
  const { t } = useTranslation();
  const navigate = useNavigate();
  const id = Number(scanId);
  if (!Number.isSafeInteger(id) || id <= 0 || String(id) !== scanId) {
    return (
      <PageShell title={t('security.invest.detailCrumb')} icon={<SafetyCertificateOutlined />}>
        <Alert
          type="error"
          showIcon
          title={t('security.invest.detail.invalidId')}
          description={t('security.invest.detail.invalidIdDesc')}
          action={
            <Button onClick={() => navigate(securityCenterPath({ tab: 'scans' }))}>
              {t('security.invest.backToSecurity')}
            </Button>
          }
        />
      </PageShell>
    );
  }

  // Select the tree before mounting any personal policy, approval or editing hooks.
  // A second view parameter must not override an evidence link.
  const evidence = new URLSearchParams(search).getAll('view').includes('evidence');
  const View = evidence ? ScanEvidence : ScanDetail;
  return <View key={`${id}:${session?.epoch}:${session?.userId}`} scanId={id} session={session} />;
}

type ScanViewProps = { scanId: number; session: VerifiedSession | null };

/** Only the scan snapshot is required. Opening or refreshing it never enters the investigation session. */
function ScanEvidence({ scanId, session }: ScanViewProps) {
  const { t, i18n } = useTranslation();
  const labels = scanEvidenceLabels(i18n.resolvedLanguage || i18n.language);
  const hintId = useId();
  const load = useCallback(() => getSecurityScan(scanId), [scanId]);
  const { data, loading, stale, reload } = useOpsResource(load);
  const scan = !stale && data?.id === scanId ? data : null;
  const status = scan && resolveScanStatusPresentation(scan, { expandZeroFindingsCompleted: true });
  const report = scan?.reportState && Object.hasOwn(securityReportStatusColor, scan.reportState)
    ? scan.reportState : 'UNKNOWN';

  return (
    <PageShell
      title={t('security.invest.detail.pageTitle', { id: scanId })}
      icon={<SafetyCertificateOutlined />}
      extra={<Button icon={<ReloadOutlined />} loading={loading} onClick={reload}>{t('common.refresh')}</Button>}
    >
      <div className="security-console security-scan-detail" data-testid={`security-scan-detail-${scanId}`}>
        {loading && <div className="security-scan-loading" role="status"><Spin /> {t('common.loading')}</div>}
        {!loading && !scan && <Alert type="error" showIcon title={t('security.scans.detailFetchFailed')} />}
        {scan && status && (
          <>
            <section className="security-scan-hero" data-tone={status.tone}>
              <div className="security-scan-hero-main">
                <div className="security-scan-hero-eyebrow">
                  <Tag>{labels.readOnly}</Tag>
                  <Tag color={status.tagColor}>{t(status.labelKey)}</Tag>
                  <Tag color={scan.scanType === 'SCHEDULED' ? 'purple' : 'blue'}>
                    {t(`security.scanType.${scan.scanType}`)}
                  </Tag>
                </div>
                <h2 className="security-scan-hero-title">
                  {extractScanSnapshotText(scan, 'objective') || t('security.invest.detail.noObjective')}
                </h2>
                {scan.status === 'WAITING' && scan.waiting && (
                  <p className="security-scan-hero-desc">{scanWaitingText(t, scan.waiting)}</p>
                )}
                <div className="security-scan-hero-meta">
                  <span>{t('security.scans.createdAt')} {formatTime(scan.createdAt, t('security.scans.never'))}</span>
                  <span>{t('security.scans.startedAt')} {formatTime(scan.startedAt, t('security.scans.never'))}</span>
                  <span>{t('security.scans.finishedAt')} {formatTime(scan.finishedAt, t('security.scans.never'))}</span>
                </div>
                {session && session.userId === scan.actorUserId && scan.launchState !== 'UNKNOWN' && (
                  <p className="security-scan-hero-desc">
                    <Link to={securityScanDetailPath(scanId)} aria-describedby={hintId} style={{ textDecoration: 'underline' }}>
                      {labels.openControls}
                    </Link>{' '}
                    <span id={hintId}>{labels.policyHint}</span>
                  </p>
                )}
              </div>
            </section>
            <ScanMetrics scan={scan} findingsTotal={scan.findingCount} />
            <div className="security-scan-layout">
              <section className="security-panel">
                <header className="security-panel-head">
                  <h2 className="security-panel-title">{t('security.invest.detail.aiSummary')}</h2>
                </header>
                <div className="security-panel-body">
                  <Typography.Paragraph style={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere' }}>
                    {scan.aiSummary || t('security.invest.detail.noAiSummary')}
                  </Typography.Paragraph>
                  <dl className="security-scan-facts">
                    <div>
                      <dt>{t('security.invest.detail.scope')}</dt>
                      <dd>{extractScanSnapshotText(scan, 'scope') || t('security.invest.detail.defaultScope')}</dd>
                    </div>
                    <div><dt>{t('security.scans.observationCount')}</dt><dd>{scan.observationCount}</dd></div>
                    <div><dt>{t('security.scans.reportState')}</dt><dd>{t(`security.reports.status.${report}`)}</dd></div>
                  </dl>
                </div>
              </section>
              <ScanTargets scan={scan} />
            </div>
          </>
        )}
      </div>
    </PageShell>
  );
}

function ScanDetail({ scanId: validId, session }: ScanViewProps) {
  const { t, i18n } = useTranslation();
  const approvalCopy = approvalLabels[normalizeLanguage(i18n?.resolvedLanguage || i18n?.language)];
  const navigate = useNavigate();

  const [scan, setScan] = useState<SecurityScan | null>(null);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [notFound, setNotFound] = useState(false);

  const [findings, setFindings] = useState<SecurityFindingSummary[]>([]);
  const [findingsTotal, setFindingsTotal] = useState(0);
  const [findingsPage, setFindingsPage] = useState(0);
  const [findingsPageSize, setFindingsPageSize] = useState(20);
  const [findingsLoading, setFindingsLoading] = useState(false);
  const [findingsError, setFindingsError] = useState(false);
  const [findingKeyword, setFindingKeyword] = useState('');
  const [findingKeywordInput, setFindingKeywordInput] = useState('');
  const [findingSeverity, setFindingSeverity] = useState<SecuritySeverity | undefined>();
  const [findingDisposition, setFindingDisposition] = useState<SecurityDisposition | undefined>();
  const [findingSort, setFindingSort] = useState<FindingSort>('lastSeenDesc');

  const [selectedFindingId, setSelectedFindingId] = useState<number | null>(null);
  const [starting, setStarting] = useState(false);
  const [stopping, setStopping] = useState(false);
  const [stopRequested, setStopRequested] = useState(false);
  const [archiving, setArchiving] = useState(false);
  const [archiveStatus, setArchiveStatus] = useState<SecurityScanFinishStatus | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);
  const [approvals, setApprovals] = useState<SessionApproval[]>([]);
  const [approvalRefreshes, setApprovalRefreshes] = useState(0);
  const [decidingApprovals, setDecidingApprovals] = useState<ReadonlySet<string>>(new Set());
  const [approvalError, setApprovalError] = useState<string | null>(null);
  const autoApprovedRef = useRef<Set<string>>(new Set());
  const decidingApprovalsRef = useRef<Set<string>>(new Set());
  const resolvedApprovalIdsRef = useRef<Set<string>>(new Set());
  const onAutoApproveSaveError = useCallback(() => {
    message.error(approvalCopy.failed);
  }, [approvalCopy]);
  // Shared scan visibility and launch-state flags do not grant control of the actor's session.
  const controlsAvailable = !!session && scan?.id === validId && scan.actorUserId === session.userId
    && scan.launchState !== 'UNKNOWN';
  const active = useRef(false);
  useLayoutEffect(() => {
    active.current = true;
    return () => { active.current = false; };
  }, []);
  const canAct = useCallback(() => active.current && controlsAvailable && session.epoch === getSessionEpoch(), [controlsAvailable, session]);
  const canArchive = controlsAvailable && !isTerminalScanStatus(scan.status) && !scan.canStop;
  const scanSessionId = controlsAvailable ? scan.aiSessionId : null;
  const policy = useAutoApprovePolicy(onAutoApproveSaveError, !!scanSessionId && !loadError && !loading, scanSessionId);
  const { policy: autoApprove, version: approvalVersion, isCurrent: policyCurrent, reload: reloadPolicy } = policy;
  const currentSession = useRef(scanSessionId);
  useLayoutEffect(() => { currentSession.current = scanSessionId; }, [scanSessionId]);

  const scanReqRef = useRef(0);
  const findingsReqRef = useRef(0);
  const approvalsReqRef = useRef(0);

  const loadScan = useCallback(
    async (quiet = false) => {
      const req = ++scanReqRef.current;
      if (!quiet) {
        setLoading(true);
        setLoadError(null);
      }
      try {
        const res = await getSecurityScan(validId);
        if (req !== scanReqRef.current) return;
        if (res.code === 200 && res.data?.id === validId) {
          setScan(res.data);
          setNotFound(false);
          setLoadError(null);
          if (isTerminalScanStatus(res.data.status)) {
            setStopRequested(false);
          }
        } else {
          if (res.code === 200) setScan(null);
          if (res.code === 404) setNotFound(true);
          setLoadError(res.message || t('security.scans.detailFetchFailed'));
        }
      } catch (err: unknown) {
        if (req !== scanReqRef.current) return;
        const status = (err as { response?: { status?: number } })?.response?.status;
        if (status === 404) setNotFound(true);
        setLoadError(securityRequestError(err, t('security.scans.detailFetchFailed')));
      } finally {
        if (req === scanReqRef.current && !quiet) setLoading(false);
      }
    },
    [validId, t],
  );

  const loadFindings = useCallback(
    async (quiet = false) => {
      const req = ++findingsReqRef.current;
      if (!quiet) setFindingsLoading(true);
      setFindingsError(false);
      try {
        const res = await getSecurityFindings({
          scanId: validId,
          keyword: findingKeyword.trim() || undefined,
          severity: findingSeverity,
          status: findingDisposition,
          page: findingsPage,
          size: findingsPageSize,
        });
        if (req !== findingsReqRef.current) return;
        if (res.code === 200 && res.data) {
          setFindings(res.data.items ?? []);
          setFindingsTotal(res.data.total ?? 0);
        } else {
          setFindingsError(true);
        }
      } catch {
        if (req === findingsReqRef.current) setFindingsError(true);
      } finally {
        if (req === findingsReqRef.current && !quiet) setFindingsLoading(false);
      }
    },
    [validId, findingsPage, findingsPageSize, findingKeyword, findingSeverity, findingDisposition],
  );

  useEffect(() => {
    const timer = window.setTimeout(() => {
      setFindingKeyword(findingKeywordInput.trim());
      setFindingsPage(0);
    }, 300);
    return () => window.clearTimeout(timer);
  }, [findingKeywordInput]);

  const loadApprovals = useCallback(async () => {
    if (!scanSessionId || !canAct()) {
      setApprovals([]);
      setApprovalError(null);
      return;
    }
    const req = ++approvalsReqRef.current;
    try {
      const res = await getSessionApprovals(scanSessionId, true);
      if (req !== approvalsReqRef.current || !canAct()) return;
      if (res.code === 200) {
        const resolved = resolvedApprovalIdsRef.current;
        setApprovals((res.data ?? []).filter(item => !resolved.has(item.id)));
        setApprovalError(null);
      } else if (res.code === 403 || res.code === 404) {
        // Viewing another account's scan is allowed; personal approvals are not.
        setApprovals([]);
        setApprovalError(null);
      } else {
        setApprovalError(res.message || t('common.error'));
      }
    } catch (error) {
      if (req !== approvalsReqRef.current || !canAct()) return;
      const status = (error as { response?: { status?: number } })?.response?.status;
      if (status === 403 || status === 404) {
        setApprovals([]);
        setApprovalError(null);
        return;
      }
      setApprovalError(t('common.error'));
    }
  }, [canAct, scanSessionId, t]);

  const decideApproval = useCallback(async (
    taskId: string,
    decision: 'approved' | 'rejected',
    automatic?: { version: number },
  ) => {
    const current = () => canAct() && currentSession.current === scanSessionId;
    if (!current() || !scanSessionId || decidingApprovalsRef.current.has(taskId)) return;
    decidingApprovalsRef.current.add(taskId);
    setDecidingApprovals(new Set(decidingApprovalsRef.current));
    setApprovalError(null);
    try {
      const res = automatic ? await confirmAutoApproval(scanSessionId, taskId, automatic.version)
        : decision === 'approved'
        ? await approveExecution(taskId)
        : await rejectExecution(taskId);
      if (!current()) return;
      if (res.code === 200) {
        resolvedApprovalIdsRef.current.add(taskId);
        setApprovals(previous => previous.filter(item => item.id !== taskId));
        if (!automatic) {
          message.success(t(decision === 'approved' ? 'chat.executionConfirmed' : 'chat.executionCancelled'));
        }
        void loadScan(true);
      } else if (!automatic && res.code === 409) {
        // Another page/tab already made the same personal decision.
        resolvedApprovalIdsRef.current.add(taskId);
        setApprovals(previous => previous.filter(item => item.id !== taskId));
      } else {
        if (automatic) reloadPolicy();
        setApprovalError(res.message || t('common.error'));
      }
    } catch {
      if (current()) {
        if (automatic) reloadPolicy();
        setApprovalError(t('common.error'));
      }
    } finally {
      if (current()) {
        decidingApprovalsRef.current.delete(taskId);
        setDecidingApprovals(new Set(decidingApprovalsRef.current));
        void loadApprovals();
      }
    }
  }, [canAct, scanSessionId, loadApprovals, loadScan, reloadPolicy, t]);

  useEffect(() => {
    const reqRef = scanReqRef;
    void loadScan();
    return () => {
      ++reqRef.current;
    };
  }, [loadScan]);

  useEffect(() => {
    const reqRef = findingsReqRef;
    void loadFindings();
    return () => {
      ++reqRef.current;
    };
  }, [loadFindings]);

  const shouldPoll =
    scan != null &&
    !isTerminalScanStatus(scan.status) &&
    scan.launchState !== 'NOT_STARTED' &&
    scan.launchState !== 'UNKNOWN';

  useEffect(() => {
    if (!shouldPoll) return undefined;
    const timer = window.setInterval(() => {
      if (document.visibilityState === 'hidden') return;
      void loadScan(true);
      void loadFindings(true);
    }, 5000);
    return () => window.clearInterval(timer);
  }, [shouldPoll, loadScan, loadFindings]);

  useEffect(() => {
    ++approvalsReqRef.current;
    autoApprovedRef.current.clear();
    decidingApprovalsRef.current.clear();
    resolvedApprovalIdsRef.current.clear();
    setApprovals([]);
    setDecidingApprovals(new Set());
    setApprovalError(null);
  }, [scanSessionId]);

  useEffect(() => {
    void loadApprovals();
    if (!scanSessionId) return undefined;
    const timer = window.setInterval(() => {
      if (document.visibilityState === 'hidden') return;
      void loadApprovals();
    }, shouldPoll ? 5000 : 15000);
    return () => window.clearInterval(timer);
  }, [loadApprovals, shouldPoll, scanSessionId]);

  useEffect(() => {
    if (!scanSessionId || !shouldPoll || loading || starting || stopping || archiving) return;
    const onVisible = async () => {
      if (document.hidden || !canAct()) return;
      // Recheck both the active attempt and its waiting tasks alongside the policy on tab return.
      setApprovalRefreshes(count => count + 1);
      await Promise.all([loadScan(true), loadApprovals()]);
      if (active.current) setApprovalRefreshes(count => count - 1);
    };
    document.addEventListener('visibilitychange', onVisible);
    return () => document.removeEventListener('visibilitychange', onVisible);
  }, [canAct, loadScan, loadApprovals, shouldPoll, scanSessionId, loading, starting, stopping, archiving]);

  useEffect(() => {
    if (!scanSessionId || !shouldPoll || !canAct() || document.hidden || approvalRefreshes
      || starting || stopping || stopRequested || archiving
      || (scan.status !== 'RUNNING' && scan.status !== 'WAITING') || approvalError || approvalVersion == null
      || !policyCurrent() || !autoApprove.enabled || autoApprove.mode !== 'frontend') return;
    const allowed = new Set<string>(autoApprove.levels);
    for (const approval of approvals) {
      if (!pageApprovalCandidate(approval, scanSessionId, allowed)) continue;
      if (autoApprovedRef.current.has(approval.id) || decidingApprovalsRef.current.has(approval.id)) continue;
      autoApprovedRef.current.add(approval.id);
      void decideApproval(approval.id, 'approved', { version: approvalVersion });
    }
  }, [approvals, autoApprove, scanSessionId, approvalVersion, policyCurrent, decideApproval, shouldPoll, scan,
    canAct, approvalRefreshes, starting, stopping, stopRequested, archiving, approvalError]);

  const handleCopyLink = async () => {
    try {
      await navigator.clipboard.writeText(window.location.href);
      void message.success(t('security.invest.linkCopied'));
    } catch {
      void message.warning(t('security.invest.copyLinkFailed'));
    }
  };

  const handleStart = async (failedRun?: string) => {
    if (!canAct() || !scan || starting) return;
    if (failedRun ? !scan.canResume || scan.aiRunId !== failedRun || scan.status !== 'FAILED' : !scan.canStart) return;
    const request = ++scanReqRef.current;
    setStarting(true);
    setActionError(null);
    try {
      const res = await (failedRun ? resumeSecurityScan(scan.id, failedRun) : startSecurityScan(scan.id));
      if (request !== scanReqRef.current || !canAct()) return;
      if (res.code === 200 && res.data?.id === validId) {
        setScan(res.data);
      } else {
        setActionError(res.message || t('security.invest.detail.startFailed'));
      }
    } catch (err) {
      if (request === scanReqRef.current && canAct()) {
        setActionError(securityRequestError(err, t('security.invest.detail.startFailed')));
        if (failedRun) void loadScan();
      }
    } finally {
      setStarting(false);
    }
  };

  const handleStop = async () => {
    if (!canAct() || !scan?.canStop || stopping) return;
    const request = ++scanReqRef.current;
    setStopping(true);
    setActionError(null);
    try {
      const res = await stopSecurityScan(scan.id);
      if (request !== scanReqRef.current) return;
      if (res.code === 200 && res.data?.id === validId) {
        setScan(res.data);
        if (!isTerminalScanStatus(res.data.status)) {
          setStopRequested(true);
        }
      } else {
        setActionError(res.message || t('security.invest.detail.stopFailed'));
      }
    } catch (err) {
      setActionError(securityRequestError(err, t('security.invest.detail.stopFailed')));
    } finally {
      setStopping(false);
    }
  };

  const handleArchiveRecord = async () => {
    if (!canAct() || !canArchive || !archiveStatus || archiving) return;
    const request = ++scanReqRef.current;
    setArchiving(true);
    setActionError(null);
    try {
      const res = await finishSecurityScan(scan.id, archiveStatus);
      if (request !== scanReqRef.current) return;
      if (res.code === 200 && res.data?.id === validId) {
        setScan(res.data);
      } else {
        setActionError(res.message || t('security.invest.detail.archiveFailed'));
      }
    } catch (err) {
      setActionError(securityRequestError(err, t('security.invest.detail.archiveFailed')));
    } finally {
      setArchiving(false);
      setArchiveStatus(null);
    }
  };

  const visibleApprovals = approvals.filter(approval => {
    if (!scanSessionId) return false;
    if (!scan || !isTerminalScanStatus(scan.status)) return true;
    if (approval.source === 'security_script') return true;
    // Both timestamps come from the server. An undated or pre-finish approval is
    // not evidence of a follow-up command, especially after cancellation.
    const finishedAt = scan.finishedAt && Date.parse(scan.finishedAt.replace(' ', 'T'));
    const createdAt = approval.createdAt && Date.parse(approval.createdAt.replace(' ', 'T'));
    return typeof finishedAt === 'number' && typeof createdAt === 'number' && createdAt > finishedAt;
  });

  const findingFilterActive = Boolean(
    findingKeyword.trim() || findingSeverity || findingDisposition,
  );
  const resetFindingFilters = () => {
    setFindingKeywordInput('');
    setFindingKeyword('');
    setFindingSeverity(undefined);
    setFindingDisposition(undefined);
    setFindingSort('lastSeenDesc');
    setFindingsPage(0);
  };
  const scanFindingsEmptyKind: FindingEmptyKind = findingFilterActive
    ? 'filtered'
    : scan?.launchState === 'NOT_STARTED'
      ? 'never'
      : scan && !isTerminalScanStatus(scan.status)
        ? 'running'
        : 'zeroRisk';

  const statusMeta = scan
    ? resolveScanStatusPresentation(
        {
          status: scan.status,
          launchState: scan.launchState,
          findingCount: scan.findingCount,
        },
        { expandZeroFindingsCompleted: true },
      )
    : null;

  const objective = scan ? extractScanSnapshotText(scan, 'objective') : null;
  const scope = scan ? extractScanSnapshotText(scan, 'scope') : null;
  const definition = scan?.definitionSnapshot as { agentDisplayName?: unknown; agentKey?: unknown } | null | undefined;
  const investigationAgent = typeof definition?.agentDisplayName === 'string' ? definition.agentDisplayName
    : typeof definition?.agentKey === 'string' ? definition.agentKey : null;
  return (
    <PageShell
      title={t('security.invest.detail.pageTitle', { id: validId })}
      icon={<SafetyCertificateOutlined />}
      extra={
        <Space wrap>
          <Button icon={<ArrowLeftOutlined />} onClick={() => navigate(securityCenterPath({ tab: 'scans' }))}>
            {t('security.invest.backToSecurity')}
          </Button>
          <Button
            icon={<ReloadOutlined />}
            loading={loading}
            onClick={() => {
              void loadScan();
              void loadFindings();
            }}
          >
            {t('common.refresh')}
          </Button>
        </Space>
      }
    >
      <div className="security-console security-scan-detail" data-testid={`security-scan-detail-${validId}`}>
        {loading && !scan && (
          <div className="security-scan-loading"><Spin /></div>
        )}

        {loadError && (
          <Alert
            type={notFound ? 'warning' : 'error'}
            showIcon
            title={loadError}
            action={
              !notFound ? (
                <Button size="small" onClick={() => void loadScan()}>
                  {t('common.retry')}
                </Button>
              ) : undefined
            }
          />
        )}

        {actionError && <Alert type="error" showIcon title={actionError} />}

        {scan && statusMeta && (
          <>
            <section className="security-scan-hero" data-tone={statusMeta.tone} aria-label={t('security.invest.detail.pageTitle', { id: scan.id })}>
              <div className="security-scan-hero-main">
                <div className="security-scan-hero-eyebrow">
                  <Tag color={statusMeta.tagColor}>{t(statusMeta.labelKey)}</Tag>
                  <Tag color={scan.scanType === 'SCHEDULED' ? 'purple' : 'blue'}>
                    {t(`security.scanType.${scan.scanType}`)}
                  </Tag>
                  {controlsAvailable && <ScanApprovalControl key={scanSessionId} approvals={policy}
                    disabled={isTerminalScanStatus(scan.status) || stopping || stopRequested || archiving} />}
                </div>
                <h2 className="security-scan-hero-title">
                  {objective || t('security.invest.detail.noObjective')}
                </h2>
                <p className="security-scan-hero-desc">{t(statusMeta.descKey)}</p>
                <div className="security-scan-hero-meta">
                  <span>{t('security.scans.createdAt')} {formatTime(scan.createdAt, t('security.scans.never'))}</span>
                  {scan.finishedAt && (
                    <span>{t('security.scans.finishedAt')} {formatTime(scan.finishedAt, t('security.scans.never'))}</span>
                  )}
                  {investigationAgent && (
                    <span>{t('security.invest.launch.agentLabel')} {investigationAgent}</span>
                  )}
                  <span>{t('security.invest.detail.updatedAt')} {formatTime(scan.updatedAt, t('security.scans.never'))}</span>
                </div>
              </div>

              <div className="security-scan-hero-actions">
                {scan.scheduledTaskId != null && scan.scheduledTaskId > 0 && (
                  <Button href={scheduleHistoryPath(scan.scheduledTaskId, { scanId: scan.id })}>{t('scheduled.occurrence.title')}</Button>
                )}
                {controlsAvailable && scan.canStart && (
                  <Popconfirm
                    title={t('security.invest.detail.startConfirmTitle')}
                    description={t('security.invest.detail.startExplain')}
                    okText={t('security.invest.detail.startConfirmOk')}
                    cancelText={t('common.cancel')}
                    onConfirm={() => void handleStart()}
                  >
                    <Button icon={<PlayCircleOutlined />} loading={starting} data-testid="security-scan-start-btn">
                      {t('security.invest.detail.startButton')}
                    </Button>
                  </Popconfirm>
                )}

                {controlsAvailable && <Button
                  type={scan.status === 'WAITING' ? 'primary' : 'default'}
                  icon={<MessageOutlined />}
                  onClick={() => navigate(securityScanChatPath(scan.aiSessionId))}
                >
                  {scan.status === 'WAITING'
                    ? t('security.invest.detail.handleWaitingCta')
                    : t('security.invest.detail.openChat')}
                </Button>}

                {controlsAvailable && scan.canStop && (
                  <Popconfirm
                    title={t('security.invest.detail.stopConfirmTitle')}
                    description={t('security.invest.detail.stopWarning')}
                    okText={t('security.invest.detail.stopConfirmOk')}
                    cancelText={t('common.cancel')}
                    onConfirm={() => void handleStop()}
                  >
                    <Button danger icon={<StopOutlined />} loading={stopping} data-testid="security-scan-stop-btn">
                      {t('security.invest.detail.stopButton')}
                    </Button>
                  </Popconfirm>
                )}

                <Dropdown
                  trigger={['click']}
                  menu={{
                    items: [
                      {
                        key: 'copy-link',
                        label: t('security.invest.copyLink'),
                        onClick: () => void handleCopyLink(),
                      },
                      ...(canArchive
                        ? [
                            { type: 'divider' as const },
                            {
                              key: 'COMPLETED',
                              label: t('security.invest.detail.archiveCompleted'),
                              onClick: () => setArchiveStatus('COMPLETED'),
                            },
                            {
                              key: 'CANCELLED',
                              danger: true,
                              label: t('security.invest.detail.archiveCancelled'),
                              onClick: () => setArchiveStatus('CANCELLED'),
                            },
                          ]
                        : []),
                    ],
                  }}
                >
                  <Button icon={<MoreOutlined />} loading={archiving} aria-label={t('security.invest.detail.moreActions')}>
                    {t('security.invest.detail.moreActions')}
                  </Button>
                </Dropdown>
              </div>
            </section>

            <section className="security-panel">
              <h2 className="security-panel-title">{t('security.invest.detail.aiSummary')}</h2>
              <Typography.Paragraph style={{ whiteSpace: 'pre-wrap', overflowWrap: 'anywhere' }}>
                {scan.aiSummary || t('security.invest.detail.noAiSummary')}
              </Typography.Paragraph>
              <InvestigationEdits key={scan.id} scanId={scan.id} version={scan.version} />
            </section>

            {scan.status === 'WAITING' && visibleApprovals.length === 0 && (
              <Alert
                type="warning"
                showIcon
                title={scanWaitingText(t, scan.waiting) ?? t('security.invest.detail.waitingDefaultSummary')}
              />
            )}

            {controlsAvailable && approvalError && (
              <Alert type="error" showIcon title={approvalError} />
            )}

            {controlsAvailable && visibleApprovals.length > 0 && (
              <section className="security-panel security-approval-panel" aria-label={t('components.approval.needConfirm')}>
                <header className="security-panel-head">
                  <div>
                    <span className="security-kicker">{t('security.console.riskKicker')}</span>
                    <h2 className="security-panel-title">{t('components.approval.needConfirm')}</h2>
                  </div>
                  <span className="security-panel-count">{visibleApprovals.length}</span>
                </header>
                <div className="security-panel-body">
                  {visibleApprovals.map((approval) => (
                    <div className="security-approval-card" key={approval.id}>
                      <ApprovalCard
                        approval={toApprovalRequest(approval)}
                        onApprove={taskId => void decideApproval(taskId, 'approved')}
                        onReject={taskId => void decideApproval(taskId, 'rejected')}
                        loading={decidingApprovals.has(approval.id)}
                      />
                    </div>
                  ))}
                </div>
              </section>
            )}

            {controlsAvailable && scan.status === 'FAILED' && scan.canResume && scan.aiRunId && (
              <Alert
                className="security-scan-retry"
                type="warning"
                showIcon
                title={t('security.invest.detail.resumeTitle')}
                description={t('security.invest.detail.resumeDesc')}
                action={<Button icon={<PlayCircleOutlined aria-hidden />} loading={starting}
                  onClick={() => { if (scan.aiRunId) void handleStart(scan.aiRunId); }}>
                  {t('security.invest.detail.resumeButton')}
                </Button>}
              />
            )}

            {(stopRequested || ((scan.inFlightTasks ?? 0) > 0 && !isTerminalScanStatus(scan.status))) && (
              <Alert
                type="warning"
                showIcon
                title={
                  (scan.inFlightTasks ?? 0) > 0
                    ? t('security.invest.detail.inFlightWarning', { count: scan.inFlightTasks })
                    : t('security.invest.detail.stoppingPending')
                }
                description={t('security.invest.detail.inFlightHint')}
              />
            )}

            <ScanMetrics scan={scan} findingsTotal={findingsTotal} />

            <div className="security-scan-layout">
              <div className="security-scan-main">
                <section className="security-panel">
                  <header className="security-panel-head">
                    <div>
                      <span className="security-kicker">{t('security.console.riskKicker')}</span>
                      <h2 className="security-panel-title">{t('security.invest.detail.findingsCardTitle')}</h2>
                    </div>
                    <span className="security-panel-count">
                      {t('security.console.records', { count: findingsTotal })}
                    </span>
                  </header>
                  <div className="security-panel-body">
                    {findingsError && (
                      <Alert
                        type="error"
                        showIcon
                        style={{ marginBottom: 12 }}
                        title={t('security.list.fetchFailed')}
                        action={
                          <Button size="small" onClick={() => void loadFindings()}>
                            {t('common.retry')}
                          </Button>
                        }
                      />
                    )}
                    {!findingsLoading && findings.length === 0 && !findingFilterActive ? (
                      scan.launchState === 'UNKNOWN' ? (
                        <Alert type="warning" showIcon title={t('security.invest.status.desc.UNKNOWN')} />
                      ) : scan.launchState === 'NOT_STARTED' ? (
                        <Alert type="info" showIcon title={t('security.invest.detail.zeroFindingsNotStarted')} />
                      ) : !isTerminalScanStatus(scan.status) ? (
                        <Alert type="info" showIcon title={t('security.invest.detail.zeroFindingsRunning')} />
                      ) : (
                        <Alert
                          type="success"
                          showIcon
                          title={t('security.invest.detail.zeroFindingsCompletedTitle')}
                          description={t('security.invest.detail.zeroFindingsScopeNote')}
                        />
                      )
                    ) : (
                      <FindingList
                        findings={findings}
                        loading={findingsLoading}
                        page={findingsPage}
                        pageSize={findingsPageSize}
                        total={findingsTotal}
                        onPageChange={(nextPage, nextSize) => {
                          setFindingsPage(nextPage);
                          setFindingsPageSize(nextSize);
                        }}
                        onOpen={(f) => setSelectedFindingId(f.id)}
                        showFilters
                        emptyKind={scanFindingsEmptyKind}
                        keyword={findingKeywordInput}
                        onKeywordChange={setFindingKeywordInput}
                        severity={findingSeverity}
                        onSeverityChange={(value) => {
                          setFindingSeverity(value);
                          setFindingsPage(0);
                        }}
                        disposition={findingDisposition}
                        onDispositionChange={(value) => {
                          setFindingDisposition(value);
                          setFindingsPage(0);
                        }}
                        sort={findingSort}
                        onSortChange={setFindingSort}
                        onResetFilters={resetFindingFilters}
                      />
                    )}
                  </div>
                </section>

                <section className="security-panel security-panel-reports">
                  <SecurityScanReports
                    scanId={scan.id}
                    scanStatus={scan.status}
                    launchState={scan.launchState}
                    findingCount={scan.findingCount}
                    observationCount={scan.observationCount}
                  />
                </section>
              </div>

              <aside className="security-scan-side">
                <section className="security-panel">
                  <header className="security-panel-head">
                    <h2 className="security-panel-title">{t('security.invest.detail.scopeCardTitle')}</h2>
                  </header>
                  <div className="security-panel-body">
                    <dl className="security-scan-facts">
                      <div>
                        <dt>{t('security.invest.detail.scope')}</dt>
                        <dd>{scope || t('security.invest.detail.defaultScope')}</dd>
                      </div>
                      <div>
                        <dt>{t('security.invest.launch.agentLabel')}</dt>
                        <dd>{investigationAgent || t('security.invest.launch.agentNotRecorded')}</dd>
                      </div>
                      <div>
                        <dt>{t('security.invest.detail.coverageLabel')}</dt>
                        <dd>{t('security.invest.detail.honestCoverage')}</dd>
                      </div>
                    </dl>
                  </div>
                </section>

                <ScanTargets scan={scan} />
              </aside>
            </div>
          </>
        )}
      </div>

      <Modal
        open={canArchive && archiveStatus !== null}
        title={archiveStatus === 'COMPLETED'
          ? t('security.invest.detail.archiveCompleted')
          : t('security.invest.detail.archiveCancelled')}
        okText={t('common.confirm')}
        cancelText={t('common.cancel')}
        confirmLoading={archiving}
        onOk={() => void handleArchiveRecord()}
        onCancel={() => setArchiveStatus(null)}
      >
        {t('security.invest.detail.archiveConfirmDesc')}
      </Modal>

      <FindingDetail
        key={selectedFindingId ?? 'closed'}
        findingId={selectedFindingId}
        open={selectedFindingId !== null}
        onClose={() => setSelectedFindingId(null)}
        onChanged={() => {
          void loadFindings(true);
          void loadScan(true);
        }}
        onAddToChat={(fid, title) => navigate(securityFindingChatPath(fid, title))}
      />
    </PageShell>
  );
}

function ScanMetrics({ scan, findingsTotal }: { scan: SecurityScan; findingsTotal: number }) {
  const { t } = useTranslation();
  const targetStats = useMemo(() => {
    const list = scan.targets;
    let completed = 0;
    let running = 0;
    let waiting = 0;
    let failed = 0;
    for (const target of list) {
      if (target.state === 'COMPLETED') completed += 1;
      else if (target.state === 'RUNNING') running += 1;
      else if (target.state === 'WAITING') waiting += 1;
      else if (target.state === 'FAILED') failed += 1;
    }
    return { total: list.length, completed, running, waiting, failed };
  }, [scan.targets]);

  return (
    <section className="security-scan-metrics" aria-label={t('security.invest.detail.scopeCardTitle')}>
      <div className="security-scan-metric">
        <span>{t('security.invest.detail.coverageLabel')}</span>
        <strong>{t('security.invest.detail.targetProgress', {
          completed: targetStats.completed,
          total: targetStats.total,
        })}</strong>
        <small>{t('security.invest.detail.targetProgressDetail', {
          running: targetStats.running,
          waiting: targetStats.waiting,
          failed: targetStats.failed,
        })}</small>
      </div>
      <div className="security-scan-metric" data-tone={findingsTotal > 0 ? 'hot' : 'cool'}>
        <span>{t('security.invest.detail.linkedFindings')}</span>
        <strong>{findingsTotal}</strong>
        <small>{t('security.invest.detail.linkedFindingsHint')}</small>
      </div>
      <div className="security-scan-metric">
        <span>{t('security.invest.detail.latestStep')}</span>
        <strong className="security-scan-metric-text">
          {scanStepText(t, scan.latestStep) ?? t('security.invest.detail.noLatestStep')}
        </strong>
        <small>{t('security.invest.detail.updatedAt')} {formatTime(scan.updatedAt, t('security.scans.never'))}</small>
      </div>
    </section>
  );
}

function ScanTargets({ scan }: { scan: SecurityScan }) {
  const { t } = useTranslation();
  const [showAllTargets, setShowAllTargets] = useState(false);
  const targetIdentityMap = useMemo(() => buildHostIdentityMap(scan.targets.map(targetToPeer)), [scan.targets]);
  const visibleTargets = showAllTargets ? scan.targets : scan.targets.slice(0, COLLAPSED_TARGETS_LIMIT);
  return (
    <section className="security-panel security-scan-target-panel">
      <header className="security-panel-head">
        <h2 className="security-panel-title">
          {t('security.invest.detail.targetsCardTitle', { count: scan.targets.length })}
        </h2>
      </header>
      <div className="security-panel-body">
        <ul className="security-scan-targets">
          {visibleTargets.map((target) => {
            const identity = targetIdentityMap.get(target.agentId);
            const snap = describeTargetSnapshot(target);
            return (
              <li key={`${target.agentId}:${target.generation ?? 'u'}`} className="security-scan-target">
                <div className="security-scan-target-host">
                  {identity ? <HostIdentity identity={identity} /> : <Typography.Text code>{target.agentId}</Typography.Text>}
                </div>
                <div className="security-scan-target-meta">
                  <Tag color={targetStateColor[target.state]}>
                    {t(`security.scanTargetState.${target.state}`)}
                  </Tag>
                  <span>
                    {snap.kind === 'missing'
                      ? t('security.invest.host.snapshotMissing')
                      : snap.kind === 'changed'
                        ? t('security.invest.host.snapshotChanged', { snapshot: snap.snapshotDisplay })
                        : t('security.invest.host.snapshotRecorded', { snapshot: snap.snapshotDisplay })}
                  </span>
                  <span>{t('security.scans.targetLastSeen')} {formatTime(target.lastSeenAt, t('security.scans.never'))}</span>
                </div>
              </li>
            );
          })}
        </ul>
        {scan.targets.length > COLLAPSED_TARGETS_LIMIT && (
          <Button type="link" size="small" onClick={() => setShowAllTargets((prev) => !prev)}>
            {showAllTargets
              ? t('security.invest.detail.collapseTargets')
              : t('security.invest.detail.expandAllTargets', { count: scan.targets.length })}
          </Button>
        )}
        <Collapse
          ghost
          size="small"
          className="security-scan-tech"
          items={[
            {
              key: 'tech',
              label: t('security.invest.host.techDetails'),
              children: (
                <ul>
                  {scan.targets.map((target) => (
                    <li key={`${target.agentId}:${target.generation ?? 'u'}`}>
                      <code>{target.agentId}</code> · {t('security.invest.host.generation')}: {target.generation ?? '—'}
                      {target.lastTaskId ? ` · task=${target.lastTaskId}` : ''}
                    </li>
                  ))}
                </ul>
              ),
            },
          ]}
        />
      </div>
    </section>
  );
}
