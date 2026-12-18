import { useCallback, useState } from 'react';
import { Alert, Button, Empty, Spin, Typography } from 'antd';
import { ReloadOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import { useTranslation } from 'react-i18next';
import { getScheduledOccurrences } from '../../api/ai';
import { describeScanReason, occurrenceScanId } from '../../components/schedule/cronSchedule';
import { useOpsResource } from '../../hooks/useOpsResource';
import type { ScheduleHistorySource } from '../../router/paths';
import type { AiScheduleOccurrence, AiScheduledTask } from '../../types';
import { occurrenceInstant } from '../../utils/timeZone';
import InspectionLogDrawer from './InspectionLogDrawer';

// Never render arbitrary diagnostics or snapshots, even in collapsed history items.
const scriptReasons: Record<string, string> = {
  MISSED_SLOT: 'scheduledRuns.missed',
  INVALID_SLOT: 'scheduledRuns.invalidSlot',
  EXECUTION_ACCOUNT_UNAVAILABLE: 'scheduledRuns.account',
  EMPTY_SCRIPT: 'scheduledRuns.emptyScript',
  SCHEDULE_PARAMETERS_REQUIRED: 'scheduled.resolveParameters',
  TARGET_COVERAGE_INCOMPLETE: 'scheduledRuns.coverage',
  WORKER_QUEUE_FULL: 'scheduledRuns.queueFull',
  SCHEDULE_TARGET_BUSY: 'scheduledRuns.targetBusy',
  SCHEDULE_CAPACITY_EXHAUSTED: 'scheduledRuns.capacity',
  DISPATCH_CONFIRMATION_UNAVAILABLE: 'scheduledRuns.signingUnavailable',
  SUBMISSION_FAILED: 'scheduledRuns.submission',
  CLAIM_EXPIRED: 'scheduledRuns.claimExpired',
  EXECUTION_EVIDENCE_INCOMPLETE: 'scheduledRuns.evidence',
  JOBS_FAILED: 'scheduledRuns.jobsFailed',
  CONFIRMATION_INVALID: 'scheduledRuns.confirmationInvalid',
  CONFIRMATION_REJECTED: 'reports.executionRejected',
  CONFIRMATION_EXPIRED: 'reports.executionExpired',
};

function ScriptReason({ record }: { record: AiScheduleOccurrence }) {
  const { t } = useTranslation();
  const code = record.reasonCode;
  const label = record.state === 'SKIPPED_OVERLAP' ? 'scheduledRuns.overlap'
    : typeof code === 'string' && Object.hasOwn(scriptReasons, code) ? scriptReasons[code]
    : ['SKIPPED', 'FAILED', 'UNKNOWN', 'CANCELLED'].includes(record.state) ? 'scheduledRuns.reasonUnavailable' : undefined;
  return label ? <span className="ops-record-meta">{t(label)}</span> : null;
}

function creationTime({ createdAtEpochMs, createdAt }: AiScheduleOccurrence) {
  const time = occurrenceInstant(createdAt, createdAtEpochMs);
  if (time) return time;
  // The legacy occurrence API serialized the UTC creation timestamp without a zone.
  if (createdAt && /^\d{4}-\d\d-\d\dT\d\d:\d\d(?::\d\d(?:\.\d{1,9})?)?$/.test(createdAt)) {
    return occurrenceInstant(`${createdAt}Z`) ?? undefined;
  }
}

function LocalTime({ value }: { value: string }) {
  // Include the offset so repeated wall times across a DST transition remain distinguishable.
  return <time dateTime={value} title={value}>{dayjs(value).format('YYYY-MM-DD HH:mm:ss [UTC]Z')}</time>;
}

function OccurrenceTimes({ record, created }: { record: AiScheduleOccurrence; created?: string }) {
  const { t } = useTranslation();
  const planned = occurrenceInstant(record.scheduledFor);
  const manual = /^(security-)?manual:/.test(record.slotKey);
  const calendar = record.calendar;
  return <div className="ops-cell">
    {planned && <span>{manual ? t('scheduledRuns.requested') : t('scheduledRuns.planned')} <LocalTime value={planned} /></span>}
    {calendar && <small>{calendar.timeZone} · {calendar.local.replace('T', ' ')} UTC{calendar.offset === 'Z' ? '' : calendar.offset}
      {' · '}{t(calendar.overlapPolicy === 'BOTH' ? 'calendar.both' : 'calendar.first')}</small>}
    <span className="ops-record-meta">
      <span>{t('common.createdAt')} {created ? <LocalTime value={created} /> : t('common.unknown')}</span>
      {record.definitionVersion != null && <span>v{record.definitionVersion}</span>}
    </span>
  </div>;
}

function runTone(state: AiScheduleOccurrence['state']) {
  if (state === 'COMPLETED') return 'active';
  if (state === 'FAILED') return 'error';
  if (['UNKNOWN', 'WAITING', 'PARTIAL', 'WAITING_EXPIRED', 'SKIPPED_OVERLAP'].includes(state)) return 'warning';
  if (state === 'SENT' || state === 'CLAIMED') return 'processing';
}

export default function ScheduledHistory({ task, source }: { task: AiScheduledTask; source?: ScheduleHistorySource }) {
  const { t } = useTranslation();
  const [reportId, setReportId] = useState<number>();
  const scanId = source?.scanId;
  const logId = source?.reportId;
  const load = useCallback(() => {
    if (scanId) return getScheduledOccurrences(task.id, 1, { scanId });
    if (logId) return getScheduledOccurrences(task.id, 1, { reportId: logId });
    return getScheduledOccurrences(task.id, 30);
  }, [task.id, scanId, logId]);
  const { loading, data, error, reload } = useOpsResource(load);
  const records = data?.filter(row => row.scheduledTaskId === task.id && (!source || (scanId
    ? row.state !== 'SKIPPED_OVERLAP' && occurrenceScanId(row) === scanId : row.reportId === logId)));
  const scanTask = task.taskType.toUpperCase() === 'SECURITY_SCAN';
  return <>
    <section className="es-detail-section">
      <div className="ops-work-toolbar">
        <h3 className="es-detail-heading ops-incident-target">{task.name}</h3>
        <Button type="text" icon={<ReloadOutlined aria-hidden />} onClick={reload} disabled={loading}>{t('common.refresh')}</Button>
      </div>
      {!source && <span className="ops-record-meta">{scanTask ? t('scheduled.occurrence.hint') : t('scheduledRuns.hint')}</span>}
    </section>
    {loading ? <Spin /> : error ? <Alert type="error" showIcon title={t('scheduled.occurrence.loadFailed')}
      action={<Button onClick={reload}>{t('common.retry')}</Button>} />
      : records?.length ? <ol className="ops-history-list" aria-label={t('scheduled.occurrence.title')}>
        {records.map(record => {
          // A schedule can change type. Prefer the historical occurrence over the current definition.
          const linkedScan = occurrenceScanId(record);
          const scan = linkedScan != null || /^security(-manual)?:/.test(record.slotKey)
            || (scanTask && !/^(slot|manual|cron):/.test(record.slotKey));
          const time = creationTime(record);
          const reason = scan ? describeScanReason(record, t) : null;
          const logId = record.reportId;
          const awaitingApproval = !scan && record.state === 'WAITING';
          return <li key={record.id}>
            <div className="ops-work-toolbar">
              <OccurrenceTimes record={record} created={time} />
              <span className="ops-plan-state" data-tone={runTone(record.state)}>
                {t(`${scan ? 'security.occurrenceState' : 'scheduledRuns.state'}.${record.state}`, { defaultValue: t('common.unknown') })}
              </span>
            </div>
            {scan ? reason && <span className="ops-record-meta">{reason}</span> : <ScriptReason record={record} />}
            {(awaitingApproval || record.taskId || logId != null || linkedScan != null) && <div className="ops-history-links">
              {logId != null && <Button type="link" onClick={() => setReportId(logId)}>
                {t('reports.title')} #{logId}
              </Button>}
              {linkedScan != null && <a href={`/security/scans/${linkedScan}`}>
                {record.state === 'SKIPPED_OVERLAP' ? t('security.schedUx.reasons.occupyingScanLink', { id: linkedScan })
                  : `${t('security.scans.scanId')} #${linkedScan}`}
              </a>}
              {awaitingApproval && !record.taskId && <a href="/ai/approval">{t('reports.reviewConfirmation')}</a>}
              {record.taskId && <Typography.Text copyable={{ text: record.taskId }}>
                <a href={`/task?taskId=${encodeURIComponent(record.taskId)}`}>
                  {awaitingApproval ? t('reports.reviewConfirmation') : t('hostDetail.taskId')} · {record.taskId}
                </a>
              </Typography.Text>}
            </div>}
          </li>;
        })}
      </ol> : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('security.schedules.noOccurrence')} />}
    <InspectionLogDrawer id={reportId} close={() => setReportId(undefined)} fromHistory />
  </>;
}
