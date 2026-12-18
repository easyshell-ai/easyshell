import { useCallback, useEffect, useRef, useState } from 'react';
import {
  Alert,
  Button,
  Empty,
  Space,
  Spin,
  Tag,
  Tooltip,
  Typography,
} from 'antd';
import {
  EditOutlined,
  FileSearchOutlined,
  PlusOutlined,
  ReloadOutlined,
} from '@ant-design/icons';
import { useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import dayjs from 'dayjs';
import { NextRunTime } from '../../components/schedule/CalendarFields';
import { occurrenceInstant } from '../../utils/timeZone';
import { getScheduledOccurrences, getScheduledTasks } from '../../api/ai';
import {
  getSecurityScan,
  securityRequestError,
  type SecurityScanStatus,
} from '../../api/security';
import {
  classifyScheduleReason,
  describeCronSchedule,
} from '../../components/schedule/cronSchedule';
import type { AiScheduledTask, AiScheduleOccurrence } from '../../types';
import { securityScanDetailPath } from './securityNavigation';
import {
  SECURITY_POLICY_SEVERITIES,
  parseSecurityPolicy,
  type SecurityPolicySeverity,
} from './securityPolicy';

type SecurityTask = AiScheduledTask & {
  securityPolicyJson?: string | null;
  definitionVersion?: number | null;
};

type SecurityOccurrence = Omit<AiScheduleOccurrence, 'state'> & {
  state: string;
  scanId?: number | null;
  runId?: string | null;
  skipReason?: string | null;
  scheduledFor?: string | null;
  definitionVersion?: number | null;
};

const CHANNEL_LABEL_KEYS: Record<string, string> = {
  inapp: 'scheduled.channel.inapp',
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
  PARTIAL: 'orange',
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
  onOpenScan?: (scanId: number) => void;
}

export default function SecuritySchedules({ onOpenScan }: SecuritySchedulesProps) {
  const { t, i18n } = useTranslation();
  const navigate = useNavigate();
  const [tasks, setTasks] = useState<SecurityTask[]>([]);
  const [latest, setLatest] = useState<Record<number, SecurityOccurrence | null>>({});
  const [scanStatuses, setScanStatuses] = useState<Record<number, SecurityScanStatus | null>>({});
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const requestRef = useRef(0);

  const openScan = (scanId: number) => {
    if (onOpenScan) {
      onOpenScan(scanId);
      return;
    }
    navigate(securityScanDetailPath(scanId));
  };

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
    const reqRef = requestRef;
    void load();
    return () => {
      ++reqRef.current;
    };
  }, [load]);

  const goCreate = () => navigate('/ai/inspection?tab=schedules&taskType=SECURITY_SCAN&create=1');
  const goEdit = (id: number) =>
    navigate(`/ai/inspection?tab=schedules&taskType=SECURITY_SCAN&edit=${id}`);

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

    const bySev = parsed.values.channelsBySeverity;
    const events = parsed.values.events ?? [];

    if (bySev) {
      return (
        <Space orientation="vertical" size={4}>
          {SECURITY_POLICY_SEVERITIES.map((sev) => {
            const chs = bySev[sev] ?? [];
            return (
              <Space key={sev} size={4} wrap>
                <Tag color={severityColor[sev]}>{t(`security.severity.${sev}`)}</Tag>
                {chs.length === 0 ? (
                  <Typography.Text type="secondary" style={{ fontSize: 12 }}>
                    {t('security.policy.dashboardOnly')}
                  </Typography.Text>
                ) : (
                  chs.map((ch) => <Tag key={`${sev}-${ch}`}>{channelLabel(ch)}</Tag>)
                )}
              </Space>
            );
          })}
          <Tooltip title={events.map((event) => t(`security.policy.event.${event}`)).join(', ')}>
            <Typography.Text type="secondary" style={{ fontSize: 12 }}>
              {events.length === 0
                ? t('security.policy.noEvents')
                : t('security.policy.eventsSummary', { count: events.length })}
            </Typography.Text>
          </Tooltip>
        </Space>
      );
    }

    const severity = parsed.values.minimumSeverity;
    const channels = parsed.values.channels ?? [];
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
        <Tooltip title={events.map((event) => t(`security.policy.event.${event}`)).join(', ')}>
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {events.length === 0
              ? t('security.policy.noEvents')
              : t('security.policy.eventsSummary', { count: events.length })}
          </Typography.Text>
        </Tooltip>
      </Space>
    );
  };

  const renderTranslatedReason = (rawReason: string) => {
    const classified = classifyScheduleReason(rawReason);
    if (!classified) return null;
    const text =
      classified.codeKey === 'OTHER'
        ? rawReason
        : t(`security.schedUx.reasons.${classified.codeKey}`, {
            detail: classified.detail ?? '',
          });
    return (
      <Space orientation="vertical" size={2}>
        <Tooltip title={rawReason}>
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {text}
          </Typography.Text>
        </Tooltip>
        {classified.occupyingScanId != null && (
          <Button
            size="small"
            type="link"
            style={{ padding: 0, height: 'auto', fontSize: 12 }}
            onClick={() => openScan(classified.occupyingScanId!)}
          >
            {t('security.schedUx.reasons.occupyingScanLink', {
              id: classified.occupyingScanId,
            })}
          </Button>
        )}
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
        <Space size={4} wrap>
          <Tooltip title={reason || undefined}>
            <Tag color={occurrenceColor[occurrence.state] || 'default'}>
              {occurrence.state === 'PARTIAL' ? t('security.scanStatus.PARTIAL') : t(`security.occurrenceState.${occurrence.state}`, {
                defaultValue: t('common.unknown'),
              })}
            </Tag>
          </Tooltip>
          {scanStatus && (
            <Tag color={scanStatusColor[scanStatus]}>
              {t(`security.scanStatus.${scanStatus}`)}
            </Tag>
          )}
        </Space>
        {reason && renderTranslatedReason(reason)}
      </Space>
    );
  };

  return (
    <div className="security-schedules" data-testid="security-schedules">
      <div className="security-section-head">
        <div>
          <span className="security-kicker">{t('security.console.planKicker')}</span>
          <Typography.Title level={5} className="security-section-title">
            {t('security.schedules.title')}
          </Typography.Title>
        </div>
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

      {loading && tasks.length === 0 ? (
        <div className="security-schedules-loading">
          <Spin size="small" />
        </div>
      ) : !loading && tasks.length === 0 && !error ? (
        <div className="security-schedules-empty" data-testid="security-schedules-empty">
          <Empty description={t('security.schedules.empty')} />
          <Typography.Text type="secondary">{t('security.schedules.emptyHint')}</Typography.Text>
          <Button type="primary" icon={<PlusOutlined />} onClick={goCreate}>
            {t('security.schedules.create')}
          </Button>
        </div>
      ) : (
        <div className="security-plan-list">
          {tasks.map((task) => {
            const scanId = latest[task.id]?.scanId;
            const targetCount = task.targetIds
              ? task.targetIds.split(',').filter((value) => value.trim() !== '').length
              : 0;
            const zone = task.timeZone || 'Asia/Shanghai';
            const friendlyFreq = describeCronSchedule(
              task.cronExpression,
              t,
              i18n.language,
            );
            const nextRun = occurrenceInstant(task.nextRunAt, task.nextRunAtEpochMs);

            return (
              <article
                key={task.id}
                className="security-plan"
                data-enabled={task.enabled}
                data-testid={`security-schedule-row-${task.id}`}
              >
                <div className="security-plan-head">
                  <div className="security-plan-name">
                    <strong>{task.name}</strong>
                    <Tag color={task.enabled ? 'green' : 'default'}>
                      {task.enabled
                        ? t('security.schedules.enabled')
                        : t('security.schedules.disabled')}
                    </Tag>
                  </div>
                  <Space size={4} wrap>
                    <Button
                      type="link"
                      size="small"
                      icon={<EditOutlined />}
                      onClick={() => goEdit(task.id)}
                    >
                      {t('security.schedules.edit')}
                    </Button>
                    {scanId != null && (
                      <Button
                        type="link"
                        size="small"
                        icon={<FileSearchOutlined />}
                        onClick={() => openScan(scanId)}
                      >
                        {t('security.schedules.openScan')}
                      </Button>
                    )}
                  </Space>
                </div>
                <div className="security-plan-grid">
                  <div className="security-plan-cell">
                    <span>{t('scheduled.col.cronExpression')}</span>
                    <strong>{friendlyFreq}</strong>
                    <code>{task.cronExpression}</code>
                    <small>{zone}</small>
                  </div>
                  <div className="security-plan-cell">
                    <span>{t('security.schedules.targets')}</span>
                    <Tag>
                      {t(`scheduled.targetType.${task.targetType}`, {
                        defaultValue: t('common.unknown'),
                      })}
                    </Tag>
                    <small>{t('security.schedules.targetSummary', { count: targetCount })}</small>
                  </div>
                  <div className="security-plan-cell">
                    <span>{t('security.schedules.notifyPolicy')}</span>
                    {policyCell(task)}
                  </div>
                  <div className="security-plan-cell">
                    <span>{t('security.schedules.latestOccurrence')}</span>
                    {latestCell(task)}
                  </div>
                  <div className="security-plan-cell">
                    <span>
                      {t('scheduled.col.lastRun')} / {t('security.schedUx.freq.nextRunCol')}
                    </span>
                    <small>
                      {task.lastRunAt
                        ? dayjs(task.lastRunAt).format('YYYY-MM-DD HH:mm:ss')
                        : t('security.schedules.never')}
                    </small>
                    {nextRun && (
                      <small style={{ color: 'var(--es-color-primary)' }}>
                        {t('security.schedUx.freq.nextRunCol')}: <NextRunTime instant={nextRun} zone={zone} />
                      </small>
                    )}
                  </div>
                </div>
              </article>
            );
          })}
        </div>
      )}
    </div>
  );
}
