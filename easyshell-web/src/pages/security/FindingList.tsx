import { Pagination, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import type {
  SecurityConfidence,
  SecurityDisposition,
  SecurityFindingSummary,
  SecurityFindingType,
  SecuritySeverity,
} from '../../api/security';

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
  `security.disposition.${disposition}`;
const typeLabelKey = (type: SecurityFindingType) => `security.type.${type}`;
const confidenceLabelKey = (confidence: SecurityConfidence) =>
  `security.confidence.${confidence}`;

export interface FindingListProps {
  findings: SecurityFindingSummary[];
  loading: boolean;
  /** Zero-based page index, matching the server contract. */
  page: number;
  pageSize: number;
  total: number;
  onPageChange: (page: number, pageSize: number) => void;
  onOpen: (finding: SecurityFindingSummary) => void;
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
}: FindingListProps) {
  const { t } = useTranslation();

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
            ? (
                <div className="security-risk-empty">
                  <Typography.Text type="secondary">{t('security.list.empty')}</Typography.Text>
                </div>
              )
            : findings.map((finding) => (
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
                      <Tag color={finding.severity === 'HIGH' ? 'red' : finding.severity === 'MEDIUM' ? 'orange' : 'blue'}>
                        {t(severityLabelKey(finding.severity))}
                      </Tag>
                      <Tag>{t(typeLabelKey(finding.type))}</Tag>
                      <Tag color={confidenceColor[finding.confidence]}>
                        {t(confidenceLabelKey(finding.confidence))}
                      </Tag>
                    </span>
                  </span>
                  <span className="security-risk-meta">
                    <span>
                      <em>{t('security.list.host')}</em>
                      <strong>{finding.agentId}</strong>
                      <small>
                        {finding.generation == null
                          ? t('security.list.generationUnknown')
                          : t('security.list.generation', { generation: finding.generation })}
                      </small>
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
              ))}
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
