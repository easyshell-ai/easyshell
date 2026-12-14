import { useCallback, useState } from 'react';
import { Alert, Button, Empty, Spin, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { getScheduledOccurrences } from '../../api/ai';
import { classifyScheduleReason } from '../../components/schedule/cronSchedule';
import { useOpsResource } from '../../hooks/useOpsResource';
import { operationError } from '../../i18n/visibleError';
import type { AiScheduleOccurrence, AiScheduledTask } from '../../types';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { formatDateTime } from '../../utils/format';
import InspectionLogDrawer from './InspectionLogDrawer';

function RunReason({ raw }: { raw: string }) {
  const { t } = useTranslation();
  const reason = classifyScheduleReason(raw);
  const explanation = !reason || reason.codeKey === 'OTHER'
    ? operationError(t, { message: raw }, 'aiOps.feedback.diagnostic')
    : t(`security.schedUx.reasons.${reason.codeKey}`, { detail: maskChatSecrets(reason.detail ?? '') });
  return <>
    <details className="ops-raw">
      <summary>{explanation}</summary>
      <pre>{maskChatSecrets(raw)}</pre>
    </details>
    {reason?.codeKey === 'OVERLAP' && reason.occupyingScanId != null &&
      <a href={`/security/scans/${reason.occupyingScanId}`}>
        {t('security.schedUx.reasons.occupyingScanLink', { id: reason.occupyingScanId })}
      </a>}
  </>;
}

function runTone(state: AiScheduleOccurrence['state']) {
  if (state === 'COMPLETED') return 'active';
  if (state === 'FAILED') return 'error';
  if (state === 'UNKNOWN' || state === 'WAITING') return 'warning';
  if (state === 'SENT' || state === 'CLAIMED') return 'processing';
}

export default function ScheduledHistory({ task }: { task: AiScheduledTask }) {
  const { t } = useTranslation();
  const [reportId, setReportId] = useState<number>();
  const load = useCallback(() => getScheduledOccurrences(task.id, 30), [task.id]);
  const { loading, data, error, reload } = useOpsResource(load);
  return <>
    <section className="es-detail-section">
      <h3 className="es-detail-heading ops-incident-target">{task.name}</h3>
      <span className="ops-record-meta">{t('scheduled.occurrence.hint')}</span>
    </section>
    {loading ? <Spin /> : error ? <Alert type="error" showIcon title={t('scheduled.occurrence.loadFailed')}
      action={<Button onClick={reload}>{t('common.retry')}</Button>} />
      : data?.length ? <ol className="ops-history-list" aria-label={t('scheduled.occurrence.time')}>
        {data.map(record => {
          const time = record.createdAtEpochMs != null ? new Date(record.createdAtEpochMs).toISOString() : record.createdAt;
          const raw = record.skipReason || record.error;
          const logId = record.reportId;
          return <li key={record.id}>
            <div className="ops-work-toolbar">
              <time dateTime={time}>{formatDateTime(time)}</time>
              <span className="ops-plan-state" data-tone={runTone(record.state)}>
                {t(`security.occurrenceState.${record.state}`, { defaultValue: t('common.unknown') })}
              </span>
            </div>
            {raw && <RunReason raw={raw} />}
            {(record.taskId || logId != null || record.scanId != null) && <div className="ops-history-links">
              {logId != null && <Button type="link" onClick={() => setReportId(logId)}>
                {t('reports.title')} #{logId}
              </Button>}
              {record.scanId != null && <a href={`/security/scans/${record.scanId}`}>{t('security.scans.scanId')} #{record.scanId}</a>}
              {record.taskId && <Typography.Text copyable={{ text: record.taskId }}>
                <a href={`/task?taskId=${encodeURIComponent(record.taskId)}`}>{t('hostDetail.taskId')} · {record.taskId}</a>
              </Typography.Text>}
            </div>}
          </li>;
        })}
      </ol> : <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description={t('security.schedules.noOccurrence')} />}
    <InspectionLogDrawer id={reportId} close={() => setReportId(undefined)} />
  </>;
}
