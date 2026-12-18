import { useEffect, useState } from 'react';
import {
  Alert,
  Button,
  Empty,
  Pagination,
  Select,
  Space,
  Spin,
  Tag,
  Typography,
} from 'antd';
import { MessageOutlined, ReloadOutlined } from '@ant-design/icons';
import { useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import { useVerifiedSession } from '../../contexts/verifiedSession';
import {
  getSecurityScans,
  securityRequestError,
  type SecurityScanStatus,
  type SecurityScanSummary,
  type SecurityScanType,
} from '../../api/security';
import HostIdentity from './HostIdentity';
import { summarizeScanTargets } from './hostIdentity';
import { resolveScanStatusPresentation } from './scanStatus';
import { scanStepText, scanWaitingText } from './scanProgress';
import { securityScanChatPath, securityScanDetailPath } from './securityNavigation';

const SCAN_STATUSES: SecurityScanStatus[] = [
  'PENDING',
  'RUNNING',
  'WAITING',
  'COMPLETED',
  'PARTIAL',
  'FAILED',
  'CANCELLED',
];

const scanTypeColor: Record<SecurityScanType, string> = {
  MANUAL: 'blue',
  SCHEDULED: 'purple',
};

function formatTime(value: string | null | undefined, fallback: string): string {
  return value ? dayjs(value).format('YYYY-MM-DD HH:mm:ss') : fallback;
}

export interface SecurityScanHistoryProps {
  onOpenFinding?: (findingId: number, scanId: number) => void;
  onOpenFindingsForScan?: (scanId: number) => void;
  requestedScanId?: number | null;
  onRequestedScanHandled?: () => void;
  refreshToken?: number;
}

export default function SecurityScanHistory({
  onOpenFindingsForScan,
  requestedScanId,
  onRequestedScanHandled,
  refreshToken = 0,
}: SecurityScanHistoryProps) {
  const { t } = useTranslation();
  const session = useVerifiedSession();
  const navigate = useNavigate();
  const [page, setPage] = useState(0);
  const [pageSize, setPageSize] = useState(20);
  const [status, setStatus] = useState<SecurityScanStatus | undefined>();
  const [revision, setRevision] = useState(0);
  const load = () => setRevision(value => value + 1);
  const query = JSON.stringify([session?.epoch, session?.userId, status, page, pageSize]);
  const key = JSON.stringify([query, revision, refreshToken]);
  const [result, setResult] = useState<{
    query: string; key: string; items: SecurityScanSummary[]; total: number; error?: string;
  }>();
  const items = result?.query === query ? result.items : [];
  const total = result?.query === query ? result.total : 0;
  const loading = result?.key !== key;
  const error = !loading && result?.error;

  useEffect(() => {
    let active = true;
    const fail = (error: string) => {
      if (active) setResult(previous => ({ query, key, error,
        items: previous?.query === query ? previous.items : [],
        total: previous?.query === query ? previous.total : 0 }));
    };
    getSecurityScans({ status, page, size: pageSize })
      .then((response) => {
        if (!active) return;
        if (response.code === 200 && response.data) {
          setResult({ query, key, items: response.data.items ?? [], total: response.data.total ?? 0 });
        } else {
          fail(response.message || t('security.scans.fetchFailed'));
        }
      })
      .catch((err: unknown) => fail(securityRequestError(err, t('security.scans.fetchFailed'))));
    return () => { active = false; };
  }, [status, page, pageSize, query, key, t]);

  useEffect(() => {
    if (requestedScanId != null && requestedScanId > 0) {
      onRequestedScanHandled?.();
      navigate(securityScanDetailPath(requestedScanId));
    }
  }, [requestedScanId, onRequestedScanHandled, navigate]);

  return (
    <div className="security-scan-history" data-testid="security-scan-history">
      <div className="security-command" role="search">
        <span className="security-command-label">{t('security.invest.history.filterStatus')}</span>
        <Select
          aria-label={t('security.scans.filterStatus')}
          allowClear
          style={{ width: 180 }}
          placeholder={t('security.scans.filterStatus')}
          value={status}
          options={SCAN_STATUSES.map((val) => ({
            value: val,
            label: t(`security.scanStatus.${val}`),
          }))}
          onChange={(nextStatus: SecurityScanStatus | undefined) => {
            setStatus(nextStatus);
            setPage(0);
          }}
        />
        <Button icon={<ReloadOutlined />} onClick={load} loading={loading}>
          {t('common.refresh')}
        </Button>
      </div>

      {error && (
        <Alert
          type="error"
          showIcon
          title={error}
          action={
            <Button size="small" onClick={load}>
              {t('common.retry')}
            </Button>
          }
        />
      )}

      <section className="security-panel">
        <header className="security-panel-head">
          <div>
            <span className="security-kicker">{t('security.invest.history.kicker')}</span>
            <h2 className="security-panel-title">{t('security.invest.history.title')}</h2>
          </div>
          <span className="security-panel-count">
            {t('security.console.records', { count: total })}
          </span>
        </header>

        {loading && items.length === 0 ? (
          <div style={{ padding: 32, textAlign: 'center' }}>
            <Spin />
          </div>
        ) : items.length === 0 ? (
          <div style={{ padding: 32 }}>
            <Empty description={t('security.scans.empty')} />
          </div>
        ) : (
          <div className="security-risk-list">
            {items.map((scan) => {
              const statusMeta = resolveScanStatusPresentation(
                {
                  status: scan.status,
                  launchState: scan.launchState,
                  findingCount: scan.findingCount,
                },
                { expandZeroFindingsCompleted: true },
              );
              const targetSummary = summarizeScanTargets(scan.targets, scan.targetCount, 2);
              const waiting = scan.status === 'WAITING' && scanWaitingText(t, scan.waiting);
              const step = scanStepText(t, scan.latestStep);

              return (
                <div
                  key={scan.id}
                  className="security-scan-row"
                  data-testid={`security-scan-row-${scan.id}`}
                >
                  <div
                    className="security-scan-row-main"
                    role="button"
                    tabIndex={0}
                    onClick={() => navigate(securityScanDetailPath(scan.id))}
                    onKeyDown={(e) => {
                      if (e.key === 'Enter' || e.key === ' ') {
                        e.preventDefault();
                        navigate(securityScanDetailPath(scan.id));
                      }
                    }}
                  >
                    <Space size={8} wrap>
                      <Typography.Text strong>#{scan.id}</Typography.Text>
                      <Tag color={statusMeta.tagColor}>{t(statusMeta.labelKey)}</Tag>
                      <Tag color={scanTypeColor[scan.scanType]}>
                        {t(`security.scanType.${scan.scanType}`)}
                      </Tag>
                      <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                        {formatTime(scan.createdAt, t('security.scans.never'))}
                      </Typography.Text>
                    </Space>

                    <div style={{ marginTop: 6 }}>
                      <Typography.Text>
                        {scan.objective || t('security.invest.history.objectiveFallback')}
                      </Typography.Text>
                    </div>
                    {waiting && <div className="security-active-waiting">{waiting}</div>}
                    {step && (
                      <div style={{ overflowWrap: 'anywhere' }}>
                        <Typography.Text type="secondary">{t('security.invest.active.latestStep', { step })}</Typography.Text>
                      </div>
                    )}

                    <div style={{ marginTop: 6 }}>
                      <Space size={6} wrap>
                        {targetSummary.hasTargets ? (
                          <>
                            {targetSummary.visible.map((host) => (
                              <HostIdentity key={host.agentId} identity={host} compact />
                            ))}
                            {targetSummary.remainingCount > 0 && (
                              <Tag>
                                {t('security.invest.host.moreHosts', {
                                  count: targetSummary.remainingCount,
                                })}
                              </Tag>
                            )}
                          </>
                        ) : (
                          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                            {t('security.invest.host.targetCountFallback', {
                              count: scan.targetCount,
                            })}
                          </Typography.Text>
                        )}
                      </Space>
                    </div>
                  </div>

                  <div className="security-scan-row-actions">
                    <Space size={8} wrap>
                      {scan.findingCount > 0 && onOpenFindingsForScan ? (
                        <Button
                          size="small"
                          type="link"
                          onClick={() => onOpenFindingsForScan(scan.id)}
                        >
                          {t('security.console.findingsCount', { count: scan.findingCount })}
                        </Button>
                      ) : (
                        <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                          {scan.status === 'COMPLETED'
                            ? t('security.invest.history.zeroRiskNote')
                            : t('security.console.findingsCount', { count: scan.findingCount })}
                        </Typography.Text>
                      )}
                      {session && session.userId === scan.actorUserId && scan.aiSessionId && scan.launchState !== 'UNKNOWN' && (
                        <Button
                          size="small"
                          icon={<MessageOutlined />}
                          onClick={() => navigate(securityScanChatPath(scan.aiSessionId))}
                        >
                          {t('security.invest.history.openChat')}
                        </Button>
                      )}
                      <Button
                        size="small"
                        type="primary"
                        ghost
                        onClick={() => navigate(securityScanDetailPath(scan.id))}
                      >
                        {t('security.invest.active.viewDetail')}
                      </Button>
                    </Space>
                  </div>
                </div>
              );
            })}
          </div>
        )}

        {total > pageSize && (
          <div className="security-pagination">
            <Pagination
              current={page + 1}
              pageSize={pageSize}
              total={total}
              showSizeChanger
              onChange={(nextPage, nextSize) => {
                setPage(nextPage - 1);
                setPageSize(nextSize);
              }}
            />
          </div>
        )}
      </section>
    </div>
  );
}
