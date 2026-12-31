import { MessageOutlined } from '@ant-design/icons';
import dayjs from 'dayjs';
import { useTranslation } from 'react-i18next';
import { Link } from 'react-router-dom';
import type { OpsIncidentSummary as Summary } from '../../api/aiOps';
import { chatSessionPath, opsIncidentPath, opsPlanPath } from '../../router/paths';
import { opsComparator } from './opsPresentation';
import './ops-incident-summary.css';

export function IncidentStatus({ status }: { status: string }) {
  const { t } = useTranslation();
  const key = status === 'UNVERIFIED' ? 'NOT_VERIFIED' : status.toUpperCase();
  return <span className="ops-plan-state" data-tone={['RECOVERED', 'VERIFIED', 'ACTIVE', 'APPROVED'].includes(key) ? 'active'
    : ['FIRING', 'UNKNOWN', 'NOT_VERIFIED', 'PENDING_VERIFICATION'].includes(key) ? 'warning'
      : key === 'FAILED' ? 'error' : ['VERIFYING', 'DISPATCHED', 'RUNNING', 'STARTING'].includes(key) ? 'processing' : undefined}>
    {t(`aiOps.status.${key}`, { defaultValue: status })}
  </span>;
}

function time(value: string) {
  const date = dayjs(value);
  return date.isValid() ? date.format('MM-DD HH:mm:ss') : '—';
}

export default function OpsIncidentSummary({ incident, inChat = false, planDeleted = false }: {
  incident: Summary; inChat?: boolean; planDeleted?: boolean;
}) {
  const { t } = useTranslation();
  const unit = incident.unit === 'code' ? '' : incident.unit || '';
  const { sessionId, verificationDeadline, investigationStatus, repairStatus } = incident;
  return <section className={`ops-incident-summary ${inChat ? 'in-chat' : 'ops-plan-sheet'}`}>
    <div className="ops-incident-facts">
      <div>
        <Link to={opsIncidentPath(incident.id)}>
          {inChat ? t('aiOps.incidentTitle', { id: incident.id }) : `${t('aiOps.planView.latestIncident')} #${incident.id}`}
        </Link>
        {!inChat && <time dateTime={incident.startedAt}>{time(incident.startedAt)}</time>}
        <IncidentStatus status={incident.status} />
        {investigationStatus && <span>{t('aiOps.investigation')} · {t(`aiOps.status.${investigationStatus}`)}</span>}
        {repairStatus && <span>{t('aiOps.repairStatus')} <IncidentStatus status={repairStatus} /></span>}
        {inChat && !planDeleted && <Link to={opsPlanPath(incident.planId)}>{t('aiOps.planView.title')}</Link>}
      </div>
      <div>
        {incident.observedAt && Number.isFinite(incident.value) && <>
          <span>{t('aiOps.latestEvidence')} <strong>{incident.value}{unit}</strong> <time dateTime={incident.observedAt}>{time(incident.observedAt)}</time></span>
          {incident.comparator && Number.isFinite(incident.threshold) && <span>{t('aiOps.thresholdCondition', {
            comparator: opsComparator(incident.comparator), threshold: incident.threshold, unit,
          })}</span>}
        </>}
        {repairStatus === 'VERIFYING' && verificationDeadline &&
          <span>{t('aiOps.planView.verifyUntil', { time: time(verificationDeadline) })}</span>}
      </div>
    </div>
    {!inChat && sessionId && <Link className="ops-incident-chat" to={chatSessionPath(sessionId)}>
        <MessageOutlined aria-hidden />{t('aiOps.sourceSession')}
      </Link>}
  </section>;
}
