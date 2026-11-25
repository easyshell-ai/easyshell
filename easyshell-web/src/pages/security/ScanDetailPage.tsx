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
  Table,
  Tag,
  Typography,
  message,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  ArrowLeftOutlined,
  CopyOutlined,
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
  type SecurityScanTarget,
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
    setStarting(true);
    setActionError(null);
    try {
      const res = await startSecurityScan(scan.id);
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
    setStopping(true);
    setActionError(null);
    try {
      const res = await stopSecurityScan(scan.id);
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
        setArchiving(true);
        setActionError(null);
        try {
          const res = await finishSecurityScan(scan.id, status);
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

  const targetColumns: ColumnsType<SecurityScanTarget> = [
    {
      title: t('security.list.host'),
      key: 'host',
      render: (_: unknown, record) => {
        const resolved = targetIdentityMap.get(record.agentId);
        return resolved ? (
          <HostIdentity identity={resolved} />
        ) : (
          <Typography.Text code>{record.agentId}</Typography.Text>
        );
      },
    },
    {
      title: t('security.scans.targetState'),
      dataIndex: 'state',
      key: 'state',
      width: 120,
      render: (state: SecurityScanTargetState) => (
        <Tag color={targetStateColor[state]}>{t(`security.scanTargetState.${state}`)}</Tag>
      ),
    },
    {
      title: t('security.invest.detail.snapshotCol'),
      key: 'snapshot',
      render: (_: unknown, record) => {
        const snap = describeTargetSnapshot(record);
        if (snap.kind === 'missing') {
          return (
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              {t('security.invest.host.snapshotMissing')}
            </Typography.Text>
          );
        }
        if (snap.kind === 'changed') {
          return (
            <Typography.Text type="warning" style={{ fontSize: 12 }}>
              {t('security.invest.host.snapshotChanged', { snapshot: snap.snapshotDisplay })}
            </Typography.Text>
          );
        }
        return (
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {t('security.invest.host.snapshotRecorded', { snapshot: snap.snapshotDisplay })}
          </Typography.Text>
        );
      },
    },
    {
      title: t('security.scans.targetLastSeen'),
      dataIndex: 'lastSeenAt',
      key: 'lastSeenAt',
      width: 175,
      render: (val: string | null) => formatTime(val, t('security.scans.never')),
    },
  ];

  return (
    <PageShell
      title={t('security.invest.detail.pageTitle', { id: validId })}
      icon={<SafetyCertificateOutlined />}
      extra={
        <Space wrap>
          <Button
            icon={<ArrowLeftOutlined />}
            onClick={() => navigate(securityCenterPath({ tab: 'scans' }))}
          >
            {t('security.invest.backToSecurity')}
          </Button>
          <Button icon={<CopyOutlined />} onClick={() => void handleCopyLink()}>
            {t('security.invest.copyLink')}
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
      <div className="security-console" data-testid={`security-scan-detail-${validId}`}>
        {loading && !scan && (
          <div style={{ padding: 48, textAlign: 'center' }}>
            <Spin />
          </div>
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
            <section className="security-panel" style={{ padding: 16 }}>
              <div
                style={{
                  display: 'flex',
                  justifyContent: 'space-between',
                  alignItems: 'flex-start',
                  gap: 16,
                  flexWrap: 'wrap',
                }}
              >
                <Space orientation="vertical" size={6} style={{ flex: '1 1 360px' }}>
                  <Space size={8} wrap>
                    <Tag color={statusMeta.tagColor}>{t(statusMeta.labelKey)}</Tag>
                    <Tag color={scan.scanType === 'SCHEDULED' ? 'purple' : 'blue'}>
                      {t(`security.scanType.${scan.scanType}`)}
                    </Tag>
                    <Typography.Text type="secondary" style={{ fontSize: 13 }}>
                      {t('security.scans.createdAt')}:{' '}
                      {formatTime(scan.createdAt, t('security.scans.never'))}
                    </Typography.Text>
                    {scan.finishedAt && (
                      <Typography.Text type="secondary" style={{ fontSize: 13 }}>
                        {t('security.scans.finishedAt')}:{' '}
                        {formatTime(scan.finishedAt, t('security.scans.never'))}
                      </Typography.Text>
                    )}
                  </Space>
                  <Typography.Text>{t(statusMeta.descKey)}</Typography.Text>
                  {scan.status === 'WAITING' && (
                    <Alert
                      type="warning"
                      showIcon
                      title={
                        scan.waitingSummary || t('security.invest.detail.waitingDefaultSummary')
                      }
                    />
                  )}
                </Space>

                <Space wrap>
                  {scan.canStart && (
                    <Popconfirm
                      title={t('security.invest.detail.startConfirmTitle')}
                      description={t('security.invest.detail.startExplain')}
                      okText={t('security.invest.detail.startConfirmOk')}
                      cancelText={t('common.cancel')}
                      onConfirm={() => void handleStart()}
                    >
                      <Button
                        type="primary"
                        icon={<PlayCircleOutlined />}
                        loading={starting}
                        data-testid="security-scan-start-btn"
                      >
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
                      <Button
                        danger
                        icon={<StopOutlined />}
                        loading={stopping}
                        data-testid="security-scan-stop-btn"
                      >
                        {t('security.invest.detail.stopButton')}
                      </Button>
                    </Popconfirm>
                  )}

                  {!isTerminalScanStatus(scan.status) && (
                    <Dropdown
                      menu={{
                        items: [
                          {
                            key: 'COMPLETED',
                            label: t('security.invest.detail.archiveCompleted'),
                            onClick: () => handleArchiveRecord('COMPLETED'),
                          },
                          {
                            key: 'CANCELLED',
                            label: t('security.invest.detail.archiveCancelled'),
                            onClick: () => handleArchiveRecord('CANCELLED'),
                          },
                        ],
                      }}
                    >
                      <Button
                        icon={<MoreOutlined />}
                        loading={archiving}
                        aria-label={t('security.invest.detail.archiveMenu')}
                      >
                        {t('security.invest.detail.archiveMenu')}
                      </Button>
                    </Dropdown>
                  )}
                </Space>
              </div>

              {(stopRequested || (scan.inFlightTasks ?? 0) > 0) && (
                <div style={{ marginTop: 12 }}>
                  <Alert
                    type="warning"
                    showIcon
                    title={
                      (scan.inFlightTasks ?? 0) > 0
                        ? t('security.invest.detail.inFlightWarning', {
                            count: scan.inFlightTasks,
                          })
                        : t('security.invest.detail.stoppingPending')
                    }
                    description={t('security.invest.detail.inFlightHint')}
                  />
                </div>
              )}
            </section>

            <section className="security-panel" style={{ padding: 16 }}>
              <Typography.Title level={5} style={{ marginTop: 0 }}>
                {t('security.invest.detail.scopeCardTitle')}
              </Typography.Title>
              <div
                style={{
                  display: 'grid',
                  gridTemplateColumns: 'repeat(auto-fit, minmax(260px, 1fr))',
                  gap: 12,
                }}
              >
                <div>
                  <Typography.Text type="secondary">
                    {t('security.invest.detail.objective')}
                  </Typography.Text>
                  <Typography.Paragraph style={{ margin: '4px 0 0', whiteSpace: 'pre-wrap' }}>
                    {objective || t('security.invest.detail.noObjective')}
                  </Typography.Paragraph>
                </div>
                <div>
                  <Typography.Text type="secondary">
                    {t('security.invest.detail.scope')}
                  </Typography.Text>
                  <Typography.Paragraph style={{ margin: '4px 0 0', whiteSpace: 'pre-wrap' }}>
                    {scope || t('security.invest.detail.defaultScope')}
                  </Typography.Paragraph>
                </div>
                <div>
                  <Typography.Text type="secondary">
                    {t('security.invest.launch.agentLabel')}
                  </Typography.Text>
                  <Typography.Paragraph style={{ margin: '4px 0 0' }}>
                    {investigationAgent || t('security.invest.launch.agentNotRecorded')}
                  </Typography.Paragraph>
                </div>
                <div>
                  <Typography.Text type="secondary">
                    {t('security.invest.detail.coverageLabel')}
                  </Typography.Text>
                  <div style={{ marginTop: 4 }}>
                    <Typography.Text strong>
                      {t('security.invest.detail.targetProgress', {
                        completed: targetStats.completed,
                        total: targetStats.total,
                      })}
                    </Typography.Text>
                    <div>
                      <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                        {t('security.invest.detail.honestCoverage')}
                      </Typography.Text>
                    </div>
                  </div>
                </div>
                <div>
                  <Typography.Text type="secondary">
                    {t('security.invest.detail.latestStep')}
                  </Typography.Text>
                  <Typography.Paragraph style={{ margin: '4px 0 0' }}>
                    {scan.latestStep || t('security.invest.detail.noLatestStep')}
                  </Typography.Paragraph>
                </div>
              </div>
            </section>

            <section className="security-panel">
              <header className="security-panel-head">
                <h2 className="security-panel-title">
                  {t('security.invest.detail.targetsCardTitle', {
                    count: scan.targets.length,
                  })}
                </h2>
                {scan.targets.length > COLLAPSED_TARGETS_LIMIT && (
                  <Button
                    size="small"
                    type="link"
                    onClick={() => setShowAllTargets((prev) => !prev)}
                  >
                    {showAllTargets
                      ? t('security.invest.detail.collapseTargets')
                      : t('security.invest.detail.expandAllTargets', {
                          count: scan.targets.length,
                        })}
                  </Button>
                )}
              </header>
              <div style={{ padding: '0 14px 14px' }}>
                <Table<SecurityScanTarget>
                  size="small"
                  rowKey={(r) => `${r.agentId}:${r.generation ?? 'u'}`}
                  columns={targetColumns}
                  dataSource={visibleTargets}
                  pagination={false}
                />
                <Collapse
                  ghost
                  size="small"
                  style={{ marginTop: 8 }}
                  items={[
                    {
                      key: 'tech',
                      label: t('security.invest.host.techDetails'),
                      children: (
                        <ul style={{ margin: 0, paddingInlineStart: 20, fontSize: 12 }}>
                          {scan.targets.map((target) => (
                            <li key={`${target.agentId}:${target.generation ?? 'u'}`}>
                              <code>{target.agentId}</code> ·{' '}
                              {t('security.invest.host.generation')}: {target.generation ?? '—'}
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

            <section className="security-panel">
              <header className="security-panel-head">
                <h2 className="security-panel-title">
                  {t('security.invest.detail.findingsCardTitle')}
                </h2>
                <span className="security-panel-count">
                  {t('security.console.records', { count: findingsTotal })}
                </span>
              </header>
              <div style={{ padding: 14 }}>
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
                    <Alert
                      type="info"
                      showIcon
                      title={t('security.invest.detail.zeroFindingsNotStarted')}
                    />
                  ) : !isTerminalScanStatus(scan.status) ? (
                    <Alert
                      type="info"
                      showIcon
                      title={t('security.invest.detail.zeroFindingsRunning')}
                    />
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

            <section className="security-panel" style={{ padding: 16 }}>
              <SecurityScanReports
                scanId={scan.id}
                scanStatus={scan.status}
                launchState={scan.launchState}
                findingCount={scan.findingCount}
                observationCount={scan.observationCount}
              />
            </section>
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
