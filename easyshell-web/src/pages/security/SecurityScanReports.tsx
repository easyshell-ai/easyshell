import { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { useVerifiedSession } from '../../contexts/verifiedSession';
import { getSessionEpoch } from '../../api/request';
import { Alert, Button, Space, Spin, Tag, Typography } from 'antd';
import { DownloadOutlined, FilePdfOutlined, ReloadOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import { useTranslation } from 'react-i18next';
import {
  createSecurityScanReport,
  downloadSecurityReport,
  getSecurityScanReports,
  securityRequestError,
  type SecurityLaunchState,
  type SecurityReport,
  type SecurityScanStatus,
} from '../../api/security';
import { isTerminalScanStatus } from './scanStatus';
import { securityReportStatusColor } from './securityReportStatus';

function formatTime(value: string | null, fallback: string): string {
  return value ? dayjs(value).format('YYYY-MM-DD HH:mm:ss') : fallback;
}

function formatSize(value: number | null, fallback: string): string {
  if (value == null || !Number.isFinite(value) || value < 0) return fallback;
  if (value < 1024) return `${value} B`;
  const units = ['KB', 'MB', 'GB', 'TB'];
  let scaled = value / 1024;
  let unit = 0;
  while (scaled >= 1024 && unit < units.length - 1) {
    scaled /= 1024;
    unit += 1;
  }
  const rounded = scaled >= 10 ? Math.round(scaled) : Math.round(scaled * 10) / 10;
  return `${rounded} ${units[unit]}`;
}

function reportFileName(report: SecurityReport): string {
  return `security-report-${report.scanId}-v${report.reportVersion}.pdf`;
}

export interface SecurityScanReportsProps {
  scanId: number;
  scanStatus?: SecurityScanStatus;
  launchState?: SecurityLaunchState | null;
  findingCount?: number;
  observationCount?: number;
}

/**
 * Per-scan report history. Distinguishes unstarted investigations (disabled),
 * in-progress interim stage snapshots, and terminal reports with explicit scope limits.
 */
export default function SecurityScanReports(props: SecurityScanReportsProps) {
  const session = useVerifiedSession();
  return <ReportHistory key={`${session?.epoch}:${session?.userId}:${props.scanId}`} {...props} />;
}

function ReportHistory({
  scanId,
  scanStatus,
  launchState,
  findingCount,
  observationCount,
}: SecurityScanReportsProps) {
  const { t } = useTranslation();
  const [reports, setReports] = useState<SecurityReport[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [generating, setGenerating] = useState(false);
  const [generateError, setGenerateError] = useState<string | null>(null);
  const [downloadingId, setDownloadingId] = useState<number | null>(null);
  const [downloadError, setDownloadError] = useState<string | null>(null);
  const requestRef = useRef(0);
  const pending = useRef(false);
  const active = useRef(false);
  useLayoutEffect(() => {
    active.current = true;
    return () => { active.current = false; };
  }, []);
  const generateRef = useRef(false);
  const downloadRef = useRef<number | null>(null);

  const [revision, setRevision] = useState(0);
  const loadReports = () => {
    setLoading(true);
    setLoadError(null);
    setRevision(value => value + 1);
  };

  useEffect(() => {
    const reads = requestRef;
    const request = ++reads.current;
    pending.current = true;
    const epoch = getSessionEpoch();
    const current = () => request === requestRef.current && active.current && epoch === getSessionEpoch();
    getSecurityScanReports(scanId).then(response => {
      if (!current()) return;
      if (response.code === 200 && (response.data ?? []).every(report => report.scanId === scanId)) {
        setReports(response.data ?? []);
        setLoadError(null);
      } else {
        setLoadError(response.message || t('security.reports.loadFailed'));
      }
    }).catch(error => {
      if (current()) setLoadError(securityRequestError(error, t('security.reports.loadFailed')));
    }).finally(() => {
      if (current()) {
        pending.current = false;
        setLoading(false);
      }
    });
    return () => { ++reads.current; };
  }, [revision, scanId, t]);

  const sortedReports = useMemo(
    () =>
      [...reports].sort((left, right) => {
        if (right.reportVersion !== left.reportVersion) {
          return right.reportVersion - left.reportVersion;
        }
        return right.id - left.id;
      }),
    [reports],
  );
  const latest = sortedReports[0] ?? null;
  const latestPending = latest?.status === 'PENDING' || latest?.status === 'RENDERING';

  useEffect(() => {
    if (!latestPending) return;
    const timer = window.setInterval(() => {
      if (!document.hidden && !pending.current) setRevision(value => value + 1);
    }, 5000);
    return () => window.clearInterval(timer);
  }, [latestPending, reports]);

  const notStartedWithoutMaterial =
    launchState === 'NOT_STARTED' && (observationCount ?? 0) === 0;
  const isInterim = scanStatus != null && !isTerminalScanStatus(scanStatus);
  const generationBlockedByStatus = isInterim;
  const isIncompleteTerminal = scanStatus === 'PARTIAL' || scanStatus === 'FAILED' || scanStatus === 'CANCELLED';
  const isZeroRiskCompleted = scanStatus === 'COMPLETED' && (findingCount ?? 0) === 0;

  const generate = async () => {
    if (generateRef.current || latestPending || notStartedWithoutMaterial
        || generationBlockedByStatus) return;
    generateRef.current = true;
    const epoch = getSessionEpoch();
    setGenerating(true);
    setGenerateError(null);
    try {
      const response = await createSecurityScanReport(scanId);
      if (!active.current || epoch !== getSessionEpoch()) return;
      if (response.code === 200 && response.data?.scanId === scanId) {
        ++requestRef.current;
        pending.current = false;
        const report = response.data;
        setReports(previous => [report, ...previous.filter(item => item.id !== report.id)]);
        setLoading(false);
        setLoadError(null);
      } else {
        setGenerateError(response.message || t('security.reports.generateFailed'));
      }
    } catch (error) {
      if (active.current && epoch === getSessionEpoch()) setGenerateError(securityRequestError(error, t('security.reports.generateFailed')));
    } finally {
      generateRef.current = false;
      if (active.current && epoch === getSessionEpoch()) setGenerating(false);
    }
  };

  const download = async (report: SecurityReport) => {
    if (downloadRef.current != null || report.status !== 'READY') return;
    downloadRef.current = report.id;
    const epoch = getSessionEpoch();
    setDownloadingId(report.id);
    setDownloadError(null);
    try {
      const blob = await downloadSecurityReport(report.id);
      if (!active.current || epoch !== getSessionEpoch()) return;
      const url = URL.createObjectURL(blob);
      try {
        const anchor = document.createElement('a');
        anchor.href = url;
        anchor.download = reportFileName(report);
        anchor.style.display = 'none';
        document.body.appendChild(anchor);
        anchor.click();
        anchor.remove();
      } finally {
        URL.revokeObjectURL(url);
      }
    } catch (error) {
      if (active.current && epoch === getSessionEpoch()) setDownloadError(securityRequestError(error, t('security.reports.downloadFailed')));
    } finally {
      downloadRef.current = null;
      if (active.current && epoch === getSessionEpoch()) setDownloadingId(null);
    }
  };

  const generateLabel = generateError ? t('security.reports.retry') : isInterim
    ? t('security.invest.reports.generateAfterCompletion')
    : latest?.status === 'FAILED'
      ? t('security.invest.reports.retryPdfButton')
      : reports.length > 0
        ? t('security.invest.reports.generateNewVersion')
        : scanStatus != null
          ? t('security.invest.reports.generateFinal')
          : t('security.reports.generate');

  return (
    <section className="security-reports" data-testid={`security-scan-reports-${scanId}`}>
      <div className="security-section-head">
        <div>
          <span className="security-kicker">{t('security.reports.kicker')}</span>
          <Space size={8} wrap align="center">
            <Typography.Title level={5} className="security-section-title" style={{ margin: 0 }}>
              {t('security.reports.title')}
            </Typography.Title>
            {isInterim && (
              <Tag color="gold">{t('security.invest.reports.interimBadge')}</Tag>
            )}
          </Space>
        </div>
        <Space size={8} wrap>
          <Button
            size="small"
            icon={<ReloadOutlined />}
            onClick={() => void loadReports()}
            disabled={loading}
          >
            {t('common.refresh')}
          </Button>
          <Button
            size="small"
            type="primary"
            icon={<FilePdfOutlined />}
            data-testid="security-report-generate"
            loading={generating}
            disabled={generating || latestPending || notStartedWithoutMaterial
              || generationBlockedByStatus}
            onClick={() => void generate()}
          >
            {generateLabel}
          </Button>
        </Space>
      </div>

      {notStartedWithoutMaterial ? (
        <Alert
          type="info"
          showIcon
          title={t('security.invest.reports.notStartedDisabled')}
        />
      ) : isInterim ? (
        <Alert
          type="warning"
          showIcon
          title={t('security.invest.reports.terminalOnlyTitle')}
          description={t('security.invest.reports.terminalOnlyHint')}
        />
      ) : isIncompleteTerminal && scanStatus ? (
        <Alert
          type="warning"
          showIcon
          title={t('security.invest.reports.incompleteLimitNote', {
            status: t(`security.invest.status.${scanStatus}`),
          })}
        />
      ) : isZeroRiskCompleted ? (
        <Alert
          type="info"
          showIcon
          title={t('security.invest.reports.zeroRiskLimitNote')}
        />
      ) : (
        <Typography.Text type="secondary" style={{ fontSize: 13 }}>
          {t('security.reports.versionHint')}
        </Typography.Text>
      )}

      {loadError && (
        <Alert
          type="error"
          showIcon
          title={loadError}
          action={
            <Button size="small" onClick={() => void loadReports()}>
              {t('common.retry')}
            </Button>
          }
        />
      )}

      {generateError && <Alert type="error" showIcon title={generateError} />}
      {downloadError && <Alert type="error" showIcon title={downloadError} />}

      {loading ? (
        <div className="security-reports-loading">
          <Spin size="small" />
        </div>
      ) : sortedReports.length === 0 ? (
        <Typography.Text type="secondary" data-testid="security-reports-empty">
          {t('security.reports.empty')}
        </Typography.Text>
      ) : (
        <div className="security-report-list" data-testid="security-report-versions">
          {sortedReports.map((report) => {
            const ready = report.status === 'READY';
            const rendering = report.status === 'PENDING' || report.status === 'RENDERING';
            return (
              <article
                key={report.id}
                className="security-report-card"
                data-testid={`security-report-version-${report.reportVersion}`}
                data-status={report.status}
              >
                <div className="security-report-main">
                  <Space size={6} wrap>
                    <Typography.Text strong>
                      {t('security.reports.versionLabel', { version: report.reportVersion })}
                    </Typography.Text>
                    <Tag color={securityReportStatusColor[report.status]}>
                      {t(`security.reports.status.${report.status}`)}
                    </Tag>
                    <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                      {formatSize(report.sizeBytes, t('security.reports.never'))}
                    </Typography.Text>
                  </Space>

                  <div className="security-report-meta">
                    <span>
                      {t('security.scans.createdAt')}:{' '}
                      {formatTime(report.createdAt, t('security.scans.never'))}
                    </span>
                    <span>
                      {t('security.reports.generatedAt')}:{' '}
                      {formatTime(report.generatedAt, t('security.scans.never'))}
                    </span>
                  </div>

                  {report.lastError && (
                    <Typography.Text type="danger" style={{ fontSize: 12 }}>
                      {report.lastError} ·{' '}
                      {t('security.invest.reports.retryPdfOnly')}
                    </Typography.Text>
                  )}
                </div>

                <div className="security-report-actions">
                  {ready && (
                    <Button
                      size="small"
                      icon={<DownloadOutlined />}
                      loading={downloadingId === report.id}
                      disabled={downloadingId != null}
                      onClick={() => void download(report)}
                    >
                      {t('security.reports.download')}
                    </Button>
                  )}
                  {rendering && (
                    <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                      {t('security.reports.pendingHint')}
                    </Typography.Text>
                  )}
                </div>
              </article>
            );
          })}
        </div>
      )}
    </section>
  );
}
