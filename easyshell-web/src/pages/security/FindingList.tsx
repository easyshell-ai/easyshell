import { useMemo } from 'react';
import { Button, Empty, Input, Pagination, Select, Space, Tag, Tooltip, Typography } from 'antd';
import { InfoCircleOutlined, SearchOutlined } from '@ant-design/icons';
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

const severityRank: Record<SecuritySeverity, number> = {
  HIGH: 0,
  MEDIUM: 1,
  LOW: 2,
};

const dispositionOptions: SecurityDisposition[] = [
  'OPEN',
  'ACKNOWLEDGED',
  'ACCEPTED',
  'FALSE_POSITIVE',
  'RESOLVED',
  'REOPENED',
  'NEEDS_REVIEW',
];

export type FindingEmptyKind = 'never' | 'running' | 'zeroRisk' | 'filtered' | 'error';
export type FindingSort = 'lastSeenDesc' | 'lastSeenAsc' | 'severityDesc' | 'severityAsc' | 'titleAsc';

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
  /** Search / filter / sort toolbar is opt-in for the scan detail risk register. */
  showFilters?: boolean;
  keyword?: string;
  onKeywordChange?: (value: string) => void;
  severity?: SecuritySeverity;
  onSeverityChange?: (value?: SecuritySeverity) => void;
  disposition?: SecurityDisposition;
  onDispositionChange?: (value?: SecurityDisposition) => void;
  sort?: FindingSort;
  onSortChange?: (value: FindingSort) => void;
}

function formatTime(value: string | null, fallback: string): string {
  return value ? dayjs(value).format('YYYY-MM-DD HH:mm:ss') : fallback;
}

function sortFindings(findings: SecurityFindingSummary[], sort: FindingSort): SecurityFindingSummary[] {
  const sorted = [...findings];
  sorted.sort((left, right) => {
    switch (sort) {
      case 'lastSeenAsc':
        return timeValue(left.lastSeenAt) - timeValue(right.lastSeenAt) || left.id - right.id;
      case 'severityDesc':
        return severityRank[left.severity] - severityRank[right.severity] || right.id - left.id;
      case 'severityAsc':
        return severityRank[right.severity] - severityRank[left.severity] || right.id - left.id;
      case 'titleAsc':
        return left.title.localeCompare(right.title);
      case 'lastSeenDesc':
      default:
        return timeValue(right.lastSeenAt) - timeValue(left.lastSeenAt) || right.id - left.id;
    }
  });
  return sorted;
}

function timeValue(value: string | null): number {
  if (!value) return 0;
  const parsed = Date.parse(value);
  return Number.isNaN(parsed) ? 0 : parsed;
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
  showFilters = false,
  keyword = '',
  onKeywordChange,
  severity,
  onSeverityChange,
  disposition,
  onDispositionChange,
  sort = 'lastSeenDesc',
  onSortChange,
}: FindingListProps) {
  const { t } = useTranslation();

  const peerList = useMemo(() => {
    const fromFindings = findings.map(findingToPeer);
    const fromHosts = (hosts ?? []).map(agentToPeer);
    return [...fromFindings, ...fromHosts];
  }, [findings, hosts]);

  const identityMap = useMemo(() => buildHostIdentityMap(peerList), [peerList]);
  const sortedFindings = useMemo(() => sortFindings(findings, sort), [findings, sort]);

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

  const filterActive = Boolean(keyword.trim() || severity || disposition);

  return (
    <div className="security-risk-register">
      {showFilters && (
        <div className="security-risk-toolbar" data-testid="security-finding-filters">
          <Input
            allowClear
            prefix={<SearchOutlined />}
            value={keyword}
            placeholder={t('security.findingUx.filters.searchPlaceholder')}
            aria-label={t('security.findingUx.filters.searchPlaceholder')}
            onChange={(event) => onKeywordChange?.(event.target.value)}
            style={{ minWidth: 200, flex: '1 1 220px' }}
          />
          <Select<SecuritySeverity>
            allowClear
            value={severity}
            placeholder={t('security.findingUx.filters.severity')}
            aria-label={t('security.findingUx.filters.severity')}
            onChange={(value) => onSeverityChange?.(value)}
            options={(['HIGH', 'MEDIUM', 'LOW'] as SecuritySeverity[]).map((value) => ({
              value,
              label: t(severityLabelKey(value)),
            }))}
            style={{ width: 125 }}
          />
          <Select<SecurityDisposition>
            allowClear
            value={disposition}
            placeholder={t('security.findingUx.filters.disposition')}
            aria-label={t('security.findingUx.filters.disposition')}
            onChange={(value) => onDispositionChange?.(value)}
            options={dispositionOptions.map((value) => ({
              value,
              label: t(dispositionLabelKey(value)),
            }))}
            style={{ width: 150 }}
          />
          <Select<FindingSort>
            value={sort}
            aria-label={t('security.findingUx.filters.sort')}
            onChange={(value) => onSortChange?.(value)}
            options={[
              { value: 'lastSeenDesc', label: t('security.findingUx.filters.sortLastSeenDesc') },
              { value: 'lastSeenAsc', label: t('security.findingUx.filters.sortLastSeenAsc') },
              { value: 'severityDesc', label: t('security.findingUx.filters.sortSeverityDesc') },
              { value: 'severityAsc', label: t('security.findingUx.filters.sortSeverityAsc') },
              { value: 'titleAsc', label: t('security.findingUx.filters.sortTitleAsc') },
            ]}
            style={{ width: 170 }}
          />
          {filterActive && (
            <Button onClick={onResetFilters}>{t('security.filter.reset')}</Button>
          )}
        </div>
      )}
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
            : sortedFindings.map((finding) => {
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
