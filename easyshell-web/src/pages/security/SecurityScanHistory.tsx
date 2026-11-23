import { useCallback, useEffect, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Descriptions,
  Drawer,
  Pagination,
  Select,
  Space,
  Spin,
  Table,
  Tag,
  Typography,
  theme,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import { FilePdfOutlined, ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import {
  getSecurityFindings,
  getSecurityScan,
  getSecurityScanReports,
  getSecurityScans,
  securityRequestError,
  type SecurityDisposition,
  type SecurityFindingSummary,
  type SecurityReport,
  type SecurityScan,
  type SecurityScanStatus,
  type SecurityScanSummary,
  type SecurityScanTarget,
  type SecurityScanTargetState,
  type SecurityScanType,
  type SecuritySeverity,
} from '../../api/security';
import SecurityScanReports from './SecurityScanReports';
import { securityReportStatusColor } from './securityReportStatus';

const SCAN_STATUSES: SecurityScanStatus[] = [
  'PENDING',
  'RUNNING',
  'WAITING',
  'COMPLETED',
  'PARTIAL',
  'FAILED',
  'CANCELLED',
];

const scanStatusColor: Record<SecurityScanStatus, string> = {
  PENDING: 'default',
  RUNNING: 'processing',
  WAITING: 'gold',
  COMPLETED: 'green',
  PARTIAL: 'orange',
  FAILED: 'red',
  CANCELLED: 'default',
};

const scanTypeColor: Record<SecurityScanType, string> = {
  MANUAL: 'blue',
  SCHEDULED: 'purple',
};

const severityColor: Record<SecuritySeverity, string> = {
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

const targetStateColor: Record<SecurityScanTargetState, string> = {
  PENDING: 'default',
  RUNNING: 'processing',
  WAITING: 'gold',
  COMPLETED: 'green',
  FAILED: 'red',
  CANCELLED: 'default',
};

function formatTime(value: string | null, fallback: string): string {
  return value ? dayjs(value).format('YYYY-MM-DD HH:mm:ss') : fallback;
}

function statusTone(status: SecurityScanStatus): string {
  if (status === 'FAILED') return 'hot';
  if (status === 'PARTIAL' || status === 'WAITING') return 'warm';
  if (status === 'COMPLETED') return 'cool';
  if (status === 'RUNNING') return 'active';
  return 'neutral';
}

export interface SecurityScanHistoryProps {
  /** Opens the risk detail for a finding that belongs to the selected scan. */
  onOpenFinding: (findingId: number, scanId: number) => void;
  /** Switches to the risk tab filtered by this scan. */
  onOpenFindingsForScan: (scanId: number) => void;
  /** Set by the schedules tab to open one concrete scan. */
  requestedScanId?: number | null;
  onRequestedScanHandled?: () => void;
  /** Bumped after a manual scan is admitted so the history can refresh. */
  refreshToken?: number;
}

interface SecurityScanDetailDrawerProps {
  scanId: number | null;
  open: boolean;
  onClose: () => void;
  onOpenFinding: (findingId: number, scanId: number) => void;
  onOpenFindingsForScan: (scanId: number) => void;
}

function SecurityScanDetailDrawer({
  scanId,
  open,
  onClose,
  onOpenFinding,
  onOpenFindingsForScan,
}: SecurityScanDetailDrawerProps) {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const [scan, setScan] = useState<SecurityScan | null>(null);
  const [findings, setFindings] = useState<SecurityFindingSummary[]>([]);
  const [detailLoading, setDetailLoading] = useState(false);
  const [findingsLoading, setFindingsLoading] = useState(false);
  const [detailError, setDetailError] = useState<string | null>(null);
  const [findingsError, setFindingsError] = useState<string | null>(null);
  const detailRequestRef = useRef(0);
  const findingsRequestRef = useRef(0);

  const loadDetail = useCallback(() => {
    if (scanId == null) return;
    const request = ++detailRequestRef.current;
    setDetailLoading(true);
    setDetailError(null);
    getSecurityScan(scanId)
      .then((response) => {
        if (request !== detailRequestRef.current) return;
        if (response.code === 200 && response.data) setScan(response.data);
        else setDetailError(response.message || t('security.scans.detailFetchFailed'));
      })
      .catch((error: unknown) => {
        if (request !== detailRequestRef.current) return;
        setDetailError(securityRequestError(error, t('security.scans.detailFetchFailed')));
      })
      .finally(() => {
        if (request === detailRequestRef.current) setDetailLoading(false);
      });
  }, [scanId, t]);

  const loadFindings = useCallback(() => {
    if (scanId == null) return;
    const request = ++findingsRequestRef.current;
    setFindingsLoading(true);
    setFindingsError(null);
    getSecurityFindings({ scanId, page: 0, size: 50 })
      .then((response) => {
        if (request !== findingsRequestRef.current) return;
        if (response.code === 200 && response.data) setFindings(response.data.items ?? []);
        else setFindingsError(response.message || t('security.scans.findingsFetchFailed'));
      })
      .catch((error: unknown) => {
        if (request !== findingsRequestRef.current) return;
        setFindingsError(securityRequestError(error, t('security.scans.findingsFetchFailed')));
      })
      .finally(() => {
        if (request === findingsRequestRef.current) setFindingsLoading(false);
      });
  }, [scanId, t]);

  useEffect(() => {
    if (!open || scanId == null) return;
    const detailRef = detailRequestRef;
    const findingsRef = findingsRequestRef;
    setScan(null);
    setFindings([]);
    setDetailError(null);
    setFindingsError(null);
    loadDetail();
    loadFindings();
    return () => {
      ++detailRef.current;
      ++findingsRef.current;
    };
  }, [open, scanId, loadDetail, loadFindings]);

  const refresh = () => {
    loadDetail();
    loadFindings();
  };

  const targetColumns: ColumnsType<SecurityScanTarget> = [
    {
      title: t('security.scans.targetAgent'),
      dataIndex: 'agentId',
      key: 'agentId',
      render: (agentId: string) => <Typography.Text code>{agentId}</Typography.Text>,
    },
    {
      title: t('security.scans.targetGeneration'),
      dataIndex: 'generation',
      key: 'generation',
      width: 110,
      render: (generation: number | null) =>
        generation == null ? t('security.list.generationUnknown') : generation,
    },
    {
      title: t('security.scans.targetState'),
      dataIndex: 'state',
      key: 'state',
      width: 110,
      render: (state: SecurityScanTargetState) => (
        <Tag color={targetStateColor[state]}>{t(`security.scanTargetState.${state}`)}</Tag>
      ),
    },
    {
      title: t('security.scans.targetLastTask'),
      dataIndex: 'lastTaskId',
      key: 'lastTaskId',
      render: (taskId: string | null) =>
        taskId ? (
          <Typography.Text copyable={{ text: taskId }} style={{ fontSize: 12 }}>
            {taskId}
          </Typography.Text>
        ) : (
          t('security.scans.never')
        ),
    },
    {
      title: t('security.scans.targetLastSeen'),
      dataIndex: 'lastSeenAt',
      key: 'lastSeenAt',
      width: 170,
      render: (value: string | null) => formatTime(value, t('security.scans.never')),
    },
  ];

  const findingColumns: ColumnsType<SecurityFindingSummary> = [
    {
      title: t('security.list.title'),
      dataIndex: 'title',
      key: 'title',
      render: (title: string, record) => (
        <Button
          type="link"
          style={{ height: 'auto', padding: 0, textAlign: 'start', whiteSpace: 'normal' }}
          onClick={() => {
            if (scanId != null) onOpenFinding(record.id, scanId);
          }}
        >
          {title}
        </Button>
      ),
    },
    {
      title: t('security.filter.severity'),
      dataIndex: 'severity',
      key: 'severity',
      width: 92,
      render: (severity: SecuritySeverity) => (
        <Tag color={severityColor[severity]}>{t(`security.severity.${severity}`)}</Tag>
      ),
    },
    {
      title: t('security.filter.disposition'),
      dataIndex: 'disposition',
      key: 'disposition',
      width: 120,
      render: (disposition: SecurityDisposition) => (
        <Tag color={dispositionColor[disposition]}>
          {t(`security.disposition.${disposition}`)}
        </Tag>
      ),
    },
    {
      title: t('security.list.lastSeen'),
      dataIndex: 'lastSeenAt',
      key: 'lastSeenAt',
      width: 170,
      render: (value: string | null) => formatTime(value, t('security.scans.never')),
    },
  ];

  const title = scan
    ? `${t('security.scans.detailTitle')} · #${scan.id}`
    : t('security.scans.detailTitle');

  return (
    <Drawer
      open={open && scanId != null}
      onClose={onClose}
      title={title}
      width={820}
      destroyOnHidden
      extra={
        <Button icon={<ReloadOutlined />} onClick={refresh} loading={detailLoading || findingsLoading}>
          {t('security.scans.refresh')}
        </Button>
      }
    >
      <div data-testid="security-scan-detail">
        {detailLoading && !scan && (
          <div style={{ display: 'flex', justifyContent: 'center', padding: 48 }}>
            <Spin />
          </div>
        )}

        {detailError && (
          <Alert
            type="error"
            showIcon
            title={detailError}
            style={{ marginBottom: 16 }}
            action={
              <Button size="small" onClick={loadDetail}>
                {t('common.retry')}
              </Button>
            }
          />
        )}

        {scan && (
          <Space orientation="vertical" size="large" style={{ width: '100%' }}>
            <Descriptions size="small" column={2} bordered>
              <Descriptions.Item label={t('security.scans.scanType')}>
                <Tag color={scanTypeColor[scan.scanType]}>
                  {t(`security.scanType.${scan.scanType}`)}
                </Tag>
              </Descriptions.Item>
              <Descriptions.Item label={t('security.scan.status')}>
                <Tag color={scanStatusColor[scan.status]}>
                  {t(`security.scanStatus.${scan.status}`)}
                </Tag>
              </Descriptions.Item>
              <Descriptions.Item label={t('security.scans.coverage')}>
                {scan.coverage
                  ? t(`security.scans.coverageState.${scan.coverage}`, {
                      defaultValue: scan.coverage,
                    })
                  : t('security.scans.never')}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.scans.createdAt')}>
                {formatTime(scan.createdAt, t('security.scans.never'))}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.scans.startedAt')}>
                {formatTime(scan.startedAt, t('security.scans.never'))}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.scans.finishedAt')}>
                {formatTime(scan.finishedAt, t('security.scans.never'))}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.scans.targetCount')}>
                {scan.targets.length}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.scans.findingCount')}>
                {scan.findingCount}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.scans.observationCount')}>
                {scan.observationCount}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.scans.scheduledTask')}>
                {scan.scheduledTaskId ?? t('security.scans.never')}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.scans.occurrence')}>
                {scan.occurrenceId ? (
                  <Typography.Text copyable={{ text: scan.occurrenceId }} style={{ fontSize: 12 }}>
                    {scan.occurrenceId}
                  </Typography.Text>
                ) : (
                  t('security.scans.never')
                )}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.scans.reportState')}>
                {scan.reportState || t('security.scans.never')}
              </Descriptions.Item>
              <Descriptions.Item label={t('security.scans.notificationState')}>
                {scan.notificationState || t('security.scans.never')}
              </Descriptions.Item>
            </Descriptions>

            <SecurityScanReports scanId={scan.id} />

            <section>
              <Typography.Title level={5} style={{ marginTop: 0 }}>
                {t('security.scans.targets')}
              </Typography.Title>
              {scan.targets.length === 0 ? (
                <Typography.Text type="secondary">{t('security.scans.noTargets')}</Typography.Text>
              ) : (
                <Table<SecurityScanTarget>
                  size="small"
                  rowKey={(target) => `${target.agentId}:${target.generation ?? 'none'}`}
                  columns={targetColumns}
                  dataSource={scan.targets}
                  pagination={false}
                  scroll={{ x: 680 }}
                />
              )}
            </section>

            <section>
              <Space orientation="vertical" size="small" style={{ width: '100%' }}>
                <div style={{ display: 'flex', justifyContent: 'space-between', gap: 12 }}>
                  <Typography.Title level={5} style={{ margin: 0 }}>
                    {t('security.scans.relatedFindings')}
                  </Typography.Title>
                  <Button size="small" onClick={() => onOpenFindingsForScan(scan.id)}>
                    {t('security.scans.openFindingsForScan')}
                  </Button>
                </div>

                {findingsError && (
                  <Alert
                    type="error"
                    showIcon
                    title={findingsError}
                    action={
                      <Button size="small" onClick={loadFindings}>
                        {t('common.retry')}
                      </Button>
                    }
                  />
                )}

                {findingsLoading && findings.length === 0 ? (
                  <div style={{ display: 'flex', justifyContent: 'center', padding: 24 }}>
                    <Spin size="small" />
                  </div>
                ) : findings.length === 0 ? (
                  <Typography.Text type="secondary">
                    {t('security.scans.noRelatedFindings')}
                  </Typography.Text>
                ) : (
                  <div data-testid="security-scan-related-findings">
                    <Table<SecurityFindingSummary>
                      size="small"
                      rowKey="id"
                      columns={findingColumns}
                      dataSource={findings}
                      pagination={false}
                      scroll={{ x: 640 }}
                    />
                  </div>
                )}
              </Space>
            </section>

            <Typography.Text type="secondary" style={{ fontSize: 12, color: token.colorTextTertiary }}>
              {t('security.scans.detailHint')}
            </Typography.Text>
          </Space>
        )}
      </div>
    </Drawer>
  );
}

export default function SecurityScanHistory({
  onOpenFinding,
  onOpenFindingsForScan,
  requestedScanId,
  onRequestedScanHandled,
  refreshToken,
}: SecurityScanHistoryProps) {
  const { t } = useTranslation();
  const [items, setItems] = useState<SecurityScanSummary[]>([]);
  const [total, setTotal] = useState(0);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [status, setStatus] = useState<SecurityScanStatus | undefined>();
  const [page, setPage] = useState(0);
  const [pageSize, setPageSize] = useState(20);
  const [selectedScanId, setSelectedScanId] = useState<number | null>(null);
  const [showReportStatus, setShowReportStatus] = useState(false);
  const [reportSummaries, setReportSummaries] = useState<Record<number, SecurityReport | null>>({});
  const [reportSummariesLoading, setReportSummariesLoading] = useState(false);
  const requestRef = useRef(0);
  const reportSummariesRef = useRef(0);

  const loadScans = useCallback(() => {
    const request = ++requestRef.current;
    setLoading(true);
    setError(null);
    getSecurityScans({ status, page, size: pageSize })
      .then((response) => {
        if (request !== requestRef.current) return;
        if (response.code === 200 && response.data) {
          setItems(response.data.items ?? []);
          setTotal(response.data.total ?? 0);
        } else {
          setError(response.message || t('security.scans.fetchFailed'));
        }
      })
      .catch((requestError: unknown) => {
        if (request !== requestRef.current) return;
        setError(securityRequestError(requestError, t('security.scans.fetchFailed')));
      })
      .finally(() => {
        if (request === requestRef.current) setLoading(false);
      });
  }, [status, page, pageSize, t]);

  useEffect(() => {
    const scansRef = requestRef;
    loadScans();
    return () => {
      ++scansRef.current;
    };
  }, [loadScans, refreshToken]);

  const loadReportSummaries = useCallback(async () => {
    if (items.length === 0) {
      setReportSummaries({});
      return;
    }
    const request = ++reportSummariesRef.current;
    setReportSummariesLoading(true);
    try {
      const entries = await Promise.all(
        items.map(async (scan) => {
          try {
            const response = await getSecurityScanReports(scan.id);
            const values = response.code === 200 ? (response.data ?? []) : [];
            const latest = values.reduce<SecurityReport | null>(
              (current, candidate) =>
                current == null
                || candidate.reportVersion > current.reportVersion
                || (candidate.reportVersion === current.reportVersion && candidate.id > current.id)
                  ? candidate
                  : current,
              null,
            );
            return [scan.id, latest] as const;
          } catch {
            // A single unreadable report list never hides the other rows' real state.
            return [scan.id, null] as const;
          }
        }),
      );
      if (request !== reportSummariesRef.current) return;
      setReportSummaries(Object.fromEntries(entries));
    } finally {
      if (request === reportSummariesRef.current) setReportSummariesLoading(false);
    }
  }, [items]);

  useEffect(() => {
    if (!showReportStatus) return;
    const reportsRef = reportSummariesRef;
    void loadReportSummaries();
    return () => {
      ++reportsRef.current;
    };
  }, [showReportStatus, loadReportSummaries]);

  useEffect(() => {
    if (requestedScanId == null) return;
    setSelectedScanId(requestedScanId);
    onRequestedScanHandled?.();
  }, [requestedScanId, onRequestedScanHandled]);

  const openFinding = (findingId: number, scanId: number) => {
    setSelectedScanId(null);
    onOpenFinding(findingId, scanId);
  };

  const openFindingsForScan = (scanId: number) => {
    setSelectedScanId(null);
    onOpenFindingsForScan(scanId);
  };

  const openScan = (scanId: number) => setSelectedScanId(scanId);

  return (
    <div className="security-scan-history" data-testid="security-scan-history">
      <div className="security-run-toolbar">
        <Select
          aria-label={t('security.scans.filterStatus')}
          allowClear
          style={{ width: 172 }}
          placeholder={t('security.scans.filterStatus')}
          value={status}
          options={SCAN_STATUSES.map((value) => ({
            value,
            label: t(`security.scanStatus.${value}`),
          }))}
          onChange={(value: SecurityScanStatus | undefined) => {
            setStatus(value);
            setPage(0);
          }}
        />
        <Button icon={<ReloadOutlined />} onClick={loadScans} loading={loading}>
          {t('security.scans.refresh')}
        </Button>
        <Button
          icon={<FilePdfOutlined />}
          onClick={() => setShowReportStatus((value) => !value)}
          loading={showReportStatus && reportSummariesLoading}
          type={showReportStatus ? 'default' : 'dashed'}
        >
          {showReportStatus
            ? t('security.scans.hideReportStatus')
            : t('security.scans.showReportStatus')}
        </Button>
      </div>

      {error && (
        <Alert
          type="error"
          showIcon
          title={error}
          action={
            <Button size="small" onClick={loadScans}>
              {t('common.retry')}
            </Button>
          }
        />
      )}

      <section className="security-panel security-run-panel">
        <header className="security-panel-head">
          <div>
            <span className="security-kicker">{t('security.console.runKicker')}</span>
            <h2 className="security-panel-title">{t('security.console.runHistory')}</h2>
          </div>
          <span className="security-panel-count">
            {t('security.console.records', { count: total })}
          </span>
        </header>

        {loading && items.length === 0 ? (
          <div className="security-run-loading">
            <Spin size="small" />
          </div>
        ) : items.length === 0 ? (
          <div className="security-run-empty">
            <Typography.Text type="secondary">{t('security.scans.empty')}</Typography.Text>
          </div>
        ) : (
          <div className="security-timeline" aria-busy={loading}>
            {items.map((scan) => {
              const latest = reportSummaries[scan.id];
              return (
                <article
                  key={scan.id}
                  className="security-run"
                  data-status={scan.status}
                  data-testid={`security-scan-row-${scan.id}`}
                  data-tone={statusTone(scan.status)}
                  tabIndex={0}
                  onClick={() => openScan(scan.id)}
                  onKeyDown={(event) => {
                    if (event.key === 'Enter' || event.key === ' ') {
                      event.preventDefault();
                      openScan(scan.id);
                    }
                  }}
                >
                  <div className="security-run-marker" aria-hidden="true">
                    <i />
                  </div>
                  <div className="security-run-card">
                    <div className="security-run-head">
                      <button
                        type="button"
                        className="security-run-id"
                        onClick={(event) => {
                          event.stopPropagation();
                          openScan(scan.id);
                        }}
                      >
                        #{scan.id}
                      </button>
                      <Tag color={scanStatusColor[scan.status]}>
                        {t(`security.scanStatus.${scan.status}`)}
                      </Tag>
                      <Tag color={scanTypeColor[scan.scanType]}>
                        {t(`security.scanType.${scan.scanType}`)}
                      </Tag>
                      <time>{formatTime(scan.createdAt, t('security.scans.never'))}</time>
                      <Button
                        size="small"
                        type="link"
                        className="security-run-detail"
                        onClick={(event) => {
                          event.stopPropagation();
                          openScan(scan.id);
                        }}
                      >
                        {t('security.scans.viewDetail')}
                      </Button>
                    </div>
                    <div className="security-run-stats">
                      <div>
                        <span>{t('security.scans.targetCount')}</span>
                        <strong>{scan.targetCount}</strong>
                      </div>
                      <div>
                        <span>{t('security.scans.findingCount')}</span>
                        <strong>{scan.findingCount}</strong>
                      </div>
                      <div>
                        <span>{t('security.scans.finishedAt')}</span>
                        <strong>{formatTime(scan.finishedAt, t('security.scans.never'))}</strong>
                      </div>
                      {showReportStatus && (
                        <div className="security-run-report">
                          <span>{t('security.scans.latestReport')}</span>
                          {latest ? (
                            <span className="security-run-report-value">
                              <Tag color={securityReportStatusColor[latest.status] ?? 'default'}>
                                {t(`security.reports.status.${latest.status}`)}
                              </Tag>
                              <strong>v{latest.reportVersion}</strong>
                            </span>
                          ) : reportSummariesLoading ? (
                            <Spin size="small" />
                          ) : (
                            <strong>{t('security.scans.never')}</strong>
                          )}
                        </div>
                      )}
                    </div>
                  </div>
                </article>
              );
            })}
          </div>
        )}

        {total > 0 && (
          <div className="security-pagination">
            <Pagination
              current={page + 1}
              pageSize={pageSize}
              total={total}
              showSizeChanger
              showTotal={(count) => t('common.total', { count })}
              onChange={(nextPage, nextSize) => {
                setPage(nextPage - 1);
                setPageSize(nextSize);
              }}
            />
          </div>
        )}
      </section>

      <SecurityScanDetailDrawer
        key={selectedScanId ?? 'closed'}
        scanId={selectedScanId}
        open={selectedScanId != null}
        onClose={() => setSelectedScanId(null)}
        onOpenFinding={openFinding}
        onOpenFindingsForScan={openFindingsForScan}
      />
    </div>
  );
}
