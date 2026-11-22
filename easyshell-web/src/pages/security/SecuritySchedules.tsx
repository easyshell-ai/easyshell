import { useCallback, useEffect, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Empty,
  Space,
  Table,
  Tag,
  Tooltip,
  Typography,
  theme,
} from 'antd';
import type { ColumnsType } from 'antd/es/table';
import {
  EditOutlined,
  FileSearchOutlined,
  PlusOutlined,
  ReloadOutlined,
} from '@ant-design/icons';
import { useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import { getScheduledOccurrences, getScheduledTasks } from '../../api/ai';
import {
  getSecurityScan,
  securityRequestError,
  type SecurityScanStatus,
} from '../../api/security';
import type { AiScheduledTask, AiScheduleOccurrence } from '../../types';
import {
  parseSecurityPolicy,
  type SecurityPolicySeverity,
} from './securityPolicy';

type SecurityTask = AiScheduledTask & {
  securityPolicyJson?: string | null;
  definitionVersion?: number | null;
};

/** The typed security occurrence columns are additive on the shared occurrence record. */
type SecurityOccurrence = Omit<AiScheduleOccurrence, 'state'> & {
  state: string;
  scanId?: number | null;
  runId?: string | null;
  skipReason?: string | null;
  scheduledFor?: string | null;
  definitionVersion?: number | null;
};

const CHANNEL_LABEL_KEYS: Record<string, string> = {
  telegram: 'scheduled.channel.telegram',
  discord: 'scheduled.channel.discord',
  dingtalk: 'scheduled.channel.dingtalk',
  feishu: 'scheduled.channel.feishu',
  slack: 'scheduled.channel.slack',
  'wechat-work': 'scheduled.channel.wechatWork',
};

const occurrenceColor: Record<string, string> = {
  CLAIMED: 'default',
  SENT: 'blue',
  WAITING: 'gold',
  COMPLETED: 'green',
  FAILED: 'red',
  CANCELLED: 'default',
  SKIPPED: 'default',
  SKIPPED_OVERLAP: 'orange',
  UNKNOWN: 'volcano',
};

const scanStatusColor: Record<SecurityScanStatus, string> = {
  PENDING: 'default',
  RUNNING: 'processing',
  WAITING: 'gold',
  COMPLETED: 'green',
  PARTIAL: 'orange',
  FAILED: 'red',
  CANCELLED: 'default',
};

const severityColor: Record<SecurityPolicySeverity, string> = {
  HIGH: 'red',
  MEDIUM: 'orange',
  LOW: 'blue',
};

export interface SecuritySchedulesProps {
  /** Switch to the scan history and open this concrete scan. */
  onOpenScan?: (scanId: number) => void;
}

export default function SecuritySchedules({ onOpenScan }: SecuritySchedulesProps) {
  const { t } = useTranslation();
  const { token } = theme.useToken();
  const navigate = useNavigate();
  const [tasks, setTasks] = useState<SecurityTask[]>([]);
  const [latest, setLatest] = useState<Record<number, SecurityOccurrence | null>>({});
  const [scanStatuses, setScanStatuses] = useState<Record<number, SecurityScanStatus | null>>({});
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const requestRef = useRef(0);

  const load = useCallback(async () => {
    const request = ++requestRef.current;
    setLoading(true);
    setError(null);
    try {
      const response = await getScheduledTasks();
      if (request !== requestRef.current) return;
      if (response.code !== 200 || !response.data) {
        setTasks([]);
        setLatest({});
        setScanStatuses({});
        setError(response.message || t('security.schedules.fetchFailed'));
        return;
      }

      const securityTasks = (response.data as SecurityTask[]).filter(
        (task) => task.taskType?.toUpperCase() === 'SECURITY_SCAN',
      );
      setTasks(securityTasks);

      const occurrenceEntries = await Promise.all(
        securityTasks.map(async (task) => {
          try {
            const occurrence = await getScheduledOccurrences(task.id, 1);
            return [
              task.id,
              occurrence.code === 200
                ? ((occurrence.data?.[0] ?? null) as SecurityOccurrence | null)
                : null,
            ] as const;
          } catch {
            return [task.id, null] as const;
          }
        }),
      );
      if (request !== requestRef.current) return;
      const latestMap = Object.fromEntries(occurrenceEntries) as Record<
        number,
        SecurityOccurrence | null
      >;
      setLatest(latestMap);

      const scanIds = Array.from(
        new Set(
          occurrenceEntries
            .map(([, occurrence]) => occurrence?.scanId)
            .filter((id): id is number => typeof id === 'number'),
        ),
      );
      const scanEntries = await Promise.all(
        scanIds.map(async (scanId) => {
          try {
            const scan = await getSecurityScan(scanId);
            return [scanId, scan.code === 200 && scan.data ? scan.data.status : null] as const;
          } catch {
            return [scanId, null] as const;
          }
        }),
      );
      if (request !== requestRef.current) return;
      setScanStatuses(
        Object.fromEntries(scanEntries) as Record<number, SecurityScanStatus | null>,
      );
    } catch (requestError) {
      if (request !== requestRef.current) return;
      setError(securityRequestError(requestError, t('security.schedules.fetchFailed')));
    } finally {
      if (request === requestRef.current) setLoading(false);
    }
  }, [t]);

  useEffect(() => {
    void load();
    return () => {
      ++requestRef.current;
    };
  }, [load]);

  const goCreate = () => navigate('/ai/scheduled?taskType=SECURITY_SCAN&create=1');
  const goEdit = (id: number) =>
    navigate(`/ai/scheduled?taskType=SECURITY_SCAN&edit=${id}`);

  const channelLabel = (key: string) => {
    const labelKey = CHANNEL_LABEL_KEYS[key];
    return labelKey ? t(labelKey) : key;
  };

  const policyCell = (record: SecurityTask) => {
    const parsed = parseSecurityPolicy(record.securityPolicyJson);
    if (parsed.invalid) {
      return <Tag color="red">{t('security.schedules.policyInvalid')}</Tag>;
    }
    if (parsed.missing) {
      return <Tag>{t('security.schedules.policyMissing')}</Tag>;
    }

    const severity = parsed.values.minimumSeverity;
    const channels = parsed.values.channels ?? [];
    const events = parsed.values.events ?? [];
    return (
      <Space orientation="vertical" size={4}>
        <Space size={4} wrap>
          {severity && (
            <Tag color={severityColor[severity]}>{t(`security.severity.${severity}`)}</Tag>
          )}
          {channels.length === 0 ? (
            <Typography.Text type="secondary">
              {t('security.policy.dashboardOnly')}
            </Typography.Text>
          ) : (
            channels.map((channel) => <Tag key={channel}>{channelLabel(channel)}</Tag>)
          )}
        </Space>
        <Tooltip
          title={events.map((event) => t(`security.policy.event.${event}`)).join(', ')}
        >
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {events.length === 0
              ? t('security.policy.noEvents')
              : t('security.policy.eventsSummary', { count: events.length })}
          </Typography.Text>
        </Tooltip>
      </Space>
    );
  };

  const latestCell = (record: SecurityTask) => {
    const occurrence = latest[record.id];
    if (!occurrence) {
      return (
        <Typography.Text type="secondary">
          {t('security.schedules.noOccurrence')}
        </Typography.Text>
      );
    }
    const reason = occurrence.skipReason || occurrence.error;
    const scanStatus =
      occurrence.scanId == null ? null : scanStatuses[occurrence.scanId] ?? null;
    return (
      <Space orientation="vertical" size={2}>
        <Tooltip title={reason || undefined}>
          <Tag color={occurrenceColor[occurrence.state] || 'default'}>
            {t(`security.occurrenceState.${occurrence.state}`, {
              defaultValue: occurrence.state,
            })}
          </Tag>
        </Tooltip>
        {scanStatus && (
          <Tag color={scanStatusColor[scanStatus]}>
            {t(`security.scanStatus.${scanStatus}`)}
          </Tag>
        )}
        {reason && (occurrence.state === 'SKIPPED' || occurrence.state === 'SKIPPED_OVERLAP') && (
          <Typography.Text
            type="secondary"
            ellipsis
            style={{ maxWidth: 220, fontSize: 12 }}
          >
            {reason}
          </Typography.Text>
        )}
      </Space>
    );
  };

  const columns: ColumnsType<SecurityTask> = [
    {
      title: t('scheduled.col.name'),
      dataIndex: 'name',
      key: 'name',
      width: 210,
      render: (name: string, record) => (
        <Space orientation="vertical" size={2}>
          <Typography.Text strong>{name}</Typography.Text>
          <Tag color={record.enabled ? 'green' : 'default'}>
            {record.enabled
              ? t('security.schedules.enabled')
              : t('security.schedules.disabled')}
          </Tag>
        </Space>
      ),
    },
    {
      title: t('scheduled.col.cronExpression'),
      dataIndex: 'cronExpression',
      key: 'cronExpression',
      width: 170,
      render: (cron: string, record) => (
        <Space orientation="vertical" size={2}>
          <code
            style={{
              padding: '2px 6px',
              borderRadius: 4,
              background: token.colorFillTertiary,
              fontSize: 12,
            }}
          >
            {cron}
          </code>
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {record.timeZone || 'Asia/Shanghai'}
          </Typography.Text>
        </Space>
      ),
    },
    {
      title: t('security.schedules.targets'),
      key: 'targets',
      width: 150,
      render: (_, record) => {
        const count = record.targetIds
          ? record.targetIds.split(',').filter((value) => value.trim() !== '').length
          : 0;
        return (
          <Space orientation="vertical" size={2}>
            <Tag>{t(`scheduled.targetType.${record.targetType}`, { defaultValue: record.targetType })}</Tag>
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              {t('security.schedules.targetSummary', { count })}
            </Typography.Text>
          </Space>
        );
      },
    },
    {
      title: t('security.schedules.notifyPolicy'),
      key: 'notifyPolicy',
      width: 240,
      render: (_, record) => policyCell(record),
    },
    {
      title: t('security.schedules.latestOccurrence'),
      key: 'latestOccurrence',
      width: 190,
      render: (_, record) => latestCell(record),
    },
    {
      title: t('scheduled.col.lastRun'),
      dataIndex: 'lastRunAt',
      key: 'lastRunAt',
      width: 170,
      render: (value: string | null) => (
        <Typography.Text type="secondary" style={{ fontSize: 13 }}>
          {value ? dayjs(value).format('YYYY-MM-DD HH:mm:ss') : t('security.schedules.never')}
        </Typography.Text>
      ),
    },
    {
      title: t('scheduled.col.actions'),
      key: 'actions',
      width: 190,
      render: (_, record) => {
        const scanId = latest[record.id]?.scanId;
        return (
          <Space size={4} wrap>
            <Button
              type="link"
              size="small"
              icon={<EditOutlined />}
              onClick={() => goEdit(record.id)}
            >
              {t('security.schedules.edit')}
            </Button>
            {scanId != null && onOpenScan && (
              <Button
                type="link"
                size="small"
                icon={<FileSearchOutlined />}
                onClick={() => onOpenScan(scanId)}
              >
                {t('security.schedules.openScan')}
              </Button>
            )}
          </Space>
        );
      },
    },
  ];

  return (
    <Space
      orientation="vertical"
      size="middle"
      style={{ width: '100%' }}
      data-testid="security-schedules"
    >
      <Alert type="info" showIcon title={t('security.schedules.intro')} />

      <div
        style={{
          display: 'flex',
          justifyContent: 'space-between',
          alignItems: 'center',
          gap: 12,
          flexWrap: 'wrap',
        }}
      >
        <Typography.Title level={5} style={{ margin: 0 }}>
          {t('security.schedules.title')}
        </Typography.Title>
        <Space wrap>
          <Button icon={<ReloadOutlined />} onClick={() => void load()} loading={loading}>
            {t('common.refresh')}
          </Button>
          <Button type="primary" icon={<PlusOutlined />} onClick={goCreate}>
            {t('security.schedules.create')}
          </Button>
        </Space>
      </div>

      {error && (
        <Alert
          type="error"
          showIcon
          title={error}
          action={
            <Button size="small" onClick={() => void load()}>
              {t('common.retry')}
            </Button>
          }
        />
      )}

      {!loading && tasks.length === 0 && !error ? (
        <div
          data-testid="security-schedules-empty"
          style={{
            background: token.colorBgContainer,
            borderRadius: token.borderRadius,
            padding: 48,
            textAlign: 'center',
          }}
        >
          <Empty description={t('security.schedules.empty')} />
          <Typography.Paragraph type="secondary" style={{ marginBottom: 16 }}>
            {t('security.schedules.emptyHint')}
          </Typography.Paragraph>
          <Button type="primary" icon={<PlusOutlined />} onClick={goCreate}>
            {t('security.schedules.create')}
          </Button>
        </div>
      ) : (
        <div
          style={{
            background: token.colorBgContainer,
            borderRadius: token.borderRadius,
          }}
        >
          <Table<SecurityTask>
            rowKey="id"
            columns={columns}
            dataSource={tasks}
            loading={loading}
            pagination={false}
            scroll={{ x: 1320 }}
            locale={{ emptyText: t('security.schedules.empty') }}
          />
        </div>
      )}
    </Space>
  );
}
