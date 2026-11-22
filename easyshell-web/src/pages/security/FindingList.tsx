import { Button, Table, Tag, Typography } from 'antd';
import type { ColumnsType } from 'antd/es/table';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import type {
  SecurityConfidence,
  SecurityDisposition,
  SecurityFindingSummary,
  SecurityFindingType,
  SecuritySeverity,
} from '../../api/security';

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

  const columns: ColumnsType<SecurityFindingSummary> = [
    {
      title: t('security.list.title'),
      dataIndex: 'title',
      key: 'title',
      width: 300,
      render: (title: string, record) => (
        <Button
          type="link"
          style={{ height: 'auto', padding: 0, textAlign: 'start', whiteSpace: 'normal' }}
          onClick={(event) => {
            event.stopPropagation();
            onOpen(record);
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
        <Tag color={severityColor[severity]}>{t(severityLabelKey(severity))}</Tag>
      ),
    },
    {
      title: t('security.list.type'),
      dataIndex: 'type',
      key: 'type',
      width: 150,
      render: (type: SecurityFindingType) => <Tag>{t(typeLabelKey(type))}</Tag>,
    },
    {
      title: t('security.list.confidence'),
      dataIndex: 'confidence',
      key: 'confidence',
      width: 120,
      render: (confidence: SecurityConfidence) => (
        <Tag color={confidenceColor[confidence]}>{t(confidenceLabelKey(confidence))}</Tag>
      ),
    },
    {
      title: t('security.list.host'),
      key: 'host',
      width: 190,
      render: (_, record) => (
        <div>
          <Typography.Text>{record.agentId}</Typography.Text>
          <div>
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              {record.generation == null
                ? t('security.list.generationUnknown')
                : t('security.list.generation', { generation: record.generation })}
            </Typography.Text>
          </div>
        </div>
      ),
    },
    {
      title: t('security.filter.disposition'),
      dataIndex: 'disposition',
      key: 'disposition',
      width: 120,
      render: (disposition: SecurityDisposition) => (
        <Tag color={dispositionColor[disposition]}>{t(dispositionLabelKey(disposition))}</Tag>
      ),
    },
    {
      title: t('security.list.lastSeen'),
      dataIndex: 'lastSeenAt',
      key: 'lastSeenAt',
      width: 170,
      render: (value: string | null) => formatTime(value, t('security.list.never')),
    },
  ];

  return (
    <Table<SecurityFindingSummary>
      rowKey="id"
      columns={columns}
      dataSource={findings}
      loading={loading}
      scroll={{ x: 1160 }}
      locale={{ emptyText: t('security.list.empty') }}
      onRow={(record) => ({
        onClick: () => onOpen(record),
        style: { cursor: 'pointer' },
      })}
      pagination={{
        current: page + 1,
        pageSize,
        total,
        showSizeChanger: true,
        showTotal: (count) => t('common.total', { count }),
        onChange: (nextPage, nextSize) => onPageChange(nextPage - 1, nextSize),
      }}
    />
  );
}
