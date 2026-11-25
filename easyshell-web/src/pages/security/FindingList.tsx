import { useMemo } from 'react';
import { Button, Empty, Pagination, Space, Tag, Tooltip, Typography } from 'antd';
import { InfoCircleOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import type {
  SecurityConfidence,
  SecurityDisposition,
  SecurityFindingSummary,
  SecurityFindingType,
  SecuritySeverity,
} from '../../api/security';
import type { Agent } from '../../types';
import HostIdentity from './HostIdentity';
import {
  agentToPeer,
  buildHostIdentityMap,
  findingToPeer,
  resolveHostIdentity,
} from './hostIdentity';

const dispositionColor: Record<SecurityDisposition, string> = {
  OPEN: 'red',
  ACKNOWLEDGED: 'blue',
  ACCEPTED: 'gold',
  FALSE_POSITIVE: 'default',
  RESOLVED: 'green',
  REOPENED: 'volcano',
  NEEDS_REVIEW: 'orange',
};

const confidenceColor: Record<SecurityConfidence, string> = {
  CONFIRMED: 'green',
  LIKELY: 'blue',
  NEEDS_REVIEW: 'orange',
};

const severityLabelKey = (severity: SecuritySeverity) => `security.severity.${severity}`;
const dispositionLabelKey = (disposition: SecurityDisposition) =>
  disposition === 'ACKNOWLEDGED'
    ? 'security.invest.findings.disposition.ACKNOWLEDGED'
    : `security.disposition.${disposition}`;
const typeLabelKey = (type: SecurityFindingType) => `security.type.${type}`;
const confidenceLabelKey = (confidence: SecurityConfidence) =>
  `security.confidence.${confidence}`;

export type FindingEmptyKind = 'never' | 'running' | 'zeroRisk' | 'filtered' | 'error';

export interface FindingListProps {
  findings: SecurityFindingSummary[];
  loading: boolean;
  /** Zero-based page index, matching the server contract. */
  page: number;
  pageSize: number;
  total: number;
  onPageChange: (page: number, pageSize: number) => void;
  onOpen: (finding: SecurityFindingSummary) => void;
  hosts?: Agent[];
  emptyKind?: FindingEmptyKind;
  onLaunchScan?: () => void;
  onResetFilters?: () => void;
  onViewScans?: () => void;
}

function formatTime(value: string | null, fallback: string): string {
  return value ? dayjs(value).format('YYYY-MM-DD HH:mm:ss') : fallback;
}

export default function FindingList({
  findings,
  loading,
  page,
  pageSize,
  total,
  onPageChange,
  onOpen,
  hosts,
  emptyKind = 'zeroRisk',
  onLaunchScan,
  onResetFilters,
  onViewScans,
}: FindingListProps) {
  const { t } = useTranslation();

  const peerList = useMemo(() => {
    const fromFindings = findings.map(findingToPeer);
    const fromHosts = (hosts ?? []).map(agentToPeer);
    return [...fromFindings, ...fromHosts];
  }, [findings, hosts]);

  const identityMap = useMemo(() => buildHostIdentityMap(peerList), [peerList]);

  const renderEmptyState = () => {
    if (emptyKind === 'filtered') {
      return (
        <div className="security-risk-empty" data-testid="security-empty-filtered">
          <Empty
            image={Empty.PRESENTED_IMAGE_SIMPLE}
            description={
              <Space orientation="vertical" size={4}>
                <strong>{t('security.invest.findings.empty.filteredTitle')}</strong>
                <Typography.Text type="secondary">
                  {t('security.invest.findings.empty.filteredDesc')}
                </Typography.Text>
              </Space>
            }
          >
            {onResetFilters && (
              <Button onClick={onResetFilters}>{t('security.filter.reset')}</Button>
            )}
          </Empty>
        </div>
      );
    }
    if (emptyKind === 'running') {
      return (
        <div className="security-risk-empty" data-testid="security-empty-running">
          <Empty
            image={Empty.PRESENTED_IMAGE_SIMPLE}
            description={
              <Space orientation="vertical" size={4}>
                <strong>{t('security.invest.findings.empty.runningTitle')}</strong>
                <Typography.Text type="secondary">
                  {t('security.invest.findings.empty.runningDesc')}
                </Typography.Text>
              </Space>
            }
          >
            {onViewScans && (
              <Button onClick={onViewScans}>
                {t('security.invest.findings.empty.viewActive')}
              </Button>
            )}
          </Empty>
        </div>
      );
    }
    if (emptyKind === 'never') {
      return (
        <div className="security-risk-empty" data-testid="security-empty-never">
          <Empty
            image={Empty.PRESENTED_IMAGE_SIMPLE}
            description={
              <Space orientation="vertical" size={4}>
                <strong>{t('security.invest.findings.empty.neverTitle')}</strong>
                <Typography.Text type="secondary">
                  {t('security.invest.findings.empty.neverDesc')}
                </Typography.Text>
              </Space>
            }
          >
            {onLaunchScan && (
              <Button type="primary" onClick={onLaunchScan}>
                {t('security.invest.launchCta')}
              </Button>
            )}
          </Empty>
        </div>
      );
    }
    if (emptyKind === 'error') {
      return (
        <div className="security-risk-empty" data-testid="security-empty-error">
          <Typography.Text type="secondary">
            {t('security.invest.findings.empty.errorDesc')}
          </Typography.Text>
        </div>
      );
    }
    return (
      <div className="security-risk-empty" data-testid="security-empty-zero-risk">
        <Empty
          image={Empty.PRESENTED_IMAGE_SIMPLE}
          description={
            <Space orientation="vertical" size={4}>
              <strong>{t('security.invest.findings.empty.zeroRiskTitle')}</strong>
              <Typography.Text type="secondary">
                {t('security.invest.findings.empty.zeroRiskDesc')}
              </Typography.Text>
            </Space>
          }
        />
      </div>
    );
  };

  return (
    <div className="security-risk-register">
      <div className="security-risk-list" aria-busy={loading}>
        {loading && findings.length === 0
          ? Array.from({ length: 4 }, (_, index) => (
              <div className="security-risk-skeleton" key={`skeleton-${index}`}>
                <span />
                <span />
                <span />
              </div>
            ))
          : findings.length === 0
            ? renderEmptyState()
            : findings.map((finding) => {
                const resolvedHost = resolveHostIdentity(findingToPeer(finding), peerList);
                const cached = identityMap.get(finding.agentId);
                const displayIdentity =
                  finding.hostname || finding.hostIp
                    ? resolvedHost
                    : cached && !cached.identityUnknown
                      ? { ...cached, generationCurrent: finding.generationCurrent ?? null }
                      : resolvedHost;
                return (
                  <button
                    key={finding.id}
                    type="button"
                    className="security-risk-row"
                    data-severity={finding.severity}
                    data-testid={`security-finding-row-${finding.id}`}
                    onClick={() => onOpen(finding)}
                  >
                    <span className="security-risk-rail" aria-hidden="true" />
                    <span className="security-risk-main">
                      <span className="security-risk-title">{finding.title}</span>
                      <span className="security-risk-chips">
                        <Tooltip title={t('security.invest.findings.aiAssessedHint')}>
                          <Tag
                            color={
                              finding.severity === 'HIGH'
                                ? 'red'
                                : finding.severity === 'MEDIUM'
                                  ? 'orange'
                                  : 'blue'
                            }
                          >
                            {t('security.invest.findings.aiAssessedBadge')} ·{' '}
                            {t(severityLabelKey(finding.severity))} <InfoCircleOutlined />
                          </Tag>
                        </Tooltip>
                        <Tag>{t(typeLabelKey(finding.type))}</Tag>
                        <Tag color={confidenceColor[finding.confidence]}>
                          {t(confidenceLabelKey(finding.confidence))}
                        </Tag>
                      </span>
                    </span>
                    <span className="security-risk-meta">
                      <span>
                        <em>{t('security.list.host')}</em>
                        <HostIdentity identity={displayIdentity} compact />
                      </span>
                      <span>
                        <em>{t('security.filter.disposition')}</em>
                        <Tag color={dispositionColor[finding.disposition]}>
                          {t(dispositionLabelKey(finding.disposition))}
                        </Tag>
                      </span>
                      <span>
                        <em>{t('security.list.lastSeen')}</em>
                        <time>{formatTime(finding.lastSeenAt, t('security.list.never'))}</time>
                      </span>
                    </span>
                  </button>
                );
              })}
      </div>
      {total > 0 && (
        <div className="security-pagination">
          <Pagination
            current={page + 1}
            pageSize={pageSize}
            total={total}
            showSizeChanger
            showTotal={(count) => t('common.total', { count })}
            onChange={(nextPage, nextSize) => onPageChange(nextPage - 1, nextSize)}
          />
        </div>
      )}
    </div>
  );
}
