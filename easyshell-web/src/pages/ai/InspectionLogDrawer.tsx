import { useCallback, useEffect, useRef } from 'react';
import { Alert, Button, Spin } from 'antd';
import { AuditOutlined, HistoryOutlined, PlayCircleOutlined, ReloadOutlined } from '@ant-design/icons';
import { useTranslation } from 'react-i18next';
import { getInspectReport } from '../../api/ai';
import DetailActionLink from '../../components/common/DetailActionLink';
import DetailDrawer from '../../components/common/DetailDrawer';
import MarkdownContent from '../../components/MarkdownContent';
import { useOpsResource } from '../../hooks/useOpsResource';
import { scheduleHistoryPath } from '../../router/paths';
import { operationError } from '../../i18n/visibleError';
import { maskChatSecrets } from '../../utils/chatDisplay';
import { formatDateTime } from '../../utils/format';
import { reportStatusMap, taskTypeMap } from '../../utils/status';
import './ai-ops.css';

const diagnosticStates = new Set(['blocked', 'unknown', 'running', 'pending_confirmation']);
const unsettledPostprocessing = new Set([
  'pending', 'processing_unknown', 'notification_unknown', 'analysis_failed_notify_unknown',
]);

export function ReportStatus({ status }: { status: string }) {
  const { t } = useTranslation();
  const info = reportStatusMap[status.toLowerCase()];
  return <span className="ops-plan-state" data-tone={info?.color}>{info ? t(info.label) : status}</span>;
}

function InspectionLog({ id, fromHistory }: { id: number; fromHistory: boolean }) {
  const { t } = useTranslation();
  const load = useCallback(() => getInspectReport(id), [id]);
  const { data: detail, loading, error, reload } = useOpsResource(load);
  const refreshes = useRef(0);
  const unsettled = detail?.id === id && (['running', 'pending_confirmation'].includes(detail.status.toLowerCase())
    || unsettledPostprocessing.has(detail.postprocessState ?? ''));
  useEffect(() => {
    // The durable claim can outlive a crashed worker. Bound reads and never replay the action.
    if (!unsettled || error || refreshes.current >= 36) return;
    const timer = window.setInterval(() => {
      if (document.hidden) return;
      window.clearInterval(timer);
      refreshes.current++;
      reload();
    }, 5000);
    return () => window.clearInterval(timer);
  }, [unsettled, detail, error, reload]);
  if (loading) return <Spin />;
  if (error || !detail || detail.id !== id) return <Alert type="error" showIcon title={t('reports.detailUnavailable')}
    action={<Button onClick={reload}>{t('common.retry')}</Button>} />;
  const status = detail.status.toLowerCase();
  const diagnostic = diagnosticStates.has(status) ? detail.aiAnalysis?.trim() : undefined;
  const analysis = diagnostic ? undefined : detail.aiAnalysis?.trim();
  const taskType = taskTypeMap[detail.taskType]?.label;
  return <>
    <section className="es-detail-section">
      <div className="es-detail-section-bar">
        <h3 className="es-detail-heading ops-incident-target">{detail.taskName}</h3>
        <div className="es-detail-actions">
          <ReportStatus status={status} />
          {unsettled && <Button type="text" size="small" icon={<ReloadOutlined />} onClick={reload}>{t('common.refresh')}</Button>}
        </div>
      </div>
      <div className="es-detail-meta">
        <span>{taskType ? t(taskType) : detail.taskType}</span>
        <time dateTime={detail.createdAt}>{formatDateTime(detail.createdAt)}</time>
      </div>
      {detail.targetSummary && <div>{t('reports.detail.target')} · {detail.targetSummary}</div>}
      {status === 'pending_confirmation' && <Alert type="warning" showIcon title={t('reports.pendingConfirmationHint')} />}
      <div className="ops-detail-actions">
        {!fromHistory && detail.scheduledTaskId > 0 && <DetailActionLink icon={<HistoryOutlined />}
          href={scheduleHistoryPath(detail.scheduledTaskId, { reportId: detail.id })}>{t('scheduled.occurrence.title')}</DetailActionLink>}
        {detail.executionTaskId && <DetailActionLink icon={<PlayCircleOutlined />} to={`/task?taskId=${encodeURIComponent(detail.executionTaskId)}`}>
          {t('aiOps.executionTask')}
        </DetailActionLink>}
        {status === 'pending_confirmation' && <DetailActionLink icon={<AuditOutlined />}
          href={detail.pendingTaskId ? `/task?taskId=${encodeURIComponent(detail.pendingTaskId)}` : '/ai/approval'}>
          {t('reports.reviewConfirmation')}
        </DetailActionLink>}
      </div>
      {diagnostic && <>
        <Alert showIcon type="warning" title={operationError(t, { message: diagnostic }, 'aiOps.feedback.diagnostic')} />
        <details className="ops-raw">
          <summary>{t('aiOps.feedback.diagnostic')}</summary>
          <pre>{maskChatSecrets(diagnostic)}</pre>
        </details>
      </>}
    </section>
    {analysis && <section className="es-detail-section">
      <h4 className="es-detail-section-title">{t('reports.detail.aiAnalysis')}</h4>
      <MarkdownContent content={analysis} hideImages />
    </section>}
    {(detail.scriptOutput || !diagnostic && status !== 'pending_confirmation') && <section className="es-detail-section">
      <h4 className="es-detail-section-title">{t('reports.detail.scriptOutput')}</h4>
      {detail.scriptOutput ? <pre className="es-detail-code">{detail.scriptOutput}</pre>
        : <span className="ops-record-meta">{t('reports.detail.noOutput')}</span>}
    </section>}
    {detail.postprocessState && <section className="es-detail-section">
      <h4 className="es-detail-section-title">{t('reports.postprocess')}</h4>
      <span>{t(`reports.postprocessStates.${detail.postprocessState}`, { defaultValue: t('common.unknown') })}</span>
      {detail.postprocessState !== 'decision_unknown' && <small className="ops-record-meta">{t('reports.deliveryHint')}</small>}
    </section>}
  </>;
}

export default function InspectionLogDrawer({ id, close, fromHistory = false }: { id?: number; close: () => void; fromHistory?: boolean }) {
  const { t } = useTranslation();
  return <DetailDrawer open={id != null} onClose={close} title={`${t('reports.detailTitle')} #${id ?? ''}`}>
    {id != null && <InspectionLog key={id} id={id} fromHistory={fromHistory} />}
  </DetailDrawer>;
}
