import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Alert, Button, Space, Spin, Table, Tag, Typography } from 'antd';
import type { ColumnsType } from 'antd/es/table';
import { DownloadOutlined, FilePdfOutlined, ReloadOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import { useTranslation } from 'react-i18next';
import {
  createSecurityScanReport,
  downloadSecurityReport,
  getSecurityScanReports,
  securityRequestError,
  type SecurityReport,
  type SecurityReportStatus,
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

  const columns: ColumnsType<SecurityReport> = [
    {
      title: t('security.reports.version'),
      key: 'version',
      width: 150,
      render: (_value, report) => (
        <Space size={4} wrap>
          <Typography.Text strong>
            {t('security.reports.versionLabel', { version: report.reportVersion })}
          </Typography.Text>
          {sortedReports.length > 1 && latest?.id === report.id && (
            <Tag color="blue">{t('security.reports.latest')}</Tag>
          )}
          {sortedReports.length > 1 && latest?.id !== report.id && (
            <Tag>{t('security.reports.historical')}</Tag>
          )}
        </Space>
      ),
    },
    {
      title: t('security.reports.statusLabel'),
      dataIndex: 'status',
      key: 'status',
      width: 150,
      render: (status: SecurityReportStatus, report) => (
        <div>
          <Tag color={securityReportStatusColor[status] ?? 'default'}>
            {t(`security.reports.status.${status}`)}
          </Tag>
          {status === 'FAILED' && (
            <Typography.Text
              type="danger"
              style={{ display: 'block', marginTop: 4, fontSize: 11 }}
            >
              {report.lastError || t('security.reports.failedNoReason')}
            </Typography.Text>
          )}
          {status === 'UNKNOWN' && (
            <Typography.Text
              type="secondary"
              style={{ display: 'block', marginTop: 4, fontSize: 11 }}
            >
              {t('security.reports.unknownHint')}
            </Typography.Text>
          )}
        </div>
      ),
    },
    {
      title: t('security.reports.generatedAt'),
      dataIndex: 'generatedAt',
      key: 'generatedAt',
      width: 170,
      render: (value: string | null) => formatTime(value, t('security.reports.never')),
    },
    {
      title: t('security.reports.hash'),
      key: 'hashes',
      width: 300,
      render: (_value, report) => (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 2, fontSize: 11 }}>
          <span>{t('security.reports.pdfHash')}</span>
          {report.pdfSha256 ? (
            <Typography.Text code copyable={{ text: report.pdfSha256 }} style={{ fontSize: 11 }}>
              {report.pdfSha256}
            </Typography.Text>
          ) : (
            <span>{t('security.reports.never')}</span>
          )}
          <span style={{ marginTop: 4 }}>{t('security.reports.snapshotHash')}</span>
          {report.snapshotSha256 ? (
            <Typography.Text
              code
              copyable={{ text: report.snapshotSha256 }}
              style={{ fontSize: 11 }}
            >
              {report.snapshotSha256}
            </Typography.Text>
          ) : (
            <span>{t('security.reports.never')}</span>
          )}
        </div>
      ),
    },
    {
      title: t('security.reports.size'),
      dataIndex: 'sizeBytes',
      key: 'sizeBytes',
      width: 96,
      align: 'right',
      render: (value: number | null) => formatSize(value, t('security.reports.never')),
    },
    {
      title: t('security.reports.actions'),
      key: 'actions',
      width: 130,
      render: (_value, report) => {
        if (report.status === 'READY') {
          return (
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
          );
        }
        if (report.status === 'FAILED') {
          return (
            <Button
              size="small"
              onClick={() => void generate()}
              disabled={generating || latestPending}
            >
              {t('security.reports.retry')}
            </Button>
          );
        }
        return null;
      },
    },
  ];

  return (
    <section data-testid="security-scan-reports">
      <Space orientation="vertical" size="small" style={{ width: '100%' }}>
        <div style={{ display: 'flex', justifyContent: 'space-between', gap: 12, flexWrap: 'wrap' }}>
          <Typography.Title level={5} style={{ margin: 0 }}>
            {t('security.reports.title')}
          </Typography.Title>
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

        <Typography.Text type="secondary" style={{ fontSize: 12 }}>
          {t('security.reports.intro')}
        </Typography.Text>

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
          <div style={{ display: 'flex', justifyContent: 'center', padding: 24 }}>
            <Spin size="small" />
          </div>
        ) : sortedReports.length === 0 ? (
          <Typography.Text type="secondary" data-testid="security-reports-empty">
            {t('security.reports.empty')}
          </Typography.Text>
        ) : (
          <Table<SecurityReport>
            size="small"
            rowKey="id"
            columns={columns}
            dataSource={sortedReports}
            pagination={false}
            scroll={{ x: 900 }}
          />
        )}

        {latestPending && (
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {t('security.reports.pendingHint')}
          </Typography.Text>
        )}
        <Typography.Text type="secondary" style={{ fontSize: 12 }}>
          {t('security.reports.versionHint')}
        </Typography.Text>
      </Space>
    </section>
  );
}
