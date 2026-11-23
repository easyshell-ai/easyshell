import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Space, Spin, Tag, Typography } from 'antd';
import { DownloadOutlined, FilePdfOutlined, ReloadOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import { useTranslation } from 'react-i18next';
import {
  createSecurityScanReport,
  downloadSecurityReport,
  getSecurityScanReports,
  securityRequestError,
  type SecurityReport,
} from '../../api/security';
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
}

/**
 * Per-scan report history. It only reads/writes reports: generating or downloading a
 * report never finishes, fails or rescans the parent scan, and every historical version
 * keeps its own fixed snapshot/PDF hashes.
 */
export default function SecurityScanReports({ scanId }: SecurityScanReportsProps) {
  const { t } = useTranslation();
  const [reports, setReports] = useState<SecurityReport[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [generating, setGenerating] = useState(false);
  const [generateError, setGenerateError] = useState<string | null>(null);
  const [downloadingId, setDownloadingId] = useState<number | null>(null);
  const [downloadError, setDownloadError] = useState<string | null>(null);
  const requestRef = useRef(0);
  const generateRef = useRef(false);
  const downloadRef = useRef<number | null>(null);

  const loadReports = useCallback(
    async (quiet = false) => {
      const request = ++requestRef.current;
      if (!quiet) {
        setLoading(true);
        setLoadError(null);
      }
      try {
        const response = await getSecurityScanReports(scanId);
        if (request !== requestRef.current) return;
        if (response.code === 200) {
          setReports(response.data ?? []);
          setLoadError(null);
        } else {
          setLoadError(response.message || t('security.reports.loadFailed'));
        }
      } catch (error) {
        if (request !== requestRef.current) return;
        setLoadError(securityRequestError(error, t('security.reports.loadFailed')));
      } finally {
        if (request === requestRef.current) setLoading(false);
      }
    },
    [scanId, t],
  );

  useEffect(() => {
    const reportsRef = requestRef;
    void loadReports();
    return () => {
      ++reportsRef.current;
    };
  }, [loadReports]);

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

  // Rendering is asynchronous. Poll only while the newest version is not terminal;
  // every list response replaces the array and reschedules the next bounded check.
  useEffect(() => {
    if (!latestPending) return;
    const timer = window.setTimeout(() => {
      void loadReports(true);
    }, 5000);
    return () => window.clearTimeout(timer);
  }, [latestPending, reports, loadReports]);

  const generate = async () => {
    if (generateRef.current || latestPending) return;
    generateRef.current = true;
    setGenerating(true);
    setGenerateError(null);
    try {
      const response = await createSecurityScanReport(scanId);
      if (response.code === 200) {
        if (response.data) {
          const created = response.data;
          setReports((current) => [
            ...current.filter((report) => report.id !== created.id),
            created,
          ]);
        }
        return;
      }
      setGenerateError(response.message || t('security.reports.generateFailed'));
    } catch (error) {
      setGenerateError(securityRequestError(error, t('security.reports.generateFailed')));
    } finally {
      generateRef.current = false;
      setGenerating(false);
    }
  };

  const download = async (report: SecurityReport) => {
    if (report.status !== 'READY' || downloadRef.current !== null) return;
    downloadRef.current = report.id;
    setDownloadingId(report.id);
    setDownloadError(null);
    try {
      const blob = await downloadSecurityReport(report.id);
      const url = URL.createObjectURL(blob);
      try {
        const anchor = document.createElement('a');
        anchor.href = url;
        anchor.download = reportFileName(report);
        anchor.rel = 'noopener';
        document.body.appendChild(anchor);
        anchor.click();
        anchor.remove();
      } finally {
        URL.revokeObjectURL(url);
      }
    } catch (error) {
      setDownloadError(securityRequestError(error, t('security.reports.downloadFailed')));
    } finally {
      downloadRef.current = null;
      setDownloadingId(null);
    }
  };

  const actionLabel =
    generating || latestPending
      ? t('security.reports.generating')
      : generateError || latest?.status === 'FAILED'
        ? t('security.reports.retry')
        : reports.length > 0
          ? t('security.reports.generateSupplement')
          : t('security.reports.generate');

  return (
    <section className="security-reports" data-testid="security-scan-reports">
      <div className="security-section-head">
        <div>
          <span className="security-kicker">{t('security.reports.kicker')}</span>
          <Typography.Title level={5} className="security-section-title">
            {t('security.reports.title')}
          </Typography.Title>
        </div>
        <Space wrap>
          <Button
            size="small"
            icon={<ReloadOutlined />}
            onClick={() => void loadReports()}
            loading={loading}
            disabled={generating}
          >
            {t('security.reports.refresh')}
          </Button>
          <Button
            type="primary"
            size="small"
            icon={<FilePdfOutlined />}
            onClick={() => void generate()}
            loading={generating || latestPending}
            disabled={generating || latestPending}
            data-testid="security-report-generate"
          >
            {actionLabel}
          </Button>
        </Space>
      </div>

      {generateError && (
        <Alert
          type="error"
          showIcon
          title={generateError}
          action={
            <Button size="small" onClick={() => void generate()}>
              {t('security.reports.retry')}
            </Button>
          }
        />
      )}

      {downloadError && <Alert type="error" showIcon title={downloadError} />}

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

      {loading && reports.length === 0 ? (
        <div className="security-reports-loading">
          <Spin size="small" />
        </div>
      ) : sortedReports.length === 0 ? (
        <div className="security-reports-empty" data-testid="security-reports-empty">
          <Typography.Text type="secondary">{t('security.reports.empty')}</Typography.Text>
        </div>
      ) : (
        <div className="security-report-ledger">
          {sortedReports.map((report) => (
            <article
              key={report.id}
              className="security-report-version"
              data-status={report.status}
              data-testid={`security-report-${report.id}`}
            >
              <div className="security-report-head">
                <div className="security-report-version-label">
                  <strong>{t('security.reports.versionLabel', { version: report.reportVersion })}</strong>
                  {sortedReports.length > 1 && latest?.id === report.id && (
                    <Tag color="blue">{t('security.reports.latest')}</Tag>
                  )}
                  {sortedReports.length > 1 && latest?.id !== report.id && (
                    <Tag>{t('security.reports.historical')}</Tag>
                  )}
                </div>
                <Tag color={securityReportStatusColor[report.status] ?? 'default'}>
                  {t(`security.reports.status.${report.status}`)}
                </Tag>
                <time>{formatTime(report.generatedAt, t('security.reports.never'))}</time>
              </div>
              {report.status === 'FAILED' && (
                <Typography.Text type="danger" className="security-report-error">
                  {report.lastError || t('security.reports.failedNoReason')}
                </Typography.Text>
              )}
              {report.status === 'UNKNOWN' && (
                <Typography.Text type="secondary" className="security-report-error">
                  {t('security.reports.unknownHint')}
                </Typography.Text>
              )}
              <div className="security-report-body">
                <div className="security-report-hashes">
                  <span>
                    {t('security.reports.pdfHash')}
                    {report.pdfSha256 ? (
                      <Typography.Text code copyable={{ text: report.pdfSha256 }}>
                        {report.pdfSha256}
                      </Typography.Text>
                    ) : (
                      <em>{t('security.reports.never')}</em>
                    )}
                  </span>
                  <span>
                    {t('security.reports.snapshotHash')}
                    {report.snapshotSha256 ? (
                      <Typography.Text code copyable={{ text: report.snapshotSha256 }}>
                        {report.snapshotSha256}
                      </Typography.Text>
                    ) : (
                      <em>{t('security.reports.never')}</em>
                    )}
                  </span>
                </div>
                <div className="security-report-size">
                  <span>{t('security.reports.size')}</span>
                  <strong>{formatSize(report.sizeBytes, t('security.reports.never'))}</strong>
                </div>
                <div className="security-report-actions">
                  {report.status === 'READY' && (
                    <Button
                      size="small"
                      icon={<DownloadOutlined />}
                      loading={downloadingId === report.id}
                      disabled={downloadingId !== null && downloadingId !== report.id}
                      onClick={() => void download(report)}
                    >
                      {downloadingId === report.id
                        ? t('security.reports.downloading')
                        : t('security.reports.download')}
                    </Button>
                  )}
                  {report.status === 'FAILED' && (
                    <Button
                      size="small"
                      onClick={() => void generate()}
                      disabled={generating || latestPending}
                    >
                      {t('security.reports.retry')}
                    </Button>
                  )}
                </div>
              </div>
            </article>
          ))}
        </div>
      )}

      {latestPending && (
        <Typography.Text type="secondary" className="security-reports-hint">
          {t('security.reports.pendingHint')}
        </Typography.Text>
      )}
    </section>
  );
}
