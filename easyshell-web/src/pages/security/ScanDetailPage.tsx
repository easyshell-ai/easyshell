import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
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
import { useNavigate, useParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import PageShell from '../../layouts/PageShell';
import {
  finishSecurityScan,
  getSecurityFindings,
  getSecurityScan,
  securityRequestError,
  startSecurityScan,
  stopSecurityScan,
  type SecurityFindingSummary,
  type SecurityScan,
  type SecurityScanFinishStatus,
  type SecurityScanTargetState,
} from '../../api/security';
import FindingDetail from './FindingDetail';
import FindingList from './FindingList';
import HostIdentity from './HostIdentity';
import SecurityScanReports from './SecurityScanReports';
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
} from './securityNavigation';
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

export default function ScanDetailPage() {
  const { scanId } = useParams<{ scanId: string }>();
  return <ScanDetail key={scanId} scanId={scanId} />;
}

function ScanDetail({ scanId }: { scanId?: string }) {
  const parsedId = Number(scanId);
  const validId = Number.isInteger(parsedId) && parsedId > 0 ? parsedId : null;

  const { t } = useTranslation();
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

  const [selectedFindingId, setSelectedFindingId] = useState<number | null>(null);
  const [starting, setStarting] = useState(false);
  const [stopping, setStopping] = useState(false);
  const [stopRequested, setStopRequested] = useState(false);
  const [archiving, setArchiving] = useState(false);
  const [actionError, setActionError] = useState<string | null>(null);
  const [showAllTargets, setShowAllTargets] = useState(false);

  const scanReqRef = useRef(0);
  const findingsReqRef = useRef(0);

  const loadScan = useCallback(
    async (quiet = false) => {
      if (validId == null) return;
      const req = ++scanReqRef.current;
      if (!quiet) {
        setLoading(true);
        setLoadError(null);
      }
      try {
        const res = await getSecurityScan(validId);
        if (req !== scanReqRef.current) return;
        if (res.code === 200 && res.data) {
          setScan(res.data);
          setNotFound(false);
          setLoadError(null);
          if (isTerminalScanStatus(res.data.status)) {
            setStopRequested(false);
          }
        } else if (res.code === 404) {
          setNotFound(true);
          setLoadError(res.message || t('security.scans.detailFetchFailed'));
        } else {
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
      if (validId == null) return;
      const req = ++findingsReqRef.current;
      if (!quiet) setFindingsLoading(true);
      setFindingsError(false);
      try {
        const res = await getSecurityFindings({
          scanId: validId,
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
    [validId, findingsPage, findingsPageSize],
  );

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

  const handleCopyLink = async () => {
    try {
      await navigator.clipboard.writeText(window.location.href);
      void message.success(t('security.invest.linkCopied'));
    } catch {
      void message.warning(t('security.invest.copyLinkFailed'));
    }
  };

  const handleStart = async () => {
    if (!scan || starting) return;
    const request = ++scanReqRef.current;
    setStarting(true);
    setActionError(null);
    try {
      const res = await startSecurityScan(scan.id);
      if (request !== scanReqRef.current) return;
      if (res.code === 200 && res.data) {
        setScan(res.data);
      } else {
        setActionError(res.message || t('security.invest.detail.startFailed'));
      }
    } catch (err) {
      setActionError(securityRequestError(err, t('security.invest.detail.startFailed')));
    } finally {
      setStarting(false);
    }
  };

  const handleStop = async () => {
    if (!scan || stopping) return;
    const request = ++scanReqRef.current;
    setStopping(true);
    setActionError(null);
    try {
      const res = await stopSecurityScan(scan.id);
      if (request !== scanReqRef.current) return;
      if (res.code === 200 && res.data) {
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

  const handleArchiveRecord = (status: SecurityScanFinishStatus) => {
    if (!scan || archiving) return;
    Modal.confirm({
      title:
        status === 'COMPLETED'
          ? t('security.invest.detail.archiveCompleted')
          : t('security.invest.detail.archiveCancelled'),
      content: t('security.invest.detail.archiveConfirmDesc'),
      okText: t('common.confirm'),
      cancelText: t('common.cancel'),
      onOk: async () => {
        const request = ++scanReqRef.current;
        setArchiving(true);
        setActionError(null);
        try {
          const res = await finishSecurityScan(scan.id, status);
          if (request !== scanReqRef.current) return;
          if (res.code === 200 && res.data) {
            setScan(res.data);
          } else {
            setActionError(res.message || t('security.invest.detail.archiveFailed'));
          }
        } catch (err) {
          setActionError(securityRequestError(err, t('security.invest.detail.archiveFailed')));
        } finally {
          setArchiving(false);
        }
      },
    });
  };

  const targetIdentityMap = useMemo(() => {
    if (!scan) return new Map();
    return buildHostIdentityMap(scan.targets.map(targetToPeer));
  }, [scan]);

  const targetStats = useMemo(() => {
    const list = scan?.targets ?? [];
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
  }, [scan]);

  if (validId == null) {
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
  const visibleTargets =
    scan == null
      ? []
      : showAllTargets
        ? scan.targets
        : scan.targets.slice(0, COLLAPSED_TARGETS_LIMIT);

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
                {scan.canStart && (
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

                <Button
                  type={scan.status === 'WAITING' ? 'primary' : 'default'}
                  icon={<MessageOutlined />}
                  onClick={() => navigate(securityScanChatPath(scan.aiSessionId))}
                >
                  {scan.status === 'WAITING'
                    ? t('security.invest.detail.handleWaitingCta')
                    : t('security.invest.detail.openChat')}
                </Button>

                {scan.canStop && (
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
                      ...(!isTerminalScanStatus(scan.status) && !scan.canStop
                        ? [
                            { type: 'divider' as const },
                            {
                              key: 'COMPLETED',
                              label: t('security.invest.detail.archiveCompleted'),
                              onClick: () => handleArchiveRecord('COMPLETED'),
                            },
                            {
                              key: 'CANCELLED',
                              danger: true,
                              label: t('security.invest.detail.archiveCancelled'),
                              onClick: () => handleArchiveRecord('CANCELLED'),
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

            {scan.status === 'WAITING' && (
              <Alert
                type="warning"
                showIcon
                title={scan.waitingSummary || t('security.invest.detail.waitingDefaultSummary')}
              />
            )}

            {scan.status === 'FAILED' && (
              <Alert
                type="warning"
                showIcon
                title={t('security.invest.detail.resumeTitle')}
                description={t('security.invest.detail.resumeDesc')}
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
                  {scan.latestStep || t('security.invest.detail.noLatestStep')}
                </strong>
                <small>{t('security.invest.detail.updatedAt')} {formatTime(scan.updatedAt, t('security.scans.never'))}</small>
              </div>
            </section>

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
                    {!findingsLoading && findings.length === 0 ? (
                      scan.launchState === 'NOT_STARTED' ? (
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

                <section className="security-panel">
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
              </aside>
            </div>
          </>
        )}
      </div>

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
